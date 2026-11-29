// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

import 'dart:ffi';
import 'dart:io';
import 'dart:typed_data';

import 'package:camera_android_frame/src/frame_ring.dart';
import 'package:camera_android_frame/src/type_conversion.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

// Producer-side bindings mirroring frame_ring.h — the same functions
// the JNI bridge calls on Android. Lets the host test play the camera
// thread while the consumer exercises the shipped FrameRing Dart class.
typedef _CreateN = Pointer<Void> Function(Int32, Int32);
typedef _CreateD = Pointer<Void> Function(int, int);
typedef _AcqWriteN = Int32 Function(Pointer<Void>);
typedef _AcqWriteD = int Function(Pointer<Void>);
typedef _SlotPayN = Pointer<Uint8> Function(Pointer<Void>, Int32);
typedef _SlotPayD = Pointer<Uint8> Function(Pointer<Void>, int);
typedef _CommitN = Uint64 Function(
    Pointer<Void>, Int32, Int32, Int32, Int32, Uint64, Uint64);
typedef _CommitD = int Function(
    Pointer<Void>, int, int, int, int, int, int);

/// Compiles frame_ring.c for the host and returns the dylib path, or
/// null when no C toolchain is available (test then skips).
Future<String?> _buildHostLib(Directory tmp) async {
  final src = File('android/src/main/cpp/frame_ring.c');
  if (!src.existsSync()) return null;
  final out = '${tmp.path}/libframe_ring.dylib';
  final r = await Process.run('cc', [
    '-shared', '-fPIC', '-O2', '-o', out, src.path,
    '-Iandroid/src/main/cpp',
  ]);
  return r.exitCode == 0 ? out : null;
}

void main() {
  group('frame ring perf', () {
    const w = 1920, h = 1080;
    final nv21Len = w * h * 3 ~/ 2; // ~3.1 MB per frame
    const frames = 60;

    late Directory tmp;
    String? libPath;

    setUpAll(() async {
      tmp = await Directory.systemTemp.createTemp('frame_ring_perf');
      libPath = await _buildHostLib(tmp);
    });
    tearDownAll(() => tmp.delete(recursive: true));

    test('zero-copy ring vs channel marshal', () async {
      if (libPath == null) {
        // ignore: avoid_print
        print('SKIP: no C toolchain for host build');
        return;
      }
      final lib = DynamicLibrary.open(libPath!);
      final create =
          lib.lookupFunction<_CreateN, _CreateD>('frame_ring_create');
      final acqWrite = lib.lookupFunction<_AcqWriteN, _AcqWriteD>(
          'frame_ring_acquire_write');
      final slotPay = lib.lookupFunction<_SlotPayN, _SlotPayD>(
          'frame_ring_slot_payload');
      final commit =
          lib.lookupFunction<_CommitN, _CommitD>('frame_ring_commit');

      final ringPtr = create(3, nv21Len);
      expect(ringPtr.address, isNonZero);

      final ring = FrameRing.attach(ringPtr.address, libraryPath: libPath);
      expect(ring, isNotNull);

      int produce(int i) {
        final slot = acqWrite(ringPtr);
        expect(slot, isNonNegative);
        final view = slotPay(ringPtr, slot).asTypedList(nv21Len);
        view.fillRange(0, nv21Len, i & 0xFF); // NV21 payload
        return commit(ringPtr, slot, w, h, 1, i, nv21Len);
      }

      // ---- new path: light event marshal + FFI acquire + zero-copy
      // view + release. Producer cost (the libyuv conversion) is equal
      // on both paths, so it's timed in neither.
      const codec = StandardMessageCodec();
      var sw = Stopwatch();
      for (var i = 0; i < frames; i++) {
        produce(i);
        sw.start();
        // The light {nativeSeq, w, h} event still crosses the channel.
        final ev = codec.decodeMessage(codec.encodeMessage(
            {'nativeSeq': i + 1, 'width': w, 'height': h, 'format': 17})!);
        final v = ring!.acquire((ev as Map)['nativeSeq'] as int)!;
        // Touch the payload the way a consumer would (e.g. scan a byte).
        final _ = v.bytes[v.length - 1];
        ring.release(v);
        sw.stop();
      }
      final ffiUs = sw.elapsedMicroseconds / frames;

      // ---- newest path: NativeCallable posts the seq via a function
      // pointer — no channel marshal at all; only the FFI
      // acquire/read/release remains.
      sw = Stopwatch();
      for (var i = 0; i < frames; i++) {
        final seq = produce(i);
        sw.start();
        final v = ring!.acquire(seq)!;
        final _ = v.bytes[v.length - 1];
        ring.release(v);
        sw.stop();
      }
      final callbackUs = sw.elapsedMicroseconds / frames;

      // ---- old path: codec marshal of the full frame map (Dart-side
      // cost only — the Java-side Arrays.copyOf + JNI marshal are extra).
      Map<dynamic, dynamic> frameMap(Uint8List bytes) => {
            'format': 17, // ImageFormat.NV21
            'width': w,
            'height': h,
            'planes': [
              {
                'bytes': bytes,
                'bytesPerRow': w,
                'bytesPerPixel': 1,
                'width': w,
                'height': h,
              }
            ],
          };

      final payload = Uint8List(nv21Len)..fillRange(0, nv21Len, 7);
      sw = Stopwatch();
      for (var i = 0; i < frames; i++) {
        sw.start();
        final encoded = codec.encodeMessage(frameMap(payload))!;
        final decoded = codec.decodeMessage(encoded) as Map;
        // The old path also builds a CameraImageData per frame.
        final img = cameraImageFromPlatformData(decoded);
        final _ = img.planes[0].bytes[img.planes[0].bytes.length - 1];
        sw.stop();
      }
      final marshalUs = sw.elapsedMicroseconds / frames;

      // ignore: avoid_print
      print(
        'NV21 ${w}x$h (${(nv21Len / 1048576).toStringAsFixed(1)} MB), '
        '$frames frames:\n'
        '  EventChannel light event + FFI:  '
        '${ffiUs.toStringAsFixed(1)} us/frame\n'
        '  NativeCallable + FFI (no marshal): '
        '${callbackUs.toStringAsFixed(1)} us/frame\n'
        '  Channel marshal (encode+decode): '
        '${marshalUs.toStringAsFixed(1)} us/frame\n'
        '  speedup vs marshal: ${(marshalUs / ffiUs).toStringAsFixed(1)}x '
        '/ ${(marshalUs / callbackUs).toStringAsFixed(1)}x',
      );

      expect(ring!.committedFrames, frames * 2);
      expect(callbackUs < ffiUs, isTrue);
      expect(ffiUs < marshalUs, isTrue);
    });

    test('produce-side copy: per-byte loop vs bulk write', () {
      // Approximates the FastYuv fix: the old imageToI420Into copied
      // plane bytes one-by-one (worse on-device — a JNI ByteBuffer.get
      // per byte); the libyuv path is one native call ≈ memcpy. Dart
      // proxies: per-element loop vs setRange over the same 3 MB.
      final src = Uint8List(nv21Len)..fillRange(0, nv21Len, 9);
      final dst = Uint8List(nv21Len);

      var sw = Stopwatch()..start();
      for (var f = 0; f < frames; f++) {
        for (var i = 0; i < nv21Len; i++) {
          dst[i] = src[i];
        }
      }
      sw.stop();
      final loopUs = sw.elapsedMicroseconds / frames;

      sw = Stopwatch()..start();
      for (var f = 0; f < frames; f++) {
        dst.setRange(0, nv21Len, src);
      }
      sw.stop();
      final bulkUs = sw.elapsedMicroseconds / frames;

      // ignore: avoid_print
      print(
        'produce-copy ${(nv21Len / 1048576).toStringAsFixed(1)} MB, '
        '$frames frames (Dart proxy — real gap is larger via JNI):\n'
        '  per-byte loop (old copyPlane): '
        '${loopUs.toStringAsFixed(1)} us/frame\n'
        '  bulk write (libyuv/native):    '
        '${bulkUs.toStringAsFixed(1)} us/frame\n'
        '  speedup: ${(loopUs / bulkUs).toStringAsFixed(1)}x',
      );
      expect(bulkUs < loopUs, isTrue);
    });
  });
}
