package org.cheipos.android;

import android.os.IBinder;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;

/**
 * Runs as root through app_process: sends the touches and keys read from stdin
 * to the display where the apps of the cage are shown.
 *   m action count (id x y)*     a touch
 *   k keycode                    a key press
 */
public final class Injector {
    private Injector() { }

    public static void main(String[] args) throws Exception {
        int display = Integer.parseInt(args[0]);
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "input");
        Object manager = Class.forName("android.hardware.input.IInputManager$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, binder);
        Method inject = manager.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
        Method setDisplay = InputEvent.class.getMethod("setDisplayId", int.class);
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
        long down = 0;
        String line;
        while ((line = in.readLine()) != null) {
            try {
                String[] a = line.split(" ");
                long now = SystemClock.uptimeMillis();
                if (a[0].equals("k")) {
                    int code = Integer.parseInt(a[1]);
                    for (int action : new int[] {KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP}) {
                        KeyEvent e = new KeyEvent(now, now, action, code, 0, 0, -1, 0,
                                KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD);
                        setDisplay.invoke(e, display);
                        inject.invoke(manager, e, 0);
                    }
                    continue;
                }
                int action = Integer.parseInt(a[1]);
                int count = Integer.parseInt(a[2]);
                MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[count];
                MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[count];
                for (int i = 0; i < count; i++) {
                    props[i] = new MotionEvent.PointerProperties();
                    props[i].id = Integer.parseInt(a[3 + i * 3]);
                    props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
                    coords[i] = new MotionEvent.PointerCoords();
                    coords[i].x = Float.parseFloat(a[4 + i * 3]);
                    coords[i].y = Float.parseFloat(a[5 + i * 3]);
                    coords[i].pressure = 1;
                    coords[i].size = 1;
                }
                if (action == MotionEvent.ACTION_DOWN) down = now;
                MotionEvent e = MotionEvent.obtain(down, now, action, count, props, coords,
                        0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
                setDisplay.invoke(e, display);
                inject.invoke(manager, e, 0);
                e.recycle();
            } catch (Exception e) {
                System.err.println("injector: " + e);
            }
        }
        System.exit(0);
    }
}
