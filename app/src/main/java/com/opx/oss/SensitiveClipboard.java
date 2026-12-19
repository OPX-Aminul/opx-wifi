package com.opx.oss;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Build;

import android.content.ClipDescription;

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
            clip.getDescription().putExtra(ClipDescription.EXTRA_IS_SENSITIVE, true);
        }
        clipboard.setPrimaryClip(clip);
    }
}
