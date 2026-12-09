"""Walk a binary AndroidManifest and print attributes whose values mention oura."""
import struct
import sys
import zipfile
from pathlib import Path

RES_STRING_POOL = 0x0001
RES_XML_START_NAMESPACE = 0x0100
RES_XML_END_NAMESPACE = 0x0101
RES_XML_START_ELEMENT = 0x0102
RES_XML_END_ELEMENT = 0x0103
RES_XML_CDATA = 0x0104
TYPE_STRING = 0x03


def align4(n: int) -> int:
    return (n + 3) & ~3


def read_string_pool(data: bytes, pos: int) -> tuple[list[str], int]:
    chunk_type, header_size, chunk_size = struct.unpack_from("<HHI", data, pos)
    if chunk_type != RES_STRING_POOL:
        raise ValueError(f"expected string pool at {pos:#x}, got {chunk_type:#x}")
    count, _styles, flags, strings_start, _styles_start = struct.unpack_from("<IIIII", data, pos + 8)
    utf8 = bool(flags & 0x100)
    offsets = struct.unpack_from(f"<{count}I", data, pos + header_size)
    base = pos + strings_start
    strings: list[str] = []
    for off in offsets:
        p = base + off
        if utf8:
            if data[p] & 0x80:
                p += 2
            else:
                p += 1
            n = data[p]
            p += 1
            if n & 0x80:
                n = ((n & 0x7F) << 8) | data[p]
                p += 1
            strings.append(data[p : p + n].decode("utf-8", "replace"))
        else:
            (n,) = struct.unpack_from("<H", data, p)
            strings.append(data[p + 2 : p + 2 + n * 2].decode("utf-16-le", "replace"))
    return strings, pos + chunk_size


def s(strings: list[str], idx: int) -> str:
    if idx == 0xFFFFFFFF or idx < 0:
        return ""
    return strings[idx]


def walk(data: bytes) -> None:
    if struct.unpack_from("<H", data, 0)[0] != 0x0003:
        raise ValueError("not an XML resource")
    _type, header_size, file_size = struct.unpack_from("<HHI", data, 0)
    strings, pos = read_string_pool(data, header_size)
    # skip resource map if present
    while pos + 8 <= file_size:
        chunk_type, chunk_header, chunk_size = struct.unpack_from("<HHI", data, pos)
        if chunk_type == 0x0180:  # resource map
            pos += chunk_size
            continue
        break
    stack: list[str] = []
    while pos + 8 <= file_size:
        chunk_type, chunk_header, chunk_size = struct.unpack_from("<HHI", data, pos)
        if chunk_type == RES_XML_START_ELEMENT:
            line, comment, ns, name, attr_start, attr_size, attr_count, id_idx, class_idx, style_idx = struct.unpack_from(
                "<IIIIHHHHHH", data, pos + 8
            )
            elem = s(strings, name)
            stack.append(elem)
            attrs = []
            attr_pos = pos + chunk_header + attr_start
            for _ in range(attr_count):
                _ans, aname, _raw, _value_size, _res0, data_type, data_value = struct.unpack_from("<IIIHBBI", data, attr_pos)
                attr_name = s(strings, aname)
                if data_type == TYPE_STRING:
                    value = s(strings, data_value)
                else:
                    value = f"@{data_type}:{data_value}"
                attrs.append(f"{attr_name}={value}")
                attr_pos += attr_size or 20
            if elem in ("manifest", "application", "permission", "uses-permission", "provider"):
                shown = [
                    item
                    for item in attrs
                    if item.startswith(("name=", "authorities=", "permission=", "label=", "protectionLevel=", "package="))
                    or "oura" in item.lower()
                    or "codex" in item.lower()
                ]
                if elem == "manifest" or shown:
                    print(f"{'/'.join(stack)}: {'; '.join(shown)}")
        elif chunk_type == RES_XML_END_ELEMENT:
            if stack:
                stack.pop()
        pos += chunk_size


def main() -> None:
    apk = Path(sys.argv[1])
    with zipfile.ZipFile(apk) as archive:
        data = archive.read("AndroidManifest.xml")
    print("==", apk.name)
    walk(data)


if __name__ == "__main__":
    main()
