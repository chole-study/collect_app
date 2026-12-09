"""Print APK signing info (stdlib only, read-only).

Usage: python -B apk_signers.py <apk> [<apk> ...]
For each APK: v1 (META-INF/*.RSA|DSA|EC), v2, v3, v3.1 presence, and for every
certificate found in the APK Signing Block: SHA-256 fingerprint, subject, issuer,
serial, validity, plus v3 SDK range and whether a proof-of-rotation lineage is present.
"""
import hashlib
import struct
import sys
import zipfile

ID_V2 = 0x7109871A
ID_V3 = 0xF05368C0
ID_V31 = 0x1B93AD61
MAGIC = b"APK Sig Block 42"
ATTR_ROTATION = 0x3BA06F8C

OIDS = {
    "2.5.4.3": "CN", "2.5.4.6": "C", "2.5.4.7": "L", "2.5.4.8": "ST", "2.5.4.10": "O",
    "2.5.4.11": "OU", "1.2.840.113549.1.9.1": "E", "0.9.2342.19200300.100.1.25": "DC",
    "2.5.4.5": "serialNumber", "2.5.4.9": "street",
}


def asn1(buf, pos):
    tag = buf[pos]
    ln = buf[pos + 1]
    p = pos + 2
    if ln & 0x80:
        n = ln & 0x7F
        ln = int.from_bytes(buf[p:p + n], "big")
        p += n
    return tag, p, ln  # tag, value_start, length


def children(buf, start, length):
    out, p, end = [], start, start + length
    while p < end:
        tag, vs, ln = asn1(buf, p)
        out.append((tag, vs, ln, p))
        p = vs + ln
    return out


def oid_str(b):
    first = b[0]
    parts = [first // 40, first % 40]
    v = 0
    for x in b[1:]:
        v = (v << 7) | (x & 0x7F)
        if not x & 0x80:
            parts.append(v)
            v = 0
    return ".".join(map(str, parts))


def decode_str(tag, b):
    try:
        if tag == 0x1E:
            return b.decode("utf-16-be")
        return b.decode("utf-8")
    except Exception:
        return b.decode("latin-1")


def name_to_str(buf, tag_pos):
    tag, vs, ln = asn1(buf, tag_pos)
    parts = []
    for rdn in children(buf, vs, ln):  # SET
        for atv in children(buf, rdn[1], rdn[2]):  # SEQ
            oid_c, val_c = children(buf, atv[1], atv[2])
            oid = oid_str(buf[oid_c[1]:oid_c[1] + oid_c[2]])
            val = decode_str(val_c[0], buf[val_c[1]:val_c[1] + val_c[2]])
            parts.append("%s=%s" % (OIDS.get(oid, oid), val))
    return ", ".join(parts)


def time_str(buf, c):
    return buf[c[1]:c[1] + c[2]].decode("ascii")


def parse_cert(der):
    info = {"sha256": hashlib.sha256(der).hexdigest(), "len": len(der)}
    try:
        tag, vs, ln = asn1(der, 0)
        tbs = children(der, vs, ln)[0]
        f = children(der, tbs[1], tbs[2])
        i = 0
        if f[0][0] == 0xA0:  # version
            i = 1
        info["serial"] = hex(int.from_bytes(der[f[i][1]:f[i][1] + f[i][2]], "big"))
        info["issuer"] = name_to_str(der, f[i + 2][3])
        val = children(der, f[i + 3][1], f[i + 3][2])
        info["not_before"] = time_str(der, val[0])
        info["not_after"] = time_str(der, val[1])
        info["subject"] = name_to_str(der, f[i + 4][3])
        info["self_signed"] = info["subject"] == info["issuer"]
    except Exception as e:
        info["parse_error"] = repr(e)
    return info


def lp(buf, pos):
    n = struct.unpack_from("<I", buf, pos)[0]
    return pos + 4, n  # value_start, length


def lp_seq(buf, start, length):
    out, p, end = [], start, start + length
    while p < end:
        vs, n = lp(buf, p)
        out.append((vs, n))
        p = vs + n
    return out


def get_signing_block(path):
    with open(path, "rb") as f:
        f.seek(0, 2)
        size = f.tell()
        tail = min(size, 70000)
        f.seek(size - tail)
        t = f.read(tail)
        i = t.rfind(b"PK\x05\x06")
        if i < 0:
            raise ValueError("EOCD not found")
        cd_off = struct.unpack_from("<I", t, i + 16)[0]
        f.seek(cd_off - 24)
        footer = f.read(24)
        if footer[8:] != MAGIC:
            return None
        blk_size = struct.unpack_from("<Q", footer, 0)[0]
        f.seek(cd_off - blk_size - 8)
        data = f.read(blk_size + 8)
    pairs, p, end = {}, 8, len(data) - 24
    while p < end:
        ln = struct.unpack_from("<Q", data, p)[0]
        pid = struct.unpack_from("<I", data, p + 8)[0]
        pairs.setdefault(pid, []).append(data[p + 12:p + 8 + ln])
        p += 8 + ln
    return pairs


def parse_v2(val):
    certs = []
    ss, sl = lp(val, 0)
    for s_vs, s_n in lp_seq(val, ss, sl):  # each signer
        sd_vs, sd_n = lp(val, s_vs)  # signed data
        d_vs, d_n = lp(val, sd_vs)  # digests
        c_vs, c_n = lp(val, d_vs + d_n)  # certificates
        for cv, cn in lp_seq(val, c_vs, c_n):
            certs.append({"der": val[cv:cv + cn]})
    return certs


def parse_v3(val):
    certs = []
    ss, sl = lp(val, 0)
    for s_vs, s_n in lp_seq(val, ss, sl):
        sd_vs, sd_n = lp(val, s_vs)
        d_vs, d_n = lp(val, sd_vs)
        c_vs, c_n = lp(val, d_vs + d_n)
        p = c_vs + c_n
        min_sdk, max_sdk = struct.unpack_from("<II", val, p)
        p += 8
        a_vs, a_n = lp(val, p)
        lineage = False
        for av, an in lp_seq(val, a_vs, a_n):
            if struct.unpack_from("<I", val, av)[0] == ATTR_ROTATION:
                lineage = True
        for cv, cn in lp_seq(val, c_vs, c_n):
            certs.append({"der": val[cv:cv + cn], "min_sdk": min_sdk, "max_sdk": max_sdk, "lineage": lineage})
    return certs


def analyze(path):
    res = {"path": path, "v1": [], "schemes": {}, "certs": {}}
    with zipfile.ZipFile(path) as z:
        for n in z.namelist():
            if n.startswith("META-INF/") and n.upper().rsplit(".", 1)[-1] in ("RSA", "DSA", "EC") and n.count("/") == 1:
                res["v1"].append(n)
    blk = get_signing_block(path)
    res["has_signing_block"] = blk is not None
    if blk:
        res["pair_ids"] = ["0x%08x" % k for k in blk]
        for pid, label, fn in ((ID_V2, "v2", parse_v2), (ID_V3, "v3", parse_v3), (ID_V31, "v3.1", parse_v3)):
            if pid in blk:
                res["schemes"][label] = [dict(c, **parse_cert(c["der"])) for v in blk[pid] for c in fn(v)]
    return res


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 1
    for p in sys.argv[1:]:
        r = analyze(p)
        print("=" * 70)
        print(p)
        print("v1 (META-INF cert files):", r["v1"] or "none")
        print("signing block:", r["has_signing_block"], r.get("pair_ids", ""))
        print("schemes present:", ["v1"] * bool(r["v1"]) + list(r["schemes"]))
        for label, certs in r["schemes"].items():
            for c in certs:
                print("  [%s] cert sha256 = %s" % (label, c["sha256"]))
                for k in ("subject", "issuer", "serial", "not_before", "not_after", "self_signed", "parse_error"):
                    if k in c:
                        print("      %-10s %s" % (k, c[k]))
                if "min_sdk" in c:
                    print("      sdk range  %d..%d  rotation-lineage-attr=%s" % (c["min_sdk"], c["max_sdk"], c["lineage"]))
    return 0


if __name__ == "__main__":
    sys.exit(main())
