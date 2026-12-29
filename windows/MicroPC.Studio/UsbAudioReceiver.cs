using System.Buffers.Binary;
using System.Diagnostics;
using System.Net.Sockets;
using System.Security.Cryptography;
using NAudio.Wave;

namespace MicroPC.Studio;

internal sealed class UsbAudioReceiver : IDisposable
{
    private readonly string _pin;
    private readonly int _outputDevice;
    private readonly Action<string> _status;
    private readonly Action<ProtocolV1.StreamConfig> _configured;
    private readonly Action<double, double, uint> _stats;
    private TcpClient? _client;
    private WaveOutEvent? _waveOut;
    private BufferedWaveProvider? _audioBuffer;
    private volatile bool _stopRequested;
    private uint _pingId;

    internal UsbAudioReceiver(string pin, int outputDevice, Action<string> status,
        Action<ProtocolV1.StreamConfig> configured, Action<double, double, uint> stats)
    {
        _pin = pin; _outputDevice = outputDevice; _status = status;
        _configured = configured; _stats = stats;
    }

    internal void Run()
    {
        if (_pin.Length != 6 || _pin.Any(c => c is < '0' or > '9'))
            throw new ArgumentException("El PIN debe contener exactamente 6 dígitos.");
        _status("Preparando ADB…");
        ConfigureAdbReverse();
        _status("Conectando con el teléfono…");
        _client = new TcpClient { NoDelay = true, ReceiveTimeout = 6000, SendTimeout = 3000 };
        _client.Connect("127.0.0.1", ProtocolV1.DefaultPort);
        using NetworkStream stream = _client.GetStream();
        stream.ReadTimeout = 6000;
        stream.WriteTimeout = 3000;

        _status("Autenticando teléfono…");
        Authenticate(stream);
        _status("Teléfono autenticado · negociando audio…");
        ProtocolV1.WriteFrame(stream, ProtocolV1.Start, ProtocolV1.EncodeStart());

        ProtocolV1.StreamConfig? config = null;
        var timer = Stopwatch.StartNew();
        long lastPing = 0;
        while (!_stopRequested)
        {
            ProtocolV1.Frame? frame = ProtocolV1.ReadFrame(stream);
            if (frame is null) throw new EndOfStreamException("El teléfono cerró la conexión.");
            switch (frame.Type)
            {
                case ProtocolV1.Config:
                    var next = ProtocolV1.DecodeConfig(frame.Payload);
                    if (config is not null)
                    {
                        if (next.SessionId != config.SessionId) throw new InvalidDataException("CONFIG cambió de sesión inesperadamente.");
                        break; // CONFIG duplicado es idempotente según protocolo.
                    }
                    config = next;
                    StartAudioOutput(next);
                    _configured(next);
                    _status($"Recibiendo audio · {next.SampleRate} Hz · {CodecName(next.Codec)}");
                    break;
                case ProtocolV1.Audio:
                    if (config is null) throw new InvalidDataException("AUDIO recibido antes de CONFIG.");
                    ProcessAudio(frame, config);
                    break;
                case ProtocolV1.Stats:
                    if (frame.Payload.Length >= 36)
                    {
                        double level = BinaryPrimitives.ReadInt16LittleEndian(frame.Payload.AsSpan(24)) / 100.0;
                        double peak = BinaryPrimitives.ReadInt16LittleEndian(frame.Payload.AsSpan(26)) / 100.0;
                        uint dropped = BinaryPrimitives.ReadUInt32LittleEndian(frame.Payload.AsSpan(12));
                        _stats(level, peak, dropped);
                    }
                    break;
                case ProtocolV1.Ping:
                    if (frame.Payload.Length >= 12)
                    {
                        byte[] pong = new byte[20];
                        frame.Payload.AsSpan(0, 12).CopyTo(pong);
                        BinaryPrimitives.WriteInt64LittleEndian(pong.AsSpan(12), Stopwatch.GetTimestamp() * 1_000_000L / Stopwatch.Frequency);
                        ProtocolV1.WriteFrame(stream, ProtocolV1.Pong, pong);
                    }
                    break;
                case ProtocolV1.Pong:
                    break;
                case ProtocolV1.Error:
                    throw new InvalidDataException(DecodeError(frame.Payload));
                case ProtocolV1.AuthFail:
                    throw new UnauthorizedAccessException("El teléfono rechazó el PIN.");
                default:
                    break; // Tipos futuros desconocidos se ignoran.
            }

            long now = timer.ElapsedMilliseconds;
            if (now - lastPing >= 2000)
            {
                byte[] ping = new byte[12];
                BinaryPrimitives.WriteUInt32LittleEndian(ping, ++_pingId);
                BinaryPrimitives.WriteInt64LittleEndian(ping.AsSpan(4), Stopwatch.GetTimestamp() * 1_000_000L / Stopwatch.Frequency);
                ProtocolV1.WriteFrame(stream, ProtocolV1.Ping, ping);
                lastPing = now;
            }
        }
        try { ProtocolV1.WriteFrame(stream, ProtocolV1.Bye); } catch { }
    }

    private static void ConfigureAdbReverse()
    {
        string? adb = FindAdb();
        if (adb is null)
            throw new InvalidOperationException("No se encontró adb.exe. Instala Android Platform Tools y añade la carpeta platform-tools al PATH.");
        var start = new ProcessStartInfo(adb, $"reverse tcp:{ProtocolV1.DefaultPort} tcp:{ProtocolV1.DefaultPort}")
        {
            UseShellExecute = false, RedirectStandardOutput = true, RedirectStandardError = true,
            CreateNoWindow = true
        };
        using Process process = Process.Start(start) ?? throw new InvalidOperationException("No se pudo iniciar ADB.");
        string stdout = process.StandardOutput.ReadToEnd();
        string stderr = process.StandardError.ReadToEnd();
        if (!process.WaitForExit(5000))
        {
            process.Kill(true);
            throw new TimeoutException("ADB no respondió al configurar el reenvío USB.");
        }
        if (process.ExitCode != 0)
            throw new InvalidOperationException("adb reverse falló. Comprueba el cable, la depuración USB y la autorización RSA del PC. " + stderr + stdout);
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
                if (!ProtocolV1.VerifyServerProof(frame.Payload, key, challenge.Nonce))
                    throw new UnauthorizedAccessException("La verificación HMAC del teléfono no coincide. Comprueba el PIN.");
                return;
            }
        }
        finally { CryptographicOperations.ZeroMemory(key); }
    }

    private void StartAudioOutput(ProtocolV1.StreamConfig config)
    {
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

    public void Dispose()
    {
        _stopRequested = true;
        try { _waveOut?.Stop(); _waveOut?.Dispose(); } catch { }
        _audioBuffer = null; _waveOut = null;
        try { _client?.Close(); } catch { }
        _client = null;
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
        if (samples < 2 || block.Length != 4 + samples / 2)
            throw new InvalidDataException("Bloque IMA ADPCM inválido.");
        int predictor = BinaryPrimitives.ReadInt16LittleEndian(block);
        int index = Math.Min(block[2], (byte)88);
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
