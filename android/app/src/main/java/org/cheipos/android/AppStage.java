package org.cheipos.android;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.view.PixelCopy;
import android.view.Surface;
import android.graphics.Color;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.util.Log;
import android.view.*;
import android.widget.LinearLayout;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * The inside of the cage: a virtual display drawn in cheipOS's own window.
 * Android apps are started on it, so they never take over the phone's screen.
 */
@SuppressLint("ViewConstructor")
final class AppStage extends LinearLayout implements SurfaceHolder.Callback {
    private static final String TAG = "CheipOS";
    private static final int BACK = 0, HOME = 1, RECENTS = 2;
    // height of the status bar, as the shell's: out of 720 across
    private static final int STATUS_ROWS = 64;
    // public, own content only, touch, close its apps when it goes away
    private static final int FLAGS = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
            | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY | 1 << 6 | 1 << 8;

    private final SurfaceView surface;
    private View status;
    private final Runnable home;
    private final Consumer<String> shell;
    private LinearLayout bar;
    private boolean turned;
    private int navColor = 0xFF141414;
    private int topColor = 0xFF141414;
    private boolean gestures;
    private int edge;
    private float downX, downY;
    private final Runnable sample = this::sample;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private VirtualDisplay display;
    private volatile OutputStream injector;
    private Process process;
    private String waiting;
    private boolean ready;

    AppStage(Context c, Runnable home, Consumer<String> shell) {
        super(c);
        this.home = home;
        this.shell = shell;
        setOrientation(VERTICAL);
        setBackgroundColor(Color.BLACK);
        float dp = getResources().getDisplayMetrics().density;
        // a status bar in the app's own colour, so it reads as see-through
        View status = new View(c) {
            private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

            @Override protected void onDraw(Canvas canvas) {
                float u = getResources().getDisplayMetrics().density;
                p.setColor(Color.luminance(topColor) > 0.5f ? 0xFF1F1F1F : 0xFFFFFFFF);
                p.setTextSize(14 * u);
                p.setFakeBoldText(true);
                float y = getHeight() / 2f - (p.ascent() + p.descent()) / 2;
                p.setTextAlign(Paint.Align.LEFT);
                canvas.drawText(android.text.format.DateFormat.getTimeFormat(getContext()).format(new java.util.Date()), 20 * u, y, p);
                p.setTextAlign(Paint.Align.RIGHT);
                int battery = getContext().getSystemService(android.os.BatteryManager.class)
                        .getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY);
                canvas.drawText(battery + "%", getWidth() - 20 * u, y, p);
            }

            @Override protected void onMeasure(int w, int h) {
                int width = MeasureSpec.getSize(w);
                setMeasuredDimension(width, width * STATUS_ROWS / 720);
            }
        };
        status.setBackgroundColor(topColor);
        addView(status);
        this.status = status;
        surface = new SurfaceView(c);
        surface.getHolder().addCallback(this);
        surface.setOnTouchListener((v, e) -> {
            // Android's back gesture is off here: a swipe in from a side is ours
            if (gestures) {
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    edge = e.getX() < 20 * dp ? 1 : e.getX() > v.getWidth() - 20 * dp ? -1 : 0;
                    downX = e.getX();
                }
                if (edge != 0) {
                    if (e.getActionMasked() == MotionEvent.ACTION_UP && (e.getX() - downX) * edge > 48 * dp) {
                        shell.accept("h");
                        back();
                    }
                    return true;
                }
            }
            touch(e);
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                downX = e.getX();
                downY = e.getY();
            } else if (e.getActionMasked() == MotionEvent.ACTION_UP
                    && Math.hypot(e.getX() - downX, e.getY() - downY) < 12 * dp) {
                shell.accept("h");
            }
            return true; });
        addView(surface, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1));
        bar = new LinearLayout(c);
        bar.setBackgroundColor(navColor);
        bar.addView(button(c, BACK, () -> { shell.accept("h"); back(); }), new LayoutParams(0, LayoutParams.MATCH_PARENT, 1));
        bar.addView(button(c, HOME, () -> { shell.accept("h"); home.run(); }), new LayoutParams(0, LayoutParams.MATCH_PARENT, 1));
        bar.addView(button(c, RECENTS, () -> { shell.accept("h"); home.run(); shell.accept("k recents"); }),
                new LayoutParams(0, LayoutParams.MATCH_PARENT, 1));
        addView(bar, new LayoutParams(LayoutParams.MATCH_PARENT, Math.round(48 * dp)));
    }

    /** The shell's three navigation icons. */
    private View button(Context c, int kind, Runnable action) {
        View v = new View(c) {
            private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

            @Override protected void onDraw(Canvas canvas) {
                float u = getResources().getDisplayMetrics().density;
                float x = getWidth() / 2f, y = getHeight() / 2f;
                p.setColor(Color.luminance(navColor) > 0.5f ? 0xFF1F1F1F : 0xFFE3E3E3);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(2.5f * u);
                p.setStrokeJoin(Paint.Join.ROUND);
                p.setStrokeCap(Paint.Cap.ROUND);
                if (kind == BACK) {
                    canvas.drawLine(x + 3 * u, y - 6 * u, x - 3 * u, y, p);
                    canvas.drawLine(x - 3 * u, y, x + 3 * u, y + 6 * u, p);
                } else if (kind == HOME) {
                    canvas.drawCircle(x, y, 8 * u, p);
                } else {
                    canvas.drawRoundRect(x - 7 * u, y - 3 * u, x + 3 * u, y + 7 * u, 2 * u, 2 * u, p);
                    p.setAlpha(140);
                    canvas.drawRoundRect(x - 3 * u, y - 7 * u, x + 7 * u, y + 3 * u, 2 * u, 2 * u, p);
                }
            }
        };
        v.setOnClickListener(x -> action.run());
        return v;
    }

    /** Takes the colour of one row of the app. */
    private void colour(Surface s, int y, java.util.function.IntConsumer use) {
        Bitmap row = Bitmap.createBitmap(9, 1, Bitmap.Config.ARGB_8888);
        PixelCopy.request(s, new Rect(0, y, surface.getWidth(), y + 2), row, result -> {
            if (result != PixelCopy.SUCCESS) return;
            int[] px = new int[9];
            row.getPixels(px, 0, 9, 0, 0, 9, 1);
            // the middle value: one odd pixel does not decide
            Arrays.sort(px);
            use.accept(px[4] | 0xFF000000);
        }, getHandler());
    }

    /** The bars take the colour of the app's edges, like Android's do. */
    private void sample() {
        removeCallbacks(sample);
        if (getVisibility() != VISIBLE || !isAttachedToWindow()) return;
        Surface s = surface.getHolder().getSurface();
        if (ready && s.isValid() && surface.getWidth() > 0 && surface.getHeight() > 4) {
            colour(s, surface.getHeight() - 3, color -> {
                if (color == navColor) return;
                navColor = color;
                bar.setBackgroundColor(color);
                for (int i = 0; i < bar.getChildCount(); i++) bar.getChildAt(i).invalidate();
            });
            colour(s, 1, color -> {
                topColor = color;
                status.setBackgroundColor(color);
            });
        }
        status.invalidate();
        postDelayed(sample, 500);
    }

    /** Gesture phones get the shell's pill instead of three buttons. */
    void buttons(boolean three) {
        if (three) return;
        gestures = true;
        bar.removeAllViews();
        View pill = new View(getContext()) {
            private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            private float x0, y0;
            private long at;

            @Override protected void onDraw(Canvas canvas) {
                float u = getResources().getDisplayMetrics().density;
                float x = getWidth() / 2f, y = getHeight() / 2f;
                p.setColor(Color.luminance(navColor) > 0.5f ? 0x99000000 : 0x99FFFFFF);
                canvas.drawRoundRect(x - 54 * u, y - 2.5f * u, x + 54 * u, y + 2.5f * u, 3 * u, 3 * u, p);
            }

            @SuppressLint("ClickableViewAccessibility")
            @Override public boolean onTouchEvent(MotionEvent e) {
                float u = getResources().getDisplayMetrics().density;
                if (e.getAction() == MotionEvent.ACTION_DOWN) {
                    x0 = e.getRawX();
                    y0 = e.getRawY();
                    at = e.getEventTime();
                } else if (e.getAction() == MotionEvent.ACTION_UP) {
                    float dx = e.getRawX() - x0, up = y0 - e.getRawY();
                    // to the middle, or up and held: recent apps
                    if (up > 200 * u || up > 30 * u && e.getEventTime() - at > 350) {
                        home.run();
                        shell.accept("k recents");
                    } else if (up > 30 * u) {    // a short swipe: home
                        home.run();
                    } else if (Math.abs(dx) > 70 * u) {
                        home.run();
                        shell.accept("k prev");
                    }
                }
                return true;
            }
        };
        bar.addView(pill, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        LayoutParams small = (LayoutParams) bar.getLayoutParams();
        small.height = Math.round(28 * getResources().getDisplayMetrics().density);
        bar.setLayoutParams(small);
    }

    /** With the shell turned, the top of its frame is not its status bar. */
    void rotated(boolean turned) {
        this.turned = turned;
        status.setVisibility(turned ? GONE : VISIBLE);
    }

    /** Shows the stage and opens an app of the engine on its display. */
    void open(String pkg) {
        setVisibility(VISIBLE);
        status.invalidate();
        post(sample);
        waiting = "am start -n io.github.ibralyam.cheipos.apps/org.cheipos.android.apps.Open --es pkg " + Root.quote(pkg) + " --display ";
        if (ready) launch();
    }

    private void launch() {
        if (waiting == null || display == null) return;
        String command = waiting + display.getDisplay().getDisplayId();
        waiting = null;
        io.execute(() -> Root.run(command));
    }

    void back() {
        send("k " + KeyEvent.KEYCODE_BACK);
        postDelayed(this::leaveIfEmpty, 700);
    }

    /** Back out of an app's first page leaves its display empty: go home. */
    private void leaveIfEmpty() {
        if (display == null || getVisibility() != VISIBLE) return;
        String command = "dumpsys activity activities | awk '/^Display #/{on=($2==\"#"
                + display.getDisplay().getDisplayId() + "\")} on && /\\* Hist/{print; exit}'";
        new Thread(() -> {
            try {
                Process p = Root.start(command);
                p.getOutputStream().close();
                String top = new BufferedReader(new InputStreamReader(p.getInputStream())).readLine();
                if (p.waitFor() == 0 && (top == null || top.contains("org.cheipos.android.apps.Open"))) post(home);
            } catch (IOException | InterruptedException e) {
                Log.w(TAG, "back", e);
            }
        }).start();
    }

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
