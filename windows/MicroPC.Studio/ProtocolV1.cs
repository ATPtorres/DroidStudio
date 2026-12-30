using System.IO;
using System.Buffers.Binary;
using System.Security.Cryptography;
using System.Text;

namespace MicroPC.Studio;

internal static class ProtocolV1
{
    internal const byte Version = 1;
    internal const int MaxPayload = 8192;
    internal const int DefaultPort = 47110;
    internal const byte Hello = 0x01, Challenge = 0x02, Auth = 0x03, AuthOk = 0x04,
        AuthFail = 0x05, Start = 0x06, Config = 0x07, Audio = 0x10, Stats = 0x11,
        Ping = 0x12, Pong = 0x13, Stop = 0x14, Stopped = 0x15, Bye = 0x16, Error = 0x17;
    internal const byte CodecPcm16 = 1, CodecPcm24 = 2, CodecImaAdpcm = 3;

    internal sealed record Frame(byte Type, ushort Flags, uint Sequence, byte[] Payload);
    internal sealed record StreamConfig(uint SessionId, byte Codec, uint SampleRate, byte Channels,
        byte BitsPerSample, ushort FrameMs, ushort SamplesPerFrame, ushort PayloadBytes,
        uint BitrateBps, byte Transport, byte Flags);

    internal static byte[] BuildFrame(byte type, byte[]? payload = null, uint sequence = 0, ushort flags = 0)
    {
        payload ??= [];
        if (payload.Length > MaxPayload) throw new InvalidDataException("Payload superior a 8192 bytes.");
        var bytes = new byte[14 + payload.Length];
        bytes[0] = 0x4D; bytes[1] = 0x50; bytes[2] = Version; bytes[3] = type;
        BinaryPrimitives.WriteUInt16LittleEndian(bytes.AsSpan(4), flags);
        BinaryPrimitives.WriteUInt32LittleEndian(bytes.AsSpan(6), sequence);
        BinaryPrimitives.WriteUInt32LittleEndian(bytes.AsSpan(10), (uint)payload.Length);
        payload.CopyTo(bytes, 14);
        return bytes;
    }

    internal static void WriteFrame(Stream stream, byte type, byte[]? payload = null, uint sequence = 0, ushort flags = 0)
    {
        byte[] frame = BuildFrame(type, payload, sequence, flags);
        stream.Write(frame, 0, frame.Length);
        stream.Flush();
    }

    internal static Frame? ReadFrame(Stream stream)
    {
        byte[] header = ReadExactly(stream, 14);
        if (header.Length == 0) return null;
        if (header[0] != 0x4D || header[1] != 0x50) throw new InvalidDataException("Magic del protocolo inválido.");
        if (header[2] != Version) throw new InvalidDataException($"Versión de protocolo no compatible: {header[2]}.");
        uint length = BinaryPrimitives.ReadUInt32LittleEndian(header.AsSpan(10));
        if (length > MaxPayload) throw new InvalidDataException($"Payload demasiado grande: {length}.");
        byte[] payload = ReadExactly(stream, checked((int)length));
        if (payload.Length != length) throw new EndOfStreamException("Conexión cerrada a mitad de una trama.");
        return new Frame(header[3], BinaryPrimitives.ReadUInt16LittleEndian(header.AsSpan(4)),
            BinaryPrimitives.ReadUInt32LittleEndian(header.AsSpan(6)), payload);
    }

    private static byte[] ReadExactly(Stream stream, int count)
    {
        if (count == 0) return [];
        byte[] buffer = new byte[count];
        int offset = 0;
        while (offset < count)
        {
            int read = stream.Read(buffer, offset, count - offset);
            if (read == 0)
            {
                if (offset == 0) return [];
                throw new EndOfStreamException("Conexión cerrada a mitad de una trama.");
            }
            offset += read;
        }
        return buffer;
    }

    internal static byte[] EncodeHello()
    {
        using var ms = new MemoryStream();
        WriteString16(ms, "MicroPC Studio");
        WriteString16(ms, "0.1.0");
        ms.WriteByte(1); // PBKDF2-HMAC-SHA256 + HMAC-SHA256
        Span<byte> rest = stackalloc byte[8];
        BinaryPrimitives.WriteUInt32LittleEndian(rest, 0b111);
        BinaryPrimitives.WriteUInt16LittleEndian(rest[4..], 10);
        rest[6] = 0; rest[7] = 0;
        ms.Write(rest);
        return ms.ToArray();
    }

    internal static (byte[] Nonce, byte[] Salt, int Iterations, byte Transport, string DeviceName,
        string AndroidVersion, uint NativeRate, byte MaxPcmBits, uint CodecsMask, ushort MaxFrameMs) DecodeChallenge(byte[] p)
    {
        int o = 0;
        if (p.Length < 37) throw new InvalidDataException("CHALLENGE incompleto.");
        byte[] nonce = p.AsSpan(o, 16).ToArray(); o += 16;
        byte[] salt = p.AsSpan(o, 16).ToArray(); o += 16;
        int iterations = checked((int)BinaryPrimitives.ReadUInt32LittleEndian(p.AsSpan(o))); o += 4;
        byte transport = p[o++];
        string device = ReadString16(p, ref o, 64);
        string android = ReadString16(p, ref o, 64);
        if (p.Length - o < 13) throw new InvalidDataException("CHALLENGE incompleto.");
        uint rate = BinaryPrimitives.ReadUInt32LittleEndian(p.AsSpan(o)); o += 4;
        byte bits = p[o++];
        uint mask = BinaryPrimitives.ReadUInt32LittleEndian(p.AsSpan(o)); o += 4;
        ushort maxFrame = BinaryPrimitives.ReadUInt16LittleEndian(p.AsSpan(o)); o += 2;
        ushort reserved = BinaryPrimitives.ReadUInt16LittleEndian(p.AsSpan(o));
        if (p.Length != o + 2 || reserved != 0) throw new InvalidDataException("CHALLENGE contiene bytes reservados inválidos.");
        if (iterations < 1000 || iterations > 2_000_000) throw new InvalidDataException("Iteraciones PBKDF2 fuera de rango.");
        if (transport is not (1 or 2) || rate is not (44100 or 48000) || bits is not (16 or 24) || maxFrame is not (10 or 20 or 40))
            throw new InvalidDataException("CHALLENGE contiene capacidades no válidas.");
        return (nonce, salt, iterations, transport, device, android, rate, bits, mask, maxFrame);
    }

    internal static byte[] CreateAuthProof(string pin, byte[] salt, int iterations, byte[] nonce, out byte[] key)
    {
        key = Rfc2898DeriveBytes.Pbkdf2(Encoding.ASCII.GetBytes(pin), salt, iterations, HashAlgorithmName.SHA256, 32);
        using var hmac = new HMACSHA256(key);
        return hmac.ComputeHash(Encoding.ASCII.GetBytes("MPS1-AUTH-RECEIVER").Concat(nonce).ToArray());
    }

    internal static bool VerifyServerProof(byte[] payload, byte[] key, byte[] nonce)
    {
        if (payload.Length < 36) return false;
        using var hmac = new HMACSHA256(key);
        byte[] expected = hmac.ComputeHash(Encoding.ASCII.GetBytes("MPS1-AUTH-SERVER").Concat(nonce).ToArray());
        return CryptographicOperations.FixedTimeEquals(payload.AsSpan(0, 32), expected);
    }

    internal static byte[] EncodeStart() // AUTO, frame/rate nativos, mono, permitir fallback
    {
        byte[] p = new byte[11];
        p[0] = 0;
        BinaryPrimitives.WriteUInt16LittleEndian(p.AsSpan(1), 0);
        BinaryPrimitives.WriteUInt32LittleEndian(p.AsSpan(3), 0);
        p[7] = 1; p[8] = 1;
        return p;
    }

    internal static StreamConfig DecodeConfig(byte[] p)
    {
        if (p.Length != 25) throw new InvalidDataException("CONFIG debe contener exactamente 25 bytes.");
        if (BinaryPrimitives.ReadUInt16LittleEndian(p.AsSpan(23)) != 0)
            throw new InvalidDataException("CONFIG contiene bytes reservados no nulos.");
        var c = new StreamConfig(
            BinaryPrimitives.ReadUInt32LittleEndian(p),
            p[4],
            BinaryPrimitives.ReadUInt32LittleEndian(p.AsSpan(5)),
            p[9], p[10],
            BinaryPrimitives.ReadUInt16LittleEndian(p.AsSpan(11)),
            BinaryPrimitives.ReadUInt16LittleEndian(p.AsSpan(13)),
            BinaryPrimitives.ReadUInt16LittleEndian(p.AsSpan(15)),
            BinaryPrimitives.ReadUInt32LittleEndian(p.AsSpan(17)),
            p[21], p[22]);
        if (c.Codec is < CodecPcm16 or > CodecImaAdpcm || c.Channels != 1 ||
            c.SampleRate is not (44100 or 48000) || c.FrameMs is not (10 or 20 or 40) ||
            c.SamplesPerFrame != c.SampleRate * c.FrameMs / 1000 ||
            c.Transport is not (1 or 2) || c.BitrateBps == 0 ||
            (c.Codec == CodecPcm16 && c.BitsPerSample != 16) ||
            (c.Codec == CodecPcm24 && (c.BitsPerSample != 24 || (c.Flags & 0x02) == 0)) ||
            (c.Codec == CodecImaAdpcm && c.BitsPerSample != 16))
            throw new InvalidDataException("CONFIG contiene parámetros de audio no válidos.");
        int expected = c.Codec switch
        {
            CodecPcm16 => c.SamplesPerFrame * 2,
            CodecPcm24 => c.SamplesPerFrame * 3,
            CodecImaAdpcm => 4 + c.SamplesPerFrame / 2,
            _ => -1
        };
        if (c.PayloadBytes != expected) throw new InvalidDataException("CONFIG payloadBytes no coincide con el códec.");
        uint expectedBitrate = checked((uint)((long)c.PayloadBytes * 8 * 1000 / c.FrameMs));
        if (c.BitrateBps != expectedBitrate) throw new InvalidDataException("CONFIG bitrateBps no coincide con payloadBytes/frameMs.");
        return c;
    }

    internal static void WriteString16(Stream s, string value)
    {
        byte[] bytes = Encoding.UTF8.GetBytes(value);
        if (bytes.Length > 64) throw new InvalidDataException("Texto de protocolo demasiado largo.");
        Span<byte> len = stackalloc byte[2];
        BinaryPrimitives.WriteUInt16LittleEndian(len, (ushort)bytes.Length);
        s.Write(len); s.Write(bytes);
    }

    internal static string ReadString16(byte[] p, ref int offset, int max)
    {
        if (p.Length - offset < 2) throw new InvalidDataException("Cadena str16 truncada.");
        int length = BinaryPrimitives.ReadUInt16LittleEndian(p.AsSpan(offset)); offset += 2;
        if (length > max || p.Length - offset < length) throw new InvalidDataException("Cadena str16 inválida.");
        string value = Encoding.UTF8.GetString(p, offset, length);
        offset += length;
        return value;
    }
}
