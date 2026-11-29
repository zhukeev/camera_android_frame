// Copyright 2013 The Flutter Authors. All rights reserved.
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

import 'dart:ffi';
import 'dart:typed_data';

typedef _SeqAcquireNative = Uint64 Function(Pointer<Uint8> base);
typedef _SeqAcquireDart = int Function(Pointer<Uint8> base);

/// A read view onto one DirectFrameBus slot payload.
///
/// [bytes] aliases slot memory — it is a best-effort view: validated
/// at read time by the seqlock (producer release-stamps the seq after
/// writing), but the producer may overwrite the slot afterwards. Copy
/// the bytes if they must outlive the next few commits.
final class FrameBusView {
  FrameBusView._(this.seq, this.width, this.height, this.format,
      this.timestampNs, this.bytes);

  /// Committed sequence number of this frame.
  final int seq;
  final int width;
  final int height;

  /// Format code from the producer (`1` = NV21).
  final int format;
  final int timestampNs;

  /// Zero-copy view of the NV21 payload.
  final Uint8List bytes;
}

/// Dart FFI consumer for the Java-owned [DirectFrameBus] — the hybrid
/// transport. Reads slot payloads in place via a seqlock: acquire-load
/// the seq, take a zero-copy view, acquire-load it again; a mismatch
/// means the producer overwrote the slot mid-read and the frame is
/// dropped (never torn).
final class FrameBus {
  FrameBus._(this._slotAddrs, DynamicLibrary lib)
      : _seqAcquire =
            lib.lookupFunction<_SeqAcquireNative, _SeqAcquireDart>(
                'frame_bus_seq_acquire');

  /// Bytes reserved for the header ahead of the payload — mirrors
  /// DirectFrameBus.HEADER_BYTES. Layout: seq u64 @0, w i32 @8,
  /// h i32 @12, format i32 @16, payload_len i32 @20, ts u64 @24.
  static const int headerBytes = 64;

  final List<int> _slotAddrs;
  final _SeqAcquireDart _seqAcquire;

  /// Attaches the FFI reader. [slotAddrs] comes from
  /// `CameraApi.getFrameBusAddresses()`; returns null when the native
  /// library can't be loaded.
  static FrameBus? attach(List<int> slotAddrs, {String? libraryPath}) {
    if (slotAddrs.isEmpty || slotAddrs.any((a) => a == 0)) return null;
    try {
      return FrameBus._(
          slotAddrs, DynamicLibrary.open(libraryPath ?? 'libframe_bus.so'));
    } on Object {
      return null;
    }
  }

  /// seqlock read of [slot]: returns a zero-copy payload view iff the
  /// header seq equals [expectedSeq] before and after the read.
  FrameBusView? readSlot(int slot, int expectedSeq) {
    if (slot < 0 || slot >= _slotAddrs.length) return null;
    final base = Pointer<Uint8>.fromAddress(_slotAddrs[slot]);
    if (_seqAcquire(base) != expectedSeq) return null;
    final len = (base + 20).cast<Int32>().value;
    final w = (base + 8).cast<Int32>().value;
    final h = (base + 12).cast<Int32>().value;
    final fmt = (base + 16).cast<Int32>().value;
    final ts = (base + 24).cast<Uint64>().value;
    if (len <= 0) return null;
    final payload = (base + headerBytes).asTypedList(len);
    // Re-validate: producer may have overwritten the slot while we read.
    if (_seqAcquire(base) != expectedSeq) return null;
    return FrameBusView._(expectedSeq, w, h, fmt, ts, payload);
  }
}
