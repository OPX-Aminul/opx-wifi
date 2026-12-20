package com.opx.oss.engine.crack;

import android.app.ActivityManager;
import android.content.Context;

import org.json.JSONObject;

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

    private final Context context;
    private final GpuCracker gpu;
    private String loadError;

    public GpuBridge(Context context) {
        Context app = context.getApplicationContext();
        this.context = app != null ? app : context;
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
     * This phone's hardware, as JSON: {"ram_mb", "cores", "gpu", "tier"}. The tier is a
     * guess from RAM, cores and the GPU name ("high", "medium" or "low") and picks how
     * strongly the GPU cracker suggests its two load modes; no test load is run.
     */
    public String deviceInfo() {
        int ramMb = 0;
        try {
            ActivityManager manager =
                    (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (manager != null) {
                ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
                manager.getMemoryInfo(memory);
                ramMb = (int) (memory.totalMem / (1024L * 1024L));
            }
        } catch (RuntimeException ignored) {
            // RAM is only a hint; the modes still work without it.
        }
        int cores = Runtime.getRuntime().availableProcessors();
        String gpuName = gpu == null ? "" : gpu.renderer();
        String tier;
        if (ramMb >= 6144 && cores >= 8) {
            tier = "high";
        } else if (ramMb >= 4096 && cores >= 6) {
            tier = "medium";
        } else {
            tier = "low";
        }
        JSONObject out = new JSONObject();
        try {
            out.put("ram_mb", ramMb).put("cores", cores).put("gpu", gpuName).put("tier", tier);
        } catch (Exception ignored) {
            // Plain values only.
        }
        return out.toString();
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
