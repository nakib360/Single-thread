#!/usr/bin/env python3
"""Pad resources.arsc so its data starts on an 8-byte boundary.

zipalign -f 4 only guarantees 4-byte alignment for stored entries.
On the target ColorOS phone, builds whose resources.arsc data offset
was 4 mod 8 (1.1.17, 1.1.18, 1.1.20) showed the package name and a
generic icon in Settings App info / Usage access, while 1.1.19 -
identical resources, icon and literal label, but resources.arsc
8-byte aligned - showed "Single Thread" and the real logo, verified
by uninstalling 1.1.20 and fresh-installing 1.1.19. Android only
requires 4-byte alignment, so this is an OEM quirk; matching the
known-good 1.1.19 layout costs at most 4 padding bytes.

Run on the zipaligned, still-unsigned APK: inserts zero padding into
the resources.arsc local-header extra field and shifts the central
directory offsets of every later entry (and the EOCD) by the same
amount. Entry contents, order, compression and timestamps are
untouched; stored entries before resources.arsc keep their offsets.
"""
import struct
import sys
import zipfile

path = sys.argv[1]
raw = bytearray(open(path, "rb").read())
z = zipfile.ZipFile(path)
info = z.getinfo("resources.arsc")
assert info.compress_type == zipfile.ZIP_STORED, "resources.arsc must be stored"

off = info.header_offset
assert raw[off:off + 4] == b"PK\x03\x04"
nlen, elen = struct.unpack_from("<HH", raw, off + 26)
data_off = off + 30 + nlen + elen
delta = (-data_off) % 8
if delta == 0:
    print(f"resources.arsc already 8-byte aligned at {data_off}")
    sys.exit(0)

# Insert padding at the end of the local extra field.
raw[data_off:data_off] = b"\x00" * delta
struct.pack_into("<H", raw, off + 28, elen + delta)

# Shift central-directory offsets of entries after resources.arsc.
eocd = raw.rfind(b"PK\x05\x06")
assert eocd > 0
cd_size, cd_off = struct.unpack_from("<II", raw, eocd + 12)
cd_off += delta
struct.pack_into("<I", raw, eocd + 16, cd_off)

pos = cd_off
while raw[pos:pos + 4] == b"PK\x01\x02":
    nlen, elen, clen = struct.unpack_from("<HHH", raw, pos + 28)
    local_off = struct.unpack_from("<I", raw, pos + 42)[0]
    if local_off > off:
        struct.pack_into("<I", raw, pos + 42, local_off + delta)
    pos += 46 + nlen + elen + clen
assert pos == cd_off + cd_size, "central directory walk mismatch"

open(path, "wb").write(raw)
print(f"resources.arsc data offset {data_off} -> {data_off + delta} (8-byte aligned, +{delta} padding)")
