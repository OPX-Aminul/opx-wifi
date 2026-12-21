package opx.wifi;

import android.Manifest;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.fragment.app.FragmentTransaction;
import androidx.lifecycle.Lifecycle;

/**
 * Single-activity host for the SIGNAL shell: a brand header with the engine state and the
 * settings gear, a flat command strip of five destinations and the active screen below it.
 */
public class MainActivity extends AppCompatActivity implements OpxService.Listener {

    private static final String STATE_ITEM = "current_item";
    private static final String TAG_PREFIX = "opx-tab-";

    private int currentItem = -1;
    private TextView headerStatus;

    // Command strip cells, parallel to TAB_DESTINATIONS.
    private ImageView[] tabIcons;
    private TextView[] tabLabels;
    private View[] tabIndicators;
    private static final int[] TAB_DESTINATIONS = {
            R.id.nav_home, R.id.nav_wifi, R.id.nav_handshakes,
            R.id.nav_credentials, R.id.nav_logs
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        headerStatus = findViewById(R.id.header_status);

        findViewById(R.id.opx_main_logo).setOnClickListener(v -> open(R.id.nav_home));
        findViewById(R.id.settings_icon).setOnClickListener(v -> open(R.id.nav_settings));

        setupTabs();

        requestRuntimePermissions();

        // The engine ships inside the APK, so the service starts on every launch: there is no
        // runtime to download and no intro gate to wait behind.
        OpxService.start(this);

        if (savedInstanceState == null) {
            open(R.id.nav_home);
        } else {
            // The FragmentManager restored the tab views; show the one that was active.
            currentItem = -1;
            open(savedInstanceState.getInt(STATE_ITEM, R.id.nav_home));
        }
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt(STATE_ITEM, currentItem);
    }

    /**
     * The two runtime grants the app needs from first launch: notifications for the
     * foreground-service notice (API 33+) and location for the built-in radio's scan
     * results. Each is asked at most once here; a later denial is fixed in system
     * settings from the relevant screen. Storage needs no grant any more (the export
     * folder is app-specific).
     */
    private void requestRuntimePermissions() {
        java.util.List<String> missing = new java.util.ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this,
                        Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (ContextCompat.checkSelfPermission(this,
                Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED
                && ContextCompat.checkSelfPermission(this,
                        Manifest.permission.ACCESS_COARSE_LOCATION)
                        != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.ACCESS_FINE_LOCATION);
            missing.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if (!missing.isEmpty()) {
            ActivityCompat.requestPermissions(this,
                    missing.toArray(new String[0]), 1001);
        }
    }

    /** Wires the command strip cells to the five everyday destinations. */
    private void setupTabs() {
        int[] itemIds = {R.id.navbtn_home, R.id.navbtn_wifi, R.id.navbtn_handshakes,
                R.id.navbtn_credentials, R.id.navbtn_logs};
        int[] icons = {R.drawable.home, R.drawable.wifi, R.drawable.handshake_interface,
                R.drawable.key, R.drawable.terminal};
        int[] labels = {R.string.tab_home, R.string.tab_wifi, R.string.tab_captures,
                R.string.tab_keys, R.string.tab_logs};
        tabIcons = new ImageView[itemIds.length];
        tabLabels = new TextView[itemIds.length];
        tabIndicators = new View[itemIds.length];
        for (int i = 0; i < itemIds.length; i++) {
            View item = findViewById(itemIds[i]);
            if (item == null) continue;
            ImageView icon = item.findViewById(R.id.nav_icon);
            TextView label = item.findViewById(R.id.nav_label);
            icon.setImageResource(icons[i]);
            icon.setContentDescription(getString(labels[i]));
            label.setText(labels[i]);
            tabIcons[i] = icon;
            tabLabels[i] = label;
            tabIndicators[i] = item.findViewById(R.id.nav_indicator);
            final int destination = TAB_DESTINATIONS[i];
            item.setOnClickListener(v -> open(destination));
        }
        updateTabs(currentItem);
    }

    /** Highlights the command strip cell matching the visible screen. */
    private void updateTabs(int itemId) {
        if (tabIcons == null) return;
        int active = ContextCompat.getColor(this, R.color.sig_amber);
        int idle = ContextCompat.getColor(this, R.color.sig_dim);
        for (int i = 0; i < TAB_DESTINATIONS.length; i++) {
            boolean selected = TAB_DESTINATIONS[i] == itemId;
            if (tabIcons[i] != null) {
                tabIcons[i].setColorFilter(selected ? active : idle);
            }
            if (tabLabels[i] != null) {
                tabLabels[i].setTextColor(selected ? active : idle);
                tabLabels[i].setTypeface(selected ? Typeface.DEFAULT_BOLD
                        : Typeface.DEFAULT);
            }
            if (tabIndicators[i] != null) {
                tabIndicators[i].setVisibility(selected ? View.VISIBLE : View.INVISIBLE);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Registered even when the service does not exist yet: the state is process-wide, so the
        // header follows the engine to "ready" exactly like the notification does.
        OpxService.addListener(this);
        // Back from any screen: if an adapter is plugged in without its permission, this is
        // where the prompt appears — no WiFi screen needed.
        UsbAutoConnect.resume(this);
        applyRuntimeState();
        updateTabs(currentItem);
    }

    @Override
    protected void onPause() {
        super.onPause();
        OpxService.removeListener(this);
    }

    private void applyRuntimeState() {
        if (headerStatus == null) return;
        int state = OpxService.getState();
        int color;
        switch (state) {
            case OpxService.STATE_READY:
                headerStatus.setText(R.string.notification_state_ready);
                color = R.color.sig_green;
                break;
            case OpxService.STATE_FAILED:
                headerStatus.setText(R.string.notification_state_failed);
                color = R.color.sig_red;
                break;
            case OpxService.STATE_INSTALLING:
                headerStatus.setText(R.string.notification_state_installing);
                color = R.color.sig_amber;
                break;
            case OpxService.STATE_STOPPED:
                headerStatus.setText(R.string.engine_stopped);
                color = R.color.sig_dim;
                break;
            default:
                headerStatus.setText(R.string.notification_state_starting);
                color = R.color.sig_amber;
                break;
        }
        headerStatus.setTextColor(ContextCompat.getColor(this, color));
    }

    /** Opens one destination; also used by the Home command list. */
    void open(int itemId) {
        if (itemId == currentItem) {
            updateTabs(itemId);
            return;
        }
        currentItem = itemId;
        updateTabs(itemId);

        // Tabs are kept alive and shown/hidden instead of rebuilt on every tap. The previous
        // screen switches instantly and keeps its list while the new request refreshes it.
        FragmentManager manager = getSupportFragmentManager();
        String tag = TAG_PREFIX + itemId;
        Fragment target = manager.findFragmentByTag(tag);
        boolean exists = target != null && target.isAdded();
        if (target == null) target = createFragment(itemId);

        FragmentTransaction transaction = manager.beginTransaction();
        for (Fragment other : manager.getFragments()) {
            if (other == null || other == target || !other.isAdded()) continue;
            if (!other.isHidden()) transaction.hide(other);
            transaction.setMaxLifecycle(other, Lifecycle.State.STARTED);
        }
        if (exists) {
            if (target.isHidden()) transaction.show(target);
        } else {
            transaction.add(R.id.content_frame, target, tag);
        }
        transaction.setMaxLifecycle(target, Lifecycle.State.RESUMED);
        transaction.commitNow();
    }

    private static Fragment createFragment(int itemId) {
        if (itemId == R.id.nav_logs) return new LogsFragment();
        if (itemId == R.id.nav_about) return new AboutFragment();
        if (itemId == R.id.nav_wifi) return new WifiFragment();
        if (itemId == R.id.nav_handshakes) return new HandshakesFragment();
        if (itemId == R.id.nav_credentials) return new CredentialsFragment();
        if (itemId == R.id.nav_settings) return new SettingsFragment();
        return new HomeFragment();
    }

    // --------------------------------------------------------- OpxService.Listener

    @Override
    public void onEngineStateChanged() {
        runOnUiThread(this::applyRuntimeState);
    }
}
