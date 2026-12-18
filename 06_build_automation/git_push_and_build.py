#!/usr/bin/env python3
"""
Interactive Windows/Linux Git Push & Cloud Build Launcher for Schumann (SCM-W09).
Uses official git.exe (with Git Credential Manager GUI sign-in on Windows) to push
commits to GitHub, then reuses Git's stored credential to trigger GitHub Actions
with either 'boot_only' or 'full_rom' mode without requiring a second login.
"""

import json
import os
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import webbrowser

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
REPO_ROOT = os.path.abspath(os.path.join(SCRIPT_DIR, ".."))
DEFAULT_OWNER_REPO = "loveelysia5291/hw-lineageos"


def setup_env_paths() -> None:
    local_app = os.environ.get("LOCALAPPDATA", "")
    prog_files = os.environ.get("ProgramFiles", r"C:\Program Files")
    extra_dirs = [
        os.path.join(local_app, "Programs", "Git", "cmd"),
        os.path.join(prog_files, "Git", "cmd"),
        os.path.join(local_app, "Programs", "gh", "bin"),
        os.path.join(prog_files, "GitHub CLI"),
    ]
    cur_path = os.environ.get("PATH", "")
    prepend = [d for d in extra_dirs if d and os.path.isdir(d) and d.lower() not in cur_path.lower()]
    if prepend:
        os.environ["PATH"] = os.pathsep.join(prepend + [cur_path])


def get_origin_owner_repo(git_exe: str) -> str:
    res = subprocess.run(
        [git_exe, "-C", REPO_ROOT, "remote", "get-url", "origin"],
        capture_output=True,
        text=True,
    )
    url = res.stdout.strip()
    if "github.com" in url:
        tail = url.split("github.com", 1)[1].lstrip(":/").rstrip("/")
        if tail.endswith(".git"):
            tail = tail[:-4]
        parts = [p for p in tail.split("/") if p]
        if len(parts) == 2:
            return f"{parts[0]}/{parts[1]}"
    return DEFAULT_OWNER_REPO


def get_git_stored_github_token(git_exe: str) -> str:
    proc = subprocess.run(
        [git_exe, "-C", REPO_ROOT, "credential", "fill"],
        input="protocol=https\nhost=github.com\n\n",
        capture_output=True,
        text=True,
    )
    if proc.returncode != 0:
        return ""
    for line in proc.stdout.splitlines():
        if line.startswith("password="):
            return line.split("=", 1)[1].strip()
    return ""


def gh_api(method: str, url: str, token: str, payload=None, extra_headers=None, timeout: int = 60):
    curl_exe = shutil.which("curl.exe") or shutil.which("curl")
    if curl_exe:
        import tempfile

        hdrs = {
            "Accept": "application/vnd.github+json",
            "Authorization": f"Bearer {token}",
            "User-Agent": "schumann-lineageos24-git-launcher",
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
                raise RuntimeError(f"GitHub API {method} {url} HTTP {code}: {body_txt.strip()}")
            return code, (json.loads(body_txt) if body_txt.strip() else {})
        finally:
            if tmp_data_path and os.path.exists(tmp_data_path):
                os.remove(tmp_data_path)

    headers = {
        "Accept": "application/vnd.github+json",
        "Authorization": f"Bearer {token}",
        "User-Agent": "schumann-lineageos24-git-launcher",
        "X-GitHub-Api-Version": "2022-11-28",
    }
    if extra_headers:
        headers.update(extra_headers)

    data = None
    if payload is not None:
        if hasattr(payload, "read") or isinstance(payload, (bytes, bytearray)):
            data = payload
        else:
            data = json.dumps(payload).encode("utf-8")
            headers.setdefault("Content-Type", "application/json")

    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        body = resp.read()
        return resp.status, (json.loads(body.decode("utf-8")) if body else {})


def upload_local_rom_to_release(owner_repo: str, token: str, local_file: str) -> None:
    api_base = f"https://api.github.com/repos/{owner_repo}"
    tag = "v0-base-rom"
    print(f"正在上傳本地檔案 {local_file} 至 GitHub Release '{tag}'...")
    try:
        _, rel_info = gh_api("GET", f"{api_base}/releases/tags/{tag}", token)
        for asset in rel_info.get("assets", []):
            gh_api("DELETE", f"{api_base}/releases/assets/{asset['id']}", token)
    except urllib.error.HTTPError as err:
        if err.code != 404:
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
    print(f"[OK] 已上傳 {fname} ({fsize / (1024 * 1024):.1f} MiB)")


def main() -> int:
    setup_env_paths()
    os.chdir(REPO_ROOT)

    git_exe = shutil.which("git")
    if not git_exe:
        print("找不到 git.exe，改用內建 Python Cloud Builder...")
        from github_cloud_builder import main as cloud_main
        return cloud_main()

    owner_repo = get_origin_owner_repo(git_exe)

    print("==================================================================")
    print("  Huawei MediaPad M6 (SCM-W09) LineageOS 24 一鍵 Git 推送與雲端編譯")
    print(f"  目標儲存庫: https://github.com/{owner_repo}")
    print("==================================================================\n")

    if "--dry-run" in sys.argv:
        print(f"[DRY-RUN OK] git={git_exe}, repo={owner_repo}")
        return 0

    # Stage & commit any new working tree edits if present
    subprocess.run([git_exe, "add", "-A"], check=True)
    diff_chk = subprocess.run([git_exe, "diff", "--cached", "--quiet"])
    if diff_chk.returncode != 0:
        subprocess.run(
            [
                git_exe,
                "commit",
                "-m",
                "schumann: update Huawei-Dev/android_kernel_huawei_kirin980@android@17 build suite",
            ],
            check=True,
        )

    print("[步驟 1/2] 正在透過 Git 推送至 GitHub（若尚未登入，將自動彈出 GitHub 登入視窗）...")
    push_res = subprocess.run([git_exe, "push", "-u", "origin", "main"])
    if push_res.returncode != 0:
        print("\n[提示] 一般推送未通過（可能遠端有舊紀錄衝突），正在嘗試同步覆寫 (--force)...")
        push_res = subprocess.run([git_exe, "push", "-u", "origin", "main", "--force"])
        if push_res.returncode != 0:
            print("\n[錯誤] Git 推送失敗，請確認彈出的 GitHub 登入視窗已完成授權後重試。")
            return 1

    print("\n[OK] 程式碼與核心修補已成功推送到 GitHub！\n")
    print("[步驟 2/2] 請選擇雲端編譯模式 (Build Mode):")
    print("  [1] boot_only           — 單獨編譯 boot.img / kernel.img (約 6 分鐘，同時輸出 enforcing 與 permissive)")
    print("  [2] full_rom_enforcing  — 編譯完整 SELinux 強制模式全包 (.zip + vendor_fixed.img + odm_fixed.img，經 secilc 驗證)")
    print("  [3] full_rom_permissive — 編譯完整 SELinux 寬容模式全包 (.zip + vendor_fixed.img + odm_fixed.img，除錯備援)")
    print("  [4] 僅推送程式碼，稍後自行到 GitHub 網頁點選 Run workflow")

    choice = input("\n請輸入選項 [1/2/3/4，直接按 Enter 預設為 2 (完整強制模式全包)]: ").strip()
    if choice == "4":
        url = f"https://github.com/{owner_repo}/actions/workflows/build_schumann_kernel.yml"
        print(f"\n完成！您可隨時前往以下網址啟動編譯：\n  {url}")
        return 0

    if choice in ("1", "boot_only", "boot"):
        build_mode = "boot_only"
    elif choice in ("3", "full_rom_permissive", "permissive"):
        build_mode = "full_rom_permissive"
    else:
        build_mode = "full_rom_enforcing"

    rom_input = ""
    if build_mode.startswith("full_rom"):
        rom_input = input(
            "選填：原版 ROM .zip 本地路徑或下載網址 (直接按 Enter 則自動使用 Repo 現有設定): "
        ).strip().strip('"')

    token = get_git_stored_github_token(git_exe)
    api_base = f"https://api.github.com/repos/{owner_repo}"

    if token:
        try:
            rom_url = ""
            if rom_input:
                if os.path.isfile(rom_input):
                    upload_local_rom_to_release(owner_repo, token, rom_input)
                else:
                    rom_url = rom_input

            time.sleep(1.5)
            gh_api(
                "POST",
                f"{api_base}/actions/workflows/build_schumann_kernel.yml/dispatches",
                token,
                {
                    "ref": "main",
                    "inputs": {
                        "build_mode": build_mode,
                        "rom_or_kernel_url": rom_url,
                        "publish_release": True,
                    },
                },
            )
            print("\n==================================================================")
            print(f"  已成功啟動 GitHub Actions 雲端編譯！(模式: {build_mode})")
            print(f"  即時編譯進度: https://github.com/{owner_repo}/actions")
            print(f"  成品下載頁面: https://github.com/{owner_repo}/releases")
            print("==================================================================")
            return 0
        except Exception as err:
            print(f"\n[提示] Git 憑證直接觸發 Actions 未成功 ({err})，改用 GitHub CLI / 網頁啟動...")

    gh_exe = shutil.which("gh")
    if gh_exe:
        auth_chk = subprocess.run([gh_exe, "auth", "status"], capture_output=True)
        if auth_chk.returncode != 0:
            print("正在開啟瀏覽器授權 GitHub Actions workflow 權限...")
            subprocess.run(
                [gh_exe, "auth", "login", "--hostname", "github.com", "--git-protocol", "https", "--web", "--scopes", "repo,workflow"]
            )
        cmd = [
            gh_exe,
            "workflow",
            "run",
            "build_schumann_kernel.yml",
            "--repo",
            owner_repo,
            "-f",
            f"build_mode={build_mode}",
            "-f",
            "publish_release=true",
        ]
        if rom_input and not os.path.isfile(rom_input):
            cmd.extend(["-f", f"rom_or_kernel_url={rom_input}"])
        if subprocess.run(cmd).returncode == 0:
            print("\n==================================================================")
            print(f"  已成功啟動 GitHub Actions 雲端編譯！(模式: {build_mode})")
            print(f"  即時編譯進度: https://github.com/{owner_repo}/actions")
            print(f"  成品下載頁面: https://github.com/{owner_repo}/releases")
            print("==================================================================")
            return 0

    wf_url = f"https://github.com/{owner_repo}/actions/workflows/build_schumann_kernel.yml"
    print("\n==================================================================")
    print("  程式碼已成功推送！正在為您開啟 GitHub Actions 頁面，")
    print(f"  請點選右上角「Run workflow」並選擇 {build_mode} 開始編譯：")
    print(f"  {wf_url}")
    print("==================================================================")
    webbrowser.open(wf_url)
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        print("\n已取消操作。")
        sys.exit(1)
