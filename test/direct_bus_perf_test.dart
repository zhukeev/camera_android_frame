// Copyright 2013 The Flutter Authors. All rights reserved.
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

import 'dart:typed_data';

import 'package:camera_android_frame/src/type_conversion.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

void main() {
  group('direct-buffer bus perf', () {
    const w = 1920, h = 1080;
    final nv21Len = w * h * 3 ~/ 2; // ~3.1 MB per frame
    const headerBytes = 64;
    const frames = 60;

    test('BinaryCodec bus vs channel marshal', () {
      // ---- alt-1 receive path: engine memcpy (proxied by setRange —
      // the engine copies the direct buffer into a Dart ByteData at
      // dispatch time) + header parse + zero-copy view.
      final slot = ByteData(headerBytes + nv21Len);
      slot.setInt32(8, w, Endian.little);
      slot.setInt32(12, h, Endian.little);
      slot.setInt32(16, 17, Endian.little); // ImageFormat.NV21
      slot.setInt32(20, nv21Len, Endian.little);
      final dartBuf = Uint8List(headerBytes + nv21Len);

      var sw = Stopwatch();
      for (var i = 0; i < frames; i++) {
        sw.start();
        // engine dispatch copy (proxy): direct buffer -> Dart heap
        dartBuf.setRange(0, dartBuf.length, slot.buffer.asUint8List());
        final data = dartBuf.buffer.asByteData();
        final width = data.getInt32(8, Endian.little);
        final height = data.getInt32(12, Endian.little);
        final len = data.getInt32(20, Endian.little);
        final bytes = dartBuf.buffer
            .asUint8List(data.offsetInBytes + headerBytes, len);
        final _ = bytes[bytes.length - 1];
        assert(width == w && height == h);
        sw.stop();
      }
      final busUs = sw.elapsedMicroseconds / frames;

      // ---- old path: codec marshal of the full frame map.
      const codec = StandardMessageCodec();
      Map<dynamic, dynamic> frameMap(Uint8List bytes) => {
            'format': 17,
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
        final img = cameraImageFromPlatformData(decoded);
        final _ = img.planes[0].bytes[img.planes[0].bytes.length - 1];
        sw.stop();
      }
      final marshalUs = sw.elapsedMicroseconds / frames;

      // ignore: avoid_print
      print(
        'NV21 ${w}x$h (${(nv21Len / 1048576).toStringAsFixed(1)} MB), '
        '$frames frames:\n'
        '  DirectFrameBus (memcpy + parse + view): '
        '${busUs.toStringAsFixed(1)} us/frame\n'
        '  Channel marshal (encode+decode+build): '
        '${marshalUs.toStringAsFixed(1)} us/frame\n'
        '  speedup: ${(marshalUs / busUs).toStringAsFixed(1)}x',
      );

      expect(busUs < marshalUs, isTrue);
    });
  });
}
