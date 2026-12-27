package com.overdrive.app.rails.panes;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import androidx.annotation.Nullable;

import com.overdrive.app.daemon.DaemonThreads;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * panecopy: puts what a display renders into a layer, a pane's say, where the display must not do so itself
 * ({@link PaneDrawing}). The display renders into {@link #input}, a queue of this process, which SurfaceFlinger never
 * waits for; a thread of our own draws each frame, the newest, into the layer, as any app draws into its window. That
 * costs one more drawing of the pane's size a frame, and nothing while the app stands still.
 *
 * <p>One for each layer, with its own thread and GL context: a layer nothing empties any more (its launcher died) holds
 * up only its own.
 */
public final class PaneCopy {
    /** The display leaves {@link #input} a frame or so after it was given another surface: closed after that. */
    private static final long RETIRE_MS = 250L;
    /** A frame is waited for this long at most ({@link #whenDrawn}), and named this long after: the screen takes it then. */
    private static final long DRAWN_MS = 500L;
    private static final long SHOWN_MS = 24L;

    private static final String VERTEX = "attribute vec2 at; uniform mat4 turn; varying vec2 from;\n"
            + "void main() { gl_Position = vec4(at * 2.0 - 1.0, 0.0, 1.0); from = (turn * vec4(at, 0.0, 1.0)).xy; }";
    private static final String FRAGMENT = "#extension GL_OES_EGL_image_external : require\n"
            + "precision highp float; uniform samplerExternalOES picture; varying vec2 from;\n" // pixel for pixel
            + "void main() { gl_FragColor = texture2D(picture, from); }";

    private final int width;
    private final int height;
    private final Surface out;
    private final Runnable ended;
    private final HandlerThread thread;
    private final Handler gl;
    private final SurfaceTexture texture;
    private final Surface input;

    /** Told once a frame is drawn. */
    @Nullable private volatile Waiting waiting;

    private static final class Waiting {
        final Handler on;
        final Runnable then;
        /** GL thread: its frame came. */
        boolean drawn;

        Waiting(Handler on, Runnable then) {
            this.on = on;
            this.then = then;
        }
    }

    // GL thread
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface window = EGL14.EGL_NO_SURFACE;
    /** GL reads them at every drawing. */
    private final FloatBuffer corners = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer();
    private final float[] matrix = new float[16];
    private int turn;
    private boolean ready;
    private boolean over;
    private volatile long frames;

    /**
     * Copies into {@code out}, a layer's surface, from now on; {@code ended} once nothing touches it any more (on a thread
     * of ours). Any thread.
     */
    public PaneCopy(int width, int height, Surface out, Runnable ended) {
        this.width = width;
        this.height = height;
        this.out = out;
        this.ended = ended;
        thread = DaemonThreads.handlerThread("PaneCopy", DaemonThreads.Work.ON_SCREEN);
        thread.start();
        gl = new Handler(thread.getLooper());
        texture = new SurfaceTexture(false);
        texture.setDefaultBufferSize(width, height);
        input = new Surface(texture);
        gl.post(this::begin);
        texture.setOnFrameAvailableListener(t -> draw(), gl);
    }

    /** What the display renders into. */
    public Surface input() {
        return input;
    }

    long frames() {
        return frames;
    }

    /**
     * {@code then} on {@code on}'s thread once the layer shows the next frame, or none came for {@link #DRAWN_MS}. For a
     * display that was just given {@link #input}: it renders anew then. On that thread.
     */
    void whenDrawn(Handler on, Runnable then) {
        Waiting w = new Waiting(on, then);
        waiting = w;
        on.postDelayed(() -> shown(w), DRAWN_MS);
    }

    private void shown(Waiting w) {
        if (w != waiting) return;
        waiting = null;
        w.then.run();
    }

    /** The display was given another surface, or goes. Any thread. */
    public void release() {
        gl.postDelayed(this::end, RETIRE_MS);
    }

    // ── GL thread ───────────────────────────────────────────────────────────────────────────────────────────────

    private void begin() {
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] v = new int[2];
            must(EGL14.eglInitialize(display, v, 0, v, 1), "eglInitialize");
            EGLConfig[] configs = new EGLConfig[1];
            must(EGL14.eglChooseConfig(display, new int[] {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT, EGL14.EGL_NONE}, 0, configs, 0, 1, v, 0) && v[0] > 0,
                    "eglChooseConfig");
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                    new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
            must(context != null && context != EGL14.EGL_NO_CONTEXT, "eglCreateContext");
            window = EGL14.eglCreateWindowSurface(display, configs[0], out, new int[] {EGL14.EGL_NONE}, 0);
            must(window != null && window != EGL14.EGL_NO_SURFACE, "eglCreateWindowSurface");
            must(EGL14.eglMakeCurrent(display, window, window, context), "eglMakeCurrent");
            // Never held up by the layer where the head unit allows that; elsewhere at most this thread waits.
            EGL14.eglSwapInterval(display, 0);
            int[] name = new int[1];
            GLES20.glGenTextures(1, name, 0);
            texture.attachToGLContext(name[0]);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
            int program = GLES20.glCreateProgram();
            GLES20.glAttachShader(program, shader(GLES20.GL_VERTEX_SHADER, VERTEX));
            GLES20.glAttachShader(program, shader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT));
            GLES20.glBindAttribLocation(program, 0, "at");
            GLES20.glLinkProgram(program);
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, v, 0);
            must(v[0] != 0, "glLinkProgram");
            GLES20.glUseProgram(program);
            turn = GLES20.glGetUniformLocation(program, "turn");
            corners.put(new float[] {0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f}).position(0);
            GLES20.glEnableVertexAttribArray(0);
            GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, corners);
            GLES20.glViewport(0, 0, width, height);
            ready = true;
        } catch (RuntimeException e) {
            PaneHost.logger.warn("Panes: a pane's frames can't be copied: " + e.getMessage());
        }
    }

    private static int shader(int type, String source) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, source);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        must(ok[0] != 0, "glCompileShader");
        return s;
    }

    private void draw() {
        if (!ready || over) return;
        try {
            texture.updateTexImage();
            texture.getTransformMatrix(matrix);
            GLES20.glUniformMatrix4fv(turn, 1, false, matrix, 0);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            // Refused once the layer is gone: the frames go on being taken in, so nothing waits for us.
            if (!EGL14.eglSwapBuffers(display, window)) return;
            frames++;
            Waiting w = waiting;
            if (w == null || w.drawn) return;
            w.drawn = true;
            w.on.postDelayed(() -> shown(w), SHOWN_MS);
        } catch (RuntimeException e) {
            ready = false;
            PaneHost.logger.warn("Panes: copying a pane's frames stopped: " + e.getMessage());
        }
    }

    private void end() {
        if (over) return;
        over = true;
        texture.setOnFrameAvailableListener(null);
        input.release();
        texture.release();
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (window != null && window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window);
            if (context != null && context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
            EGL14.eglReleaseThread();
            EGL14.eglTerminate(display); // counted on Android: the camera's own stays
        }
        ended.run();
        thread.quitSafely();
    }

    private static void must(boolean ok, String what) {
        if (!ok) throw new IllegalStateException(what + " failed (0x" + Integer.toHexString(EGL14.eglGetError()) + ")");
    }
}
