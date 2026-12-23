#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Compiles 03_device_huawei_schumann/fingerprint/fingerprint.schumann.c into an
# Android Bionic-compatible AArch64 HAL module (fingerprint.schumann.so) using
# standard aarch64-linux-gnu-gcc (-nostdlib) and minimal Bionic stub DSOs.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
SRC_C="${REPO_ROOT}/03_device_huawei_schumann/fingerprint/fingerprint.schumann.c"
OUT_SO="${1:-${REPO_ROOT}/out/fingerprint.schumann.so}"

CC_BIN="${AARCH64_CC:-aarch64-linux-gnu-gcc}"
if ! command -v "${CC_BIN}" >/dev/null 2>&1; then
    echo "ERROR: ${CC_BIN} not found. Install gcc-aarch64-linux-gnu." >&2
    exit 1
fi

TMP_DIR="$(mktemp -d /tmp/fp_shim_build.XXXXXX)"
trap 'rm -rf "${TMP_DIR}"' EXIT

cat > "${TMP_DIR}/libc_stub.c" <<'EOF'
int open(const char *pathname, int flags, ...) { (void)pathname; (void)flags; return -1; }
long read(int fd, void *buf, unsigned long count) { (void)fd; (void)buf; (void)count; return 0; }
long lseek(int fd, long offset, int whence) { (void)fd; (void)offset; (void)whence; return 0; }
int close(int fd) { (void)fd; return 0; }
int poll(void *fds, unsigned long nfds, int timeout_ms) { (void)fds; (void)nfds; (void)timeout_ms; return 0; }
int usleep(unsigned int usec) { (void)usec; return 0; }
void *memset(void *s, int c, unsigned long n) { (void)c; (void)n; return s; }
int pthread_mutex_init(void *mutex, const void *attr) { (void)mutex; (void)attr; return 0; }
int pthread_mutex_lock(void *mutex) { (void)mutex; return 0; }
int pthread_mutex_unlock(void *mutex) { (void)mutex; return 0; }
int pthread_create(void *thread, const void *attr, void *(*start_routine)(void *), void *arg) {
    (void)thread; (void)attr; (void)start_routine; (void)arg; return 0;
}
int pthread_detach(unsigned long thread) { (void)thread; return 0; }
EOF

cat > "${TMP_DIR}/libc.map" <<'EOF'
LIBC {
    global:
        open;
        read;
        lseek;
        close;
        poll;
        usleep;
        memset;
        pthread_mutex_init;
        pthread_mutex_lock;
        pthread_mutex_unlock;
        pthread_create;
        pthread_detach;
    local: *;
};
EOF

cat > "${TMP_DIR}/libdl_stub.c" <<'EOF'
void *dlopen(const char *filename, int flags) { (void)filename; (void)flags; return 0; }
void *dlsym(void *handle, const char *symbol) { (void)handle; (void)symbol; return 0; }
const char *dlerror(void) { return 0; }
EOF

cat > "${TMP_DIR}/libdl.map" <<'EOF'
LIBC {
    global:
        dlopen;
        dlsym;
        dlerror;
    local: *;
};
EOF

cat > "${TMP_DIR}/liblog_stub.c" <<'EOF'
int __android_log_print(int prio, const char *tag, const char *fmt, ...) {
    (void)prio; (void)tag; (void)fmt; return 0;
}
EOF

cat > "${TMP_DIR}/liblog.map" <<'EOF'
LIBLOG {
    global:
        __android_log_print;
    local: *;
};
EOF

"${CC_BIN}" -shared -fPIC -nostdlib     -Wl,-soname,libc.so     -Wl,--version-script="${TMP_DIR}/libc.map"     "${TMP_DIR}/libc_stub.c" -o "${TMP_DIR}/libc.so"

"${CC_BIN}" -shared -fPIC -nostdlib     -Wl,-soname,libdl.so     -Wl,--version-script="${TMP_DIR}/libdl.map"     "${TMP_DIR}/libdl_stub.c" -o "${TMP_DIR}/libdl.so"

"${CC_BIN}" -shared -fPIC -nostdlib     -Wl,-soname,liblog.so     -Wl,--version-script="${TMP_DIR}/liblog.map"     "${TMP_DIR}/liblog_stub.c" -o "${TMP_DIR}/liblog.so"

mkdir -p "$(dirname "${OUT_SO}")"

"${CC_BIN}" -std=c11 -O2 -fPIC -shared -nostdlib     -Wall -Wextra -Werror -fvisibility=hidden     -Wl,-soname,fingerprint.schumann.so     -Wl,--hash-style=gnu     -Wl,--no-undefined     "${SRC_C}"     -L"${TMP_DIR}" -lc -ldl -llog     -o "${OUT_SO}"

echo "[info] Built Bionic AArch64 HAL module: ${OUT_SO} ($(stat -c%s "${OUT_SO}") bytes)"
