"""Dump the string pools of a binary AndroidManifest.xml and a classes.dex."""
import struct
import sys
from pathlib import Path


def uleb128(data: bytes, pos: int) -> tuple[int, int]:
    result = shift = 0
    while True:
        byte = data[pos]
        pos += 1
        result |= (byte & 0x7F) << shift
        if byte < 0x80:
            return result, pos
        shift += 7


def dex_strings(data: bytes) -> list[str]:
    count, offset = struct.unpack_from("<II", data, 0x38)
    out = []
    for i in range(count):
        (str_off,) = struct.unpack_from("<I", data, offset + i * 4)
        _, pos = uleb128(data, str_off)
        end = data.index(b"\x00", pos)
        out.append(data[pos:end].decode("utf-8", errors="replace"))
    return out


def axml_strings(data: bytes) -> list[str]:
    pos = 8
    chunk_type, header_size, chunk_size = struct.unpack_from("<HHI", data, pos)
    count, _, flags, strings_start, _ = struct.unpack_from("<IIIII", data, pos + 8)
    utf8 = bool(flags & 0x100)
    offsets = struct.unpack_from(f"<{count}I", data, pos + header_size)
    base = pos + strings_start
    out = []
    for off in offsets:
        p = base + off
        if utf8:
            _, p = (data[p], p + 1) if data[p] < 0x80 else (None, p + 2)
            n = data[p]
            p += 1 if n < 0x80 else 2
            if n >= 0x80:
                n = ((n & 0x7F) << 8) | data[p - 1]
            out.append(data[p:p + n].decode("utf-8", errors="replace"))
        else:
            (n,) = struct.unpack_from("<H", data, p)
            out.append(data[p + 2:p + 2 + n * 2].decode("utf-16-le", errors="replace"))
    return out


if __name__ == "__main__":
    root = Path(sys.argv[1])
    print("=== AndroidManifest strings ===")
    for s in axml_strings((root / "AndroidManifest.xml").read_bytes()):
        print(s)
    print("=== dex strings ===")
    for s in dex_strings((root / "classes.dex").read_bytes()):
        print(s)
