package org.cheipos.android.apps;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

import top.niunaijun.blackbox.BlackBoxCore;

/** Sits on the display inside the Cheip OS window and starts an app there. */
public final class Open extends Activity {
    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        open(getIntent());
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        open(i);
    }

    private void open(Intent i) {
        String pkg = i.getStringExtra("pkg");
        if (pkg == null) return;
        Stage.set(this, getWindowManager().getDefaultDisplay().getDisplayId());
        new Thread(() -> BlackBoxCore.get().launchApk(pkg, 0)).start();
    }
}
