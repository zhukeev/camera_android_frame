// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

#include "frame_ring.h"

#include <pthread.h>
#include <stdlib.h>
#include <string.h>

typedef struct {
  FrameRingInfo info;
  uint8_t* payload;
  /// 0 = free, 1 = write-in-progress, 2 = committed (unread), 3 = read-held.
  volatile int state;
} FrameRingSlot;

struct FrameRing {
  FrameRingSlot* slots;
  int capacity;
  int slot_size;
  /// Producer-owned index of the next write slot.
  int write_idx;
  /// Monotonic sequence counter; also the seq of the newest commit.
  uint64_t next_seq;
  uint64_t committed_count;
  uint64_t dropped_count;
  /// Copy of the info returned by the last acquire_latest call.
  FrameRingInfo last_info;
  pthread_mutex_t mu;
};

FrameRing* frame_ring_create(int capacity, int slot_size) {
  if (capacity <= 0 || slot_size <= 0) return NULL;
  FrameRing* ring = calloc(1, sizeof(FrameRing));
  if (!ring) return NULL;
  ring->slots = calloc((size_t)capacity, sizeof(FrameRingSlot));
  if (!ring->slots) {
    free(ring);
    return NULL;
  }
  for (int i = 0; i < capacity; i++) {
    ring->slots[i].payload = malloc((size_t)slot_size);
    if (!ring->slots[i].payload) {
      frame_ring_destroy(ring);
      return NULL;
    }
  }
  ring->capacity = capacity;
  ring->slot_size = slot_size;
  ring->next_seq = 1;
  pthread_mutex_init(&ring->mu, NULL);
  return ring;
}

void frame_ring_destroy(FrameRing* ring) {
  if (!ring) return;
  pthread_mutex_destroy(&ring->mu);
  if (ring->slots) {
    for (int i = 0; i < ring->capacity; i++) free(ring->slots[i].payload);
    free(ring->slots);
  }
  free(ring);
}

int frame_ring_acquire_write(FrameRing* ring) {
  if (!ring) return -1;
  pthread_mutex_lock(&ring->mu);
  int slot = -1;
  int oldest_committed = -1;
  uint64_t oldest_seq = UINT64_MAX;
  for (int i = 0; i < ring->capacity; i++) {
    int idx = (ring->write_idx + i) % ring->capacity;
    FrameRingSlot* s = &ring->slots[idx];
    if (s->state == 0) {
      slot = idx;
      break;
    }
    if (s->state == 2 && s->info.seq < oldest_seq) {
      oldest_seq = s->info.seq;
      oldest_committed = idx;
    }
  }
  if (slot < 0 && oldest_committed >= 0) {
    // No free slot: overwrite the oldest committed (unread) frame.
    // Read-held slots (state 3) are never stolen.
    slot = oldest_committed;
    ring->dropped_count++;
  }
  if (slot >= 0) {
    ring->slots[slot].state = 1;
    ring->write_idx = (slot + 1) % ring->capacity;
  } else {
    // Every slot is read-held: drop the incoming frame.
    ring->dropped_count++;
  }
  pthread_mutex_unlock(&ring->mu);
  return slot;
}

uint8_t* frame_ring_slot_payload(FrameRing* ring, int slot) {
  if (!ring || slot < 0 || slot >= ring->capacity) return NULL;
  return ring->slots[slot].payload;
}

uint64_t frame_ring_commit(FrameRing* ring, int slot, int32_t width,
                           int32_t height, int32_t format,
                           uint64_t timestamp_ns, uint64_t len) {
  if (!ring || slot < 0 || slot >= ring->capacity ||
      len > (uint64_t)ring->slot_size || ring->slots[slot].state != 1) {
    return 0;
  }
  pthread_mutex_lock(&ring->mu);
  FrameRingSlot* s = &ring->slots[slot];
  s->info.seq = ring->next_seq++;
  s->info.timestamp_ns = timestamp_ns;
  s->info.payload_len = len;
  s->info.width = width;
  s->info.height = height;
  s->info.format = format;
  s->state = 2;
  ring->committed_count++;
  uint64_t seq = s->info.seq;
  pthread_mutex_unlock(&ring->mu);
  return seq;
}

uint64_t frame_ring_acquire_latest(FrameRing* ring, FrameRingInfo* out_info) {
  if (!ring) return 0;
  pthread_mutex_lock(&ring->mu);
  int best = -1;
  uint64_t best_seq = 0;
  for (int i = 0; i < ring->capacity; i++) {
    FrameRingSlot* s = &ring->slots[i];
    if (s->state == 2 && s->info.seq > best_seq) {
      best = i;
      best_seq = s->info.seq;
    }
  }
  if (best >= 0) {
    ring->slots[best].state = 3;
    ring->last_info = ring->slots[best].info;
    if (out_info) *out_info = ring->slots[best].info;
  }
  pthread_mutex_unlock(&ring->mu);
  return best_seq;
}

uint64_t frame_ring_acquire(FrameRing* ring, uint64_t seq) {
  if (!ring || seq == 0) return 0;
  pthread_mutex_lock(&ring->mu);
  uint64_t out = 0;
  for (int i = 0; i < ring->capacity; i++) {
    FrameRingSlot* s = &ring->slots[i];
    if (s->info.seq == seq && s->state == 2) {
      s->state = 3;
      ring->last_info = s->info;
      out = seq;
      break;
    }
  }
  pthread_mutex_unlock(&ring->mu);
  return out;
}

const uint8_t* frame_ring_read_payload(FrameRing* ring, uint64_t seq) {
  if (!ring || seq == 0) return NULL;
  pthread_mutex_lock(&ring->mu);
  const uint8_t* out = NULL;
  for (int i = 0; i < ring->capacity; i++) {
    FrameRingSlot* s = &ring->slots[i];
    if (s->info.seq == seq && s->state == 3) {
      out = s->payload;
      break;
    }
  }
  pthread_mutex_unlock(&ring->mu);
  return out;
}

const FrameRingInfo* frame_ring_last_info(FrameRing* ring) {
  return ring ? &ring->last_info : NULL;
}

uint64_t frame_ring_read_len(FrameRing* ring, uint64_t seq) {
  if (!ring || seq == 0) return 0;
  pthread_mutex_lock(&ring->mu);
  uint64_t len = 0;
  for (int i = 0; i < ring->capacity; i++) {
    FrameRingSlot* s = &ring->slots[i];
    if (s->info.seq == seq) {
      len = s->info.payload_len;
      break;
    }
  }
  pthread_mutex_unlock(&ring->mu);
  return len;
}

uint64_t frame_ring_copy(FrameRing* ring, uint64_t seq, uint8_t* dst,
                         uint64_t dst_cap) {
  if (!ring || !dst || seq == 0) return 0;
  pthread_mutex_lock(&ring->mu);
  uint64_t out = 0;
  for (int i = 0; i < ring->capacity; i++) {
    FrameRingSlot* s = &ring->slots[i];
    if (s->info.seq == seq && (s->state == 2 || s->state == 3) &&
        s->info.payload_len <= dst_cap) {
      memcpy(dst, s->payload, (size_t)s->info.payload_len);
      out = s->info.payload_len;
      break;
    }
  }
  pthread_mutex_unlock(&ring->mu);
  return out;
}

void frame_ring_release(FrameRing* ring, uint64_t seq) {
  if (!ring || seq == 0) return;
  pthread_mutex_lock(&ring->mu);
  for (int i = 0; i < ring->capacity; i++) {
    FrameRingSlot* s = &ring->slots[i];
    if (s->info.seq == seq && s->state == 3) {
      s->state = 0;
      s->info.seq = 0;
      break;
    }
  }
  pthread_mutex_unlock(&ring->mu);
}

int frame_ring_slot_size(FrameRing* ring) {
  return ring ? ring->slot_size : 0;
}

uint64_t frame_ring_committed(FrameRing* ring) {
  return ring ? ring->committed_count : 0;
}

uint64_t frame_ring_dropped(FrameRing* ring) {
  return ring ? ring->dropped_count : 0;
}
