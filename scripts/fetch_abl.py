import io, os, struct, sys, zlib, urllib.request

URL = "https://mirrors.lolinet.com/firmware/lenowow/2022/Xiaoxin_Pad_Pro_2022_Snapdragon/TB138FC/TB138FC_CN_OPEN_USER_Q00024.0_S_ZUI_14.0.625_ST_220901_qpst.zip"
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "zui14_abl")
TARGET_SUFFIX = "abl.elf"
UA = {"User-Agent": "curl/8.5.0"}


def get_range(start, end):
    req = urllib.request.Request(URL, headers={**UA, "Range": f"bytes={start}-{end}"})
    with urllib.request.urlopen(req, timeout=120) as r:
        return r.read()


def total_size():
    req = urllib.request.Request(URL, method="HEAD", headers=UA)
    with urllib.request.urlopen(req, timeout=60) as r:
        return int(r.headers["Content-Length"])


def main():
    size = total_size()
    print("remote size:", size)
    tail_len = min(size, 66000)
    tail = get_range(size - tail_len, size - 1)
    eocd_pos = tail.rfind(b"PK\x05\x06")
    if eocd_pos < 0:
        sys.exit("EOCD not found")
    eocd = tail[eocd_pos:eocd_pos + 22]
    (sig, disk, cd_disk, n_disk, n_total, cd_size, cd_off, clen) = struct.unpack("<IHHHHIIH", eocd)
    print("EOCD:", dict(n_total=n_total, cd_size=cd_size, cd_off=cd_off))
    if cd_off == 0xFFFFFFFF or cd_size == 0xFFFFFFFF or n_total == 0xFFFF:
        loc_pos = eocd_pos - 20
        loc = tail[loc_pos:loc_pos + 20]
        if loc[:4] != b"PK\x06\x07":
            sys.exit("ZIP64 locator not found")
        _, ldisk, z64_off, ltotal = struct.unpack("<IIQI", loc)
        z64 = get_range(z64_off, z64_off + 55)
        (sig64, rec_size, vm, vn, dsk, cdsk, nd, nt, cds, cdo) = struct.unpack("<IQHHIIQQQQ", z64[:56])
        if sig64 != 0x06064b50:
            sys.exit("bad ZIP64 EOCD")
        cd_size, cd_off, n_total = cds, cdo, nt
        print("ZIP64:", dict(n_total=n_total, cd_size=cd_size, cd_off=cd_off))
    cd = get_range(cd_off, cd_off + cd_size - 1)
    pos = 0
    found = None
    while pos + 46 <= len(cd):
        if cd[pos:pos + 4] != b"PK\x01\x02":
            break
        (vm, vn, flags, method, mtime, mdate, crc, csize, usize, fnlen, extralen,
         commentlen, disk_start, iattr, eattr, lho) = struct.unpack("<HHHHHHIIIHHHHHII", cd[pos + 4:pos + 46])
        name = cd[pos + 46:pos + 46 + fnlen].decode("utf-8", "replace")
        extra = cd[pos + 46 + fnlen:pos + 46 + fnlen + extralen]
        # ZIP64 extra field
        ep = 0
        while ep + 4 <= len(extra):
            tag, sz = struct.unpack("<HH", extra[ep:ep + 4])
            if tag == 0x0001:
                vals = extra[ep + 4:ep + 4 + sz]
                idx = 0
                if usize == 0xFFFFFFFF and idx + 8 <= len(vals):
                    usize = struct.unpack("<Q", vals[idx:idx + 8])[0]; idx += 8
                if csize == 0xFFFFFFFF and idx + 8 <= len(vals):
                    csize = struct.unpack("<Q", vals[idx:idx + 8])[0]; idx += 8
                if lho == 0xFFFFFFFF and idx + 8 <= len(vals):
                    lho = struct.unpack("<Q", vals[idx:idx + 8])[0]; idx += 8
            ep += 4 + sz
        if name.endswith(TARGET_SUFFIX):
            print("entry:", name, "method", method, "csize", csize, "usize", usize, "lho", lho, "crc", hex(crc))
            found = (name, method, csize, usize, lho, crc)
            break
        pos += 46 + fnlen + extralen + commentlen
    if not found:
        sys.exit("target not found in central directory")
    name, method, csize, usize, lho, crc = found
    lh = get_range(lho, lho + 29)
    if lh[:4] != b"PK\x03\x04":
        sys.exit("bad local header")
    (sig, ver, flags, method2, t, d, crc2, csize2, usize2, fnlen2, extralen2) = struct.unpack("<IHHHHHIIIHH", lh)
    data_start = lho + 30 + fnlen2 + extralen2
    comp = get_range(data_start, data_start + csize - 1)
    if method == 0:
        raw = comp
    elif method == 8:
        raw = zlib.decompress(comp, -15)
    else:
        sys.exit(f"unsupported method {method}")
    if len(raw) != usize:
        sys.exit(f"size mismatch {len(raw)} != {usize}")
    if zlib.crc32(raw) & 0xFFFFFFFF != crc:
        sys.exit("CRC mismatch")
    os.makedirs(OUT, exist_ok=True)
    dst = os.path.join(OUT, "abl.elf")
    with open(dst, "wb") as f:
        f.write(raw)
    print("saved", dst, len(raw), "bytes, CRC OK")
    print("first16:", raw[:16].hex())


if __name__ == "__main__":
    main()
