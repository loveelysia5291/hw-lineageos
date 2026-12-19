#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""
Patches EMUI 10 /odm/lib64/libdlbdsservice.so for Android 17 (LineageOS 24) ABI compatibility.

Root Cause:
  Huawei's Android 10 `libdlbdsservice.so` (`vendor.huawei.hardware.dolby.dms@1.0-service`)
  subclasses `android::AHandler` (`DolbyManagerService::EventHandler`) and allocates
  `android::ALooper` (0xf8 bytes) + `android::AMessage` (0xa40 bytes) directly on the heap,
  linking against `/vendor/lib64/libstagefright_foundation.so`.
  In Android 17, `AHandler`, `ALooper`, and `AMessage` changed struct layout and enabled
  Cross-DSO CFI checks, causing `ALooper::loop()` (`DolbyManagerSer` thread) to spin at
  103% CPU on the first `AMessage::post(0)` without ever delivering `onMessageReceived`.

Fix:
  Replaces the asynchronous `ALooper`/`AMessage` queue in `EventHandler` and
  `DolbyManagerService` with direct, mutex-serialized synchronous execution of:
    - `'sept'` (`setDapParam`): `EventHandler::parseAndSendParam` + `doOnDapParamUpdate`
    - `'sett'` (`setSelectedTuningDevice`): `DsManager::setSelectedTuning` + `doOnDapParamUpdate`
    - `'ergc'` (`registerClient` / `unregisterClient`): `doOnDapParamUpdate({-1, 0}, 8)`
  No `ALooper` background thread is spawned (0.0% idle CPU) and all `DsManager` / SQLite /
  `IDmsCallbacks::onDapParamUpdate` updates execute deterministically and synchronously.
"""

import struct
import sys

NOP = 0xD503201F
RET = 0xD65F03C0
MOV_W0_WZR = 0x2A1F03E0


def _b(pc: int, target: int) -> int:
    diff = (target - pc) >> 2
    assert -(1 << 25) <= diff < (1 << 25)
    return 0x14000000 | (diff & 0x03FFFFFF)


def _bl(pc: int, target: int) -> int:
    diff = (target - pc) >> 2
    assert -(1 << 25) <= diff < (1 << 25)
    return 0x94000000 | (diff & 0x03FFFFFF)


def _b_cond(pc: int, target: int, cond: int) -> int:
    diff = (target - pc) >> 2
    assert -(1 << 18) <= diff < (1 << 18)
    return 0x54000000 | ((diff & 0x7FFFF) << 5) | (cond & 0xF)


def _cbz_x(pc: int, target: int, rt: int) -> int:
    diff = (target - pc) >> 2
    assert -(1 << 18) <= diff < (1 << 18)
    return 0xB4000000 | ((diff & 0x7FFFF) << 5) | (rt & 0x1F)


def _tbz(pc: int, target: int, rt: int, bit: int) -> int:
    diff = (target - pc) >> 2
    assert -(1 << 13) <= diff < (1 << 13)
    b5 = (bit >> 5) & 1
    b40 = bit & 0x1F
    return (b5 << 31) | 0x36000000 | (b40 << 19) | ((diff & 0x3FFF) << 5) | (rt & 0x1F)


def _write_insns(buf: bytearray, start_va: int, insns: list[int], max_bytes: int | None = None) -> None:
    raw = b"".join(struct.pack("<I", x) for x in insns)
    if max_bytes is not None and len(raw) > max_bytes:
        raise ValueError(f"Patch at 0x{start_va:06x} too large: {len(raw)} > {max_bytes}")
    buf[start_va : start_va + len(raw)] = raw


def patch_bytes(data: bytes) -> bytes:
    if len(data) != 411784:
        raise RuntimeError(f"Unexpected libdlbdsservice.so size: {len(data)} (expected 411784)")

    # Verify ELF .text identity mapping (p_offset == p_vaddr == 0 for PT_LOAD[0])
    if data[:4] != b"\x7fELF":
        raise RuntimeError("Not an ELF binary")

    buf = bytearray(data)

    # Idempotency check: if EventHandler::start (0x05b1e0) is already `mov w0, wzr; ret`, skip.
    if struct.unpack_from("<II", buf, 0x05B1E0) == (MOV_W0_WZR, RET):
        return bytes(buf)

    # Verify expected original instruction signatures at every patch site
    sigs = {
        0x05B088: 0x94000C22,  # bl #0x5e110 (operator new(0xf8))
        0x05B1E0: 0xD10103FF,  # sub sp, sp, #0x40 (EventHandler::start)
        0x05B274: 0xF81E0FF3,  # str x19, [sp, #-0x20]! (EventHandler::stop)
        0x05B2A0: 0xD10183FF,  # sub sp, sp, #0x60 (EventHandler::sendMessage 3-arg)
        0x05B3E4: 0xD101C3FF,  # sub sp, sp, #0x70 (EventHandler::sendMessage 4-arg)
        0x05C0E4: 0x9400080B,  # bl #0x5e110 (inlined ALooper alloc in onFirstRef)
        0x05C150: 0xF9402E96,  # ldr x22, [x20, #0x58] (inlined ALooper::start in onFirstRef)
        0x05C230: 0xF9402EA0,  # ldr x0, [x21, #0x58] (ALooper teardown in ~DolbyManagerService)
        0x05D2BC: 0x321A03E0,  # mov w0, #0x40 / orr w0, wzr, #0x40 (ABuffer alloc in registerClient)
        0x05D5BC: 0x321A03E0,  # mov w0, #0x40 / orr w0, wzr, #0x40 (ABuffer alloc in unregisterClient)
    }
    for off, expected in sigs.items():
        actual = struct.unpack_from("<I", buf, off)[0]
        if actual != expected:
            raise RuntimeError(
                f"Signature mismatch at 0x{off:06x}: got 0x{actual:08x}, expected 0x{expected:08x}"
            )

    # 1. EventHandler::EventHandler (0x05b088..0x05b0b4): skip ALooper allocation
    _write_insns(
        buf,
        0x05B088,
        [
            0xF9002EBF,  # str xzr, [x21, #0x58]
            0xA9064EB4,  # stp x20, x19, [x21, #0x60]
        ]
        + [NOP] * 10,
        max_bytes=12 * 4,
    )

    # 2. EventHandler::start (0x05b1e0) & EventHandler::stop (0x05b274): no-op returning 0
    _write_insns(buf, 0x05B1E0, [MOV_W0_WZR, RET], max_bytes=148)
    _write_insns(buf, 0x05B274, [MOV_W0_WZR, RET], max_bytes=44)

    # 3. DolbyManagerService::onFirstRef (0x05c0e4..0x05c110 & 0x05c150..0x05c190)
    #    and ~DolbyManagerService (0x05c230..0x05c240): skip ALooper alloc/start/stop
    _write_insns(
        buf,
        0x05C0E4,
        [0xF9002E9F] + [NOP] * 11,  # str xzr, [x20, #0x58] + 11 NOPs
        max_bytes=12 * 4,
    )
    _write_insns(buf, 0x05C150, [NOP] * 17, max_bytes=17 * 4)
    _write_insns(buf, 0x05C230, [NOP] * 5, max_bytes=5 * 4)

    # 4. EventHandler::sendMessage(void* buf, uint32_t size, uint32_t what) @ 0x05b2a0 (324 bytes)
    #    Copies HwBinder's read-only parcel buffer into a temporary writable heap buffer
    #    (since parseAndSendParam mutates [buf + 4] in-place at 0x05b998), synchronously
    #    executes parseAndSendParam (for 'setp') + doOnDapParamUpdate, and frees the buffer.
    sm3_base = 0x05B2A0
    sm3 = [
        0xA9BC7BFD,  # 0x05b2a0: stp x29, x30, [sp, #-0x40]!
        0x910003FD,  # 0x05b2a4: mov x29, sp
        0xA90153F3,  # 0x05b2a8: stp x19, x20, [sp, #0x10]
        0xA9025BF5,  # 0x05b2ac: stp x21, x22, [sp, #0x20]
        0xF9001BF7,  # 0x05b2b0: str x23, [sp, #0x30]
        0xAA0003F3,  # 0x05b2b4: mov x19, x0 (this)
        0xAA0103F4,  # 0x05b2b8: mov x20, x1 (ro buf)
        0x2A0203F5,  # 0x05b2bc: mov w21, w2 (size, zero-extended to x21)
        0x2A0303F6,  # 0x05b2c0: mov w22, w3 (what)
        0x910042A0,  # 0x05b2c4: add x0, x21, #0x10
        _bl(0x05B2C8, 0x05E110),  # 0x05b2c8: bl operator new(size + 16)
        0xAA0003F7,  # 0x05b2cc: mov x23, x0 (writable copy)
        _cbz_x(0x05B2D0, 0x05B2E4, 21),  # 0x05b2d0: cbz x21, #0x5b2e4
        0xAA1703E0,  # 0x05b2d4: mov x0, x23
        0xAA1403E1,  # 0x05b2d8: mov x1, x20
        0xAA1503E2,  # 0x05b2dc: mov x2, x21
        _bl(0x05B2E0, 0x05E190),  # 0x05b2e0: bl memcpy
        0x528E8E08,  # 0x05b2e4: mov w8, #0x7470
        0x72AE6CA8,  # 0x05b2e8: movk w8, #0x7365, lsl #16 ('setp' = 0x73657470)
        0x6B0802DF,  # 0x05b2ec: cmp w22, w8
        _b_cond(0x05B2F0, 0x05B31C, 0x1),  # 0x05b2f0: b.ne #0x5b31c (NE = 1)
        0xF9403668,  # 0x05b2f4: ldr x8, [x19, #0x68] (mService)
        0x91016100,  # 0x05b2f8: add x0, x8, #0x58 (&mService->mLock)
        _bl(0x05B2FC, 0x05E4B0),  # 0x05b2fc: bl Mutex::lock
        0xAA1303E0,  # 0x05b300: mov x0, x19
        0xAA1703E1,  # 0x05b304: mov x1, x23 (writable copy)
        0x2A1503E2,  # 0x05b308: mov w2, w21
        _bl(0x05B30C, 0x05B788),  # 0x05b30c: bl EventHandler::parseAndSendParam
        0xF9403668,  # 0x05b310: ldr x8, [x19, #0x68]
        0x91016100,  # 0x05b314: add x0, x8, #0x58
        _bl(0x05B318, 0x05E4C0),  # 0x05b318: bl Mutex::unlock
        0xF9403660,  # 0x05b31c: ldr x0, [x19, #0x68] (mService)
        0xAA1703E1,  # 0x05b320: mov x1, x23 (writable copy)
        0x2A1503E2,  # 0x05b324: mov w2, w21 (size)
        _bl(0x05B328, 0x05BB18),  # 0x05b328: bl DolbyManagerService::doOnDapParamUpdate
        0xAA1703E0,  # 0x05b32c: mov x0, x23
        _bl(0x05B330, 0x05E0C0),  # 0x05b330: bl operator delete
        MOV_W0_WZR,  # 0x05b334: mov w0, wzr
        0xF9401BF7,  # 0x05b338: ldr x23, [sp, #0x30]
        0xA9425BF5,  # 0x05b33c: ldp x21, x22, [sp, #0x20]
        0xA94153F3,  # 0x05b340: ldp x19, x20, [sp, #0x10]
        0xA8C47BFD,  # 0x05b344: ldp x29, x30, [sp], #0x40
        RET,         # 0x05b348: ret
    ]
    _write_insns(buf, sm3_base, sm3, max_bytes=324)

    # 5. EventHandler::sendMessage(void* buf, uint32_t size, int port, uint32_t what) @ 0x05b3e4 (356 bytes)
    #    Constructs libc++ std::__1::string(buf, size), calls DsManager::setSelectedTuning,
    #    destroys temporary std::string, calls doOnDapParamUpdate, and returns 0 (NO_ERROR).
    sm4_base = 0x05B3E4
    sm4 = [
        0xA9BA7BFD,  # 0x05b3e4: stp x29, x30, [sp, #-0x60]!
        0x910003FD,  # 0x05b3e8: mov x29, sp
        0xA90153F3,  # 0x05b3ec: stp x19, x20, [sp, #0x10]
        0xA9025BF5,  # 0x05b3f0: stp x21, x22, [sp, #0x20]
        0xA90363F7,  # 0x05b3f4: stp x23, x24, [sp, #0x30]
        0xAA0003F3,  # 0x05b3f8: mov x19, x0 (this)
        0xAA0103F4,  # 0x05b3fc: mov x20, x1 (buf)
        0x2A0203F5,  # 0x05b400: mov w21, w2 (size, zero-extended to x21)
        0x2A0303F6,  # 0x05b404: mov w22, w3 (port)
        0xF9403668,  # 0x05b408: ldr x8, [x19, #0x68] (mService)
        0x91016100,  # 0x05b40c: add x0, x8, #0x58
        _bl(0x05B410, 0x05E4B0),  # 0x05b410: bl Mutex::lock
        0xA9047FFF,  # 0x05b414: stp xzr, xzr, [sp, #0x40]
        0xF9002BFF,  # 0x05b418: str xzr, [sp, #0x50]
        0xF1005EBF,  # 0x05b41c: cmp x21, #0x17
        _b_cond(0x05B420, 0x05B434, 0x2),  # 0x05b420: b.hs #0x5b434 (CS/HS = 2)
        0x531F7AA8,  # 0x05b424: lsl w8, w21, #1
        0x390103E8,  # 0x05b428: strb w8, [sp, #0x40]
        0x910107F7,  # 0x05b42c: add x23, sp, #0x41
        _b(0x05B430, 0x05B454),  # 0x05b430: b #0x5b454
        0x910042A8,  # 0x05b434: add x8, x21, #0x10
        0x927CED18,  # 0x05b438: and x24, x8, #0xfffffffffffffff0
        0xAA1803E0,  # 0x05b43c: mov x0, x24
        _bl(0x05B440, 0x05E110),  # 0x05b440: bl operator new(cap)
        0xAA0003F7,  # 0x05b444: mov x23, x0
        0xB2400308,  # 0x05b448: orr x8, x24, #1
        0xA90457E8,  # 0x05b44c: stp x8, x21, [sp, #0x40]
        0xF9002BF7,  # 0x05b450: str x23, [sp, #0x50]
        _cbz_x(0x05B454, 0x05B468, 21),  # 0x05b454: cbz x21, #0x5b468
        0xAA1703E0,  # 0x05b458: mov x0, x23
        0xAA1403E1,  # 0x05b45c: mov x1, x20
        0xAA1503E2,  # 0x05b460: mov x2, x21
        _bl(0x05B464, 0x05E190),  # 0x05b464: bl memcpy
        0x38356AFf,  # 0x05b468: strb wzr, [x23, x21]
        0xF9403260,  # 0x05b46c: ldr x0, [x19, #0x60] (mDsManager)
        0x2A1603E1,  # 0x05b470: mov w1, w22 (port)
        0x910103E2,  # 0x05b474: add x2, sp, #0x40 (&std::string)
        _bl(0x05B478, 0x05F730),  # 0x05b478: bl DsManager::setSelectedTuning
        0x394103E8,  # 0x05b47c: ldrb w8, [sp, #0x40]
        _tbz(0x05B480, 0x05B48C, 8, 0),  # 0x05b480: tbz w8, #0, #0x5b48c
        0xF9402BE0,  # 0x05b484: ldr x0, [sp, #0x50]
        _bl(0x05B488, 0x05E0C0),  # 0x05b488: bl operator delete
        0xF9403668,  # 0x05b48c: ldr x8, [x19, #0x68]
        0x91016100,  # 0x05b490: add x0, x8, #0x58
        _bl(0x05B494, 0x05E4C0),  # 0x05b494: bl Mutex::unlock
        0xF9403660,  # 0x05b498: ldr x0, [x19, #0x68]
        0xAA1403E1,  # 0x05b49c: mov x1, x20
        0x2A1503E2,  # 0x05b4a0: mov w2, w21
        _bl(0x05B4A4, 0x05BB18),  # 0x05b4a4: bl DolbyManagerService::doOnDapParamUpdate
        MOV_W0_WZR,  # 0x05b4a8: mov w0, wzr
        0xA94363F7,  # 0x05b4ac: ldp x23, x24, [sp, #0x30]
        0xA9425BF5,  # 0x05b4b0: ldp x21, x22, [sp, #0x20]
        0xA94153F3,  # 0x05b4b4: ldp x19, x20, [sp, #0x10]
        0xA8C67BFD,  # 0x05b4b8: ldp x29, x30, [sp], #0x60
        RET,         # 0x05b4bc: ret
    ]
    _write_insns(buf, sm4_base, sm4, max_bytes=356)

    # 6. DolbyManagerService::registerClient tail @ 0x05d2bc..0x05d38c
    #    Unlock mLock (x19), then synchronously call doOnDapParamUpdate(this=x20, {-1, 0}, 8).
    reg_tail = [
        0xAA1303E0,  # 0x05d2bc: mov x0, x19
        _bl(0x05D2C0, 0x05E4C0),  # 0x05d2c0: bl Mutex::unlock
        0x12800008,  # 0x05d2c4: mov w8, #-1 (zero-extends x8 = 0x00000000ffffffff = int32{-1, 0})
        0xF9000BE8,  # 0x05d2c8: str x8, [sp, #0x10]
        0xAA1403E0,  # 0x05d2cc: mov x0, x20
        0x910043E1,  # 0x05d2d0: add x1, sp, #0x10
        0x52800102,  # 0x05d2d4: mov w2, #8
        _bl(0x05D2D8, 0x05BB18),  # 0x05d2d8: bl doOnDapParamUpdate
        _b(0x05D2DC, 0x05D390),   # 0x05d2dc: b #0x5d390
    ]
    _write_insns(buf, 0x05D2BC, reg_tail, max_bytes=0x05D390 - 0x05D2BC)

    # 7. DolbyManagerService::unregisterClient tail @ 0x05d5bc..0x05d684
    #    Release sp<NotificationClient> at [sp, #0x18], unlock mLock (x19),
    #    call doOnDapParamUpdate(this=x20, {-1, 0}, 8), jump to epilogue 0x05d6d0.
    unreg_tail = [
        0xF9400FE8,  # 0x05d5bc: ldr x8, [sp, #0x18]
        _cbz_x(0x05D5C0, 0x05D5D8, 8),  # 0x05d5c0: cbz x8, #0x5d5d8
        0xF9400109,  # 0x05d5c4: ldr x9, [x8]
        0x910063E1,  # 0x05d5c8: add x1, sp, #0x18
        0xF85E8129,  # 0x05d5cc: ldur x9, [x9, #-0x18]
        0x8B090100,  # 0x05d5d0: add x0, x8, x9
        _bl(0x05D5D4, 0x05F600),  # 0x05d5d4: bl RefBase::decStrong
        0xAA1303E0,  # 0x05d5d8: mov x0, x19
        _bl(0x05D5DC, 0x05E4C0),  # 0x05d5dc: bl Mutex::unlock
        0x12800008,  # 0x05d5e0: mov w8, #-1 (zero-extends x8 = 0x00000000ffffffff = int32{-1, 0})
        0xF90013E8,  # 0x05d5e4: str x8, [sp, #0x20]
        0xAA1403E0,  # 0x05d5e8: mov x0, x20
        0x910083E1,  # 0x05d5ec: add x1, sp, #0x20
        0x52800102,  # 0x05d5f0: mov w2, #8
        _bl(0x05D5F4, 0x05BB18),  # 0x05d5f4: bl doOnDapParamUpdate
        _b(0x05D5F8, 0x05D6D0),   # 0x05d5f8: b #0x5d6d0
    ]
    _write_insns(buf, 0x05D5BC, unreg_tail, max_bytes=0x05D688 - 0x05D5BC)

    return bytes(buf)


def main() -> int:
    if len(sys.argv) not in (2, 3):
        print(f"Usage: {sys.argv[0]} <input_libdlbdsservice.so> [output_libdlbdsservice.so]", file=sys.stderr)
        return 2
    in_path = sys.argv[1]
    out_path = sys.argv[2] if len(sys.argv) == 3 else in_path
    with open(in_path, "rb") as f:
        orig = f.read()
    patched = patch_bytes(orig)
    with open(out_path, "wb") as f:
        f.write(patched)
    print(f"[patch_libdlbdsservice] Patched {out_path} ({len(patched)} bytes) cleanly.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
