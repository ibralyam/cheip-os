package org.cheipos.android;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Process;
import android.os.UserHandle;
import android.util.Log;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/** The apps of the cage (an Android profile of its own), for the shell's home. */
final class AppList {
    private final Context context;

    AppList(Context c) { context = c; }

    /** The profile broker.sh made, or the main user when it could not. */
    int cage() {
        try (BufferedReader r = new BufferedReader(new FileReader(new File(context.getFilesDir(), "cage")))) {
            return Integer.parseInt(r.readLine().trim());
        } catch (IOException | RuntimeException e) {
            return Process.myUserHandle().hashCode();
        }
    }

    private UserHandle handle(int user) {
        for (UserHandle h : context.getSystemService(LauncherApps.class).getProfiles()) {
            if (h.hashCode() == user) return h; // a UserHandle's hash is its id
        }
        return null;
    }

    /** The activity that opens an app of the cage, or null. */
    ComponentName activity(String pkg) {
        UserHandle user = handle(cage());
        if (user == null) return null;
        for (LauncherActivityInfo a : context.getSystemService(LauncherApps.class).getActivityList(pkg, user)) {
            return a.getComponentName();
        }
        return null;
    }

    synchronized void write() {
        UserHandle user = handle(cage());
        File files = context.getFilesDir();
        File icons = new File(files, "icons");
        icons.mkdirs();
        StringBuilder list = new StringBuilder();
        Set<String> seen = new HashSet<>();
        if (user != null) {
            for (LauncherActivityInfo a : context.getSystemService(LauncherApps.class).getActivityList(null, user)) {
                String p = a.getComponentName().getPackageName();
                boolean system = (a.getApplicationInfo().flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                if (system || p.equals(context.getPackageName()) || !seen.add(p)) continue;
                list.append(p).append('\t').append(a.getLabel().toString().replaceAll("[\\t\\r\\n]", " ")).append('\n');
                Bitmap icon = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888);
                Drawable d = a.getIcon(0);
                d.setBounds(0, 0, 192, 192);
                d.draw(new Canvas(icon));
                try (OutputStream out = new FileOutputStream(new File(icons, p + ".png"))) {
                    icon.compress(Bitmap.CompressFormat.PNG, 100, out);
                } catch (IOException e) {
                    Log.w("CheipOS", "icon " + p, e);
                }
            }
        }
        try {
            text(new File(files, "apps.tsv"), list.toString());
            // written last: broker.sh reads the list when this changes
            text(new File(files, "apps.stamp"), Long.toString(System.nanoTime()));
        } catch (IOException e) {
            Log.w("CheipOS", "apps", e);
        }
    }

    private static void text(File f, String s) throws IOException {
        try (OutputStream out = new FileOutputStream(f)) {
            out.write(s.getBytes(StandardCharsets.UTF_8));
        }
    }
}
