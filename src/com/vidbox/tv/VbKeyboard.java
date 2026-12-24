package com.vidbox.tv;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The Search tab's own on-screen keyboard, so the TV's system keyboard never opens: that one takes
 * the focus, switches language and corrects words by itself, and is hard to leave with a remote.
 *
 * Letters are laid out in alphabetical order (easier to find with a D-pad than a typing layout),
 * Persian right to left or English left to right, with one key to switch. Every key press reports
 * the whole text to the listener, so results can follow as the viewer types.
 */
final class VbKeyboard {
    interface Listener {
        void changed(String text);
    }

    private static final String[] FA = {
            "ا", "آ", "ب", "پ", "ت", "ث", "ج", "چ", "ح", "خ", "د", "ذ",
            "ر", "ز", "ژ", "س", "ش", "ص", "ض", "ط", "ظ", "ع", "غ", "ف",
            "ق", "ک", "گ", "ل", "م", "ن", "و", "ه", "ی"};
    private static final String[] EN = {
            "a", "b", "c", "d", "e", "f", "g", "h", "i", "j", "k", "l",
            "m", "n", "o", "p", "q", "r", "s", "t", "u", "v", "w", "x",
            "y", "z", "0", "1", "2", "3", "4", "5", "6", "7", "8", "9"};
    private static final int COLS = 12;

    final LinearLayout view;
    private final LinearLayout letters;
    private final TextView langKey;
    private final Context c;
    private final Listener listener;
    private final StringBuilder text = new StringBuilder();
    private boolean fa;
    private View lastKey;

    VbKeyboard(Context c, Listener listener) {
        this.c = c;
        this.listener = listener;
        fa = "fa".equals(Vb.prefs().getString("keyboard", "en"));

        view = new LinearLayout(c);
        view.setOrientation(LinearLayout.VERTICAL);
        letters = new LinearLayout(c);
        letters.setOrientation(LinearLayout.VERTICAL);
        view.addView(letters, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout fn = row();
        fn.addView(key("Space", () -> type(" ")), weight(4));
        fn.addView(key("⌫  Delete", this::backspace), weight(3));
        fn.addView(key("Clear", this::clear), weight(3));
        langKey = key("", this::switchLanguage);
        fn.addView(langKey, weight(2));
        view.addView(fn, new LinearLayout.LayoutParams(-1, -2));
        build();
    }

    String text() {
        return text.toString();
    }

    /** Focus the key used last (or the first letter). */
    void focus() {
        View k = lastKey != null && lastKey.getParent() != null ? lastKey : firstKey();
        if (k != null) k.requestFocus();
    }

    private View firstKey() {
        if (letters.getChildCount() == 0) return null;
        LinearLayout r = (LinearLayout) letters.getChildAt(0);
        return r.getChildCount() == 0 ? null : r.getChildAt(0);
    }

    private void build() {
        letters.removeAllViews();
        String[] keys = fa ? FA : EN;
        for (int i = 0; i < keys.length; i += COLS) {
            LinearLayout r = row();
            // Persian reads from the right, English from the left.
            r.setLayoutDirection(fa ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);
            for (int k = i; k < i + COLS; k++) {
                if (k < keys.length) {
                    final String s = keys[k];
                    r.addView(key(s, () -> type(s)), weight(1));
                } else {
                    r.addView(new View(c), weight(1)); // keeps a short last row in the same columns
                }
            }
            letters.addView(r, new LinearLayout.LayoutParams(-1, -2));
        }
        langKey.setText(fa ? "English" : "فارسی");
    }

    private void type(String s) {
        if (s.equals(" ") && (text.length() == 0 || text.charAt(text.length() - 1) == ' ')) return;
        if (text.length() >= 40) return;
        text.append(s);
        listener.changed(text.toString());
    }

    private void backspace() {
        if (text.length() == 0) return;
        text.setLength(text.length() - 1);
        listener.changed(text.toString());
    }

    private void clear() {
        if (text.length() == 0) return;
        text.setLength(0);
        listener.changed("");
    }

    private void switchLanguage() {
        fa = !fa;
        Vb.prefs().edit().putString("keyboard", fa ? "fa" : "en").apply();
        build();
        langKey.requestFocus();
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(c);
        r.setOrientation(LinearLayout.HORIZONTAL);
        return r;
    }

    private LinearLayout.LayoutParams weight(float w) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, VbUi.dp(c, 40), w);
        int m = VbUi.dp(c, 3);
        p.setMargins(m, m, m, m);
        return p;
    }

    private TextView key(String label, final Runnable action) {
        final TextView t = VbUi.pill(c, label);
        t.setPadding(0, 0, 0, 0);
        t.setTextSize(17);
        t.setOnClickListener(v -> {
            lastKey = v;
            action.run();
        });
        return t;
    }
}
