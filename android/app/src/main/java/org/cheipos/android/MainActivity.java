package org.cheipos.android;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;

import java.io.*;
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
    private Process events;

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
            for (String n : new String[] {"install.sh", "start.sh", "broker.sh", "guest.sh", "session.sh", "engine.apk", "version"}) copy(n, new File(dir, n));
            // the big rootfs is unpacked only when the version changed
            if (su("cmp -s " + q(new File(dir, "version")) + " /data/local/cheipos/version") != 0) {
                status("Installing (takes minutes)…");
                copy("rootfs.bin", new File(dir, "rootfs.bin"));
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
            status("Cheip OS stopped (code " + code + "):\n" + lastLog);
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

    /** What broker.sh wants done at once, one line each. */
    private void events() {
        try {
            events = Root.start("exec cat /data/local/cheipos/run/events");
            BufferedReader r = new BufferedReader(new InputStreamReader(events.getInputStream()));
            String l;
            while ((l = r.readLine()) != null) {
                if (l.startsWith("torch ")) torch(l.endsWith("1"));
            }
        } catch (IOException e) {
            Log.w(TAG, "events", e);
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
            if (first) {
                speaker.start();
                new Thread(this::events, "events").start();
            }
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
        if (events != null) events.destroy();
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
