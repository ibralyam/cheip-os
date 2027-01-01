package org.cheipos.android.apps;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

import java.io.File;

import top.niunaijun.blackbox.BlackBoxCore;

/** Sits on the display inside the cheipOS window and starts an app there. */
public final class Open extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        open(getIntent());
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        open(i);
    }

    private static void runnable(File f) {
        File[] inside = f.listFiles();
        if (inside != null) {
            for (File c : inside) runnable(c);
        } else if (f.isFile()) {
            f.setExecutable(true, false);
        }
    }

    private void open(Intent i) {
        String pkg = i.getStringExtra("pkg");
        if (pkg == null) return;
        Stage.set(this, getWindowManager().getDefaultDisplay().getDisplayId());
        new Thread(() -> {
            // some apps run a program from their own libraries (chess engines)
            runnable(new File(getDataDir(), "blackbox/data/app/" + pkg + "/lib"));
            BlackBoxCore.get().launchApk(pkg, 0);
        }).start();
    }
}
