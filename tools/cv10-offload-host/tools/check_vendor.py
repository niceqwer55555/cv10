#!/usr/bin/env python3
# SPDX-License-Identifier: MIT
"""Check that every non-system DLL imported by the vendor binaries is present.

Usage: python check_vendor.py [folder]   (default: vendor/win64 next to this file)
Exits non-zero and lists the missing names when the folder is incomplete.
"""
import os
import struct
import sys

SYSTEM_DLLS = {
    "advapi32.dll", "bcrypt.dll", "cabinet.dll", "comdlg32.dll", "crypt32.dll",
    "dbghelp.dll", "dwmapi.dll", "gdi32.dll", "hid.dll", "iphlpapi.dll",
    "kernel32.dll", "mfplat.dll", "msvcrt.dll", "ntdll.dll", "ole32.dll",
    "oleaut32.dll", "psapi.dll", "secur32.dll", "setupapi.dll", "shell32.dll",
    "shlwapi.dll", "user32.dll", "uxtheme.dll", "version.dll", "winhttp.dll",
    "wininet.dll", "winmm.dll", "ws2_32.dll", "wsock32.dll",
}


def pe_imports(path):
    with open(path, "rb") as fh:
        data = fh.read()
    if data[:2] != b"MZ":
        return []
    pe = struct.unpack_from("<I", data, 0x3C)[0]
    if data[pe:pe + 4] != b"PE\0\0":
        return []
    coff = pe + 4
    sections = struct.unpack_from("<H", data, coff + 2)[0]
    opt_size = struct.unpack_from("<H", data, coff + 16)[0]
    opt = coff + 20
    magic = struct.unpack_from("<H", data, opt)[0]
    if magic == 0x20B:
        dir_off = opt + 112
    elif magic == 0x10B:
        dir_off = opt + 96
    else:
        return []
    sec_off = opt + opt_size
    table = []
    for i in range(sections):
        off = sec_off + i * 40
        vsize, vaddr, rsize, raddr = struct.unpack_from("<IIII", data, off + 8)
        table.append((vaddr, max(vsize, rsize), raddr))

    def rva_to_off(rva):
        for vaddr, size, raddr in table:
            if vaddr <= rva < vaddr + size:
                return raddr + (rva - vaddr)
        return None

    names = []
    for index in (1, 13):  # imports and delay imports
        rva, size = struct.unpack_from("<II", data, dir_off + index * 8)
        if not rva or not size:
            continue
        off = rva_to_off(rva)
        if off is None:
            continue
        while off + 20 <= len(data):
            entry = data[off:off + 20]
            if entry == b"\0" * 20:
                break
            name_rva = struct.unpack_from("<I", entry, 12 if index == 1 else 4)[0]
            name_off = rva_to_off(name_rva)
            if name_off is None:
                break
            end = data.index(b"\0", name_off)
            names.append(data[name_off:end].decode("ascii", "replace"))
            off += 20
    return names


def main():
    root = sys.argv[1] if len(sys.argv) > 1 else os.path.join(
        os.path.dirname(os.path.abspath(__file__)), "vendor", "win64")
    if not os.path.isdir(root):
        print(f"[fail] not a folder: {root}")
        return 2
    present = {name.lower() for name in os.listdir(root)}
    missing = {}
    for name in sorted(os.listdir(root)):
        if not name.lower().endswith((".dll", ".exe")):
            continue
        path = os.path.join(root, name)
        for dep in pe_imports(path):
            low = dep.lower()
            if low in SYSTEM_DLLS or low.startswith(("api-ms-win-", "ext-ms-")):
                continue
            if low not in present:
                missing.setdefault(dep, []).append(name)
    if missing:
        print(f"[fail] {root} is incomplete:")
        for dep in sorted(missing):
            print(f"  missing {dep}  (needed by {', '.join(sorted(set(missing[dep])))})")
        return 1
    count = sum(1 for n in present if n.endswith((".dll", ".exe")))
    print(f"[ok] {root}: {count} binaries, all non-system imports resolved")
    return 0


if __name__ == "__main__":
    sys.exit(main())
