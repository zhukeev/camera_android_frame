// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.camera.media

import android.util.Log
import java.nio.ByteBuffer

/**
 * JNI bridge for the native frame ring (see `cpp/frame_ring.c`).
 *
 * The producer (camera callback thread) acquires a slot, converts the
 * YUV image into NV21 directly inside the slot's direct [ByteBuffer]
 * (zero Java-heap copies), and commits. The Dart consumer attaches to
 * the same ring pointer via FFI and reads the slot memory in place —
 * no platform-channel marshalling of megabyte payloads.
 *
 * The native address is exposed to Dart through
 * `CameraApi.getFrameRingAddress()`.
 */
class FrameRingJni private constructor(
    /** Native [FrameRing] pointer shared with the Dart FFI side. */
    @JvmField val address: Long,
    private val capacity: Int,
) {
    companion object {
        private const val TAG = "FrameRingJni"

        /** Frames held simultaneously for the consumer. */
        private const val CAPACITY = 3

        /** Largest supported NV21 payload (~12 MP). */
        private const val MAX_FRAME_BYTES = 4200 * 3120 * 3 / 2

        @JvmField
        val isLibraryLoaded: Boolean = try {
            System.loadLibrary("frame_ring")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "frame_ring native library unavailable; zero-copy disabled", t)
            false
        }

        /**
         * Creates a ring sized for preview frames, or null when the
         * native library is not present (e.g. unit tests, unsupported
         * ABI) — callers must treat the zero-copy path as optional.
         */
        @JvmStatic
        fun create(): FrameRingJni? {
            if (!isLibraryLoaded) return null
            val handle = nativeCreate(CAPACITY, MAX_FRAME_BYTES)
            if (handle == 0L) {
                Log.w(TAG, "frame_ring_create failed")
                return null
            }
            return FrameRingJni(handle, CAPACITY)
        }

        @JvmStatic
        private external fun nativeCreate(capacity: Int, slotSize: Int): Long

        @JvmStatic
        private external fun nativeDestroy(handle: Long)

        @JvmStatic
        private external fun nativeAcquireWrite(handle: Long): Int

        @JvmStatic
        private external fun nativeSlotBuffer(handle: Long, slot: Int): ByteBuffer?

        @JvmStatic
        private external fun nativeCommit(
            handle: Long,
            slot: Int,
            width: Int,
            height: Int,
            format: Int,
            timestampNs: Long,
            len: Long,
        ): Long

        @JvmStatic
        private external fun nativeSnapshot(handle: Long, seq: Long): ByteArray?

        @JvmStatic
        private external fun nativePostFrame(fnAddr: Long, seq: Long)

        @JvmStatic
        private external fun nativeCommitted(handle: Long): Long

        @JvmStatic
        private external fun nativeDropped(handle: Long): Long
    }

    private val slotBuffers = arrayOfNulls<ByteBuffer>(capacity)

    /** Format code matching `kFrameFormatNv21` in frame_ring.h. */
    private val formatNv21 = 1

    /** Set once [destroy] has run; guards against double-free. */
    @Volatile
    private var destroyed = false

    /**
     * Ring address while alive, or 0 after [destroy]. Camera reports
     * this to Dart so a stale pointer is never handed out.
     */
    fun liveAddress(): Long = if (destroyed) 0L else address

    /**
     * Direct buffer for the next free write slot, or null when every
     * slot is committed/read-held (frame dropped — producer never
     * blocks). Pass the buffer to [commitSlot] after filling it.
     */
    fun acquireWriteBuffer(): AcquiredSlot? {
        val slot = nativeAcquireWrite(address)
        if (slot < 0) return null
        var buf = slotBuffers[slot]
        if (buf == null) {
            buf = nativeSlotBuffer(address, slot)
            slotBuffers[slot] = buf
        }
        buf?.clear()
        return if (buf == null) {
            // Should not happen; release the slot defensively by
            // committing a zero-length frame.
            nativeCommit(address, slot, 0, 0, formatNv21, 0L, 0L)
            null
        } else {
            AcquiredSlot(slot, buf)
        }
    }

    /** Publishes a filled slot. Returns the committed sequence number. */
    fun commitSlot(slot: AcquiredSlot, width: Int, height: Int, timestampNs: Long, len: Int): Long =
        nativeCommit(
            address,
            slot.index,
            width,
            height,
            formatNv21,
            timestampNs,
            len.toLong(),
        )

    /** Java-side copy of a committed frame (JPEG encode path only). */
    fun snapshot(seq: Long): ByteArray? = nativeSnapshot(address, seq)

    /**
     * Posts a committed sequence directly to Dart via a registered
     * NativeCallable listener pointer — replaces the EventChannel
     * light event for zero-marshal delivery.
     */
    fun postFrame(fnAddr: Long, seq: Long) = nativePostFrame(fnAddr, seq)

    fun committedFrames(): Long = nativeCommitted(address)

    fun droppedFrames(): Long = nativeDropped(address)

    fun destroy() {
        if (!destroyed) {
            destroyed = true
            nativeDestroy(address)
        }
    }

    /** A slot acquired for writing along with its direct buffer. */
    class AcquiredSlot(@JvmField val index: Int, @JvmField val buffer: ByteBuffer)
}
