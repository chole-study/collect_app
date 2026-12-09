"""Print manifest strings that mention oura, plus zip compression of the manifest."""
import struct
import sys
import zipfile
from pathlib import Path


def axml_strings(data: bytes) -> tuple[bool, list[str]]:
    pos = 8
    _chunk_type, header_size, _chunk_size = struct.unpack_from("<HHI", data, pos)
    count, _style_count, flags, strings_start, _styles_start = struct.unpack_from("<IIIII", data, pos + 8)
    utf8 = bool(flags & 0x100)
    offsets = struct.unpack_from(f"<{count}I", data, pos + header_size)
    base = pos + strings_start
    out: list[str] = []
    for off in offsets:
        p = base + off
        if utf8:
            # char length, then byte length; both uleb-ish single or two bytes
            if data[p] & 0x80:
                p += 2
            else:
                p += 1
            n = data[p]
            p += 1
            if n & 0x80:
                n = ((n & 0x7F) << 8) | data[p]
                p += 1
            out.append(data[p : p + n].decode("utf-8", "replace"))
        else:
            (n,) = struct.unpack_from("<H", data, p)
            out.append(data[p + 2 : p + 2 + n * 2].decode("utf-16-le", "replace"))
    return utf8, out


def main() -> None:
    root = Path(sys.argv[1])
    apks = list((root / "android" / "capture").glob("*.apk"))
    apks.append(root / "android" / "exporter" / "OuraCaptureExporter_0.1.0.apk")
    for apk in apks:
        with zipfile.ZipFile(apk) as archive:
            info = archive.getinfo("AndroidManifest.xml")
            data = archive.read("AndroidManifest.xml")
        utf8, strings = axml_strings(data)
        print(f"\n== {apk.name} compress={info.compress_type} utf8={utf8} strings={len(strings)} ==")
        for text in strings:
            lower = text.lower()
            if "oura" in lower or "codex" in lower or "capture" in lower:
                if len(text) < 200:
                    print(" ", repr(text))


if __name__ == "__main__":
    main()
