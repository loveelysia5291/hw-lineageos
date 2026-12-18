#!/usr/bin/env python3
"""
Zero-dependency Windows/Linux GitHub Cloud Firmware Builder for Schumann (SCM-W09).
Uses only Python 3 stdlib (no git.exe or gh.exe required on Windows!).

What it does automatically:
  1. Initializes the target GitHub repository if empty, then uploads all project
     files (removing obsolete directories automatically via atomic tree replacement,
     and preserving executable 100755 modes on .sh scripts) in a single commit.
  2. Accepts:
       - BLANK (press Enter) to reuse existing SCHUMANN_ROM_OR_KERNEL_URL secret
         or existing GitHub Release attachment in your repository;
       - A local path to lineage-24.0-20261206-RELEASE-schumann.zip (or boot.img /
         kernel.img), uploading it to Release 'v0-base-rom'; OR
       - A download URL (Mega.nz / Google Drive / SourceForge / direct link).
  3. Triggers the GitHub Actions workflow 'build_schumann_kernel.yml' (supporting
     fast boot.img-only mode or full ROM .zip repack) and prints live URLs.
"""

import base64
import getpass
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = os.path.abspath(os.path.join(SCRIPT_DIR, ".."))
DEFAULT_REPO = "loveelysia5291/hw-lineageos"

SKIP_DIRS = {".git", "__pycache__", "build_work", "out"}
SKIP_EXTS = {".pyc", ".pyo"}


def gh_api(method: str, url: str, token: str, payload=None, extra_headers=None, timeout: int = 60):
    curl_exe = shutil.which("curl.exe") or shutil.which("curl")
    if curl_exe:
        hdrs = {
            "Accept": "application/vnd.github+json",
            "Authorization": f"Bearer {token}",
            "User-Agent": "schumann-lineageos24-cloud-builder",
            "X-GitHub-Api-Version": "2022-11-28",
        }
        if extra_headers:
            hdrs.update(extra_headers)
        tmp_data_path = None
        cmd = [curl_exe, "-K", "-", "--max-time", str(timeout)]
        try:
            if payload is not None:
                if hasattr(payload, "name") and os.path.isfile(payload.name):
                    cmd.extend(["--data-binary", f"@{payload.name}"])
                else:
                    raw_bytes = (
                        payload
                        if isinstance(payload, (bytes, bytearray))
                        else json.dumps(payload).encode("utf-8")
                    )
                    if not isinstance(payload, (bytes, bytearray)):
                        hdrs.setdefault("Content-Type", "application/json")
                    tf = tempfile.NamedTemporaryFile(delete=False)
                    tf.write(raw_bytes)
                    tf.close()
                    tmp_data_path = tf.name
                    cmd.extend(["--data-binary", f"@{tmp_data_path}"])
            cfg_lines = [
                f'url = "{url}"',
                f'request = "{method}"',
                "silent",
                "show-error",
                'write-out = "\\n__HTTP_CODE__:%{http_code}"',
            ]
            for hk, hv in hdrs.items():
                cfg_lines.append(f'header = "{hk}: {hv}"')
            res = subprocess.run(
                cmd,
                input="\n".join(cfg_lines) + "\n",
                capture_output=True,
                text=True,
            )
            if res.returncode != 0:
                raise RuntimeError(f"curl failed ({res.returncode}): {res.stderr.strip()}")
            body_txt, _, code_str = res.stdout.rpartition("\n__HTTP_CODE__:")
            code = int(code_str.strip()) if code_str.strip().isdigit() else 0
            if code >= 400:
                raise RuntimeError(f"GitHub API {method} {url} failed ({code}): {body_txt.strip()}")
            return code, (json.loads(body_txt) if body_txt.strip() else {})
        finally:
            if tmp_data_path and os.path.exists(tmp_data_path):
                os.remove(tmp_data_path)
    headers = {
        "Accept": "application/vnd.github+json",
        "Authorization": f"Bearer {token}",
        "User-Agent": "schumann-lineageos24-cloud-builder",
        "X-GitHub-Api-Version": "2022-11-28",
    }
    if extra_headers:
        headers.update(extra_headers)

    data = None
    if payload is not None:
        if isinstance(payload, (bytes, bytearray)):
            data = payload
        elif hasattr(payload, "read"):
            data = payload
        else:
            data = json.dumps(payload).encode("utf-8")
            headers.setdefault("Content-Type", "application/json")

    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            body = resp.read()
            if not body:
                return resp.status, {}
            return resp.status, json.loads(body.decode("utf-8"))
    except urllib.error.HTTPError as e:
        err_body = e.read().decode("utf-8", errors="replace")
        raise RuntimeError(f"GitHub API {method} {url} failed ({e.code}): {err_body}") from e


def collect_repo_files(root: str) -> list:
    items = []
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = sorted(d for d in dirnames if d not in SKIP_DIRS)
        for fn in sorted(filenames):
            if os.path.splitext(fn)[1].lower() in SKIP_EXTS:
                continue
            full = os.path.join(dirpath, fn)
            rel = os.path.relpath(full, root).replace("\\", "/")
            if os.path.getsize(full) > 50 * 1024 * 1024:
                continue
            mode = "100755" if rel.endswith(".sh") else "100644"
            items.append((rel, full, mode))
    return items


def ensure_repo_initialized(owner_repo: str, token: str) -> tuple:
    api_base = f"https://api.github.com/repos/{owner_repo}"
    _, repo_info = gh_api("GET", api_base, token)
    branch = repo_info.get("default_branch") or "main"

    try:
        _, ref_info = gh_api("GET", f"{api_base}/git/ref/heads/{branch}", token)
        return branch, ref_info["object"]["sha"]
    except RuntimeError as err:
        if "(404)" not in str(err) and "(409)" not in str(err):
            raise
        print(f"[info] Initializing empty repository {owner_repo} on branch '{branch}'...")
        readme_bytes = open(os.path.join(REPO_ROOT, "README.md"), "rb").read()
        gh_api(
            "PUT",
            f"{api_base}/contents/README.md",
            token,
            {
                "message": "Initial commit",
                "content": base64.b64encode(readme_bytes).decode("ascii"),
                "branch": branch,
            },
        )
        time.sleep(1.5)
        _, ref_info = gh_api("GET", f"{api_base}/git/ref/heads/{branch}", token)
        return branch, ref_info["object"]["sha"]


def upload_all_files(owner_repo: str, token: str) -> str:
    api_base = f"https://api.github.com/repos/{owner_repo}"
    branch, head_sha = ensure_repo_initialized(owner_repo, token)
    files = collect_repo_files(REPO_ROOT)
    print(f"[1/3] Uploading {len(files)} files to {owner_repo}@{branch}...")

    tree_entries = []
    for idx, (rel, full, mode) in enumerate(files, 1):
        raw = open(full, "rb").read()
        _, blob = gh_api(
            "POST",
            f"{api_base}/git/blobs",
            token,
            {"content": base64.b64encode(raw).decode("ascii"), "encoding": "base64"},
        )
        tree_entries.append(
            {
                "path": rel,
                "mode": mode,
                "type": "blob",
                "sha": blob["sha"],
            }
        )
        if idx % 10 == 0 or idx == len(files):
            print(f"  -> Uploaded {idx}/{len(files)} blobs")

    _, new_tree = gh_api("POST", f"{api_base}/git/trees", token, {"tree": tree_entries})
    _, new_commit = gh_api(
        "POST",
        f"{api_base}/git/commits",
        token,
        {
            "message": "schumann: switch to android_kernel_huawei_kirin980@android@17 direct Image.gz boot",
            "tree": new_tree["sha"],
            "parents": [head_sha],
        },
    )
    gh_api(
        "PATCH",
        f"{api_base}/git/refs/heads/{branch}",
        token,
        {"sha": new_commit["sha"], "force": True},
    )
    print(f"[info] Committed tree -> {new_commit['sha'][:10]} on branch '{branch}'")
    return branch


def upload_local_rom_to_release(owner_repo: str, token: str, local_file: str) -> None:
    api_base = f"https://api.github.com/repos/{owner_repo}"
    tag = "v0-base-rom"
    print(f"[2/3] Uploading local file {local_file} to GitHub Release '{tag}'...")

    try:
        _, rel_info = gh_api("GET", f"{api_base}/releases/tags/{tag}", token)
        for asset in rel_info.get("assets", []):
            gh_api("DELETE", f"{api_base}/releases/assets/{asset['id']}", token)
    except RuntimeError as err:
        if "(404)" not in str(err):
            raise
        _, rel_info = gh_api(
            "POST",
            f"{api_base}/releases",
            token,
            {
                "tag_name": tag,
                "name": "Original Base ROM Input for Automated Build",
                "body": "Holds original Schumann ROM .zip / boot.img input for GitHub Actions.",
                "prerelease": True,
            },
        )

    upload_tmpl = rel_info["upload_url"].split("{", 1)[0]
    fname = os.path.basename(local_file)
    fsize = os.path.getsize(local_file)
    upload_url = f"{upload_tmpl}?name={urllib.parse.quote(fname)}"

    with open(local_file, "rb") as f:
        gh_api(
            "POST",
            upload_url,
            token,
            payload=f,
            extra_headers={
                "Content-Type": "application/octet-stream",
                "Content-Length": str(fsize),
            },
            timeout=3600,
        )
    print(f"[info] Uploaded {fname} ({fsize / (1024 * 1024):.1f} MiB) to Release '{tag}'")


def trigger_workflow(owner_repo: str, token: str, branch: str, rom_url: str, build_mode: str) -> None:
    print(f"[3/3] Triggering GitHub Actions firmware build workflow (mode: {build_mode})...")
    api_base = f"https://api.github.com/repos/{owner_repo}"
    time.sleep(2.0)
    gh_api(
        "POST",
        f"{api_base}/actions/workflows/build_schumann_kernel.yml/dispatches",
        token,
        {
            "ref": branch,
            "inputs": {
                "build_mode": build_mode,
                "rom_or_kernel_url": rom_url,
                "publish_release": True,
            },
        },
    )
    print("\n==================================================================")
    print("SUCCESS! Cloud firmware build has started on GitHub Actions!")
    print(f"  Watch live progress: https://github.com/{owner_repo}/actions")
    print("  Download finished kernel_schumann_enforcing.img / signed FIXED .zip:")
    print(f"                       https://github.com/{owner_repo}/releases")
    print("==================================================================")


def parse_owner_repo(raw: str) -> str:
    s = raw.strip().rstrip("/")
    if not s:
        return DEFAULT_REPO
    if s.endswith(".git"):
        s = s[:-4]
    if "github.com/" in s:
        s = s.split("github.com/", 1)[1]
    parts = [p for p in s.split("/") if p]
    if len(parts) != 2:
        raise ValueError(f"Expected 'username/repo' or GitHub URL, got: {raw!r}")
    return f"{parts[0]}/{parts[1]}"


def main() -> int:
    print("=== Huawei MediaPad M6 (SCM-W09) LineageOS 24 GitHub Cloud Builder ===")
    raw_repo = input(f"1. Enter your GitHub repository [default: {DEFAULT_REPO}]: ").strip()
    owner_repo = parse_owner_repo(raw_repo)

    token = os.environ.get("GITHUB_TOKEN", "").strip()
    if not token:
        token = getpass.getpass("2. Paste your GitHub Personal Access Token (needs repo + workflow): ").strip()
    if not token:
        print("ERROR: GitHub token is required.", file=sys.stderr)
        return 1

    rom_input = input(
        "3. Optional ROM .zip / boot.img path or URL (press ENTER to reuse repo secret / existing Release): "
    ).strip().strip('"')

    print("\n4. Select Build Mode:")
    print("   [1] boot_only           — Compile standalone Permissive kernel_schumann_permissive.img ONLY (fast ~6 min)")
    print("   [2] full_rom_permissive — Compile Permissive kernel + OTA-signed full ROM .zip (~14 min, recommended default)")
    print("   [3] full_rom_enforcing  — Compile Enforcing kernel + OTA-signed full ROM .zip (~17 min, experimental)")
    mode_ans = input("   Enter choice [1/2/3, default: 2]: ").strip()
    if mode_ans in ("1", "boot_only", "boot"):
        build_mode = "boot_only"
    elif mode_ans in ("3", "full_rom_enforcing", "enforcing"):
        build_mode = "full_rom_enforcing"
    else:
        build_mode = "full_rom_permissive"

    branch = upload_all_files(owner_repo, token)

    if rom_input and os.path.isfile(rom_input):
        upload_local_rom_to_release(owner_repo, token, rom_input)
        trigger_workflow(owner_repo, token, branch, "", build_mode)
    else:
        trigger_workflow(owner_repo, token, branch, rom_input, build_mode)

    return 0


if __name__ == "__main__":
    sys.exit(main())
