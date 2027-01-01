package org.cheipos.android.apps;

import android.app.ActivityOptions;
import android.content.Context;
import android.os.Bundle;

import java.io.*;

/** Which display the apps go to. A file: Open and the engine's server are
 *  different processes. build.sh also copies this class into the engine. */
public final class Stage {
    private Stage() { }

    static void set(Context c, int display) {
        try (Writer w = new FileWriter(new File(c.getFilesDir(), "display"))) {
            w.write(Integer.toString(display));
        } catch (IOException ignored) { }
    }

    public static Bundle options(Context c) {
        ActivityOptions o = ActivityOptions.makeBasic();
        try (BufferedReader r = new BufferedReader(new FileReader(new File(c.getFilesDir(), "display")))) {
            o.setLaunchDisplayId(Integer.parseInt(r.readLine().trim()));
        } catch (IOException | RuntimeException ignored) { }
        return o.toBundle();
    }
}
