package org.cheipos.android;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Log;

import java.io.IOException;
import java.io.InputStream;

/** Plays what Cheip OS plays: PulseAudio in the chroot writes into a pipe. */
final class Speaker {
    private static final String PIPE = "/data/local/cheipos/audio/pcm";
    private static final int RATE = 48000;
    private volatile boolean stopped;
    private Process process;

    void start() {
        new Thread(this::play, "speaker").start();
    }

    private void play() {
        AudioTrack track = null;
        try {
            process = Root.start("exec cat " + PIPE);
            int size = Math.max(AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT), 16384);
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                    .setBufferSizeInBytes(size)
                    .build();
            track.play();
            InputStream in = process.getInputStream();
            byte[] buf = new byte[4096];
            int have = 0, n;
            while (!stopped && (n = in.read(buf, have, buf.length - have)) >= 0) {
                have += n;
                int whole = have & ~3;
                track.write(buf, 0, whole);
                System.arraycopy(buf, whole, buf, 0, have - whole);
                have -= whole;
            }
        } catch (IOException | RuntimeException e) {
            Log.w("CheipOS", "speaker", e);
        } finally {
            if (track != null) track.release();
        }
    }

    void stop() {
        stopped = true;
        if (process != null) process.destroy();
    }
}
