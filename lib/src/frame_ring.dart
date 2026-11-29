// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

import 'dart:ffi';
import 'dart:typed_data';


/// Mirrors `FrameRingInfo` in android/src/main/cpp/frame_ring.h.
final class _FrameRingInfo extends Struct {
  @Uint64()
  external int seq;
  @Uint64()
  external int timestampNs;
  @Uint64()
  external int payloadLen;
  @Int32()
  external int width;
  @Int32()
  external int height;
  @Int32()
  external int format;
}

typedef _AcquireLatestNative = Uint64 Function(
    Pointer<Void> ring, Pointer<_FrameRingInfo> out);
typedef _AcquireLatestDart = int Function(
    Pointer<Void> ring, Pointer<_FrameRingInfo> out);
typedef _AcquireNative = Uint64 Function(Pointer<Void> ring, Uint64 seq);
typedef _AcquireDart = int Function(Pointer<Void> ring, int seq);
typedef _ReadPayloadNative = Pointer<Uint8> Function(
    Pointer<Void> ring, Uint64 seq);
typedef _ReadPayloadDart = Pointer<Uint8> Function(
    Pointer<Void> ring, int seq);
typedef _ReadLenNative = Uint64 Function(Pointer<Void> ring, Uint64 seq);
typedef _ReadLenDart = int Function(Pointer<Void> ring, int seq);
typedef _ReleaseNative = Void Function(Pointer<Void> ring, Uint64 seq);
typedef _ReleaseDart = void Function(Pointer<Void> ring, int seq);
typedef _LastInfoNative = Pointer<_FrameRingInfo> Function(Pointer<Void> ring);
typedef _LastInfoDart = Pointer<_FrameRingInfo> Function(Pointer<Void> ring);
typedef _CounterNative = Uint64 Function(Pointer<Void> ring);
typedef _CounterDart = int Function(Pointer<Void> ring);

/// A read view onto one acquired native ring slot.
///
/// [bytes] aliases native memory — it stays valid only while the slot is
/// held (until [FrameRing.release] or the next `acquire*` call on the
/// same bridge). Copy it if it must outlive the hold.
final class FrameRingView {
  FrameRingView._(this.seq, this.width, this.height,
      this.format, this.timestampNs, this._payload, this.length);

  final Pointer<Uint8> _payload;
  final int length;

  /// Committed sequence number of this frame.
  final int seq;
  final int width;
  final int height;

  /// Format code from the producer (`1` = NV21).
  final int format;
  final int timestampNs;

  /// Zero-copy view of the NV21 payload.
  Uint8List get bytes => _payload.asTypedList(length);
}

/// Dart FFI consumer for the native frame ring shared with the Java side.
///
/// Java writes NV21 frames into ring slots (one libyuv conversion, no
/// Java-heap copies); this bridge reads them in place. Acquire/release
/// holds bound the producer's backpressure: holding all slots stalls
/// production, so release promptly.
final class FrameRing {
  FrameRing._(this._ring, DynamicLibrary lib)
      : _acquireLatest =
            lib.lookupFunction<_AcquireLatestNative, _AcquireLatestDart>(
                'frame_ring_acquire_latest'),
        _acquire = lib.lookupFunction<_AcquireNative, _AcquireDart>(
            'frame_ring_acquire'),
        _readPayload =
            lib.lookupFunction<_ReadPayloadNative, _ReadPayloadDart>(
                'frame_ring_read_payload'),
        _readLen = lib.lookupFunction<_ReadLenNative, _ReadLenDart>(
            'frame_ring_read_len'),
        _release = lib.lookupFunction<_ReleaseNative, _ReleaseDart>(
            'frame_ring_release'),
        _lastInfo = lib.lookupFunction<_LastInfoNative, _LastInfoDart>(
            'frame_ring_last_info'),
        _committed = lib.lookupFunction<_CounterNative, _CounterDart>(
            'frame_ring_committed'),
        _dropped = lib.lookupFunction<_CounterNative, _CounterDart>(
            'frame_ring_dropped');

  final Pointer<Void> _ring;
  final _AcquireLatestDart _acquireLatest;
  final _AcquireDart _acquire;
  final _ReadPayloadDart _readPayload;
  final _ReadLenDart _readLen;
  final _LastInfoDart _lastInfo;
  final _ReleaseDart _release;
  final _CounterDart _committed;
  final _CounterDart _dropped;

  /// Frames dropped by the producer due to backpressure.
  int get droppedFrames => _dropped(_ring);

  /// Total committed frames.
  int get committedFrames => _committed(_ring);

  /// Attaches to the ring created on the Java side, or returns null when
  /// the native library can't be loaded (e.g. unit tests on the host).
  /// [libraryPath] overrides the shared-library name for tests.
  static FrameRing? attach(int address, {String? libraryPath}) {
    if (address == 0) return null;
    try {
      return FrameRing._(Pointer<Void>.fromAddress(address),
          DynamicLibrary.open(libraryPath ?? 'libframe_ring.so'));
    } on Object {
      return null;
    }
  }

  /// Acquires a specific committed sequence. Returns null when the frame
  /// was already overwritten by the producer.
  FrameRingView? acquire(int seq) {
    if (_acquire(_ring, seq) == 0) return null;
    final info = _lastInfo(_ring);
    final payload = _readPayload(_ring, seq);
    final len = _readLen(_ring, seq);
    if (info.address == 0 || payload.address == 0 || len <= 0) {
      _release(_ring, seq);
      return null;
    }
    return FrameRingView._(seq, info.ref.width, info.ref.height,
        info.ref.format, info.ref.timestampNs, payload, len);
  }

  /// Acquires the newest committed frame, or null when none is pending.
  FrameRingView? acquireLatest() {
    final seq = _acquireLatest(_ring, nullptr);
    if (seq == 0) return null;
    final info = _lastInfo(_ring);
    final payload = _readPayload(_ring, seq);
    if (info.address == 0 || payload.address == 0) {
      _release(_ring, seq);
      return null;
    }
    return FrameRingView._(seq, info.ref.width, info.ref.height,
        info.ref.format, info.ref.timestampNs, payload,
        info.ref.payloadLen);
  }

  /// Releases an acquired frame so its slot can be reused.
  void release(FrameRingView view) => _release(_ring, view.seq);
}
