## 0.11.0

- **Software zero-shutter-lag** (`software: true` on the ZSL APIs, requires
  `camera_platform_interface_frame` ^2.16.0): `takePicture` serves the
  freshest speculatively-encoded preview frame — **~1.9 ms vs ~1.3 s**
  on-device (A256E profile). Preview-resolution output, no AF/AE
  precapture, no EXIF; skipped when flash may fire. `software: false` →
  unsupported/no-op (no HAL ZSL backend on camera2). Gated consumption
  only — flag off pays zero encode cost; `frameFps` remains the idle
  throttle.
- **Speculative JPEG encode** in `LastFrameStore` (gated by the ZSL flag):
  every accepted frame is encoded on a background thread at predicted
  `takePicture` params; `writeJpeg`/`capturePreviewFrameJpeg` hits serve
  a file write (~1.4 ms) on a `(frameId, rotation, quality)` match.
- **Hybrid frame transport**: Java-owned direct-buffer slot bus +
  `NativeCallable(seq, slot)` delivery + Dart FFI seqlock reads —
  zero-copy stream at ~7 µs/frame read side vs ~1.3 ms codec marshal.
  Falls back to the `BinaryCodec` channel when the native lib is absent.
- **Direct-buffer channel transport**: `BasicMessageChannel` +
  `BinaryCodec` over Java-owned direct `ByteBuffer` slots — one engine
  memcpy per frame, no C/FFI required.
- **Fix: `takePicture` no longer crashes** — `startRegularPreview` now
  passes `pictureImageReader` as a session output (previously dropped
  when `frameStreamReader` was added, so the still-capture request hit
  "unconfigured Input/Output Surface" on every preview session).
- On-device (A256E, indoor, 720p): all transports deliver 100% of
  produced frames at the ~8 fps production ceiling — the transport
  choice affects copies/CPU, not delivered fps at real rates.

## 0.10.26

- Synced with upstream `camera_android` 0.10.13:
  - `setJpegImageQuality` / `JpegQualityFeature` (0.10.11)
  - Groovy → Kotlin DSL build files (0.10.10+16), AGP in `settings.gradle.kts`
  - Pigeon 26 regeneration (`Messages.java`, `messages.g.dart`)
  - custom `videoOutputPath` for recording (0.10.12)
  - `stopVideoRecording` returns the video path via a dedicated
    `videoCaptureFile` so `takePicture` during recording no longer clobbers
    it (0.10.13)
  - precapture/AF trigger reset via `createTriggerResetCallback`
  - minSdk 24; dropped `SdkCapabilityChecker.supportsVideoPause` guard
- Fork-specific build config retained: `io.github.crow-misia.libyuv`
  dependency, Kotlin plugin, NDK pin, `-Xlint:-classfile` (no `-Werror`).
- Unit-test workers pinned to Java 21 (Robolectric SDK 36 sandboxes) while
  the compile toolchain stays on 17.
- Fork env constraints kept at existing minimums; upstream's
  Flutter 3.41/Dart 3.11 minimums are not required by the ported code.

## 0.10.25

- feat: add dedicated IO handler for improved file operations

## 0.10.24

- Performance optimizations 

## 0.10.23

- Frame Picture quality 

## 0.10.22

- support `frameFps`

## 0.10.21

- support `frameFps`

## 0.10.20

- updated camera_platform_interface_frame to 2.10.10


## 0.10.19

- feat(android): sync up `camera_android` to upstream (**^0.10.10+6**)

## 0.10.18

- `capturePreviewFrameJpeg` added paraeters `quality`, `rotation`

## 0.10.17

- fix: image leak

## 0.10.16

- updated camera_platform_interface_frame to 2.10.7

## 0.10.15

- updated camera_platform_interface_frame

## 0.10.14

- Implemented `saveAsJpeg(Map<String, Object> imageData, String outputPath, int rotationDegrees, Result<String> result)` method:
  - Converts YUV420 image (received as Dart map) to NV21 format.
  - Encodes the result into a JPEG image with optional rotation.
  - Saves the JPEG to the specified file path.

## 0.10.13

- Added `capturePreviewFrameJpeg(String path)` method to capture a single JPEG preview frame.
- Introduced internal `ImageReader` buffer management to support non-intrusive frame access.

# 0.10.12

- caching frames

## 0.10.11

- now `startListenFrames` and `capturePreviewFrame` returns `CameraImageData`

## 0.10.10+5

- New methods: `startListenFrames`, `stopListenFrames`

## 0.10.10+4

- ✨ Added support for `capturePreviewFrame()` to get a single JPEG-encoded frame from the camera preview.
- Uses YUV image format and fast conversion.
- Useful for lightweight snapshot functionality or preview-based analysis.

- 🧼 Refactored internal camera session setup to allow conditional use of frame stream readers.

- ✅ Compatible with existing preview and image capture functionality.

## 0.10.10+3

- Waits for the creation of the capture session when initializing the camera to avoid thread race conditions.

## 0.10.10+2

- Don't set the FPS range unless video recording. It can cause dark image previews on some devices becuse the auto exposure algorithm is more constrained after fixing the min/max FPS range to the same value. This change has the side effect that providing the `fps` parameter will not affect the camera preview when not video recording. And if you need a lower frame rate in your image streaming handler, you can skip frames by checking the time it passed since the last frame.

## 0.10.10+1

- Updates compileSdk 34 to flutter.compileSdkVersion.

## 0.10.10

- Adds API support query for image streaming.

## 0.10.9+17

- Updates annotations lib to 1.9.1.

## 0.10.9+16

- Updates annotations lib to 1.9.0.

## 0.10.9+15

- Converts Dart to native platform calls to Pigeon.

## 0.10.9+14

- Converts native to Dart platform calls to Pigeon.

## 0.10.9+13

- Converts `getAvailableCameras` to Pigeon.

## 0.10.9+12

- Updates Java compatibility version to 11.
- Updates minimum supported SDK version to Flutter 3.24/Dart 3.5.

## 0.10.9+11

- Updates annotations lib to 1.8.2.

## 0.10.9+10

- Updates annotations lib to 1.8.1.

## 0.10.9+9

- Updates lint checks to ignore NewerVersionAvailable.

## 0.10.9+8

- Removes unused code related to `maxVideoDuration`.

## 0.10.9+7

- Updates Android Gradle plugin to 8.5.0.

## 0.10.9+6

- Reverts changes to support Impeller.

## 0.10.9+5

- Updates annotations lib to 1.8.0.

## 0.10.9+4

- [Supports Impeller](https://docs.flutter.dev/release/breaking-changes/android-surface-plugins).

## 0.10.9+3

- Updates minimum supported SDK version to Flutter 3.22/Dart 3.4.
- Removes support for apps using the v1 Android embedding.

## 0.10.9+2

- Updates `README.md` to reflect the fact that the `camera_android_camerax` camera plugin implementation
  is the endorsed Android implementation for `camera: ^0.11.0`.

## 0.10.9+1

- Changes the visibility of a number of fields to `@VisibleForTesting` in order simplify testing.

## 0.10.9

- Adds support to control video FPS and bitrate. See `CameraController.withSettings`.

## 0.10.8+18

- Updates annotations lib to 1.7.1.

## 0.10.8+17

- Updates minimum supported SDK version to Flutter 3.13/Dart 3.1.
- Updates compileSdk version to 34.
- Updates `README.md` to encourage developers to opt into `camera_android_camerax`.

## 0.10.8+16

- Fixes new lint warnings.

## 0.10.8+15

- Updates example app to use non-deprecated video_player method.

## 0.10.8+14

- Fixes `pausePreview` null pointer error. `pausePreview` should not be called
  when camera is closed or not configured.
- Updates minimum supported SDK version to Flutter 3.10/Dart 3.0.

## 0.10.8+13

- Updates annotations lib to 1.7.0.

## 0.10.8+12

- Fixes handling of autofocus state when taking a picture.

## 0.10.8+11

- Downgrades AGP version for compatibility with legacy projects.

## 0.10.8+10

- Sets android.defaults.buildfeatures.buildconfig to true for compatibility with AGP 8.0+.

## 0.10.8+9

- Removes usage of `_ambiguate` method in example.

## 0.10.8+8

- Adds pub topics to package metadata.

## 0.10.8+7

- Fixes video record crash on Android versions lower than 12.
- Updates minimum supported SDK version to Flutter 3.7/Dart 2.19.

## 0.10.8+6

- Migrates `styleFrom` usage in examples off of deprecated `primary` and `onPrimary` parameters.

## 0.10.8+5

- Provides a default exposure point if null.

## 0.10.8+4

- Adjusts SDK checks for better testability.

## 0.10.8+3

- Fixes unawaited_futures violations.
- Removes duplicate line in `MediaRecorderBuilder.java`.
- Adds support for concurrently capturing images and image streaming/recording.

## 0.10.8+2

- Removes obsolete null checks on non-nullable values.

## 0.10.8+1

- Fixes lint errors.
- Updates minimum supported SDK version to Flutter 3.3/Dart 2.18.

## 0.10.8

- Updates gradle, AGP and fixes some lint errors.

## 0.10.7

- Adds support for NV21 as a new streaming format in Android which includes correct handling of
  image padding when present.

## 0.10.6+2

- Fixes compatibility with AGP versions older than 4.2.

## 0.10.6+1

- Adds a namespace for compatibility with AGP 8.0.

## 0.10.6

- Fixes Java warnings.

## 0.10.5

- Allows camera to be switched while video recording.

## 0.10.4+3

- Clarifies explanation of endorsement in README.

## 0.10.4+2

- Aligns Dart and Flutter SDK constraints.
- Updates compileSdkVersion to 33.
- Fixes false positive for CamcorderProfile deprecation warning
  that was already fixed.
- Changes the severity of `javac` warnings so that they are treated as errors and fixes the violations.

## 0.10.4+1

- Updates links for the merge of flutter/plugins into flutter/packages.

## 0.10.4

- Temporarily fixes issue with requested video profiles being null by falling back to deprecated behavior in that case.

## 0.10.3

- Adds back use of Optional type.
- Updates minimum Flutter version to 3.0.

## 0.10.2+3

- Updates code for stricter lint checks.

## 0.10.2+2

- Fixes zoom computation for virtual cameras hiding physical cameras in Android 11+.
- Removes the unused CameraZoom class from the codebase.

## 0.10.2+1

- Updates code for stricter lint checks.

## 0.10.2

- Remove usage of deprecated quiver Optional type.

## 0.10.1

- Implements an option to also stream when recording a video.

## 0.10.0+5

- Fixes `ArrayIndexOutOfBoundsException` when the permission request is interrupted.

## 0.10.0+4

- Upgrades `androidx.annotation` version to 1.5.0.

## 0.10.0+3

- Updates code for `no_leading_underscores_for_local_identifiers` lint.

## 0.10.0+2

- Removes call to `join` on the camera's background `HandlerThread`.
- Updates minimum Flutter version to 2.10.

## 0.10.0+1

- Fixes avoid_redundant_argument_values lint warnings and minor typos.

## 0.10.0

- **Breaking Change** Updates Android camera access permission error codes to be consistent with other platforms. If your app still handles the legacy `cameraPermission` exception, please update it to handle the new permission exception codes that are noted in the README.
- Ignores missing return warnings in preparation for [upcoming analysis changes](https://github.com/flutter/flutter/issues/105750).

## 0.9.8+3

- Skips duplicate calls to stop background thread and removes unnecessary closings of camera capture sessions on Android.

## 0.9.8+2

- Fixes exception in registerWith caused by the switch to an in-package method channel.

## 0.9.8+1

- Ignores deprecation warnings for upcoming styleFrom button API changes.

## 0.9.8

- Switches to internal method channel implementation.

## 0.9.7+1

- Splits from `camera` as a federated implementation.
