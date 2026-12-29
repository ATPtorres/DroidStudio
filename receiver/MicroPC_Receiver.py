#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
MicroPC Studio Receiver — receptor de referencia del protocolo MicroPC Studio v1.

- USB: TCP 127.0.0.1:47110 a través de `adb reverse tcp:47110 tcp:47110`.
- Bluetooth: RFCOMM/SPP (experimental; ver README_RECEPTOR.md).
- Autenticación por PIN de 6 dígitos (PBKDF2-HMAC-SHA256 + HMAC challenge-response).
- Guarda el audio en WAV y, opcionalmente, lo reproduce en tiempo real con `sounddevice`
  (p. ej. hacia un dispositivo virtual tipo VB-Audio Virtual Cable para usarlo como micrófono).
- Sin dependencias obligatorias fuera de la biblioteca estándar de Python 3.9+.

Uso típico en Windows 11:
    py MicroPC_Receiver.py --pin 482913
    py MicroPC_Receiver.py --pin 482913 --play

Este archivo también se usa como implementación de referencia en las pruebas automatizadas.
"""
from __future__ import annotations

import argparse
import hashlib
import hmac
import os
import shutil
import socket
import struct
import subprocess
import sys
import time
import wave
from array import array
from datetime import datetime

# ---------------------------------------------------------------------------
# Constantes del protocolo (MICROPC_PROTOCOL.md)
# ---------------------------------------------------------------------------
PROTO_VERSION = 1
MAGIC = b"MP"
HEADER = struct.Struct("<2sBBHII")
HEADER_SIZE = HEADER.size  # 14
MAX_PAYLOAD = 8192
DEFAULT_PORT = 47110
DEFAULT_RATE = 48000
AUTH_ITERATIONS = 20000
SESSION_TIMEOUT = 6.0
PING_INTERVAL = 2.0
HEARTBEAT = 1.0

T_HELLO, T_CHALLENGE, T_AUTH, T_AUTH_OK, T_AUTH_FAIL = 0x01, 0x02, 0x03, 0x04, 0x05
T_START, T_CONFIG = 0x06, 0x07
T_AUDIO, T_STATS, T_PING, T_PONG, T_STOP, T_STOPPED, T_BYE, T_ERROR = 0x10, 0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17

CODEC_AUTO, CODEC_PCM16, CODEC_PCM24, CODEC_IMA_ADPCM = 0, 1, 2, 3
CODEC_NAMES = {CODEC_PCM16: "PCM 16 bits", CODEC_PCM24: "PCM 24 bits", CODEC_IMA_ADPCM: "IMA ADPCM 4 bits"}
CODEC_SHORT = {CODEC_PCM16: "PCM16", CODEC_PCM24: "PCM24", CODEC_IMA_ADPCM: "IMA-ADPCM"}
CODEC_MASK_ALL = 0b111
START_FLAG_ALLOW_FALLBACK = 0x01
CONFIG_FLAG_UNSOLICITED = 0x01
CONFIG_FLAG_PCM24_EXPERIMENTAL = 0x02

ERR_BAD_FRAME, ERR_BAD_VERSION, ERR_NOT_AUTHENTICATED, ERR_INVALID_STATE = 1, 2, 3, 4
ERR_UNSUPPORTED_CODEC, ERR_AUDIO_INIT_FAILED, ERR_AUTH_FAILED, ERR_TIMEOUT, ERR_INTERNAL = 5, 6, 7, 8, 9


class ProtocolError(Exception):
    def __init__(self, code: int, message: str):
        super().__init__(message)
        self.code = code


class AuthError(Exception):
    pass


class ConnectionLost(Exception):
    pass


# ---------------------------------------------------------------------------
# Utilidades binarias
# ---------------------------------------------------------------------------
def pack_str16(s: str) -> bytes:
    raw = s.encode("utf-8")
    if len(raw) > 64:
        raw = raw[:64]
    return struct.pack("<H", len(raw)) + raw


def unpack_str16(buf: bytes, off: int, max_len: int = 512):
    if off + 2 > len(buf):
        raise ProtocolError(ERR_BAD_FRAME, "string truncado")
    n = struct.unpack_from("<H", buf, off)[0]
    if n > max_len or off + 2 + n > len(buf):
        raise ProtocolError(ERR_BAD_FRAME, "string inválido")
    return buf[off + 2: off + 2 + n].decode("utf-8", "replace"), off + 2 + n


def build_frame(type_: int, payload: bytes = b"", seq: int = 0, flags: int = 0) -> bytes:
    if len(payload) > MAX_PAYLOAD:
        raise ValueError("payload demasiado grande")
    return HEADER.pack(MAGIC, PROTO_VERSION, type_, flags & 0xFFFF, seq & 0xFFFFFFFF, len(payload)) + payload


def recv_exact(sock, n: int) -> bytes:
    chunks = bytearray()
    while len(chunks) < n:
        try:
            data = sock.recv(n - len(chunks))
        except socket.timeout:
            raise
        except OSError as e:
            raise ConnectionLost(f"error de socket: {e}")
        if not data:
            if not chunks:
                return b""
            raise ConnectionLost("conexión cerrada a mitad de trama")
        chunks += data
    return bytes(chunks)


def read_frame(sock):
    """Devuelve (type, flags, seq, payload) o None si el otro extremo cerró limpiamente."""
    header = recv_exact(sock, HEADER_SIZE)
    if not header:
        return None
    magic, ver, type_, flags, seq, length = HEADER.unpack(header)
    if magic != MAGIC:
        raise ProtocolError(ERR_BAD_FRAME, "firma mágica inválida")
    if ver != PROTO_VERSION:
        raise ProtocolError(ERR_BAD_VERSION, f"versión no soportada: {ver}")
    if length > MAX_PAYLOAD:
        raise ProtocolError(ERR_BAD_FRAME, f"longitud inválida: {length}")
    payload = recv_exact(sock, length) if length else b""
    if length and not payload:
        raise ConnectionLost("conexión cerrada a mitad de payload")
    return type_, flags, seq, payload


def send_frame(sock, type_: int, payload: bytes = b"", seq: int = 0, flags: int = 0) -> None:
    sock.sendall(build_frame(type_, payload, seq, flags))


def send_error(sock, code: int, message: str) -> None:
    try:
        send_frame(sock, T_ERROR, struct.pack("<H", code) + pack_str16(message))
    except Exception:
        pass


# ---------------------------------------------------------------------------
# Mensajes
# ---------------------------------------------------------------------------
def encode_hello(client_name: str, client_version: str = "1.0.0", codecs_mask: int = CODEC_MASK_ALL,
                 preferred_frame_ms: int = 0) -> bytes:
    return (pack_str16(client_name) + pack_str16(client_version) + struct.pack("<B", 1)
            + struct.pack("<I", codecs_mask) + struct.pack("<H", preferred_frame_ms) + b"\x00\x00")


def decode_challenge(p: bytes) -> dict:
    if len(p) < 16 + 16 + 4 + 1:
        raise ProtocolError(ERR_BAD_FRAME, "CHALLENGE incompleto")
    nonce = p[0:16]
    salt = p[16:32]
    iterations = struct.unpack_from("<I", p, 32)[0]
    transport = p[36]
    device_name, off = unpack_str16(p, 37, 64)
    android_version, off = unpack_str16(p, off, 64)
    if off + 4 + 1 + 4 + 2 + 2 > len(p):
        raise ProtocolError(ERR_BAD_FRAME, "CHALLENGE incompleto")
    native_rate = struct.unpack_from("<I", p, off)[0]
    max_bits = p[off + 4]
    codecs_mask = struct.unpack_from("<I", p, off + 5)[0]
    max_frame_ms = struct.unpack_from("<H", p, off + 9)[0]
    return {
        "nonce": nonce, "salt": salt, "iterations": iterations, "transport": transport,
        "device_name": device_name, "android_version": android_version,
        "native_sample_rate": native_rate, "max_pcm_bits": max_bits,
        "codecs_mask": codecs_mask, "max_frame_ms": max_frame_ms,
    }


def encode_start(codec: int, frame_ms: int, sample_rate: int, channels: int = 1,
                 flags: int = START_FLAG_ALLOW_FALLBACK) -> bytes:
    return struct.pack("<BHIBBH", codec, frame_ms, sample_rate, channels, flags, 0)


def decode_config(p: bytes) -> dict:
    if len(p) < 25:
        raise ProtocolError(ERR_BAD_FRAME, "CONFIG incompleto")
    (session_id, codec, rate, channels, bits, frame_ms, spf, payload_bytes, bitrate,
     transport, flags, _reserved) = struct.unpack_from("<IBIBBHHHIBBH", p, 0)
    return {
        "session_id": session_id, "codec": codec, "sample_rate": rate, "channels": channels,
        "bits_per_sample": bits, "frame_ms": frame_ms, "samples_per_frame": spf,
        "payload_bytes": payload_bytes, "bitrate_bps": bitrate, "transport": transport, "flags": flags,
    }


def decode_stats(p: bytes) -> dict:
    if len(p) < 36:
        raise ProtocolError(ERR_BAD_FRAME, "STATS incompleto")
    (session_id, cap, sent, dropped, nbytes, level, peak, flags, queue_ms,
     uptime_ms) = struct.unpack_from("<IIIIQhhHHI", p, 0)
    return {
        "session_id": session_id, "frames_captured": cap, "frames_sent": sent,
        "frames_dropped": dropped, "bytes_sent": nbytes, "level_dbfs": level / 100.0,
        "peak_dbfs": peak / 100.0, "flags": flags, "queue_ms": queue_ms, "uptime_ms": uptime_ms,
    }


def decode_error(p: bytes) -> str:
    if len(p) < 4:
        return "ERROR malformado"
    code = struct.unpack_from("<H", p, 0)[0]
    msg, _ = unpack_str16(p, 2, 200)
    return f"ERROR {code}: {msg}"


def now_us() -> int:
    return time.monotonic_ns() // 1000


# ---------------------------------------------------------------------------
# Códec IMA ADPCM (idéntico a Codecs.kt)
# ---------------------------------------------------------------------------
INDEX_TABLE = [-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8]
STEP_TABLE = [
    7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31,
    34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143,
    157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658,
    724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024,
    3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
    15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
]


def ima_adpcm_decode_block(block: bytes, samples: int) -> bytes:
    """Decodifica un bloque IMA ADPCM (cabecera 4 B + nibbles) a PCM16 LE."""
    if samples < 2 or len(block) < 4 + samples // 2:
        raise ProtocolError(ERR_BAD_FRAME, "bloque ADPCM inválido")
    predictor = struct.unpack_from("<h", block, 0)[0]
    index = block[2]
    if index > 88:
        index = 88
    out = array("h", [0]) * samples
    out[0] = predictor
    k = 1
    while k < samples:
        n = k - 1
        raw = block[4 + (n >> 1)]
        nibble = (raw & 0x0F) if (n & 1) == 0 else ((raw >> 4) & 0x0F)
        step = STEP_TABLE[index]
        diffq = step >> 3
        if nibble & 4:
            diffq += step
        if nibble & 2:
            diffq += step >> 1
        if nibble & 1:
            diffq += step >> 2
        if nibble & 8:
            predictor -= diffq
        else:
            predictor += diffq
        if predictor > 32767:
            predictor = 32767
        elif predictor < -32768:
            predictor = -32768
        index += INDEX_TABLE[nibble & 7]
        if index < 0:
            index = 0
        elif index > 88:
            index = 88
        out[k] = predictor
        k += 1
    if sys.byteorder == "big":
        out.byteswap()
    return out.tobytes()


def pcm24_to_pcm16(data: bytes) -> bytes:
    """Convierte PCM24 empaquetado LE a PCM16 (solo para reproducción opcional)."""
    n = len(data) // 3
    out = array("h", [0]) * n
    for i in range(n):
        v = data[i * 3] | (data[i * 3 + 1] << 8) | (data[i * 3 + 2] << 16)
        if v & 0x800000:
            v -= 0x1000000
        out[i] = max(-32768, min(32767, v >> 8))
    if sys.byteorder == "big":
        out.byteswap()
    return out.tobytes()


# ---------------------------------------------------------------------------
# Transportes
# ---------------------------------------------------------------------------
class WinsockBluetoothSocket:
    """Socket RFCOMM de Windows vía ws2_32 (ctypes). Experimental, sin verificar en hardware."""

    def __init__(self, mac: str, channel: int):
        import ctypes
        import ctypes.wintypes as wt
        self._ct = ctypes
        self._ws2 = ctypes.WinDLL("ws2_32", use_last_error=True)

        class WSADATA(ctypes.Structure):
            _fields_ = [("wVersion", wt.WORD), ("wHighVersion", wt.WORD),
                        ("szDescription", ctypes.c_char * 257), ("szSystemStatus", ctypes.c_char * 129),
                        ("iMaxSockets", wt.USHORT), ("iMaxUdpDg", wt.USHORT),
                        ("lpVendorInfo", ctypes.c_char_p)]

        wsa = WSADATA()
        rc = self._ws2.WSAStartup(0x0202, ctypes.byref(wsa))
        if rc != 0:
            raise OSError(f"WSAStartup falló: {rc}")

        AF_BLUETOOTH, SOCK_STREAM, BTHPROTO_RFCOMM = 32, 1, 3

        class SOCKADDR_BTH(ctypes.Structure):
            _fields_ = [("addressFamily", wt.USHORT), ("btAddr", ctypes.c_ulonglong),
                        ("serviceClassId", ctypes.c_ubyte * 16), ("port", wt.ULONG),
                        ("device", ctypes.c_ulonglong)]

        s = self._ws2.socket(AF_BLUETOOTH, SOCK_STREAM, BTHPROTO_RFCOMM)
        if s == -1 or s == 0xFFFFFFFFFFFFFFFF:
            raise OSError(ctypes.get_last_error(), "no se pudo crear socket Bluetooth")
        self._sock = ctypes.c_void_p(s)
        addr = SOCKADDR_BTH()
        addr.addressFamily = AF_BLUETOOTH
        addr.btAddr = int(mac.replace(":", "").replace("-", ""), 16)
        addr.port = channel
        rc = self._ws2.connect(self._sock, ctypes.byref(addr), ctypes.sizeof(addr))
        if rc != 0:
            err = ctypes.get_last_error()
            self._ws2.closesocket(self._sock)
            raise OSError(err, f"connect RFCOMM falló (canal {channel}); ¿teléfono emparejado y app escuchando?")
        self._closed = False

    def settimeout(self, seconds):
        ms = max(1, int(seconds * 1000))
        val = self._ct.c_ulong(ms)
        # SOL_SOCKET = 0xffff, SO_RCVTIMEO = 0x1006
        self._ws2.setsockopt(self._sock, 0xFFFF, 0x1006, self._ct.byref(val), self._ct.sizeof(val))

    def recv(self, n):
        buf = self._ct.create_string_buffer(n)
        r = self._ws2.recv(self._sock, buf, n, 0)
        if r == -1 or r == 0xFFFFFFFFFFFFFFFF:
            err = self._ct.get_last_error()
            if err in (10060, 10035):  # WSAETIMEDOUT / WSAEWOULDBLOCK
                raise socket.timeout("timeout")
            raise OSError(err, "recv falló")
        if r == 0:
            return b""
        return buf.raw[:r]

    def sendall(self, data):
        view = memoryview(data)
        sent = 0
        while sent < len(view):
            chunk = bytes(view[sent:])
            r = self._ws2.send(self._sock, chunk, len(chunk), 0)
            if r == -1 or r == 0xFFFFFFFFFFFFFFFF:
                raise OSError(self._ct.get_last_error(), "send falló")
            sent += r

    def close(self):
        if not self._closed:
            self._closed = True
            try:
                self._ws2.closesocket(self._sock)
            except Exception:
                pass


def open_usb(args):
    if args.adb:
        adb = shutil.which("adb")
        if not adb:
            raise ConnectionLost("adb no está en el PATH. Instala Android Platform Tools o usa --no-adb si ya hiciste el reenvío.")
        r = subprocess.run([adb, "reverse", "tcp:%d" % args.port, "tcp:%d" % args.port],
                           capture_output=True, text=True)
        if r.returncode != 0:
            raise ConnectionLost("adb reverse falló: " + (r.stderr or r.stdout).strip()
                                 + "\n  Comprueba: cable USB de datos, Depuración USB activa y PC autorizado (acepta el diálogo RSA).")
    sock = socket.create_connection((args.host, args.port), timeout=5)
    try:
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    except Exception:
        pass
    return sock


def open_bt(args):
    if not args.bt:
        raise ConnectionLost("Debes indicar --bt AA:BB:CC:DD:EE:FF")
    if sys.platform.startswith("win"):
        return WinsockBluetoothSocket(args.bt, args.bt_channel)
    if hasattr(socket, "AF_BLUETOOTH"):
        s = socket.socket(socket.AF_BLUETOOTH, socket.SOCK_STREAM, socket.BTPROTO_RFCOMM)
        s.settimeout(10)
        s.connect((args.bt, args.bt_channel))
        return s
    raise ConnectionLost("Este sistema no permite sockets Bluetooth RFCOMM en Python.")


def open_transport(args):
    return open_usb(args) if args.transport == "usb" else open_bt(args)


# ---------------------------------------------------------------------------
# Handshake
# ---------------------------------------------------------------------------
def handshake(sock, pin: str, client_name: str) -> dict:
    sock.settimeout(10.0)
    send_frame(sock, T_HELLO, encode_hello(client_name))
    while True:
        fr = read_frame(sock)
        if fr is None:
            raise ConnectionLost("el teléfono cerró durante el saludo")
        t, _flags, _seq, payload = fr
        if t == T_ERROR:
            raise ProtocolError(ERR_INTERNAL, decode_error(payload))
        if t == T_CHALLENGE:
            break
        if t == T_AUTH_FAIL:
            raise AuthError("autenticación rechazada")
    ch = decode_challenge(payload)
    key = hashlib.pbkdf2_hmac("sha256", pin.encode("utf-8"), ch["salt"], ch["iterations"], dklen=32)
    mac = hmac.new(key, b"MPS1-AUTH-RECEIVER" + ch["nonce"], hashlib.sha256).digest()
    send_frame(sock, T_AUTH, mac)
    while True:
        fr = read_frame(sock)
        if fr is None:
            raise ConnectionLost("el teléfono cerró durante la autenticación")
        t, _flags, _seq, payload = fr
        if t == T_AUTH_FAIL:
            code = payload[0] if payload else 0
            msg, _ = unpack_str16(payload, 1, 128) if len(payload) >= 3 else ("", 0)
            raise AuthError(msg or f"código de emparejamiento incorrecto (código {code})")
        if t == T_ERROR:
            raise ProtocolError(ERR_INTERNAL, decode_error(payload))
        if t == T_AUTH_OK:
            if len(payload) < 36:
                raise ProtocolError(ERR_BAD_FRAME, "AUTH_OK incompleto")
            server_mac = payload[0:32]
            expected = hmac.new(key, b"MPS1-AUTH-SERVER" + ch["nonce"], hashlib.sha256).digest()
            if not hmac.compare_digest(server_mac, expected):
                raise AuthError("la prueba del servidor no coincide: ¿PIN incorrecto o equipo intermedio?")
            return ch
    # noqa


# ---------------------------------------------------------------------------
# Reproducción opcional (sounddevice)
# ---------------------------------------------------------------------------
class Player:
    def __init__(self, samplerate: int, device):
        self.stream = None
        try:
            import sounddevice as sd  # type: ignore
        except Exception:
            print("[audio] sounddevice no está instalado: solo se guardará el WAV.")
            print("        Instálalo con:  pip install sounddevice")
            return
        try:
            self.stream = sd.RawOutputStream(samplerate=samplerate, channels=1, dtype="int16",
                                             device=device, latency="low")
            self.stream.start()
            print(f"[audio] Reproduciendo en tiempo real ({samplerate} Hz, mono, int16).")
        except Exception as e:
            print(f"[audio] No se pudo abrir la salida de audio: {e}")
            self.stream = None

    def write(self, pcm16: bytes):
        if self.stream is not None:
            try:
                self.stream.write(pcm16)
            except Exception as e:
                print(f"[audio] Error de reproducción: {e}")
                self.stream = None

    def close(self):
        if self.stream is not None:
            try:
                self.stream.stop()
                self.stream.close()
            except Exception:
                pass
            self.stream = None


# ---------------------------------------------------------------------------
# Sesión de streaming
# ---------------------------------------------------------------------------
class Session:
    def __init__(self, sock, args, session_index: int, deadline: float | None):
        self.sock = sock
        self.args = args
        self.session_index = session_index
        self.deadline = deadline
        self.cfg = None
        self.wav = None
        self.wav_path = None
        self.player = None
        self.frames = 0
        self.frames_lost = 0
        self.bytes_written = 0
        self.last_seq = -1
        self.first_ts_us = None
        self.last_rx = time.monotonic()
        self.last_ping = 0.0
        self.rtt_us = None
        self.last_print = 0.0
        self.last_stats = None
        self.phase = "esperando CONFIG"

    def configure(self, cfg: dict):
        if self.cfg is not None:
            # CONFIG duplicado (reenvío idempotente del teléfono): ignorar.
            return
        if cfg["channels"] != 1:
            raise ProtocolError(ERR_UNSUPPORTED_CODEC, "solo mono")
        expected_payload = self._expected_payload(cfg)
        if cfg["payload_bytes"] != expected_payload:
            raise ProtocolError(ERR_BAD_FRAME, f"payload_bytes incoherente: {cfg['payload_bytes']} != {expected_payload}")
        self.cfg = cfg
        self.decoder = None
        out = self.args.out_file
        if self.session_index > 1:
            root, ext = os.path.splitext(out)
            out = f"{root}_s{self.session_index}{ext or '.wav'}"
        self.wav_path = out
        os.makedirs(os.path.dirname(os.path.abspath(out)) or ".", exist_ok=True)
        self.wav = wave.open(out, "wb")
        sampwidth = 3 if cfg["codec"] == CODEC_PCM24 else 2
        self.wav.setnchannels(1)
        self.wav.setsampwidth(sampwidth)
        self.wav.setframerate(cfg["sample_rate"])
        if self.args.play:
            self.player = Player(cfg["sample_rate"], self.args.device)
        print(f"[stream] Formato real: {CODEC_NAMES.get(cfg['codec'], '?')} · {cfg['sample_rate']} Hz · "
              f"mono · frame {cfg['frame_ms']} ms ({cfg['samples_per_frame']} muestras) · "
              f"{cfg['payload_bytes']} B/frame · {cfg['bitrate_bps'] / 1000:.0f} kbps")
        print(f"[stream] Grabando en: {out}")
        self.phase = "recibiendo"

    @staticmethod
    def _expected_payload(cfg):
        codec, spf = cfg["codec"], cfg["samples_per_frame"]
        if codec == CODEC_PCM16:
            return spf * 2
        if codec == CODEC_PCM24:
            return spf * 3
        if codec == CODEC_IMA_ADPCM:
            return 4 + spf // 2
        return -1

    def handle_audio(self, seq: int, payload: bytes):
        cfg = self.cfg
        if cfg is None:
            return
        if len(payload) != 8 + cfg["payload_bytes"]:
            raise ProtocolError(ERR_BAD_FRAME, "longitud de AUDIO inválida")
        ts_us = struct.unpack_from("<Q", payload, 0)[0]
        encoded = payload[8:]
        if self.first_ts_us is None:
            self.first_ts_us = ts_us
        if self.last_seq < 0:
            if seq != 0:
                self.frames_lost += seq
        elif seq != self.last_seq + 1:
            self.frames_lost += max(0, seq - self.last_seq - 1)
        self.last_seq = seq
        codec = cfg["codec"]
        if codec == CODEC_PCM16:
            pcm = encoded
        elif codec == CODEC_PCM24:
            pcm = encoded
        elif codec == CODEC_IMA_ADPCM:
            pcm = ima_adpcm_decode_block(encoded, cfg["samples_per_frame"])
        else:
            raise ProtocolError(ERR_UNSUPPORTED_CODEC, f"códec desconocido {codec}")
        self.wav.writeframesraw(pcm)
        self.bytes_written += len(pcm)
        if self.player is not None:
            self.player.write(pcm if codec != CODEC_PCM24 else pcm24_to_pcm16(pcm))
        self.frames += 1

    def handle_stats(self, payload: bytes):
        try:
            st = decode_stats(payload)
        except ProtocolError:
            return
        self.last_stats = st
        now = time.monotonic()
        if now - self.last_print >= 1.0:
            self.last_print = now
            lat = ""
            if self.rtt_us is not None and self.cfg is not None:
                est = self.rtt_us / 2000.0 + self.cfg["frame_ms"] + st["queue_ms"]
                lat = f" · latencia≈{est:.0f} ms"
            print(f"[estado] nivel {st['level_dbfs']:.1f} dBFS · pico {st['peak_dbfs']:.1f} dBFS · "
                  f"enviados {st['frames_sent']} · perdidos {st['frames_dropped']} · cola {st['queue_ms']} ms{lat}")

    def run(self):
        self.sock.settimeout(1.0)
        while True:
            now = time.monotonic()
            if self.deadline is not None and now >= self.deadline:
                self.graceful_stop()
                return "finished"
            if now - self.last_rx > SESSION_TIMEOUT:
                raise ConnectionLost("sin tramas del teléfono durante 6 s")
            if now - self.last_ping >= PING_INTERVAL:
                self.last_ping = now
                send_frame(self.sock, T_PING, struct.pack("<IQ", 0, now_us()))
            try:
                fr = read_frame(self.sock)
            except socket.timeout:
                continue
            if fr is None:
                raise ConnectionLost("el teléfono cerró la conexión")
            self.last_rx = time.monotonic()
            t, _flags, seq, payload = fr
            if t == T_AUDIO:
                self.handle_audio(seq, payload)
            elif t == T_CONFIG:
                self.configure(decode_config(payload))
            elif t == T_STATS:
                self.handle_stats(payload)
            elif t == T_PING:
                if len(payload) >= 12:
                    pid, ts = struct.unpack_from("<IQ", payload, 0)
                    send_frame(self.sock, T_PONG, struct.pack("<IQQ", pid, ts, now_us()))
            elif t == T_PONG:
                if len(payload) >= 20:
                    _pid, echo, _resp = struct.unpack_from("<IQQ", payload, 0)
                    rtt = now_us() - echo
                    if 0 <= rtt < 5_000_000:
                        self.rtt_us = rtt
            elif t == T_STOPPED:
                print("[stream] El teléfono confirmó STOP.")
                return "stopped"
            elif t == T_ERROR:
                print("[error] " + decode_error(payload))
                return "error"
            elif t == T_BYE:
                return "bye"
            elif t == T_AUTH_FAIL:
                raise AuthError("autenticación rechazada")
            else:
                # Tipos desconocidos: ignorar (compatibilidad futura).
                pass

    def graceful_stop(self):
        try:
            send_frame(self.sock, T_STOP)
            self.sock.settimeout(1.5)
            t0 = time.monotonic()
            while time.monotonic() - t0 < 1.5:
                fr = read_frame(self.sock)
                if fr is None:
                    break
                if fr[0] == T_STOPPED:
                    break
            send_frame(self.sock, T_BYE)
        except Exception:
            pass

    def close(self):
        if self.wav is not None:
            try:
                self.wav.close()
            except Exception:
                pass
            self.wav = None
            dur = (self.frames * self.cfg["frame_ms"] / 1000.0) if self.cfg else 0.0
            print(f"[resumen] {self.frames} frames recibidos · {self.frames_lost} perdidos · "
                  f"{dur:.2f} s de audio · WAV: {self.wav_path}")
        if self.player is not None:
            self.player.close()
            self.player = None


# ---------------------------------------------------------------------------
# Programa principal
# ---------------------------------------------------------------------------
def parse_args(argv=None):
    p = argparse.ArgumentParser(
        description="MicroPC Studio Receiver: recibe el micrófono del teléfono por USB (adb) o Bluetooth.",
        formatter_class=argparse.ArgumentDefaultsHelpFormatter)
    p.add_argument("--pin", required=True, help="código de 6 dígitos que muestra la app")
    p.add_argument("--transport", choices=["usb", "bt"], default="usb")
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--port", type=int, default=DEFAULT_PORT)
    p.add_argument("--bt", help="dirección MAC del teléfono (para --transport bt)")
    p.add_argument("--bt-channel", type=int, default=1, help="canal RFCOMM (experimental)")
    p.add_argument("--adb", dest="adb", action="store_true", default=(os.name == "nt"),
                   help="ejecutar 'adb reverse' antes de conectar (por defecto en Windows)")
    p.add_argument("--no-adb", dest="adb", action="store_false")
    p.add_argument("--out-file", default="micropc_" + datetime.now().strftime("%Y%m%d_%H%M%S") + ".wav")
    p.add_argument("--codec", choices=["auto", "pcm16", "pcm24", "adpcm"], default="auto")
    p.add_argument("--frame-ms", type=int, default=0)
    p.add_argument("--rate", type=int, default=0)
    p.add_argument("--duration", type=float, default=0.0, help="segundos antes de detenerse (0 = sin límite)")
    p.add_argument("--once", action="store_true", help="no reconectar si se pierde la conexión")
    p.add_argument("--play", action="store_true", help="reproducir en tiempo real (requiere sounddevice)")
    p.add_argument("--device", type=int, default=None, help="índice de dispositivo de salida para --play")
    p.add_argument("--client-name", default="MicroPC Receiver")
    return p.parse_args(argv)


CODEC_ARG = {"auto": CODEC_AUTO, "pcm16": CODEC_PCM16, "pcm24": CODEC_PCM24, "adpcm": CODEC_IMA_ADPCM}


def main(argv=None) -> int:
    args = parse_args(argv)
    pin = args.pin.strip()
    if not (len(pin) == 6 and pin.isdigit()):
        print("[error] El PIN debe tener 6 dígitos (el que muestra la app).")
        return 2
    if args.transport == "bt" and not args.bt:
        print("[error] Debes indicar la MAC del teléfono con --bt AA:BB:CC:DD:EE:FF")
        return 2
    deadline = time.monotonic() + args.duration if args.duration > 0 else None
    print("MicroPC Studio Receiver · protocolo v1")
    print(f"Transporte: {'USB (adb/TCP ' + args.host + ':' + str(args.port) + ')' if args.transport == 'usb' else 'Bluetooth RFCOMM ' + str(args.bt)}")
    session_index = 0
    exit_code = 0
    while True:
        sock = None
        session = None
        try:
            sock = open_transport(args)
            ch = handshake(sock, pin, args.client_name)
            session_index += 1
            print(f"[conectado] {ch['device_name']} · {ch['android_version']} · sesión #{session_index} · "
                  f"transporte={'USB' if ch['transport'] == 1 else 'Bluetooth'}")
            print(f"[capacidades] {ch['native_sample_rate']} Hz · PCM máx {ch['max_pcm_bits']} bits · "
                  f"códecs máscara 0x{ch['codecs_mask']:X}")
            send_frame(sock, T_START, encode_start(CODEC_ARG[args.codec], args.frame_ms, args.rate))
            session = Session(sock, args, session_index, deadline)
            outcome = session.run()
            if outcome == "finished":
                break
            if outcome in ("stopped", "bye"):
                break
            raise ConnectionLost("sesión finalizada por el teléfono")
        except AuthError as e:
            print(f"[auth] {e}")
            print("       Verifica el PIN que muestra la pantalla del teléfono. Si falla 3 veces, la app bloquea la escucha y genera un PIN nuevo.")
            exit_code = 2
            break
        except ProtocolError as e:
            print(f"[protocolo] {e}")
            exit_code = 4
            break
        except (ConnectionLost, OSError, socket.timeout) as e:
            print(f"[conexión] {e}")
            if args.once or (deadline is not None and time.monotonic() >= deadline):
                exit_code = 3
                break
            print("[reconexión] Reintentando en 1 s… (Ctrl+C para salir)")
            time.sleep(1.0)
            continue
        except KeyboardInterrupt:
            print("\n[usuario] Interrumpido.")
            break
        finally:
            if session is not None:
                session.close()
            if sock is not None:
                try:
                    sock.close()
                except Exception:
                    pass
    print("MicroPC Studio Receiver finalizado.")
    return exit_code


if __name__ == "__main__":
    sys.exit(main())
