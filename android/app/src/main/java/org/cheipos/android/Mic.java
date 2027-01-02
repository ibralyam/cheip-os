package org.cheipos.android;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.util.Log;

import java.io.IOException;
import java.io.OutputStream;

/** The phone's microphone into PulseAudio's pipe, only while something records. */
final class Mic {
    private static final String PIPE = "/data/local/cheipos/audio/mic";
    private static final int RATE = 48000;
    private volatile Thread thread;

    @SuppressLint("MissingPermission")
    synchronized void start() {
        if (thread != null) return;
        thread = new Thread(() -> {
            Process p = null;
            AudioRecord record = null;
            try {
                // only into the pipe PulseAudio made, never into a new file
                p = Root.start("[ -p " + PIPE + " ] && exec cat > " + PIPE);
                int size = Math.max(AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT), 16384);
                record = new AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, size);
                record.startRecording();
                OutputStream out = p.getOutputStream();
                byte[] buf = new byte[4096];
                while (thread == Thread.currentThread()) {
                    int n = record.read(buf, 0, buf.length);
                    if (n <= 0) break;
                    out.write(buf, 0, n);
                    out.flush();
                }
            } catch (IOException | RuntimeException e) {
                Log.w("CheipOS", "microphone", e);
            } finally {
                if (record != null) record.release();
                if (p != null) p.destroy();
            }
        }, "mic");
        thread.start();
    }

    synchronized void stop() {
        thread = null;
    }
}
