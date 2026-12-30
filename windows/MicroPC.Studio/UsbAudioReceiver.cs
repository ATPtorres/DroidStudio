using System.IO;
using System.Buffers.Binary;
using System.Diagnostics;
using System.Net.Sockets;
using InTheHand.Net;
using InTheHand.Net.Bluetooth;
using InTheHand.Net.Sockets;
using System.Security.Cryptography;
using NAudio.Wave;

namespace MicroPC.Studio;

internal sealed class UsbAudioReceiver : IDisposable
{
    private readonly string _pin;
    private readonly int _outputDevice;
    private readonly bool _useBluetooth;
    private readonly string? _bluetoothAddress;
    private readonly Action<string> _status;
    private readonly Action<ProtocolV1.StreamConfig> _configured;
    private readonly Action<double, double, uint, uint, double, bool> _stats;
    private readonly object _writeLock = new();
    private TcpClient? _client;
    private Stream? _stream;
    private BluetoothClient? _bluetoothClient;
    private WaveOutEvent? _waveOut;
    private BufferedWaveProvider? _audioBuffer;
    private volatile bool _stopRequested;
    private uint _pingId;
    private uint _sessionId;
    private uint? _lastAudioSequence;
    private long _sequenceLost;
    private long _rttUs = -1;
    private int _queueMs;

    internal UsbAudioReceiver(string pin, int outputDevice, Action<string> status,
        Action<ProtocolV1.StreamConfig> configured, Action<double, double, uint, uint, double, bool> stats,
        bool useBluetooth = false, string? bluetoothAddress = null)
    {
        _pin = pin; _outputDevice = outputDevice; _status = status;
        _useBluetooth = useBluetooth; _bluetoothAddress = bluetoothAddress;
        _configured = configured; _stats = stats;
    }

    internal void Run()
    {
        if (_pin.Length != 6 || _pin.Any(c => c is < '0' or > '9'))
            throw new ArgumentException("El PIN debe contener exactamente 6 dígitos.");

        while (!_stopRequested)
        {
            try
            {
                Stream stream;
                if (_useBluetooth)
                {
                    if (string.IsNullOrWhiteSpace(_bluetoothAddress))
                        throw new ArgumentException("Introduce la dirección Bluetooth MAC del teléfono.");
                    _status("Buscando servicio SPP mediante SDP…");
                    _bluetoothClient = new BluetoothClient { Authenticate = true, Encrypt = true };
                    _bluetoothClient.ConnectAsync(BluetoothAddress.Parse(_bluetoothAddress), BluetoothService.SerialPort)
                        .WaitAsync(TimeSpan.FromSeconds(15)).GetAwaiter().GetResult();
                    stream = _bluetoothClient.GetStream();
                    _status("Servicio RFCOMM encontrado · conectando…");
                }
                else
                {
                    _status("Comprobando teléfono USB y ADB…");
                    ConfigureAdbReverse();
                    if (_stopRequested) break;
                    _status("Conectando con el teléfono…");
                    _client = new TcpClient { NoDelay = true, ReceiveTimeout = 6000, SendTimeout = 3000 };
                    _client.ConnectAsync("127.0.0.1", ProtocolV1.DefaultPort).WaitAsync(TimeSpan.FromSeconds(5)).GetAwaiter().GetResult();
                    stream = _client.GetStream();
                }
                using (stream)
                {
                    if (stream is NetworkStream networkStream)
                    {
                        networkStream.ReadTimeout = 6000;
                        networkStream.WriteTimeout = 3000;
                    }
                    _stream = stream;
                if (_stopRequested) break;
                _sessionId = 0;
                _lastAudioSequence = null;
                _sequenceLost = 0;
                _rttUs = -1;
                _queueMs = 0;
                _pingId = 0;

                _status("Autenticando teléfono…");
                Authenticate(stream);
                _status("Teléfono autenticado · negociando audio…");
                WriteFrame(stream, ProtocolV1.Start, ProtocolV1.EncodeStart());
                ReceiveSession(stream);
                    if (!_stopRequested)
                        throw new EndOfStreamException("La sesión terminó; se intentará reconectar.");
                }
            }
            catch (UnauthorizedAccessException) { throw; }
            catch (InvalidDataException) { throw; }
            catch (Exception ex) when (ex is IOException or SocketException or TimeoutException or ObjectDisposedException)
            {
                if (_stopRequested) break;
                _status(_useBluetooth ? "Conexión Bluetooth interrumpida · reintentando en 2 s…" : "Conexión USB interrumpida · reintentando en 1 s…");
                DisposeAudio();
                Thread.Sleep(_useBluetooth ? 2000 : 1000);
            }
            catch (Exception ex) when (_useBluetooth && ex is not InvalidDataException && ex is not UnauthorizedAccessException && ex is not ArgumentException)
            {
                if (_stopRequested) break;
                _status("Bluetooth no disponible o servicio SPP desconectado · reintentando en 2 s…");
                DisposeAudio();
                Thread.Sleep(2000);
            }
            finally
            {
                _stream = null;
                try { _client?.Close(); } catch { }
                _client = null;
                try { _bluetoothClient?.Close(); } catch { }
                _bluetoothClient = null;
            }
        }
        DisposeAudio();
        _status("Desconectado.");
    }

    private void ReceiveSession(Stream stream)
    {
        var timer = Stopwatch.StartNew();
        long lastPing = 0;
        while (true)
        {
            ProtocolV1.Frame? frame = ProtocolV1.ReadFrame(stream);
            if (frame is null) throw new EndOfStreamException("El teléfono cerró la conexión.");
            switch (frame.Type)
            {
                case ProtocolV1.Config:
                    var next = ProtocolV1.DecodeConfig(frame.Payload);
                    if (next.SessionId != _sessionId) throw new InvalidDataException("CONFIG no coincide con el sessionId autenticado.");
                    if (next.Transport != (_useBluetooth ? 2 : 1)) throw new InvalidDataException("El teléfono anunció un transporte distinto del seleccionado.");
                    if (_audioBuffer is not null)
                    {
                        _status("CONFIG duplicado · se conserva el formato activo.");
                        break;
                    }
                    StartAudioOutput(next);
                    _configured(next);
                    _status($"Recibiendo audio · {next.SampleRate} Hz · {CodecName(next.Codec)}");
                    break;
                case ProtocolV1.Audio:
                    if (_audioBuffer is null || _currentConfig is null)
                        throw new InvalidDataException("AUDIO recibido antes de CONFIG.");
                    ProcessAudio(frame, _currentConfig);
                    break;
                case ProtocolV1.Stats:
                    ProcessStats(frame.Payload);
                    break;
                case ProtocolV1.Ping:
                    if (frame.Payload.Length != 12) throw new InvalidDataException("PING debe contener 12 bytes.");
                    byte[] pong = new byte[20];
                    frame.Payload.CopyTo(pong, 0);
                    BinaryPrimitives.WriteInt64LittleEndian(pong.AsSpan(12), MonotonicUs());
                    WriteFrame(stream, ProtocolV1.Pong, pong);
                    break;
                case ProtocolV1.Pong:
                    if (frame.Payload.Length != 20) throw new InvalidDataException("PONG debe contener 20 bytes.");
                    long echo = BinaryPrimitives.ReadInt64LittleEndian(frame.Payload.AsSpan(4));
                    long rtt = MonotonicUs() - echo;
                    if (rtt >= 0 && rtt < 5_000_000) _rttUs = rtt;
                    break;
                case ProtocolV1.Stopped:
                    if (frame.Payload.Length != 12) throw new InvalidDataException("STOPPED debe contener 12 bytes.");
                    WriteFrame(stream, ProtocolV1.Bye);
                    return;
                case ProtocolV1.Error:
                    throw new InvalidDataException(DecodeError(frame.Payload));
                case ProtocolV1.AuthFail:
                    throw new UnauthorizedAccessException("El teléfono rechazó el PIN.");
                default:
                    break;
            }

            long now = timer.ElapsedMilliseconds;
            if (now - lastPing >= 2000)
            {
                byte[] ping = new byte[12];
                BinaryPrimitives.WriteUInt32LittleEndian(ping, ++_pingId);
                BinaryPrimitives.WriteInt64LittleEndian(ping.AsSpan(4), MonotonicUs());
                WriteFrame(stream, ProtocolV1.Ping, ping);
                lastPing = now;
            }
        }
    }

    private static long MonotonicUs() => Stopwatch.GetTimestamp() * 1_000_000L / Stopwatch.Frequency;

    private void ProcessStats(byte[] payload)
    {
        if (payload.Length != 36) throw new InvalidDataException("STATS debe contener exactamente 36 bytes.");
        uint session = BinaryPrimitives.ReadUInt32LittleEndian(payload);
        if (session != _sessionId) throw new InvalidDataException("STATS pertenece a otra sesión.");
        uint dropped = BinaryPrimitives.ReadUInt32LittleEndian(payload.AsSpan(12));
        short levelRaw = BinaryPrimitives.ReadInt16LittleEndian(payload.AsSpan(24));
        short peakRaw = BinaryPrimitives.ReadInt16LittleEndian(payload.AsSpan(26));
        ushort flags = BinaryPrimitives.ReadUInt16LittleEndian(payload.AsSpan(28));
        _queueMs = BinaryPrimitives.ReadUInt16LittleEndian(payload.AsSpan(30));
        double level = levelRaw <= -12000 ? -120.0 : levelRaw / 100.0;
        double peak = peakRaw <= -12000 ? -120.0 : peakRaw / 100.0;
        double latency = _rttUs >= 0 && _currentConfig is not null
            ? _rttUs / 2000.0 + _currentConfig.FrameMs + _queueMs
            : -1;
        _stats(level, peak, dropped, (uint)Math.Min(_sequenceLost, uint.MaxValue), latency, (flags & 0x0001) != 0);
    }

    private static void ConfigureAdbReverse()
    {
        string? adb = FindAdb();
        if (adb is null)
            throw new InvalidOperationException("No se encontró adb.exe. Instala Android Platform Tools y añade la carpeta platform-tools al PATH.");

        string devices = RunAdb(adb, "devices");
        var connected = devices.Split('\n', StringSplitOptions.RemoveEmptyEntries)
            .Select(line => line.Trim())
            .Where(line => !line.StartsWith("List of devices", StringComparison.OrdinalIgnoreCase))
            .Where(line => line.EndsWith("\tdevice", StringComparison.Ordinal))
            .Select(line => line.Split('\t')[0]).ToArray();
        if (connected.Length == 0)
            throw new IOException("ADB no detecta un teléfono autorizado. Conecta el USB, activa Depuración USB y acepta la autorización RSA.");
        if (connected.Length > 1)
            throw new IOException("Hay varios dispositivos ADB conectados. Deja conectado solo el teléfono que usarás con MicroPC Studio.");

        RunAdb(adb, $"-s {connected[0]} reverse tcp:{ProtocolV1.DefaultPort} tcp:{ProtocolV1.DefaultPort}");
    }

    private static string RunAdb(string adb, string arguments)
    {
        var start = new ProcessStartInfo(adb, arguments)
        {
            UseShellExecute = false, RedirectStandardOutput = true, RedirectStandardError = true,
            CreateNoWindow = true
        };
        using Process process = Process.Start(start) ?? throw new IOException("No se pudo iniciar ADB.");
        Task<string> stdoutTask = process.StandardOutput.ReadToEndAsync();
        Task<string> stderrTask = process.StandardError.ReadToEndAsync();
        if (!process.WaitForExit(5000))
        {
            process.Kill(true);
            throw new TimeoutException("ADB no respondió en 5 segundos.");
        }
        Task.WaitAll(stdoutTask, stderrTask);
        if (process.ExitCode != 0)
            throw new IOException("ADB: " + stderrTask.Result + stdoutTask.Result);
        return stdoutTask.Result;
    }

    private static string? FindAdb()
    {
        string? path = Environment.GetEnvironmentVariable("PATH");
        if (!string.IsNullOrWhiteSpace(path))
            foreach (string dir in path.Split(Path.PathSeparator))
            {
                string candidate = Path.Combine(dir.Trim('"'), "adb.exe");
                if (File.Exists(candidate)) return candidate;
            }
        string sdk = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Android", "Sdk", "platform-tools", "adb.exe");
        return File.Exists(sdk) ? sdk : null;
    }

    private void Authenticate(Stream stream)
    {
        ProtocolV1.WriteFrame(stream, ProtocolV1.Hello, ProtocolV1.EncodeHello());
        ProtocolV1.Frame? challengeFrame = null;
        while (challengeFrame is null)
        {
            var frame = ProtocolV1.ReadFrame(stream) ?? throw new EndOfStreamException("El teléfono cerró durante HELLO.");
            if (frame.Type == ProtocolV1.Error) throw new InvalidDataException(DecodeError(frame.Payload));
            if (frame.Type == ProtocolV1.AuthFail) throw new UnauthorizedAccessException("El teléfono rechazó el saludo.");
            if (frame.Type == ProtocolV1.Challenge) challengeFrame = frame;
        }
        var challenge = ProtocolV1.DecodeChallenge(challengeFrame.Payload);
        if (challenge.Transport != (_useBluetooth ? 2 : 1)) throw new InvalidDataException("El teléfono no identificó el transporte seleccionado.");
        byte[] proof = ProtocolV1.CreateAuthProof(_pin, challenge.Salt, challenge.Iterations, challenge.Nonce, out byte[] key);
        try
        {
            ProtocolV1.WriteFrame(stream, ProtocolV1.Auth, proof);
            while (true)
            {
                var frame = ProtocolV1.ReadFrame(stream) ?? throw new EndOfStreamException("El teléfono cerró durante AUTH.");
                if (frame.Type == ProtocolV1.AuthFail)
                {
                    int offset = 1;
                    string message = frame.Payload.Length >= 3 ? ProtocolV1.ReadString16(frame.Payload, ref offset, 128) : "PIN incorrecto.";
                    throw new UnauthorizedAccessException(message);
                }
                if (frame.Type == ProtocolV1.Error) throw new InvalidDataException(DecodeError(frame.Payload));
                if (frame.Type != ProtocolV1.AuthOk) continue;
                if (frame.Payload.Length != 36 || !ProtocolV1.VerifyServerProof(frame.Payload, key, challenge.Nonce))
                    throw new UnauthorizedAccessException("La verificación HMAC del teléfono no coincide. Comprueba el PIN.");
                _sessionId = BinaryPrimitives.ReadUInt32LittleEndian(frame.Payload.AsSpan(32));
                if (_sessionId == 0) throw new InvalidDataException("AUTH_OK contiene un sessionId no válido.");
                return;
            }
        }
        finally { CryptographicOperations.ZeroMemory(key); }
    }

    private ProtocolV1.StreamConfig? _currentConfig;

    private void StartAudioOutput(ProtocolV1.StreamConfig config)
    {
        DisposeAudio();
        _currentConfig = config;
        _lastAudioSequence = null;
        _sequenceLost = 0;
        var format = new WaveFormat((int)config.SampleRate, 16, 1);
        _audioBuffer = new BufferedWaveProvider(format)
        {
            BufferDuration = TimeSpan.FromSeconds(2),
            DiscardOnBufferOverflow = true,
            ReadFully = true
        };
        _waveOut = new WaveOutEvent { DeviceNumber = _outputDevice, DesiredLatency = 80, NumberOfBuffers = 3 };
        _waveOut.Init(_audioBuffer);
        _waveOut.Play();
    }

    private void ProcessAudio(ProtocolV1.Frame frame, ProtocolV1.StreamConfig config)
    {
        if (frame.Payload.Length != 8 + config.PayloadBytes)
            throw new InvalidDataException("Longitud de trama AUDIO incoherente con CONFIG.");

        if (_lastAudioSequence is uint previous)
        {
            uint missing = unchecked(frame.Sequence - previous - 1);
            if (missing > 0 && missing < 0x80000000)
            {
                _sequenceLost += missing;
                int silenceFrames = (int)Math.Min(missing, 10);
                byte[] silence = new byte[silenceFrames * config.SamplesPerFrame * 2];
                _audioBuffer?.AddSamples(silence, 0, silence.Length);
            }
        }
        else if (frame.Sequence > 0)
        {
            _sequenceLost += frame.Sequence;
            int silenceFrames = (int)Math.Min(frame.Sequence, 10);
            byte[] silence = new byte[silenceFrames * config.SamplesPerFrame * 2];
            _audioBuffer?.AddSamples(silence, 0, silence.Length);
        }
        _lastAudioSequence = frame.Sequence;

        byte[] encoded = frame.Payload.AsSpan(8).ToArray();
        byte[] pcm = config.Codec switch
        {
            ProtocolV1.CodecPcm16 => encoded,
            ProtocolV1.CodecPcm24 => Pcm24ToPcm16(encoded),
            ProtocolV1.CodecImaAdpcm => ImaAdpcm.Decode(encoded, config.SamplesPerFrame),
            _ => throw new InvalidDataException("Códec no compatible.")
        };
        _audioBuffer?.AddSamples(pcm, 0, pcm.Length);
    }

    private static byte[] Pcm24ToPcm16(byte[] input)
    {
        byte[] output = new byte[input.Length / 3 * 2];
        for (int i = 0, j = 0; i < input.Length; i += 3, j += 2)
        {
            int value = input[i] | input[i + 1] << 8 | input[i + 2] << 16;
            if ((value & 0x800000) != 0) value |= unchecked((int)0xFF000000);
            short sample = (short)Math.Clamp(value >> 8, short.MinValue, short.MaxValue);
            BinaryPrimitives.WriteInt16LittleEndian(output.AsSpan(j), sample);
        }
        return output;
    }

    private static string DecodeError(byte[] p)
    {
        if (p.Length < 4) return "ERROR de protocolo malformado.";
        ushort code = BinaryPrimitives.ReadUInt16LittleEndian(p);
        int offset = 2;
        return $"ERROR {code}: {ProtocolV1.ReadString16(p, ref offset, 200)}";
    }

    private static string CodecName(byte codec) => codec switch
    {
        ProtocolV1.CodecPcm16 => "PCM 16 bits",
        ProtocolV1.CodecPcm24 => "PCM 24 bits",
        ProtocolV1.CodecImaAdpcm => "IMA ADPCM",
        _ => "Desconocido"
    };

    private void WriteFrame(Stream stream, byte type, byte[]? payload = null)
    {
        lock (_writeLock) ProtocolV1.WriteFrame(stream, type, payload);
    }

    internal void RequestStop()
    {
        _stopRequested = true;
        Stream? stream = _stream;
        if (stream is null || _sessionId == 0)
        {
            try { _client?.Close(); } catch { }
            try { _bluetoothClient?.Close(); } catch { }
            return;
        }
        try { WriteFrame(stream, ProtocolV1.Stop); }
        catch { try { _client?.Close(); } catch { } try { _bluetoothClient?.Close(); } catch { } }
    }

    private void DisposeAudio()
    {
        try { _waveOut?.Stop(); _waveOut?.Dispose(); } catch { }
        _audioBuffer = null; _waveOut = null; _currentConfig = null;
    }

    public void Dispose()
    {
        RequestStop();
        try { _client?.Close(); } catch { }
        try { _bluetoothClient?.Close(); } catch { }
        _client = null; _bluetoothClient = null;
        DisposeAudio();
    }
}

internal static class ImaAdpcm
{
    private static readonly int[] IndexTable = [-1,-1,-1,-1,2,4,6,8,-1,-1,-1,-1,2,4,6,8];
    private static readonly int[] StepTable = [
        7,8,9,10,11,12,13,14,16,17,19,21,23,25,28,31,34,37,41,45,50,55,60,66,73,80,88,97,107,118,130,143,
        157,173,190,209,230,253,279,307,337,371,408,449,494,544,598,658,724,796,876,963,1060,1166,1282,1411,
        1552,1707,1878,2066,2272,2499,2749,3024,3327,3660,4026,4428,4871,5358,5894,6484,7132,7845,8630,9493,
        10442,11487,12635,13899,15289,16818,18500,20350,22385,24623,27086,29794,32767
    ];

    internal static byte[] Decode(byte[] block, int samples)
    {
        if (samples < 2 || block.Length != 4 + samples / 2 || block[2] > 88 || block[3] != 0)
            throw new InvalidDataException("Bloque IMA ADPCM inválido.");
        int predictor = BinaryPrimitives.ReadInt16LittleEndian(block);
        int index = block[2];
        byte[] output = new byte[samples * 2];
        BinaryPrimitives.WriteInt16LittleEndian(output, (short)predictor);
        for (int k = 1; k < samples; k++)
        {
            int nibbleIndex = k - 1;
            byte packed = block[4 + (nibbleIndex >> 1)];
            int nibble = (nibbleIndex & 1) == 0 ? packed & 15 : packed >> 4;
            int step = StepTable[index];
            int diff = step >> 3;
            if ((nibble & 4) != 0) diff += step;
            if ((nibble & 2) != 0) diff += step >> 1;
            if ((nibble & 1) != 0) diff += step >> 2;
            predictor = Math.Clamp(predictor + ((nibble & 8) != 0 ? -diff : diff), short.MinValue, short.MaxValue);
            index = Math.Clamp(index + IndexTable[nibble & 7], 0, 88);
            BinaryPrimitives.WriteInt16LittleEndian(output.AsSpan(k * 2), (short)predictor);
        }
        return output;
    }
}
