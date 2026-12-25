package opx.wifi.engine.chips;

import android.content.Context;

import opx.wifi.AppLog;
import opx.wifi.engine.RootMonitor;

import java.io.IOException;

/**
 * The rooted internal WiFi radio as the engine's {@link Driver}: the phone's own WiFi chip in
 * monitor mode, driven by {@link RootMonitor}. Frames go straight to the Java engine's sink, so
 * the root radio needs no embedded Python at all.
 */
public final class RootChip implements Driver {

    private final Context context;
    private RootMonitor monitor;
    private volatile String macAddress;
    private volatile Driver.FrameSink sink;
    private volatile DisconnectListener disconnectListener;
    private volatile boolean up;

    public RootChip(Context context) {
        this.context = context.getApplicationContext();
    }

    @Override
    public String name() {
        RootMonitor current = monitor;
        String iface = current == null ? null : current.iface();
        return iface == null || iface.isEmpty() ? "rootmon" : iface;
    }

    @Override
    public String mac() {
        return macAddress;
    }

    @Override
    public int[] supportedChannels() {
        int[] channels = new int[CHANNELS_2G.length + CHANNELS_5G.length];
        System.arraycopy(CHANNELS_2G, 0, channels, 0, CHANNELS_2G.length);
        System.arraycopy(CHANNELS_5G, 0, channels, CHANNELS_2G.length, CHANNELS_5G.length);
        return channels;
    }

    @Override
    public FakeMacSupport fakeMacSupport() {
        return FakeMacSupport.NONE;
    }

    @Override
    public void registerDisconnect(DisconnectListener listener) {
        disconnectListener = listener;
    }

    @Override
    public void open() throws IOException {
        if (up) return;
        String iface = RootMonitor.findInterface(context);
        if (iface == null) {
            throw new IOException("no internal WiFi interface found (wlan0)");
        }
        RootMonitor started = new RootMonitor();
        started.start(context, iface, new RootMonitor.Listener() {
            @Override
            public void onFrame(byte[] mpdu, int rssi) {
                deliver(mpdu, rssi);
            }

            @Override
            public void onDisconnected(String reason) {
                up = false;
                Driver.DisconnectListener listener = disconnectListener;
                if (listener != null) listener.onDisconnect();
            }
        });
        monitor = started;
        macAddress = started.mac();
        up = true;
        AppLog.info("OpxRoot", "internal radio " + iface + " is driven by the Java engine");
    }

    /** Hand one captured MPDU to the engine's sink. */
    private void deliver(byte[] mpdu, int rssi) {
        Driver.FrameSink target = sink;
        if (target == null) return;
        try {
            target.onFrame(mpdu, rssi);
        } catch (RuntimeException ignored) {
            // A throwing sink must not stop the radio.
        }
    }

    @Override
    public boolean isUp() {
        return up;
    }

    @Override
    public void setChannel(int channel) throws IOException {
        RootMonitor current = monitor;
        if (!up || current == null) throw new IOException("the internal WiFi monitor is not open");
        current.setChannel(channel);
    }

    @Override
    public void transmit(byte[] mpdu) throws IOException {
        RootMonitor current = monitor;
        if (!up || current == null) throw new IOException("the internal WiFi monitor is not open");
        current.transmit(mpdu);
    }

    @Override
    public void startReceive(FrameSink target) throws IOException {
        sink = target;
    }

    @Override
    public long acksSeen() {
        return 0L;
    }

    @Override
    public void close() {
        release(true);
    }

    /**
     * Release the monitor for the WPS supplicant: the interface stays released from Android's
     * WiFi service (no {@code svc wifi enable}) because wpa_supplicant takes it over next.
     */
    public void closeForSupplicant() {
        release(false);
    }

    private void release(boolean reenableWifi) {
        up = false;
        RootMonitor current = monitor;
        monitor = null;
        if (current != null) {
            try {
                if (reenableWifi) current.stop();
                else current.stopKeepWifiDisabled();
            } catch (RuntimeException failed) {
                AppLog.info("OpxRoot", "stopping the internal monitor: " + failed.getMessage());
            }
        }
    }
}
