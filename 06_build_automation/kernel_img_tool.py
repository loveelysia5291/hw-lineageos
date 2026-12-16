#!/usr/bin/env python3
"""
Cross-platform Kirin 980 (Schumann / SCM-W09) kernel.img extractor & repacker.
Works on Windows, Linux, WSL2, and GitHub Actions using only Python 3 stdlib.

Features:
  1. extract: Reads an Android boot image `kernel.img` (or extracts `kernel.img`
     directly from a LineageOS `.zip`), saves `header.json`, decompresses the
     embedded `uniLoader.gz` payload, locates and validates the 4096-aligned
     Flattened Device Tree (`blob/dtb`, `huawei,schumann-dtb-catalog-v1` or
     single Kirin 980 DTB), and inspects BOE DVT2 panel presence.
  2. repack: Packs a newly compiled `uniLoader.gz` into a flashable Kirin 980
     `kernel.img` (`ANDROID!` boot header v0/v1), preserving template offsets
     and configuring `--selinux enforcing` or `--selinux permissive`.
"""

import argparse
import gzip
import hashlib
import json
import os
import re
import struct
import sys
import zipfile

BOOT_MAGIC = b"ANDROID!"
FDT_MAGIC = b"\xd0\x0d\xfe\xed"

DEFAULT_HEADER = {
    "kernel_addr": 0x00080000,
    "ramdisk_addr": 0x07C78000,
    "second_addr": 0x00F00000,
    "tags_addr": 0x07A78000,
    "page_size": 2048,
    "header_version": 1,
    "os_version": 0,
    "name": "",
    "cmdline": (
        "loglevel=4 initcall_debug=n page_tracker=on slub_min_objects=16 "
        "unmovable_isolate1=2:192M,3:224M,4:256M printktimer=0xfff0a000,0x534,0x538 "
        "androidboot.init_fatal_reboot_target=recovery "
        "androidboot.super_partition=system buildvariant=userdebug"
    ),
    "extra_cmdline": "",
}


def align_up(val: int, align: int) -> int:
    return (val + align - 1) & ~(align - 1)


def load_kernel_img_bytes(input_path: str) -> bytes:
    if zipfile.is_zipfile(input_path):
        with zipfile.ZipFile(input_path, "r") as zf:
            for candidate in zf.namelist():
                base = os.path.basename(candidate).lower()
                if base in ("kernel.img", "boot.img"):
                    print(f"[info] Reading {candidate} from zip archive {input_path}")
                    return zf.read(candidate)
        raise RuntimeError(f"No kernel.img or boot.img found inside {input_path}")
    with open(input_path, "rb") as f:
        return f.read()


def parse_boot_image(raw: bytes) -> tuple:
    if len(raw) < 1632 or raw[:8] != BOOT_MAGIC:
        raise RuntimeError("Input is not a valid ANDROID! boot/kernel image")

    (
        kernel_size,
        kernel_addr,
        ramdisk_size,
        ramdisk_addr,
        second_size,
        second_addr,
        tags_addr,
        page_size,
        header_version,
        os_version,
    ) = struct.unpack_from("<10I", raw, 8)

    name = raw[48:64].split(b"\x00", 1)[0].decode("latin1")
    cmdline = raw[64:576].split(b"\x00", 1)[0].decode("latin1")
    extra_cmdline = raw[608:1632].split(b"\x00", 1)[0].decode("latin1")

    if page_size not in (2048, 4096, 8192, 16384):
        raise RuntimeError(f"Unexpected boot image page_size={page_size}")

    k_off = page_size
    r_off = k_off + align_up(kernel_size, page_size)
    s_off = r_off + align_up(ramdisk_size, page_size)

    kernel_payload = raw[k_off : k_off + kernel_size]
    ramdisk_payload = raw[r_off : r_off + ramdisk_size] if ramdisk_size else b""
    second_payload = raw[s_off : s_off + second_size] if second_size else b""

    meta = {
        "kernel_addr": kernel_addr,
        "ramdisk_addr": ramdisk_addr,
        "second_addr": second_addr,
        "tags_addr": tags_addr,
        "page_size": page_size,
        "header_version": header_version,
        "os_version": os_version,
        "name": name,
        "cmdline": cmdline,
        "extra_cmdline": extra_cmdline,
    }
    return meta, kernel_payload, ramdisk_payload, second_payload


def find_embedded_dtb(uniloader_bin: bytes) -> bytes:
    candidates = []
    pos = 0
    while True:
        idx = uniloader_bin.find(FDT_MAGIC, pos)
        if idx < 0:
            break
        pos = idx + 4
        if idx + 40 > len(uniloader_bin):
            continue
        (
            totalsize,
            off_dt_struct,
            off_dt_strings,
            off_mem_rsvmap,
            version,
            last_comp_version,
        ) = struct.unpack_from(">6I", uniloader_bin, idx + 4)

        if (
            64 <= totalsize <= len(uniloader_bin) - idx
            and version == 17
            and last_comp_version <= 17
            and off_dt_struct < totalsize
            and off_dt_strings < totalsize
            and off_mem_rsvmap < totalsize
        ):
            blob = uniloader_bin[idx : idx + totalsize]
            is_catalog = (
                b"huawei,schumann-dtb-catalog-v1" in blob
                or b"huawei,everest-dtb-catalog-v1" in blob
            )
            is_kirin = b"hisilicon,kirin980" in blob
            page_aligned = (idx % 4096) == 0
            if is_catalog or is_kirin:
                score = (1 if is_catalog else 0, 1 if page_aligned else 0, totalsize)
                candidates.append((score, idx, blob))

    if not candidates:
        raise RuntimeError("Could not locate embedded Kirin 980 / Schumann DTB inside payload")

    candidates.sort(key=lambda item: item[0], reverse=True)
    best_score, best_idx, best_blob = candidates[0]
    print(
        f"[info] Extracted embedded DTB at offset 0x{best_idx:x} "
        f"({len(best_blob)} bytes, catalog={bool(best_score[0])}, 4K_aligned={bool(best_score[1])})"
    )
    has_boedvt2_node = b"lcd_kit_scm_boedvt2_nt35523_10p7" in best_blob
    has_boedvt2_compat = b"boedvt2-nt35523-10p7-1600p-video" in best_blob
    print(
        f"[info] BOE DVT2 check in DTB: node_present={has_boedvt2_node}, "
        f"full_compatible_present={has_boedvt2_compat}"
    )
    return best_blob


def rewrite_cmdline_selinux(cmdline: str, mode: str) -> str:
    tokens = [
        tok
        for tok in cmdline.split()
        if not tok.startswith("androidboot.selinux=") and not tok.startswith("enforcing=")
    ]
    if mode == "permissive":
        tokens.append("androidboot.selinux=permissive")
    elif mode != "enforcing":
        raise ValueError(f"Unsupported selinux mode: {mode}")
    return " ".join(tokens)


def cmd_extract(args: argparse.Namespace) -> None:
    os.makedirs(args.out_dir, exist_ok=True)
    raw = load_kernel_img_bytes(args.input)
    meta, kernel_payload, ramdisk_payload, second_payload = parse_boot_image(raw)

    header_path = os.path.join(args.out_dir, "header.json")
    with open(header_path, "w", encoding="utf-8", newline="\n") as f:
        json.dump(meta, f, indent=2)
        f.write("\n")
    print(f"[info] Saved boot image header metadata -> {header_path}")

    if ramdisk_payload:
        ramdisk_path = os.path.join(args.out_dir, "ramdisk.bin")
        with open(ramdisk_path, "wb") as f:
            f.write(ramdisk_payload)
    if second_payload:
        second_path = os.path.join(args.out_dir, "second.bin")
        with open(second_path, "wb") as f:
            f.write(second_payload)

    if kernel_payload[:2] == b"\x1f\x8b":
        uniloader_bin = gzip.decompress(kernel_payload)
        print(
            f"[info] Decompressed gzipped uniLoader payload "
            f"({len(kernel_payload)} -> {len(uniloader_bin)} bytes)"
        )
    else:
        uniloader_bin = kernel_payload

    dtb_blob = find_embedded_dtb(uniloader_bin)
    dtb_path = os.path.join(args.out_dir, "dtb")
    with open(dtb_path, "wb") as f:
        f.write(dtb_blob)
    print(f"[info] Saved uniLoader DTB blob -> {dtb_path}")


def cmd_repack(args: argparse.Namespace) -> None:
    meta = dict(DEFAULT_HEADER)
    ramdisk_payload = b""
    second_payload = b""

    if args.template_img:
        raw = load_kernel_img_bytes(args.template_img)
        meta, _, ramdisk_payload, second_payload = parse_boot_image(raw)
    elif args.template_json:
        with open(args.template_json, "r", encoding="utf-8") as f:
            meta.update(json.load(f))

    with open(args.kernel, "rb") as f:
        kernel_payload = f.read()

    cmdline = rewrite_cmdline_selinux(meta["cmdline"], args.selinux)
    extra_cmdline = meta.get("extra_cmdline", "")
    name_bytes = meta["name"].encode("latin1")[:15].ljust(16, b"\x00")

    if len(cmdline.encode("latin1")) >= 512:
        raise RuntimeError("Boot image cmdline exceeds 511 bytes")
    cmdline_bytes = cmdline.encode("latin1").ljust(512, b"\x00")
    extra_cmdline_bytes = extra_cmdline.encode("latin1")[:1023].ljust(1024, b"\x00")

    page_size = int(meta["page_size"])
    header_version = int(meta["header_version"])

    sha = hashlib.sha1()
    for blob in (kernel_payload, ramdisk_payload, second_payload):
        sha.update(blob)
        sha.update(struct.pack("<I", len(blob)))
    boot_id = sha.digest().ljust(32, b"\x00")

    hdr = bytearray(page_size)
    hdr[0:8] = BOOT_MAGIC
    struct.pack_into(
        "<10I",
        hdr,
        8,
        len(kernel_payload),
        int(meta["kernel_addr"]),
        len(ramdisk_payload),
        int(meta["ramdisk_addr"]),
        len(second_payload),
        int(meta["second_addr"]),
        int(meta["tags_addr"]),
        page_size,
        header_version,
        int(meta["os_version"]),
    )
    hdr[48:64] = name_bytes
    hdr[64:576] = cmdline_bytes
    hdr[576:608] = boot_id
    hdr[608:1632] = extra_cmdline_bytes
    if header_version >= 1:
        # recovery_dtbo_size (4), recovery_dtbo_offset (8), header_size (4) = 1648
        struct.pack_into("<IQI", hdr, 1632, 0, 0, 1648)

    def pad_page(b: bytes) -> bytes:
        if not b:
            return b""
        rem = len(b) % page_size
        return b + (b"\x00" * ((page_size - rem) % page_size))

    out_bytes = bytes(hdr) + pad_page(kernel_payload) + pad_page(ramdisk_payload) + pad_page(second_payload)
    os.makedirs(os.path.dirname(os.path.abspath(args.output)), exist_ok=True)
    with open(args.output, "wb") as f:
        f.write(out_bytes)
    print(
        f"[info] Packed {args.output} ({len(out_bytes)} bytes, "
        f"selinux={args.selinux}, page_size={page_size})"
    )


def main() -> int:
    parser = argparse.ArgumentParser(description="Schumann Kirin 980 kernel.img DTB extractor & repacker")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_ext = sub.add_parser("extract", help="Extract header.json and blob/dtb from kernel.img or ROM.zip")
    p_ext.add_argument("--input", "-i", required=True, help="Path to kernel.img or LineageOS .zip")
    p_ext.add_argument("--out-dir", "-o", required=True, help="Output directory for header.json and dtb")
    p_ext.set_defaults(func=cmd_extract)

    p_rep = sub.add_parser("repack", help="Pack uniLoader.gz into flashable Kirin 980 kernel.img")
    p_rep.add_argument("--kernel", "-k", required=True, help="Path to compiled uniLoader.gz")
    p_rep.add_argument("--output", "-o", required=True, help="Output kernel.img path")
    p_rep.add_argument("--template-img", help="Optional original kernel.img or ROM.zip to copy header from")
    p_rep.add_argument("--template-json", help="Optional header.json produced by extract")
    p_rep.add_argument(
        "--selinux",
        choices=("enforcing", "permissive"),
        default="enforcing",
        help="Configure kernel cmdline SELinux mode (default: enforcing)",
    )
    p_rep.set_defaults(func=cmd_repack)

    args = parser.parse_args()
    args.func(args)
    return 0


if __name__ == "__main__":
    sys.exit(main())
