#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""
Normalizes LineageOS build.prop & OTA metadata files for Huawei MediaPad M6 10.8 (SCM-W09 / schumann)
to the authentic stock EMUI 10 C636 release-keys fingerprint (`HWSCM`, fixing the `WHSCM` typo) and
authentic shipping API level (`ro.product.first_api_level=28`), preserving UID/GID, mode, and SELinux xattrs.
"""

import os
import re
import sys

STOCK_FINGERPRINT = "HUAWEI/SCM-W09/HWSCM:10/HUAWEISCM-W09/10.0.0.230C636:user/release-keys"
STOCK_SHIPPING_API = "28"
STOCK_BUILD_FLAVOR = "SCM-W09-user"
STOCK_BUILD_DESC = "SCM-W09-user 10.0.0 HUAWEISCM-W09 230-OVS-LGRP3 release-keys"

FP_LINE_RE = re.compile(r"^(ro\.(?:[a-z0-9_]+\.)?build\.fingerprint)=.*$", re.MULTILINE)
API_LINE_RE = re.compile(r"^(ro\.product\.first_api_level)=.*$", re.MULTILINE)
CHAR_LINE_RE = re.compile(r"^(ro\.build\.characteristics)=.*$", re.MULTILINE)
TAGS_LINE_RE = re.compile(r"^(ro\.(?:[a-z0-9_]+\.)?build\.tags)=.*$", re.MULTILINE)
BUILD_TYPE_RE = re.compile(r"^(ro\.(?:[a-z0-9_]+\.)?build\.type)=.*$", re.MULTILINE)
BUILD_FLAVOR_RE = re.compile(r"^(ro\.build\.flavor)=.*$", re.MULTILINE)
BUILD_DESC_RE = re.compile(r"^(ro\.build\.description)=.*$", re.MULTILINE)
# Drop LineageOS-specific read-only props that flag the ROM as a custom build, plus any
# global ro.build.version.emui left in base ROM images (Dolby gets it locally via GOT hook).
LINEAGE_PROP_RE = re.compile(
    r"^ro\.(?:lineage[A-Za-z0-9_.]*|lineagelegal\.[A-Za-z0-9_.]*|cm\.[A-Za-z0-9_.]*|modversion[A-Za-z0-9_.]*|build\.version\.emui)=.*\n?",
    re.MULTILINE,
)


def normalize_build_prop_text(text: str) -> str:
    out = text.replace("\r\n", "\n")
    out = out.replace(
        "HUAWEI/SCM-W09/WHSCM:10/HUAWEISCM-W09/",
        "HUAWEI/SCM-W09/HWSCM:10/HUAWEISCM-W09/",
    )
    out = FP_LINE_RE.sub(rf"\1={STOCK_FINGERPRINT}", out)
    out = API_LINE_RE.sub(rf"\1={STOCK_SHIPPING_API}", out)
    out = CHAR_LINE_RE.sub(r"\1=tablet", out)
    out = TAGS_LINE_RE.sub(r"\1=release-keys", out)
    # Present a consistent user (release) build instead of the LineageOS userdebug one.
    out = BUILD_TYPE_RE.sub(r"\1=user", out)
    out = BUILD_FLAVOR_RE.sub(rf"\1={STOCK_BUILD_FLAVOR}", out)
    out = BUILD_DESC_RE.sub(rf"\1={STOCK_BUILD_DESC}", out)
    out = LINEAGE_PROP_RE.sub("", out)
    return out


def patch_file_preserving_xattr(filepath: str, default_selinux_ctx: str = "") -> bool:
    st = os.lstat(filepath)
    old_xattr = None
    if hasattr(os, "getxattr"):
        try:
            old_xattr = os.getxattr(filepath, b"security.selinux")
        except OSError:
            old_xattr = None

    with open(filepath, "r", encoding="utf-8", errors="surrogateescape") as fp:
        orig = fp.read()

    updated = normalize_build_prop_text(orig)
    if updated == orig:
        return False

    with open(filepath, "w", encoding="utf-8", errors="surrogateescape", newline="\n") as fp:
        fp.write(updated)

    try:
        os.chown(filepath, st.st_uid, st.st_gid)
    except PermissionError:
        pass
    os.chmod(filepath, st.st_mode & 0o7777)

    if hasattr(os, "setxattr"):
        if old_xattr is not None:
            os.setxattr(filepath, b"security.selinux", old_xattr)
        elif default_selinux_ctx:
            os.setxattr(filepath, b"security.selinux", default_selinux_ctx.encode("ascii") + b"\x00")
    return True


def patch_mount_tree(root_dir: str, default_selinux_ctx: str = "") -> int:
    changed = 0
    for cur_root, dirs, files in os.walk(root_dir):
        rel = os.path.relpath(cur_root, root_dir)
        depth = 0 if rel == "." else len(rel.split(os.sep))
        if depth >= 4:
            dirs[:] = []
        for fn in files:
            if fn == "build.prop":
                full = os.path.join(cur_root, fn)
                if os.path.islink(full):
                    continue
                if patch_file_preserving_xattr(full, default_selinux_ctx):
                    print(f"[build-prop] Normalized {full}")
                    changed += 1
    return changed


def patch_ota_metadata_dir(rom_dir: str) -> None:
    for rel in (
        os.path.join("META-INF", "com", "google", "android", "updater-script"),
        os.path.join("META-INF", "com", "android", "metadata"),
        os.path.join("META-INF", "com", "android", "metadata.pb"),
    ):
        p = os.path.join(rom_dir, rel)
        if os.path.isfile(p):
            raw = open(p, "rb").read()
            new_raw = raw.replace(
                b"HUAWEI/SCM-W09/WHSCM:10/HUAWEISCM-W09/",
                b"HUAWEI/SCM-W09/HWSCM:10/HUAWEISCM-W09/",
            )
            if new_raw != raw:
                with open(p, "wb") as fp:
                    fp.write(new_raw)
                print(f"[build-prop] Updated OTA metadata fingerprint in {rel}")


def update_op_list_min_size(op_list_path: str, part: str, new_sz: int) -> None:
    if not os.path.isfile(op_list_path):
        return
    txt = open(op_list_path, "r", encoding="utf-8").read().replace("\r\n", "\n")
    pat = re.compile(rf"^(resize\s+{re.escape(part)}(?:_[ab])?\s+)(\d+)", re.MULTILINE)

    def repl(m: re.Match) -> str:
        cur = int(m.group(2))
        return f"{m.group(1)}{max(cur, new_sz)}"

    new_txt = pat.sub(repl, txt)
    if new_txt != txt:
        with open(op_list_path, "w", encoding="utf-8", newline="\n") as fp:
            fp.write(new_txt)


def main() -> None:
    if len(sys.argv) < 2:
        print(
            f"Usage: {sys.argv[0]} <--ota-dir ROM_DIR | --update-op-list OP_LIST PART SIZE | PATH [CTX]>",
            file=sys.stderr,
        )
        sys.exit(1)
    if sys.argv[1] == "--ota-dir":
        patch_ota_metadata_dir(sys.argv[2])
        return
    if sys.argv[1] == "--update-op-list":
        update_op_list_min_size(sys.argv[2], sys.argv[3], int(sys.argv[4]))
        return
    target = sys.argv[1]
    ctx = sys.argv[2] if len(sys.argv) > 2 else ""
    if os.path.isfile(target):
        patch_file_preserving_xattr(target, ctx)
    elif os.path.isdir(target):
        patch_mount_tree(target, ctx)
    else:
        raise FileNotFoundError(target)


if __name__ == "__main__":
    main()
