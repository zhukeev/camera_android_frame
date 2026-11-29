package io.flutter.plugins.camera.media;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import io.flutter.plugins.camera.types.CameraCaptureProperties;
import android.media.Image;
import android.util.Log;
import io.github.crow_misia.libyuv.Nv21Buffer;

import androidx.annotation.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public final class LastFrameStore {
    private static final String TAG = "LastFrameStore";

    /** Listener invoked on every successful accept(). Called on the same thread as accept(). */
    public static interface OnFrameListener {
        void onFrame(Map<String, Object> frame);
    }

    // Ring buffer for NV21 bytes to avoid stomping while encoding
    private static final int RING = 3;
    private final byte[][] ring = new byte[RING][];
    private int ringIdx = 0;
    private int ringW = -1, ringH = -1;


    private final Object snapshotLock = new Object();
    private byte[] snapshotBuf;
    private byte[] rotatedBuf;

    // Workspace for libyuv rotations/conversions
    private final YuvWorkspace ws = new YuvWorkspace();

    /** Lightweight snapshot of the latest frame. */
    private static final class Nv21Frame {
        final byte[] nv21;
        final int width, height;
        final long tsNs;
        /** DirectFrameBus sequence when the frame lives in a direct slot (0 = Java heap). */
        final long busSeq;
        /** DirectFrameBus slot index backing this frame (-1 = Java heap). */
        final int busSlot;
        Nv21Frame(byte[] b, int w, int h, long t) { this(b, w, h, t, 0, -1); }
        Nv21Frame(byte[] b, int w, int h, long t, long seq, int slot) {
            nv21 = b; width = w; height = h; tsNs = t; busSeq = seq; busSlot = slot;
        }
    }

    // Latest frame published for cross-thread reads
    private volatile Nv21Frame last;

    // ---- Speculative JPEG (software ZSL): when enabled, encode each
    // accepted frame in the background at the predicted takePicture
    // params so a matching shot becomes a file write (~6ms -> ~1ms).
    private static final class SpecJpeg {
        final byte[] jpeg;
        /** Frame identity: busSeq for bus frames, tsNs for heap frames. */
        final long frameId;
        /** Pixel-rotation applied before encode, normalized 0-359. */
        final int rotation;
        final int quality;
        SpecJpeg(byte[] jpeg, long frameId, int rotation, int quality) {
            this.jpeg = jpeg; this.frameId = frameId;
            this.rotation = rotation; this.quality = quality;
        }
    }
    /** Fallback encode params when Camera hasn't supplied predicted
     * takePicture params — matches capturePreviewFrameJpeg defaults. */
    private static final int SPEC_DEFAULT_QUALITY = 90;
    private static final int SPEC_DEFAULT_ROTATION = 0;

    private final ExecutorService jpegExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "last-frame-jpeg");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean jpegTaskPending = new AtomicBoolean();
    private volatile SpecJpeg specJpeg;
    /** ZSL gate — speculation only runs while software ZSL is enabled. */
    private volatile boolean zslEnabled;
    /** Predicted takePicture params (rotation, quality) — set by Camera
     * so speculation matches the real shot's parameters. */
    private volatile java.util.function.IntSupplier specRotation =
            () -> SPEC_DEFAULT_ROTATION;
    private volatile java.util.function.IntSupplier specQuality =
            () -> SPEC_DEFAULT_QUALITY;

    public void setZslEnabled(boolean enabled) {
        zslEnabled = enabled;
        if (!enabled) specJpeg = null;
    }

    /** Suppliers consulted at encode time for the params a real shot
     * will request (mirrors takePicture's JPEG_ORIENTATION/quality). */
    public void setSpecParams(
            java.util.function.IntSupplier rotation,
            java.util.function.IntSupplier quality) {
        specRotation = rotation;
        specQuality = quality;
    }

    private static long frameIdOf(Nv21Frame f) {
        return f.busSeq > 0 ? f.busSeq : f.tsNs;
    }

    private void maybeSpeculateJpeg() {
        if (!zslEnabled) return;
        if (!jpegTaskPending.compareAndSet(false, true)) return;
        try {
            jpegExec.execute(() -> {
                try {
                    final Nv21Frame f = last;
                    if (f == null) return;
                    byte[] nv21 = f.nv21;
                    if (nv21 == null) {
                        final DirectFrameBus bus = directBus;
                        if (bus == null) return;
                        nv21 = bus.copyOut(f.busSeq);
                        if (nv21 == null) return;
                    }
                    final int rot =
                            ((specRotation.getAsInt() % 360) + 360) % 360;
                    final int q = specQuality.getAsInt();
                    byte[] toCompress = nv21;
                    int cw = f.width, ch = f.height;
                    if (rot != 0) {
                        int rw = (rot % 180 == 0) ? f.width : f.height;
                        int rh = (rot % 180 == 0) ? f.height : f.width;
                        byte[] rotated = new byte[nv21Size(rw, rh)];
                        ws.rotateNv21(nv21, f.width, f.height, rot, rotated);
                        toCompress = rotated;
                        cw = rw; ch = rh;
                    }
                    final ByteArrayOutputStream bos =
                            new ByteArrayOutputStream(toCompress.length / 4);
                    final YuvImage yuv = new YuvImage(
                            toCompress, ImageFormat.NV21, cw, ch, null);
                    if (yuv.compressToJpeg(
                            new Rect(0, 0, cw, ch), q, bos)) {
                        specJpeg = new SpecJpeg(
                                bos.toByteArray(), frameIdOf(f), rot, q);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "speculative jpeg encode failed", t);
                } finally {
                    jpegTaskPending.set(false);
                }
            });
        } catch (Throwable rejected) {
            // Executor already shut down (camera closed).
            jpegTaskPending.set(false);
        }
    }

    /** Sink invoked with a send-ready direct ByteBuffer for every accepted bus frame. */
    public static interface DirectFrameSink {
        void onFrame(java.nio.ByteBuffer frame);
    }

    /** Poster invoked with (seq, slot) for the NativeCallable hybrid path. */
    public static interface NativeFramePoster {
        void post(long seq, int slot);
    }

    /** Optional poster for the hybrid path; preferred over directSink when set. */
    @Nullable private volatile NativeFramePoster nativePoster;

    public void setNativeFramePoster(@Nullable NativeFramePoster poster) {
        this.nativePoster = poster;
    }

    public void clearNativeFramePoster() { this.nativePoster = null; }

    /** Optional direct-buffer bus (see DirectFrameBus). Null = Java-heap path. */
    @Nullable private DirectFrameBus directBus;

    /** Enables the direct-buffer transport; frames stop touching the Java heap for writes. */
    public void setDirectBus(@Nullable DirectFrameBus bus) { this.directBus = bus; }

    @Nullable public DirectFrameBus getDirectBus() { return directBus; }

    /** Optional low-level sink delivering raw direct buffers (BinaryCodec transport). */
    @Nullable private volatile DirectFrameSink directSink;

    public void setDirectFrameSink(@Nullable DirectFrameSink sink) { this.directSink = sink; }

    public void clearDirectFrameSink() { this.directSink = null; }

    // Throttling: default ~5 fps
    private static final long DEFAULT_MIN_INTERVAL_NS = 200_000_000L;
    private volatile long lastAcceptTsNs = 0L;

    private long defaultMinIntervalNs = DEFAULT_MIN_INTERVAL_NS;

    public void setFrameFps(@Nullable Integer fps) {
        if (fps != null && fps > 0) {
            defaultMinIntervalNs = 1_000_000_000L / fps;
        } else {
            // No fps configured -> keep the default throttle instead of
            // processing (and copying) every single camera frame.
            defaultMinIntervalNs = DEFAULT_MIN_INTERVAL_NS;
        }
        lastAcceptTsNs = 0L;
    }

    // Optional listener for streaming
    @Nullable private volatile OnFrameListener onFrameListener;
    private volatile boolean copyBytesForCallback = true;

    /** Register a listener to receive a Map on every accepted frame. Pass null to clear. */
    public void setOnFrameListener(@Nullable OnFrameListener listener, boolean copyBytesForCallback) {
        this.onFrameListener = listener;
        this.copyBytesForCallback = copyBytesForCallback;
    }

    /** Clear previously registered listener. */
    public void clearOnFrameListener() {
        this.onFrameListener = null;
    }

    /** Accept with default throttling. Image is ALWAYS closed. */
    public void accept(Image image) { accept(image, defaultMinIntervalNs); }

    /**
     * Cheap pre-check so callers can drop an image before queueing heavy work.
     * accept() re-checks the interval, so a false positive is harmless.
     */
    public boolean isFrameDue() {
        return android.os.SystemClock.elapsedRealtimeNanos() - lastAcceptTsNs >= defaultMinIntervalNs;
    }

    /**
     * Accept a YUV_420_888 Image and convert to NV21 into ring buffer.
     * Returns true if a frame was accepted and published. Image is ALWAYS closed.
     */
    public boolean accept(Image image, long minIntervalNs) {
        if (image == null) return false;
        try {
            long now = android.os.SystemClock.elapsedRealtimeNanos();
            if (now - lastAcceptTsNs < minIntervalNs) return false;

            final int w = image.getWidth();
            final int h = image.getHeight();

            synchronized (snapshotLock) {
                // The write into the ring slot must be serialized with readers
                // copying a previously published slot (writeJpeg /
                // getPreviewFrameMap), otherwise they can read torn data.
                final DirectFrameBus bus = directBus;
                boolean published = false;
                if (bus != null) {
                    // Direct-buffer path: NV21 lands inside the slot's
                    // payload region — no Java-heap copy at all.
                    int slot = bus.acquireWrite();
                    Nv21Buffer dst = Nv21Buffer.Factory.wrap(
                            bus.payloadBuffer(slot), w, h);
                    ws.imageToNv21Into(image, dst);
                    dst.close();
                    long seq = bus.commit(slot, w, h, 1 /* nv21 */, now, nv21Size(w, h));
                    if (seq > 0) {
                        last = new Nv21Frame(null, w, h, now, seq, slot);
                        published = true;
                    }
                }
                if (!published) {
                    byte[] buf = ensureRingBuf(w, h);
                    Nv21Result res = ws.imageToNv21(image, buf);
                    last = new Nv21Frame(res.getData(), res.getWidth(), res.getHeight(), now);
                    ringIdx = (ringIdx + 1) % RING;
                }
                lastAcceptTsNs = now;
            }

            maybeSpeculateJpeg();
            fireListener();
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "accept failed", t);
            return false;
        } finally {
            try { image.close(); } catch (Exception ignore) {}
        }
    }

    private void fireListener() {
        final Nv21Frame cur = last;
        if (cur == null) return;
        // Hybrid fast path: post (seq, slot) straight into Dart via
        // NativeCallable — no channel at all; Dart reads the slot via
        // FFI with seqlock validation.
        final NativeFramePoster np = nativePoster;
        if (np != null && cur.busSeq > 0) {
            try { np.post(cur.busSeq, cur.busSlot); } catch (Throwable t) {
                Log.w(TAG, "native frame poster failed", t);
            }
            return;
        }
        // Direct-buffer path: hand the send-ready view to the
        // BinaryCodec channel — one engine memcpy, no map marshal.
        final DirectFrameSink ds = directSink;
        final DirectFrameBus bus = directBus;
        if (ds != null && cur.busSeq > 0 && bus != null) {
            java.nio.ByteBuffer view = bus.sendView(cur.busSeq);
            if (view != null) {
                try { ds.onFrame(view); } catch (Throwable t) {
                    Log.w(TAG, "direct frame sink failed", t);
                }
            }
            return;
        }
        final OnFrameListener l = onFrameListener;
        if (l != null) {
            Map<String, Object> map = getPreviewFrameMap(copyBytesForCallback);
            if (map != null) {
                try { l.onFrame(map); } catch (Throwable t) {
                    Log.w(TAG, "onFrame listener failed", t);
                }
            }
        }
    }

    /** Save latest NV21 frame as JPEG without EXIF (rotation applied via pixels). */
    public String writeJpeg(String outputPath, int rotationDegrees, int quality) throws IOException {
        Nv21Frame f = last;
        if (f == null) throw new IOException("No frame available");

        // Speculative fast path: the frame was already encoded on the
        // IO thread at accept() time — the shot is just a file write.
        final int normRot = ((rotationDegrees % 360) + 360) % 360;
        final SpecJpeg sj = specJpeg;
        if (sj != null && sj.frameId == frameIdOf(f)
                && normRot == sj.rotation && quality == sj.quality) {
            try (FileOutputStream fos = new FileOutputStream(outputPath)) {
                fos.write(sj.jpeg);
            }
            return outputPath;
        }

        if (f.nv21 == null) {
            // Direct-bus frame: pull a snapshot for encoding (one copy —
            // snapshots are rare compared to the stream path).
            final DirectFrameBus bus = directBus;
            byte[] nv21 = bus == null ? null : bus.copyOut(f.busSeq);
            if (nv21 == null) throw new IOException("Frame was overwritten");
            f = new Nv21Frame(nv21, f.width, f.height, f.tsNs);
        }

        final byte[] src;
        final int w = f.width, h = f.height;
        synchronized (snapshotLock) {
            if (snapshotBuf == null || snapshotBuf.length != f.nv21.length) {
                snapshotBuf = new byte[f.nv21.length];
            }
            System.arraycopy(f.nv21, 0, snapshotBuf, 0, f.nv21.length);
            src = snapshotBuf;
        }

        final boolean rotate = ((rotationDegrees % 360) + 360) % 360 != 0;
        byte[] toCompress = src;
        int cw = w, ch = h;

        if (rotate) {
            int rw = (rotationDegrees % 180 == 0) ? w : h;
            int rh = (rotationDegrees % 180 == 0) ? h : w;
            int need = nv21Size(rw, rh);
            if (rotatedBuf == null || rotatedBuf.length != need) {
                rotatedBuf = new byte[need];
            }
            ws.rotateNv21(src, w, h, rotationDegrees, rotatedBuf);
            toCompress = rotatedBuf;
            cw = ws.getRotatedWidth();
            ch = ws.getRotatedHeight();
        }

        YuvImage yuv = new YuvImage(toCompress, ImageFormat.NV21, cw, ch, null);
        try (FileOutputStream fos = new FileOutputStream(outputPath)) {
            if (!yuv.compressToJpeg(new Rect(0, 0, cw, ch), quality, fos)) {
                throw new IOException("compressToJpeg failed");
            }
        }
        return outputPath;
    }

    /** Whether there is a frame available. */
    public boolean hasFrame() {
        return last != null && (last.nv21 != null || last.busSeq > 0);
    }

    /** Release all buffers and the libyuv workspace. Call when the camera closes. */
    public void close() {
        jpegExec.shutdownNow();
        specJpeg = null;
        synchronized (snapshotLock) {
            last = null;
            onFrameListener = null;
            for (int i = 0; i < RING; i++) ring[i] = null;
            ringIdx = 0;
            snapshotBuf = null;
            rotatedBuf = null;
            ws.close();
        }
    }

    /** Simple NV21-as-single-plane map for Dart side. */
    @Nullable
    public Map<String, Object> getPreviewFrameMap(boolean copyBytes) {
        Nv21Frame cur = last;
        if (cur == null) return null;
        byte[] frameBytes = cur.nv21;
        if (frameBytes == null && cur.busSeq > 0) {
            // Direct-bus frame: pull path gets a one-off copy of the
            // payload (rare — the stream path sends the buffer itself).
            final DirectFrameBus bus = directBus;
            frameBytes = bus == null ? null : bus.copyOut(cur.busSeq);
        }
        if (frameBytes == null) return null;

        byte[] data;
        if (copyBytes) {
            synchronized (snapshotLock) {
                data = Arrays.copyOf(frameBytes, frameBytes.length);
            }
        } else {
            data = frameBytes;
        }

        Map<String, Object> out = new HashMap<>(8);
        out.put("format", ImageFormat.NV21);
        out.put("width", cur.width);
        out.put("height", cur.height);

        Map<String, Object> plane = new HashMap<>(6);
        plane.put("bytes", data);
        plane.put("bytesPerRow", cur.width);
        plane.put("bytesPerPixel", 1);
        plane.put("width", cur.width);
        plane.put("height", cur.height);
        out.put("planes", Collections.singletonList(plane));

        // Legacy metadata keys (kept for compatibility; null by default)
        out.put("lensAperture", null);
        out.put("sensorExposureTime", null);
        out.put("sensorSensitivity", null);

        return out;
    }

    /** Legacy wrapper to keep existing call sites working. */
    @Nullable
    public Map<String, Object> getPreviewFrameMap(
        @Nullable CameraCaptureProperties props,
        boolean copyBytes
    ) {
        Map<String, Object> map = getPreviewFrameMap(copyBytes);
        if (map == null) return null;
        if (props != null) {
            map.put("lensAperture", props.getLastLensAperture());
            map.put("sensorExposureTime", props.getLastSensorExposureTime());
            Integer iso = props.getLastSensorSensitivity();
            map.put("sensorSensitivity", iso == null ? null : (double) iso);
        }
        return map;
    }

    // ----------------- helpers -----------------

    private static int nv21Size(int w, int h) {
        int y = w * h;
        return y + (y / 2);
    }

    private byte[] ensureRingBuf(int w, int h) {
        final int need = nv21Size(w, h);
        byte[] buf = ring[ringIdx];
        if (buf == null || buf.length != need || w != ringW || h != ringH) {
            buf = new byte[need];
            ring[ringIdx] = buf;
            ringW = w; ringH = h;
        }
        return buf;
    }
}
