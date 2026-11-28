#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-2.0-only
# The key derivation and XOR transform are ported from twang2218/pentax-firmware-tool (GPL-2.0),
# so this file is GPL-2.0, unlike the rest of the repository.
"""Pentax K-x firmware (FWDC206B.BIN) decrypt / re-encrypt / checksum tool.

Algorithm ported from twang2218/pentax-firmware-tool (big-endian variant,
"Copyright" at 0x24). The obfuscation is an XOR keyed from the plaintext
header, so the same transform both decrypts and encrypts.

  kx_fw.py decrypt  IN OUT      # scrambled -> plain
  kx_fw.py encrypt  IN OUT      # plain -> scrambled (fixes checksum first)
  kx_fw.py check    PLAIN       # verify main and body-CPU checksums
  kx_fw.py selftest SCRAMBLED   # decrypt+encrypt round trip must be identical

Also works unchanged on the K-r 1.15 update (fwdc208b.bin, model 0x1F8):
same size, layout and key derivation; its main checksum verifies too.

Main section 0x000000-0x9FFFFF: big-endian u32 words sum to 0 (mod 2^32).
Section 0xA00000-0xA7FFFF: body-CPU firmware (FR, runs at 0x80000). Its
first 0x80 bytes (model header) are plaintext and the rest is scrambled with
a key from that header; once decrypted, the whole 512 KB also sums to 0 as
big-endian u32 words. (Before 2026-11-05 this tool started at +0x100 and left
0xA00080-0xA000FF scrambled; plain images made then must be re-decrypted.)
"""
import array
import struct
import sys

M = 0xFFFFFFFF
SIZE = 0xA80000
MAIN_END = 0xA00000


def _key(iv):
    t0 = (iv[0] + (~iv[2] & M)) & M
    t1 = (iv[1] + (~iv[3] & M)) & M
    tmp = [t0, t1, ~t0 & M, ~t1 & M]
    k = [0] * 32
    for i in range(4):
        for j in range(4):
            k[i + 8 * j] = (tmp[i] + iv[j] - 1) & M
            k[i + 8 * j + 4] = (tmp[i] - iv[j] - 1) & M
    return k


def _mangle(buf, base, start, length):
    key = _key(struct.unpack('>4I', bytes(buf[base:base + 16])))
    a = array.array('I', bytes(buf[base + start:base + start + length]))
    if sys.byteorder == 'little':
        a.byteswap()
    for b in range(length // 0x80):
        o, p = b * 0x80 + start, b * 32
        for i in range(32):
            a[p + i] ^= (key[i] - o) & M
    if sys.byteorder == 'little':
        a.byteswap()
    buf[base + start:base + start + length] = a.tobytes()


def transform(data):
    buf = bytearray(data)
    if len(buf) != SIZE or buf[0x24:0x2D] != b'Copyright':
        sys.exit('not a K-x firmware image (size/header mismatch)')
    _mangle(buf, 0, 0x100, MAIN_END - 0x100)
    _mangle(buf, MAIN_END, 0x80, 0x80000 - 0x80)
    return buf


def main_sum(buf):
    return sum(struct.unpack('>%dI' % (MAIN_END // 4), bytes(buf[:MAIN_END]))) & M


def body_sum(buf):
    return sum(struct.unpack('>%dI' % ((SIZE - MAIN_END) // 4), bytes(buf[MAIN_END:SIZE]))) & M


def report(buf):
    for name, s in (('main', main_sum(buf)), ('body', body_sum(buf))):
        print(name, 'checksum', 'OK' if s == 0 else 'BAD (0x%08x)' % s)


def main():
    if len(sys.argv) < 3:
        sys.exit(__doc__)
    cmd, src = sys.argv[1], sys.argv[2]
    data = open(src, 'rb').read()
    if cmd == 'decrypt':
        out = transform(data)
        report(out)
        open(sys.argv[3], 'wb').write(out)
    elif cmd == 'encrypt':
        buf = bytearray(data)
        for name, s in (('main', main_sum(buf)), ('body', body_sum(buf))):
            if s:
                sys.exit('%s checksum is 0x%08x; fix it (adjust a spare word) before encrypting' % (name, s))
        open(sys.argv[3], 'wb').write(transform(buf))
    elif cmd == 'check':
        report(data)
    elif cmd == 'selftest':
        ok = bytes(transform(transform(data))) == data
        print('round trip', 'identical' if ok else 'MISMATCH')
        sys.exit(0 if ok else 1)
    else:
        sys.exit(__doc__)


if __name__ == '__main__':
    main()
