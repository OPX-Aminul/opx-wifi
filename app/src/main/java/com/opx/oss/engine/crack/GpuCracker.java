package com.opx.oss.engine.crack;

import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLES30;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The phone's GPU does PBKDF2-HMAC-SHA1 for the cracker: one fragment per candidate
 * passphrase in a GLES 3.0 offscreen context, PMKs read back from four floating-point render
 * targets. The shader is {@code assets/gpu_crack_frag.glsl}; the salt blocks and the candidate
 * texture are prepared here, and Java converts the returned 16-bit halves into 32-byte PMKs.
 *
 * <p>Everything is done with the framework's own EGL/GLES 3 bindings, so no native library is
 * needed. When the device has no GLES 3 context or no floating-point render targets, {@link
 * #open()} fails with a reason and the app keeps using the CPU cracker.
 */
public final class GpuCracker {

    /** Candidates per draw. One fragment each; the readback is four float planes of BATCH. */
    public static final int BATCH = 1024;

    private final String fragmentShader;

    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface surface = EGL14.EGL_NO_SURFACE;

    private int program;
    private int vao;
    private int passTex;
    private int fbo;
    private final int[] outTex = new int[4];
    private int uPassLoc = -1;
    private int uBlk1Loc = -1;
    private int uBlk2Loc = -1;

    private boolean ready;
    private String error;
    private String renderer = "";

    public GpuCracker(String fragmentShader) {
        this.fragmentShader = fragmentShader;
    }

    /** Reads the shader asset and builds the GLES 3 context; false with {@link #error()} set. */
    public synchronized boolean open() {
        if (ready) return true;
        error = null;
        try {
            init();
            unbind();
            ready = true;
            return true;
        } catch (Throwable failed) {
            error = describe(failed);
            release();
            return false;
        }
    }

    public synchronized boolean isReady() {
        return ready;
    }

    public synchronized String error() {
        return error;
    }

    /** The GPU's reported renderer name (empty before the context is built). */
    public synchronized String renderer() {
        return renderer;
    }

    public synchronized void close() {
        release();
        ready = false;
        error = null;
    }

    /**
     * The PMK of each newline-separated passphrase in {@code blob}, for one SSID, as a
     * latin-1 string of 32 bytes per passphrase. {@code null} on failure ({@link #error()}).
     */
    public synchronized String pmkBatch(byte[] ssid, byte[] blob) {
        if (!open()) return null;
        try {
            List<byte[]> passwords = split(blob);
            if (passwords.isEmpty()) return "";
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
                throw new IllegalStateException("the GPU context could not be made current");
            }
            byte[] out = new byte[32 * passwords.size()];
            for (int from = 0; from < passwords.size(); from += BATCH) {
                int count = Math.min(BATCH, passwords.size() - from);
                draw(ssid, passwords, from, count, out, 32 * from);
            }
            unbind();
            return new String(out, StandardCharsets.ISO_8859_1);
        } catch (Throwable failed) {
            error = describe(failed);
            ready = false;
            try {
                unbind();
            } catch (RuntimeException ignored) {
                // The context may already be gone.
            }
            return null;
        }
    }

    /** Release the context from this thread, so another thread can make it current. */
    private void unbind() {
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT);
        }
    }

    // ---------------------------------------------------------------- setup

    private void init() throws Exception {
        if (fragmentShader == null || fragmentShader.trim().isEmpty()) {
            throw new IllegalStateException("the GPU shader is missing from this build");
        }
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (display == EGL14.EGL_NO_DISPLAY) throw new IllegalStateException("no EGL display");
        int[] version = new int[2];
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            throw new IllegalStateException("EGL could not start");
        }
        int[] configAttribs = {
                EGL14.EGL_RENDERABLE_TYPE, 0x0040,          // EGL_OPENGL_ES3_BIT_KHR
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        if (!EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, count, 0)
                || count[0] == 0) {
            throw new IllegalStateException("the GPU has no OpenGL ES 3 surface");
        }
        int[] contextAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE};
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                contextAttribs, 0);
        if (context == EGL14.EGL_NO_CONTEXT) {
            throw new IllegalStateException("the GPU refused an OpenGL ES 3 context");
        }
        int[] surfaceAttribs = {
                EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE
        };
        surface = EGL14.eglCreatePbufferSurface(display, configs[0], surfaceAttribs, 0);
        if (surface == EGL14.EGL_NO_SURFACE) {
            throw new IllegalStateException("the GPU refused an offscreen surface");
        }
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
            throw new IllegalStateException("the GPU context could not be made current");
        }
        String name = GLES20.glGetString(GLES20.GL_RENDERER);
        renderer = name == null ? "" : name;
        String extensions = GLES20.glGetString(GLES20.GL_EXTENSIONS);
        if (extensions == null || !extensions.contains("GL_EXT_color_buffer_float")) {
            throw new IllegalStateException("this GPU cannot render to floating-point targets");
        }
        buildProgram();
        buildOutputTargets();
        clearErrors();
    }

    private void buildProgram() throws Exception {
        String vertexSource = "#version 300 es\n"
                + "layout(location=0) in vec2 aPos;\n"
                + "void main() { gl_Position = vec4(aPos, 0.0, 1.0); }\n";
        int vs = compile(GLES20.GL_VERTEX_SHADER, vertexSource);
        int fs = compile(GLES20.GL_FRAGMENT_SHADER, fragmentShader);
        program = GLES20.glCreateProgram();
        if (program == 0) throw new IllegalStateException("the GPU program could not be created");
        GLES20.glAttachShader(program, vs);
        GLES20.glAttachShader(program, fs);
        GLES20.glLinkProgram(program);
        int[] linked = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
        String log = GLES20.glGetProgramInfoLog(program);
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        if (linked[0] == 0) {
            throw new IllegalStateException("the GPU shader did not link"
                    + (log == null || log.isEmpty() ? "" : ": " + log));
        }
        GLES20.glUseProgram(program);
        uPassLoc = GLES20.glGetUniformLocation(program, "uPass");
        uBlk1Loc = uniformLocation("uBlk1");
        uBlk2Loc = uniformLocation("uBlk2");
        if (uPassLoc < 0 || uBlk1Loc < 0 || uBlk2Loc < 0) {
            throw new IllegalStateException("the GPU shader's inputs were optimised away");
        }

        int[] arrays = new int[1];
        GLES30.glGenVertexArrays(1, arrays, 0);
        vao = arrays[0];
        GLES30.glBindVertexArray(vao);
        int[] buffers = new int[1];
        GLES20.glGenBuffers(1, buffers, 0);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, buffers[0]);
        FloatBuffer triangle = ByteBuffer.allocateDirect(6 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        triangle.put(new float[]{-1f, -1f, 3f, -1f, -1f, 3f}).position(0);
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 6 * 4, triangle, GLES20.GL_STATIC_DRAW);
        GLES20.glEnableVertexAttribArray(0);
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, 0);

        int[] textures = new int[1];
        GLES20.glGenTextures(1, textures, 0);
        passTex = textures[0];
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, passTex);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER,
                GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER,
                GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S,
                GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T,
                GLES20.GL_CLAMP_TO_EDGE);
    }

    private int uniformLocation(String name) {
        int location = GLES20.glGetUniformLocation(program, name + "[0]");
        if (location < 0) location = GLES20.glGetUniformLocation(program, name);
        return location;
    }

    private static int compile(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        if (shader == 0) throw new IllegalStateException("the GPU shader could not be created");
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new IllegalStateException("the GPU shader did not compile"
                    + (log == null || log.isEmpty() ? "" : ": " + log));
        }
        return shader;
    }

    private void buildOutputTargets() {
        int[] framebuffers = new int[1];
        GLES20.glGenFramebuffers(1, framebuffers, 0);
        fbo = framebuffers[0];
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        int[] textures = new int[4];
        GLES20.glGenTextures(4, textures, 0);
        int[] attachments = new int[4];
        // Output textures live on unit 1; unit 0 keeps the candidate texture the shader samples.
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1);
        for (int i = 0; i < 4; i++) {
            outTex[i] = textures[i];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, outTex[i]);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER,
                    GLES20.GL_NEAREST);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER,
                    GLES20.GL_NEAREST);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S,
                    GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T,
                    GLES20.GL_CLAMP_TO_EDGE);
            GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA32F, BATCH, 1, 0,
                    GLES20.GL_RGBA, GLES20.GL_FLOAT, null);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER,
                    GLES20.GL_COLOR_ATTACHMENT0 + i, GLES20.GL_TEXTURE_2D, outTex[i], 0);
            attachments[i] = GLES20.GL_COLOR_ATTACHMENT0 + i;
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES30.glDrawBuffers(4, attachments, 0);
        int status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            throw new IllegalStateException("the GPU targets are incomplete (0x"
                    + Integer.toHexString(status) + ")");
        }
    }

    // ---------------------------------------------------------------- one chunk

    private void draw(byte[] ssid, List<byte[]> passwords, int from, int count,
                      byte[] out, int outAt) {
        ByteBuffer keys = ByteBuffer.allocateDirect(64 * count).order(ByteOrder.nativeOrder());
        keys.clear();
        for (int i = 0; i < count; i++) {
            byte[] password = passwords.get(from + i);
            if (password.length > 64) {
                throw new IllegalArgumentException("passphrase longer than 64 bytes");
            }
            keys.position(64 * i);
            keys.put(password);
        }
        keys.position(0);

        GLES20.glUseProgram(program);
        GLES30.glBindVertexArray(vao);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, passTex);
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1);
        GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8UI, 16, count, 0,
                GLES30.GL_RGBA_INTEGER, GLES20.GL_UNSIGNED_BYTE, keys);
        GLES20.glUniform1i(uPassLoc, 0);
        GLES30.glUniform4uiv(uBlk1Loc, 4, saltBlock(ssid, 1), 0);
        GLES30.glUniform4uiv(uBlk2Loc, 4, saltBlock(ssid, 2), 0);

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        GLES20.glViewport(0, 0, count, 1);
        clearErrors();
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3);
        checkError("the GPU draw failed");

        FloatBuffer plane = ByteBuffer.allocateDirect(count * 4 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        float[][] values = new float[4][count * 4];
        for (int i = 0; i < 4; i++) {
            GLES30.glReadBuffer(GLES20.GL_COLOR_ATTACHMENT0 + i);
            plane.position(0);
            GLES20.glReadPixels(0, 0, count, 1, GLES20.GL_RGBA, GLES20.GL_FLOAT, plane);
            checkError("the GPU result could not be read back");
            plane.position(0);
            plane.get(values[i]);
        }
        for (int c = 0; c < count; c++) {
            int at = outAt + 32 * c;
            for (int word = 0; word < 8; word++) {
                float[] src = values[word / 2];
                int offset = c * 4 + (word % 2) * 2;
                int value = (int) src[offset] | ((int) src[offset + 1] << 16);
                out[at + 4 * word] = (byte) (value >>> 24);
                out[at + 4 * word + 1] = (byte) (value >>> 16);
                out[at + 4 * word + 2] = (byte) (value >>> 8);
                out[at + 4 * word + 3] = (byte) value;
            }
        }
    }

    /**
     * The padded SHA-1 block of (SSID || INT(blockIndex)) for HMAC's first inner round: the
     * 64-byte key block is hashed before it, so the message length is (64 + ssid + 4) bytes.
     */
    private static int[] saltBlock(byte[] ssid, int blockIndex) {
        byte[] block = new byte[64];
        int length = Math.min(ssid.length, 32);
        System.arraycopy(ssid, 0, block, 0, length);
        block[length] = (byte) (blockIndex >>> 24);
        block[length + 1] = (byte) (blockIndex >>> 16);
        block[length + 2] = (byte) (blockIndex >>> 8);
        block[length + 3] = (byte) blockIndex;
        block[length + 4] = (byte) 0x80;
        long bits = (64L + length + 4) * 8L;
        for (int i = 0; i < 8; i++) {
            block[56 + i] = (byte) (bits >>> (56 - 8 * i));
        }
        int[] words = new int[16];
        for (int w = 0; w < 16; w++) {
            words[w] = ((block[4 * w] & 0xFF) << 24)
                    | ((block[4 * w + 1] & 0xFF) << 16)
                    | ((block[4 * w + 2] & 0xFF) << 8)
                    | (block[4 * w + 3] & 0xFF);
        }
        return words;
    }

    private static List<byte[]> split(byte[] blob) {
        List<byte[]> out = new ArrayList<>();
        if (blob == null || blob.length == 0) return out;
        int start = 0;
        for (int i = 0; i <= blob.length; i++) {
            if (i == blob.length || blob[i] == '\n') {
                if (i > start) {
                    byte[] item = new byte[i - start];
                    System.arraycopy(blob, start, item, 0, item.length);
                    out.add(item);
                }
                start = i + 1;
            }
        }
        return out;
    }

    private static void clearErrors() {
        for (int i = 0; i < 16; i++) {
            if (GLES20.glGetError() == GLES20.GL_NO_ERROR) return;
        }
    }

    private static void checkError(String message) {
        int code = GLES20.glGetError();
        if (code != GLES20.GL_NO_ERROR) {
            throw new IllegalStateException(message + " (GL 0x" + Integer.toHexString(code) + ")");
        }
    }

    private void release() {
        try {
            if (display != EGL14.EGL_NO_DISPLAY && context != EGL14.EGL_NO_CONTEXT) {
                if (EGL14.eglMakeCurrent(display, surface, surface, context)) {
                    if (fbo != 0) {
                        GLES20.glDeleteFramebuffers(1, new int[]{fbo}, 0);
                        fbo = 0;
                    }
                    if (outTex[0] != 0) {
                        GLES20.glDeleteTextures(4, outTex, 0);
                        for (int i = 0; i < 4; i++) outTex[i] = 0;
                    }
                    if (passTex != 0) {
                        GLES20.glDeleteTextures(1, new int[]{passTex}, 0);
                        passTex = 0;
                    }
                    if (program != 0) {
                        GLES20.glDeleteProgram(program);
                        program = 0;
                    }
                }
                unbind();
                EGL14.eglDestroyContext(display, context);
                context = EGL14.EGL_NO_CONTEXT;
            }
            if (display != EGL14.EGL_NO_DISPLAY && surface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(display, surface);
            }
        } catch (RuntimeException ignored) {
            // The context may already be gone with the process.
        }
        surface = EGL14.EGL_NO_SURFACE;
        if (display != EGL14.EGL_NO_DISPLAY) {
            try {
                EGL14.eglTerminate(display);
            } catch (RuntimeException ignored) {
                // Already terminated.
            }
        }
        display = EGL14.EGL_NO_DISPLAY;
    }

    private static String describe(Throwable failed) {
        String message = failed.getMessage();
        return message == null || message.isEmpty() ? failed.toString() : message;
    }
}
