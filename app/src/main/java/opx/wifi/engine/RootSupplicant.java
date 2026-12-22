package opx.wifi.engine;

import android.content.Context;

import opx.wifi.AppLog;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Rooted WPS through the phone's own {@code wpa_supplicant}.
 * <p>
 * The WPS PIN attack normally needs monitor mode and raw frame injection. A rooted phone can
 * run the stock {@code wpa_supplicant} on its internal WiFi interface in plain managed mode
 * instead: the supplicant does the WPS exchange itself ({@code WPS_PIN <bssid> <pin>}) and
 * reports the result over its control socket, so no monitor mode and no injection are needed.
 * <p>
 * The static {@code opxwps} helper (run as root through {@code su}) starts wpa_supplicant and
 * relays its control socket over stdin/stdout. The Python campaign ({@code opx_wps_sup}) calls
 * {@link #command}, {@link #pollEvent} and {@link #readConfig} on this bridge.
 */
public final class RootSupplicant {

    private static final String TAG = "OpxWpsSupp";
    private static final String DIR = "/data/local/tmp/opxwps";
    private static final String CONF = DIR + "/wpa.conf";
    private static final String SOCKET_MARK = DIR + "/wpa.conf";
    private static final long READY_TIMEOUT_MS = 25_000L;
    private static final long REPLY_TIMEOUT_MS = 8_000L;

    private final Context context;
    private final Object cmdLock = new Object();
    private final ArrayBlockingQueue<String> replies = new ArrayBlockingQueue<>(64);
    private final ArrayBlockingQueue<String> events = new ArrayBlockingQueue<>(256);

    private Process process;
    private OutputStream out;
    private BufferedReader reader;
    private Thread readerThread;
    private CountDownLatch readyLatch;
    private volatile String startupError;
    private volatile boolean ready;
    private volatile boolean running;
    private volatile String iface = "";

    public RootSupplicant(Context context) {
        this.context = context.getApplicationContext();
    }

    public static boolean rootAvailable() {
        return RootMonitor.rootAvailable();
    }

    public String iface() {
        return iface;
    }

    public boolean isRunning() {
        return running;
    }

    /**
     * Start wpa_supplicant on the internal WiFi interface and connect to its control socket.
     * Returns the interface name; throws with the helper's reason when it cannot start.
     */
    public synchronized String start() throws IOException {
        if (running) return iface;
        if (!RootMonitor.rootAvailable()) {
            throw new IOException("root access is needed for the WPS supplicant");
        }
        String name = RootMonitor.findInterface(context);
        if (name == null || name.isEmpty()) {
            throw new IOException("no internal WiFi interface found (wlan0)");
        }
        String helper = context.getApplicationInfo().nativeLibraryDir + "/libopxwps.so";
        if (!new java.io.File(helper).isFile()) {
            throw new IOException("the WPS helper is not present in this build for "
                    + android.os.Build.SUPPORTED_ABIS[0]);
        }
        stopProcess(false);
        replies.clear();
        events.clear();
        startupError = null;
        ready = false;
        iface = name;
        readyLatch = new CountDownLatch(1);

        String command = "cp '" + helper + "' /data/local/tmp/opxwps.bin"
                + " && chmod 755 /data/local/tmp/opxwps.bin"
                + " && exec /data/local/tmp/opxwps.bin --iface " + name
                + " --dir " + DIR;
        ProcessBuilder builder = new ProcessBuilder("su", "-c", command);
        try {
            process = builder.start();
        } catch (IOException failed) {
            throw new IOException("cannot start su: " + failed.getMessage(), failed);
        }
        running = true;
        out = process.getOutputStream();
        reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        drainError(process);
        readerThread = new Thread(this::readLoop, "opx-wps-reader");
        readerThread.setDaemon(true);
        readerThread.start();

        boolean up;
        try {
            up = readyLatch.await(READY_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            up = false;
        }
        if (!up || startupError != null || !ready) {
            String reason = startupError != null ? startupError
                    : "wpa_supplicant did not answer in time";
            stopProcess(true);
            throw new IOException(reason);
        }
        AppLog.info(TAG, "WPS supplicant is up on " + name);
        return name;
    }

    /** Send one control command and wait for its reply line ("" when none arrives). */
    public String command(String cmd) throws IOException {
        if (!running || out == null) throw new IOException("the WPS supplicant is not running");
        synchronized (cmdLock) {
            replies.clear();
            try {
                out.write((cmd + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (IOException failed) {
                throw new IOException("the WPS supplicant pipe is closed: "
                        + failed.getMessage(), failed);
            }
            try {
                String reply = replies.poll(REPLY_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                return reply == null ? "" : reply.trim();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return "";
            }
        }
    }

    /** Next unsolicited wpa_supplicant event line (e.g. {@code <3>WPS-SUCCESS}), or "". */
    public String pollEvent(int timeoutMs) {
        try {
            String line = events.poll(Math.max(0, timeoutMs), TimeUnit.MILLISECONDS);
            return line == null ? "" : line.trim();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    /** The supplicant's config file after a successful WPS exchange (holds the key). */
    public String readConfig() {
        String text = RootMonitor.runSu("cat '" + CONF + "' 2>/dev/null", 5_000L);
        return text == null ? "" : text;
    }

    /** Stop wpa_supplicant and give the WiFi interface back to Android. */
    public synchronized void stop() {
        stopProcess(true);
    }

    private void stopProcess(boolean reenableWifi) {
        boolean wasRunning = running;
        running = false;
        ready = false;
        try {
            if (out != null) {
                out.write("WPS_CANCEL\nTERMINATE\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        } catch (Exception ignored) {
            // The helper may already be gone.
        }
        try {
            if (out != null) out.close();
        } catch (Exception ignored) {
            // Best effort.
        }
        out = null;
        Process current = process;
        process = null;
        if (current != null) {
            try {
                if (!current.waitFor(1_500, TimeUnit.MILLISECONDS)) current.destroyForcibly();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                current.destroyForcibly();
            }
        }
        reader = null;
        readerThread = null;
        synchronized (cmdLock) {
            replies.clear();
        }
        events.clear();
        // Belt and braces: kill a leftover supplicant that still points at our config file
        // (the [w] keeps pkill from matching its own shell command line).
        RootMonitor.runSu("pkill -f '[w]pa_supplicant.*opxwps/wpa.conf' >/dev/null 2>&1; rm -f '"
                + DIR + "/" + iface + "' >/dev/null 2>&1", 3_000L);
        if (reenableWifi && wasRunning) {
            RootMonitor.runSu("svc wifi enable", 4_000L);
            AppLog.info(TAG, "WPS supplicant stopped; Android WiFi re-enabled");
        }
    }

    private void drainError(Process target) {
        Thread drain = new Thread(() -> {
            try (java.io.InputStream err = target.getErrorStream()) {
                byte[] buffer = new byte[512];
                int n;
                while ((n = err.read(buffer)) > 0) {
                    String text = new String(buffer, 0, n, StandardCharsets.UTF_8).trim();
                    if (!text.isEmpty()) AppLog.info(TAG, text);
                }
            } catch (IOException ignored) {
                // Process ended.
            }
        }, "opx-wps-stderr");
        drain.setDaemon(true);
        drain.start();
    }

    private void readLoop() {
        boolean sawReady = false;
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!sawReady) {
                    if (line.startsWith("READY")) {
                        sawReady = true;
                        startupError = null;
                        ready = true;
                        readyLatch.countDown();
                        continue;
                    }
                    if (line.startsWith("ERROR")) {
                        startupError = line.length() > 5 ? line.substring(6).trim() : line;
                        readyLatch.countDown();
                        continue;
                    }
                    // Unexpected output before READY: keep it as the startup error if it is
                    // the only thing the helper ever says, and keep reading.
                    if (!line.isEmpty() && startupError == null) startupError = line.trim();
                    continue;
                }
                if (line.isEmpty()) continue;
                if (line.startsWith("ERROR ")) {
                    events.offer(line);
                } else if (line.startsWith("<")) {
                    events.offer(line);
                } else {
                    replies.offer(line);
                }
            }
        } catch (IOException ignored) {
            // Process ended.
        }
        boolean wasReady = sawReady;
        ready = false;
        CountDownLatch latch = readyLatch;
        if (latch != null && latch.getCount() > 0) {
            if (startupError == null) startupError = "the WPS helper exited before starting";
            latch.countDown();
        }
        if (wasReady && running) {
            events.offer("ERROR the WPS helper stopped");
        }
    }
}
