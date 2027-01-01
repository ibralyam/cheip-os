package org.cheipos.android;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.Settings;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Arrays;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Root mode: starts the shell through su, draws its frames, sends touches. */
public class MainActivity extends Activity {
    private static final String TAG = "CheipOS";
    private static final int W = 720;
    private Screen screen;
    private Process proc;
    private volatile OutputStream input;
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private volatile String lastLog = "";
    private static final String OPEN = "org.cheipos.android.OPEN";
    private BroadcastReceiver receiver;
    private AppStage stage;
    private final Speaker speaker = new Speaker();

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        screen = new Screen(this);
        stage = new AppStage(this, this::leaveStage);
        stage.setVisibility(View.GONE);
        FrameLayout root = new FrameLayout(this);
        root.addView(screen);
        root.addView(stage);
        setContentView(root);
        listen();
        permissions();
        getWindow().getInsetsController().hide(WindowInsets.Type.statusBars());
        // the size is known only after the first layout
        screen.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int bt, int ol, int ot, int or, int ob) {
                if (r - l <= 0 || bt - t <= 0) return;
                v.removeOnLayoutChangeListener(this);
                new Thread(MainActivity.this::run, "cheip").start();
            }
        });
    }

    private void run() {
        try {
            int h = Math.round((float) W * screen.getHeight() / screen.getWidth()) & ~1;
            status("Checking root…");
            if (su("id -u") != 0) {
                status("No root. Grant it in Magisk / KernelSU / APatch, then reopen.");
                return;
            }
            File dir = getFilesDir();
            // installed anew (not updated): nothing of an earlier install stays
            if (!new File(dir, "version").exists()) {
                copy("install.sh", new File(dir, "install.sh"));
                if (su("sh " + q(new File(dir, "install.sh")) + " " + q(dir) + " wipe") != 0) {
                    status("Could not remove the earlier install:\n" + lastLog);
                    return;
                }
            }
            for (String n : new String[] {"install.sh", "start.sh", "broker.sh", "guest.sh", "session.sh", "engine.apk", "version"}) copy(n, new File(dir, n));
            // the big rootfs is unpacked only when the version changed
            if (su("cmp -s " + q(new File(dir, "version")) + " /data/local/cheipos/version") != 0) {
                status("Installing (takes minutes)…");
                fetch(new File(dir, "rootfs.bin"));
                int rc = su("sh " + q(new File(dir, "install.sh")) + " " + q(dir));
                new File(dir, "rootfs.bin").delete();
                if (rc != 0) {
                    status("Install failed:\n" + lastLog);
                    return;
                }
            }
            status("Starting…");
            proc = new ProcessBuilder("su", "-c", "sh " + q(new File(dir, "start.sh")) + " " + W + " " + h).start();
            input = proc.getOutputStream();
            Thread errors = drain(proc.getErrorStream());
            read(new DataInputStream(new BufferedInputStream(proc.getInputStream(), 1 << 20)), h);
            int code = proc.waitFor();
            errors.join(2000);
            status("cheipOS stopped (code " + code + "):\n" + lastLog);
        } catch (Exception e) {
            Log.e(TAG, "run", e);
            status(e.getMessage() + "\n" + lastLog);
        }
    }

    /** broker.sh asks: show an app of the engine. */
    private void listen() {
        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                String pkg = i.getStringExtra("pkg");
                if (OPEN.equals(i.getAction()) && pkg != null) stage.open(pkg);
            }
        };
        IntentFilter f = new IntentFilter(OPEN);
        // only a sender with DUMP (root, shell, the system) is heard
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, f, "android.permission.DUMP", null, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(receiver, f, "android.permission.DUMP", null);
        }
    }

    /** What the shell asks of the phone: "cheip-event <what> <value>". */
    private void event(String what, String value) {
        if ("torch".equals(what)) {
            torch("1".equals(value));
        } else if ("vibrate".equals(what)) {
            try {
                getSystemService(Vibrator.class).vibrate(VibrationEffect.createOneShot(
                        Math.max(1, Math.min(2000, Integer.parseInt(value))), VibrationEffect.DEFAULT_AMPLITUDE));
            } catch (NumberFormatException ignored) { }
        } else if ("brightness".equals(what)) {
            runOnUiThread(() -> {
                WindowManager.LayoutParams p = getWindow().getAttributes();
                try {
                    p.screenBrightness = Math.max(0.02f, Math.min(1f, Float.parseFloat(value)));
                } catch (NumberFormatException e) {
                    return;
                }
                getWindow().setAttributes(p);
            });
        }
    }

    /** The light sensor, for the shell's own brightness. */
    private final SensorEventListener light = new SensorEventListener() {
        private float sent = -1;

        @Override public void onSensorChanged(SensorEvent e) {
            float lux = e.values[0];
            if (input == null || (sent >= 0 && Math.abs(lux - sent) <= Math.max(5f, sent / 5))) return;
            sent = lux;
            send("l " + Math.round(lux));
        }

        @Override public void onAccuracyChanged(Sensor s, int accuracy) { }
    };

    @Override protected void onResume() {
        super.onResume();
        SensorManager sm = getSystemService(SensorManager.class);
        Sensor s = sm.getDefaultSensor(Sensor.TYPE_LIGHT);
        if (s != null) sm.registerListener(light, s, SensorManager.SENSOR_DELAY_NORMAL);
        screen.invalidate();
        location();
    }

    private boolean askedLocation;

    /** With Location off, Android gives no Wi-Fi or Bluetooth scan results. */
    private void location() {
        if (askedLocation || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return;
        askedLocation = true;
        if (getSystemService(LocationManager.class).isLocationEnabled()) return;
        new AlertDialog.Builder(this)
                .setMessage("Turn on Location so that cheipOS can find Wi-Fi networks and Bluetooth devices.")
                .setPositiveButton("Settings", (d, w) -> startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)))
                .setNegativeButton("Not now", null)
                .show();
    }

    @Override protected void onPause() {
        getSystemService(SensorManager.class).unregisterListener(light);
        super.onPause();
    }

    /** Ask for what the shell's Wi-Fi and Bluetooth pages need. */
    private void permissions() {
        String[] want = Build.VERSION.SDK_INT >= 31
                ? new String[] {Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION,
                        Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN}
                : new String[] {Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION};
        for (String p : want) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(want, 1);
                return;
            }
        }
    }

    private void torch(boolean on) {
        CameraManager cm = getSystemService(CameraManager.class);
        try {
            for (String id : cm.getCameraIdList()) {
                if (Boolean.TRUE.equals(cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE))) {
                    cm.setTorchMode(id, on);
                    return;
                }
            }
        } catch (CameraAccessException | IllegalArgumentException e) {
            Log.w(TAG, "torch", e);
        }
    }

    private void leaveStage() {
        stage.setVisibility(View.GONE);
        send("k home");
    }

    private void read(DataInputStream in, int h) throws IOException {
        byte[] frame = new byte[W * h * 4];
        byte[] head = new byte[16];
        Bitmap bmp = Bitmap.createBitmap(W, h, Bitmap.Config.ARGB_8888);
        boolean first = true;
        while (true) {
            int tag = in.read();
            if (tag < 0) return;
            if (tag != 'F') throw new IOException("bad frame tag " + tag);
            // the sound pipe exists once the shell is up
            if (first) speaker.start();
            first = false;
            in.readFully(head);
            ByteBuffer hb = ByteBuffer.wrap(head).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            int x = hb.getInt(), y = hb.getInt(), rw = hb.getInt(), rh = hb.getInt();
            if (x < 0 || y < 0 || rw <= 0 || rh <= 0 || x + rw > W || y + rh > h) throw new IOException("bad frame area");
            for (int row = y; row < y + rh; row++) in.readFully(frame, (row * W + x) * 4, rw * 4);
            synchronized (screen) {
                bmp.copyPixelsFromBuffer(ByteBuffer.wrap(frame));
                screen.bitmap = bmp;
            }
            screen.postInvalidate();
        }
    }

    private void send(String line) {
        if (writer.isShutdown()) return;
        writer.execute(() -> {
            try {
                if (input == null) return;
                input.write((line + "\n").getBytes(StandardCharsets.US_ASCII));
                input.flush();
            } catch (IOException e) {
                Log.w(TAG, "send", e);
            }
        });
    }

    @Override public void onBackPressed() {
        if (stage.getVisibility() == View.VISIBLE) stage.back();
        else send("k back");
    }

    @Override protected void onDestroy() {
        send("q");
        writer.shutdown();
        unregisterReceiver(receiver);
        speaker.stop();
        stage.release();
        super.onDestroy();
    }

    private int su(String cmd) throws Exception {
        Process p = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
        p.getOutputStream().close();
        collect(p.getInputStream());
        return p.waitFor();
    }

    private void collect(InputStream s) throws IOException {
        BufferedReader r = new BufferedReader(new InputStreamReader(s));
        String l;
        while ((l = r.readLine()) != null) {
            Log.i(TAG, l);
            if (l.startsWith("cheip-event ")) {
                String[] w = l.split(" ");
                if (w.length == 3) event(w[1], w[2]);
                continue;
            }
            String all = lastLog + "\n" + l;
            lastLog = all.length() > 1500 ? all.substring(all.length() - 1500) : all;
        }
    }

    private Thread drain(InputStream s) {
        Thread t = new Thread(() -> {
            try { collect(s); } catch (IOException ignored) { }
        });
        t.start();
        return t;
    }

    /** The system image: inside the APK, or downloaded once and checked. */
    private void fetch(File to) throws Exception {
        if (Arrays.asList(getAssets().list("")).contains("rootfs.bin")) {
            copy("rootfs.bin", to);
            return;
        }
        HttpURLConnection c = (HttpURLConnection) new URL(text("rootfs.url")).openConnection();
        c.setConnectTimeout(30000);
        c.setReadTimeout(60000);
        if (c.getResponseCode() != 200) throw new IOException("Download failed: HTTP " + c.getResponseCode());
        long size = c.getContentLengthLong(), got = 0;
        int shown = -1;
        MessageDigest sum = MessageDigest.getInstance("SHA-256");
        try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                sum.update(buf, 0, n);
                got += n;
                int percent = size > 0 ? (int) (got * 100 / size) : 0;
                if (percent != shown) status("Downloading the system… " + (shown = percent) + "%");
            }
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : sum.digest()) hex.append(String.format("%02x", b & 0xff));
        if (!hex.toString().equals(text("rootfs.sha256"))) {
            to.delete();
            throw new IOException("Downloaded system is damaged. Reopen to try again.");
        }
        status("Installing (takes minutes)…");
    }

    private String text(String asset) throws IOException {
        try (InputStream in = getAssets().open(asset)) {
            return new BufferedReader(new InputStreamReader(in)).readLine().trim();
        }
    }

    private void copy(String asset, File to) throws IOException {
        try (InputStream in = getAssets().open(asset); OutputStream out = new FileOutputStream(to)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static String q(File f) { return "'" + f.getAbsolutePath().replace("'", "'\\''") + "'"; }

    private void status(String s) {
        synchronized (screen) {
            screen.bitmap = null;
            screen.text = s;
        }
        screen.postInvalidate();
    }

    private class Screen extends View {
        Bitmap bitmap;
        String text = "";
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        private final Rect dst = new Rect();

        Screen(Context c) { super(c); }

        @Override protected void onDraw(Canvas c) {
            c.drawColor(Color.BLACK);
            synchronized (this) {
                if (bitmap != null) {
                    dst.set(0, 0, getWidth(), getHeight());
                    c.drawBitmap(bitmap, null, dst, paint);
                    return;
                }
            }
            paint.setColor(Color.WHITE);
            paint.setTextSize(36);
            float y = 120, width = getWidth() - 64;
            for (String l : text.split("\n")) {
                // wrap long lines so that errors can be read in full
                do {
                    int n = paint.breakText(l, true, width, null);
                    if (n <= 0) n = l.length();
                    c.drawText(l, 0, n, 32, y, paint);
                    l = l.substring(n);
                    y += 44;
                } while (!l.isEmpty());
            }
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int a = e.getActionMasked();
            int kind = a == MotionEvent.ACTION_DOWN ? 0 : a == MotionEvent.ACTION_MOVE ? 1
                    : a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL ? 2 : -1;
            if (kind >= 0) {
                float s = (float) W / getWidth();
                send("t " + kind + " " + Math.round(e.getX() * s) + " " + Math.round(e.getY() * s));
            }
            return true;
        }
    }
}
