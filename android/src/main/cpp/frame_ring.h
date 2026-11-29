// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#ifndef FLUTTER_PLUGINS_CAMERA_FRAME_RING_H_
#define FLUTTER_PLUGINS_CAMERA_FRAME_RING_H_

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/// Frame payload formats produced by the producer.
typedef enum {
  kFrameFormatNv21 = 1,
} FrameRingFormat;

/// Public metadata describing the latest committed frame.
typedef struct {
  uint64_t seq;
  uint64_t timestamp_ns;
  uint64_t payload_len;
  int32_t width;
  int32_t height;
  int32_t format;
} FrameRingInfo;

/// Opaque ring handle. The value is a plain pointer shared between the
/// JNI producer and the Dart FFI consumer of the same process.
typedef struct FrameRing FrameRing;

/// Allocates a ring with `capacity` slots of `slot_size` bytes each.
/// Returns NULL on failure.
FrameRing* frame_ring_create(int capacity, int slot_size);

/// Frees the ring and all slots. The caller must ensure no producer or
/// consumer is still using it.
void frame_ring_destroy(FrameRing* ring);

/// Returns the index of a free write slot, or -1 when every slot is
/// held by a consumer (backpressure drop) or committed-but-unread.
int frame_ring_acquire_write(FrameRing* ring);

/// Writable payload pointer for a slot acquired via
/// `frame_ring_acquire_write`. The buffer is `slot_size` bytes.
uint8_t* frame_ring_slot_payload(FrameRing* ring, int slot);

/// Publishes the slot previously acquired for writing. `len` must be
/// <= slot_size. Returns the assigned sequence number, or 0 on error.
uint64_t frame_ring_commit(FrameRing* ring, int slot, int32_t width,
                           int32_t height, int32_t format,
                           uint64_t timestamp_ns, uint64_t len);

/// Acquires the newest committed frame for reading.
/// Returns its sequence number (>0), or 0 when nothing is committed.
/// The slot is marked in-use until `frame_ring_release`.
uint64_t frame_ring_acquire_latest(FrameRing* ring, FrameRingInfo* out_info);

/// Info of the frame most recently acquired via
/// `frame_ring_acquire_latest`. Owned by the ring; valid until the next
/// call. Lets FFI consumers read metadata without allocating a struct.
const FrameRingInfo* frame_ring_last_info(FrameRing* ring);

/// Committed payload length for a sequence, or 0.
uint64_t frame_ring_read_len(FrameRing* ring, uint64_t seq);

/// Acquires a specific committed sequence for reading.
/// Returns `seq` on success (slot now read-held), or 0 when the frame
/// was already overwritten or is no longer committed.
uint64_t frame_ring_acquire(FrameRing* ring, uint64_t seq);

/// Payload pointer for a sequence acquired via
/// `frame_ring_acquire_latest` or `frame_ring_acquire`.
/// NULL if the slot was overwritten.
const uint8_t* frame_ring_read_payload(FrameRing* ring, uint64_t seq);

/// Copies the payload of the slot whose sequence is `seq` into `dst`
/// (capacity `dst_cap`), under the ring lock. Works on committed and
/// read-held slots, so a frame held by the Dart consumer can still be
/// snapshotted for JPEG encoding. Returns the copied length, or 0 when
/// the sequence is gone or `dst` is too small.
uint64_t frame_ring_copy(FrameRing* ring, uint64_t seq, uint8_t* dst,
                         uint64_t dst_cap);

/// Releases a sequence acquired via `frame_ring_acquire_latest`.
void frame_ring_release(FrameRing* ring, uint64_t seq);

/// Payload capacity in bytes of every slot.
int frame_ring_slot_size(FrameRing* ring);

/// Diagnostic counters.
uint64_t frame_ring_committed(FrameRing* ring);
uint64_t frame_ring_dropped(FrameRing* ring);

#ifdef __cplusplus
}
#endif

#endif  // FLUTTER_PLUGINS_CAMERA_FRAME_RING_H_
