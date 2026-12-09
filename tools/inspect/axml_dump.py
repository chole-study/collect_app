"""Minimal binary AndroidManifest.xml (AXML) parser (stdlib only, read-only).

Usage: python -B axml_dump.py <apk> [--all] [--grep SUBSTR ...]
Default: prints <permission>, <provider>, <package>/<manifest> header, and any element
mentioning the capture authority/permission. --all dumps the whole manifest as indented XML.
"""
import struct
import sys
import zipfile

# android.R.attr resource ids -> names (subset; others shown as 0x........)
ATTR = {
    0x01010001: "label", 0x01010002: "icon", 0x01010003: "name", 0x01010006: "permission",
    0x01010007: "readPermission", 0x01010008: "writePermission", 0x01010009: "protectionLevel",
    0x0101000A: "permissionGroup", 0x0101000E: "enabled", 0x01010010: "exported",
    0x01010011: "process", 0x01010013: "multiprocess", 0x01010014: "syncable",
    0x01010018: "authorities", 0x0101001A: "initOrder", 0x0101001B: "grantUriPermissions",
    0x0101002A: "path", 0x0101002B: "pathPrefix", 0x0101002C: "pathPattern",
    0x0101021B: "versionCode", 0x0101021C: "versionName", 0x0101020C: "minSdkVersion",
    0x01010270: "targetSdkVersion", 0x01010505: "directBootAware",
}
PROT_BASE = {0: "normal", 1: "dangerous", 2: "signature", 3: "signatureOrSystem"}
PROT_FLAGS = {
    0x10: "privileged", 0x20: "system", 0x40: "development", 0x80: "appop", 0x100: "pre23",
    0x200: "installer", 0x400: "verifier", 0x800: "preinstalled", 0x1000: "setup",
    0x2000: "instant", 0x4000: "runtime", 0x8000: "oem", 0x10000: "vendorPrivileged",
    0x20000: "textClassifier", 0x40000: "wellbeing", 0x80000: "documenter",
    0x100000: "configurator", 0x200000: "incidentReportApprover", 0x400000: "appPredictor",
    0x800000: "module", 0x1000000: "companion", 0x2000000: "retailDemo",
    0x4000000: "recents", 0x8000000: "knownSigner",
}


def decode_protection(v):
    base = PROT_BASE.get(v & 0xF, "?%d" % (v & 0xF))
    flags = [n for bit, n in PROT_FLAGS.items() if v & bit]
    return "0x%x = %s%s" % (v, base, ("|" + "|".join(flags)) if flags else "")


def parse_string_pool(d, off):
    typ, hsize, size = struct.unpack_from("<HHI", d, off)
    count, style_count, flags, s_start, _ = struct.unpack_from("<IIIII", d, off + 8)
    utf8 = bool(flags & 0x100)
    offs = struct.unpack_from("<%dI" % count, d, off + hsize)
    base = off + s_start
    out = []
    for o in offs:
        p = base + o
        if utf8:
            n = d[p]; p += 1
            if n & 0x80:
                n = ((n & 0x7F) << 8) | d[p]; p += 1
            bl = d[p]; p += 1
            if bl & 0x80:
                bl = ((bl & 0x7F) << 8) | d[p]; p += 1
            out.append(d[p:p + bl].decode("utf-8", "replace"))
        else:
            n = struct.unpack_from("<H", d, p)[0]; p += 2
            if n & 0x8000:
                n = ((n & 0x7FFF) << 16) | struct.unpack_from("<H", d, p)[0]; p += 2
            out.append(d[p:p + 2 * n].decode("utf-16-le", "replace"))
    return out


def parse(d):
    pos = 8
    strings, resmap, events = [], [], []
    ns_map = {}
    while pos < len(d):
        typ, hsize, size = struct.unpack_from("<HHI", d, pos)
        if typ == 0x0001:
            strings = parse_string_pool(d, pos)
        elif typ == 0x0180:
            resmap = struct.unpack_from("<%dI" % ((size - hsize) // 4), d, pos + hsize)
        elif typ == 0x0100:
            prefix, uri = struct.unpack_from("<ii", d, pos + 16)
            ns_map[strings[uri]] = strings[prefix]
        elif typ == 0x0102:
            ns, name, a_start, a_size, a_count = struct.unpack_from("<iiHHH", d, pos + 16)
            attrs = []
            ap = pos + 16 + a_start
            for i in range(a_count):
                ans, aname, araw, vsize, res0, vtype, vdata = struct.unpack_from("<iiiHBBI", d, ap)
                nm = strings[aname] if 0 <= aname < len(strings) else "?"
                rid = resmap[aname] if aname < len(resmap) else 0
                if not nm:  # obfuscated/stripped attr names: fall back to resource id table
                    nm = ATTR.get(rid, "attr_0x%08x" % rid)
                if vtype == 0x03:
                    val = strings[vdata]
                elif vtype == 0x12:
                    val = "true" if vdata else "false"
                elif vtype in (0x10, 0x11):
                    val = ("0x%x" % vdata) if vtype == 0x11 else str(struct.unpack("<i", struct.pack("<I", vdata))[0])
                elif vtype == 0x01:
                    val = "@0x%08x" % vdata
                else:
                    val = "type0x%x:0x%x" % (vtype, vdata)
                if araw >= 0 and vtype != 0x03:
                    val = val + " (raw=%s)" % strings[araw]
                attrs.append({"name": nm, "rid": rid, "type": vtype, "data": vdata, "value": val})
                ap += a_size
            events.append(("start", strings[name], attrs))
        elif typ == 0x0103:
            name = struct.unpack_from("<i", d, pos + 20)[0]
            events.append(("end", strings[name], None))
        pos += size
    return events


def load_manifest(apk):
    with zipfile.ZipFile(apk) as z:
        return z.read("AndroidManifest.xml")


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 1
    apk = sys.argv[1]
    show_all = "--all" in sys.argv
    greps = [sys.argv[i + 1] for i, a in enumerate(sys.argv) if a == "--grep" and i + 1 < len(sys.argv)]
    ev = parse(load_manifest(apk))
    depth = 0
    stack = []
    for kind, name, attrs in ev:
        if kind == "start":
            stack.append(name)
            line = "  " * (len(stack) - 1) + "<%s " % name + " ".join("%s=%s" % (a["name"], a["value"]) for a in attrs) + ">"
            interesting = name in ("manifest", "permission", "provider") or any(g in line for g in greps)
            if name == "manifest" or name == "permission" or name == "provider" or any(g in line for g in greps) or show_all:
                print(line)
            if name == "permission":
                for a in attrs:
                    if a["name"] == "protectionLevel":
                        print("    -> protectionLevel", decode_protection(a["data"]))
            if name == "provider":
                pass
        else:
            if stack:
                stack.pop()
    return 0


if __name__ == "__main__":
    sys.exit(main())
