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
import java.util.TreeSet;
import android.util.Range;
import android.os.Build;
import android.hardware.camera2.params.StreamConfigurationMap;
import java.util.Set;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.Arrays;
import android.util.SizeF;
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

    void preview(String id) { handler.post(() -> open(id, false, null)); }

    void record(String id, int rate) {
        handler.post(() -> {
            fps = rate;
            open(id, true, null);
        });
    }

    /** A full-size photo; the camera closes after it. */
    void photo(String id, boolean flash) { handler.post(() -> open(id, false, flash)); }

    void stop() { handler.post(this::close); }

    /**
     * The shell's lines "c id front rotation lens megapixels": the main camera
     * first, then ultrawide, tele and macro, then the front one. Makers leave
     * some lenses out of the public list, so the first ids are all asked.
     */
    static List<String> list(Context context) {
        CameraManager m = context.getSystemService(CameraManager.class);
        Set<String> ids = new LinkedHashSet<>();
        try {
            ids.addAll(Arrays.asList(m.getCameraIdList()));
        } catch (CameraAccessException e) {
            Log.w(TAG, "cameras", e);
        }
        for (int i = 2; i < 64; i++) ids.add(String.valueOf(i));
        Map<String, String> back = new LinkedHashMap<>();
        Map<String, String> rates = new LinkedHashMap<>();
        String front = null;
        double main = 0;
        for (String id : ids) {
            try {
                CameraCharacteristics c = m.getCameraCharacteristics(id);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                int[] can = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
                float[] focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                SizeF sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
                Size pixels = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
                // depth sensors take no pictures
                if (facing == null || can == null || focal == null || focal.length == 0 || sensor == null || pixels == null
                        || Arrays.stream(can).noneMatch(x -> x == CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)) continue;
                double view = 2 * Math.atan(sensor.getWidth() / (2 * focal[0]));
                Integer turn = c.get(CameraCharacteristics.SENSOR_ORIENTATION);
                int mp = Math.round(pixels.getWidth() * (float) pixels.getHeight() / 1_000_000);
                rates.put(id, rates(c));
                String line = "c " + id + " " + (facing == CameraCharacteristics.LENS_FACING_FRONT ? 1 : 0)
                        + " " + (turn == null ? 90 : turn) + " ";
                if (facing == CameraCharacteristics.LENS_FACING_FRONT) {
                    if (front == null) front = line + "main " + mp;
                } else if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                    Float near = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
                    String lens = null;
                    if (main == 0) {
                        main = view;
                        lens = "main";
                    } else if (view > main * 1.2) {
                        lens = "ultra";
                    } else if (view < main * 0.7) {
                        lens = "tele";
                    } else if (mp <= 6 && (near == null || near == 0)) {
                        lens = "macro";
                    }
                    if (lens != null && !back.containsKey(lens)) back.put(lens, line + lens + " " + mp);
                }
            } catch (CameraAccessException | IllegalArgumentException e) {
                // no camera with this id
            }
        }
        List<String> out = new ArrayList<>(back.values());
        if (front != null) out.add(front);
        for (String l : new ArrayList<>(out)) {
            String id = l.split(" ")[1];
            out.add("f " + id + rates.get(id));
        }
        return out;
    }

    /** " 30 60 120": what this camera can record. */
    private static String rates(CameraCharacteristics c) {
        Set<Integer> all = new TreeSet<>();
        all.add(30);
        Range<Integer>[] plain = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (plain != null) for (Range<Integer> r : plain) if (r.getUpper() >= 60) all.add(60);
        StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map != null) {
            for (Size s : map.getHighSpeedVideoSizes()) {
                if (s.getWidth() != 1280 || s.getHeight() != 720) continue;
                for (Range<Integer> r : map.getHighSpeedVideoFpsRangesFor(s)) all.add(r.getUpper());
            }
        }
        StringBuilder out = new StringBuilder();
        for (int f : all) out.append(' ').append(f);
        return out.toString();
    }

    private int fps = 30;
    private String lensId;
    private float zoom = 1;
    private CameraCharacteristics lens;
    private CaptureRequest.Builder request;
    private boolean fast;

    void zoom(float z) {
        handler.post(() -> {
            zoom = z;
            if (request == null || session == null) return;
            try {
                applyZoom(request);
                if (!fast) session.setRepeatingRequest(request.build(), null, handler);
            } catch (CameraAccessException | IllegalStateException e) {
                Log.w(TAG, "zoom", e);
            }
        });
    }

    private void applyZoom(CaptureRequest.Builder b) {
        Rect all = lens.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        Float most = lens.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
        float z = Math.max(1, Math.min(zoom, most == null ? 1 : most));
        if (Build.VERSION.SDK_INT >= 30) {
            Range<Float> range = lens.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
            if (range != null) {
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, Math.max(1, Math.min(zoom, range.getUpper())));
                return;
            }
        }
        if (all == null) return;
        int w = (int) (all.width() / z / 2), h = (int) (all.height() / z / 2);
        b.set(CaptureRequest.SCALER_CROP_REGION, new Rect(all.centerX() - w, all.centerY() - h, all.centerX() + w, all.centerY() + h));
    }

    /** flash != null: take one photo instead of showing a preview */
    private void open(String id, boolean record, Boolean flash) {
        close();
        int mine = ++generation;
        try {
            CameraManager m = context.getSystemService(CameraManager.class);
            CameraCharacteristics c = m.getCameraCharacteristics(id);
            List<Surface> surfaces = new ArrayList<>();
            if (lens == null || !id.equals(lensId)) zoom = 1;
            lens = c;
            lensId = id;
            fast = record && fps > 60;
            if (record && fast) {
                // the preview waits while a high speed video records
            } else if (flash == null) {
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
                recorder.setVideoFrameRate(fps);
                recorder.setVideoEncodingBitRate(fps > 30 ? 16_000_000 : 8_000_000);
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
            CameraCaptureSession.StateCallback ready = new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    if (s.getDevice() != device) return;
                    session = s;
                    try {
                        CaptureRequest.Builder b = device.createCaptureRequest(flash != null
                                ? CameraDevice.TEMPLATE_STILL_CAPTURE
                                : record ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
                        for (Surface x : surfaces) b.addTarget(x);
                        request = b;
                        applyZoom(b);
                        if (record) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(fps, fps));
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
                            if (fast) {
                                CameraConstrainedHighSpeedCaptureSession h = (CameraConstrainedHighSpeedCaptureSession) s;
                                h.setRepeatingBurst(h.createHighSpeedRequestList(b.build()), null, handler);
                            } else {
                                s.setRepeatingRequest(b.build(), null, handler);
                            }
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
            };
            if (fast) device.createConstrainedHighSpeedCaptureSession(surfaces, ready, handler);
            else device.createCaptureSession(surfaces, ready, handler);
        } catch (CameraAccessException | IllegalStateException | IllegalArgumentException e) {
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
        request = null;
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
