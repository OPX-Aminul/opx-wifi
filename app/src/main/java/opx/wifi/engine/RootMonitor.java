package opx.wifi.engine;

import android.content.Context;
import android.os.SystemClock;

import opx.wifi.AppLog;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Rooted-phone internal WiFi monitor: runs the static {@code opxmon} helper as root through
 * {@code su}, puts the phone's built-in WiFi interface into monitor mode, and carries raw
 * 802.11 frames between the helper and the app.
 * <p>
 * The helper speaks a tiny binary protocol over its stdin/stdout pipes (see
 * {@code tools/opxmon/opxmon.c}). Frames arrive on a reader thread; they are handed to Python
 * ({@code opx_rootmon.on_frame}) on a separate dispatcher thread, so a channel change issued
 * from Python can never deadlock against frame delivery.
 */
public final class RootMonitor {

    /** Virtual device path the engine lists and opens when root mode is enabled. */
    public static final String PATH = "root:internal";
    private static final String TAG = "OpxRoot";
    private static final long READY_TIMEOUT_MS = 15_000L;
    private static final long CHANNEL_TIMEOUT_MS = 2_500L;

    public interface Listener {
        void onFrame(byte[] mpdu, int rssi);

        void onDisconnected(String reason);
    }

    private static Boolean rootCache;

    private final Object writeLock = new Object();
    private final Object replyLock = new Object();
    private final ArrayBlockingQueue<Object[]> frames = new ArrayBlockingQueue<>(1024);

    private Process process;
    private OutputStream out;
    private DataInputStream in;
    private Thread reader;
    private Thread dispatcher;
    private volatile Listener listener;
    private volatile boolean running;
    private volatile String iface = "";
    private volatile String mac = "";
    private volatile String startupError;
    private CountDownLatch readyLatch;
    private boolean replyDone;
    private int replyErr;
    private String replyMsg = "";

    // ------------------------------------------------------------ discovery

    /** True when {@code su} grants a root shell (cached; the first call may show the grant prompt). */
    public static synchronized boolean rootAvailable() {
        if (rootCache != null) return rootCache;
        String who = runSu("id", 8_000L);
        rootCache = who != null && who.contains("uid=0");
        return rootCache;
    }

    /** Forget the cached root answer (a grant or revoke in the superuser app). */
    public static synchronized void resetRootCache() {
        rootCache = null;
    }

    /** First built-in WiFi interface (wlan0, else any wlan or wl interface that is not p2p). */
    public static String findInterface(Context context) {
        List<String> names = new ArrayList<>();
        try {
            String[] listed = new File("/sys/class/net").list();
            if (listed != null) {
                for (String name : listed) names.add(name);
            }
        } catch (RuntimeException ignored) {
            // Fall through to the root listing below.
        }
        if (names.isEmpty()) {
            String listed = runSu("ls /sys/class/net", 4_000L);
            if (listed != null) {
                for (String line : listed.split("\\s+")) {
                    if (!line.isEmpty()) names.add(line.trim());
                }
            }
        }
        String best = null;
        for (String name : names) {
            if ("wlan0".equals(name)) return name;
            if (name.startsWith("p2p")) continue;
            if (name.startsWith("wlan") || name.startsWith("wl")) {
                if (best == null) best = name;
            }
        }
        return best;
    }

    /** The interface's burned-in MAC from sysfs, or an empty string. */
    public static String interfaceMac(String iface) {
        java.io.File file = new java.io.File("/sys/class/net/" + iface + "/address");
        if (!file.isFile() || !file.canRead()) return "";
        try (InputStream stream = new java.io.FileInputStream(file)) {
            ByteArrayOutputStream collected = new ByteArrayOutputStream();
            byte[] buffer = new byte[64];
            int n;
            while ((n = stream.read(buffer)) > 0 && collected.size() < 64) {
                collected.write(buffer, 0, n);
            }
            String mac = collected.toString(StandardCharsets.UTF_8.name())
                    .trim().toLowerCase(java.util.Locale.US);
            return mac.matches("([0-9a-f]{2}:){5}[0-9a-f]{2}") ? mac : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    /** Run one command through {@code su -c} and return its combined text, or null. */
    static String runSu(String command, long timeoutMs) {
        Process su = null;
        try {
            ProcessBuilder builder = new ProcessBuilder("su", "-c", command);
            builder.redirectErrorStream(true);
            su = builder.start();
            ByteArrayOutputStream collected = new ByteArrayOutputStream();
            InputStream stream = su.getInputStream();
            byte[] buffer = new byte[1024];
            long deadline = SystemClock.elapsedRealtime() + timeoutMs;
            while (SystemClock.elapsedRealtime() < deadline) {
                if (stream.available() > 0) {
                    int n = stream.read(buffer);
                    if (n < 0) break;
                    if (collected.size() < 64 * 1024) collected.write(buffer, 0, n);
                } else if (!su.isAlive()) {
                    while (stream.available() > 0) {
                        int n = stream.read(buffer);
                        if (n < 0) break;
                        if (collected.size() < 64 * 1024) collected.write(buffer, 0, n);
                    }
                    break;
                } else {
                    Thread.sleep(25L);
                }
            }
            return collected.toString(StandardCharsets.UTF_8.name());
        } catch (Exception failed) {
            return null;
        } finally {
            if (su != null) {
                try {
                    su.destroy();
                } catch (RuntimeException ignored) {
                    // Already gone.
                }
            }
        }
    }

    // -------------------------------------------------------------- lifecycle

    public synchronized void start(Context context, String ifaceName, Listener target) throws IOException {
        if (running) return;
        listener = target;
        iface = ifaceName == null ? "" : ifaceName;
        mac = interfaceMac(iface);
        startupError = null;
        readyLatch = new CountDownLatch(1);

        String lib = context.getApplicationInfo().nativeLibraryDir + "/libopxmon.so";
        if (!new File(lib).isFile()) {
            throw new IOException("the root helper is not present in this build for "
                    + android.os.Build.SUPPORTED_ABIS[0]);
        }

        // The Android WiFi service holds the interface in station mode; release it first.
        runSu("svc wifi disable", 4_000L);
        try {
            Thread.sleep(500L);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }

        // Run from /data/local/tmp: app data dirs are noexec, and root can write there.
        String command = "cp '" + lib + "' /data/local/tmp/opxmon"
                + " && chmod 755 /data/local/tmp/opxmon"
                + " && exec /data/local/tmp/opxmon --iface " + iface;
        ProcessBuilder builder = new ProcessBuilder("su", "-c", command);
        try {
            process = builder.start();
        } catch (IOException failed) {
            throw new IOException("cannot start su: " + failed.getMessage(), failed);
        }
        running = true;
        out = process.getOutputStream();
        in = new DataInputStream(new BufferedInputStream(process.getInputStream()));
        startErrorDrain(process);

        reader = new Thread(this::readLoop, "opx-rootmon-reader");
        reader.setDaemon(true);
        reader.start();
        dispatcher = new Thread(this::dispatchLoop, "opx-rootmon-dispatch");
        dispatcher.setDaemon(true);
        dispatcher.start();

        boolean ready;
        try {
            ready = readyLatch.await(READY_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            ready = false;
        }
        if (!ready || startupError != null) {
            String reason = startupError != null
                    ? startupError
                    : "the superuser request was denied or timed out";
            stopInternal(false);
            throw new IOException(reason);
        }
        AppLog.info(TAG, "internal WiFi monitor up on " + iface + " (" + mac + ")");
    }

    public void stop() {
        stopInternal(true);
    }

    /** Stop the monitor but leave WiFi off: the WPS supplicant takes the interface next. */
    public void stopKeepWifiDisabled() {
        stopInternal(false);
    }

    private void stopInternal(boolean reenableWifi) {
        boolean wasRunning = running;
        running = false;
        try {
            if (out != null) {
                synchronized (writeLock) {
                    out.write(new byte[]{3, 0, 0});
                    out.flush();
                }
            }
        } catch (Exception ignored) {
            // The helper may already have exited.
        }
        try {
            if (out != null) out.close();
        } catch (Exception ignored) {
            // Best effort.
        }
        Process current = process;
        process = null;
        out = null;
        if (current != null) {
            try {
                if (!current.waitFor(800, TimeUnit.MILLISECONDS)) current.destroyForcibly();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                current.destroyForcibly();
            }
        }
        Thread dispatch = dispatcher;
        dispatcher = null;
        if (dispatch != null) dispatch.interrupt();
        reader = null;
        in = null;
        synchronized (replyLock) {
            replyDone = true;
            replyErr = 1;
            replyMsg = "the helper stopped";
            replyLock.notifyAll();
        }
        frames.clear();
        if (reenableWifi && wasRunning) {
            Thread restore = new Thread(() -> runSu("svc wifi enable", 4_000L), "opx-rootmon-wifi");
            restore.setDaemon(true);
            restore.start();
        }
    }

    // ---------------------------------------------------------------- commands

    /** Tune the monitor interface; blocks until the helper answers (or fails). */
    public void setChannel(int channel) throws IOException {
        if (!running) throw new IOException("the internal WiFi monitor is not running");
        synchronized (replyLock) {
            replyDone = false;
            replyErr = 0;
            replyMsg = "";
        }
        byte[] payload = new byte[]{(byte) (channel & 0xff), (byte) ((channel >> 8) & 0xff)};
        send(1, payload);
        synchronized (replyLock) {
            long deadline = SystemClock.elapsedRealtime() + CHANNEL_TIMEOUT_MS;
            while (!replyDone) {
                long left = deadline - SystemClock.elapsedRealtime();
                if (left <= 0) throw new IOException("channel " + channel + ": no answer from the root helper");
                try {
                    replyLock.wait(left);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("channel change interrupted", interrupted);
                }
            }
            if (replyErr != 0) {
                throw new IOException(replyMsg.isEmpty()
                        ? "channel " + channel + " was rejected by the WiFi driver" : replyMsg);
            }
        }
    }

    /** Inject one raw 802.11 frame (the helper adds the radiotap header). */
    public void transmit(byte[] frame) throws IOException {
        if (!running) throw new IOException("the internal WiFi monitor is not running");
        if (frame == null || frame.length == 0) return;
        send(2, frame);
    }

    public String iface() {
        return iface;
    }

    public String mac() {
        return mac;
    }

    public boolean isRunning() {
        return running;
    }

    private void send(int type, byte[] payload) throws IOException {
        OutputStream stream = out;
        if (stream == null) throw new IOException("the root helper stream is closed");
        synchronized (writeLock) {
            stream.write(type);
            stream.write(payload.length & 0xff);
            stream.write((payload.length >> 8) & 0xff);
            stream.write(payload);
            stream.flush();
        }
    }

    // ----------------------------------------------------------------- threads

    private void startErrorDrain(Process target) {
        Thread drain = new Thread(() -> {
            try (InputStream err = target.getErrorStream()) {
                byte[] buffer = new byte[512];
                int n;
                while ((n = err.read(buffer)) > 0) {
                    String line = new String(buffer, 0, n, StandardCharsets.UTF_8).trim();
                    if (!line.isEmpty()) AppLog.info(TAG, line);
                }
            } catch (IOException ignored) {
                // Process ended.
            }
        }, "opx-rootmon-stderr");
        drain.setDaemon(true);
        drain.start();
    }

    private void readLoop() {
        String reason = null;
        try {
            while (true) {
                int type = in.readUnsignedByte();
                int lo = in.readUnsignedByte();
                int hi = in.readUnsignedByte();
                int len = lo | (hi << 8);
                byte[] payload = new byte[len];
                if (len > 0) in.readFully(payload);
                handleMessage(type, payload);
            }
        } catch (IOException ended) {
            reason = ended.getMessage();
        }
        boolean wasRunning = running;
        running = false;
        CountDownLatch latch = readyLatch;
        if (latch != null && latch.getCount() > 0) {
            if (startupError == null) {
                startupError = "the root helper exited before taking the radio"
                        + (reason == null || reason.isEmpty() ? "" : " (" + reason + ")");
            }
            latch.countDown();
        }
        synchronized (replyLock) {
            replyDone = true;
            replyErr = 1;
            replyMsg = "the root helper stopped";
            replyLock.notifyAll();
        }
        if (wasRunning) {
            Listener current = listener;
            if (current != null) {
                current.onDisconnected(reason == null || reason.isEmpty()
                        ? "the internal WiFi monitor stopped" : reason);
            }
        }
    }

    private void handleMessage(int type, byte[] payload) {
        if (type == 1 && payload.length >= 1) {
            byte[] frame = new byte[payload.length - 1];
            System.arraycopy(payload, 1, frame, 0, frame.length);
            int rssi = payload[0];
            frames.offer(new Object[]{frame, rssi});
        } else if (type == 4) {
            mac = new String(payload, StandardCharsets.UTF_8).trim();
            CountDownLatch latch = readyLatch;
            if (latch != null) latch.countDown();
        } else if (type == 5) {
            startupError = new String(payload, StandardCharsets.UTF_8).trim();
            CountDownLatch latch = readyLatch;
            if (latch != null) latch.countDown();
        } else if (type == 6 && payload.length >= 4 && payload[0] == 1) {
            int err = payload[1] & 0xff;
            int msgLen = (payload[2] & 0xff) | ((payload[3] & 0xff) << 8);
            int available = Math.min(msgLen, payload.length - 4);
            String message = new String(payload, 4, Math.max(0, available), StandardCharsets.UTF_8);
            synchronized (replyLock) {
                replyDone = true;
                replyErr = err;
                replyMsg = message;
                replyLock.notifyAll();
            }
        }
    }

    private void dispatchLoop() {
        while (true) {
            try {
                Object[] item = frames.poll(200L, TimeUnit.MILLISECONDS);
                if (item == null) {
                    if (!running && frames.isEmpty()) return;
                    continue;
                }
                Listener current = listener;
                if (current != null) current.onFrame((byte[]) item[0], (Integer) item[1]);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException failed) {
                AppLog.error(TAG, failed);
            }
        }
    }
}
