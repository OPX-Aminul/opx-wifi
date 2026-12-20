package com.opx.oss.engine.crack;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * The Java object the embedded Python cracker calls for GPU work. It loads the GLES 3 shader
 * from the APK's assets and forwards batches of candidates to {@link GpuCracker}, so the
 * wifi4 GPU-crack job stays in Python while the PBKDF2 math runs on the phone's GPU.
 */
public final class GpuBridge {

    private static final String SHADER_ASSET = "gpu_crack_frag.glsl";

    private final GpuCracker gpu;
    private String loadError;

    public GpuBridge(Context context) {
        String source = null;
        try (InputStream in = context.getAssets().open(SHADER_ASSET)) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            while ((read = in.read(chunk)) > 0) buffer.write(chunk, 0, read);
            source = new String(buffer.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception failed) {
            loadError = "the GPU shader is missing from this build: " + failed.getMessage();
        }
        this.gpu = source == null ? null : new GpuCracker(source);
    }

    /** Builds the GPU context; true when the device can run the GPU cracker. */
    public synchronized boolean prepare() {
        if (gpu == null) return false;
        return gpu.open();
    }

    public synchronized boolean ready() {
        return gpu != null && gpu.isReady();
    }

    /** Why the GPU cracker is unavailable, or "" when it is ready. */
    public synchronized String reason() {
        if (gpu == null) return loadError == null ? "GPU cracker is not available" : loadError;
        if (gpu.isReady()) return "";
        String error = gpu.error();
        return error == null ? "GPU cracker is not available on this device" : error;
    }

    /**
     * Each newline-separated passphrase's PMK for one SSID: a latin-1 string holding 32 bytes
     * per passphrase, or null when the GPU run failed ({@link #reason()} says why).
     */
    public String pmkBatch(byte[] ssid, byte[] passwords) {
        if (gpu == null) return null;
        return gpu.pmkBatch(ssid, passwords);
    }

    public synchronized void close() {
        if (gpu != null) gpu.close();
    }
}
