package com.opx.oss;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * The manifest-declared half of the adapter doorbell: Android can deliver an attach (or a USB
 * permission answer) to this class even when no activity exists yet. The work itself lives in
 * {@link UsbAutoConnect}, so both receivers take exactly the same path.
 */
public class UsbAttachReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        // Exported for the system broadcasts, but nothing else: an arbitrary intent
        // aimed at this component is dropped before it can fake an attach/detach.
        String action = intent == null ? null : intent.getAction();
        if (action == null
                || !(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)
                        || android.hardware.usb.UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)
                        || UsbAutoConnect.ACTION_PERMISSION.equals(action))) {
            return;
        }
        UsbAutoConnect.handle(context, intent);
    }
}
