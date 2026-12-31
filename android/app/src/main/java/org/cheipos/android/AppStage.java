package org.cheipos.android;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Color;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.util.Log;
import android.view.*;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The inside of the cage: a virtual display drawn in Cheip OS's own window.
 * Android apps are started on it, so they never take over the phone's screen.
 */
@SuppressLint("ViewConstructor")
final class AppStage extends LinearLayout implements SurfaceHolder.Callback {
    private static final String TAG = "CheipOS";
    // public, own content only, touch, close its apps when it goes away
    private static final int FLAGS = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
            | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY | 1 << 6 | 1 << 8;

    private final SurfaceView surface;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private VirtualDisplay display;
    private volatile OutputStream injector;
    private Process process;
    private String waiting;
    private boolean ready;

    AppStage(Context c, Runnable home) {
        super(c);
        setOrientation(VERTICAL);
        setBackgroundColor(Color.BLACK);
        surface = new SurfaceView(c);
        surface.getHolder().addCallback(this);
        surface.setOnTouchListener((v, e) -> { touch(e); return true; });
        addView(surface, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1));
        LinearLayout bar = new LinearLayout(c);
        bar.addView(button("‹  Back", this::back), new LayoutParams(0, LayoutParams.MATCH_PARENT, 1));
        bar.addView(button("Cheip OS", home), new LayoutParams(0, LayoutParams.MATCH_PARENT, 1));
        addView(bar, new LayoutParams(LayoutParams.MATCH_PARENT, Math.round(48 * getResources().getDisplayMetrics().density)));
    }

    private TextView button(String text, Runnable action) {
        TextView t = new TextView(getContext());
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setTextSize(16);
        t.setGravity(Gravity.CENTER);
        t.setOnClickListener(v -> action.run());
        return t;
    }

    /** Shows the stage and starts the app (a component name) of an Android user. */
    void open(int user, String component) {
        setVisibility(VISIBLE);
        waiting = "am start --user " + user + " -f 0x10008000 -n " + Root.quote(component) + " --display ";
        if (ready) launch();
    }

    private void launch() {
        if (waiting == null || display == null) return;
        String command = waiting + display.getDisplay().getDisplayId();
        waiting = null;
        io.execute(() -> Root.run(command));
    }

    void back() { send("k " + KeyEvent.KEYCODE_BACK); }

    @Override public void surfaceCreated(SurfaceHolder h) { }

    @Override public void surfaceChanged(SurfaceHolder h, int format, int width, int height) {
        int dpi = getResources().getDisplayMetrics().densityDpi;
        if (display == null) {
            DisplayManager dm = getContext().getSystemService(DisplayManager.class);
            display = dm.createVirtualDisplay("cheipos", width, height, dpi, h.getSurface(), FLAGS);
            startInjector(display.getDisplay().getDisplayId());
        } else {
            display.resize(width, height, dpi);
            display.setSurface(h.getSurface());
        }
        ready = true;
        launch();
    }

    @Override public void surfaceDestroyed(SurfaceHolder h) {
        ready = false;
        // the apps keep running in the cage
        if (display != null) display.setSurface(null);
    }

    private void startInjector(int id) {
        try {
            String apk = getContext().getApplicationInfo().sourceDir;
            process = Root.start("CLASSPATH=" + Root.quote(apk) + " exec app_process /system/bin "
                    + Injector.class.getName() + " " + id + " >/dev/null 2>&1");
            injector = process.getOutputStream();
        } catch (IOException e) {
            Log.w(TAG, "injector", e);
        }
    }

    private void touch(MotionEvent e) {
        StringBuilder b = new StringBuilder("m ").append(e.getAction()).append(' ').append(e.getPointerCount());
        for (int i = 0; i < e.getPointerCount(); i++) {
            b.append(' ').append(e.getPointerId(i)).append(' ').append(e.getX(i)).append(' ').append(e.getY(i));
        }
        send(b.toString());
    }

    private void send(String line) {
        if (io.isShutdown()) return;
        io.execute(() -> {
            try {
                if (injector == null) return;
                injector.write((line + "\n").getBytes(StandardCharsets.US_ASCII));
                injector.flush();
            } catch (IOException e) {
                Log.w(TAG, "touch", e);
            }
        });
    }

    void release() {
        io.shutdown();
        if (process != null) process.destroy();
        if (display != null) display.release();
    }
}
