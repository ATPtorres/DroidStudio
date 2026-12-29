using System.Buffers.Binary;
using System.Security.Cryptography;
using System.Text;
using MicroPC.Studio;

static void Assert(bool condition, string message)
{
    if (!condition) throw new InvalidOperationException("FALLO: " + message);
}

static byte[] Hex(string value) => Convert.FromHexString(value);

int passed = 0;
void Test(string name, Action action)
{
    action();
    Console.WriteLine("PASS " + name);
    passed++;
}

Test("vector PBKDF2 y HMAC del protocolo v1", () =>
{
    byte[] salt = Enumerable.Range(0, 16).Select(x => (byte)x).ToArray();
    byte[] nonce = Enumerable.Range(0xA0, 16).Select(x => (byte)x).ToArray();
    byte[] proof = ProtocolV1.CreateAuthProof("123456", salt, 20000, nonce, out byte[] key);
    Assert(Convert.ToHexString(key).ToLowerInvariant() ==
        "437dbb1231a338815f7e94db9542b7c5eb954b190b236a5e185740e4f267329d", "clave PBKDF2 distinta al vector");
    Assert(Convert.ToHexString(proof).ToLowerInvariant() ==
        "a0e55dd26dbe214c1668301630e14a0e54c335f5e41764fbfc7d99a0ccb4808b", "receiverProof distinto al vector");
    byte[] authOk = Hex("c81c412fc2e54402b78da3a12c4f1a34b3c844c7f161552c32fe310d51290560");
    Assert(ProtocolV1.VerifyServerProof(authOk.Concat(new byte[] { 1, 0, 0, 0 }).ToArray(), key, nonce), "serverProof no validado");
    CryptographicOperations.ZeroMemory(key);
});

Test("framing binario little-endian y lectura exacta", () =>
{
    byte[] payload = [0, 10, 0, 128, 187, 0, 0, 1, 1, 0, 0];
    byte[] bytes = ProtocolV1.BuildFrame(ProtocolV1.Start, payload, 0, 0);
    Assert(bytes.Length == 25 && bytes[0] == 0x4D && bytes[1] == 0x50, "cabecera MP incorrecta");
    using var stream = new MemoryStream(bytes);
    var frame = ProtocolV1.ReadFrame(stream);
    Assert(frame is not null && frame.Type == ProtocolV1.Start && frame.Payload.SequenceEqual(payload), "trama no recuperada");
    Assert(ProtocolV1.ReadFrame(stream) is null, "EOF limpio no detectado");
});

Test("CONFIG PCM16 48 kHz validado", () =>
{
    byte[] payload = Hex("443322110180bb000001100a00e001c00300b80b0001000000");
    var config = ProtocolV1.DecodeConfig(payload);
    Assert(config.SessionId == 0x11223344 && config.SampleRate == 48000 &&
        config.SamplesPerFrame == 480 && config.PayloadBytes == 960 &&
        config.BitrateBps == 768000, "valores CONFIG incorrectos");
});

Test("CONFIG con bytes reservados no nulos rechazado", () =>
{
    byte[] payload = Hex("443322110180bb000001100a00e001c00300b80b0001000000");
    payload[23] = 1;
    bool rejected = false;
    try { ProtocolV1.DecodeConfig(payload); } catch (InvalidDataException) { rejected = true; }
    Assert(rejected, "CONFIG malformado fue aceptado");
});

Test("IMA ADPCM silencio 480 muestras", () =>
{
    byte[] block = new byte[244];
    byte[] pcm = ImaAdpcm.Decode(block, 480);
    Assert(pcm.Length == 960 && pcm.All(x => x == 0), "decodificación ADPCM incorrecta");
});

Test("IMA ADPCM stepIndex inválido rechazado", () =>
{
    byte[] block = new byte[244];
    block[2] = 89;
    bool rejected = false;
    try { ImaAdpcm.Decode(block, 480); } catch (InvalidDataException) { rejected = true; }
    Assert(rejected, "índice ADPCM inválido fue aceptado");
});

Console.WriteLine($"{passed} pruebas superadas.");
