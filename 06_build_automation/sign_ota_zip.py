#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""
Android / LineageOS Recovery Whole-File OTA Signer & Dual-Cert Recovery Patcher
(`SignApk.java -w` / AOSP `bootable/recovery/verifier.cpp` compatible).

Modes:
  1. `--prepare-rom-dir <rom_dir>`:
     - Writes `META-INF/com/android/otacert` with the signing X.509 certificate.
     - Injects the signing X.509 certificate into `recovery.img`'s ramdisk
       (`system/etc/security/otacerts.zip`) alongside any existing vendor/ROM
       certificate (`testkey.x509.pem`), recomputes `ANDROID!` header + SHA-1 ID
       and `AVB0`/`AVBf` SHA-256 hash descriptors, and ensures `updater-script`
       flashes `recovery.img` to `/dev/block/by-name/recovery_ramdisk`.
  2. `--sign-zip <rom.zip>`:
     - Stream-hashes `[0 .. eocd_offset + 20)` with SHA-256 (constant ~16 MiB RAM
       on multi-GB archives), signs the digest via RSA-2048 PKCS#1 v1.5
       (`SHA256withRSA`), encodes a BoringSSL-compatible PKCS#7 v1 `SignedData`
       DER block (no CMS signedAttributes, `IssuerAndSerialNumber`, detached
       `pkcs7-data`), writes the standard 6-byte `0xff 0xff` Android whole-file
       OTA footer into the ZIP EOCD comment, and self-verifies the signed file.
"""

import argparse
import base64
import gzip
import hashlib
import io
import os
import shutil
import struct
import subprocess
import sys
import tempfile
import zlib
import zipfile

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
DEFAULT_CERT = os.path.join(SCRIPT_DIR, "keys", "lineage_schumann_ota.x509.pem")
DEFAULT_KEY = os.path.join(SCRIPT_DIR, "keys", "lineage_schumann_ota.key.pem")

# Standard ASN.1 OIDs (DER encoded)
OID_PKCS7_DATA = bytes.fromhex("06092a864886f70d010701")          # 1.2.840.113549.1.7.1
OID_PKCS7_SIGNED_DATA = bytes.fromhex("06092a864886f70d010702")   # 1.2.840.113549.1.7.2
OID_SHA256 = bytes.fromhex("0609608648016503040201")              # 2.16.840.1.101.3.4.2.1
OID_RSA_ENCRYPTION = bytes.fromhex("06092a864886f70d010101")      # 1.2.840.113549.1.1.1
ASN1_NULL = b"\x05\x00"


def find_openssl() -> str:
    cand = shutil.which("openssl")
    if cand:
        return cand
    for win_p in (
        os.path.join(os.environ.get("LOCALAPPDATA", ""), "Programs", "Git", "usr", "bin", "openssl.exe"),
        r"C:\Program Files\Git\usr\bin\openssl.exe",
    ):
        if os.path.isfile(win_p):
            return win_p
    raise RuntimeError("openssl executable not found on PATH")


def der_len(n: int) -> bytes:
    if n < 0x80:
        return bytes([n])
    b = n.to_bytes((n.bit_length() + 7) // 8, "big")
    return bytes([0x80 | len(b)]) + b


def der_tlv(tag: int, body: bytes) -> bytes:
    return bytes([tag]) + der_len(len(body)) + body


def der_read_tlv(buf: bytes, pos: int):
    if pos >= len(buf):
        raise ValueError("ASN.1 DER unexpected EOF")
    tag = buf[pos]
    pos += 1
    first = buf[pos]
    pos += 1
    if first < 0x80:
        length = first
    else:
        nlen = first & 0x7F
        length = int.from_bytes(buf[pos : pos + nlen], "big")
        pos += nlen
    val_start = pos
    val_end = pos + length
    if val_end > len(buf):
        raise ValueError("ASN.1 DER truncated value")
    return tag, buf[val_start:val_end], buf[val_start - (1 + (1 if first < 0x80 else 1 + (first & 0x7F))) : val_end], val_end


def pem_cert_to_der(pem_bytes: bytes) -> bytes:
    lines = []
    in_cert = False
    for ln in pem_bytes.decode("ascii", errors="ignore").splitlines():
        s = ln.strip()
        if s == "-----BEGIN CERTIFICATE-----":
            in_cert = True
            continue
        if s == "-----END CERTIFICATE-----":
            break
        if in_cert and s:
            lines.append(s)
    if not lines:
        raise ValueError("No PEM CERTIFICATE block found")
    return base64.b64decode("".join(lines))


def extract_issuer_and_serial_tlvs(cert_der: bytes):
    """
    X.509 Certificate ::= SEQUENCE { tbsCertificate TBSCertificate, ... }
    TBSCertificate ::= SEQUENCE {
        version [0] EXPLICIT Version DEFAULT v1,
        serialNumber CertificateSerialNumber (INTEGER),
        signature AlgorithmIdentifier,
        issuer Name (SEQUENCE), ...
    }
    Returns (issuer_full_tlv, serial_full_tlv).
    """
    tag, cert_seq, _, _ = der_read_tlv(cert_der, 0)
    if tag != 0x30:
        raise ValueError("Certificate is not ASN.1 SEQUENCE")
    tag, tbs_seq, _, _ = der_read_tlv(cert_seq, 0)
    if tag != 0x30:
        raise ValueError("TBSCertificate is not ASN.1 SEQUENCE")
    pos = 0
    t0, _, full0, pos = der_read_tlv(tbs_seq, pos)
    if t0 == 0xA0:  # optional [0] EXPLICIT version present (v3)
        t_ser, _, serial_tlv, pos = der_read_tlv(tbs_seq, pos)
    else:
        t_ser, serial_tlv = t0, full0
    if t_ser != 0x02:
        raise ValueError(f"Expected serialNumber INTEGER (0x02), got 0x{t_ser:02x}")
    # skip signature AlgorithmIdentifier
    _, _, _, pos = der_read_tlv(tbs_seq, pos)
    t_iss, _, issuer_tlv, _ = der_read_tlv(tbs_seq, pos)
    if t_iss != 0x30:
        raise ValueError(f"Expected issuer SEQUENCE (0x30), got 0x{t_iss:02x}")
    return issuer_tlv, serial_tlv


def build_signapk_pkcs7_der(cert_der: bytes, sig_bytes: bytes) -> bytes:
    """
    Builds exact PKCS#7 v1 SignedData DER matching AOSP SignApk.java & BoringSSL d2i_PKCS7():
      ContentInfo {
        contentType = pkcs7-signedData (1.2.840.113549.1.7.2),
        content = [0] EXPLICIT SignedData {
          version = 1,
          digestAlgorithms = SET { SEQUENCE { id-sha256, NULL } },
          contentInfo = SEQUENCE { pkcs7-data },
          certificates = [0] IMPLICIT { cert_der },
          signerInfos = SET {
            SEQUENCE {
              version = 1,
              issuerAndSerialNumber = SEQUENCE { issuer, serialNumber },
              digestAlgorithm = SEQUENCE { id-sha256, NULL },
              digestEncryptionAlgorithm = SEQUENCE { rsaEncryption, NULL },
              encryptedDigest = OCTET STRING (sig_bytes)
            }
          }
        }
      }
    """
    issuer_tlv, serial_tlv = extract_issuer_and_serial_tlvs(cert_der)
    ver_1 = der_tlv(0x02, b"\x01")
    alg_sha256 = der_tlv(0x30, OID_SHA256 + ASN1_NULL)
    alg_rsa = der_tlv(0x30, OID_RSA_ENCRYPTION + ASN1_NULL)

    signer_info = der_tlv(
        0x30,
        ver_1
        + der_tlv(0x30, issuer_tlv + serial_tlv)
        + alg_sha256
        + alg_rsa
        + der_tlv(0x04, sig_bytes),
    )
    signed_data = der_tlv(
        0x30,
        ver_1
        + der_tlv(0x31, alg_sha256)
        + der_tlv(0x30, OID_PKCS7_DATA)
        + der_tlv(0xA0, cert_der)
        + der_tlv(0x31, signer_info),
    )
    return der_tlv(0x30, OID_PKCS7_SIGNED_DATA + der_tlv(0xA0, signed_data))


def rsa_sign_sha256_digest(digest32: bytes, key_pem_path: str) -> bytes:
    assert len(digest32) == 32
    ossl = find_openssl()
    with tempfile.NamedTemporaryFile(delete=False) as tf:
        tf.write(digest32)
        dpath = tf.name
    try:
        res = subprocess.run(
            [ossl, "pkeyutl", "-sign", "-in", dpath, "-inkey", key_pem_path, "-pkeyopt", "digest:sha256"],
            capture_output=True,
            check=True,
        )
        return res.stdout
    finally:
        if os.path.exists(dpath):
            os.remove(dpath)


def verify_whole_ota_zip(zip_path: str, expected_cert_pem: bytes):
    """
    Simulates AOSP bootable/recovery/verifier.cpp whole-file verification + OpenSSL PKCS#7 & RSA check.
    """
    ossl = find_openssl()
    fsize = os.path.getsize(zip_path)
    if fsize < 28:
        raise RuntimeError("ZIP too small")

    with open(zip_path, "rb") as f:
        f.seek(fsize - 6)
        footer = f.read(6)
        sig_start, m0, m1, comment_size = struct.unpack("<HBBH", footer)
        if m0 != 0xFF or m1 != 0xFF:
            raise RuntimeError("Missing 0xffff whole-file OTA footer marker")
        if sig_start <= 6 or sig_start > comment_size:
            raise RuntimeError(f"Invalid sig_start={sig_start} vs comment_size={comment_size}")

        eocd_size = comment_size + 22
        if fsize < eocd_size:
            raise RuntimeError("File smaller than EOCD + comment")
        f.seek(fsize - eocd_size)
        eocd = f.read(eocd_size)
        if eocd[:4] != b"PK\x05\x06":
            raise RuntimeError("EOCD magic mismatch at computed offset")
        hdr_comment_len = struct.unpack_from("<H", eocd, 20)[0]
        if hdr_comment_len != comment_size:
            raise RuntimeError(f"EOCD comment_len {hdr_comment_len} != footer comment_size {comment_size}")
        if b"PK\x05\x06" in eocd[4:]:
            raise RuntimeError("Forbidden secondary EOCD marker found inside comment/signature!")

        pkcs7_der = eocd[eocd_size - sig_start : eocd_size - 6]

        # Stream-compute SHA-256 over [0 .. fsize - comment_size - 2)
        signed_len = fsize - comment_size - 2
        f.seek(0)
        h = hashlib.sha256()
        rem = signed_len
        while rem > 0:
            chunk = f.read(min(16 * 1024 * 1024, rem))
            if not chunk:
                raise RuntimeError("Unexpected EOF while hashing signed range")
            h.update(chunk)
            rem -= len(chunk)
        digest32 = h.digest()

    # 1. Verify OpenSSL parses PKCS#7 DER cleanly and extracts certificate
    p7 = subprocess.run(
        [ossl, "pkcs7", "-inform", "DER", "-print_certs"],
        input=pkcs7_der,
        capture_output=True,
        check=True,
    )
    extracted_der = pem_cert_to_der(p7.stdout)
    expected_der = pem_cert_to_der(expected_cert_pem)
    if extracted_der != expected_der:
        raise RuntimeError("Certificate inside PKCS#7 signature does not match expected cert!")

    # 2. Extract raw encryptedDigest from SignerInfo and cryptographically verify via OpenSSL RSA public key
    _, ci_seq, _, _ = der_read_tlv(pkcs7_der, 0)
    _, _, _, pos = der_read_tlv(ci_seq, 0)
    _, sd_exp, _, _ = der_read_tlv(ci_seq, pos)
    _, sd_seq, _, _ = der_read_tlv(sd_exp, 0)
    p = 0
    for _ in range(4):  # version, digestAlgorithms, contentInfo, certificates[0]
        _, _, _, p = der_read_tlv(sd_seq, p)
    _, si_set, _, _ = der_read_tlv(sd_seq, p)
    _, si_seq, _, _ = der_read_tlv(si_set, 0)
    sp = 0
    for _ in range(4):  # version, issuerAndSerial, digestAlg, digestEncAlg
        _, _, _, sp = der_read_tlv(si_seq, sp)
    t_oct, enc_digest, _, _ = der_read_tlv(si_seq, sp)
    if t_oct != 0x04:
        raise RuntimeError("Could not locate SignerInfo encryptedDigest OCTET STRING")

    with tempfile.TemporaryDirectory() as td:
        cert_f = os.path.join(td, "cert.pem")
        pub_f = os.path.join(td, "pub.pem")
        dig_f = os.path.join(td, "dig.bin")
        sig_f = os.path.join(td, "sig.bin")
        with open(cert_f, "wb") as fp:
            fp.write(expected_cert_pem)
        with open(dig_f, "wb") as fp:
            fp.write(digest32)
        with open(sig_f, "wb") as fp:
            fp.write(enc_digest)
        pub_pem = subprocess.run([ossl, "x509", "-in", cert_f, "-pubkey", "-noout"], capture_output=True, check=True).stdout
        with open(pub_f, "wb") as fp:
            fp.write(pub_pem)
        subprocess.run(
            [ossl, "pkeyutl", "-verify", "-in", dig_f, "-sigfile", sig_f, "-pubin", "-inkey", pub_f, "-pkeyopt", "digest:sha256"],
            capture_output=True,
            check=True,
        )
    print(f"[ota-sign] VERIFIED whole-file PKCS#7 SHA-256 signature on {zip_path} ({fsize:,d} bytes, sig={len(pkcs7_der)} bytes)")


def sign_whole_ota_zip(zip_path: str, cert_pem_path: str, key_pem_path: str):
    cert_pem = open(cert_pem_path, "rb").read()
    cert_der = pem_cert_to_der(cert_pem)

    fsize = os.path.getsize(zip_path)
    tail_len = min(65557, fsize)
    with open(zip_path, "r+b") as f:
        f.seek(fsize - tail_len)
        tail = f.read(tail_len)
        eocd_rel = tail.rfind(b"PK\x05\x06")
        if eocd_rel < 0:
            raise RuntimeError(f"Could not find 32-bit ZIP EOCD in {zip_path}")
        # Check for ZIP64 locator right before EOCD (Android Recovery verifier rejects ZIP64 EOCD on <4GiB zips)
        if eocd_rel >= 20 and tail[eocd_rel - 20 : eocd_rel - 16] == b"PK\x06\x07":
            _, _, _, _, tot_e, cd_sz, cd_off, _ = struct.unpack_from("<4sHHHHIIH", tail, eocd_rel)
            if tot_e == 0xFFFF or cd_sz == 0xFFFFFFFF or cd_off == 0xFFFFFFFF:
                raise RuntimeError("ZIP uses ZIP64 EOCD fields; repack <4GiB OTA zip with standard 32-bit EOCD (`zip -fz-`).")

        eocd_abs = (fsize - tail_len) + eocd_rel
        signed_len = eocd_abs + 20  # Everything up to (excluding) the 2-byte comment_len field!

        f.seek(0)
        h = hashlib.sha256()
        rem = signed_len
        while rem > 0:
            chunk = f.read(min(16 * 1024 * 1024, rem))
            if not chunk:
                raise RuntimeError("Unexpected EOF while hashing ZIP")
            h.update(chunk)
            rem -= len(chunk)
        digest32 = h.digest()

        sig_bytes = rsa_sign_sha256_digest(digest32, key_pem_path)
        pkcs7_der = build_signapk_pkcs7_der(cert_der, sig_bytes)
        if b"PK\x05\x06" in pkcs7_der:
            raise RuntimeError("RARE collision: PKCS#7 signature contained PK\\x05\\x06 bytes")

        prefix = b"signed by SignApk\x00"
        sig_start = len(pkcs7_der) + 6
        comment_size = len(prefix) + sig_start
        footer = struct.pack("<HBBH", sig_start, 0xFF, 0xFF, comment_size)
        comment = prefix + pkcs7_der + footer

        f.seek(signed_len)
        f.write(struct.pack("<H", comment_size) + comment)
        f.truncate()

    verify_whole_ota_zip(zip_path, cert_pem)


def align_up(val: int, align: int) -> int:
    return (val + align - 1) & ~(align - 1)


def patch_recovery_img_otacerts(recovery_img_path: str, extra_cert_pem: bytes) -> bool:
    """
    Adds `lineage_schumann_ota.x509.pem` into `system/etc/security/otacerts.zip`
    inside `recovery.img` (preserving existing certs so BOTH original Huawei-Dev
    builds and our signed builds pass Recovery signature verification), and updates
    the `ANDROID!` header + unsigned `AVB0`/`AVBf` SHA-256 hash footer.
    """
    raw = open(recovery_img_path, "rb").read()
    if len(raw) < 4096 or raw[:8] != b"ANDROID!":
        print(f"[ota-sign] Skipping {recovery_img_path}: not an ANDROID! image")
        return False

    k_sz, k_addr, r_sz, r_addr, s_sz, s_addr, tags_addr, pg_sz, hdr_ver, os_ver = struct.unpack_from("<10I", raw, 8)
    if k_sz != 0 or s_sz != 0 or pg_sz == 0:
        print(f"[ota-sign] Skipping {recovery_img_path}: unexpected k_sz={k_sz} s_sz={s_sz} pg_sz={pg_sz}")
        return False

    ramdisk_gz = raw[pg_sz : pg_sz + r_sz]
    if ramdisk_gz[:2] != b"\x1f\x8b":
        print(f"[ota-sign] Skipping {recovery_img_path}: ramdisk is not gzip-compressed")
        return False

    cpio = gzip.decompress(ramdisk_gz)
    out_cpio = bytearray()
    pos = 0
    patched_otacerts = False
    while pos + 110 <= len(cpio):
        if cpio[pos : pos + 6] != b"070701":
            raise RuntimeError(f"Unexpected cpio magic at {pos} in {recovery_img_path}")
        hdr_ascii = cpio[pos : pos + 110]
        filesize = int(hdr_ascii[54:62], 16)
        namesize = int(hdr_ascii[94:102], 16)
        nm_start = pos + 110
        nm_raw = cpio[nm_start : nm_start + namesize]
        nm = nm_raw[:-1].decode("utf-8", errors="replace")
        data_start = align_up(nm_start + namesize, 4)
        fdata = cpio[data_start : data_start + filesize]
        next_pos = align_up(data_start + filesize, 4)

        if nm in ("system/etc/security/otacerts.zip", "etc/security/otacerts.zip"):
            zbuf = io.BytesIO()
            with zipfile.ZipFile(io.BytesIO(fdata), "r") as zin, zipfile.ZipFile(zbuf, "w", zipfile.ZIP_DEFLATED) as zout:
                for item in zin.infolist():
                    if item.filename != "lineage_schumann_ota.x509.pem":
                        zout.writestr(item, zin.read(item.filename))
                zi = zipfile.ZipInfo("lineage_schumann_ota.x509.pem", date_time=(2026, 1, 1, 0, 0, 0))
                zi.external_attr = 0o644 << 16
                zout.writestr(zi, extra_cert_pem)
            fdata = zbuf.getvalue()
            is_upper = any(65 <= b <= 70 for b in hdr_ascii[6:110])
            sz_hex = (f"{len(fdata):08X}" if is_upper else f"{len(fdata):08x}").encode("ascii")
            hdr_ascii = hdr_ascii[:54] + sz_hex + hdr_ascii[62:]
            patched_otacerts = True

        out_cpio.extend(hdr_ascii)
        out_cpio.extend(nm_raw)
        out_cpio.extend(b"\x00" * (align_up(110 + namesize, 4) - (110 + namesize)))
        out_cpio.extend(fdata)
        out_cpio.extend(b"\x00" * (align_up(len(fdata), 4) - len(fdata)))
        pos = next_pos
        if nm == "TRAILER!!!":
            if pos < len(cpio):
                out_cpio.extend(cpio[pos:])
            break

    if not patched_otacerts:
        print(f"[ota-sign] No otacerts.zip found inside {recovery_img_path}")
        return False

    gz_buf = io.BytesIO()
    with gzip.GzipFile(filename="", mode="wb", compresslevel=9, fileobj=gz_buf, mtime=0) as gz:
        gz.write(bytes(out_cpio))
    new_ramdisk_gz = gz_buf.getvalue()

    new_hdr = bytearray(raw[:pg_sz])
    struct.pack_into("<I", new_hdr, 16, len(new_ramdisk_gz))
    # Recompute mkbootimg 20-byte SHA-1 header ID at offset 576
    sha1 = hashlib.sha1()
    sha1.update(struct.pack("<I", 0))  # kernel_size == 0
    sha1.update(new_ramdisk_gz)
    sha1.update(struct.pack("<I", len(new_ramdisk_gz)))
    sha1.update(struct.pack("<I", 0))  # second_size == 0
    if hdr_ver >= 1:
        rec_dtbo_sz = struct.unpack_from("<I", new_hdr, 1632)[0]
        sha1.update(struct.pack("<I", rec_dtbo_sz))
    new_hdr[576:608] = sha1.digest() + b"\x00" * 12

    r_padded_len = align_up(len(new_ramdisk_gz), pg_sz)
    boot_body = bytes(new_hdr) + new_ramdisk_gz + b"\x00" * (r_padded_len - len(new_ramdisk_gz))

    # Update unsigned AVB0 + AVBf footer if present
    if len(raw) >= len(boot_body) + 256 + 64 and raw[-64:-60] == b"AVBf":
        f_magic, f_maj, f_min, orig_sz, vbm_off, vbm_sz = struct.unpack(">4sIIQQQ", raw[-64:-28])
        avb_blk = bytearray(raw[vbm_off : vbm_off + vbm_sz])
        if avb_blk[:4] == b"AVB0":
            _, _, _, auth_sz, aux_sz, alg = struct.unpack_from(">4sIIQQI", avb_blk, 0)
            if alg == 0 and auth_sz == 0:
                p = 256
                while p + 16 <= 256 + aux_sz:
                    tag, nb = struct.unpack_from(">QQ", avb_blk, p)
                    if nb == 0 or p + 16 + nb > 256 + aux_sz:
                        break
                    if tag == 2 and nb >= 116:
                        _, halg_raw, plen, slen, dlen, _ = struct.unpack_from(">Q32sIIII", avb_blk, p + 16)
                        halg = halg_raw.split(b"\x00", 1)[0].decode("ascii", "ignore").lower()
                        salt_off = p + 16 + 116 + plen
                        dig_off = salt_off + slen
                        salt = bytes(avb_blk[salt_off : salt_off + slen])
                        if halg == "sha256" and dlen == 32:
                            new_dig = hashlib.sha256(salt + boot_body).digest()
                            struct.pack_into(">Q", avb_blk, p + 16, len(boot_body))
                            avb_blk[dig_off : dig_off + 32] = new_dig
                    p += 16 + nb

                new_vbm_off = align_up(len(boot_body), 4096)
                if new_vbm_off + len(avb_blk) + 64 <= len(raw):
                    new_footer = bytearray(raw[-64:])
                    struct.pack_into(">QQ", new_footer, 12, len(boot_body), new_vbm_off)
                    out_img = bytearray(len(raw))
                    out_img[: len(boot_body)] = boot_body
                    out_img[new_vbm_off : new_vbm_off + len(avb_blk)] = avb_blk
                    out_img[-64:] = new_footer
                    with open(recovery_img_path, "wb") as fp:
                        fp.write(out_img)
                    print(f"[ota-sign] Patched dual-cert otacerts.zip + AVB0 hash in {recovery_img_path} ({len(out_img):,d} bytes)")
                    return True

    with open(recovery_img_path, "wb") as fp:
        fp.write(boot_body)
    print(f"[ota-sign] Patched dual-cert otacerts.zip in {recovery_img_path} ({len(boot_body):,d} bytes)")
    return True


def prepare_rom_dir(rom_dir: str, cert_pem_path: str):
    cert_pem = open(cert_pem_path, "rb").read()
    otacert_dst = os.path.join(rom_dir, "META-INF", "com", "android", "otacert")
    if os.path.isdir(os.path.dirname(otacert_dst)):
        with open(otacert_dst, "wb") as fp:
            fp.write(cert_pem)
        print(f"[ota-sign] Updated {otacert_dst}")

    rec_img = os.path.join(rom_dir, "recovery.img")
    if os.path.isfile(rec_img):
        if patch_recovery_img_otacerts(rec_img, cert_pem):
            updater = os.path.join(rom_dir, "META-INF", "com", "google", "android", "updater-script")
            if os.path.isfile(updater):
                utxt = open(updater, "r", encoding="utf-8").read()
                if "/dev/block/by-name/recovery_ramdisk" not in utxt:
                    anchor = 'ui_print("Patching recovery_vendor image unconditionally...");'
                    inject = (
                        'ui_print("Patching recovery_ramdisk image unconditionally...");\n'
                        'package_extract_file("recovery.img", "/dev/block/by-name/recovery_ramdisk");\n'
                    )
                    if anchor in utxt:
                        utxt = utxt.replace(anchor, inject + anchor, 1)
                    else:
                        utxt = utxt.rstrip("\n") + "\n" + inject
                    with open(updater, "w", encoding="utf-8", newline="\n") as fp:
                        fp.write(utxt)
                    print("[ota-sign] Added recovery_ramdisk flash step to updater-script")


def main():
    ap = argparse.ArgumentParser(description="Sign LineageOS OTA zip & inject dual-cert recovery otacerts")
    ap.add_argument("--cert", default=os.environ.get("OTA_SIGNING_CERT_PEM", DEFAULT_CERT))
    ap.add_argument("--key", default=os.environ.get("OTA_SIGNING_KEY_PEM", DEFAULT_KEY))
    ap.add_argument("--prepare-rom-dir", help="Update META-INF/com/android/otacert & recovery.img before zipping")
    ap.add_argument("--sign-zip", help="Sign whole-file OTA .zip and self-verify")
    ap.add_argument("--verify-zip", help="Verify an already-signed whole-file OTA .zip")
    args = ap.parse_args()

    if args.prepare_rom_dir:
        prepare_rom_dir(args.prepare_rom_dir, args.cert)
    if args.sign_zip:
        sign_whole_ota_zip(args.sign_zip, args.cert, args.key)
    if args.verify_zip:
        verify_whole_ota_zip(args.verify_zip, open(args.cert, "rb").read())


if __name__ == "__main__":
    main()
