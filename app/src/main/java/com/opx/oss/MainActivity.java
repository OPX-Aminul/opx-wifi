package com.opx.oss;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.GravityCompat;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.fragment.app.Fragment;

/**
 * Single-activity host, laid out like Stryker's shell: a light toolbar with the brand and a menu
 * button, and a custom drawer (logo, runtime status card, sectioned rows) instead of a
 * NavigationView.
 */
public class MainActivity extends AppCompatActivity implements OpxService.Listener {

    private DrawerLayout drawer;
    private int currentItem = -1;
    private TextView runtimeStatus;

    private View rowHome;
    private View rowLogs;
    private View rowWifi;
    private View rowHandshakes;
    private View rowCredentials;
    private View rowAbout;
    private View rowSettings;

    // Bottom navigation, parallel to BOTTOM_DESTINATIONS.
    private ImageView[] bottomIcons;
    private TextView[] bottomLabels;
    private View[] bottomIndicators;
    private static final int[] BOTTOM_DESTINATIONS = {
            R.id.nav_home, R.id.nav_wifi, R.id.nav_handshakes,
            R.id.nav_credentials, R.id.nav_logs
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        drawer = findViewById(R.id.drawer_layout);
        runtimeStatus = findViewById(R.id.drawer_runtime_status);

        findViewById(R.id.menu_img).setOnClickListener(v -> drawer.openDrawer(GravityCompat.START));
        findViewById(R.id.settings_icon).setOnClickListener(v -> open(R.id.nav_settings));
        findViewById(R.id.menu_close_drawer).setOnClickListener(v -> drawer.closeDrawer(GravityCompat.START));

        TextView version = findViewById(R.id.drawer_version);
        try {
            String name = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            version.setText("v" + name);
        } catch (Exception ignored) {
            version.setText(R.string.about_version_unknown);
        }
        TextView arch = findViewById(R.id.drawer_arch_badge);
        try {
            // The runtime that is actually installed (32-bit phones show arm, 64-bit aarch64).
            arch.setText(OpxRuntime.arch(MainActivity.this));
        } catch (RuntimeException ignored) {
            arch.setText("—");
        }

        rowHome = findViewById(R.id.dashboard_item);
        rowLogs = findViewById(R.id.logs_item);
        rowWifi = findViewById(R.id.wifi_item);
        rowHandshakes = findViewById(R.id.handshakes_item);
        rowCredentials = findViewById(R.id.credentials_item);
        rowAbout = findViewById(R.id.about_item);
        rowSettings = findViewById(R.id.settings_item);
        decorate(rowHome, R.drawable.home, R.string.nav_home);
        decorate(rowLogs, R.drawable.terminal, R.string.nav_logs);
        decorate(rowWifi, R.drawable.wifi, R.string.nav_wifi);
        decorate(rowHandshakes, R.drawable.handshake_interface, R.string.nav_handshakes);
        decorate(rowCredentials, R.drawable.key, R.string.nav_credentials);
        decorate(rowAbout, R.drawable.info_outlined, R.string.nav_about);
        decorate(rowSettings, R.drawable.settings, R.string.nav_settings);

        rowHome.setOnClickListener(v -> open(R.id.nav_home));
        rowLogs.setOnClickListener(v -> open(R.id.nav_logs));
        rowWifi.setOnClickListener(v -> open(R.id.nav_wifi));
        rowHandshakes.setOnClickListener(v -> open(R.id.nav_handshakes));
        rowCredentials.setOnClickListener(v -> open(R.id.nav_credentials));
        rowAbout.setOnClickListener(v -> open(R.id.nav_about));
        rowSettings.setOnClickListener(v -> open(R.id.nav_settings));

        setupBottomNav();

        requestRuntimePermissions();

        // The engine ships inside the APK, so the service starts on every launch: there is no
        // runtime to download and no intro gate to wait behind.
        OpxService.start(this);

        if (savedInstanceState == null) open(R.id.nav_home);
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

    private void decorate(View row, int iconRes, int titleRes) {
        ImageView icon = row.findViewById(R.id.row_icon);
        TextView title = row.findViewById(R.id.row_title);
        icon.setImageResource(iconRes);
        title.setText(titleRes);
    }

    /** Wires the Aurora bottom bar to the same destinations as the drawer rows. */
    private void setupBottomNav() {
        int[] itemIds = {R.id.navbtn_home, R.id.navbtn_wifi, R.id.navbtn_handshakes,
                R.id.navbtn_credentials, R.id.navbtn_logs};
        int[] icons = {R.drawable.home, R.drawable.wifi, R.drawable.handshake_interface,
                R.drawable.key, R.drawable.terminal};
        int[] labels = {R.string.nav_home, R.string.nav_wifi, R.string.nav_handshakes,
                R.string.nav_credentials, R.string.nav_logs};
        bottomIcons = new ImageView[itemIds.length];
        bottomLabels = new TextView[itemIds.length];
        bottomIndicators = new View[itemIds.length];
        for (int i = 0; i < itemIds.length; i++) {
            View item = findViewById(itemIds[i]);
            if (item == null) continue;
            ImageView icon = item.findViewById(R.id.nav_icon);
            TextView label = item.findViewById(R.id.nav_label);
            icon.setImageResource(icons[i]);
            icon.setContentDescription(getString(labels[i]));
            label.setText(labels[i]);
            bottomIcons[i] = icon;
            bottomLabels[i] = label;
            bottomIndicators[i] = item.findViewById(R.id.nav_indicator);
            final int destination = BOTTOM_DESTINATIONS[i];
            item.setOnClickListener(v -> open(destination));
        }
        updateBottomNav(currentItem);
    }

    /** Highlights the bottom-bar destination matching the visible screen. */
    private void updateBottomNav(int itemId) {
        if (bottomIcons == null) return;
        int active = ContextCompat.getColor(this, R.color.stryker_accent);
        int idle = ContextCompat.getColor(this, R.color.grey);
        for (int i = 0; i < BOTTOM_DESTINATIONS.length; i++) {
            boolean selected = BOTTOM_DESTINATIONS[i] == itemId;
            if (bottomIcons[i] != null) {
                bottomIcons[i].setColorFilter(selected ? active : idle);
            }
            if (bottomLabels[i] != null) {
                bottomLabels[i].setTextColor(selected ? active : idle);
                bottomLabels[i].setTypeface(selected ? Typeface.DEFAULT_BOLD
                        : Typeface.DEFAULT);
            }
            if (bottomIndicators[i] != null) {
                bottomIndicators[i].setVisibility(selected ? View.VISIBLE : View.INVISIBLE);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Registered even when the service does not exist yet: the state is process-wide, so the
        // drawer follows the engine to "ready" exactly like the notification does.
        OpxService.addListener(this);
        // Back from the intro (or any other screen): if an adapter is plugged in without its
        // permission, this is where the prompt appears — no WiFi screen needed.
        UsbAutoConnect.resume(this);
        applyRuntimeState();
        updateBottomNav(currentItem);
    }

    @Override
    protected void onPause() {
        super.onPause();
        OpxService.removeListener(this);
    }

    private void applyRuntimeState() {
        if (runtimeStatus == null) return;
        int state = OpxService.getState();
        switch (state) {
            case OpxService.STATE_READY:
                runtimeStatus.setText(R.string.notification_state_ready);
                break;
            case OpxService.STATE_FAILED:
                runtimeStatus.setText(R.string.notification_state_failed);
                break;
            case OpxService.STATE_INSTALLING:
                runtimeStatus.setText(R.string.notification_state_installing);
                break;
            case OpxService.STATE_STOPPED:
                runtimeStatus.setText(R.string.engine_stopped);
                break;
            default:
                runtimeStatus.setText(R.string.notification_state_starting);
                break;
        }
    }

    /** Opens one destination; also used by the Home tiles. */
    void open(int itemId) {
        if (itemId == currentItem) {
            updateBottomNav(itemId);
            drawer.closeDrawer(GravityCompat.START);
            return;
        }
        currentItem = itemId;
        updateBottomNav(itemId);
        Fragment target;
        if (itemId == R.id.nav_logs) {
            target = new LogsFragment();
        } else if (itemId == R.id.nav_about) {
            target = new AboutFragment();
        } else if (itemId == R.id.nav_wifi) {
            target = new WifiFragment();
        } else if (itemId == R.id.nav_handshakes) {
            target = new HandshakesFragment();
        } else if (itemId == R.id.nav_credentials) {
            target = new CredentialsFragment();
        } else if (itemId == R.id.nav_settings) {
            target = new SettingsFragment();
        } else {
            target = new HomeFragment();
        }
        // Stryker's screen transition: fade + settle, both directions.
        getSupportFragmentManager()
                .beginTransaction()
                .setCustomAnimations(R.anim.nav_fade_enter, R.anim.nav_fade_exit,
                        R.anim.nav_fade_enter, R.anim.nav_fade_exit)
                .replace(R.id.content_frame, target)
                .commit();

        rowHome.setActivated(itemId == R.id.nav_home);
        rowLogs.setActivated(itemId == R.id.nav_logs);
        rowWifi.setActivated(itemId == R.id.nav_wifi);
        rowHandshakes.setActivated(itemId == R.id.nav_handshakes);
        rowCredentials.setActivated(itemId == R.id.nav_credentials);
        rowAbout.setActivated(itemId == R.id.nav_about);
        rowSettings.setActivated(itemId == R.id.nav_settings);
        drawer.closeDrawer(GravityCompat.START);
    }

    @Override
    public void onBackPressed() {
        if (drawer.isDrawerOpen(GravityCompat.START)) {
            drawer.closeDrawer(GravityCompat.START);
            return;
        }
        super.onBackPressed();
    }

    // --------------------------------------------------------- OpxService.Listener

    @Override
    public void onEngineStateChanged() {
        runOnUiThread(this::applyRuntimeState);
    }
}
