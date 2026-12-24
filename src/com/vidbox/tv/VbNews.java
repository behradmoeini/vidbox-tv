package com.vidbox.tv;

import android.app.Activity;
import android.app.Dialog;
import android.content.pm.PackageInfo;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

/**
 * "The app was updated, here is what is new": shown once, the first time the app is opened after an
 * update, whoever installed it (the app itself, a store, adb). The lines are the ones packaged with
 * this build ({@code assets/whats-new.txt}), so they need no network.
 */
final class VbNews {
    private static final String SEEN = "news_version"; // versionCode whose news was last seen
    private static WeakReference<Activity> open = new WeakReference<>(null);

    private VbNews() {}

    /**
     * Call when a screen without video comes to the front. {@code then} (may be null) runs once
     * nothing is in the way: at once when there is no news, else when the viewer closes it.
     */
    static void show(final Activity a, final Runnable then) {
        if (open.get() == a) return; // on the screen already
        final int now = due(a);
        if (now == 0) {
            if (then != null) then.run();
            return;
        }
        Dialog d = VbUi.choose(a, "Watch was updated", VbUi.bullets(a, packaged(a)), new String[]{"OK"}, -1, which -> {});
        open = new WeakReference<>(a);
        // Counted as seen when closed (button or Back), not when shown: a screen rebuilt under it shows it again.
        d.setOnDismissListener(x -> {
            open.clear();
            seen(now);
            if (then != null) then.run();
        });
    }

    /** This build's versionCode if its news is still to be shown, else 0. */
    private static int due(Activity a) {
        try {
            PackageInfo pi = a.getPackageManager().getPackageInfo(a.getPackageName(), 0);
            int last = Vb.prefs().getInt(SEEN, 0);
            if (updated(last, pi.versionCode, pi.firstInstallTime != pi.lastUpdateTime)) return pi.versionCode;
            if (last != pi.versionCode) seen(pi.versionCode);
        } catch (Exception ignored) {
        }
        return 0;
    }

    /**
     * {@code last}: the version seen before, 0 if none was noted (a fresh install, or an update from
     * a build older than this message). {@code replaced}: this copy was installed over another one.
     */
    static boolean updated(int last, int now, boolean replaced) {
        return replaced && last < now;
    }

    private static void seen(int version) {
        Vb.prefs().edit().putInt(SEEN, version).apply();
    }

    private static List<String> packaged(Activity a) {
        List<String> out = new ArrayList<>();
        try (InputStream in = a.getAssets().open("whats-new.txt")) {
            out = lines(new BufferedReader(new InputStreamReader(in, "UTF-8")));
        } catch (Exception ignored) {
        }
        if (out.isEmpty()) out.add("Small bug fixes.");
        return out;
    }

    /** The lines to show: not the blank ones, nor those starting with "#". */
    static List<String> lines(BufferedReader r) throws java.io.IOException {
        List<String> out = new ArrayList<>();
        for (String s; (s = r.readLine()) != null; ) {
            s = s.trim();
            if (!s.isEmpty() && !s.startsWith("#")) out.add(s);
        }
        return out;
    }
}
