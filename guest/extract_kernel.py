#!/usr/bin/env python3
"""Writes the raw ARM64 Image that crosvm can boot from a Debian vmlinuz."""
import gzip
import subprocess
import struct
import sys

source, target = sys.argv[1:]
data = open(source, "rb").read()
if data[4:8] == b"zimg":  # EFI zboot wrapper: offset, size, compression name
    offset, size = struct.unpack_from("<II", data, 8)
    compression = data[24:56].split(b"\0")[0].decode()
    payload = data[offset:offset + size]
    if compression == "gzip":
        data = gzip.decompress(payload)
    else:
        data = subprocess.run([compression, "-dc"], input=payload, stdout=subprocess.PIPE, check=True).stdout
elif data[:2] == b"\x1f\x8b":
    data = gzip.decompress(data)
if data[56:60] != b"ARM\x64":
    sys.exit(f"{source} does not contain an ARM64 Image")
open(target, "wb").write(data)
