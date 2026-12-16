#!/usr/bin/env python3
"""
Pure Python 3 stdlib Android Block-Based OTA (.transfer.list + .new.dat) converter.
Matches LineageOS 24 tools/releasetools/blockimgdiff.py (transfer list v4, 4096-byte
blocks, 1024-block max operand per 'new' command). Zero third-party dependencies.

Subcommands:
  sdat2img <transfer.list> <new.dat> <out_raw.img>
  img2sdat <in_raw.img> <out_dir> [--prefix vendor]
"""

import argparse
import os
import sys

BLOCK_SIZE = 4096
MAX_BLOCKS_PER_NEW_CMD = 1024
ZERO_BLOCK = b"\x00" * BLOCK_SIZE


def parse_rangeset(token: str) -> list:
    nums = [int(x) for x in token.strip().split(",")]
    if not nums or len(nums) != nums[0] + 1 or (nums[0] % 2) != 0:
        raise ValueError(f"Invalid rangeset token: {token!r}")
    return [(nums[i], nums[i + 1]) for i in range(1, len(nums), 2)]


def format_rangeset(ranges: list) -> str:
    flat = [str(len(ranges) * 2)]
    for start, end in ranges:
        flat.append(str(start))
        flat.append(str(end))
    return ",".join(flat)


def cmd_sdat2img(args: argparse.Namespace) -> None:
    with open(args.transfer_list, "r", encoding="utf-8") as tf:
        lines = [ln.strip() for ln in tf if ln.strip()]

    version = int(lines[0])
    if version < 1 or version > 4:
        raise RuntimeError(f"Unsupported transfer.list version: {version}")

    idx = 2
    if version >= 2:
        idx = 4

    commands = []
    max_block = 0
    for ln in lines[idx:]:
        parts = ln.split()
        cmd = parts[0]
        if cmd in ("new", "zero", "erase"):
            rset = parse_rangeset(parts[1])
            for _, end in rset:
                if end > max_block:
                    max_block = end
            if cmd == "new":
                commands.append(rset)

    os.makedirs(os.path.dirname(os.path.abspath(args.output_img)), exist_ok=True)
    with open(args.new_dat, "rb") as df, open(args.output_img, "wb") as out:
        if max_block > 0:
            out.truncate(max_block * BLOCK_SIZE)
        for rset in commands:
            for start, end in rset:
                byte_len = (end - start) * BLOCK_SIZE
                data = df.read(byte_len)
                if len(data) != byte_len:
                    raise RuntimeError(
                        f"Unexpected EOF in {args.new_dat} for block range [{start}, {end})"
                    )
                out.seek(start * BLOCK_SIZE)
                out.write(data)

    print(f"[sdat2img] Wrote {args.output_img} ({max_block * BLOCK_SIZE} bytes, {max_block} blocks)")


def split_ranges_by_limit(ranges: list, limit: int) -> list:
    chunks = []
    cur = []
    cur_blocks = 0
    for start, end in ranges:
        pos = start
        while pos < end:
            take = min(end - pos, limit - cur_blocks)
            cur.append((pos, pos + take))
            cur_blocks += take
            pos += take
            if cur_blocks == limit:
                chunks.append(cur)
                cur = []
                cur_blocks = 0
    if cur:
        chunks.append(cur)
    return chunks


def cmd_img2sdat(args: argparse.Namespace) -> None:
    os.makedirs(args.out_dir, exist_ok=True)
    file_size = os.path.getsize(args.input_img)
    if file_size % BLOCK_SIZE != 0:
        raise RuntimeError(f"Input image size {file_size} is not a multiple of {BLOCK_SIZE}")
    total_blocks = file_size // BLOCK_SIZE

    nonzero_ranges = []
    zero_ranges = []

    new_dat_path = os.path.join(args.out_dir, f"{args.prefix}.new.dat")
    patch_dat_path = os.path.join(args.out_dir, f"{args.prefix}.patch.dat")
    transfer_path = os.path.join(args.out_dir, f"{args.prefix}.transfer.list")

    total_new_blocks = 0
    with open(args.input_img, "rb") as inf, open(new_dat_path, "wb") as newf:
        for blk_idx in range(total_blocks):
            blk = inf.read(BLOCK_SIZE)
            if blk == ZERO_BLOCK:
                if zero_ranges and zero_ranges[-1][1] == blk_idx:
                    zero_ranges[-1] = (zero_ranges[-1][0], blk_idx + 1)
                else:
                    zero_ranges.append((blk_idx, blk_idx + 1))
            else:
                newf.write(blk)
                total_new_blocks += 1
                if nonzero_ranges and nonzero_ranges[-1][1] == blk_idx:
                    nonzero_ranges[-1] = (nonzero_ranges[-1][0], blk_idx + 1)
                else:
                    nonzero_ranges.append((blk_idx, blk_idx + 1))

    with open(patch_dat_path, "wb"):
        pass

    out_lines = [
        "4\n",
        f"{total_new_blocks}\n",
        "0\n",
        "0\n",
    ]
    if zero_ranges:
        # Erase full partition upfront before writing non-zero ranges (matches full OTA convention)
        out_lines.append(f"erase 2,0,{total_blocks}\n")

    for chunk in split_ranges_by_limit(nonzero_ranges, MAX_BLOCKS_PER_NEW_CMD):
        out_lines.append(f"new {format_rangeset(chunk)}\n")

    with open(transfer_path, "w", encoding="utf-8", newline="\n") as tf:
        tf.writelines(out_lines)

    print(
        f"[img2sdat] Generated {transfer_path} + {new_dat_path} "
        f"({total_new_blocks}/{total_blocks} data blocks)"
    )


def main() -> int:
    parser = argparse.ArgumentParser(description="Android sdat2img / img2sdat v4 converter")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_s2i = sub.add_parser("sdat2img", help="Convert transfer.list + new.dat to raw ext4 image")
    p_s2i.add_argument("transfer_list")
    p_s2i.add_argument("new_dat")
    p_s2i.add_argument("output_img")
    p_s2i.set_defaults(func=cmd_sdat2img)

    p_i2s = sub.add_parser("img2sdat", help="Convert raw ext4 image to v4 transfer.list + new.dat")
    p_i2s.add_argument("input_img")
    p_i2s.add_argument("out_dir")
    p_i2s.add_argument("--prefix", default="vendor")
    p_i2s.set_defaults(func=cmd_img2sdat)

    args = parser.parse_args()
    args.func(args)
    return 0


if __name__ == "__main__":
    sys.exit(main())
