// Copyright 2013 The Flutter Authors. All rights reserved.
// Use of this source code is governed by a BSD-style license that can be
// found in the LICENSE file.

package io.flutter.plugins.camera;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.app.Activity;
import android.content.Context;

import java.io.FileOutputStream;
import java.io.IOException;

import android.graphics.YuvImage;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.media.CamcorderProfile;
import android.media.EncoderProfiles;
import android.media.ImageReader;
import android.media.MediaRecorder;
import android.os.Build.VERSION_CODES;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;

import io.flutter.BuildConfig;
import io.flutter.embedding.engine.systemchannels.PlatformChannel;
import io.flutter.plugins.camera.media.ImageStreamReaderUtils;
import io.flutter.plugins.camera.media.DirectFrameBus;
import io.flutter.plugins.camera.media.LastFrameStore;
import io.flutter.plugins.camera.media.FastYuv;

import io.flutter.plugin.common.BasicMessageChannel;
import io.flutter.plugin.common.EventChannel;
import io.flutter.plugins.camera.features.CameraFeature;
import io.flutter.plugins.camera.features.CameraFeatureFactory;
import io.flutter.plugins.camera.features.CameraFeatures;
import io.flutter.plugins.camera.features.Point;
import io.flutter.plugins.camera.features.autofocus.AutoFocusFeature;
import io.flutter.plugins.camera.features.autofocus.FocusMode;
import io.flutter.plugins.camera.features.exposurelock.ExposureLockFeature;
import io.flutter.plugins.camera.features.exposurelock.ExposureMode;
import io.flutter.plugins.camera.features.exposureoffset.ExposureOffsetFeature;
import io.flutter.plugins.camera.features.exposurepoint.ExposurePointFeature;
import io.flutter.plugins.camera.features.flash.FlashFeature;
import io.flutter.plugins.camera.features.flash.FlashMode;
import io.flutter.plugins.camera.features.focuspoint.FocusPointFeature;
import io.flutter.plugins.camera.features.fpsrange.FpsRangeFeature;
import io.flutter.plugins.camera.features.jpegquality.JpegQualityFeature;
import io.flutter.plugins.camera.features.resolution.ResolutionFeature;
import io.flutter.plugins.camera.features.resolution.ResolutionPreset;
import io.flutter.plugins.camera.features.sensororientation.DeviceOrientationManager;
import io.flutter.plugins.camera.features.zoomlevel.ZoomLevelFeature;
import io.flutter.plugins.camera.media.ImageStreamReader;
import io.flutter.plugins.camera.media.MediaRecorderBuilder;
import io.flutter.plugins.camera.types.CameraCaptureProperties;
import io.flutter.plugins.camera.types.CaptureTimeoutsWrapper;
import io.flutter.view.TextureRegistry.SurfaceTextureEntry;

import android.graphics.Rect;
import android.graphics.ImageFormat;

import android.media.Image;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;
import java.util.List;
import java.util.Locale;
import java.nio.ByteBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

@FunctionalInterface
interface ErrorCallback {
    void onError(String errorCode, String errorMessage);
}

class Camera
        implements CameraCaptureCallback.CameraCaptureStateListener,
        ImageReader.OnImageAvailableListener {
    private static final String TAG = "Camera";

    /**
     * Holds all of the camera features/settings and will be used to update the
     * request builder when
     * one changes.
     */
    CameraFeatures cameraFeatures;

    private int imageFormatGroup;

    /**
     * Takes an input/output surface and orients the recording correctly. This is
     * needed because
     * switching cameras while recording causes the wrong orientation.
     */
    @VisibleForTesting
    VideoRenderer videoRenderer;

    /**
     * Whether or not the camera aligns with the initial way the camera was facing
     * if the camera was
     * flipped.
     */
    @VisibleForTesting
    int initialCameraFacing;

    @VisibleForTesting
    final SurfaceTextureEntry flutterTexture;
    private final VideoCaptureSettings videoCaptureSettings;
    private final Context applicationContext;
    final DartMessenger dartMessenger;
    private CameraProperties cameraProperties;
    private final CameraFeatureFactory cameraFeatureFactory;
    private final Activity activity;
    /**
     * A {@link CameraCaptureSession.CaptureCallback} that handles events related to
     * JPEG capture.
     */
    private final CameraCaptureCallback cameraCaptureCallback;
    /**
     * A {@link Handler} for running tasks in the background.
     */
    Handler backgroundHandler;

    /**
     * An additional thread for running tasks that shouldn't block the UI.
     */
    private HandlerThread backgroundHandlerThread;

    /**
     * A {@link Handler} dedicated for IO-bound tasks (e.g., JPEG write), to avoid
     * blocking camera callbacks.
     */
    Handler ioHandler;

    /**
     * A dedicated thread for IO-bound tasks.
     */
    private HandlerThread ioHandlerThread;

    CameraDeviceWrapper cameraDevice;
    CameraCaptureSession captureSession;
    @VisibleForTesting
    ImageReader pictureImageReader;
    ImageStreamReader imageStreamReader;
    ImageReader frameStreamReader;

    /**
     * Direct-buffer bus for the frames stream: NV21 lands in a direct
     * ByteBuffer and the buffer itself is sent over a BinaryCodec
     * channel — one engine memcpy per frame, no C/FFI.
     */
    private final DirectFrameBus directFrameBus = new DirectFrameBus();

    /** Slot base addresses handed to Dart for FFI reads (hybrid path). */
    public java.util.List<Long> getFrameBusSlotAddresses() {
        java.util.List<Long> out = new ArrayList<>(DirectFrameBus.CAPACITY);
        for (int i = 0; i < DirectFrameBus.CAPACITY; i++) {
            out.add(directFrameBus.slotAddress(i));
        }
        return out;
    }

    /**
     * Registers a Dart NativeCallable pointer posted with each commit
     * (hybrid path). 0 clears; falls back to the BinaryCodec channel.
     */
    public void setFramePostCallback(long address) {
        if (address != 0L && io.flutter.plugins.camera.media.FrameBusJni.isLibraryLoaded) {
            lastFrameStore.setNativeFramePoster((seq, slot) -> {
                if (pendingFrameCallbacks.incrementAndGet() > MAX_PENDING_FRAME_CALLBACKS) {
                    pendingFrameCallbacks.decrementAndGet();
                    return; // Dart side is behind; drop this frame.
                }
                io.flutter.plugins.camera.media.FrameBusJni.nativePostFrame(address, seq, slot);
            });
        } else {
            lastFrameStore.clearNativeFramePoster();
        }
    }
    final ImageStreamReaderUtils imageStreamReaderUtils = new ImageStreamReaderUtils();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final LastFrameStore lastFrameStore = new LastFrameStore();

    /**
     * Executor used for {@link SessionConfiguration} callbacks. Cached so session
     * rebuilds don't leak a thread per creation; shut down in {@link #close()}.
     */
    private final ExecutorService sessionCallbackExecutor = Executors.newSingleThreadExecutor();

    private final Object jpegScratchLock = new Object();
    @Nullable
    private byte[] scratchNv21;
    @Nullable
    private byte[] scratchNv21Rot;

    private static int nv21Size(int w, int h) {
        return (w * h * 3) / 2;
    }

    private byte[] ensureNv21Scratch(@Nullable byte[] cur, int need) {
        if (cur == null || cur.length < need) return new byte[need];
        return cur;
    }

    /**
     * {@link CaptureRequest.Builder} for the camera preview
     */
    CaptureRequest.Builder previewRequestBuilder;

    @VisibleForTesting
    MediaRecorder mediaRecorder;
    /**
     * True when recording video.
     */
    boolean recordingVideo;
    /**
     * True when the preview is paused.
     */
    @VisibleForTesting
    boolean pausedPreview;

    /** File used for still image capture (takePicture). */
    private File captureFile;

    /** Software ZSL: gates speculative JPEG encoding in lastFrameStore and
     * the takePicture fast path below. Preview-resolution output, no AF/AE
     * precapture, no EXIF — the defining trade of the software backend. */
    private volatile boolean zslSoftwareEnabled;

    /**
     * File used for video recording. Kept separate from {@link #captureFile} so that calling
     * takePicture() during an active recording does not overwrite the video path returned by
     * stopVideoRecording().
     */
    private File videoCaptureFile;

    /**
     * Holds the current capture timeouts
     */
    private CaptureTimeoutsWrapper captureTimeouts;
    /**
     * Holds the last known capture properties
     */
    private CameraCaptureProperties captureProps;

    Messages.Result<String> flutterResult;

    /**
     * A CameraDeviceWrapper implementation that forwards calls to a CameraDevice.
     */
    private class DefaultCameraDeviceWrapper implements CameraDeviceWrapper {
        private final CameraDevice cameraDevice;

        DefaultCameraDeviceWrapper(CameraDevice cameraDevice) {
            this.cameraDevice = cameraDevice;
        }

        @NonNull
        @Override
        public CaptureRequest.Builder createCaptureRequest(int templateType)
                throws CameraAccessException {
            return cameraDevice.createCaptureRequest(templateType);
        }

        @TargetApi(VERSION_CODES.P)
        @Override
        public void createCaptureSession(SessionConfiguration config) throws CameraAccessException {
            cameraDevice.createCaptureSession(config);
        }

        @SuppressWarnings("deprecation")
        @Override
        public void createCaptureSession(
                @NonNull List<Surface> outputs,
                @NonNull CameraCaptureSession.StateCallback callback,
                @Nullable Handler handler)
                throws CameraAccessException {
            cameraDevice.createCaptureSession(outputs, callback, backgroundHandler);
        }

        @Override
        public void close() {
            cameraDevice.close();
        }
    }

    public static class VideoCaptureSettings {
        @NonNull
        public final ResolutionPreset resolutionPreset;
        public final boolean enableAudio;
        @Nullable
        public final Integer frameFps;
        @Nullable
        public final Integer fps;
        @Nullable
        public final Integer videoBitrate;
        @Nullable
        public final Integer audioBitrate;

        public VideoCaptureSettings(
                @NonNull ResolutionPreset resolutionPreset,
                boolean enableAudio,
                @Nullable Integer fps,
                @Nullable Integer frameFps,
                @Nullable Integer videoBitrate,
                @Nullable Integer audioBitrate) {
            this.resolutionPreset = resolutionPreset;
            this.enableAudio = enableAudio;
            this.frameFps = frameFps;
            this.fps = fps;
            this.videoBitrate = videoBitrate;
            this.audioBitrate = audioBitrate;
        }

        public VideoCaptureSettings(@NonNull ResolutionPreset resolutionPreset, boolean enableAudio) {
            this(resolutionPreset, enableAudio, null, null, null, null);
        }
    }

    public Camera(
            final Activity activity,
            final SurfaceTextureEntry flutterTexture,
            final CameraFeatureFactory cameraFeatureFactory,
            final DartMessenger dartMessenger,
            final CameraProperties cameraProperties,
            final VideoCaptureSettings videoCaptureSettings) {

        if (activity == null) {
            throw new IllegalStateException("No activity available!");
        }
        this.activity = activity;
        this.flutterTexture = flutterTexture;
        this.dartMessenger = dartMessenger;
        this.applicationContext = activity.getApplicationContext();
        this.cameraProperties = cameraProperties;
        this.cameraFeatureFactory = cameraFeatureFactory;
        this.videoCaptureSettings = videoCaptureSettings;
        this.cameraFeatures = CameraFeatures.init(
                cameraFeatureFactory,
                cameraProperties,
                activity,
                dartMessenger,
                videoCaptureSettings.resolutionPreset);

        // Create capture callback.
        captureTimeouts = new CaptureTimeoutsWrapper(3000, 3000);
        captureProps = new CameraCaptureProperties();
        cameraCaptureCallback = CameraCaptureCallback.create(this, captureTimeouts, captureProps);

        startBackgroundThread();
    }

    @Override
    public void onConverged() {
        takePictureAfterPrecapture();
    }

    @Override
    public void onPrecapture() {
        runPrecaptureSequence();
    }

    /**
     * Updates the builder settings with all of the available features.
     *
     * @param requestBuilder request builder to update.
     */
    void updateBuilderSettings(CaptureRequest.Builder requestBuilder) {
        for (CameraFeature<?> feature : cameraFeatures.getAllFeatures()) {
            if (BuildConfig.DEBUG) {
                Log.d(TAG, "Updating builder with feature: " + feature.getDebugName());
            }
            feature.updateBuilder(requestBuilder);
        }
    }

    private void prepareMediaRecorder(String outputFilePath) throws IOException {
        Log.i(TAG, "prepareMediaRecorder");

        if (mediaRecorder != null) {
            mediaRecorder.release();
        }
        closeRenderer();

        final PlatformChannel.DeviceOrientation lockedOrientation = cameraFeatures.getSensorOrientation()
                .getLockedCaptureOrientation();

        MediaRecorderBuilder mediaRecorderBuilder;

        // TODO(camsim99): Revert changes that allow legacy code to be used when
        // recordingProfile is null
        // once this has largely been fixed on the Android side.
        // https://github.com/flutter/flutter/issues/119668
        if (SdkCapabilityChecker.supportsEncoderProfiles() && getRecordingProfile() != null) {
            mediaRecorderBuilder = new MediaRecorderBuilder(
                    getRecordingProfile(),
                    new MediaRecorderBuilder.RecordingParameters(
                            outputFilePath,
                            videoCaptureSettings.fps,
                            videoCaptureSettings.videoBitrate,
                            videoCaptureSettings.audioBitrate));
        } else {
            mediaRecorderBuilder = new MediaRecorderBuilder(
                    getRecordingProfileLegacy(),
                    new MediaRecorderBuilder.RecordingParameters(
                            outputFilePath,
                            videoCaptureSettings.fps,
                            videoCaptureSettings.videoBitrate,
                            videoCaptureSettings.audioBitrate));
        }

        mediaRecorder = mediaRecorderBuilder
                .setEnableAudio(videoCaptureSettings.enableAudio)
                .setMediaOrientation(
                        lockedOrientation == null
                                ? getDeviceOrientationManager().getVideoOrientation()
                                : getDeviceOrientationManager().getVideoOrientation(lockedOrientation))
                .build();
    }

    /**
     * Updates the FpsRange camera features with the appropriate FPS range. It sets
     * the minimum and
     * maximum fps range to the same value, as that's what is recommended for video
     * recording.
     */
    private void setFpsCameraFeatureForRecording(CameraProperties cameraProperties) {
        Integer recordingFps = null;

        if (videoCaptureSettings.fps != null && videoCaptureSettings.fps.intValue() > 0) {
            recordingFps = videoCaptureSettings.fps;
        } else {

            if (SdkCapabilityChecker.supportsEncoderProfiles()) {
                EncoderProfiles encoderProfiles = getRecordingProfile();
                if (encoderProfiles != null && encoderProfiles.getVideoProfiles().size() > 0) {
                    recordingFps = encoderProfiles.getVideoProfiles().get(0).getFrameRate();
                }
            } else {
                CamcorderProfile camcorderProfile = getRecordingProfileLegacy();
                recordingFps = null != camcorderProfile ? camcorderProfile.videoFrameRate : null;
            }
        }

        if (recordingFps != null && recordingFps.intValue() > 0) {

            final FpsRangeFeature fpsRange = new FpsRangeFeature(cameraProperties);
            fpsRange.setValue(new Range<Integer>(recordingFps, recordingFps));
            this.cameraFeatures.setFpsRange(fpsRange);
        }
    }

    @SuppressLint({"MissingPermission", "VisibleForTests"})
    public void open(Integer imageFormatGroup) throws CameraAccessException {
        this.imageFormatGroup = imageFormatGroup;
        final ResolutionFeature resolutionFeature = cameraFeatures.getResolution();

        if (!resolutionFeature.checkIsSupported()) {
            // Tell the user that the camera they are trying to open is not supported,
            // as its {@link android.media.CamcorderProfile} cannot be fetched due to the
            // name
            // not being a valid parsable integer.
            dartMessenger.sendCameraErrorEvent(
                    "Camera with name \""
                            + cameraProperties.getCameraName()
                            + "\" is not supported by this plugin.");
            return;
        }

        // Always capture using JPEG format.
        pictureImageReader = ImageReader.newInstance(
                resolutionFeature.getCaptureSize().getWidth(),
                resolutionFeature.getCaptureSize().getHeight(),
                ImageFormat.JPEG,
                1);

        imageStreamReader = new ImageStreamReader(
                resolutionFeature.getPreviewSize().getWidth(),
                resolutionFeature.getPreviewSize().getHeight(),
                this.imageFormatGroup,
                1);
        frameStreamReader = ImageReader.newInstance(
                resolutionFeature.getPreviewSize().getWidth(),
                resolutionFeature.getPreviewSize().getHeight(),
                ImageFormat.YUV_420_888,
                4);

        lastFrameStore.setFrameFps(videoCaptureSettings.frameFps);
        if (frameStreamReader != null) {
            frameStreamReader.setOnImageAvailableListener(reader -> {
            Image image = null;
            try {
                image = reader.acquireLatestImage();
                if (image == null)
                    return;

                // Drop early when throttled so we don't flood the IO queue
                // with images that accept() would discard anyway.
                if (!lastFrameStore.isFrameDue()) {
                    image.close();
                    image = null;
                    return;
                }

                // Do the conversion/copy on the IO thread so the camera
                // callback thread isn't blocked by multi-megapixel work.
                final Image img = image;
                (ioHandler != null ? ioHandler : backgroundHandler)
                        .post(() -> lastFrameStore.accept(img));
                image = null; // accept() owns and always closes the image now
            } catch (Exception e) {
                if (image != null) {
                    try {
                        image.close();
                    } catch (Exception ignore) {
                    }
                }
                Log.e(TAG, "onImageAvailable", e);
            }
            }, backgroundHandler);
        }

        // Open the camera.
        CameraManager cameraManager = CameraUtils.getCameraManager(activity);
        cameraManager.openCamera(
                cameraProperties.getCameraName(),
                new CameraDevice.StateCallback() {
                    @Override
                    public void onOpened(@NonNull CameraDevice device) {
                        cameraDevice = new DefaultCameraDeviceWrapper(device);
                        try {
                            // only send initialization if we werent already recording and switching cameras
                            Runnable onSuccess = recordingVideo
                                    ? null
                                    : () -> dartMessenger.sendCameraInitializedEvent(
                                            resolutionFeature.getPreviewSize().getWidth(),
                                            resolutionFeature.getPreviewSize().getHeight(),
                                            cameraFeatures.getExposureLock().getValue(),
                                            cameraFeatures.getAutoFocus().getValue(),
                                            cameraFeatures.getExposurePoint().checkIsSupported(),
                                            cameraFeatures.getFocusPoint().checkIsSupported());
                            startPreview(onSuccess);
                        } catch (Exception e) {
                            String message = (e.getMessage() == null)
                                    ? (e.getClass().getName() + " occurred while opening camera.")
                                    : e.getMessage();
                            if (BuildConfig.DEBUG) {
                                Log.i(TAG, "open | onOpened error: " + message);
                            }
                            dartMessenger.sendCameraErrorEvent(message);
                            close();
                        }
                    }

                    @Override
                    public void onClosed(@NonNull CameraDevice camera) {
                        Log.i(TAG, "open | onClosed");

                        // Prevents calls to methods that would otherwise result in
                        // IllegalStateException
                        // exceptions.
                        cameraDevice = null;
                        closeCaptureSession();
                        dartMessenger.sendCameraClosingEvent();
                    }

                    @Override
                    public void onDisconnected(@NonNull CameraDevice cameraDevice) {
                        Log.i(TAG, "open | onDisconnected");

                        close();
                        dartMessenger.sendCameraErrorEvent("The camera was disconnected.");
                    }

                    @Override
                    public void onError(@NonNull CameraDevice cameraDevice, int errorCode) {
                        Log.i(TAG, "open | onError");

                        close();
                        String errorDescription;
                        switch (errorCode) {
                            case ERROR_CAMERA_IN_USE:
                                errorDescription = "The camera device is in use already.";
                                break;
                            case ERROR_MAX_CAMERAS_IN_USE:
                                errorDescription = "Max cameras in use";
                                break;
                            case ERROR_CAMERA_DISABLED:
                                errorDescription = "The camera device could not be opened due to a device policy.";
                                break;
                            case ERROR_CAMERA_DEVICE:
                                errorDescription = "The camera device has encountered a fatal error";
                                break;
                            case ERROR_CAMERA_SERVICE:
                                errorDescription = "The camera service has encountered a fatal error.";
                                break;
                            default:
                                errorDescription = "Unknown camera error";
                        }
                        dartMessenger.sendCameraErrorEvent(errorDescription);
                    }
                },
                backgroundHandler);
    }

    @VisibleForTesting
    void createCaptureSession(int templateType, Surface... surfaces) throws CameraAccessException {
        createCaptureSession(templateType, null, surfaces);
    }

    private void createCaptureSession(
            int templateType, Runnable onSuccessCallback, Surface... surfaces)
            throws CameraAccessException {
        // Close any existing capture session.
        captureSession = null;

        // Create a new capture builder.
        previewRequestBuilder = cameraDevice.createCaptureRequest(templateType);

        // Build Flutter surface to render to.
        ResolutionFeature resolutionFeature = cameraFeatures.getResolution();
        SurfaceTexture surfaceTexture = flutterTexture.surfaceTexture();
        surfaceTexture.setDefaultBufferSize(
                resolutionFeature.getPreviewSize().getWidth(),
                resolutionFeature.getPreviewSize().getHeight());
        Surface flutterSurface = new Surface(surfaceTexture);
        previewRequestBuilder.addTarget(flutterSurface);

        List<Surface> remainingSurfaces = new ArrayList<>(Arrays.asList(surfaces));

        if (frameStreamReader != null) {
            // startCapture() already passes this surface; only add it explicitly
            // when it wasn't provided, so it's never targeted twice.
            if (!remainingSurfaces.contains(frameStreamReader.getSurface())) {
                previewRequestBuilder.addTarget(frameStreamReader.getSurface());
                remainingSurfaces.add(frameStreamReader.getSurface());
            }
        }

        if (templateType != CameraDevice.TEMPLATE_PREVIEW) {
            // If it is not preview mode, add all surfaces as targets
            // except the surface used for still capture as this should
            // not be part of a repeating request.
            Surface pictureImageReaderSurface = pictureImageReader.getSurface();
            for (Surface surface : remainingSurfaces) {
                if (surface == pictureImageReaderSurface) {
                    continue;
                }
                previewRequestBuilder.addTarget(surface);
            }
        }

        // Update camera regions.
        Size cameraBoundaries = CameraRegionUtils.getCameraBoundaries(cameraProperties, previewRequestBuilder);
        cameraFeatures.getExposurePoint().setCameraBoundaries(cameraBoundaries);
        cameraFeatures.getFocusPoint().setCameraBoundaries(cameraBoundaries);

        // Prepare the callback.
        CameraCaptureSession.StateCallback callback = new CameraCaptureSession.StateCallback() {
            boolean captureSessionClosed = false;
            boolean retriedWithoutUseCases = false;
            @Override
            public void onConfigured(@NonNull CameraCaptureSession session) {
                Log.i(TAG, "CameraCaptureSession onConfigured");
                // Camera was already closed.
                if (cameraDevice == null || captureSessionClosed) {
                    dartMessenger.sendCameraErrorEvent("The camera was closed during configuration.");
                    return;
                }
                captureSession = session;

                Log.i(TAG, "Updating builder settings");
                updateBuilderSettings(previewRequestBuilder);

                previewRequestBuilder.set(CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                previewRequestBuilder.set(CaptureRequest.NOISE_REDUCTION_MODE,
                        CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY);
                previewRequestBuilder.set(CaptureRequest.EDGE_MODE,
                        CaptureRequest.EDGE_MODE_HIGH_QUALITY);
                previewRequestBuilder.set(CaptureRequest.TONEMAP_MODE,
                        CaptureRequest.TONEMAP_MODE_HIGH_QUALITY);
                previewRequestBuilder.set(CaptureRequest.HOT_PIXEL_MODE,
                        CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY);
                previewRequestBuilder.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE,
                        CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY);
                previewRequestBuilder.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                        CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_AUTO);

                refreshPreviewCaptureSession(
                        onSuccessCallback, (code, message) -> dartMessenger.sendCameraErrorEvent(message));
            }

            @Override
            public void onConfigureFailed(@NonNull CameraCaptureSession cameraCaptureSession) {
                Log.i(TAG, "CameraCaptureSession onConfigureFailed");
                if (retriedWithoutUseCases || !SdkCapabilityChecker.supportsSessionConfiguration()) {
                    dartMessenger.sendCameraErrorEvent("Failed to configure camera session.");
                    return;
                }

                try {
                    retriedWithoutUseCases = true;

                    List<OutputConfiguration> fallback = new ArrayList<>();
                    fallback.add(new OutputConfiguration(flutterSurface));
                    for (Surface s : remainingSurfaces) {
                        fallback.add(new OutputConfiguration(s));
                    }
                    createCaptureSessionWithSessionConfig(fallback, this);
                } catch (CameraAccessException e) {
                    dartMessenger.sendCameraErrorEvent("Failed to reconfigure session: " + e.getMessage());
                }
            }

            @Override
            public void onClosed(@NonNull CameraCaptureSession session) {
                Log.i(TAG, "CameraCaptureSession onClosed");
                captureSessionClosed = true;
            }
        };

        // Start the session.
        if (SdkCapabilityChecker.supportsSessionConfiguration()) {
            List<OutputConfiguration> configs = new ArrayList<>();
            OutputConfiguration prevCfg = new OutputConfiguration(flutterSurface);
            configs.add(prevCfg);
            for (Surface s : remainingSurfaces) {
                configs.add(new OutputConfiguration(s));
            }
            createCaptureSessionWithSessionConfig(configs, callback);
        } else {
            // Legacy path without SessionConfiguration
            List<Surface> surfaceList = new ArrayList<>();
            surfaceList.add(flutterSurface);
            surfaceList.addAll(remainingSurfaces);
            createCaptureSession(surfaceList, callback);
        }
    }

    @TargetApi(VERSION_CODES.P)
    private void createCaptureSessionWithSessionConfig(
            List<OutputConfiguration> outputConfigs, CameraCaptureSession.StateCallback callback)
            throws CameraAccessException {
        cameraDevice.createCaptureSession(
                new SessionConfiguration(
                        SessionConfiguration.SESSION_REGULAR,
                        outputConfigs,
                        sessionCallbackExecutor,
                        callback));
    }

    @SuppressWarnings("deprecation")
    private void createCaptureSession(
            List<Surface> surfaces, CameraCaptureSession.StateCallback callback)
            throws CameraAccessException {
        cameraDevice.createCaptureSession(surfaces, callback, backgroundHandler);
    }

    // Send a repeating request to refresh capture session.
    void refreshPreviewCaptureSession(
            @Nullable Runnable onSuccessCallback, @NonNull ErrorCallback onErrorCallback) {
        Log.i(TAG, "refreshPreviewCaptureSession");

        if (captureSession == null) {
            Log.i(
                    TAG,
                    "refreshPreviewCaptureSession: captureSession not yet initialized, "
                            + "skipping preview capture session refresh.");
            return;
        }

        try {
            if (!pausedPreview) {
                captureSession.setRepeatingRequest(
                        previewRequestBuilder.build(), cameraCaptureCallback, backgroundHandler);
            }

            if (onSuccessCallback != null) {
                onSuccessCallback.run();
            }

        } catch (IllegalStateException e) {
            onErrorCallback.onError("cameraAccess", "Camera is closed: " + e.getMessage());
        } catch (CameraAccessException e) {
            onErrorCallback.onError("cameraAccess", e.getMessage());
        }
    }

    private void startCapture(boolean record, boolean stream) throws CameraAccessException {
        List<Surface> surfaces = new ArrayList<>();
        Runnable successCallback = null;
        if (record) {
            surfaces.add(mediaRecorder.getSurface());
            successCallback = () -> mediaRecorder.start();
        }
        if (stream && imageStreamReader != null) {
            surfaces.add(imageStreamReader.getSurface());
        }

        // Add pictureImageReader surface to allow for still capture
        // during recording/image streaming.
        surfaces.add(pictureImageReader.getSurface());
        if (frameStreamReader != null) {
            surfaces.add(frameStreamReader.getSurface());
        }

        createCaptureSession(
                CameraDevice.TEMPLATE_RECORD, successCallback, surfaces.toArray(new Surface[0]));
    }

    public void takePicture(@NonNull final Messages.Result<String> result) {
        // Only take one picture at a time.
        if (cameraCaptureCallback.getCameraState() != CameraState.STATE_PREVIEW) {
            result.error(
                    new Messages.FlutterError(
                            "captureAlreadyActive", "Picture is currently already being captured", null));
            return;
        }

        flutterResult = result;

        // Create temporary file.
        final File outputDir = applicationContext.getCacheDir();
        try {
            captureFile = File.createTempFile("CAP", ".jpg", outputDir);
            captureTimeouts.reset();
        } catch (IOException | SecurityException e) {
            dartMessenger.error(flutterResult, "cannotCreateFile", e.getMessage(), null);
            return;
        }

        // Software ZSL: serve the freshest speculated JPEG immediately.
        // Falls through to the normal still pipeline on any miss.
        if (tryZslShot()) return;

        proceedWithStillCapture();
    }

    /** The normal takePicture pipeline once captureFile exists — image
     * reader listener, then AF/precapture. */
    private void proceedWithStillCapture() {
        // Listen for picture being taken.
        pictureImageReader.setOnImageAvailableListener(this, backgroundHandler);

        final AutoFocusFeature autoFocusFeature = cameraFeatures.getAutoFocus();
        final boolean isAutoFocusSupported = autoFocusFeature.checkIsSupported();
        if (isAutoFocusSupported && autoFocusFeature.getValue() == FocusMode.auto) {
            runPictureAutoFocus();
        } else {
            runPrecaptureSequence();
        }
    }

    /** The rotation takePictureAfterPrecapture would stamp via
     * JPEG_ORIENTATION — preview frames get it as pixel rotation. */
    private int currentPhotoOrientation() {
        final PlatformChannel.DeviceOrientation lockedOrientation =
                cameraFeatures.getSensorOrientation().getLockedCaptureOrientation();
        return lockedOrientation == null
                ? getDeviceOrientationManager().getPhotoOrientation()
                : getDeviceOrientationManager().getPhotoOrientation(lockedOrientation);
    }

    /** The JPEG_QUALITY takePicture would use — the feature only exists
     * once setJpegImageQuality ran; unset means the encoder default
     * (90, matching capturePreviewFrameJpeg's default). */
    private int currentJpegQuality() {
        final JpegQualityFeature f = cameraFeatures.getJpegQuality();
        return f == null ? 90 : f.getValue();
    }

    /** Software ZSL fast path: the freshest buffered frame is already
     * encoded as a JPEG on the IO thread — the shot is a file write.
     * Skipped entirely when ZSL is off, flash may fire (precapture is
     * needed for the flash sequence), or no frame is buffered. A spec
     * miss falls back to the still-capture pipeline. */
    private boolean tryZslShot() {
        if (!zslSoftwareEnabled) return false;
        final FlashMode flash = cameraFeatures.getFlash().getValue();
        final boolean hasFrame = lastFrameStore.hasFrame();
        if (flash != FlashMode.off || !hasFrame) {
            Log.i(TAG, "zsl shot skipped: flash=" + flash + " hasFrame=" + hasFrame
                    + " — flash needs the precapture sequence");
            return false;
        }
        final File file = captureFile;
        final int rot = currentPhotoOrientation();
        final int q = currentJpegQuality();
        (ioHandler != null ? ioHandler : backgroundHandler).post(() -> {
            try {
                lastFrameStore.writeJpeg(file.getAbsolutePath(), rot, q);
                mainHandler.post(() -> flutterResult.success(file.getAbsolutePath()));
            } catch (IOException e) {
                Log.i(TAG, "zsl shot missed, falling back to still capture");
                mainHandler.post(this::proceedWithStillCapture);
            }
        });
        return true;
    }

    /** Software ZSL is supported whenever the preview frame reader is
     * alive — the speculator encodes its accepted frames. Hardware ZSL
     * (HAL/reprocessing) is unsupported on this camera2 plugin. */
    boolean isZeroShutterLagSupported(boolean software) {
        return software && frameStreamReader != null;
    }

    void setZeroShutterLagEnabled(boolean enabled, boolean software) {
        if (!software) {
            if (enabled) {
                Log.i(TAG, "hardware ZSL unsupported on camera2 plugin — ignoring");
            }
            zslSoftwareEnabled = false;
            lastFrameStore.setZslEnabled(false);
            return;
        }
        zslSoftwareEnabled = enabled;
        if (enabled) {
            lastFrameStore.setSpecParams(
                    this::currentPhotoOrientation, this::currentJpegQuality);
        }
        lastFrameStore.setZslEnabled(enabled);
    }

    @SuppressWarnings("unchecked")
    private byte[] convertYUV420ToNV21FromMap(Map<String, Object> imageData) {
        final int width = ((Number) imageData.get("width")).intValue();
        final int height = ((Number) imageData.get("height")).intValue();
        final int need = nv21Size(width, height);

        final List<Map<String, Object>> planes = (List<Map<String, Object>>) imageData.get("planes");

        // If NV21 already arrived as a single plane, just copy into our reusable buffer
        if (planes.size() == 1) {
            byte[] src = (byte[]) planes.get(0).get("bytes");
            synchronized (jpegScratchLock) {
                scratchNv21 = ensureNv21Scratch(scratchNv21, need);
                System.arraycopy(src, 0, scratchNv21, 0, Math.min(src.length, need));
                return scratchNv21;
            }
        }

        if (planes.size() != 3 && planes.size() != 2) {
            throw new IllegalArgumentException("Invalid YUV420 plane count: " + planes.size());
        }

        // --- Y plane ---
        final byte[] yPlane = (byte[]) planes.get(0).get("bytes");
        final int yRowStride = ((Number) planes.get(0).get("bytesPerRow")).intValue();

        // --- U/V planes ---
        final byte[] uPlane = (byte[]) planes.get(1).get("bytes");
        final int uRowStride = ((Number) planes.get(1).get("bytesPerRow")).intValue();
        final int uPixelStride = ((Number) planes.get(1).get("bytesPerPixel")).intValue();

        final byte[] vPlane;
        final int vRowStride;
        final int vPixelStride;

        final boolean threePlanes = planes.size() == 3;
        if (threePlanes) {
            vPlane = (byte[]) planes.get(2).get("bytes");
            vRowStride = ((Number) planes.get(2).get("bytesPerRow")).intValue();
            vPixelStride = ((Number) planes.get(2).get("bytesPerPixel")).intValue();
        } else {
            // Bi-planar case (NV12-like): UV interleaved inside U plane
            vPlane = null;
            vRowStride = 0;
            vPixelStride = 0;
        }

        synchronized (jpegScratchLock) {
            scratchNv21 = ensureNv21Scratch(scratchNv21, need);
            final byte[] dst = scratchNv21;

            // Copy Y (assumes the Y plane buffer is tightly packed by rowStride across height rows)
            for (int row = 0; row < height; row++) {
                System.arraycopy(yPlane, row * yRowStride, dst, row * width, width);
            }

            // Copy interleaved VU (NV21 layout)
            final int uvHeight = height / 2;
            final int uvWidth = width / 2;
            int d = width * height; // start of UV area in NV21

            for (int row = 0; row < uvHeight; row++) {
                final int urow = row * uRowStride;
                final int vrow = row * vRowStride;
                for (int col = 0; col < uvWidth; col++) {
                    final int uIndex = urow + col * uPixelStride;
                    if (threePlanes) {
                        final int vIndex = vrow + col * vPixelStride;
                        dst[d++] = vPlane[vIndex]; // V
                        dst[d++] = uPlane[uIndex]; // U
                    } else {
                        // NV12 case: U,V,U,V,... inside uPlane
                        dst[d++] = uPlane[uIndex + 1]; // V
                        dst[d++] = uPlane[uIndex];     // U
                    }
                }
            }
            return dst;
        }
    }


    public void capturePreviewFrame(@NonNull Messages.Result<Map<String, Object>> result) {
        (ioHandler != null ? ioHandler : backgroundHandler).post(() -> {
            try {
                Map<String, Object> map = lastFrameStore.getPreviewFrameMap(this.captureProps, true);
                if (map == null) {
                    mainHandler.post(() -> result.error(
                            new Messages.FlutterError("no_frame", "No frame available", null)));
                } else {
                    mainHandler.post(() -> result.success(map));
                }
            } catch (Throwable e) {
                mainHandler.post(() -> result.error(new Messages.FlutterError(
                        "capture_failed",
                        e.getMessage() != null ? e.getMessage() : "error",
                        null)));
            }
        });
    }

    public void capturePreviewFrameJpeg(@NonNull String outputPath, int rotationDegrees, int quality,
            @NonNull Messages.Result<String> result) {
        (ioHandler != null ? ioHandler : backgroundHandler).post(() -> {
            try {
                if (!lastFrameStore.hasFrame()) {
                    mainHandler.post(
                            () -> result.error(new Messages.FlutterError("no_frame", "No frame available", null)));
                    return;
                }
                lastFrameStore.writeJpeg(outputPath, rotationDegrees, quality);
                mainHandler.post(() -> result.success(outputPath));
            } catch (IOException e) {
                mainHandler.post(() -> result.error(new Messages.FlutterError("save_failed", e.getMessage(), null)));
            }
        });
    }

    public void saveAsJpeg(
            Map<String, Object> imageData,
            String outputPath,
            int rotationDegrees,
            int quality,
            Messages.Result<String> result
    ) {
        (ioHandler != null ? ioHandler : backgroundHandler).post(() -> {
            try {
                final int width = ((Number) imageData.get("width")).intValue();
                final int height = ((Number) imageData.get("height")).intValue();

                final byte[] srcNv21 = convertYUV420ToNV21FromMap(imageData);

                // No rotation → compress straight to JPEG
                if ((rotationDegrees % 360) == 0) {
                    writeJpegFromNv21(srcNv21, width, height, outputPath, quality);
                    mainHandler.post(() -> result.success(outputPath));
                    return;
                }

                // For safety, skip rotation for odd dimensions (YUV420 is 2x2 chroma)
                if (((width | height) & 1) != 0) {
                    writeJpegFromNv21(srcNv21, width, height, outputPath, quality);
                    mainHandler.post(() -> result.success(outputPath));
                    return;
                }

                final boolean swap = (rotationDegrees % 180 != 0);
                final int outW = swap ? height : width;
                final int outH = swap ? width : height;
                final int outSize = nv21Size(outW, outH);

                synchronized (jpegScratchLock) {
                    scratchNv21Rot = ensureNv21Scratch(scratchNv21Rot, outSize);
                    // Uses FastYuv to rotate NV21 into the provided destination buffer
                    FastYuv.rotateNv21Into(srcNv21, width, height, rotationDegrees, scratchNv21Rot);
                    writeJpegFromNv21(scratchNv21Rot, outW, outH, outputPath, quality);
                }

                mainHandler.post(() -> result.success(outputPath));
            } catch (Throwable e) {
                Log.e(TAG, "saveAsJpeg failed", e);
                mainHandler.post(() -> result.error(new Messages.FlutterError(
                        "save_failed", e.getMessage() != null ? e.getMessage() : "error", null)));
            }
        });
    }

    

    private void writeJpegFromNv21(byte[] nv21, int width, int height, String outputPath, int quality)
            throws IOException {
        // Clamp quality to [1..100] for safety.
        final int q = Math.max(1, Math.min(100, quality));
        YuvImage yuv = new YuvImage(nv21, ImageFormat.NV21, width, height, null);
        try (FileOutputStream fos = new FileOutputStream(outputPath)) {
            android.graphics.Rect rect = new android.graphics.Rect(0, 0, width, height);
            if (!yuv.compressToJpeg(rect, q, fos)) {
                throw new IOException("compressToJpeg failed");
            }
        }
    }

    /**
     * Frames posted to Dart but not yet acknowledged via
     * {@link #receivedFrameStreamData()}. When the count exceeds
     * {@link #MAX_PENDING_FRAME_CALLBACKS} new frames are dropped instead of
     * piling up on the main looper (each carries a full NV21 copy).
     */
    private static final int MAX_PENDING_FRAME_CALLBACKS = 4;
    private final AtomicInteger pendingFrameCallbacks = new AtomicInteger(0);

    /** Called from Dart once a delivered frame has been consumed. */
    public void receivedFrameStreamData() {
        pendingFrameCallbacks.updateAndGet(v -> v > 0 ? v - 1 : 0);
    }

    /**
     * Starts listening: NV21 is written directly into a DirectFrameBus
     * slot and the slot (header + payload) is sent over a BinaryCodec
     * message channel — one synchronous engine memcpy per frame.
     */
    public void startListenFrames(@NonNull BasicMessageChannel<ByteBuffer> frameBytesChannel) {
        pendingFrameCallbacks.set(0);
        lastFrameStore.setDirectBus(directFrameBus);

        lastFrameStore.setDirectFrameSink(frame -> {
            if (pendingFrameCallbacks.incrementAndGet() > MAX_PENDING_FRAME_CALLBACKS) {
                pendingFrameCallbacks.decrementAndGet();
                return; // Dart side is behind; drop this frame.
            }
            // Three requirements the engine imposes on channel sends:
            //   1. main thread (dispatchPlatformMessage is @UiThread),
            //   2. a DIRECT ByteBuffer (native reads it via
            //      GetDirectBufferAddress — heap buffers give NULL),
            //   3. buffer.position() == payload length — the engine
            //      copies position() bytes from the buffer base, so a
            //      freshly-written (unflipped) buffer is correct.
            // Snapshot the slot view into a direct buffer on the IO
            // thread (1 memcpy, frees the slot instantly), then the
            // engine's dispatch memcpy is the second copy.
            final java.nio.ByteBuffer copy =
                    java.nio.ByteBuffer.allocateDirect(frame.remaining());
            copy.put(frame); // leaves position() == payload length
            mainHandler.post(() -> {
                try {
                    frameBytesChannel.send(copy);
                } catch (Throwable t) {
                    pendingFrameCallbacks.decrementAndGet();
                }
            });
        });
    }

    public void stopListenFrames() {
        lastFrameStore.clearDirectFrameSink();
        pendingFrameCallbacks.set(0);
    }

    /**
     * Run the precapture sequence for capturing a still image. This method should
     * be called when a
     * response is received in {@link #cameraCaptureCallback} from lockFocus().
     */
    private void runPrecaptureSequence() {
        Log.i(TAG, "runPrecaptureSequence");
        try {
            // First set precapture state to idle or else it can hang in
            // STATE_WAITING_PRECAPTURE_START.
            previewRequestBuilder.set(
                    CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                    CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE);
            captureSession.capture(
                    previewRequestBuilder.build(), cameraCaptureCallback, backgroundHandler);

            // Repeating request to refresh preview session.
            refreshPreviewCaptureSession(
                    null,
                    (code, message) -> dartMessenger.error(flutterResult, "cameraAccess", message, null));

            // Start precapture.
            cameraCaptureCallback.setCameraState(CameraState.STATE_WAITING_PRECAPTURE_START);

            previewRequestBuilder.set(
                    CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                    CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START);

            // Trigger one capture to start AE sequence.
            captureSession.capture(
                    previewRequestBuilder.build(),
                    createTriggerResetCallback(
                            CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                            CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE),
                    backgroundHandler);

        } catch (CameraAccessException e) {
            Log.e(TAG, "runPrecaptureSequence failed", e);
        }
    }

    @VisibleForTesting
    CameraCaptureSession.CaptureCallback createTriggerResetCallback(
            final CaptureRequest.Key<Integer> triggerKey, final int triggerIdleValue) {
        return new CameraCaptureSession.CaptureCallback() {
            @Override
            public void onCaptureCompleted(
                    @NonNull CameraCaptureSession session,
                    @NonNull CaptureRequest request,
                    @NonNull TotalCaptureResult result) {
                previewRequestBuilder.set(triggerKey, triggerIdleValue);
            }

            @Override
            public void onCaptureFailed(
                    @NonNull CameraCaptureSession session,
                    @NonNull CaptureRequest request,
                    @NonNull CaptureFailure failure) {
                previewRequestBuilder.set(triggerKey, triggerIdleValue);
            }
        };
    }

    /**
     * Capture a still picture. This method should be called when a response is
     * received {@link
     * #cameraCaptureCallback} from both lockFocus().
     */
    private void takePictureAfterPrecapture() {
        Log.i(TAG, "captureStillPicture");
        cameraCaptureCallback.setCameraState(CameraState.STATE_CAPTURING);

        if (cameraDevice == null) {
            return;
        }
        // This is the CaptureRequest.Builder that is used to take a picture.
        CaptureRequest.Builder stillBuilder;
        try {
            stillBuilder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
        } catch (CameraAccessException e) {
            dartMessenger.error(flutterResult, "cameraAccess", e.getMessage(), null);
            return;
        }
        stillBuilder.addTarget(pictureImageReader.getSurface());

        // Zoom.
        stillBuilder.set(
                CaptureRequest.SCALER_CROP_REGION,
                previewRequestBuilder.get(CaptureRequest.SCALER_CROP_REGION));

        // Have all features update the builder.
        updateBuilderSettings(stillBuilder);

        // Orientation.
        final PlatformChannel.DeviceOrientation lockedOrientation = cameraFeatures.getSensorOrientation()
                .getLockedCaptureOrientation();
        stillBuilder.set(
                CaptureRequest.JPEG_ORIENTATION,
                lockedOrientation == null
                        ? getDeviceOrientationManager().getPhotoOrientation()
                        : getDeviceOrientationManager().getPhotoOrientation(lockedOrientation));

        CameraCaptureSession.CaptureCallback captureCallback = new CameraCaptureSession.CaptureCallback() {
            @Override
            public void onCaptureCompleted(
                    @NonNull CameraCaptureSession session,
                    @NonNull CaptureRequest request,
                    @NonNull TotalCaptureResult result) {
                unlockAutoFocus();
            }
        };

        try {
            Log.i(TAG, "sending capture request");
            captureSession.capture(stillBuilder.build(), captureCallback, backgroundHandler);
        } catch (CameraAccessException e) {
            dartMessenger.error(flutterResult, "cameraAccess", e.getMessage(), null);
        }
    }

    /**
     * Starts a background thread and its {@link Handler}.
     */
    public void startBackgroundThread() {
        if (backgroundHandlerThread != null) {
            return;
        }

        backgroundHandlerThread = HandlerThreadFactory.create("CameraBackground");
        try {
            backgroundHandlerThread.start();
        } catch (IllegalThreadStateException e) {
            // Ignore exception in case the thread has already started.
        }
        backgroundHandler = HandlerFactory.create(backgroundHandlerThread.getLooper());

        // Start a dedicated IO thread to keep heavy file operations off the camera
        // background handler.
        if (ioHandlerThread == null) {
            ioHandlerThread = HandlerThreadFactory.create("CameraIO");
            try {
                ioHandlerThread.start();
            } catch (IllegalThreadStateException e) {
                // Ignore exception in case the thread has already started.
            }
            ioHandler = HandlerFactory.create(ioHandlerThread.getLooper());
        }
    }

    /**
     * Stops the background thread and its {@link Handler}.
     */
    public void stopBackgroundThread() {
        if (backgroundHandlerThread != null) {
            backgroundHandlerThread.quitSafely();
        }
        backgroundHandlerThread = null;
        backgroundHandler = null;

        if (ioHandlerThread != null) {
            ioHandlerThread.quitSafely();
        }
        ioHandlerThread = null;
        ioHandler = null;
    }

    /**
     * Start capturing a picture, doing autofocus first.
     */
    private void runPictureAutoFocus() {
        Log.i(TAG, "runPictureAutoFocus");

        cameraCaptureCallback.setCameraState(CameraState.STATE_WAITING_FOCUS);
        lockAutoFocus();
    }

    private void lockAutoFocus() {
        Log.i(TAG, "lockAutoFocus");
        if (captureSession == null) {
            Log.i(TAG, "[unlockAutoFocus] captureSession null, returning");
            return;
        }

        // Trigger AF to start.
        previewRequestBuilder.set(
                CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);

        try {
            captureSession.capture(previewRequestBuilder.build(), null, backgroundHandler);
        } catch (CameraAccessException e) {
            String message = (e.getMessage() == null)
                    ? "CameraAccessException occurred while locking autofocus."
                    : e.getMessage();
            dartMessenger.sendCameraErrorEvent(message);
        }
    }

    /**
     * Cancel and reset auto focus state and refresh the preview session.
     */
    void unlockAutoFocus() {
        Log.i(TAG, "unlockAutoFocus");
        if (captureSession == null) {
            Log.i(TAG, "[unlockAutoFocus] captureSession null, returning");
            return;
        }
        try {
            // Cancel existing AF state.
            previewRequestBuilder.set(
                    CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL);
            captureSession.capture(previewRequestBuilder.build(), null, backgroundHandler);

            // Set AF state to idle again.
            previewRequestBuilder.set(
                    CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);

            captureSession.capture(
                    previewRequestBuilder.build(),
                    createTriggerResetCallback(
                            CaptureRequest.CONTROL_AF_TRIGGER,
                            CameraMetadata.CONTROL_AF_TRIGGER_IDLE),
                    backgroundHandler);
        } catch (CameraAccessException e) {
            String message = (e.getMessage() == null)
                    ? "CameraAccessException occurred while unlocking autofocus."
                    : e.getMessage();
            dartMessenger.sendCameraErrorEvent(message);
            return;
        }

        refreshPreviewCaptureSession(
                null,
                (errorCode, errorMessage) -> dartMessenger.error(flutterResult, errorCode, errorMessage, null));
    }

    public void startVideoRecording(
            @Nullable EventChannel imageStreamChannel, @Nullable String videoOutputPath) {
        prepareRecording(videoOutputPath);

        if (imageStreamChannel != null) {
            setStreamHandler(imageStreamChannel);
        }
        initialCameraFacing = cameraProperties.getLensFacing();
        recordingVideo = true;
        try {
            startCapture(true, imageStreamChannel != null);
        } catch (CameraAccessException e) {
            recordingVideo = false;
            videoCaptureFile = null;
            throw new Messages.FlutterError("videoRecordingFailed", e.getMessage(), null);
        }
    }

    private void closeRenderer() {
        if (videoRenderer != null) {
            videoRenderer.close();
            videoRenderer = null;
        }
    }

    public String stopVideoRecording() {
        if (!recordingVideo) {
            return "";
        }
        // Re-create autofocus feature so it's using continuous capture focus mode now.
        cameraFeatures.setAutoFocus(
                cameraFeatureFactory.createAutoFocusFeature(cameraProperties, false));
        // Reset to non recording fps range (the default)
        cameraFeatures.setFpsRange(cameraFeatureFactory.createFpsRangeFeature(cameraProperties));

        recordingVideo = false;
        try {
            closeRenderer();
            captureSession.abortCaptures();
            mediaRecorder.stop();
        } catch (CameraAccessException | IllegalStateException e) {
            // Ignore exceptions and try to continue (changes are camera session already
            // aborted capture).
        }
        mediaRecorder.reset();
        try {
            // Don't wait for start preview
            startPreview(null);
        } catch (CameraAccessException | IllegalStateException | InterruptedException e) {
            throw new Messages.FlutterError("videoRecordingFailed", e.getMessage(), null);
        }
        if (videoCaptureFile == null) {
            throw new Messages.FlutterError(
                    "videoRecordingFailed",
                    "stopVideoRecording was called but videoCaptureFile was null.",
                    null);
        }
        String path = videoCaptureFile.getAbsolutePath();
        videoCaptureFile = null;
        return path;
    }

    public void pauseVideoRecording() {
        if (!recordingVideo) {
            return;
        }

        try {
            mediaRecorder.pause();
        } catch (IllegalStateException e) {
            throw new Messages.FlutterError("videoRecordingFailed", e.getMessage(), null);
        }
    }

    public void resumeVideoRecording() {
        if (!recordingVideo) {
            return;
        }

        try {
            mediaRecorder.resume();
        } catch (IllegalStateException e) {
            throw new Messages.FlutterError("videoRecordingFailed", e.getMessage(), null);
        }
    }

    /**
     * Method handler for setting new flash modes.
     *
     * @param result  Flutter result.
     * @param newMode new mode.
     */
    public void setFlashMode(@NonNull final Messages.VoidResult result, @NonNull FlashMode newMode) {
        // Save the new flash mode setting.
        final FlashFeature flashFeature = cameraFeatures.getFlash();
        flashFeature.setValue(newMode);
        flashFeature.updateBuilder(previewRequestBuilder);

        refreshPreviewCaptureSession(
                result::success,
                (code, message) -> result.error(
                        new Messages.FlutterError(
                                "setFlashModeFailed", "Could not set flash mode.", null)));
    }

    /**
     * Method handler for setting new exposure modes.
     *
     * @param result  Flutter result.
     * @param newMode new mode.
     */
    public void setExposureMode(
            @NonNull final Messages.VoidResult result, @NonNull ExposureMode newMode) {
        final ExposureLockFeature exposureLockFeature = cameraFeatures.getExposureLock();
        exposureLockFeature.setValue(newMode);
        exposureLockFeature.updateBuilder(previewRequestBuilder);

        refreshPreviewCaptureSession(
                result::success,
                (code, message) -> result.error(
                        new Messages.FlutterError(
                                "setExposureModeFailed", "Could not set exposure mode.", null)));
    }

    /**
     * Sets new exposure point from dart.
     *
     * @param result Flutter result.
     * @param point  The exposure point.
     */
    public void setExposurePoint(@NonNull final Messages.VoidResult result, @Nullable Point point) {
        final ExposurePointFeature exposurePointFeature = cameraFeatures.getExposurePoint();
        exposurePointFeature.setValue(point);
        exposurePointFeature.updateBuilder(previewRequestBuilder);

        refreshPreviewCaptureSession(
                result::success,
                (code, message) -> result.error(
                        new Messages.FlutterError(
                                "setExposurePointFailed", "Could not set exposure point.", null)));
    }

    /**
     * Return the max exposure offset value supported by the camera to dart.
     */
    public double getMaxExposureOffset() {
        return cameraFeatures.getExposureOffset().getMaxExposureOffset();
    }

    /**
     * Return the min exposure offset value supported by the camera to dart.
     */
    public double getMinExposureOffset() {
        return cameraFeatures.getExposureOffset().getMinExposureOffset();
    }

    /**
     * Return the exposure offset step size to dart.
     */
    public double getExposureOffsetStepSize() {
        return cameraFeatures.getExposureOffset().getExposureOffsetStepSize();
    }

    /**
     * Sets new focus mode from dart.
     *
     * @param newMode New mode.
     */
    public void setFocusMode(@NonNull FocusMode newMode) {
        final AutoFocusFeature autoFocusFeature = cameraFeatures.getAutoFocus();
        autoFocusFeature.setValue(newMode);
        autoFocusFeature.updateBuilder(previewRequestBuilder);

        /*
         * For focus mode an extra step of actually locking/unlocking the
         * focus has to be done, in order to ensure it goes into the correct state.
         */
        if (!pausedPreview) {
            switch (newMode) {
                case locked:
                    // Perform a single focus trigger.
                    if (captureSession == null) {
                        Log.i(TAG, "[unlockAutoFocus] captureSession null, returning");
                        return;
                    }
                    lockAutoFocus();

                    // Set AF state to idle again.
                    previewRequestBuilder.set(
                            CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE);

                    try {
                        captureSession.setRepeatingRequest(
                                previewRequestBuilder.build(), null, backgroundHandler);
                    } catch (CameraAccessException e) {
                        throw new Messages.FlutterError(
                                "setFocusModeFailed", "Error setting focus mode: " + e.getMessage(), null);
                    }
                    break;
                case auto:
                    // Cancel current AF trigger and set AF to idle again.
                    unlockAutoFocus();
                    break;
            }
        }
    }

    /**
     * Sets new focus point from dart.
     *
     * @param result Flutter result.
     * @param point  the new coordinates.
     */
    public void setFocusPoint(@NonNull final Messages.VoidResult result, @Nullable Point point) {
        final FocusPointFeature focusPointFeature = cameraFeatures.getFocusPoint();
        focusPointFeature.setValue(point);
        focusPointFeature.updateBuilder(previewRequestBuilder);

        refreshPreviewCaptureSession(
                result::success,
                (code, message) -> result.error(
                        new Messages.FlutterError(
                                "setFocusPointFailed", "Could not set focus point.", null)));

        this.setFocusMode(cameraFeatures.getAutoFocus().getValue());
    }

    /**
     * Sets a new exposure offset from dart. From dart the offset comes as a double,
     * like +1.3 or
     * -1.3.
     *
     * @param result flutter result.
     * @param offset new value.
     */
    public void setExposureOffset(@NonNull final Messages.Result<Double> result, double offset) {
        final ExposureOffsetFeature exposureOffsetFeature = cameraFeatures.getExposureOffset();
        exposureOffsetFeature.setValue(offset);
        exposureOffsetFeature.updateBuilder(previewRequestBuilder);

        refreshPreviewCaptureSession(
                () -> result.success(exposureOffsetFeature.getValue()),
                (code, message) -> result.error(
                        new Messages.FlutterError(
                                "setExposureOffsetFailed", "Could not set exposure offset.", null)));
    }

    public float getMaxZoomLevel() {
        return cameraFeatures.getZoomLevel().getMaximumZoomLevel();
    }

    public float getMinZoomLevel() {
        return cameraFeatures.getZoomLevel().getMinimumZoomLevel();
    }

    /**
     * Shortcut to get current recording profile. Legacy method provides support for
     * SDK < 31.
     */
    CamcorderProfile getRecordingProfileLegacy() {
        return cameraFeatures.getResolution().getRecordingProfileLegacy();
    }

    EncoderProfiles getRecordingProfile() {
        return cameraFeatures.getResolution().getRecordingProfile();
    }

    /**
     * Shortut to get deviceOrientationListener.
     */
    DeviceOrientationManager getDeviceOrientationManager() {
        return cameraFeatures.getSensorOrientation().getDeviceOrientationManager();
    }

    /**
     * Sets zoom level from dart.
     *
     * @param result Flutter result.
     * @param zoom   new value.
     */
    public void setZoomLevel(@NonNull final Messages.VoidResult result, float zoom) {
        final ZoomLevelFeature zoomLevel = cameraFeatures.getZoomLevel();
        float maxZoom = zoomLevel.getMaximumZoomLevel();
        float minZoom = zoomLevel.getMinimumZoomLevel();

        if (zoom > maxZoom || zoom < minZoom) {
            String errorMessage = String.format(
                    Locale.ENGLISH,
                    "Zoom level out of bounds (zoom level should be between %f and %f).",
                    minZoom,
                    maxZoom);
            result.error(new Messages.FlutterError("ZOOM_ERROR", errorMessage, null));
            return;
        }

        zoomLevel.setValue(zoom);
        zoomLevel.updateBuilder(previewRequestBuilder);

        refreshPreviewCaptureSession(
                result::success,
                (code, message) -> result.error(
                        new Messages.FlutterError(
                                "setZoomLevelFailed", "Could not set zoom level.", null)));
    }

    /**
     * Lock capture orientation from dart.
     *
     * @param orientation new orientation.
     */
    public void lockCaptureOrientation(PlatformChannel.DeviceOrientation orientation) {
        cameraFeatures.getSensorOrientation().lockCaptureOrientation(orientation);
    }

    /**
     * Unlock capture orientation from dart.
     */
    public void unlockCaptureOrientation() {
        cameraFeatures.getSensorOrientation().unlockCaptureOrientation();
    }

    /**
     * Pause the preview from dart.
     */
    public void pausePreview() throws CameraAccessException {
        if (!this.pausedPreview) {
            this.pausedPreview = true;

            if (this.captureSession != null) {
                this.captureSession.stopRepeating();
            }
        }
    }

    /**
     * Resume the preview from dart.
     */
    public void resumePreview() {
        this.pausedPreview = false;
        this.refreshPreviewCaptureSession(
                null, (code, message) -> dartMessenger.sendCameraErrorEvent(message));
    }

    public void startPreview(@Nullable Runnable onSuccessCallback)
            throws CameraAccessException, InterruptedException {
        // If recording is already in progress, the camera is being flipped, so send it
        // through the VideoRenderer to keep the correct orientation.
        if (recordingVideo) {
            startPreviewWithVideoRendererStream(onSuccessCallback);
        } else {
            startRegularPreview(onSuccessCallback);
        }
    }

    private void startRegularPreview(@Nullable Runnable onSuccessCallback)
            throws CameraAccessException {
        if (pictureImageReader == null || pictureImageReader.getSurface() == null) {
            // noop
            if (onSuccessCallback != null) {
                onSuccessCallback.run();
            }
            return;
        }

        // pictureImageReader must be a session output even though it is not a
        // repeating-request target — takePictureAfterPrecapture submits a
        // still-capture request to it.
        createCaptureSession(
                CameraDevice.TEMPLATE_RECORD,
                onSuccessCallback,
                pictureImageReader.getSurface());
    }

    private void startPreviewWithVideoRendererStream(@Nullable Runnable onSuccessCallback)
            throws CameraAccessException, InterruptedException {
        if (videoRenderer == null) {
            // noop
            if (onSuccessCallback != null) {
                onSuccessCallback.run();
            }
            return;
        }

        // get rotation for rendered video
        final PlatformChannel.DeviceOrientation lockedOrientation = cameraFeatures.getSensorOrientation()
                .getLockedCaptureOrientation();
        DeviceOrientationManager orientationManager = cameraFeatures.getSensorOrientation()
                .getDeviceOrientationManager();

        int rotation = 0;
        if (orientationManager != null) {
            rotation = lockedOrientation == null
                    ? orientationManager.getVideoOrientation()
                    : orientationManager.getVideoOrientation(lockedOrientation);
        }

        if (cameraProperties.getLensFacing() != initialCameraFacing) {

            // If the new camera is facing the opposite way than the initial recording,
            // the rotation should be flipped 180 degrees.
            rotation = (rotation + 180) % 360;
        }
        videoRenderer.setRotation(rotation);

        createCaptureSession(
                CameraDevice.TEMPLATE_RECORD, onSuccessCallback, videoRenderer.getInputSurface());
    }

    public void startPreviewWithImageStream(EventChannel imageStreamChannel)
            throws CameraAccessException {
        setStreamHandler(imageStreamChannel);

        startCapture(false, true);
        Log.i(TAG, "startPreviewWithImageStream");
    }

    /**
     * This a callback object for the {@link ImageReader}. "onImageAvailable" will
     * be called when a
     * still image is ready to be saved.
     */
    @Override
    public void onImageAvailable(ImageReader reader) {
        Log.i(TAG, "onImageAvailable");

        // Use acquireNextImage since image reader is only for one image.
        Image image = reader.acquireNextImage();
        if (image == null) {
            return;
        }

        backgroundHandler.post(
                new ImageSaver(
                        image,
                        captureFile,
                        new ImageSaver.Callback() {
                            @Override
                            public void onComplete(@NonNull String absolutePath) {
                                dartMessenger.finish(flutterResult, absolutePath);
                            }

                            @Override
                            public void onError(@NonNull String errorCode, @NonNull String errorMessage) {
                                dartMessenger.error(flutterResult, errorCode, errorMessage, null);
                            }
                        }));
        cameraCaptureCallback.setCameraState(CameraState.STATE_PREVIEW);
    }

    @VisibleForTesting
    void prepareRecording(@Nullable String videoOutputPath) {
        if (videoOutputPath != null) {
            validateOutputPath(videoOutputPath);
            videoCaptureFile = new File(videoOutputPath);
        } else {
            final File outputDir = applicationContext.getCacheDir();
            try {
                videoCaptureFile = File.createTempFile("REC", ".mp4", outputDir);
            } catch (IOException | SecurityException e) {
                throw new Messages.FlutterError("cannotCreateFile", e.getMessage(), null);
            }
        }

        try {
            prepareMediaRecorder(videoCaptureFile.getAbsolutePath());
        } catch (IOException e) {
            recordingVideo = false;
            videoCaptureFile = null;
            throw new Messages.FlutterError("videoRecordingFailed", e.getMessage(), null);
        }
        // Re-create autofocus feature so it's using video focus mode now.
        cameraFeatures.setAutoFocus(
                cameraFeatureFactory.createAutoFocusFeature(cameraProperties, true));
        // Update camera features with the desired fps range
        setFpsCameraFeatureForRecording(cameraProperties);
    }

    private void validateOutputPath(String path) {
        File file = new File(path);
        if (file.isDirectory()) {
            throw new Messages.FlutterError("IOError", "The output path is a directory: " + path, null);
        }
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            throw new Messages.FlutterError(
                    "IOError", "The parent directory does not exist: " + parent.getAbsolutePath(), null);
        }

        String lowerPath = path.toLowerCase(Locale.ROOT);
        if (!lowerPath.endsWith(".mp4")) {
            throw new Messages.FlutterError(
                    "IOError", "Invalid video extension. Supported extensions: .mp4", null);
        }
    }

    private void setStreamHandler(EventChannel imageStreamChannel) {
        imageStreamChannel.setStreamHandler(
                new EventChannel.StreamHandler() {
                    @Override
                    public void onListen(Object o, EventChannel.EventSink imageStreamSink) {
                        setImageStreamImageAvailableListener(imageStreamSink);
                    }

                    @Override
                    public void onCancel(Object o) {
                        if (imageStreamReader == null) {
                            return;
                        }

                        imageStreamReader.removeListener(backgroundHandler);
                    }
                });
    }

    void setImageStreamImageAvailableListener(final EventChannel.EventSink imageStreamSink) {
        if (imageStreamReader == null) {
            return;
        }

        imageStreamReader.subscribeListener(this.captureProps, imageStreamSink, backgroundHandler);
    }

    void closeCaptureSession() {
        if (captureSession != null) {
            Log.i(TAG, "closeCaptureSession");

            captureSession.close();
            captureSession = null;
        }
    }

    public void close() {
        Log.i(TAG, "close");

        stopAndReleaseCamera();

        if (pictureImageReader != null) {
            pictureImageReader.close();
            pictureImageReader = null;
        }
        if (imageStreamReader != null) {
            imageStreamReader.close();
            imageStreamReader = null;
        }
        if (frameStreamReader != null) {
            frameStreamReader.close();
            frameStreamReader = null;
        }
        if (mediaRecorder != null) {
            mediaRecorder.reset();
            mediaRecorder.release();
            mediaRecorder = null;
        }

        lastFrameStore.close();
        sessionCallbackExecutor.shutdown();

        stopBackgroundThread();
    }

    private void stopAndReleaseCamera() {
        if (cameraDevice != null) {
            cameraDevice.close();
            cameraDevice = null;

            // Closing the CameraDevice without closing the CameraCaptureSession is
            // recommended
            // for quickly closing the camera:
            // https://developer.android.com/reference/android/hardware/camera2/CameraCaptureSession#close()
            captureSession = null;
        } else {
            closeCaptureSession();
        }
    }

    private void prepareVideoRenderer() {
        if (videoRenderer != null)
            return;
        final ResolutionFeature resolutionFeature = cameraFeatures.getResolution();

        // handle videoRenderer errors
        Thread.UncaughtExceptionHandler videoRendererUncaughtExceptionHandler = new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable ex) {
                dartMessenger.sendCameraErrorEvent(
                        "Failed to process frames after camera was flipped.");
            }
        };

        videoRenderer = new VideoRenderer(
                mediaRecorder.getSurface(),
                resolutionFeature.getCaptureSize().getWidth(),
                resolutionFeature.getCaptureSize().getHeight(),
                videoRendererUncaughtExceptionHandler);
    }

    public void setDescriptionWhileRecording(CameraProperties properties) {

        if (!recordingVideo) {
            throw new Messages.FlutterError(
                    "setDescriptionWhileRecordingFailed", "Device was not recording", null);
        }

        // See VideoRenderer.java; support for this EGL extension is required to switch
        // camera while recording.
        if (!SdkCapabilityChecker.supportsEglRecordableAndroid()) {
            throw new Messages.FlutterError(
                    "setDescriptionWhileRecordingFailed",
                    "Device does not support switching the camera while recording",
                    null);
        }

        stopAndReleaseCamera();
        prepareVideoRenderer();
        cameraProperties = properties;
        cameraFeatures = CameraFeatures.init(
                cameraFeatureFactory,
                cameraProperties,
                activity,
                dartMessenger,
                videoCaptureSettings.resolutionPreset);
        cameraFeatures.setAutoFocus(
                cameraFeatureFactory.createAutoFocusFeature(cameraProperties, true));
        setFpsCameraFeatureForRecording(cameraProperties);
        try {
            open(imageFormatGroup);
        } catch (CameraAccessException e) {
            throw new Messages.FlutterError("setDescriptionWhileRecordingFailed", e.getMessage(), null);
        }
    }

    /**
     * Sets the JPEG compression quality for still image capture.
     *
     * @param quality JPEG quality value between 1 and 100.
     */
    public void setJpegImageQuality(@NonNull Long quality) {
        JpegQualityFeature jpegQualityFeature = cameraFeatures.getJpegQuality();
        if (jpegQualityFeature == null) {
            jpegQualityFeature = cameraFeatureFactory.createJpegQualityFeature(cameraProperties);
            cameraFeatures.setJpegQuality(jpegQualityFeature);
        }
        jpegQualityFeature.setValue(quality.intValue());
    }

    public void dispose() {
        Log.i(TAG, "dispose");

        close();
        flutterTexture.release();
        getDeviceOrientationManager().stop();
    }

    /**
     * Factory class that assists in creating a {@link HandlerThread} instance.
     */
    static class HandlerThreadFactory {
        /**
         * Creates a new instance of the {@link HandlerThread} class.
         *
         * <p>
         * This method is visible for testing purposes only and should never be used
         * outside this *
         * class.
         *
         * @param name to give to the HandlerThread.
         * @return new instance of the {@link HandlerThread} class.
         */
        @VisibleForTesting
        public static HandlerThread create(String name) {
            return new HandlerThread(name);
        }
    }

    /**
     * Factory class that assists in creating a {@link Handler} instance.
     */
    static class HandlerFactory {
        /**
         * Creates a new instance of the {@link Handler} class.
         *
         * <p>
         * This method is visible for testing purposes only and should never be used
         * outside this *
         * class.
         *
         * @param looper to give to the Handler.
         * @return new instance of the {@link Handler} class.
         */
        @VisibleForTesting
        public static Handler create(Looper looper) {
            return new Handler(looper);
        }
    }
}
