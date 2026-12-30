package uk.iuddite.loungecast;

import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Bundle;
import android.util.Log;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Takes the mirrored screen and redraws it at a steady frame rate, even when nothing on the screen
 * moves. The TV therefore never runs dry, whatever the phone's own refresh rate is doing.
 */
final class ScreenPipe {
    private static final String TAG = "LoungeCast";
    private static final int PIC_W = 1280, PIC_H = 720, PIC_FPS = 15;

    interface Failure { void onFailure(String why); }

    private final int width, height, fps, maxBitrate;
    private final long t0;
    private final StreamServer server;
    private final Failure failure;

    private volatile boolean running = true;
    private volatile boolean keyWanted;
    private volatile int bitrate;
    private volatile long lastCongestion;
    private Surface input;
    private final CountDownLatch ready = new CountDownLatch(1);
    private Thread glThread;

    // GL thread only
    private EGLDisplay dpy;
    private EGLContext ctx;
    private EGLConfig cfg;
    private EGLSurface idle, encSurface;
    private SurfaceTexture tex;
    private int program, texId, fbo, picTex, aPos, uTex, uFlip;
    private final float[] stm = new float[16];
    private MediaCodec codec;
    private Surface codecInput;
    private Thread drain;
    private int appliedBitrate, codecFailures;

    private final AtomicBoolean compressing = new AtomicBoolean();
    private ByteBuffer pixels;

    ScreenPipe(int width, int height, int fps, int bitrate, long t0, StreamServer server, Failure failure) {
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.maxBitrate = bitrate;
        this.bitrate = bitrate;
        this.t0 = t0;
        this.server = server;
        this.failure = failure;
    }

    /** Starts the pipeline and returns the surface that the virtual display should draw to. */
    Surface start() throws InterruptedException {
        glThread = new Thread(this::run, "screen-pipe");
        glThread.setPriority(Thread.MAX_PRIORITY);
        glThread.start();
        if (!ready.await(5, TimeUnit.SECONDS)) return null;
        return input;
    }

    void requestKeyFrame() { keyWanted = true; }

    void congested() {
        lastCongestion = System.nanoTime();
        bitrate = Math.max(1_500_000, bitrate * 7 / 10);
    }

    void stop() {
        running = false;
        if (glThread != null) try { glThread.join(3000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private void run() {
        try {
            setUpGl();
            input = new Surface(tex);
            ready.countDown();
            loop();
        } catch (Throwable e) {
            Log.e(TAG, "Screen pipeline failed", e);
            if (running) failure.onFailure("Screen capture failed: " + e.getMessage());
        } finally {
            ready.countDown();
            stopCodec();
            if (input != null) input.release();
            if (tex != null) tex.release();
            if (dpy != null) {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (idle != null) EGL14.eglDestroySurface(dpy, idle);
                if (ctx != null) EGL14.eglDestroyContext(dpy, ctx);
                EGL14.eglReleaseThread();
            }
        }
    }

    private void loop() throws InterruptedException {
        long last = -1, lastRaise = System.nanoTime();
        long picEvery = Math.max(1, fps / PIC_FPS);
        while (running) {
            // Next slot on a fixed grid; if we ran late, skip slots rather than slip behind the sound.
            long tick = Math.max(last + 1, (System.nanoTime() - t0) * fps / 1_000_000_000L);
            long wait = t0 + tick * 1_000_000_000L / fps - System.nanoTime();
            if (wait > 0) Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
            last = tick;

            EGL14.eglMakeCurrent(dpy, idle, idle, ctx);
            // The screen may refresh faster than we send, so take everything queued and keep the newest.
            for (int i = 0; i < 3; i++) tex.updateTexImage();
            tex.getTransformMatrix(stm);

            long now = System.nanoTime();
            if (now - lastCongestion > 12_000_000_000L && now - lastRaise > 6_000_000_000L) {
                lastRaise = now;
                bitrate = Math.min(maxBitrate, bitrate * 115 / 100);
            }
            if (server.needsVideo()) drawVideo(tick);
            if (tick % picEvery == 0 && server.needsPicture()) drawPicture(tick);
        }
    }

    // ---- video ----

    private void drawVideo(long tick) {
        try {
            if (codec == null) startCodec();
            Bundle b = null;
            if (keyWanted) {
                keyWanted = false;
                b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            }
            int br = bitrate;
            if (br != appliedBitrate) {
                if (b == null) b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, br);
                appliedBitrate = br;
            }
            if (b != null) codec.setParameters(b);
            if (!EGL14.eglMakeCurrent(dpy, encSurface, encSurface, ctx)) throw new IllegalStateException("encoder surface lost");
            draw(width, height, false);
            EGLExt.eglPresentationTimeANDROID(dpy, encSurface, tick * 1_000_000_000L / fps);
            if (!EGL14.eglSwapBuffers(dpy, encSurface)) throw new IllegalStateException("encoder stopped accepting frames");
            if (drain == null || !drain.isAlive()) throw new IllegalStateException("encoder stopped");
        } catch (Exception e) {
            Log.w(TAG, "Restarting the video encoder", e);
            stopCodec();
            if (++codecFailures > 8) throw new IllegalStateException("the video encoder keeps failing", e);
            try { Thread.sleep(150); } catch (InterruptedException x) { running = false; }
        }
    }

    private MediaFormat format(boolean fancy) {
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        if (fancy) {
            // Baseline has no reordered frames, so the TV can show each one as soon as it arrives.
            f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
            f.setInteger(MediaFormat.KEY_LEVEL, fps > 30 ? MediaCodecInfo.CodecProfileLevel.AVCLevel42
                    : MediaCodecInfo.CodecProfileLevel.AVCLevel4);
            f.setInteger(MediaFormat.KEY_PRIORITY, 0);
            f.setInteger(MediaFormat.KEY_LATENCY, 1);
            f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
        }
        return f;
    }

    private void startCodec() throws java.io.IOException {
        MediaCodec c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        try {
            try {
                c.configure(format(true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            } catch (Exception e) {
                c.reset();
                c.configure(format(false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            }
            codecInput = c.createInputSurface();
            c.start();
        } catch (RuntimeException e) {
            c.release();
            throw e;
        }
        codec = c;
        appliedBitrate = bitrate;
        encSurface = EGL14.eglCreateWindowSurface(dpy, cfg, codecInput, new int[]{EGL14.EGL_NONE}, 0);
        if (encSurface == null || encSurface == EGL14.EGL_NO_SURFACE) throw new IllegalStateException("no encoder surface");
        drain = new Thread(() -> drainLoop(c), "video-out");
        drain.start();
    }

    private void stopCodec() {
        MediaCodec c = codec;
        codec = null;
        if (dpy != null && idle != null) EGL14.eglMakeCurrent(dpy, idle, idle, ctx);
        if (encSurface != null && encSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, encSurface);
        encSurface = null;
        if (c != null) {
            try { c.stop(); } catch (IllegalStateException ignored) { }
            if (drain != null) try { drain.join(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            c.release();
        }
        drain = null;
        if (codecInput != null) codecInput.release();
        codecInput = null;
    }

    private void drainLoop(MediaCodec c) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int seq = 0;
        boolean announced = false;
        try {
            while (true) {
                int i = c.dequeueOutputBuffer(info, 500_000);
                if (i < 0) continue;
                byte[] d = new byte[info.size];
                ByteBuffer b = c.getOutputBuffer(i);
                b.position(info.offset);
                b.get(d);
                c.releaseOutputBuffer(i, false);
                if (!announced) {
                    // Parameter sets come in the config buffer, or in front of the first key frame.
                    byte[] sps = Fmp4.findNal(d, 7), pps = Fmp4.findNal(d, 8);
                    if (sps != null && pps != null) {
                        server.setVideoInit(Fmp4.videoCodec(sps), Fmp4.videoInit(width, height, sps, pps));
                        announced = true;
                    }
                }
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) continue;
                byte[] sample = Fmp4.toAvcc(d);
                if (sample.length == 0) continue;
                boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                long us = info.presentationTimeUs;
                server.video(us / 1000, key, Fmp4.fragment(++seq, us * 9 / 100, Fmp4.VIDEO_SCALE / fps, key, sample));
                if (seq == 300) codecFailures = 0;
            }
        } catch (IllegalStateException e) {
            // Codec stopped, or failed; the draw loop notices and restarts it when needed.
        }
    }

    // ---- pictures ----

    private void drawPicture(long tick) {
        if (!compressing.compareAndSet(false, true)) return;
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        draw(PIC_W, PIC_H, true);
        pixels.clear();
        GLES20.glReadPixels(0, 0, PIC_W, PIC_H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        new Thread(() -> {
            try {
                Bitmap bmp = Bitmap.createBitmap(PIC_W, PIC_H, Bitmap.Config.ARGB_8888);
                pixels.rewind();
                bmp.copyPixelsFromBuffer(pixels);
                ByteArrayOutputStream o = new ByteArrayOutputStream(200_000);
                bmp.compress(Bitmap.CompressFormat.JPEG, 65, o);
                bmp.recycle();
                server.picture(tick * 1000 / fps, o.toByteArray());
            } finally {
                compressing.set(false);
            }
        }, "jpeg").start();
    }

    // ---- OpenGL ----

    private static final String VS = "attribute vec2 p; uniform mat4 m; uniform float flip; varying vec2 t;"
            + "void main(){ gl_Position=vec4(p.x*2.0-1.0,(p.y*2.0-1.0)*flip,0.0,1.0); t=(m*vec4(p,0.0,1.0)).xy; }";
    private static final String FS = "#extension GL_OES_EGL_image_external : require\n"
            + "precision mediump float; varying vec2 t; uniform samplerExternalOES s;"
            + "void main(){ gl_FragColor=vec4(texture2D(s,t).rgb,1.0); }";
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    private void setUpGl() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] v = new int[2];
        if (!EGL14.eglInitialize(dpy, v, 0, v, 1)) throw new IllegalStateException("no EGL");
        EGLConfig[] cs = new EGLConfig[1];
        int[] n = new int[1];
        EGL14.eglChooseConfig(dpy, new int[]{EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE}, 0, cs, 0, 1, n, 0);
        if (n[0] < 1) throw new IllegalStateException("no EGL config");
        cfg = cs[0];
        ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        idle = EGL14.eglCreatePbufferSurface(dpy, cfg, new int[]{EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE}, 0);
        if (!EGL14.eglMakeCurrent(dpy, idle, idle, ctx)) throw new IllegalStateException("no EGL context");

        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, VS));
        GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, FS));
        GLES20.glLinkProgram(program);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException(GLES20.glGetProgramInfoLog(program));
        GLES20.glUseProgram(program);
        aPos = GLES20.glGetAttribLocation(program, "p");
        uTex = GLES20.glGetUniformLocation(program, "m");
        uFlip = GLES20.glGetUniformLocation(program, "flip");
        FloatBuffer quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(new float[]{0, 0, 1, 0, 0, 1, 1, 1}).position(0);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad);

        int[] ids = new int[2];
        GLES20.glGenTextures(2, ids, 0);
        texId = ids[0];
        picTex = ids[1];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, picTex);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, PIC_W, PIC_H, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        int[] f = new int[1];
        GLES20.glGenFramebuffers(1, f, 0);
        fbo = f[0];
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, picTex, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
        pixels = ByteBuffer.allocateDirect(PIC_W * PIC_H * 4);

        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        tex = new SurfaceTexture(texId);
        tex.setDefaultBufferSize(width, height);
    }

    private static int shader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException(GLES20.glGetShaderInfoLog(s));
        return s;
    }

    /** Bitmaps are stored top row first and GL reads bottom row first, hence the flip for pictures. */
    private void draw(int w, int h, boolean flip) {
        GLES20.glViewport(0, 0, w, h);
        GLES20.glUniformMatrix4fv(uTex, 1, false, stm, 0);
        GLES20.glUniform1f(uFlip, flip ? -1f : 1f);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }
}
