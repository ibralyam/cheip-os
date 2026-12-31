package org.cheipos.android;

import android.util.Log;

import java.io.*;
import java.nio.charset.StandardCharsets;

/** Commands through su. */
final class Root {
    private static final String TAG = "CheipOS";

    private Root() { }

    static String quote(String s) { return "'" + s.replace("'", "'\\''") + "'"; }

    static Process start(String command) throws IOException {
        return new ProcessBuilder("su", "-c", command).start();
    }

    /** Runs a command; its output goes to the log. */
    static int run(String command) {
        try {
            Process p = new ProcessBuilder("su", "-c", command).redirectErrorStream(true).start();
            p.getOutputStream().close();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String l;
                while ((l = r.readLine()) != null) Log.i(TAG, l);
            }
            return p.waitFor();
        } catch (IOException | InterruptedException e) {
            Log.w(TAG, command, e);
            return -1;
        }
    }
}
