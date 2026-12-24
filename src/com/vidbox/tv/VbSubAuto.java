package com.vidbox.tv;

import android.util.Log;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Chooses and times the subtitles of the film that is playing, with nobody choosing anything.
 *
 * Everything that might be this film's subtitles is collected: the tracks the stream itself
 * carries and the files OpenSubtitles has for the title, in English and Persian. None of it is
 * believed as it stands. A few minutes of the film's own sound are fetched and every candidate
 * is laid against it ({@link VbSync}): one that belongs shows a clear best shift, which is then
 * applied to it; one made for another cut or another film shows none and is dropped. More sound
 * is fetched (up to four stretches of two and a half minutes, from different parts of the
 * film) until the answer is clear. A Persian file that the sound alone cannot settle is still taken if its lines start
 * and stop with those of an English track that the sound has settled.
 *
 * English is the stream's own track when the sound confirms it, else the best fitting file.
 * Persian is the best fitting file made by a person, else a machine translation of the English,
 * which carries its timing line for line. Only when the sound cannot be had at all (a stream the
 * device cannot read apart from the player) does it fall back on comparing files with the
 * stream's own track, and failing that on the likeliest file by name, marked as not checked.
 */
final class VbSubAuto {
    private static final String TAG = "Vidbox";
    private static final int FILES = 12;
    /** Where in the film the stretches of sound are taken, and how long each is. */
    private static final double[] AT = {0.24, 0.56, 0.40, 0.72};
    private static final double STRETCH_S = 150;
    private static final ExecutorService POOL = Executors.newFixedThreadPool(4);

    /** Called on the main thread, each time the answer improves; {@code done} with the last. */
    interface Listener {
        void chosen(VbSubs.Track en, VbSubs.Track fa, boolean done);
    }

    /** One thing that might be this film's subtitles. */
    private static final class Cand {
        VbSubs.Track track;
        String lang, id;
        VbSync.Fit fit;
        int fitWith = -1; // how many stretches of sound the fit was measured on
    }

    private String imdb;
    private final String type, cacheKey;
    private final long titleId;
    private final boolean series;
    private final int season, episode;
    private final long durationMs;
    private final VbHls.Stream stream;
    private final Set<String> banned;
    private final VbAudio.Pace pace;
    private final Listener listener;
    private volatile boolean cancelled;

    private final Object lock = new Object();
    private boolean ownKnown;
    private final List<Cand> cands = new ArrayList<>();
    private final List<VbSync.Window> sound = new ArrayList<>();
    private boolean soundTried, filesIn;
    private final long started = System.currentTimeMillis();

    /**
     * {@code stream}: what is playing, if it can be read apart from the player, else null.
     * {@code banned}: ids ({@link #idOf}) of subtitles the viewer has said are wrong.
     */
    VbSubAuto(String type, long titleId, String imdb, int season, int episode, long durationMs, VbHls.Stream stream,
              Set<String> banned, String cacheKey, final VbAudio.Pace outer, Listener listener) {
        this.type = type;
        this.titleId = titleId;
        this.imdb = imdb;
        this.cacheKey = cacheKey;
        this.series = Vb.TYPE_TV.equals(type);
        this.season = season;
        this.episode = episode;
        this.durationMs = durationMs;
        this.stream = stream;
        this.banned = banned;
        this.pace = new VbAudio.Pace() {
            @Override
            public boolean stop() {
                return cancelled || outer.stop();
            }

            @Override
            public void breathe() {
                outer.breathe();
            }
        };
        this.listener = listener;
    }

    /** What a chosen track is called in {@code banned}. */
    static String idOf(VbSubs.Track t) {
        return t == null ? null : t.id;
    }

    void start() {
        Thread t = new Thread(this::run, "subtitles");
        t.setPriority(Thread.NORM_PRIORITY - 1);
        t.start();
    }

    void cancel() {
        cancelled = true;
        synchronized (lock) {
            lock.notifyAll();
        }
    }

    /** The stream's own tracks, as read from its page (either may be null). Call once, on any thread. */
    void own(VbSubs.Track en, VbSubs.Track fa) {
        synchronized (lock) {
            if (ownKnown) return;
            add(en, VbSubs.EN, "own:en");
            add(fa, VbSubs.FA, "own:fa");
            ownKnown = true;
            lock.notifyAll();
        }
    }

    private void add(VbSubs.Track t, String lang, String id) {
        if (t == null || banned.contains(id)) return;
        Cand c = new Cand();
        c.track = t;
        c.lang = lang;
        c.id = id;
        t.id = id;
        cands.add(c);
    }

    private void run() {
        try {
            // The files, and the first stretch of sound, at the same time.
            Future<?> files = POOL.submit(this::fetchFiles);
            if (remembered(files)) return;
            boolean readable = stream != null && durationMs > 5 * 60_000L;
            if (readable) {
                for (int i = 0; i < AT.length && !cancelled; i++) {
                    double from = Math.max(60, durationMs / 1000.0 * AT[i] - STRETCH_S / 2);
                    double to = Math.min(durationMs / 1000.0 - 30, from + STRETCH_S);
                    VbSync.Window w = to - from < 60 ? null : VbAudio.window(stream, from, to, pace);
                    if (i == 0) {
                        try {
                            files.get();
                        } catch (Exception ignored) {
                        }
                        waitForOwn(6_000);
                    }
                    if (w == null) {
                        if (i == 0) break; // this stream's sound cannot be had: no point asking again
                        continue;
                    }
                    synchronized (lock) {
                        sound.add(w);
                    }
                    if (decide(false)) return;
                }
            } else {
                try {
                    files.get();
                } catch (Exception ignored) {
                }
            }
            soundTried = true;
            waitForOwn(20_000);
            if (!cancelled) decide(true);
        } catch (Throwable e) {
            Log.i(TAG, "subtitles: " + e);
            if (!cancelled) post(null, null, true);
        }
    }

    private void waitForOwn(long ms) {
        long until = System.currentTimeMillis() + ms;
        synchronized (lock) {
            while (!ownKnown && !cancelled) {
                long left = until - System.currentTimeMillis();
                if (left <= 0) return;
                try {
                    lock.wait(left);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    private void fetchFiles() {
        try {
            if (imdb == null || imdb.isEmpty()) imdb = Vb.detail(type, titleId).imdbId;
        } catch (Exception e) {
            Log.i(TAG, "subtitles (title): " + e);
        }
        if (imdb == null || imdb.isEmpty()) return;
        List<Future<Cand>> jobs = new ArrayList<>();
        for (final String lang : new String[]{VbSubs.EN, VbSubs.FA}) {
            try {
                List<VbSubs.File> list = VbSubs.list(imdb, series, season, episode, lang);
                for (int i = 0; i < Math.min(FILES, list.size()); i++) {
                    final VbSubs.File f = list.get(i);
                    final int index = i, count = list.size();
                    if (banned.contains(f.url)) continue;
                    jobs.add(POOL.submit(() -> {
                        List<VbSubs.Cue> cues = VbSubs.parse(Vb.httpGetCached(f.url, 30L * 24 * 3600_000L));
                        if (cues.size() < 20) return null;
                        Cand c = new Cand();
                        c.track = new VbSubs.Track();
                        c.track.cues = cues;
                        c.track.name = f.name;
                        c.track.index = index;
                        c.track.count = count;
                        c.track.id = f.url;
                        c.lang = lang;
                        c.id = f.url;
                        return c;
                    }));
                }
            } catch (Exception e) {
                Log.i(TAG, "subtitles (" + lang + " list): " + e);
            }
        }
        for (Future<Cand> j : jobs) {
            try {
                Cand c = j.get();
                if (c != null) {
                    synchronized (lock) {
                        cands.add(c);
                    }
                }
            } catch (Exception ignored) {
            }
        }
        filesIn = true;
    }

    /** Work out the best answer from what is known now and report it. True if more sound would not change it. */
    private boolean decide(boolean last) {
        List<Cand> all;
        List<VbSync.Window> ws;
        synchronized (lock) {
            all = new ArrayList<>(cands);
            ws = new ArrayList<>(sound);
        }
        VbSubs.Track en, fa;
        boolean sure;
        if (!ws.isEmpty()) {
            for (Cand c : all) {
                if (c.fitWith == ws.size()) continue;
                c.fit = VbSync.fit(ws, c.track.cues);
                c.fitWith = ws.size();
            }
            Cand ce = best(all, VbSubs.EN), cf = best(all, VbSubs.FA);
            en = ce == null ? null : fitted(ce);
            fa = cf == null ? null : fitted(cf);
            // A Persian file the sound did not settle, but that runs line for line with the English.
            if (fa == null && en != null) fa = besideEnglish(all, en);
            // Clear enough to stop fetching sound: well above what is asked, or steady over three stretches.
            boolean strongEn = ce != null && (ws.size() >= 3 || ce.fit.clear());
            boolean strongFa = cf != null && (ws.size() >= 3 || cf.fit.clear());
            sure = strongEn && (strongFa || fa != null);
            if (!last && !sure) {
                // Not settled yet: show only what is already beyond doubt, never a maybe.
                if (!strongEn) en = null;
                if (!strongFa) fa = null;
            }
            StringBuilder sb = new StringBuilder("subtitles: after " + ws.size() + " stretch(es) of sound");
            for (Cand c : all) {
                sb.append("\n   ").append(c.lang).append(' ').append(c.fit == null ? "too few lines in the sound" : c.fit.toString())
                        .append(c.fit != null && c.fit.good() ? "  FITS  " : "        ").append(c.track.own ? "(the stream's own)" : c.track.name);
            }
            Log.i(TAG, sb.toString());
            if (last || sure) {
                // What could not be settled by sound: the stream's own track before nothing at all.
                if (en == null) en = fallback(all, VbSubs.EN, null);
                if (fa == null && en == null) fa = fallback(all, VbSubs.FA, null);
            }
        } else if (last) {
            // No sound to go by. The stream's own track is the yardstick, as before.
            Cand oe = own(all, VbSubs.EN), of = own(all, VbSubs.FA);
            en = oe == null ? null : oe.track;
            fa = of == null ? null : of.track;
            if (en == null) en = fallback(all, VbSubs.EN, fa);
            if (fa == null) fa = fallback(all, VbSubs.FA, en);
            sure = true;
        } else {
            return false;
        }
        if (cancelled) return true;
        // No Persian made by a person fits: translate the English, which keeps its timing.
        if (fa == null && en != null && (last || sure)) {
            try {
                fa = VbSubs.translate(en);
                if (fa != null) fa.id = "mt:" + en.id;
                if (fa != null && banned.contains(fa.id)) fa = null;
            } catch (Exception e) {
                Log.i(TAG, "subtitles (translation): " + e);
            }
        }
        if (cancelled) return true;
        Log.i(TAG, "subtitles " + (last || sure ? "chosen" : "so far") + " after " + (System.currentTimeMillis() - started) + " ms: English "
                + describe(en) + " | Persian " + describe(fa));
        post(en, fa, last || sure);
        if ((last || sure) && !ws.isEmpty()) remember(en, fa);
        return sure;
    }

    // ---------------------------------------------------------------- what was found before

    private static org.json.JSONObject note(VbSubs.Track t) throws Exception {
        return new org.json.JSONObject().put("id", t.id).put("shift", t.shift).put("scale", t.scale);
    }

    /** Keep an answer the sound settled, so the same copy of the film needs no measuring again. */
    private void remember(VbSubs.Track en, VbSubs.Track fa) {
        if (cacheKey == null || Vb.prefs() == null) return;
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            if (en != null && en.checked && en.id != null) o.put("en", note(en));
            if (fa != null && fa.checked && fa.id != null) o.put("fa", note(fa));
            if (o.length() > 0) Vb.prefs().edit().putString(cacheKey, o.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** Use the answer kept for this copy of the film, if all of it can be had again. */
    private boolean remembered(Future<?> files) {
        String saved = cacheKey == null || Vb.prefs() == null ? null : Vb.prefs().getString(cacheKey, null);
        if (saved == null) return false;
        try {
            org.json.JSONObject o = new org.json.JSONObject(saved);
            files.get();
            if (saved.contains("\"own:")) waitForOwn(15_000);
            VbSubs.Track en = recall(o.optJSONObject("en"), null), fa = recall(o.optJSONObject("fa"), en);
            if ((o.has("en") && en == null) || (o.has("fa") && fa == null) || cancelled) return false;
            Log.i(TAG, "subtitles as measured before: English " + describe(en) + " | Persian " + describe(fa));
            post(en, fa, true);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private VbSubs.Track recall(org.json.JSONObject n, VbSubs.Track en) throws Exception {
        if (n == null) return null;
        String id = n.getString("id");
        if (banned.contains(id)) return null;
        VbSubs.Track t = null;
        if (id.startsWith("mt:")) {
            if (en == null || !id.equals("mt:" + en.id)) return null;
            t = VbSubs.translate(en);
            if (t != null) t.id = id;
            return t;
        }
        synchronized (lock) {
            for (Cand c : cands) if (id.equals(c.id)) t = c.track;
        }
        if (t == null) return null;
        t.shift = n.getInt("shift");
        t.scale = n.getDouble("scale");
        t.checked = true;
        return t;
    }

    static String describe(VbSubs.Track t) {
        if (t == null) return "none";
        String how = t.checked ? String.format(java.util.Locale.US, "in time (%+.1f s%s)", t.shift / 1000f, t.scale != 1 ? ", stretched" : "") : "timing not checked";
        if (t.own) return "the stream's own, " + how;
        if (t.machine) return "machine translation, " + how;
        return "file " + (t.index + 1) + " of " + t.count + ", " + how;
    }

    private void post(final VbSubs.Track en, final VbSubs.Track fa, final boolean done) {
        Vb.MAIN.post(() -> {
            if (!cancelled) listener.chosen(en, fa, done);
        });
    }

    private static Cand own(List<Cand> all, String lang) {
        for (Cand c : all) if (c.track.own && c.lang.equals(lang)) return c;
        return null;
    }

    /** The candidate of a language that the sound says belongs: the stream's own before a file, then the clearest. */
    private static Cand best(List<Cand> all, String lang) {
        Cand best = null;
        for (Cand c : all) {
            if (!c.lang.equals(lang) || c.fit == null || !c.fit.good()) continue;
            if (c.track.own) return c;
            if (best == null || c.fit.z > best.fit.z) best = c;
        }
        return best;
    }

    /** The candidate's track with the measured shift on it. */
    private static VbSubs.Track fitted(Cand c) {
        VbSubs.Track t = c.track;
        // The stream's own track is made for this very copy: within the method's own margin, leave it be.
        boolean asIs = t.own && c.fit.scale == 1 && Math.abs(c.fit.shiftMs) <= 700;
        t.shift = asIs ? 0 : c.fit.shiftMs;
        t.scale = asIs ? 1 : c.fit.scale;
        t.checked = true;
        return t;
    }

    private static VbSubs.Track besideEnglish(List<Cand> all, VbSubs.Track en) {
        // The English lines in film time.
        List<VbSubs.Cue> ref = new ArrayList<>();
        for (VbSubs.Cue c : en.cues) {
            VbSubs.Cue r = new VbSubs.Cue();
            r.start = (int) (c.start * en.scale) + en.shift;
            r.end = (int) (c.end * en.scale) + en.shift;
            ref.add(r);
        }
        for (Cand c : all) {
            if (!c.lang.equals(VbSubs.FA)) continue;
            double[] fit = VbSubs.align(ref, c.track.cues);
            if (fit == null) continue;
            c.track.shift = (int) fit[0];
            c.track.scale = fit[1];
            c.track.checked = true;
            return c.track;
        }
        return null;
    }

    /**
     * Nothing could be checked against sound: the stream's own track, else a file that lines up
     * with {@code other} (the other language, if it is the stream's own), else the likeliest
     * file by name that at least ends where the film does. Marked unchecked unless lined up.
     */
    private VbSubs.Track fallback(List<Cand> all, String lang, VbSubs.Track other) {
        Cand o = own(all, lang);
        if (o != null) return o.track;
        Cand first = null;
        for (Cand c : all) {
            if (!c.lang.equals(lang) || c.track.own) continue;
            if (other != null && other.own) {
                double[] fit = VbSubs.align(other.cues, c.track.cues);
                if (fit != null) {
                    c.track.shift = (int) fit[0];
                    c.track.scale = fit[1];
                    c.track.checked = true;
                    return c.track;
                }
                continue;
            }
            long end = c.track.cues.get(c.track.cues.size() - 1).end;
            if (durationMs > 0 && (end > durationMs + 60_000 || end < durationMs * 0.70)) continue;
            if (first == null) first = c;
        }
        return first == null ? null : first.track;
    }
}
