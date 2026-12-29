#!/usr/bin/env python3
"""Genera y verifica los vectores de referencia del protocolo MicroPC Studio v1.

Uso:
    python3 vectores.py

Produce:
  * Claves PBKDF2 y pruebas HMAC del handshake (PIN 123456, salt 00..0f, nonce a0..af).
  * Cabeceras y bytes de bloques IMA ADPCM (bloque 1 y 2 de un seno de 440 Hz,
    amplitud 0.5, 48 kHz, 480 muestras) codificados con el algoritmo canónico
    (idéntico a ImaAdpcmEncoder de la app) y decodificados con el decodificador
    del receptor (MicroPC_Receiver.ima_adpcm_decode_block).
"""
import hashlib
import hmac
import math
import os
import struct
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "..", "receiver"))
import MicroPC_Receiver as R  # noqa: E402


def pbkdf2_key(pin: str, salt: bytes, iterations: int = 20000) -> bytes:
    return hashlib.pbkdf2_hmac("sha256", pin.encode("utf-8"), salt, iterations, dklen=32)


def proofs(pin: str, salt: bytes, nonce: bytes):
    key = pbkdf2_key(pin, salt)
    recv = hmac.new(key, b"MPS1-AUTH-RECEIVER" + nonce, hashlib.sha256).digest()
    srv = hmac.new(key, b"MPS1-AUTH-SERVER" + nonce, hashlib.sha256).digest()
    return key, recv, srv


def sine_pcm16(n: int, phase0: int = 0, f: float = 440.0, sr: int = 48000, amp: float = 0.5):
    return [int(round(amp * 32767 * math.sin(2 * math.pi * f * (phase0 + i) / sr))) for i in range(n)]


def adpcm_encode_block(samples, step_index: int):
    """Algoritmo canónico (Microsoft IMA ADPCM), paso a paso, con estado persistente."""
    first = samples[0]
    pred, idx = first, step_index
    out = bytearray(struct.pack("<hBB", first, step_index, 0))
    nibbles = []
    for s in samples[1:]:
        step = R.STEP_TABLE[idx]
        diff = s - pred
        nib = 0
        if diff < 0:
            nib = 8
            diff = -diff
        d = diff
        if d >= step:
            nib |= 4
            d -= step
        if d >= (step >> 1):
            nib |= 2
            d -= step >> 1
        if d >= (step >> 2):
            nib |= 1
        diffq = step >> 3
        if nib & 4:
            diffq += step
        if nib & 2:
            diffq += step >> 1
        if nib & 1:
            diffq += step >> 2
        pred = pred - diffq if (nib & 8) else pred + diffq
        pred = max(-32768, min(32767, pred))
        idx = max(0, min(88, idx + R.INDEX_TABLE[nib & 7]))
        nibbles.append(nib)
    for k in range(0, len(nibbles), 2):
        lo = nibbles[k]
        hi = nibbles[k + 1] if k + 1 < len(nibbles) else 0
        out.append((lo & 0xF) | ((hi & 0xF) << 4))
    return bytes(out), idx


def snr_db(ref, dec):
    sig = sum(x * x for x in ref)
    noise = sum((x - y) ** 2 for x, y in zip(ref, dec))
    return float("inf") if noise == 0 else 10 * math.log10(sig / noise)


def main():
    salt = bytes(range(16))
    nonce = bytes(range(0xA0, 0xB0))
    key, recv, srv = proofs("123456", salt, nonce)
    print("== Autenticación (PIN 123456, salt 00..0f, nonce a0..af) ==")
    print("key          =", key.hex())
    print("recv_proof   =", recv.hex())
    print("server_proof =", srv.hex())

    n = 480
    sig1 = sine_pcm16(n, 0)
    blk1, idx = adpcm_encode_block(sig1, 0)
    print("\n== ADPCM bloque 1 (480 muestras, índice inicial 0) ==")
    print("len =", len(blk1), "cabecera 24 B =", blk1[:24].hex())
    print("índice tras bloque 1 =", idx)
    dec1 = list(struct.unpack("<480h", R.ima_adpcm_decode_block(blk1, n)))
    print("primeras 8 decodificadas =", dec1[:8])
    print("SNR bloque 1 = %.2f dB" % snr_db(sig1, dec1))

    sig2 = sine_pcm16(n, n)
    blk2, idx2 = adpcm_encode_block(sig2, idx)
    print("\n== ADPCM bloque 2 (índice inicial %d) ==" % idx)
    print("len =", len(blk2), "cabecera 12 B =", blk2[:12].hex())
    print("índice tras bloque 2 =", idx2)
    dec2 = list(struct.unpack("<480h", R.ima_adpcm_decode_block(blk2, n)))
    print("SNR bloque 2 = %.2f dB" % snr_db(sig2, dec2))

    assert blk1[:24].hex() == "00000000777777770311101111111001010898a9bbcddbbb"
    assert blk2[:12].hex() == "9e253000bcbccbaccbbbcbbb"
    assert dec1[:8] == [0, 11, 41, 104, 240, 533, 1164, 2521]
    print("\nOK: los vectores coinciden con las aserciones de CodecsTest/AuthTest.")


if __name__ == "__main__":
    main()
