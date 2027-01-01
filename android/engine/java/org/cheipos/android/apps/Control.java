package org.cheipos.android.apps;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.List;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.entity.pm.InstallResult;

/**
 * For broker.sh (root), through the `content` command:
 *   write apk            the next app to install
 *   call install | uninstall PKG
 *   read apps            "package TAB versionCode TAB name" lines
 *   read icon/PKG        a PNG
 */
public final class Control extends ContentProvider {
    // only root and adb's shell: apps inside the engine share its uid and are refused
    private void check() {
        int uid = Binder.getCallingUid();
        if (uid != 0 && uid != 2000) throw new SecurityException("not for apps");
    }

    private File apk() { return new File(getContext().getCacheDir(), "next.apk"); }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        check();
        Bundle out = new Bundle();
        boolean ok = false;
        String msg = "";
        try {
            if ("install".equals(method)) {
                InstallResult r = BlackBoxCore.get().installPackageAsUser(apk(), 0);
                ok = r.success;
                msg = String.valueOf(r.msg);
                apk().delete();
            } else if ("uninstall".equals(method) && arg != null) {
                BlackBoxCore.get().uninstallPackageAsUser(arg, 0);
                ok = true;
            }
        } catch (RuntimeException e) {
            msg = e.toString();
        }
        out.putString("result", ok ? "done" : "failed: " + msg);
        return out;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        check();
        List<String> path = uri.getPathSegments();
        String what = path.isEmpty() ? "" : path.get(0);
        if (what.equals("apk") && mode.startsWith("w")) {
            return ParcelFileDescriptor.open(apk(), ParcelFileDescriptor.MODE_WRITE_ONLY
                    | ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_TRUNCATE);
        }
        File f = new File(getContext().getCacheDir(), "answer");
        try (OutputStream out = new FileOutputStream(f)) {
            if (what.equals("apps")) list(out);
            else if (what.equals("icon") && path.size() == 2) icon(path.get(1), out);
            else throw new FileNotFoundException(uri.toString());
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        }
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    private ApplicationInfo info(PackageInfo p) {
        ApplicationInfo a = p.applicationInfo;
        a.publicSourceDir = a.sourceDir;   // where PackageManager reads names and icons
        return a;
    }

    private void list(OutputStream out) throws IOException {
        Context c = getContext();
        PackageManager pm = c.getPackageManager();
        StringBuilder s = new StringBuilder();
        for (ApplicationInfo a : BlackBoxCore.get().getInstalledApplications(0, 0)) {
            PackageInfo p = pm.getPackageArchiveInfo(a.sourceDir, 0);
            if (p == null) continue;
            String name = info(p).loadLabel(pm).toString().replaceAll("[\\t\\r\\n]", " ");
            s.append(a.packageName).append('\t').append(p.getLongVersionCode()).append('\t').append(name).append('\n');
        }
        out.write(s.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void icon(String pkg, OutputStream out) throws IOException {
        PackageManager pm = getContext().getPackageManager();
        for (ApplicationInfo a : BlackBoxCore.get().getInstalledApplications(0, 0)) {
            if (!a.packageName.equals(pkg)) continue;
            PackageInfo p = pm.getPackageArchiveInfo(a.sourceDir, 0);
            if (p == null) break;
            Drawable d = info(p).loadIcon(pm);
            Bitmap b = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888);
            d.setBounds(0, 0, 192, 192);
            d.draw(new Canvas(b));
            b.compress(Bitmap.CompressFormat.PNG, 100, out);
            return;
        }
        throw new FileNotFoundException(pkg);
    }

    @Override public boolean onCreate() { return true; }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
