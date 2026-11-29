// Copyright 2013 The Flutter Authors. All rights reserved.
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include <jni.h>
#include <stdint.h>

// Minimal JNI shim for the hybrid transport: the ring itself is owned
// by Java (DirectFrameBus), so this file only needs three helpers —
// exposing a direct ByteBuffer's address for Dart FFI reads, invoking
// a Dart NativeCallable listener pointer on commit, and atomic seq
// read/write so both sides get real seqlock ordering.
//
// Unlike frame_ring.c (the pure-C variant), there is no ring, lock, or
// acquire/release protocol here: the producer release-stamps the seq
// after writing the payload, and the Dart consumer acquire-loads the
// seq before and after its zero-copy view; a mismatch means the slot
// was overwritten mid-read and the frame is dropped.

// ---- exported for direct Dart FFI calls (not JNI) ----

/// Acquire-loads the sequence word at `base` (header offset 0).
/// Called from Dart via FFI on the consumer side.
uint64_t frame_bus_seq_acquire(const uint8_t* base) {
  uint64_t v;
  __atomic_load((const uint64_t*)base, &v, __ATOMIC_ACQUIRE);
  return v;
}

/// Release-stores the sequence word at `base`. Called from Java via
/// JNI after the payload has been written.
void frame_bus_seq_release(uint8_t* base, uint64_t seq) {
  __atomic_store_n((uint64_t*)base, seq, __ATOMIC_RELEASE);
}

// ---- JNI entry points ----

JNIEXPORT jlong JNICALL
Java_io_flutter_plugins_camera_media_FrameBusJni_nativeBufferAddress(
    JNIEnv* env, jclass clazz, jobject buffer) {
  return (jlong)(uintptr_t)(*env)->GetDirectBufferAddress(env, buffer);
}

JNIEXPORT void JNICALL
Java_io_flutter_plugins_camera_media_FrameBusJni_nativeCommitSeq(
    JNIEnv* env, jclass clazz, jlong base_addr, jlong seq) {
  frame_bus_seq_release((uint8_t*)(uintptr_t)base_addr, (uint64_t)seq);
}

JNIEXPORT void JNICALL
Java_io_flutter_plugins_camera_media_FrameBusJni_nativePostFrame(
    JNIEnv* env, jclass clazz, jlong fn_addr, jlong seq, jint slot) {
  // fn_addr is a Dart NativeCallable listener pointer; invoking it
  // posts to the isolate's event loop. Called on the camera thread.
  void (*post)(uint64_t, int32_t) =
      (void (*)(uint64_t, int32_t))(uintptr_t)fn_addr;
  post((uint64_t)seq, (int32_t)slot);
}
