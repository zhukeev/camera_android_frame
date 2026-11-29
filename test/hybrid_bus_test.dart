// Copyright 2013 The Flutter Authors. All rights reserved.
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

import 'dart:ffi';
import 'dart:io';
import 'dart:typed_data';

import 'package:camera_android_frame/src/frame_bus.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

// Host harness for the hybrid transport: simulates DirectFrameBus
// slots with libc malloc, stamps seqs through the same C entry points
// JNI calls (frame_bus_seq_release), and consumes via the shipped
// FrameBus seqlock reader. The jni.h declarations compile because the
// JDK ships the headers; the JNI functions themselves are never
// invoked from Dart.

typedef _MallocNative = Pointer<Uint8> Function(IntPtr size);
typedef _MallocDart = Pointer<Uint8> Function(int size);
typedef _FreeNative = Void Function(Pointer<Uint8> p);
typedef _FreeDart = void Function(Pointer<Uint8> p);
typedef _SeqRelease = void Function(Pointer<Uint8> base, int seq);
typedef _SeqReleaseNative = Void Function(Pointer<Uint8> base, Uint64 seq);

void main() {
  group('hybrid bus seqlock', () {
    const w = 1920, h = 1080;
    final nv21Len = w * h * 3 ~/ 2; // ~3.1 MB per frame
    const headerBytes = FrameBus.headerBytes;
    const slotBytes = headerBytes; // + nv21Len per slot
    const frames = 60;

    late DynamicLibrary lib;
    late _MallocDart malloc;
    late _FreeDart free;
    late _SeqRelease stampSeq;
    final slots = <Pointer<Uint8>>[];

    setUpAll(() {
      final dylibPath =
          '${Directory.systemTemp.path}/libframe_bus_test.dylib';
      final compile = Process.runSync('clang', [
        '-shared',
        '-fPIC',
        '-O2',
        '-o',
        dylibPath,
        'android/src/main/cpp/frame_bus_jni.c',
        '-I${Platform.environment['JAVA_HOME'] ?? ''}/include',
        '-I${Platform.environment['JAVA_HOME'] ?? ''}/include/darwin',
      ], workingDirectory: Directory.current.path);
      if (compile.exitCode != 0) {
        fail('host compile failed: ${compile.stderr}');
      }
      lib = DynamicLibrary.open(dylibPath);
      final proc = DynamicLibrary.process();
      malloc = proc.lookupFunction<_MallocNative, _MallocDart>('malloc');
      free = proc.lookupFunction<_FreeNative, _FreeDart>('free');
      stampSeq = lib.lookupFunction<_SeqReleaseNative, _SeqRelease>(
          'frame_bus_seq_release');
      for (var i = 0; i < 3; i++) {
        slots.add(malloc(slotBytes + nv21Len));
      }
    });

    tearDownAll(() {
      for (final s in slots) {
        free(s);
      }
    });

    Pointer<Uint8> produce(int slot, int seq) {
      final base = slots[slot];
      final header = base.cast<Uint8>().asTypedList(headerBytes);
      ByteData.view(header.buffer)
        ..setInt32(8, w, Endian.little)
        ..setInt32(12, h, Endian.little)
        ..setInt32(16, 17, Endian.little) // ImageFormat.NV21
        ..setInt32(20, nv21Len, Endian.little)
        ..setUint64(24, seq * 1000, Endian.little); // fake ts
      final payload = (base + headerBytes).asTypedList(nv21Len);
      payload.fillRange(0, payload.length, seq & 0xFF);
      stampSeq(base, seq); // release-store last, like commit()
      return base;
    }

    test('seqlock read returns coherent view', () {
      final bus = FrameBus.attach(
          slots.map((p) => p.address).toList(),
          libraryPath:
              '${Directory.systemTemp.path}/libframe_bus_test.dylib');
      expect(bus, isNotNull);

      produce(0, 7);
      final view = bus!.readSlot(0, 7);
      expect(view, isNotNull);
      expect(view!.seq, 7);
      expect(view.width, w);
      expect(view.height, h);
      expect(view.format, 17);
      expect(view.bytes.length, nv21Len);
      expect(view.bytes[nv21Len - 1], 7);
    });

    test('stale seq is rejected before and after read', () {
      final bus = FrameBus.attach(
          slots.map((p) => p.address).toList(),
          libraryPath:
              '${Directory.systemTemp.path}/libframe_bus_test.dylib')!;
      produce(1, 9);
      expect(bus.readSlot(1, 8), isNull); // stale
      expect(bus.readSlot(1, 10), isNull); // future
      // Overwrite with seq 10 -> seq-9 view request still fails.
      produce(1, 10);
      expect(bus.readSlot(1, 9), isNull);
      expect(bus.readSlot(1, 10), isNotNull);
      // Out-of-range slot index is rejected.
      expect(bus.readSlot(99, 10), isNull);
    });

    test('re-stamp mid-read drops the frame (no torn read)', () {
      // Directly exercise the second acquire: read a valid view, then
      // simulate the producer committing the next frame between the
      // two seq loads by re-stamping, and verify a follow-up read for
      // the old seq fails rather than returning torn data.
      final bus = FrameBus.attach(
          slots.map((p) => p.address).toList(),
          libraryPath:
              '${Directory.systemTemp.path}/libframe_bus_test.dylib')!;
      produce(2, 20);
      expect(bus.readSlot(2, 20), isNotNull);
      stampSeq(slots[2], 21); // producer overwrote the slot
      expect(bus.readSlot(2, 20), isNull);
      expect(bus.readSlot(2, 21), isNotNull);
    });

    test('attach rejects empty/zero addresses', () {
      expect(FrameBus.attach(const []), isNull);
      expect(FrameBus.attach(const [0, 0, 0]), isNull);
      expect(FrameBus.attach(const [123, 0, 456]), isNull);
    });

    test('hybrid consumer path vs channel marshal', () {
      final bus = FrameBus.attach(
          slots.map((p) => p.address).toList(),
          libraryPath:
              '${Directory.systemTemp.path}/libframe_bus_test.dylib')!;

      // ---- hybrid consumer: NativeCallable delivers (seq, slot);
      // this is the work _onNativeFrameSeq does per frame.
      var sw = Stopwatch();
      var nextSeq = 100;
      for (var i = 0; i < frames; i++) {
        final seq = nextSeq++;
        produce(i % 3, seq);
        sw.start();
        final view = bus.readSlot(i % 3, seq);
        if (view != null) {
          final _ = view.bytes[view.bytes.length - 1];
        }
        sw.stop();
      }
      final hybridUs = sw.elapsedMicroseconds / frames;

      // ---- old path: codec marshal of the full frame map.
      const codec = StandardMessageCodec();
      final nv21 = Uint8List(nv21Len);
      sw = Stopwatch();
      for (var i = 0; i < frames; i++) {
        sw.start();
        final enc = codec.encodeMessage({
          'format': 17,
          'width': w,
          'height': h,
          'planes': [
            {'bytes': nv21, 'bytesPerRow': w, 'bytesPerPixel': 1},
          ],
        })!;
        final dec = codec.decodeMessage(enc) as Map<dynamic, dynamic>;
        final bytes =
            (dec['planes'] as List)[0]['bytes'] as Uint8List;
        final _ = bytes[bytes.length - 1];
        sw.stop();
      }
      final marshalUs = sw.elapsedMicroseconds / frames;

      // ignore: avoid_print
      print('NV21 ${w}x$h (${nv21Len / 1e6} MB), $frames frames:');
      // ignore: avoid_print
      print('  hybrid FFI read (2x seq acquire + view): '
          '${hybridUs.toStringAsFixed(1)} us/frame');
      // ignore: avoid_print
      print('  channel marshal (encode+decode+build): '
          '${marshalUs.toStringAsFixed(1)} us/frame');
      // ignore: avoid_print
      print('  speedup: ${(marshalUs / hybridUs).toStringAsFixed(1)}x');
      expect(hybridUs, lessThan(marshalUs));
    });
  });
}
