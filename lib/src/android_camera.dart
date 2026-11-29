// Copyright 2013 The Flutter Authors
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

import 'dart:async';
import 'dart:ffi';
import 'dart:math';

import 'package:camera_platform_interface_frame/camera_platform_interface_frame.dart';
import 'package:flutter/services.dart';
import 'package:flutter/widgets.dart';
import 'package:stream_transform/stream_transform.dart';

import 'frame_ring.dart';
import 'messages.g.dart';
import 'type_conversion.dart';
import 'utils.dart';

/// The Android implementation of [CameraPlatform] that uses method channels.
class AndroidCamera extends CameraPlatform {
  /// Creates a new [CameraPlatform] instance.
  AndroidCamera({@visibleForTesting CameraApi? hostApi})
    : _hostApi = hostApi ?? CameraApi();

  /// Registers this class as the default instance of [CameraPlatform].
  static void registerWith() {
    CameraPlatform.instance = AndroidCamera();
  }

  final CameraApi _hostApi;

  /// The name of the channel that device events from the platform side are
  /// sent on.
  @visibleForTesting
  static const String deviceEventChannelName =
      'plugins.flutter.io/camera_android/fromPlatform';

  /// The controller we need to broadcast the different events coming
  /// from handleMethodCall, specific to camera events.
  ///
  /// It is a `broadcast` because multiple controllers will connect to
  /// different stream views of this Controller.
  /// This is only exposed for test purposes. It shouldn't be used by clients of
  /// the plugin as it may break or change at any time.
  @visibleForTesting
  final StreamController<CameraEvent> cameraEventStreamController =
      StreamController<CameraEvent>.broadcast();

  /// Handler for device-level callbacks from the native side.
  @visibleForTesting
  late final HostDeviceMessageHandler hostHandler = HostDeviceMessageHandler();

  /// Map of camera IDs to camera-level callback handlers listening to their
  /// respective platform channels.
  @visibleForTesting
  final Map<int, HostCameraMessageHandler> hostCameraHandlers =
      <int, HostCameraMessageHandler>{};

  // The stream to receive frames from the native code.
  StreamSubscription<dynamic>? _platformImageStreamSubscription;

  // The stream for vending frames to platform interface clients.
  StreamController<CameraImageData>? _frameStreamController;

  Stream<CameraEvent> _cameraEvents(int cameraId) => cameraEventStreamController
      .stream
      .where((CameraEvent event) => event.cameraId == cameraId);

  // The stream to receive frames from the native code.
  StreamSubscription<dynamic>? _platformFramesStreamSubscription;

  // The stream for vending frames to platform interface clients.
  StreamController<CameraImageData>? _framesStreamController;

  /// Zero-copy native ring (see frame_ring.c). Null when the native
  /// library is unavailable; the platform-channel path then applies.
  FrameRing? _frameRing;
  bool _frameRingTried = false;

  /// Slot currently held for the consumer. Released when the next
  /// native frame is acquired or the stream is cancelled.
  FrameRingView? _heldFrame;

  Future<FrameRing?> _ensureFrameRing() async {
    if (_frameRingTried) return _frameRing;
    _frameRingTried = true;
    try {
      final int address = await _hostApi.getFrameRingAddress();
      _frameRing = FrameRing.attach(address);
    } on Object {
      _frameRing = null;
    }
    return _frameRing;
  }

  /// Builds a [CameraImageData] whose single NV21 plane aliases the
  /// native ring slot — zero copies across the FFI boundary.
  CameraImageData? _nativeFrameImage(Map<dynamic, dynamic> map) {
    final Object? seq = map['nativeSeq'];
    if (seq is! int) return null;
    final CameraImageData? image = _nativeFrameFromSeq(seq);
    if (image == null) return null;
    return CameraImageData(
      format: image.format,
      height: image.height,
      width: image.width,
      planes: image.planes,
      lensAperture: (map['lensAperture'] as num?)?.toDouble(),
      sensorExposureTime: (map['sensorExposureTime'] as num?)?.toInt(),
      sensorSensitivity: (map['sensorSensitivity'] as num?)?.toDouble(),
    );
  }

  /// Acquires ring sequence [seq] and wraps it as a [CameraImageData],
  /// releasing the previously held view first. Returns null when the
  /// frame was overwritten before we could acquire it.
  CameraImageData? _nativeFrameFromSeq(int seq) {
    final FrameRing? ring = _frameRing;
    if (ring == null) return null;
    final FrameRingView? view = ring.acquire(seq);
    if (view == null) return null;
    final FrameRingView? prev = _heldFrame;
    _heldFrame = view;
    if (prev != null) ring.release(prev);
    return CameraImageData(
      format: CameraImageFormat(ImageFormatGroup.nv21, raw: view.format),
      height: view.height,
      width: view.width,
      planes: <CameraImagePlane>[
        CameraImagePlane(
          bytes: view.bytes,
          bytesPerRow: view.width,
          bytesPerPixel: 1,
          width: view.width,
          height: view.height,
        ),
      ],
    );
  }

  /// NativeCallable posting frame seqs straight into this isolate's
  /// event loop — replaces the framesStream EventChannel when the
  /// platform supports it.
  NativeCallable<Void Function(Uint64)>? _framePostCallback;
  bool _useNativeFrameCallback = false;

  /// Invoked by the producer thread (via JNI) with each committed ring
  /// sequence. Runs on this isolate's event loop.
  void _onNativeFrameSeq(int seq) {
    final CameraImageData? image = _nativeFrameFromSeq(seq);
    if (image != null) {
      _framesStreamController?.add(image);
    }
    // Same backpressure ack the EventChannel path uses.
    try {
      _hostApi.receivedFrameStreamData();
    } on Object {
      // Best-effort ack; dropping a frame is recoverable.
    }
  }

  @override
  Future<List<CameraDescription>> availableCameras() async {
    try {
      final List<PlatformCameraDescription> cameraDescriptions = await _hostApi
          .getAvailableCameras();
      return cameraDescriptions.map((
        PlatformCameraDescription cameraDescription,
      ) {
        return CameraDescription(
          name: cameraDescription.name,
          lensDirection: cameraLensDirectionFromPlatform(
            cameraDescription.lensDirection,
          ),
          sensorOrientation: cameraDescription.sensorOrientation,
        );
      }).toList();
    } on PlatformException catch (e) {
      throw CameraException(e.code, e.message);
    }
  }

  @override
  Future<int> createCamera(
    CameraDescription cameraDescription,
    ResolutionPreset? resolutionPreset, {
    bool enableAudio = false,
  }) => createCameraWithSettings(
    cameraDescription,
    MediaSettings(resolutionPreset: resolutionPreset, enableAudio: enableAudio),
  );

  @override
  Future<int> createCameraWithSettings(
    CameraDescription cameraDescription,
    MediaSettings? mediaSettings,
  ) async {
    try {
      return await _hostApi.create(
        cameraDescription.name,
        mediaSettingsToPlatform(mediaSettings),
      );
    } on PlatformException catch (e) {
      throw CameraException(e.code, e.message);
    }
  }

  @override
  Future<void> initializeCamera(
    int cameraId, {
    ImageFormatGroup imageFormatGroup = ImageFormatGroup.unknown,
  }) async {
    hostCameraHandlers.putIfAbsent(
      cameraId,
      () => HostCameraMessageHandler(cameraId, cameraEventStreamController),
    );

    final completer = Completer<void>();

    unawaited(
      onCameraInitialized(cameraId).first.then((CameraInitializedEvent value) {
        completer.complete();
      }),
    );

    try {
      await _hostApi.initialize(imageFormatGroupToPlatform(imageFormatGroup));
    } on PlatformException catch (e, s) {
      completer.completeError(CameraException(e.code, e.message), s);
    }

    return completer.future;
  }

  @override
  Future<void> dispose(int cameraId) async {
    final HostCameraMessageHandler? handler = hostCameraHandlers.remove(
      cameraId,
    );
    handler?.dispose();

    await _hostApi.dispose();
  }

  @override
  Stream<CameraInitializedEvent> onCameraInitialized(int cameraId) {
    return _cameraEvents(cameraId).whereType<CameraInitializedEvent>();
  }

  @override
  Stream<CameraResolutionChangedEvent> onCameraResolutionChanged(int cameraId) {
    return _cameraEvents(cameraId).whereType<CameraResolutionChangedEvent>();
  }

  @override
  Stream<CameraClosingEvent> onCameraClosing(int cameraId) {
    return _cameraEvents(cameraId).whereType<CameraClosingEvent>();
  }

  @override
  Stream<CameraErrorEvent> onCameraError(int cameraId) {
    return _cameraEvents(cameraId).whereType<CameraErrorEvent>();
  }

  @override
  Stream<VideoRecordedEvent> onVideoRecordedEvent(int cameraId) {
    return _cameraEvents(cameraId).whereType<VideoRecordedEvent>();
  }

  @override
  Stream<DeviceOrientationChangedEvent> onDeviceOrientationChanged() {
    return hostHandler.deviceEventStreamController.stream
        .whereType<DeviceOrientationChangedEvent>();
  }

  @override
  Future<void> lockCaptureOrientation(
    int cameraId,
    DeviceOrientation orientation,
  ) async {
    await _hostApi.lockCaptureOrientation(
      deviceOrientationToPlatform(orientation),
    );
  }

  @override
  Future<void> unlockCaptureOrientation(int cameraId) async {
    await _hostApi.unlockCaptureOrientation();
  }

  @override
  Future<XFile> takePicture(int cameraId) async {
    final String path = await _hostApi.takePicture();
    return XFile(path);
  }

  @override
  Future<CameraImageData> capturePreviewFrame() async {
    final imageData = await _hostApi.capturePreviewFrame();
    final map = imageData as Map<dynamic, dynamic>;
    if (map['nativeSeq'] is int) {
      await _ensureFrameRing();
      final CameraImageData? native = _nativeFrameImage(map);
      if (native != null) return native;
    }
    return cameraImageFromPlatformData(map);
  }

  @override
  Future<XFile> saveAsJpeg(
    CameraImageData imageData,
    String outputPath,
    int rotation,
    int quality,
  ) async {
    final filePath = await _hostApi.saveAsJpeg(
      imageDataToPlatformData(imageData).cast<String, Object>(),
      outputPath,
      rotation,
      quality,
    );
    return XFile(filePath);
  }

  @override
  Future<XFile> capturePreviewFrameJpeg(
    String outputPath, [
    int rotation = 0,
    int quality = 100,
  ]) async {
    final path = await _hostApi.capturePreviewFrameJpeg(
      outputPath,
      rotation,
      quality,
    );
    return XFile(path);
  }

  @override
  Future<void> startListenFrames({
    void Function(CameraImageData image)? frameCallback,
  }) async {
    await _ensureFrameRing();
    _installFramePostCallback();
    await _hostApi.startListenFrames();
    if (!_useNativeFrameCallback) {
      _startFramesStreamListener();
    }
    _installFramesStreamController();
    if (frameCallback != null) {
      _framesStreamController!.stream.listen(frameCallback);
    }
  }

  @override
  Future<void> stopListenFrames() async {
    if (_useNativeFrameCallback) {
      try {
        await _hostApi.setFramePostCallback(0);
      } on Object {
        // Camera may already be gone.
      }
      _useNativeFrameCallback = false;
    }
    await _hostApi.stopListenFrames();
    await _platformFramesStreamSubscription?.cancel();
    _platformFramesStreamSubscription = null;
    await _framesStreamController?.close();
    _framesStreamController = null;
  }

  // This optimization is unnecessary on Android.
  @override
  Future<void> prepareForVideoRecording() async {}

  @override
  Future<void> startVideoRecording(
    int cameraId, {
    Duration? maxVideoDuration,
    String? videoOutputPath,
  }) async {
    // Ignore maxVideoDuration, as it is unimplemented and deprecated.
    return startVideoCapturing(
      VideoCaptureOptions(cameraId, videoOutputPath: videoOutputPath),
    );
  }

  @override
  Future<void> startVideoCapturing(VideoCaptureOptions options) async {
    await _hostApi.startVideoRecording(
      options.streamCallback != null,
      videoOutputPath: options.videoOutputPath,
    );

    if (options.streamCallback != null) {
      _installStreamController().stream.listen(options.streamCallback);
      _startStreamListener();
    }
  }

  @override
  Future<XFile> stopVideoRecording(int cameraId) async {
    final String path = await _hostApi.stopVideoRecording();
    return XFile(path);
  }

  @override
  Future<void> pauseVideoRecording(int cameraId) =>
      _hostApi.pauseVideoRecording();

  @override
  Future<void> resumeVideoRecording(int cameraId) =>
      _hostApi.resumeVideoRecording();

  @override
  bool supportsImageStreaming() => true;

  @override
  Stream<CameraImageData> onStreamedFrameAvailable(
    int cameraId, {
    CameraImageStreamOptions? options,
  }) {
    _installStreamController(onListen: _onFrameStreamListen);
    return _frameStreamController!.stream;
  }

  @override
  Stream<CameraImageData> onStreamedFramesAvailable() {
    _framesStreamController = _installFramesStreamController(
      onListen: _onFramesStreamListen,
    );
    return _framesStreamController!.stream;
  }

  StreamController<CameraImageData> _installStreamController({
    void Function()? onListen,
  }) {
    _frameStreamController = StreamController<CameraImageData>(
      onListen: onListen ?? () {},
      onPause: _onFrameStreamPauseResume,
      onResume: _onFrameStreamPauseResume,
      onCancel: _onFrameStreamCancel,
    );
    return _frameStreamController!;
  }

  StreamController<CameraImageData> _installFramesStreamController({
    void Function()? onListen,
  }) {
    _framesStreamController = StreamController<CameraImageData>(
      onListen: onListen ?? () {},
      onPause: _onFramesStreamPauseResume,
      onResume: _onFramesStreamPauseResume,
      onCancel: _onFramesStreamCancel,
    );
    return _framesStreamController!;
  }

  void _onFrameStreamListen() {
    _startPlatformStream();
  }

  void _onFramesStreamListen() {
    _startFramesStream();
  }

  Future<void> _startPlatformStream() async {
    await _hostApi.startImageStream();
    _startStreamListener();
  }

  Future<void> _startFramesStream() async {
    await _ensureFrameRing();
    _installFramePostCallback();
    await _hostApi.startListenFrames();
    if (!_useNativeFrameCallback) {
      _startFramesStreamListener();
    }
  }

  /// Registers a NativeCallable so the producer can post ring seqs
  /// straight to this isolate — bypassing the framesStream EventChannel.
  /// Falls back to the EventChannel when the platform can't do it.
  void _installFramePostCallback() {
    _useNativeFrameCallback = false;
    if (_frameRing == null) return;
    try {
      _framePostCallback ??=
          NativeCallable<Void Function(Uint64)>.listener(_onNativeFrameSeq);
      _hostApi.setFramePostCallback(
          _framePostCallback!.nativeFunction.address);
      _useNativeFrameCallback = true;
    } on Object {
      _useNativeFrameCallback = false;
    }
  }

  void _startStreamListener() {
    const cameraEventChannel = EventChannel(
      'plugins.flutter.io/camera_android/imageStream',
    );
    _platformImageStreamSubscription = cameraEventChannel
        .receiveBroadcastStream()
        .listen((dynamic imageData) {
          _frameStreamController!.add(
            cameraImageFromPlatformData(imageData as Map<dynamic, dynamic>),
          );
        });
  }

  void _startFramesStreamListener() {
    const EventChannel framesEventChannel = EventChannel(
      'plugins.flutter.io/camera_android/framesStream',
    );
    _platformFramesStreamSubscription = framesEventChannel
        .receiveBroadcastStream()
        .listen((dynamic imageData) {
          try {
            _hostApi.receivedFrameStreamData();
          } on PlatformException catch (e) {
            throw CameraException(e.code, e.message);
          }
          final map = imageData as Map<dynamic, dynamic>;
          if (map['nativeSeq'] is int) {
            // Zero-copy event: the payload stays in the native ring and
            // is read in place via FFI.
            final CameraImageData? native = _nativeFrameImage(map);
            if (native != null) {
              _framesStreamController!.add(native);
            }
            return;
          }
          _framesStreamController!.add(
            cameraImageFromPlatformData(map),
          );
        });
  }

  FutureOr<void> _onFrameStreamCancel() async {
    await _hostApi.stopImageStream();
    await _platformImageStreamSubscription?.cancel();
    _platformImageStreamSubscription = null;
    _frameStreamController = null;
  }

  FutureOr<void> _onFramesStreamCancel() async {
    if (_useNativeFrameCallback) {
      try {
        await _hostApi.setFramePostCallback(0);
      } on Object {
        // Camera may already be gone.
      }
      _useNativeFrameCallback = false;
    }
    final FrameRingView? held = _heldFrame;
    _heldFrame = null;
    if (held != null) _frameRing?.release(held);
    await _hostApi.stopListenFrames();
    await _platformFramesStreamSubscription?.cancel();
    _platformFramesStreamSubscription = null;
    await _framesStreamController?.close();
    _framesStreamController = null;
  }

  void _onFrameStreamPauseResume() {
    throw CameraException(
      'InvalidCall',
      'Pause and resume are not supported for onStreamedFrameAvailable',
    );
  }

  void _onFramesStreamPauseResume() {
    throw CameraException(
      'InvalidCall',
      'Pause and resume are not supported for onStreamedFramesAvailable',
    );
  }

  @override
  Future<void> setFlashMode(int cameraId, FlashMode mode) =>
      _hostApi.setFlashMode(flashModeToPlatform(mode));

  @override
  Future<void> setExposureMode(int cameraId, ExposureMode mode) =>
      _hostApi.setExposureMode(exposureModeToPlatform(mode));

  @override
  Future<void> setExposurePoint(int cameraId, Point<double>? point) {
    assert(point == null || point.x >= 0 && point.x <= 1);
    assert(point == null || point.y >= 0 && point.y <= 1);

    return _hostApi.setExposurePoint(pointToPlatform(point));
  }

  @override
  Future<double> getMinExposureOffset(int cameraId) async {
    return _hostApi.getMinExposureOffset();
  }

  @override
  Future<double> getMaxExposureOffset(int cameraId) async {
    return _hostApi.getMaxExposureOffset();
  }

  @override
  Future<double> getExposureOffsetStepSize(int cameraId) async {
    return _hostApi.getExposureOffsetStepSize();
  }

  @override
  Future<double> setExposureOffset(int cameraId, double offset) async {
    return _hostApi.setExposureOffset(offset);
  }

  @override
  Future<void> setFocusMode(int cameraId, FocusMode mode) =>
      _hostApi.setFocusMode(focusModeToPlatform(mode));

  @override
  Future<void> setFocusPoint(int cameraId, Point<double>? point) {
    assert(point == null || point.x >= 0 && point.x <= 1);
    assert(point == null || point.y >= 0 && point.y <= 1);

    return _hostApi.setFocusPoint(pointToPlatform(point));
  }

  @override
  Future<double> getMaxZoomLevel(int cameraId) async {
    return _hostApi.getMaxZoomLevel();
  }

  @override
  Future<double> getMinZoomLevel(int cameraId) async {
    return _hostApi.getMinZoomLevel();
  }

  @override
  Future<void> setZoomLevel(int cameraId, double zoom) async {
    try {
      await _hostApi.setZoomLevel(zoom);
    } on PlatformException catch (e) {
      throw CameraException(e.code, e.message);
    }
  }

  @override
  Future<void> pausePreview(int cameraId) async {
    await _hostApi.pausePreview();
  }

  @override
  Future<void> resumePreview(int cameraId) async {
    await _hostApi.resumePreview();
  }

  @override
  Future<void> setDescriptionWhileRecording(
    CameraDescription description,
  ) async {
    await _hostApi.setDescriptionWhileRecording(description.name);
  }

  @override
  Future<void> setJpegImageQuality(int cameraId, int quality) =>
      _hostApi.setJpegImageQuality(quality);

  @override
  Widget buildPreview(int cameraId) {
    return Texture(textureId: cameraId);
  }
}

/// Handles callbacks from the platform host that are not camera-specific.
@visibleForTesting
class HostDeviceMessageHandler implements CameraGlobalEventApi {
  /// Creates a new handler and registers it to listen to the global event platform channel.
  HostDeviceMessageHandler() {
    CameraGlobalEventApi.setUp(this);
  }

  /// The controller that broadcasts device events coming from the host platform.
  final StreamController<DeviceEvent> deviceEventStreamController =
      StreamController<DeviceEvent>.broadcast();
  @override
  void deviceOrientationChanged(PlatformDeviceOrientation orientation) {
    deviceEventStreamController.add(
      DeviceOrientationChangedEvent(deviceOrientationFromPlatform(orientation)),
    );
  }
}

/// Handles camera-specific callbacks from the platform host.
@visibleForTesting
class HostCameraMessageHandler implements CameraEventApi {
  /// Creates a new handler and registers it to listen to its camera's platform channel.
  HostCameraMessageHandler(this.cameraId, this.cameraEventStreamController) {
    CameraEventApi.setUp(this, messageChannelSuffix: '$cameraId');
  }

  /// Removes this handler from its platform channel.
  void dispose() {
    CameraEventApi.setUp(null, messageChannelSuffix: '$cameraId');
  }

  /// The ID of the camera for which this handler listens for events.
  final int cameraId;

  /// The controller which broadcasts camera events from the host platform.
  final StreamController<CameraEvent> cameraEventStreamController;
  @override
  void error(String message) {
    cameraEventStreamController.add(CameraErrorEvent(cameraId, message));
  }

  @override
  void initialized(PlatformCameraState initialState) {
    cameraEventStreamController.add(
      CameraInitializedEvent(
        cameraId,
        initialState.previewSize.width,
        initialState.previewSize.height,
        exposureModeFromPlatform(initialState.exposureMode),
        initialState.exposurePointSupported,
        focusModeFromPlatform(initialState.focusMode),
        initialState.focusPointSupported,
      ),
    );
  }

  @override
  void closed() {
    cameraEventStreamController.add(CameraClosingEvent(cameraId));
  }
}
