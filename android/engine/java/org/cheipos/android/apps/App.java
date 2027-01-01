package org.cheipos.android.apps;

import android.app.Application;
import android.content.Context;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.configuration.ClientConfiguration;

public final class App extends Application {
    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        BlackBoxCore.get().doAttachBaseContext(base, new ClientConfiguration() {
            @Override public String getHostPackageName() { return base.getPackageName(); }
            @Override public boolean isEnableLauncherActivity() { return false; }
            @Override public boolean isHideRoot() { return true; }
            @Override public String getLogSenderChatId() { return ""; }
        });
    }

    @Override public void onCreate() {
        super.onCreate();
        BlackBoxCore.get().doCreate();
    }
}
