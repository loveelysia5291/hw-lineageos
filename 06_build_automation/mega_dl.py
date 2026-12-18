#!/usr/bin/env python3
"""
Streaming Mega.nz public file downloader & AES-128-CTR decryptor.
Supports modern https://mega.nz/file/<ID>#<KEY> and legacy https://mega.nz/#!<ID>!<KEY>.
Requires: pycryptodome (Crypto.Cipher.AES, Crypto.Util.Counter)
"""

import base64
import json
import os
import re
import struct
import sys
import urllib.request
from Crypto.Cipher import AES
from Crypto.Util import Counter


def b64url_decode(s: str) -> bytes:
    s = s.replace("-", "+").replace("_", "/")
    pad = (-len(s)) % 4
    if pad:
        s += "=" * pad
    return base64.b64decode(s)


def parse_mega_url(url: str) -> tuple:
    m = re.search(r"mega\.nz/file/([A-Za-z0-9_-]+)#([A-Za-z0-9_-]+)", url)
    if m:
        return m.group(1), m.group(2)
    m = re.search(r"mega\.nz/#!([A-Za-z0-9_-]+)!([A-Za-z0-9_-]+)", url)
    if m:
        return m.group(1), m.group(2)
    raise ValueError(f"Unsupported Mega.nz URL format: {url}")


def download_mega(url: str, out_path: str) -> None:
    file_id, raw_key = parse_mega_url(url)
    key_bytes = b64url_decode(raw_key)
    if len(key_bytes) < 32:
        raise ValueError(f"Invalid Mega key length: {len(key_bytes)}")

    k = struct.unpack(">8I", key_bytes[:32])
    aes_key = struct.pack(">4I", k[0] ^ k[4], k[1] ^ k[5], k[2] ^ k[6], k[3] ^ k[7])
    nonce_8 = struct.pack(">2I", k[4], k[5])

    req = urllib.request.Request(
        "https://g.api.mega.co.nz/cs?id=1",
        data=json.dumps([{"a": "g", "g": 1, "p": file_id}]).encode("utf-8"),
        headers={"Content-Type": "application/json", "User-Agent": "Mozilla/5.0"},
    )
    with urllib.request.urlopen(req, timeout=30) as resp:
        info = json.loads(resp.read().decode("utf-8"))

    if not isinstance(info, list) or not isinstance(info[0], dict) or "g" not in info[0]:
        raise RuntimeError(f"Mega API error or quota exceeded: {info}")

    dl_url = info[0]["g"]
    total_size = int(info[0]["s"])

    # Decrypt filename from attributes if present
    fname = "mega_download.bin"
    if "at" in info[0]:
        at_dec = AES.new(aes_key, AES.MODE_CBC, b"\x00" * 16).decrypt(b64url_decode(info[0]["at"]))
        if at_dec.startswith(b"MEGA"):
            end_brace = at_dec.rfind(b"}")
            if end_brace > 4:
                at_json = json.loads(at_dec[4 : end_brace + 1].decode("utf-8", errors="replace"))
                fname = at_json.get("n", fname)

    print(f"[mega_dl] Downloading '{fname}' ({total_size / (1024 * 1024):.1f} MiB) -> {out_path}")
    os.makedirs(os.path.dirname(os.path.abspath(out_path)), exist_ok=True)

    ctr = Counter.new(64, prefix=nonce_8, initial_value=0)
    cipher = AES.new(aes_key, AES.MODE_CTR, counter=ctr)

    dl_req = urllib.request.Request(dl_url, headers={"User-Agent": "Mozilla/5.0"})
    written = 0
    chunk_sz = 4 * 1024 * 1024
    next_pct = 10
    with urllib.request.urlopen(dl_req, timeout=120) as stream, open(out_path, "wb") as out_f:
        while True:
            buf = stream.read(chunk_sz)
            if not buf:
                break
            out_f.write(cipher.decrypt(buf))
            written += len(buf)
            pct = int(written * 100 / max(total_size, 1))
            if pct >= next_pct:
                print(f"  -> {pct}% ({written / (1024 * 1024):.1f} MiB)")
                next_pct += 10

    if written != total_size:
        raise RuntimeError(f"Incomplete Mega download: got {written} bytes, expected {total_size}")
    print(f"[mega_dl] Completed '{fname}' ({written} bytes)")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        print(f"Usage: {sys.argv[0]} <mega_url> <output_file>", file=sys.stderr)
        sys.exit(1)
    download_mega(sys.argv[1], sys.argv[2])
