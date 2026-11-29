// Copyright 2013 The Flutter Authors. All rights reserved.
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.camera.media

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Java-owned ring of direct ByteBuffers for the frames stream —
 * the "one copy" transport alternative to the JNI/FFI frame_ring.
 *
 * The producer converts YUV_420_888 -> NV21 directly inside a slot's
 * payload region via libyuv (no Java-heap copy). The whole slot —
 * header + payload — is then sent to Dart over a BasicMessageChannel
 * with BinaryCodec: the engine performs exactly one memcpy into a
 * Dart-side ByteData during dispatch, synchronously, so the slot is
 * free again as soon as send() returns. No C code, no FFI protocol,
 * no per-slot holds.
 *
 * Header layout (little-endian, [HEADER_BYTES] bytes):
 *   0  u64 seq, 8  i32 width, 12 i32 height,
 *   16 i32 format, 20 i32 payload_len, 24 u64 timestamp_ns.
 */
class DirectFrameBus(
    private val capacity: Int = CAPACITY,
    private val slotSize: Int = HEADER_BYTES + MAX_FRAME_BYTES,
) {
    companion object {
        const val CAPACITY = 3

        /** Largest supported NV21 payload (~12 MP). */
        const val MAX_FRAME_BYTES = 4200 * 3120 * 3 / 2

        /** Bytes reserved for the frame header ahead of the payload. */
        const val HEADER_BYTES = 64
    }

    private val buffers = Array(capacity) {
        ByteBuffer.allocateDirect(slotSize).order(ByteOrder.LITTLE_ENDIAN)
    }

    /** Raw slot addresses for the FFI/seqlock path (0 when lib absent). */
    private val slotAddrs = LongArray(capacity) {
        if (FrameBusJni.isLibraryLoaded) FrameBusJni.nativeBufferAddress(buffers[it]) else 0L
    }
    private val metas = LongArray(capacity) // committed seq per slot, 0 = unused
    private var writeIdx = 0
    private var nextSeq = 1L
    private var committed = 0L
    private var dropped = 0L

    @Volatile
    var lastCommittedSlot = -1
        private set

    /** Raw base address of a slot for the Dart FFI side (hybrid path).
     * 0 when the native lib is absent — attach must bail on zeros. */
    fun slotAddress(slot: Int): Long = slotAddrs[slot]

    /** The slot's payload region — what libyuv writes NV21 into. */
    fun payloadBuffer(slot: Int): ByteBuffer =
        buffers[slot].apply {
            clear()
            position(HEADER_BYTES)
        }.slice().order(ByteOrder.LITTLE_ENDIAN)

    /**
     * Reserves the next write slot. Slots are only ever held for the
     * duration of a synchronous channel dispatch, so a slot is always
     * available for writing (oldest committed is overwritten).
     */
    @Synchronized
    fun acquireWrite(): Int {
        val slot = writeIdx
        writeIdx = (writeIdx + 1) % capacity
        return slot
    }

    /**
     * Publishes a filled slot: stamps the header and records metadata.
     * Returns the assigned sequence number.
     */
    @Synchronized
    fun commit(slot: Int, width: Int, height: Int, format: Int, tsNs: Long, len: Int): Long {
        val buf = buffers[slot]
        buf.order(ByteOrder.LITTLE_ENDIAN)
        val seq = nextSeq++
        val addr = slotAddrs[slot]
        if (addr != 0L) {
            // Release-store the seq — orders the payload writes before
            // it so the Dart seqlock reader never sees a torn frame.
            buf.putInt(8, width)
            buf.putInt(12, height)
            buf.putInt(16, format)
            buf.putInt(20, len)
            buf.putLong(24, tsNs)
            FrameBusJni.nativeCommitSeq(addr, seq)
        } else {
            buf.putLong(0, seq)
            buf.putInt(8, width)
            buf.putInt(12, height)
            buf.putInt(16, format)
            buf.putInt(20, len)
            buf.putLong(24, tsNs)
        }
        metas[slot] = seq
        lastCommittedSlot = slot
        committed++
        return seq
    }

    /**
     * A send-ready view (header + payload) of the slot holding [seq],
     * or null when it was already overwritten. Reusable once send()
     * returns — dispatch copies synchronously.
     */
    @Synchronized
    fun sendView(seq: Long): ByteBuffer? {
        for (i in 0 until capacity) {
            if (metas[i] == seq) {
                val dup = buffers[i].duplicate()
                dup.clear()
                dup.limit(HEADER_BYTES + buffers[i].getInt(20))
                return dup
            }
        }
        return null
    }

    /** Java-side copy of the payload (JPEG/preview pull paths only). */
    @Synchronized
    fun copyOut(seq: Long): ByteArray? {
        for (i in 0 until capacity) {
            if (metas[i] == seq) {
                val len = buffers[i].getInt(20)
                val dup = buffers[i].duplicate()
                dup.position(HEADER_BYTES)
                dup.limit(HEADER_BYTES + len)
                val out = ByteArray(len)
                dup.get(out)
                return out
            }
        }
        return null
    }

    fun committedFrames(): Long = committed

    fun droppedFrames(): Long = dropped
}
