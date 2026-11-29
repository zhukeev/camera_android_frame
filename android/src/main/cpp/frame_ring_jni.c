// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include <jni.h>

#include "frame_ring.h"

JNIEXPORT jlong JNICALL
Java_io_flutter_plugins_camera_media_FrameRingJni_nativeCreate(
    JNIEnv* env, jclass clazz, jint capacity, jint slot_size) {
  return (jlong)(uintptr_t)frame_ring_create((int)capacity, (int)slot_size);
}

JNIEXPORT void JNICALL
Java_io_flutter_plugins_camera_media_FrameRingJni_nativeDestroy(
    JNIEnv* env, jclass clazz, jlong handle) {
  frame_ring_destroy((FrameRing*)(uintptr_t)handle);
}

JNIEXPORT jint JNICALL
Java_io_flutter_plugins_camera_media_FrameRingJni_nativeAcquireWrite(
    JNIEnv* env, jclass clazz, jlong handle) {
  return (jint)frame_ring_acquire_write((FrameRing*)(uintptr_t)handle);
}

JNIEXPORT jobject JNICALL
Java_io_flutter_plugins_camera_media_FrameRingJni_nativeSlotBuffer(
    JNIEnv* env, jclass clazz, jlong handle, jint slot) {
  uint8_t* p = frame_ring_slot_payload((FrameRing*)(uintptr_t)handle,
                                       (int)slot);
  if (!p) return NULL;
  FrameRing* ring = (FrameRing*)(uintptr_t)handle;
  return (*env)->NewDirectByteBuffer(env, p,
                                     (jlong)frame_ring_slot_size(ring));
}

JNIEXPORT jlong JNICALL
Java_io_flutter_plugins_camera_media_FrameRingJni_nativeCommit(
    JNIEnv* env, jclass clazz, jlong handle, jint slot, jint width,
    jint height, jint format, jlong timestamp_ns, jlong len) {
  return (jlong)frame_ring_commit((FrameRing*)(uintptr_t)handle, (int)slot,
                                  (int32_t)width, (int32_t)height,
                                  (int32_t)format, (uint64_t)timestamp_ns,
                                  (uint64_t)len);
}

JNIEXPORT jlong JNICALL
Java_io_flutter_plugins_camera_media_FrameRingJni_nativeAcquireLatest(
    JNIEnv* env, jclass clazz, jlong handle) {
  return (jlong)frame_ring_acquire_latest((FrameRing*)(uintptr_t)handle, NULL);
}

JNIEXPORT jlong JNICALL
Java_io_flutter_plugins_camera_media_FrameRingJni_nativeCommitted(
    JNIEnv* env, jclass clazz, jlong handle) {
  return (jlong)frame_ring_committed((FrameRing*)(uintptr_t)handle);
}

JNIEXPORT jlong JNICALL
Java_io_flutter_plugins_camera_media_FrameRingJni_nativeDropped(
    JNIEnv* env, jclass clazz, jlong handle) {
  return (jlong)frame_ring_dropped((FrameRing*)(uintptr_t)handle);
}

JNIEXPORT void JNICALL
Java_io_flutter_plugins_camera_media_FrameRingJni_nativePostFrame(
    JNIEnv* env, jclass clazz, jlong fn_addr, jlong seq) {
  // fn_addr is a Dart NativeCallable listener pointer; invoking it
  // posts to the isolate's event loop. Called on the camera thread.
  void (*post)(uint64_t) = (void (*)(uint64_t))(uintptr_t)fn_addr;
  post((uint64_t)seq);
}

JNIEXPORT jbyteArray JNICALL
Java_io_flutter_plugins_camera_media_FrameRingJni_nativeSnapshot(
    JNIEnv* env, jclass clazz, jlong handle, jlong seq) {
  FrameRing* ring = (FrameRing*)(uintptr_t)handle;
  uint64_t cap = (uint64_t)frame_ring_slot_size(ring);
  if (cap == 0 || cap > INT32_MAX) return NULL;
  jbyteArray out = (*env)->NewByteArray(env, (jsize)cap);
  if (!out) return NULL;
  // frame_ring_copy also accepts read-held slots, so a frame the Dart
  // consumer currently holds can still be encoded.
  jbyte* dst = (*env)->GetByteArrayElements(env, out, NULL);
  uint64_t len =
      dst ? frame_ring_copy(ring, (uint64_t)seq, (uint8_t*)dst, cap) : 0;
  if (len == cap) {
    (*env)->ReleaseByteArrayElements(env, out, dst, 0);
    return out;
  }
  // Either the seq was overwritten (len == 0) or the payload is
  // shorter than a full slot — copy what we have into a trimmed array.
  jbyteArray trimmed = NULL;
  if (len > 0) {
    trimmed = (*env)->NewByteArray(env, (jsize)len);
    if (trimmed) {
      (*env)->SetByteArrayRegion(env, trimmed, 0, (jsize)len, dst);
    }
  }
  (*env)->ReleaseByteArrayElements(env, out, dst, JNI_ABORT);
  (*env)->DeleteLocalRef(env, out);
  return trimmed;
}
