package org.cheipos.android;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.camera2.*;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The phone's cameras for the shell: preview frames and photos go out as
 * base64 JPEG lines ("j", "J"), videos are recorded here and then moved into
 * the phone's Movies. Everything runs on one camera thread.
 */
@SuppressLint("MissingPermission")
final class Cam {
    private static final String TAG = "CheipOS";

    private final Context context;
    private final Consumer<String> photo;
    private final Consumer<String> frame;
    private final Handler handler;
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader preview, still;
    private MediaRecorder recorder;
    private File video;
    private long last;
    private int generation;

    Cam(Context context, Consumer<String> frame, Consumer<String> photo) {
        this.context = context;
        this.frame = frame;
        this.photo = photo;
        HandlerThread t = new HandlerThread("camera");
        t.start();
        handler = new Handler(t.getLooper());
    }

    void preview(boolean front) { handler.post(() -> open(front, false, null)); }

    void record(boolean front) { handler.post(() -> open(front, true, null)); }

    /** A full-size photo; the camera closes after it. */
    void photo(boolean front, boolean flash) { handler.post(() -> open(front, false, flash)); }

    void stop() { handler.post(this::close); }

    private String find(CameraManager m, boolean front) throws CameraAccessException {
        int want = front ? CameraCharacteristics.LENS_FACING_FRONT : CameraCharacteristics.LENS_FACING_BACK;
        for (String id : m.getCameraIdList()) {
            Integer f = m.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
            if (f != null && f == want) return id;
        }
        return null;
    }

    /** flash != null: take one photo instead of showing a preview */
    private void open(boolean front, boolean record, Boolean flash) {
        close();
        int mine = ++generation;
        try {
            CameraManager m = context.getSystemService(CameraManager.class);
            String id = find(m, front);
            if (id == null) throw new IllegalStateException("no such camera");
            CameraCharacteristics c = m.getCameraCharacteristics(id);
            List<Surface> surfaces = new ArrayList<>();
            if (flash == null) {
                preview = ImageReader.newInstance(640, 480, ImageFormat.YUV_420_888, 2);
                preview.setOnImageAvailableListener(this::frame, handler);
                surfaces.add(preview.getSurface());
            } else {
                Size best = new Size(640, 480);
                for (Size s : c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP).getOutputSizes(ImageFormat.JPEG)) {
                    // 4:3, and no more than the shell can hold
                    if (s.getWidth() * 3 == s.getHeight() * 4 && s.getWidth() <= 4032
                            && s.getWidth() > best.getWidth()) best = s;
                }
                still = ImageReader.newInstance(best.getWidth(), best.getHeight(), ImageFormat.JPEG, 1);
                still.setOnImageAvailableListener(r -> {
                    try (Image i = r.acquireLatestImage()) {
                        if (i == null) return;
                        ByteBuffer b = i.getPlanes()[0].getBuffer();
                        byte[] jpeg = new byte[b.remaining()];
                        b.get(jpeg);
                        photo.accept(Base64.encodeToString(jpeg, Base64.NO_WRAP));
                    }
                    close();
                }, handler);
                surfaces.add(still.getSurface());
            }
            if (record) {
                video = new File(context.getCacheDir(), "VID_" + System.currentTimeMillis() + ".mp4");
                recorder = new MediaRecorder();
                recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
                recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
                recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
                recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                recorder.setVideoSize(1280, 720);
                recorder.setVideoFrameRate(30);
                recorder.setVideoEncodingBitRate(8_000_000);
                recorder.setAudioSamplingRate(48000);
                recorder.setAudioEncodingBitRate(128_000);
                Integer turn = c.get(CameraCharacteristics.SENSOR_ORIENTATION);
                recorder.setOrientationHint(turn == null ? 90 : turn);
                recorder.setOutputFile(video.getAbsolutePath());
                recorder.prepare();
                surfaces.add(recorder.getSurface());
            }
            m.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) {
                    if (mine != generation) { d.close(); return; }
                    device = d;
                    start(surfaces, record, flash);
                }

                @Override public void onDisconnected(CameraDevice d) { d.close(); }

                @Override public void onError(CameraDevice d, int error) {
                    Log.w(TAG, "camera error " + error);
                    d.close();
                    if (flash != null) photo.accept("");
                }
            }, handler);
        } catch (Exception e) {
            Log.w(TAG, "camera", e);
            if (flash != null) photo.accept("");
            close();
        }
    }

    @SuppressWarnings("deprecation")
    private void start(List<Surface> surfaces, boolean record, Boolean flash) {
        try {
            device.createCaptureSession(surfaces, new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    if (s.getDevice() != device) return;
                    session = s;
                    try {
                        CaptureRequest.Builder b = device.createCaptureRequest(flash != null
                                ? CameraDevice.TEMPLATE_STILL_CAPTURE
                                : record ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
                        for (Surface x : surfaces) b.addTarget(x);
                        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
                        if (flash != null) {
                            if (flash) b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH);
                            // a moment for exposure and focus
                            handler.postDelayed(() -> {
                                try {
                                    if (session == s) s.capture(b.build(), null, handler);
                                } catch (CameraAccessException | IllegalStateException e) {
                                    Log.w(TAG, "photo", e);
                                }
                            }, 600);
                        } else {
                            s.setRepeatingRequest(b.build(), null, handler);
                            if (record) recorder.start();
                        }
                    } catch (CameraAccessException | IllegalStateException e) {
                        Log.w(TAG, "camera", e);
                    }
                }

                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    Log.w(TAG, "camera: this mix of outputs is refused");
                    if (flash != null) photo.accept("");
                }
            }, handler);
        } catch (CameraAccessException | IllegalStateException e) {
            Log.w(TAG, "camera", e);
        }
    }

    /** Preview frames, at most 15 a second. */
    private void frame(ImageReader r) {
        try (Image i = r.acquireLatestImage()) {
            if (i == null || SystemClock.elapsedRealtime() - last < 66) return;
            last = SystemClock.elapsedRealtime();
            int w = i.getWidth(), h = i.getHeight();
            byte[] nv21 = new byte[w * h * 3 / 2];
            Image.Plane y = i.getPlanes()[0], u = i.getPlanes()[1], v = i.getPlanes()[2];
            for (int row = 0; row < h; row++) {
                y.getBuffer().position(row * y.getRowStride());
                y.getBuffer().get(nv21, row * w, w);
            }
            int at = w * h;
            for (int row = 0; row < h / 2; row++) {
                for (int col = 0; col < w / 2; col++) {
                    int p = row * u.getRowStride() + col * u.getPixelStride();
                    nv21[at++] = v.getBuffer().get(p);
                    nv21[at++] = u.getBuffer().get(p);
                }
            }
            ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
            new YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(new Rect(0, 0, w, h), 70, jpeg);
            frame.accept(Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP));
        }
    }

    private void close() {
        generation++;
        File done = null;
        if (recorder != null) {
            try {
                recorder.stop();
                done = video;
            } catch (RuntimeException e) {
                if (video != null) video.delete();   // stopped before a frame
            }
        }
        if (session != null) session.close();
        if (device != null) device.close();
        if (recorder != null) recorder.release();
        if (preview != null) preview.close();
        if (still != null) still.close();
        session = null;
        device = null;
        recorder = null;
        preview = null;
        still = null;
        if (done != null) {
            // into the phone's Movies, which cheipOS and Android both show
            String to = "/data/media/0/Movies/" + done.getName();
            Root.run("mkdir -p /data/media/0/Movies && cp " + Root.quote(done.getAbsolutePath()) + " " + to
                    + " && chown media_rw:media_rw " + to + " && chmod 664 " + to
                    + "; am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///storage/emulated/0/Movies/"
                    + done.getName() + " >/dev/null");
            done.delete();
        }
    }
}
