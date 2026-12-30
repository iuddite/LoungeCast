package uk.iuddite.loungecast;

import android.annotation.SuppressLint;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.util.Log;

import java.nio.ByteBuffer;

/** Captures what the phone is playing. Fills any gap with silence so the picture is never held up. */
final class SoundPipe {
    private static final int RATE = 48000, FRAME = 1024, BYTES = FRAME * 4;

    private final MediaProjection projection;
    private final StreamServer server;
    private final long t0;
    private volatile boolean running = true;
    private Thread thread;

    SoundPipe(MediaProjection projection, long t0, StreamServer server) {
        this.projection = projection;
        this.t0 = t0;
        this.server = server;
    }

    void start() {
        thread = new Thread(this::run, "sound-pipe");
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
    }

    void stop() {
        running = false;
        if (thread != null) try { thread.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    @SuppressLint("MissingPermission") // The app only asks for sound once the permission is granted.
    private AudioRecord open() {
        AudioRecord r = new AudioRecord.Builder()
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build())
                .setBufferSizeInBytes(BYTES * 8)
                .setAudioPlaybackCaptureConfig(new AudioPlaybackCaptureConfiguration.Builder(projection)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build())
                .build();
        r.startRecording();
        return r;
    }

    private long due() { return (System.nanoTime() - t0) / 1000 * RATE / 1_000_000; }

    private void run() {
        AudioRecord rec = null;
        MediaCodec enc = null;
        try {
            rec = open();
            MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 2);
            f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            f.setInteger(MediaFormat.KEY_BIT_RATE, 160_000);
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, BYTES);
            enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            enc.start();

            byte[] chunk = new byte[BYTES];
            int have = 0, seq = 0;
            long first = due(), fed = first;
            int broken = 0;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (running) {
                int n = rec.read(chunk, have, BYTES - have, AudioRecord.READ_NON_BLOCKING);
                if (n < 0 && ++broken <= 5) {
                    // The sound system restarted, for example when headphones connected.
                    rec.release();
                    Thread.sleep(200);
                    rec = open();
                }
                if (n > 0) have += n;
                long behind = due() - fed;
                boolean emit = have == BYTES;
                if (!emit && behind > RATE / 8) {
                    java.util.Arrays.fill(chunk, have, BYTES, (byte) 0);
                    emit = true;
                }
                if (emit) {
                    have = 0;
                    if (behind > -RATE / 8) {  // otherwise the sound clock ran fast: skip this bit
                        long ms = fed * 1000 / RATE;
                        server.pcm(ms, chunk.clone());
                        int i = enc.dequeueInputBuffer(20_000);
                        if (i >= 0) {
                            ByteBuffer b = enc.getInputBuffer(i);
                            b.clear();
                            b.put(chunk);
                            enc.queueInputBuffer(i, 0, BYTES, fed * 1_000_000 / RATE, 0);
                        }
                        fed += FRAME;
                    }
                }
                int o;
                while ((o = enc.dequeueOutputBuffer(info, 0)) != MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (o < 0) continue;
                    byte[] d = new byte[info.size];
                    ByteBuffer b = enc.getOutputBuffer(o);
                    b.position(info.offset);
                    b.get(d);
                    enc.releaseOutputBuffer(o, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        server.setAudioInit("mp4a.40.2", Fmp4.audioInit(RATE, 2, d));
                    } else if (d.length > 0) {
                        // Snap to whole frames so rounding never opens a gap.
                        long k = Math.round((info.presentationTimeUs * (double) RATE / 1e6 - first) / FRAME);
                        long at = first + Math.max(0, k) * FRAME;
                        server.audio(at * 1000 / RATE, Fmp4.fragment(++seq, at, FRAME, true, d));
                    }
                }
                if (n <= 0) Thread.sleep(4);
            }
        } catch (Exception e) {
            Log.w("LoungeCast", "Sound capture stopped; carrying on without it", e);
            if (running) server.audioUnavailable();
        } finally {
            if (rec != null) rec.release();
            if (enc != null) {
                try { enc.stop(); } catch (IllegalStateException ignored) { }
                enc.release();
            }
        }
    }
}
