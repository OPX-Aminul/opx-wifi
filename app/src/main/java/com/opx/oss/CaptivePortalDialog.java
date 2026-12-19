package com.opx.oss;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.core.content.ContextCompat;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;

/**
 * The captive-portal half of Evil Twin, laid out like the rest of Stryker's sheets.
 *
 * The twin AP is hosted by wifi4's own {@code EvilTwinCampaign}; this dialog takes the password
 * a client would submit and asks the engine to check its MIC against the captured handshake.
 * A match stops the campaign and comes back through {@code psk_verified} with the key.
 */
final class CaptivePortalDialog {

    interface Listener {
        void onVerify(String password);
    }

    private final Context context;
    private final Dialog dialog;
    private final Listener listener;
    private final EditText input;
    private final TextView status;
    private final TextView logView;
    private final StringBuilder lines = new StringBuilder();
    private final MaterialButton verify;

    CaptivePortalDialog(Context context, String ssid, Listener listener) {
        this(context, ssid, "default", listener);
    }

    /**
     * The AP crack mode's sheet: same verification flow, but the page copy comes from the
     * template the crack dialog selected (wifi4's own Evil Twin hosts the AP either way).
     */
    CaptivePortalDialog(Context context, String ssid, String template, Listener listener) {
        this.context = context;
        this.listener = listener;
        this.dialog = new Dialog(context);
        dialog.setCancelable(true);

        MaterialCardView card = new MaterialCardView(context);
        card.setCardBackgroundColor(ContextCompat.getColor(context, R.color.light_contrast));
        card.setRadius(dp(6));
        card.setCardElevation(0);
        card.setStrokeColor(ContextCompat.getColor(context, R.color.light_lite_contrast));
        card.setStrokeWidth(dp(1));

        LinearLayout body = new LinearLayout(context);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), dp(20), dp(20), dp(14));

        TextView title = new TextView(context);
        title.setText(templateTitle(template));
        title.setTextColor(ContextCompat.getColor(context, R.color.night_contrast_2));
        title.setTextSize(18);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        body.addView(title);

        TextView target = new TextView(context);
        target.setText(ssid == null || ssid.isEmpty()
                ? context.getString(R.string.wifi_hidden_ssid) : ssid);
        target.setTextColor(ContextCompat.getColor(context, R.color.stryker_accent));
        target.setTextSize(13);
        target.setPadding(0, dp(2), 0, dp(8));
        body.addView(target);

        TextView copy = new TextView(context);
        copy.setText(templateBody(template));
        copy.setTextColor(ContextCompat.getColor(context, R.color.grey));
        copy.setTextSize(12);
        copy.setLineSpacing(0, 1.15f);
        body.addView(copy);

        input = new EditText(context);
        input.setHint("ap".equals(template)
                ? R.string.portal_ap_hint : R.string.wifi_captive_hint);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setTextColor(ContextCompat.getColor(context, R.color.night_contrast_2));
        input.setHintTextColor(ContextCompat.getColor(context, R.color.grey));
        input.setBackgroundResource(R.drawable.bg_field);
        input.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams inputParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        inputParams.topMargin = dp(14);
        body.addView(input, inputParams);

        status = new TextView(context);
        status.setText(R.string.portal_ap_starting);
        status.setTextColor(ContextCompat.getColor(context, R.color.grey));
        status.setTextSize(12);
        status.setPadding(0, dp(6), 0, 0);
        body.addView(status);

        // A small terminal: the AP's own lines stay readable even after Verify writes status.
        logView = new TextView(context);
        logView.setTextColor(ContextCompat.getColor(context, R.color.grey));
        logView.setTextSize(10);
        logView.setTypeface(android.graphics.Typeface.MONOSPACE);
        logView.setPadding(dp(8), dp(8), dp(8), dp(8));
        logView.setBackgroundColor(Color.parseColor("#07080A"));
        logView.setMaxLines(9);
        logView.setVisibility(android.view.View.GONE);
        LinearLayout.LayoutParams logParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        logParams.topMargin = dp(8);
        body.addView(logView, logParams);

        LinearLayout actions = new LinearLayout(context);
        actions.setGravity(Gravity.END);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actionParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        actionParams.topMargin = dp(8);

        MaterialButton copyLog = new MaterialButton(context);
        copyLog.setText(R.string.portal_ap_copy_log);
        copyLog.setTextSize(10);
        copyLog.setTextColor(ContextCompat.getColor(context, R.color.grey));
        copyLog.setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.TRANSPARENT));
        copyLog.setOnClickListener(v -> {
            String text = logText();
            if (!status.getText().toString().isEmpty()) {
                text = status.getText().toString() + "\n" + text;
            }
            SensitiveClipboard.copy(context, "OPX AP log", text);
            status.setText(R.string.portal_ap_log_copied);
        });
        actions.addView(copyLog);

        MaterialButton cancel = new MaterialButton(context);
        cancel.setText(R.string.wifi_captive_cancel);
        cancel.setTextColor(ContextCompat.getColor(context, R.color.grey));
        cancel.setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.TRANSPARENT));
        cancel.setOnClickListener(v -> dismiss());
        actions.addView(cancel);

        verify = new MaterialButton(context);
        verify.setText(R.string.wifi_captive_verify);
        verify.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(context, R.color.stryker_accent)));
        verify.setTextColor(Color.parseColor("#0B0C0E"));
        verify.setCornerRadius(dp(4));
        verify.setOnClickListener(v -> submit());
        actions.addView(verify);
        body.addView(actions, actionParams);

        card.addView(body);
        dialog.setContentView(card);
        if (dialog.getWindow() != null) {
            dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            dialog.getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    void show() {
        if (!dialog.isShowing()) dialog.show();
    }

    void dismiss() {
        if (dialog.isShowing()) dialog.dismiss();
    }

    /** One AP line, kept in a small scroll-free log the user can read or copy. */
    void appendLog(String line) {
        if (line == null || line.trim().isEmpty()) return;
        lines.append(line.trim()).append('\n');
        String[] parts = lines.toString().split("\n");
        if (parts.length > 9) {
            StringBuilder trimmed = new StringBuilder();
            for (int i = parts.length - 9; i < parts.length; i++) {
                trimmed.append(parts[i]).append('\n');
            }
            lines.setLength(0);
            lines.append(trimmed);
        }
        logView.setText(lines.toString().trim());
        logView.setVisibility(android.view.View.VISIBLE);
    }

    String logText() {
        return lines.toString().trim();
    }

    /** Live AP state: what the engine is doing, or why the AP did not come up. */
    void status(String message) {
        if (message == null || message.isEmpty()) return;
        status.setText(message);
        status.setTextColor(ContextCompat.getColor(context, R.color.grey));
    }

    void result(boolean ok, String message) {
        status.setText(message);
        status.setTextColor(ContextCompat.getColor(context, ok ? R.color.green : R.color.red));
        if (ok) {
            verify.setEnabled(false);
            input.setEnabled(false);
        } else {
            verify.setEnabled(true);
        }
    }

    private static int templateTitle(String template) {
        if ("ap".equals(template)) return R.string.portal_ap_title;
        if ("router".equals(template)) return R.string.wifi_portal_router_title;
        if ("hotel".equals(template)) return R.string.wifi_portal_hotel_title;
        return R.string.wifi_portal_default_title;
    }

    private static int templateBody(String template) {
        if ("ap".equals(template)) return R.string.portal_ap_body;
        if ("router".equals(template)) return R.string.wifi_portal_router_body;
        if ("hotel".equals(template)) return R.string.wifi_portal_hotel_body;
        return R.string.wifi_portal_default_body;
    }

    private void submit() {
        String password = input.getText().toString();
        if (password.isEmpty()) {
            status.setText(R.string.wifi_captive_missing);
            status.setTextColor(ContextCompat.getColor(context, R.color.red));
            return;
        }
        verify.setEnabled(false);
        status.setText(R.string.wifi_attack_secret_wait);
        status.setTextColor(ContextCompat.getColor(context, R.color.grey));
        listener.onVerify(password);
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
