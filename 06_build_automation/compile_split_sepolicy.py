#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""
Extracts platform SELinux CIL & sha256 files from an unpacked ROM directory
(system.new.dat.br, system_ext.new.dat.br, product.new.dat.br) via streaming
brotli + transfer.list ext4 reading (zero multi-GB temporary images needed),
then compiles and validates the complete 5-partition Android 17 binary policy
using `secilc` (with full `neverallow` enforcement!) into `/odm/etc/selinux/precompiled_sepolicy`.
"""
import os
import shutil
import struct
import subprocess
import sys
import tempfile

import brotli

SELINUX_MAGIC = 0xF97CFF8C


def parse_transfer_list(tl_path: str):
    lines = [l.strip() for l in open(tl_path, "r", encoding="utf-8").read().splitlines() if l.strip()]
    start = 4 if int(lines[0]) >= 2 else 3
    ops = []
    dat_off = 0
    for ln in lines[start:]:
        parts = ln.split()
        if parts[0] == "new":
            nums = [int(x) for x in parts[1].split(",")[1:]]
            for i in range(0, len(nums), 2):
                b0, b1 = nums[i], nums[i + 1]
                ops.append((b0, b1, dat_off))
                dat_off += (b1 - b0) * 4096
    return sorted(ops, key=lambda x: x[0])


class StreamingSdatExt4:
    def __init__(self, tl_path: str, br_path: str):
        self.ops = parse_transfer_list(tl_path)
        self.br_f = open(br_path, "rb")
        self.dec = brotli.Decompressor()
        self.dat = bytearray()
        self.eof = False

        self._ensure_dat(8192)
        sb = self.read_bytes(1024, 1024)
        magic = struct.unpack_from("<H", sb, 0x38)[0]
        if magic != 0xEF53:
            raise RuntimeError(f"{br_path}: not ext4 (magic=0x{magic:x})")
        self.block_size = 1024 << struct.unpack_from("<I", sb, 0x18)[0]
        self.inodes_per_group = struct.unpack_from("<I", sb, 0x28)[0]
        self.inode_size = struct.unpack_from("<H", sb, 0x58)[0]
        incompat = struct.unpack_from("<I", sb, 0x60)[0]
        self.is_64bit = bool(incompat & 0x80)
        self.desc_size = struct.unpack_from("<H", sb, 0xFE)[0] if self.is_64bit else 32
        if self.desc_size < 32:
            self.desc_size = 32
        self.gdt_offset = self.block_size if self.block_size > 1024 else 2048

    def close(self):
        self.br_f.close()

    def _ensure_dat(self, needed_end: int):
        while len(self.dat) < needed_end and not self.eof:
            chunk = self.br_f.read(8 * 1024 * 1024)
            if not chunk:
                self.eof = True
                break
            fn = getattr(self.dec, "process", None) or self.dec.decompress
            self.dat.extend(fn(chunk))

    def read_block(self, blk: int) -> bytes:
        for b0, b1, doff in self.ops:
            if b0 <= blk < b1:
                off = doff + (blk - b0) * 4096
                self._ensure_dat(off + 4096)
                if off + 4096 > len(self.dat):
                    raise RuntimeError(f"Truncated sdat stream at block {blk}")
                return bytes(self.dat[off : off + 4096])
        return b"\x00" * 4096

    def read_bytes(self, pos: int, length: int) -> bytes:
        out = bytearray()
        while len(out) < length:
            cur = pos + len(out)
            blk = cur // 4096
            boff = cur % 4096
            take = min(4096 - boff, length - len(out))
            out.extend(self.read_block(blk)[boff : boff + take])
        return bytes(out)

    def get_inode_raw(self, ino: int) -> bytes:
        grp = (ino - 1) // self.inodes_per_group
        idx = (ino - 1) % self.inodes_per_group
        gd = self.read_bytes(self.gdt_offset + grp * self.desc_size, self.desc_size)
        it_lo = struct.unpack_from("<I", gd, 8)[0]
        it_hi = struct.unpack_from("<I", gd, 40)[0] if (self.is_64bit and self.desc_size >= 64) else 0
        it_blk = (it_hi << 32) | it_lo
        return self.read_bytes(it_blk * 4096 + idx * self.inode_size, self.inode_size)

    def _collect_extents(self, node: bytes) -> list:
        eh_magic, eh_entries, _, eh_depth = struct.unpack_from("<HHHH", node, 0)
        if eh_magic != 0xF30A:
            return []
        res = []
        if eh_depth == 0:
            for i in range(eh_entries):
                ee_blk, ee_len, ee_hi, ee_lo = struct.unpack_from("<IHHI", node, 12 + i * 12)
                if ee_len <= 32768:
                    res.append((ee_blk, ee_len, (ee_hi << 32) | ee_lo))
        else:
            for i in range(eh_entries):
                _, ei_lo, ei_hi, _ = struct.unpack_from("<IIHH", node, 12 + i * 12)
                child = self.read_block((ei_hi << 32) | ei_lo)
                res.extend(self._collect_extents(child))
        return res

    def read_inode_data(self, raw: bytes) -> bytes:
        mode, _, size_lo = struct.unpack_from("<HHI", raw, 0)
        flags = struct.unpack_from("<I", raw, 0x20)[0]
        size_hi = struct.unpack_from("<I", raw, 0x6C)[0]
        size = ((size_hi << 32) | size_lo) if (mode & 0xF000) == 0x8000 else size_lo
        iblock = raw[0x28:0x64]
        if (mode & 0xF000) == 0xA000 and size < 60 and not (flags & 0x80000):
            return iblock[:size]
        exts = sorted(self._collect_extents(iblock), key=lambda x: x[0])
        out = bytearray()
        pos = 0
        for lblk, length, pblk in exts:
            boff = lblk * 4096
            if boff > pos and pos < size:
                gap = min(boff, size) - pos
                out.extend(b"\x00" * gap)
                pos += gap
            for k in range(length):
                if pos >= size:
                    break
                take = min(4096, size - pos)
                out.extend(self.read_block(pblk + k)[:take])
                pos += take
        return bytes(out[:size])

    def list_dir(self, ino: int) -> list:
        data = self.read_inode_data(self.get_inode_raw(ino))
        pos = 0
        items = []
        while pos + 8 <= len(data):
            d_ino, rec_len, nlen, ft = struct.unpack_from("<IHBB", data, pos)
            if rec_len < 8:
                break
            if d_ino and nlen:
                nm = data[pos + 8 : pos + 8 + nlen].decode("utf-8", errors="replace")
                if nm not in (".", ".."):
                    items.append((nm, d_ino, ft))
            pos += rec_len
        return items

    def resolve(self, path: str):
        ino = 2
        for p in [x for x in path.strip("/").split("/") if x]:
            nxt = None
            for nm, cino, _ in self.list_dir(ino):
                if nm == p:
                    nxt = cino
                    break
            if nxt is None:
                return None
            ino = nxt
        return ino

    def extract_tree(self, rel_path: str, dst_dir: str) -> bool:
        ino = self.resolve(rel_path)
        if ino is None:
            return False

        def _dump(cur_ino: int, cur_dst: str):
            os.makedirs(cur_dst, exist_ok=True)
            for nm, cino, ft in sorted(self.list_dir(cur_ino)):
                if ft == 2:
                    _dump(cino, os.path.join(cur_dst, nm))
                elif ft == 1:
                    with open(os.path.join(cur_dst, nm), "wb") as f:
                        f.write(self.read_inode_data(self.get_inode_raw(cino)))

        _dump(ino, dst_dir)
        return True


def extract_part_selinux(rom_dir: str, part: str, candidates: list, out_dir: str):
    tl = os.path.join(rom_dir, f"{part}.transfer.list")
    br = os.path.join(rom_dir, f"{part}.new.dat.br")
    if not (os.path.isfile(tl) and os.path.isfile(br)):
        return False
    fs = StreamingSdatExt4(tl, br)
    try:
        for cand in candidates:
            if fs.extract_tree(cand, out_dir):
                return True
        return False
    finally:
        fs.close()


def non_empty_cil(path: str) -> bool:
    return os.path.isfile(path) and os.path.getsize(path) > 2


def ensure_modern_secilc(work_dir: str) -> str:
    """
    Android 16/17 plat_sepolicy.cil uses `(policycap netlink_xperm)` and `(allowx ... (nlmsg ...))`
    which requires libsepol/secilc >= 3.8 (Ubuntu 24.04's apt secilc 3.5 only knows `ioctl`).
    Tests the system secilc first; if too old, builds upstream SELinuxProject/selinux static secilc in ~4s.
    """
    probe_cil = os.path.join(work_dir, "nlmsg_probe.cil")
    probe_out = os.path.join(work_dir, "nlmsg_probe.bin")
    with open(probe_cil, "w", encoding="utf-8", newline="\n") as f:
        f.write(
            "(class netlink_route_socket (ioctl read write nlmsg nlmsg_write))\n"
            "(classorder (netlink_route_socket))\n"
            "(sid kernel)\n(sidorder (kernel))\n"
            "(user u)\n(role r)\n(userrole u r)\n"
            "(sensitivity s0)\n(sensitivityorder (s0))\n"
            "(userlevel u (s0))\n(userrange u ((s0) (s0)))\n"
            "(type t)\n(roletype r t)\n"
            "(sidcontext kernel (u r t ((s0) (s0))))\n"
            "(policycap netlink_xperm)\n"
            "(allow t self (netlink_route_socket (nlmsg nlmsg_write)))\n"
            "(allowx t self (nlmsg netlink_route_socket (0x12)))\n"
        )

    sys_secilc = shutil.which("secilc")
    if sys_secilc:
        res = subprocess.run(
            [sys_secilc, probe_cil, "-M", "true", "-c", "30", "-o", probe_out, "-f", "/dev/null"],
            capture_output=True,
        )
        if res.returncode == 0:
            return sys_secilc
        print("[secilc] Host secilc lacks Android 17 `nlmsg` xperm support; compiling modern static secilc from SELinuxProject/selinux...")

    src_dir = os.path.join(work_dir, "selinux-src")
    subprocess.run(
        ["git", "clone", "--depth=1", "https://github.com/SELinuxProject/selinux.git", src_dir],
        check=True,
    )
    nproc = str(os.cpu_count() or 4)
    subprocess.run(
        ["make", "-C", os.path.join(src_dir, "libsepol", "src"), "CFLAGS=-O2", f"-j{nproc}", "libsepol.a"],
        check=True,
    )
    built_secilc = os.path.join(work_dir, "secilc_modern")
    subprocess.run(
        [
            "gcc",
            "-O2",
            "-D_GNU_SOURCE",
            "-D_FILE_OFFSET_BITS=64",
            f"-I{os.path.join(src_dir, 'libsepol', 'include')}",
            f"-I{os.path.join(src_dir, 'libsepol', 'cil', 'include')}",
            os.path.join(src_dir, "secilc", "secilc.c"),
            os.path.join(src_dir, "libsepol", "src", "libsepol.a"),
            "-o",
            built_secilc,
        ],
        check=True,
    )
    subprocess.run(
        [built_secilc, probe_cil, "-M", "true", "-c", "30", "-o", probe_out, "-f", "/dev/null"],
        check=True,
    )
    print(f"[secilc] Built modern Android 17-compatible secilc -> {built_secilc}")
    return built_secilc


def main():
    if len(sys.argv) != 4:
        print(
            f"Usage: {sys.argv[0]} <unpacked_rom_dir> <mounted_vendor_selinux_dir> <mounted_odm_selinux_dir>",
            file=sys.stderr,
        )
        sys.exit(1)

    rom_dir, vendor_se_dir, odm_se_dir = sys.argv[1], sys.argv[2], sys.argv[3]

    vers = open(os.path.join(vendor_se_dir, "plat_sepolicy_vers.txt"), "r", encoding="utf-8").read().strip()
    genfs_vers_file = os.path.join(vendor_se_dir, "genfs_labels_version.txt")
    genfs_vers = open(genfs_vers_file, "r", encoding="utf-8").read().strip() if os.path.isfile(genfs_vers_file) else vers

    work = tempfile.mkdtemp(prefix="schumann_secilc_")
    try:
        secilc = ensure_modern_secilc(work)
        sys_se = os.path.join(work, "system")
        sext_se = os.path.join(work, "system_ext")
        prod_se = os.path.join(work, "product")

        print("[secilc] Stream-extracting platform SELinux CIL policies from ROM archive...")
        if not extract_part_selinux(rom_dir, "system", ["/system/etc/selinux", "/etc/selinux"], sys_se):
            raise RuntimeError("Could not extract /system/etc/selinux from system.new.dat.br")
        extract_part_selinux(rom_dir, "system_ext", ["/etc/selinux", "/system_ext/etc/selinux"], sext_se)
        extract_part_selinux(rom_dir, "product", ["/etc/selinux", "/product/etc/selinux"], prod_se)

        # Assemble exact CIL file list matching Android 17 system/core/init/selinux.cpp CompileSplitPolicy()
        cil_inputs = [os.path.join(sys_se, "plat_sepolicy.cil")]

        genfs_cil = os.path.join(sys_se, f"plat_sepolicy_genfs_{genfs_vers}.cil")
        if non_empty_cil(genfs_cil):
            cil_inputs.append(genfs_cil)

        for cand in [
            os.path.join(sys_se, "mapping", f"{vers}.cil"),
            os.path.join(sys_se, "mapping", f"{vers}.compat.cil"),
            os.path.join(sext_se, "system_ext_sepolicy.cil"),
            os.path.join(sext_se, "mapping", f"{vers}.cil"),
            os.path.join(sext_se, "mapping", f"{vers}.compat.cil"),
            os.path.join(prod_se, "product_sepolicy.cil"),
            os.path.join(prod_se, "mapping", f"{vers}.cil"),
            os.path.join(prod_se, "mapping", f"{vers}.compat.cil"),
            os.path.join(vendor_se_dir, "plat_pub_versioned.cil"),
            os.path.join(vendor_se_dir, "vendor_sepolicy.cil"),
            os.path.join(odm_se_dir, "odm_sepolicy.cil"),
        ]:
            if non_empty_cil(cand):
                cil_inputs.append(cand)

        out_policy = os.path.join(odm_se_dir, "precompiled_sepolicy")
        os.makedirs(odm_se_dir, exist_ok=True)

        # NOTE: `-N` (--disable-neverallow) is intentionally NOT passed so secilc strictly
        # enforces all 5,739+ Android 17 neverallow rules against our patched vendor policy!
        cmd = [
            secilc,
            *cil_inputs,
            "-m",
            "-M",
            "true",
            "-G",
            "-c",
            "30",
            "-o",
            out_policy,
            "-f",
            "/dev/null",
        ]
        print(f"[secilc] Compiling & neverallow-verifying {len(cil_inputs)} split CIL files -> {out_policy}")
        subprocess.run(cmd, check=True)

        pol_buf = bytearray(open(out_policy, "rb").read())
        magic, slen = struct.unpack_from("<II", pol_buf, 0)
        if magic != SELINUX_MAGIC:
            raise RuntimeError(f"secilc output has invalid magic 0x{magic:x}")
        # Upstream SELinuxProject/selinux libsepol omits Android's two kernel netlink flags
        # (POLICYDB_CONFIG_ANDROID_NETLINK_ROUTE | POLICYDB_CONFIG_ANDROID_NETLINK_GETNEIGH = 0xC0000000);
        # preserve 0xC0000001 at header config offset (8 + slen + 4) to match AOSP secilc & Linux 4.14 policydb.c.
        cfg_off = 8 + slen + 4
        cfg_val = struct.unpack_from("<I", pol_buf, cfg_off)[0]
        if (cfg_val & 0xC0000000) != 0xC0000000:
            struct.pack_into("<I", pol_buf, cfg_off, cfg_val | 0xC0000000)
            with open(out_policy, "wb") as pf:
                pf.write(pol_buf)

        # Sync .sha256 stamps so first_stage_init uses our freshly compiled precompiled_sepolicy
        for sha_src, sha_dst_name in [
            (os.path.join(sys_se, "plat_sepolicy_and_mapping.sha256"), "precompiled_sepolicy.plat_sepolicy_and_mapping.sha256"),
            (os.path.join(sext_se, "system_ext_sepolicy_and_mapping.sha256"), "precompiled_sepolicy.system_ext_sepolicy_and_mapping.sha256"),
            (os.path.join(prod_se, "product_sepolicy_and_mapping.sha256"), "precompiled_sepolicy.product_sepolicy_and_mapping.sha256"),
        ]:
            if os.path.isfile(sha_src):
                shutil.copyfile(sha_src, os.path.join(odm_se_dir, sha_dst_name))

        print(f"[secilc] SUCCESS: Validated binary precompiled_sepolicy ({os.path.getsize(out_policy)} bytes, 0 neverallow errors)!")
    finally:
        shutil.rmtree(work, ignore_errors=True)


if __name__ == "__main__":
    main()
