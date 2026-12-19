package com.opx.oss;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;
import android.os.PersistableBundle;

/**
 * Clipboard writes for anything that can carry a secret (recovered keys, crack results,
 * logs). On API 33+ the clip is marked sensitive, so the system hides its preview in
 * the clipboard UI and password managers do not index it.
 */
final class SensitiveClipboard {

    private SensitiveClipboard() {
    }

    static void copy(Context context, String label, String text) {
        if (context == null || text == null) return;
        ClipboardManager clipboard = (ClipboardManager) context
                .getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null) return;
        ClipData clip = ClipData.newPlainText(label, text);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            markSensitive(clip);
        }
        clipboard.setPrimaryClip(clip);
    }

    /**
     * Marks the clip sensitive via the description extras. Done by reflection on
     * {@code getExtras}/{@code setExtras} so this compiles against every SDK level:
     * ClipDescription exposes no direct boolean putExtra for the flag.
     */
    private static void markSensitive(ClipData clip) {
        try {
            Object description = clip.getDescription();
            Object extras = description.getClass().getMethod("getExtras").invoke(description);
            if (extras instanceof PersistableBundle) {
                ((PersistableBundle) extras).putBoolean(
                        ClipDescription.EXTRA_IS_SENSITIVE, true);
                return;
            }
        } catch (Exception ignored) {
            // Fall through to setExtras below.
        }
        try {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().getClass()
                    .getMethod("setExtras", PersistableBundle.class)
                    .invoke(clip.getDescription(), extras);
        } catch (Exception ignored) {
            // Best effort: an unmarked clip is still copied, just preview-visible.
        }
    }
}
