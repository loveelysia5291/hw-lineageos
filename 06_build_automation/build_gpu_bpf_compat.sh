#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Compiles 03_device_huawei_schumann/gpu_bpf_compat/gpu_bpf_compat.c into a
# freestanding static AArch64 ELF binary so it runs under SELinux `bpfloader`
# without CAP_FOWNER/CAP_FSETID or Bionic library dependencies.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
SRC_C="${REPO_ROOT}/03_device_huawei_schumann/gpu_bpf_compat/gpu_bpf_compat.c"
OUT_BIN="${1:-${REPO_ROOT}/out/gpu_bpf_compat}"

CC_BIN="${AARCH64_CC:-aarch64-linux-gnu-gcc}"
if ! command -v "${CC_BIN}" >/dev/null 2>&1; then
    echo "ERROR: ${CC_BIN} not found. Install gcc-aarch64-linux-gnu." >&2
    exit 1
fi

mkdir -p "$(dirname "${OUT_BIN}")"

"${CC_BIN}" -std=c11 -O2 -static -nostdlib -fno-stack-protector \
    -fno-asynchronous-unwind-tables -Wall -Wextra -Werror \
    -Wl,-e,_start -Wl,--build-id=none \
    "${SRC_C}" -o "${OUT_BIN}"

echo "[info] Built freestanding AArch64 gpu_bpf_compat: ${OUT_BIN} ($(stat -c%s "${OUT_BIN}") bytes)"
