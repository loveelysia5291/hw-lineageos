#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""
Patch AArch64 libprocessgroup.so to avoid an isolated-UID EBUSY spinloop.

In Android's RemoveProcessGroup(uid, pid, memcg), after removing the per-PID
cgroup directory (uid_X/pid_Y), isolated UIDs (90000..99999) also attempt
rmdir(uid_X). If another child or stale empty pid_* directory remains inside
uid_X, rmdir(uid_X) fails with EBUSY and RemoveProcessGroup returns -1
(errno=EBUSY), causing KillProcessGroup() to loop tightly on the already
deleted pid_Y cgroup.events fd (ENODEV / POLLERR) without sleeping until the
deadline expires.

For parent isolated-UID cleanup, treat EBUSY and ENOENT as clean completion (0).
"""

import struct
import sys
from pathlib import Path

PATCH_B_NE_SKIP_CBNZ = 0x540000E1  # b.ne +0x1c (skip redundant CBNZ w19)
INSN_NOP = 0xD503201F
PATCH_FAIL_BLOCK = (
    0x7100411F,  # cmp  w8, #0x10 (EBUSY)
    0x54FFFFA0,  # b.eq -0x0c     (mov w19, wzr; return 0)
    0x7100091F,  # cmp  w8, #0x2  (ENOENT)
    0x54FFFF60,  # b.eq -0x14     (mov w19, wzr; return 0)
    INSN_NOP,    # other errnos fall through returning w19 (-1)
)


def _decode_adrp_add(data: bytes, off: int) -> int | None:
    i0, i1 = struct.unpack_from("<II", data, off)
    if (i0 & 0x9F000000) != 0x90000000:
        return None
    rd = i0 & 0x1F
    immlo = (i0 >> 29) & 3
    immhi = (i0 >> 5) & 0x7FFFF
    imm = (immhi << 2) | immlo
    if imm & 0x100000:
        imm -= 0x200000
    page = (off & ~0xFFF) + (imm << 12)
    if (i1 & 0x7F800000) != 0x11000000 or (i1 >> 31) != 1:
        return None
    if ((i1 >> 5) & 0x1F) != rd or (i1 & 0x1F) != rd:
        return None
    return page + ((i1 >> 10) & 0xFFF)


def _cstr_at(data: bytes, off: int | None) -> str:
    if off is None or not (0 <= off < len(data)):
        return ""
    end = data.find(b"\x00", off)
    if end == -1:
        return ""
    return data[off:end].decode("utf-8", errors="replace")


def _find_text_section(data: bytes) -> tuple[int, int]:
    if data[:5] != b"\x7fELF\x02":
        raise RuntimeError("Not an ELF64 binary")
    e_shoff, = struct.unpack_from("<Q", data, 0x28)
    e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", data, 0x3A)
    if not e_shoff or e_shentsize < 64 or e_shstrndx >= e_shnum:
        raise RuntimeError("Invalid ELF64 section header table")
    shdrs = [
        struct.unpack_from("<IIQQQQIIQQ", data, e_shoff + i * e_shentsize)
        for i in range(e_shnum)
    ]
    shstr_off = shdrs[e_shstrndx][4]
    for s in shdrs:
        if _cstr_at(data, shstr_off + s[0]) == ".text":
            return s[4], s[5]
    raise RuntimeError(".text section not found")


def _bl_target(off: int, insn: int) -> int | None:
    if (insn >> 26) != 0x25:
        return None
    imm26 = insn & 0x3FFFFFF
    if imm26 & 0x2000000:
        imm26 -= 0x4000000
    return off + imm26 * 4


def patch_libprocessgroup(path: Path) -> bool:
    """Apply idempotent RemoveProcessGroup EBUSY/ENOENT fix. Returns True if modified."""
    raw = bytearray(path.read_bytes())
    text_off, text_size = _find_text_section(raw)
    if b"Unable to remove cgroup " not in raw:
        raise RuntimeError(f"Expected cgroup log string missing in {path}")

    unpatched_hits: list[int] = []
    patched_hits: list[int] = []
    end = text_off + text_size - 88

    for off in range(text_off, end + 1, 4):
        w = struct.unpack_from("<22I", raw, off)
        if not (
            (w[0] >> 26) == 0x25
            and w[1] == 0x2A0003F3
            and w[2] == 0x3100041F
            and (w[4] >> 26) == 0x25
            and w[5] == 0xB9400008
            and w[6] == 0x7100111F
            and w[7] == 0x54FFFEA0
            and w[8] == 0x14000009
            and w[12] == 0x52800040
            and (w[13] >> 26) == 0x25
            and (w[14] & 0xFF00001F) == 0x37000000
            and w[15] == 0x2A1F03F3
            and w[16] == 0x14000006
        ):
            continue
        if _cstr_at(raw, _decode_adrp_add(raw, off + 0x28)) != "libprocessgroup":
            continue

        if (
            w[3] == 0x540000C1
            and w[9] == 0x35000113
            and w[19] == 0x52800060
            and _bl_target(off + 0x34, w[13]) == _bl_target(off + 0x50, w[20])
            and (w[21] & 0xFF00001F) == 0x37000000
            and _cstr_at(raw, _decode_adrp_add(raw, off + 0x44)) == "libprocessgroup"
        ):
            unpatched_hits.append(off)
        elif (
            w[3] == PATCH_B_NE_SKIP_CBNZ
            and w[9] == INSN_NOP
            and w[17:22] == PATCH_FAIL_BLOCK
        ):
            patched_hits.append(off)

    if len(patched_hits) == 1 and not unpatched_hits:
        print(f"[libprocessgroup] {path} already patched at 0x{patched_hits[0]:x}")
        return False

    if len(unpatched_hits) != 1 or patched_hits:
        raise RuntimeError(
            f"Unexpected RemoveProcessGroup signature count in {path}: "
            f"unpatched={unpatched_hits}, patched={patched_hits}"
        )

    site = unpatched_hits[0]
    struct.pack_into("<I", raw, site + 0x0C, PATCH_B_NE_SKIP_CBNZ)
    struct.pack_into("<I", raw, site + 0x24, INSN_NOP)
    struct.pack_into("<5I", raw, site + 0x44, *PATCH_FAIL_BLOCK)
    path.write_bytes(raw)
    print(f"[libprocessgroup] Patched parent uid rmdir EBUSY/ENOENT handling at 0x{site:x} in {path}")
    return True


def main() -> int:
    if len(sys.argv) != 2:
        print(f"Usage: {sys.argv[0]} <path/to/libprocessgroup.so>", file=sys.stderr)
        return 2
    patch_libprocessgroup(Path(sys.argv[1]))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
