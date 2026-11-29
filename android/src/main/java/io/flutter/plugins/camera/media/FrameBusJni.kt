// Copyright 2013 The Flutter Authors. All rights reserved.
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.camera.media

import android.util.Log
import java.nio.ByteBuffer

/**
 * Minimal JNI bridge for the hybrid transport (see
 * `cpp/frame_bus_jni.c`). The ring lives in Java ([DirectFrameBus]) —
 * the native library only exposes direct-buffer addresses to the Dart
 * FFI side and invokes a registered Dart NativeCallable pointer.
 */
object FrameBusJni {
    private const val TAG = "FrameBusJni"

    @JvmField
    val isLibraryLoaded: Boolean = try {
        System.loadLibrary("frame_bus")
        true
    } catch (t: Throwable) {
        Log.w(TAG, "frame_bus native library unavailable; hybrid path disabled", t)
        false
    }

    /** Raw base address of a direct [ByteBuffer], for Dart FFI reads. */
    @JvmStatic
    external fun nativeBufferAddress(buffer: ByteBuffer): Long

    /**
     * Release-stores the committed seq word at a slot's base address.
     * Pairs with the consumer's acquire loads for seqlock ordering.
     */
    @JvmStatic
    external fun nativeCommitSeq(baseAddr: Long, seq: Long)

    /**
     * Invokes a Dart NativeCallable listener pointer with the committed
     * (seq, slot). NativeCallable hops to the isolate event loop, so
     * this is called directly from the camera thread.
     */
    @JvmStatic
    external fun nativePostFrame(fnAddr: Long, seq: Long, slot: Int)
}
