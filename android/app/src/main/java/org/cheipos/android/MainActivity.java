package org.cheipos.android;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.database.ContentObserver;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.os.Looper;
import android.os.Handler;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowInsetsController;
import android.view.KeyEvent;
import android.telephony.TelephonyManager;
import android.telephony.SignalStrength;
import android.provider.Settings;
import android.media.AudioManager;
import android.os.PowerManager;
import android.view.OrientationEventListener;
import android.os.VibrationEffect;
import android.os.Vibrator;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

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
    private final Mic mic = new Mic();
    private Cam cam;
    private final AtomicBoolean frameWaiting = new AtomicBoolean();
    private final Handler clock = new Handler(Looper.getMainLooper());
    private boolean wantsAccel, wantsMic;
    // the preview the shell has open, to bring back after a pause
    private String previewing;
    private Runnable afterPermission;
    private long buzzed;
    private volatile boolean touching;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        screen = new Screen(this);
        stage = new AppStage(this, this::leaveStage, this::send);
        stage.setVisibility(View.GONE);
        FrameLayout root = new FrameLayout(this);
        root.addView(screen);
        root.addView(stage);
        setContentView(root);
        current = this;
        // frames are dropped, never queued, when the shell is busy
        orientation = new OrientationEventListener(this) {
            @Override public void onOrientationChanged(int angle) {
                if (angle == ORIENTATION_UNKNOWN) return;
                // only when clearly on one side
                int off = angle % 90;
                if (off > 30 && off < 60) return;
                held = (360 - ((angle + 45) / 90 % 4) * 90) % 360;
                turn(false);
            }
        };
        turn(false);
        cam = new Cam(this, f -> {
            if (!touching && frameWaiting.compareAndSet(false, true)) {
                send("j " + f);
                writer.execute(() -> frameWaiting.set(false));
            }
        }, photo -> send("J " + photo));
        banner();
        listen();
        immersive();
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
            for (String n : new String[] {"install.sh", "start.sh", "broker.sh", "guest.sh", "session.sh", "radios.sh", "engine.apk", "version"}) copy(n, new File(dir, n));
            radios("enter");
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
                if (OPEN.equals(i.getAction()) && pkg != null) {
                    stage.open(pkg);
                    navigation();
                }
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
        if ("home".equals(what)) {
            shellHome = "1".equals(value);
            runOnUiThread(this::navigation);
        } else if ("torch".equals(what)) {
            torch("1".equals(value));
        } else if ("camera".equals(what)) {
            previewing = "off".equals(value) ? null : value;
            if (previewing == null) cam.stop();
            else withPermission(() -> cam.preview(value), () -> { }, Manifest.permission.CAMERA);
        } else if ("record".equals(what)) {
            int at = value.indexOf(':');
            withPermission(() -> cam.record(value.substring(0, at), Integer.parseInt(value.substring(at + 1))), () -> { },
                    Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO);
        } else if ("still".equals(what)) {
            // "<camera>:<flash>"
            withPermission(() -> cam.photo(value.substring(0, value.indexOf(':')), value.endsWith(":1")), () -> send("J"),
                    Manifest.permission.CAMERA);
        } else if ("mic".equals(what)) {
            wantsMic = !"0".equals(value);
            if (!wantsMic) mic.stop();
            else withPermission(mic::start, () -> { }, Manifest.permission.RECORD_AUDIO);
        } else if ("accel".equals(what)) {
            wantsAccel = "1".equals(value);
            runOnUiThread(this::accelerometer);
        } else if ("rotate".equals(what)) {
            runOnUiThread(() -> stage.rotated(!"0".equals(value)));
        } else if ("vibrate".equals(what)) {
            // one tap can ask twice (the control and the screen)
            if (SystemClock.elapsedRealtime() - buzzed < 80) return;
            buzzed = SystemClock.elapsedRealtime();
            try {
                int ms = Math.max(1, Math.min(2000, Integer.parseInt(value)));
                // a few milliseconds are not felt on many motors
                getSystemService(Vibrator.class).vibrate(ms < 40
                        ? VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
                        : VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
            } catch (NumberFormatException ignored) { }
        } else if ("zoom".equals(what)) {
            cam.zoom(Float.parseFloat(value));
        } else if ("alive".equals(what)) {
            alive = SystemClock.elapsedRealtime();
        } else if ("brightness".equals(what)) {
            // the phone's own slider: both show the same level
            try {
                float f = Math.max(0.02f, Math.min(1f, Float.parseFloat(value)));
                int raw = Math.max(1, Math.round(linear(f) * brightest()));
                written = raw;
                root.execute(() -> Root.run("settings put system screen_brightness " + raw));
            } catch (NumberFormatException e) {
                Log.w(TAG, "brightness", e);
            }
        }
    }

    // Android's slider is not linear: the curve it uses (BrightnessUtils)
    private static float linear(float slider) {
        double v = slider <= 0.5 ? Math.pow(slider / 0.5, 2) : Math.exp((slider - 0.55991073) / 0.17883277) + 0.28466892;
        return (float) Math.max(0, Math.min(1, v / 12));
    }

    private static float slider(float linear) {
        double v = linear * 12;
        return (float) (v <= 1 ? Math.sqrt(v) * 0.5 : 0.17883277 * Math.log(v - 0.28466892) + 0.55991073);
    }

    private static int brightest() {
        int id = Resources.getSystem().getIdentifier("config_screenBrightnessSettingMaximum", "integer", "android");
        return id == 0 ? 255 : Resources.getSystem().getInteger(id);
    }

    private volatile int written = -1;

    private void tellBrightness() {
        int raw = Settings.System.getInt(getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, -1);
        // not our own write coming back
        if (raw < 0 || Math.abs(raw - written) <= 1) return;
        written = -1;
        send(String.format(Locale.ROOT, "b %.3f", slider((float) raw / brightest())));
    }

    private final ContentObserver brightness = new ContentObserver(new Handler(Looper.getMainLooper())) {
        @Override public void onChange(boolean self) { tellBrightness(); }
    };

    private long alive;

    /** A stuck shell must not keep Android's gestures off. */
    private final Runnable watch = new Runnable() {
        @Override public void run() {
            navigation();
            // Android's screen timeout rules, except over the camera and Android apps
            if (previewing != null || stage.getVisibility() == View.VISIBLE) {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } else {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
            clock.postDelayed(this, 2000);
        }
    };

    /** No Android bar over cheipOS: it draws its own. */
    private void immersive() {
        WindowInsetsController c = getWindow().getInsetsController();
        if (c == null) return;
        c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        c.hide(WindowInsets.Type.systemBars());
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) immersive();
    }

    /** Volume keys: cheipOS shows its panel, Android's stays hidden. */
    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) return super.dispatchKeyEvent(e);
        if (e.getAction() == KeyEvent.ACTION_DOWN) {
            boolean up = code == KeyEvent.KEYCODE_VOLUME_UP;
            getSystemService(AudioManager.class).adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    up ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER, 0);
            send(up ? "k volup" : "k voldown");
        }
        return true;
    }

    /** Whether the phone itself is set to gesture navigation. */
    private boolean gestures() {
        return Settings.Secure.getInt(getContentResolver(), "navigation_mode", 0) == 2;
    }

    /** The SIM as Android sees it: ready, signal, operator. No permission needed. */
    private void sim() {
        TelephonyManager t = getSystemService(TelephonyManager.class);
        boolean ready = t.getSimState() == TelephonyManager.SIM_STATE_READY;
        int level = 0;
        try {
            SignalStrength s = t.getSignalStrength();
            if (s != null) level = s.getLevel() * 25;
        } catch (SecurityException e) {
            Log.w(TAG, "signal", e);
        }
        send("s " + (ready ? 1 : 0) + " " + level + " " + t.getNetworkOperatorName().replace('\n', ' '));
    }

    private boolean shellHome, gestureNav, up, blocked;
    // degrees the picture is turned, as the shell counts them
    private volatile int turned;
    private int held;
    private OrientationEventListener orientation;
    private Process keys;
    private final ExecutorService root = Executors.newSingleThreadExecutor();
    private final Runnable powerHeld = () -> send("k powerlong");

    /** Android's gestures work on cheipOS's home screen; elsewhere cheipOS's do. */
    private void navigation() {
        boolean block = resumed && up && gestureNav && SystemClock.elapsedRealtime() - alive < 7000 && !(shellHome && stage.getVisibility() != View.VISIBLE);
        if (block == blocked) return;
        blocked = block;
        radios(block ? "block" : "free");
    }

    /** The phone's orientation: its sensor with auto-rotate, else the locked one. */
    private void turn(boolean tell) {
        int deg = Settings.System.getInt(getContentResolver(), Settings.System.ACCELEROMETER_ROTATION, 0) == 1
                ? held : Settings.System.getInt(getContentResolver(), Settings.System.USER_ROTATION, 0) * 90;
        if (deg == turned && !tell) return;
        turned = deg;
        screen.invalidate();
        if (up) send("o " + deg);
    }

    /** The power button held: Android's menu is off, cheipOS shows its own. */
    private void watchPower() {
        new Thread(() -> {
            try {
                Process p = Root.start("for d in $(getevent -pl 2>/dev/null | awk '/^add device/{d=$NF} /KEY_POWER/{print d}'); do "
                        + "(while :; do getevent -lqc 1 $d || break; done) & done; wait");
                keys = p;
                p.getOutputStream().close();
                BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
                String l;
                while ((l = r.readLine()) != null && keys == p) {
                    if (!l.contains("KEY_POWER")) continue;
                    if (l.contains("DOWN")) clock.postDelayed(powerHeld, 600);
                    else clock.removeCallbacks(powerHeld);
                }
            } catch (IOException e) {
                Log.w(TAG, "power key", e);
            }
        }).start();
    }

    /** Runs `then` with the permissions, asking for them at this first use. */
    private void withPermission(Runnable then, Runnable refused, String... want) {
        runOnUiThread(() -> {
            for (String p : want) {
                if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                    afterPermission = () -> {
                        for (String q : want) {
                            if (checkSelfPermission(q) != PackageManager.PERMISSION_GRANTED) {
                                refused.run();
                                return;
                            }
                        }
                        then.run();
                    };
                    requestPermissions(want, 2);
                    return;
                }
            }
            then.run();
        });
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] granted) {
        Runnable r = afterPermission;
        if (code == 2 && r != null) {
            afterPermission = null;
            r.run();
        }
    }

    /** Gravity for the shell's auto-rotate, only while it asks. */
    private final SensorEventListener gravity = new SensorEventListener() {
        private long at;

        @Override public void onSensorChanged(SensorEvent e) {
            if (SystemClock.elapsedRealtime() - at < 200) return;
            at = SystemClock.elapsedRealtime();
            send(String.format(Locale.ROOT, "a %.2f %.2f %.2f", e.values[0], e.values[1], e.values[2]));
        }

        @Override public void onAccuracyChanged(Sensor s, int accuracy) { }
    };

    private boolean resumed;

    private void accelerometer() {
        SensorManager sm = getSystemService(SensorManager.class);
        sm.unregisterListener(gravity);
        Sensor s = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (wantsAccel && resumed && s != null) sm.registerListener(gravity, s, SensorManager.SENSOR_DELAY_NORMAL);
    }

    /** cheipOS's own memory: the shell, this app and the Android apps inside. */
    private final Runnable memory = new Runnable() {
        @Override public void run() {
            if (input != null) {
                sim();
                turn(false);
                new Thread(() -> measure()).start();
            }
            clock.postDelayed(this, 10000);
        }
    };

    private void measure() {
        try {
            int engine = 0;
            try {
                engine = getPackageManager().getApplicationInfo(getPackageName() + ".apps", 0).uid;
            } catch (PackageManager.NameNotFoundException ignored) { }
            // proportional set size: shared pages are split, not counted twice
            Process p = Root.start("for d in /proc/[0-9]*; do u=; while read -r k v _; do [ \"$k\" = Uid: ] && { u=$v; break; }; done 2>/dev/null <$d/status; "
                    + "case $u in 7777|" + getApplicationInfo().uid + "|" + engine + ") cat $d/smaps_rollup 2>/dev/null;; esac; done | "
                    + "awk '/^Pss:/{s+=$2} END{print int(s/1024)}'");
            p.getOutputStream().close();
            String mb = new BufferedReader(new InputStreamReader(p.getInputStream())).readLine();
            if (mb != null && mb.matches("[0-9]+")) send("r " + mb);
            p.waitFor();
        } catch (IOException | InterruptedException e) {
            Log.w(TAG, "memory", e);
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

    /** Bluetooth and Location go back on leaving, and return on coming back. */
    private void radios(String what) {
        File script = new File(getFilesDir(), "radios.sh");
        if (!script.exists()) return;
        if (!root.isShutdown()) root.execute(() -> Root.run("sh " + q(script) + " " + what));
    }

    @Override protected void onStart() {
        super.onStart();
        radios("enter");
    }

    @Override protected void onStop() {
        // a screen that turns off is not leaving: music keeps playing
        if (getSystemService(PowerManager.class).isInteractive()) radios("leave");
        super.onStop();
    }

    @Override protected void onResume() {
        super.onResume();
        SensorManager sm = getSystemService(SensorManager.class);
        Sensor s = sm.getDefaultSensor(Sensor.TYPE_LIGHT);
        if (s != null) sm.registerListener(light, s, SensorManager.SENSOR_DELAY_NORMAL);
        screen.invalidate();
        resumed = true;
        accelerometer();
        navigation();
        watchPower();
        orientation.enable();
        getContentResolver().registerContentObserver(Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS), false, brightness);
        if (up) tellBrightness();
        clock.removeCallbacks(watch);
        clock.post(watch);
        clock.removeCallbacks(memory);
        clock.post(memory);
        if (previewing != null && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            cam.preview(previewing);
        }
        if (wantsMic && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) mic.start();
    }

    @Override protected void onPause() {
        getSystemService(SensorManager.class).unregisterListener(light);
        resumed = false;
        accelerometer();
        navigation();
        orientation.disable();
        getContentResolver().unregisterContentObserver(brightness);
        clock.removeCallbacks(watch);
        // the screen went off: cheipOS locks too
        if (!getSystemService(PowerManager.class).isInteractive()) send("lock");
        clock.removeCallbacks(powerHeld);
        if (keys != null) keys.destroy();
        keys = null;
        clock.removeCallbacks(memory);
        // no camera and no microphone behind the user's back
        cam.stop();
        mic.stop();
        super.onPause();
    }

    static MainActivity current;

    /** Asked only when the shell's Wi-Fi or Bluetooth is first used. */
    boolean allowed(String... want) {
        for (String p : want) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                runOnUiThread(() -> requestPermissions(want, 1));
                return false;
            }
        }
        return true;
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
        navigation();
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
            if (first) {
                // the shell is up: navigate like the phone does
                boolean buttons = !gestures();
                for (String c : Cam.list(this)) send(c);
                runOnUiThread(() -> {
                    gestureNav = !buttons;
                    up = true;
                    alive = SystemClock.elapsedRealtime();
                    navigation();
                    turn(true);
                    written = -1;
                    tellBrightness();
                });
                send("n " + (buttons ? 1 : 0));
                runOnUiThread(() -> stage.buttons(buttons));
                clock.post(memory);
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
        if (current == this) current = null;
        send("q");
        writer.shutdown();
        root.shutdown();
        unregisterReceiver(receiver);
        speaker.stop();
        mic.stop();
        cam.stop();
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
            if (!l.startsWith("cheip-event ")) log(l);
            if (l.startsWith("cheip-event ")) {
                String[] w = l.split(" ");
                if (w.length == 3) event(w[1], w[2]);
                else if (w.length == 4) event(w[1], w[2] + ":" + w[3]);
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
                if (percent / 5 != shown) {
                    shown = percent / 5;
                    log("get rootfs.bin " + percent + "% (" + (got >> 20) + " MB)");
                }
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

    private static final String[] ART = {
            "   .-####-.",
            " .##'    '#'  _          _        ___  ____",
            " ##          | |__   ___(_)_ __  / _ \\/ ___|",
            " ##      (@) | '_ \\ / _ \\ | '_ \\| | | \\___ \\",
            " ##          | | | |  __/ | |_) | |_| |___) |",
            " '##.    .#. |_| |_|\\___|_| .__/ \\___/|____/",
            "   '-####-'               |_|",
            "              for Android          ~ Ibralyam ~",
            "",
    };

    private void banner() {
        log("device: " + Build.MANUFACTURER + " " + Build.MODEL + " (" + Build.DEVICE + "), Android " + Build.VERSION.RELEASE
                + ", API " + Build.VERSION.SDK_INT);
        log("abi: " + String.join(" ", Build.SUPPORTED_ABIS));
        log("build: " + Build.FINGERPRINT);
    }

    private final long booted = SystemClock.elapsedRealtime();
    private final ArrayDeque<String> console = new ArrayDeque<>();

    /** One more line of the boot log. */
    private void log(String s) {
        synchronized (screen) {
            if (screen.bitmap != null) return;
            for (String l : s.split("\n")) {
                console.add(String.format(Locale.ROOT, "[%8.3f] %s",
                        (SystemClock.elapsedRealtime() - booted) / 1000.0, l));
                while (console.size() > 600) console.removeFirst();
            }
        }
        screen.postInvalidate();
    }

    private void status(String s) {
        synchronized (screen) { screen.bitmap = null; }
        log(s);
    }

    private class Screen extends View {
        Bitmap bitmap;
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
            // the boot log lies the way the phone does
            int deg = turned, w = deg % 180 == 0 ? getWidth() : getHeight(), h = deg % 180 == 0 ? getHeight() : getWidth();
            c.save();
            if (deg == 90) c.translate(getWidth(), 0);
            else if (deg == 180) c.translate(getWidth(), getHeight());
            else if (deg == 270) c.translate(0, getHeight());
            c.rotate(deg);
            paint.setColor(Color.WHITE);
            paint.setTypeface(Typeface.MONOSPACE);
            paint.setTextSize(31);
            float widest = 0;
            for (String l : ART) widest = Math.max(widest, paint.measureText(l));
            if (widest > w - 40) paint.setTextSize(31 * (w - 40) / widest);
            float y = 80;
            // on its side the screen is short: the log keeps most of it
            if (h > ART.length * 34 * 2) {
                for (String l : ART) {
                    c.drawText(l, 20, y, paint);
                    y += paint.getTextSize() * 1.1f;
                }
            }
            paint.setTextSize(24);
            // wrap long lines so that errors can be read in full, newest at the bottom
            List<String> rows = new ArrayList<>();
            synchronized (this) {
                for (String l : console) {
                    do {
                        int n = paint.breakText(l, true, w - 40, null);
                        if (n <= 0) n = l.length();
                        rows.add(l.substring(0, n));
                        l = l.substring(n);
                    } while (!l.isEmpty());
                }
            }
            int fit = Math.max(1, (int) ((h - y - 20) / 29));
            for (String l : rows.subList(Math.max(0, rows.size() - fit), rows.size())) {
                c.drawText(l, 20, y, paint);
                y += 29;
            }
            c.restore();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int a = e.getActionMasked();
            touching = a != MotionEvent.ACTION_UP && a != MotionEvent.ACTION_CANCEL;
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
