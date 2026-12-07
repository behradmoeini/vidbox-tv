package com.vidbox.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MimeTypes;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.Player;
import androidx.media3.common.VideoSize;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.DefaultLoadControl;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.hls.HlsMediaSource;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Full-screen player.
 *
 * The stream servers are web pages with their own players, made for a mouse: left to themselves
 * they sit paused and muted waiting for a click, and open adverts. So the page is opened out of
 * sight in a WebView; once its video element has a film in it, the picture alone is shown
 * full-screen and that element is driven from here (play, pause, seek, speed). The controls on
 * screen are this app's own and the remote never reaches the page.
 *
 * A server whose page has no video within {@link #FIND_MS} is skipped for the next one, and how
 * each server did is remembered ({@link Vb#serverResult}), so the next film starts with the one
 * that is working best right now.
 *
 * Remote: Left/Right seek (faster when held), OK play/pause. Down opens the button row: previous
 * episode, back 10 s, play/pause, forward 10 s, next episode, subtitles, speed, server. Up or Back
 * leaves it.
 *
 * Subtitles are the app's own ({@link VbSubs}), drawn inside the page over the picture and timed by
 * the page's own video clock.
 *
 * Native playback: the page is only needed to find the stream. As soon as it asks for an HLS
 * playlist (or a film file), that address, with the headers the page sent, is handed to ExoPlayer
 * (the player «شبکه نمایش خانگی» uses), the page is silenced, and the picture comes from ExoPlayer
 * on a surface of its own: the TV's hardware decoder at full size, the best rendition the
 * connection carries (it starts from the top instead of climbing up from the lowest, as the pages'
 * web players do), and a long read-ahead buffer. Subtitles are then drawn by the app over it. If
 * ExoPlayer cannot play that address, the page's own video is used as before.
 */
public class VbPlayerActivity extends Activity {
    private static final String TAG = "Vidbox";
    private static final long FIND_MS = 40_000, STALL_MS = 30_000;
    private static final float[] SPEEDS = {0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f};

    /** Advertising hosts the server pages load; refused so they cost no time. */
    private static final String[] BLOCKED = {
            "doubleclick.net", "googlesyndication.com", "google-analytics.com", "googletagmanager.com",
            "adsterra", "popads.net", "propellerads", "exoclick.com", "juicyads.com", "clickadu.com",
            "popcash.net", "hilltopads", "trafficjunky.com", "monetag.com", "adkeeper", "onclickads",
            "histats.com", "disqus.com", "facebook.net", "cloudflareinsights.com"};

    private Vb.Item item;
    private String imdbId, probe, probeFlags = "";
    private int season, episode;
    private int[] seasonNumbers, seasonCounts;

    // The server's page
    private WebView web;
    private FrameLayout webHolder;
    private View cover;
    private final List<Integer> order = new ArrayList<>(); // servers still to try, in order
    private int serverIdx = -1;
    private long findStarted;
    private boolean webPaused, webEnded;
    private long webPos, webDur, webBuffered;

    private boolean prepared, failed, started;
    private int generation, retries;
    private long resumeAt, lastPos, duration, seekTarget = -1, waitingSince, lastSave;

    // Native playback (ExoPlayer) of the stream the page asked for
    private static final long NATIVE_WAIT_MS = 15_000;
    private ExoPlayer exo;
    private SurfaceView surface;
    private boolean nat;            // ExoPlayer is the one playing
    private long natAsked;          // when ExoPlayer was given the address (0: not for this page)
    private boolean natBroken;      // ExoPlayer failed on this server's stream: use the page this time
    private String natUrl;
    /** Subtitle files the page fetched for this stream: {url, "en"/"fa", Referer}. Its own, so in time. */
    private final List<String[]> pageSubFiles = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final java.util.Set<String> natSkip = new java.util.HashSet<>(); // short playlists: adverts
    private int natHeight;
    private TextView natSub;
    private int[][] natCueA = new int[0][], natCueB = new int[0][];
    private String[] natTextA = new String[0], natTextB = new String[0];

    // How smoothly the current server plays (Vb.serverSmooth): time watching and time stuck loading.
    private long smoothPlayMs, smoothBufMs, smoothTick, smoothGraceUntil;
    private int smoothServer = -1; // the server those times belong to

    private FrameLayout root;
    private View overlay;
    private TextView title, subtitle, now, total, center;
    private Ctl playBtn, speedBtn, serverBtn, subBtn;
    private final List<View> row = new ArrayList<>(); // the controls along the bottom, left to right
    private boolean shown = true;
    private static final long HIDE_MS = 4500;

    // Subtitles
    private static final String[] SUB_MODES = {"Off", "English", "فارسی", "English + فارسی"};
    private int subMode;            // index in SUB_MODES
    private static final String[] SUB_SIZES = {"Small", "Medium", "Large", "Extra large"};
    private static final float[] SUB_SCALE = {0.8f, 1f, 1.25f, 1.5f};

    /** How large the viewer wants the words, as a factor (kept for every film). */
    private float subScale() {
        int i = Math.max(0, Math.min(SUB_SCALE.length - 1, Vb.prefs().getInt("sub_size", 1)));
        return SUB_SCALE[i];
    }
    private int subOffset;          // ms; positive = the words come later
    private boolean subHasOwn;      // the server carries subtitle tracks of its own for this stream
    private List<VbSubs.File> subFilesEn, subFilesFa;
    private VbSubs.Track subEn, subFa;
    private String subKey;          // the film or episode the fields above belong to
    private boolean subLoading, subLifted;
    private android.app.Dialog subDialog;
    private TextView subInfo;
    private float speed = 1f;
    private Ring spinner;
    private Bar bar;

    private final Runnable hide = () -> {
        if (playing() && seekTarget < 0 && !failed) setShown(false);
    };
    private final Runnable commitSeek = this::commitSeek;
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            onTick();
            Vb.MAIN.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Vb.init(this);
        try {
            item = Vb.Item.fromJson(new JSONObject(getIntent().getStringExtra("item_json")));
        } catch (Exception e) {
            finish();
            return;
        }
        imdbId = getIntent().getStringExtra("imdb_id");
        probe = getIntent().getStringExtra("probe");
        if (probe != null) {
            probeFlags = probe.replaceAll("[0-9]", "");
            probe = probe.replaceAll("[^0-9]", "");
        }
        season = getIntent().getIntExtra("season", 1);
        episode = getIntent().getIntExtra("episode", 1);
        seasonNumbers = getIntent().getIntArrayExtra("season_numbers");
        seasonCounts = getIntent().getIntArrayExtra("season_counts");
        if (b != null) {
            season = b.getInt("season", season);
            episode = b.getInt("episode", episode);
        } else if (getIntent().getBooleanExtra("startOver", false)) {
            Vb.clearPosition(key());
        }

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().setBackgroundDrawable(new ColorDrawable(Color.BLACK));
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
        speed = Vb.prefs().getFloat("speed", 1f);
        subMode = Math.max(0, Math.min(SUB_MODES.length - 1, Vb.prefs().getInt("sub_mode", 2)));

        root = new FrameLayout(this);
        root.setFocusable(true);
        root.setBackgroundColor(Color.BLACK);
        // The server's page, underneath everything: it has to be laid out and "visible" to run, but
        // it is never seen (the black cover is on top of it) and never gets the remote's keys.
        webHolder = new FrameLayout(this);
        webHolder.setDescendantFocusability(FrameLayout.FOCUS_BLOCK_DESCENDANTS);
        root.addView(webHolder, new FrameLayout.LayoutParams(-1, -1));
        surface = new SurfaceView(this);
        // Above any other video surface of this window: the hidden page's WebView draws through a
        // layer of its own ("Webview Overlay") that otherwise covers this picture with black.
        surface.setZOrderMediaOverlay(true);
        surface.setVisibility(View.GONE);
        root.addView(surface, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        natSub = new TextView(this);
        natSub.setTextColor(Color.WHITE);
        natSub.setGravity(Gravity.CENTER);
        natSub.setTypeface(VbUi.font(this, true));
        natSub.setShadowLayer(VbUi.dp(this, 4), 0, 0, Color.BLACK);
        natSub.setLineSpacing(0, 1.1f);
        natSub.setVisibility(View.GONE);
        FrameLayout.LayoutParams sl = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        sl.leftMargin = sl.rightMargin = VbUi.dp(this, 60);
        root.addView(natSub, sl);
        cover = new View(this);
        cover.setBackgroundColor(Color.BLACK);
        root.addView(cover, new FrameLayout.LayoutParams(-1, -1));

        spinner = new Ring(this);
        root.addView(spinner, new FrameLayout.LayoutParams(VbUi.dp(this, 64), VbUi.dp(this, 64), Gravity.CENTER));

        center = VbUi.label(this, "", 20, Color.WHITE, true);
        center.setGravity(Gravity.CENTER);
        center.setPadding(VbUi.dp(this, 20), VbUi.dp(this, 10), VbUi.dp(this, 20), VbUi.dp(this, 10));
        center.setBackground(VbUi.round(0xC0000000, VbUi.dp(this, 14), 0, 0));
        center.setVisibility(View.GONE);
        FrameLayout.LayoutParams cl = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER);
        cl.topMargin = VbUi.dp(this, 90);
        root.addView(center, cl);

        // Controls, as in «شبکه نمایش خانگی» (design "floating bar"): the title in a small box at the
        // top, and the seek line and every button in one rounded box floating over the bottom of
        // the picture. No shade over the whole width, so the picture stays clear.
        FrameLayout ov = new FrameLayout(this);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setBackground(VbUi.round(BOX, dp(16), 0, 0));
        head.setPadding(dp(20), dp(12), dp(20), dp(14));
        title = VbUi.label(this, "", 22, Color.WHITE, true);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setMaxWidth(getResources().getDisplayMetrics().widthPixels / 2);
        head.addView(title);
        subtitle = VbUi.label(this, "", 14, 0xCCFFFFFF, false);
        head.addView(subtitle);
        FrameLayout.LayoutParams tl = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.LEFT);
        tl.setMargins(dp(48), dp(32), 0, 0);
        ov.addView(head, tl);

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setBackground(VbUi.round(BOX, dp(30), 0, 0));
        bottom.setClipChildren(false); // the seek bubble rises above the box
        bottom.setClipToPadding(false);
        bottom.setPadding(dp(20), dp(12), dp(20), dp(4));
        LinearLayout line = new LinearLayout(this);
        line.setClipChildren(false);
        line.setClipToPadding(false);
        line.setGravity(Gravity.BOTTOM);
        line.setPadding(dp(14), dp(4), dp(14), dp(6));
        now = timeLabel(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        total = timeLabel(Gravity.RIGHT | Gravity.CENTER_VERTICAL);
        bar = new Bar(this);
        bar.setOnFocusChangeListener((v, f) -> now.setTextColor(f ? VbUi.ACCENT : Color.WHITE));
        bar.setOnClickListener(v -> {
            if (seekTarget >= 0) commitSeekNow();
            else toggle();
        });
        line.addView(now, new LinearLayout.LayoutParams(dp(84), dp(Bar.TRACK_FROM_BOTTOM * 2)));
        line.addView(bar, new LinearLayout.LayoutParams(0, dp(Bar.HEIGHT), 1f));
        line.addView(total, new LinearLayout.LayoutParams(dp(84), dp(Bar.TRACK_FROM_BOTTOM * 2)));
        bottom.addView(line);

        // Round buttons on the left, the settings (subtitles, speed, server) on the right: two
        // groups that can never run into each other, whatever the values say.
        FrameLayout rowFrame = new FrameLayout(this);
        final LinearLayout transport = new LinearLayout(this);
        transport.setGravity(Gravity.TOP | Gravity.LEFT);
        boolean series = Vb.TYPE_TV.equals(item.type);
        if (series) addCtl(transport, Ctl.PREV, "Previous episode", 48, v -> jump(-1));
        addCtl(transport, Ctl.BACK10, "Back 10 s", 48, v -> nudge(-1, 0));
        playBtn = addCtl(transport, Ctl.PAUSE, "Pause", 60, v -> toggle());
        addCtl(transport, Ctl.FWD10, "Forward 10 s", 48, v -> nudge(1, 0));
        if (series) addCtl(transport, Ctl.NEXT, "Next episode", 48, v -> jump(1));
        rowFrame.addView(transport, new FrameLayout.LayoutParams(-2, -2, Gravity.LEFT | Gravity.TOP));
        final LinearLayout extras = new LinearLayout(this);
        extras.setGravity(Gravity.TOP);
        subBtn = addCtl(extras, Ctl.TEXT, "Subtitles", 48, v -> subtitlePanel());
        speedBtn = addCtl(extras, Ctl.TEXT, "Speed", 48, v -> nextSpeed());
        serverBtn = addCtl(extras, Ctl.TEXT, "Server", 48, v -> pickServer());
        rowFrame.addView(extras, new FrameLayout.LayoutParams(-2, -2, Gravity.RIGHT | Gravity.TOP));
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(-1, -2);
        rl.topMargin = dp(2);
        bottom.addView(rowFrame, rl);
        FrameLayout.LayoutParams bl = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        int side = getResources().getDisplayMetrics().widthPixels / 10; // the box spans the middle 80%
        bl.setMargins(side, 0, side, dp(28));
        ov.addView(bottom, bl);
        ov.setClipChildren(false);
        overlay = ov;
        root.addView(ov, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        playBtn.requestFocus();
    }

    /** The boxes the controls sit in: near-black, slightly see-through. */
    private static final int BOX = 0xD914161A;

    private int dp(float v) {
        return VbUi.dp(this, v);
    }

    private TextView timeLabel(int gravity) {
        TextView t = VbUi.label(this, "", 16, Color.WHITE, true);
        t.setGravity(gravity);
        return t;
    }

    private Ctl addCtl(LinearLayout parent, int kind, String name, int sizeDp, View.OnClickListener click) {
        Ctl c = new Ctl(this, kind, name, sizeDp);
        c.setOnClickListener(click);
        // Round buttons get equal slots; the text ones are as wide as they need.
        parent.addView(c, new LinearLayout.LayoutParams(kind == Ctl.TEXT ? -2 : dp(sizeDp == 60 ? 84 : 72), -2));
        row.add(c);
        return c;
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt("season", season);
        out.putInt("episode", episode);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (item == null) return;
        begin();
        Vb.MAIN.post(tick);
    }

    @Override
    protected void onStop() {
        super.onStop();
        Vb.MAIN.removeCallbacks(tick);
        Vb.MAIN.removeCallbacks(hide);
        Vb.MAIN.removeCallbacks(commitSeek);
        save();
        flushSmooth();
        generation++;
        prepared = false;
        closePage(); // also what stops the sound
        releaseNative();
        if (subDialog != null) subDialog.dismiss();
    }

    private String key() {
        return Vb.playKey(item.type, item.id, season, episode);
    }

    private String heading() {
        return item.title;
    }

    private String subheading() {
        return Vb.TYPE_TV.equals(item.type) ? "Season " + season + "  ·  Episode " + episode : "";
    }

    // ---------------------------------------------------------------- finding the stream

    /** Start this film or episode from scratch: the preferred server first, then the others in order. */
    private void begin() {
        order.clear();
        if (probe != null) order.add(Integer.parseInt(probe)); // testing one server: no fallback
        else order.addAll(Vb.serverOrder());
        retries = 0;
        failed = false;
        Vb.touchRecent(item, season, episode);
        long saved = Vb.position(key());
        resumeAt = Math.max(saved, 0);
        lastPos = resumeAt;
        title.setText(heading());
        subtitle.setText(subheading());
        VbUi.gone(subtitle, subheading().isEmpty());
        nextServer(null);
    }

    /** Try the next server in the list, or give up if there is none left. */
    private void nextServer(String why) {
        if (why != null && serverIdx >= 0 && probe == null) Vb.serverResult(serverIdx, false, 0);
        if (why != null) Log.i(TAG, "server " + (serverIdx < 0 ? "?" : Vb.SERVERS.get(serverIdx).name) + " skipped: " + why);
        if (probe != null && why != null) Log.i(TAG, "PROBE " + probe + " FAIL " + why);
        if (order.isEmpty()) {
            failed = true;
            prepared = false;
            generation++;
            closePage();
            spinner.setVisibility(View.GONE);
            say("None of the servers has this title right now.\nOK to try again  ·  Back to leave");
            showControls();
            return;
        }
        serverIdx = order.remove(0);
        natBroken = false;
        find();
    }

    /** Open the current server's page out of sight and wait for its player to ask for a stream. */
    /** Hand what was measured of the server just used to its record, and start counting afresh. */
    private void flushSmooth() {
        // A short look says little, unless it was spent mostly stuck.
        if (smoothServer >= 0 && probe == null && (smoothPlayMs + smoothBufMs >= 60_000 || smoothBufMs >= 20_000)) {
            Log.i(TAG, "smoothness of " + Vb.SERVERS.get(smoothServer).name + ": " + smoothBufMs / 1000 + " s loading in "
                    + (smoothPlayMs + smoothBufMs) / 1000 + " s");
            Vb.serverSmooth(smoothServer, smoothPlayMs, smoothBufMs);
        }
        smoothPlayMs = smoothBufMs = 0;
    }

    private void find() {
        flushSmooth();
        final int gen = ++generation;
        final Vb.Server server = Vb.SERVERS.get(serverIdx);
        prepared = false;
        started = false;
        seekTarget = -1;
        duration = 0;
        webBuffered = 0;
        webPaused = false;
        webEnded = false;
        webPos = webDur = 0;
        pageSubFiles.clear();
        releaseNative();
        natAsked = 0;
        // Testing one server ("probe"): leave the page uncovered so a screenshot shows what it is doing.
        cover.setVisibility(probe != null && !probeFlags.contains("c") ? View.GONE : View.VISIBLE);
        waitingSince = 0;
        findStarted = System.currentTimeMillis();
        center.setVisibility(View.GONE);
        spinner.setVisibility(View.VISIBLE);
        say("Finding the stream  ·  " + server.name);
        updateButtons();
        showControls();
        closePage();

        final String pageUrl = server.buildUrl(item.type, item.id, imdbId, season, episode);
        final String pageHost = Uri.parse(pageUrl).getHost();
        Log.i(TAG, "find: " + server.name + " " + pageUrl);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setUserAgentString(Vb.UA);
        s.setSupportMultipleWindows(true); // so that pop-ups come to onCreateWindow, where they are refused
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true);
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onCreateWindow(WebView view, boolean dialog, boolean gesture, android.os.Message msg) {
                return false; // advertising pop-up
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                // The page may only move within its own site; anything else is an advert taking over.
                if (!req.isForMainFrame()) return false;
                String h = req.getUrl().getHost();
                boolean same = h != null && pageHost != null && (h.equals(pageHost) || h.endsWith("." + root(pageHost)) || h.equals(root(pageHost))
                        // the same site under another ending (videasy.net -> videasy.to)
                        || name(h).equals(name(pageHost)));
                if (!same) Log.i(TAG, "blocked navigation to " + h);
                return !same;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
                // Not the main thread. Every request of the page and its frames passes here.
                Uri uri = req.getUrl();
                String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
                for (String bad : BLOCKED) {
                    if (host.contains(bad)) {
                        return new WebResourceResponse("text/plain", "UTF-8", new ByteArrayInputStream(new byte[0]));
                    }
                }
                streamAsked(gen, req);
                return null;
            }
        });
        webHolder.addView(web, new FrameLayout.LayoutParams(-1, -1));
        web.loadUrl(pageUrl);

        // Many of these players wait for a click before they load anything.
        for (int k = 0; k < 5; k++) {
            Vb.MAIN.postDelayed(() -> {
                if (gen == generation && !prepared) tap();
            }, 4000 + k * 4000L);
        }
        Vb.MAIN.postDelayed(() -> {
            if (gen == generation && !prepared) nextServer("no video in " + FIND_MS / 1000 + " s");
        }, FIND_MS);
        pollPage(gen);
    }

    /** What the page's own video element is doing: "readyState,duration,position,paused,ended,width,buffered". */
    private static final String VIDEO_STATE = "(function(){var v=document.querySelector('video');"
            + "if(!v||!isFinite(v.duration))return '';"
            + "return [v.readyState,Math.floor(v.duration*1000),Math.floor(v.currentTime*1000),v.paused?1:0,v.ended?1:0,v.videoWidth,"
            + "v.buffered.length?Math.floor(v.buffered.end(v.buffered.length-1)*1000):0].join(',')})()";

    /** Ask the page every second, for as long as it is open, how its video is doing. */
    private void pollPage(final int gen) {
        if (gen != generation || web == null) return;
        web.evaluateJavascript(VIDEO_STATE, res -> {
            if (gen != generation || web == null) return;
            if (probe != null && !prepared) Log.i(TAG, "page video state: " + res);
            try {
                String[] p = res.replace("\"", "").split(",");
                if (p.length == 7) {
                    int ready = Integer.parseInt(p[0]);
                    boolean pagePaused = "1".equals(p[3]);
                    if (nat) {
                        // ExoPlayer plays the film: the page's own copy must stay silent and still.
                        if (!pagePaused) js("v.muted=true;v.pause();");
                        return;
                    }
                    webDur = Long.parseLong(p[1]);
                    webPos = Long.parseLong(p[2]);
                    webPaused = pagePaused;
                    webEnded = "1".equals(p[4]);
                    webBuffered = Long.parseLong(p[6]);
                    // Longer than two minutes: a film, not an advert in front of it.
                    if (!prepared && ready >= 3 && webDur > 120_000 && Integer.parseInt(p[5]) > 0 && !nativePending()) showPage();
                    if (prepared) {
                        if (ready >= 3) {
                            if (waitingSince != 0) spinner.setVisibility(View.GONE);
                            waitingSince = 0;
                        } else if (waitingSince == 0) {
                            waitingSince = System.currentTimeMillis();
                            spinner.setVisibility(View.VISIBLE);
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        });
        // Testing ("probe"): log what the subtitle box shows against the film's clock, to check timing.
        if (probe != null && prepared) {
            web.evaluateJavascript("(function(){var v=document.querySelector('video'),S=window.__vbx;if(!v||!S)return '';"
                    + "var k=S.box.children;return Math.round(v.currentTime*1000)+' | '+k[0].textContent.replace(/\\n/g,' / ')+' | '+k[1].textContent.replace(/\\n/g,' / ');})()",
                    r -> {
                        if (r != null && r.length() > 4) Log.i(TAG, "SUB " + r);
                    });
        }
        Vb.MAIN.postDelayed(() -> pollPage(gen), 1000);
    }

    private void js(String code) {
        if (web != null) web.evaluateJavascript("(function(){var v=document.querySelector('video');if(!v)return;" + code + "})()", null);
    }

    /** The page's own video has started: uncover the page and take over its video element. */
    private void showPage() {
        prepared = true;
        smoothGraceUntil = System.currentTimeMillis() + 6000;
        if (smoothServer != serverIdx) flushSmooth();
        smoothServer = serverIdx;
        started = true;
        duration = webDur;
        long took = System.currentTimeMillis() - findStarted;
        Log.i(TAG, "playing after " + took + " ms on " + Vb.SERVERS.get(serverIdx).name);
        if (probe == null) Vb.serverResult(serverIdx, true, took);
        // Only the picture: the page's own buttons are for a mouse.
        web.evaluateJavascript("(function(){var v=document.querySelector('video');if(!v)return;"
                + "var s=document.createElement('style');s.textContent='body *{visibility:hidden!important}video.vbx{visibility:visible!important;position:fixed!important;left:0!important;top:0!important;"
                + "width:100vw!important;height:100vh!important;z-index:2147483647!important;background:#000!important;object-fit:contain!important}';"
                + "document.head.appendChild(s);v.classList.add('vbx');v.controls=false;})()", null);
        if (resumeAt > 0 && resumeAt < duration - 5000) js("v.currentTime=" + resumeAt / 1000.0 + ";");
        js("v.muted=false;v.playbackRate=" + speed + ";v.play();");
        cover.setVisibility(View.GONE);
        spinner.setVisibility(View.GONE);
        center.setVisibility(View.GONE);
        updateButtons();
        showControls();
        loadSubs();
    }

    // ---------------------------------------------------------------- native playback

    /** Is ExoPlayer working on this page's stream and still within its time to start? */
    private boolean nativePending() {
        return natAsked > 0 && !nat && exo != null && System.currentTimeMillis() - natAsked < NATIVE_WAIT_MS;
    }

    /** Not the main thread: a request of the page. The first that is a film's playlist or file goes to ExoPlayer. */
    private void streamAsked(final int gen, WebResourceRequest req) {
        subFileAsked(req);
        if (natBroken || natAsked != 0 || probeFlags.contains("w")) return;
        Uri u = req.getUrl();
        String path = u.getPath() == null ? "" : u.getPath().toLowerCase();
        String all = u.toString().toLowerCase();
        final boolean hls = path.endsWith(".m3u8") || all.contains(".m3u8?") || all.contains("/playlist.m3u8");
        final boolean file = !hls && (path.endsWith(".mp4") || path.endsWith(".mkv")) && !all.contains("preroll") && !all.contains("/ads");
        if (!hls && !file) return;
        if (all.contains("subtitle") || all.contains("/subs/") || all.contains("caption") || all.contains("thumbnail")) return;
        final String url = u.toString();
        synchronized (natSkip) {
            if (natSkip.contains(url)) return;
        }
        final Map<String, String> h = new HashMap<>();
        if (req.getRequestHeaders() != null) {
            for (Map.Entry<String, String> e : req.getRequestHeaders().entrySet()) {
                String k = e.getKey();
                if (k == null || k.equalsIgnoreCase("Range") || k.equalsIgnoreCase("Accept-Encoding")) continue;
                h.put(k, e.getValue());
            }
        }
        try {
            String c = CookieManager.getInstance().getCookie(url);
            if (c != null && c.length() > 0) h.put("Cookie", c);
        } catch (Exception ignored) {
        }
        Vb.MAIN.post(() -> {
            if (gen != generation || natAsked != 0 || natBroken || isFinishing()) return;
            startNative(gen, url, h, hls);
        });
    }

    /** Not the main thread: note a subtitle file the page fetches, if its address names its language. */
    private void subFileAsked(WebResourceRequest req) {
        Uri u = req.getUrl();
        String path = u.getPath() == null ? "" : u.getPath().toLowerCase();
        if (!path.endsWith(".vtt") && !path.endsWith(".srt")) return;
        String all = u.toString().toLowerCase();
        if (all.contains("thumb") || all.contains("sprite") || all.contains("storyboard") || all.contains("preview")) return;
        String lang = null;
        if (all.matches(".*(\\b|_|/|-|=)(en|eng|english)(\\b|_|\\.|-|&|/).*")) lang = VbSubs.EN;
        else if (all.matches(".*(\\b|_|/|-|=)(fa|per|fas|persian|farsi)(\\b|_|\\.|-|&|/).*")) lang = VbSubs.FA;
        if (lang == null) return;
        for (String[] f : pageSubFiles) if (f[0].equals(u.toString())) return;
        String ref = req.getRequestHeaders() == null ? null : req.getRequestHeaders().get("Referer");
        pageSubFiles.add(new String[]{u.toString(), lang, ref});
        Log.i(TAG, "subtitles: the page fetched a " + lang + " file " + u);
    }

    /** Background: a whole subtitle file the page fetched, as the stream's own track, or null. */
    private VbSubs.Track pageSubFile(String lang, long durationMs) {
        for (String[] f : pageSubFiles) {
            if (!f[1].equals(lang)) continue;
            try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(f[0]).openConnection();
                c.setConnectTimeout(10_000);
                c.setReadTimeout(20_000);
                c.setRequestProperty("User-Agent", Vb.UA);
                if (f[2] != null) c.setRequestProperty("Referer", f[2]);
                String text;
                try {
                    text = new String(Vb.readAll(c.getInputStream()), "UTF-8");
                } finally {
                    c.disconnect();
                }
                List<VbSubs.Cue> cues = VbSubs.parse(text);
                // A whole film's file, not one piece of a segmented track.
                if (cues.size() < 50) continue;
                if (durationMs > 0 && cues.get(cues.size() - 1).end < durationMs * 0.5) continue;
                VbSubs.Track t = new VbSubs.Track();
                t.cues = cues;
                t.name = "the stream's own";
                t.own = true;
                t.checked = true;
                return t;
            } catch (Exception e) {
                Log.i(TAG, "subtitles: page file " + f[0] + ": " + e);
            }
        }
        return null;
    }

    private void startNative(final int gen, String url, Map<String, String> headers, boolean hls) {
        natAsked = System.currentTimeMillis();
        natUrl = url;
        Log.i(TAG, "native: " + (hls ? "HLS " : "file ") + url);
        String ua = headers.remove("User-Agent");
        if (ua == null) ua = headers.remove("user-agent");
        DefaultHttpDataSource.Factory http = new DefaultHttpDataSource.Factory()
                .setUserAgent(ua != null ? ua : Vb.UA)
                .setDefaultRequestProperties(headers)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15_000)
                .setReadTimeoutMs(20_000);
        // Start from the top rendition: the estimate the first choice is made on is a fast line,
        // and it only steps down if the measured speed really cannot carry it.
        DefaultBandwidthMeter meter = new DefaultBandwidthMeter.Builder(this)
                .setInitialBitrateEstimate(40_000_000L).build();
        DefaultTrackSelector selector = new DefaultTrackSelector(this);
        selector.setParameters(selector.buildUponParameters()
                .setViewportSizeToPhysicalDisplaySize(this, true)
                .setPreferredAudioLanguage("en")
                .setExceedRendererCapabilitiesIfNecessary(false));
        DefaultLoadControl load = new DefaultLoadControl.Builder()
                .setBufferDurationsMs(30_000, 180_000, 2_000, 4_000)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build();
        exo = new ExoPlayer.Builder(this)
                .setTrackSelector(selector)
                .setBandwidthMeter(meter)
                .setLoadControl(load)
                .build();
        exo.setAudioAttributes(new androidx.media3.common.AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true);
        exo.setVideoSurfaceView(surface);
        surface.setVisibility(View.VISIBLE);
        MediaItem mi = new MediaItem.Builder().setUri(url).setMimeType(hls ? MimeTypes.APPLICATION_M3U8 : null).build();
        MediaSource src = hls ? new HlsMediaSource.Factory(http).setAllowChunklessPreparation(true).createMediaSource(mi)
                : new ProgressiveMediaSource.Factory(http).createMediaSource(mi);
        exo.addListener(new Player.Listener() {
            @Override
            public void onPlaybackStateChanged(int state) {
                if (gen != generation || exo == null) return;
                if (state == Player.STATE_READY && !nat) {
                    long d = exo.getDuration();
                    if (d != C.TIME_UNSET && d > 0 && d < 120_000) {
                        // An advert in front of the film: wait for the page to ask for the next one.
                        Log.i(TAG, "native: skipped a " + d / 1000 + " s playlist (advert)");
                        synchronized (natSkip) {
                            natSkip.add(natUrl);
                        }
                        releaseNative();
                        natAsked = 0;
                        return;
                    }
                    nativeReady();
                } else if (state == Player.STATE_ENDED && nat) {
                    webEnded = true;
                }
            }

            @Override
            public void onPlayerError(PlaybackException e) {
                if (gen != generation) return;
                Log.i(TAG, "native error: " + e.getErrorCodeName() + " " + e.getMessage());
                if (nat) {
                    natBroken = true; // retry this server through its page
                    playbackFailed("native: " + e.getErrorCodeName());
                } else nativeFailed(gen, e.getErrorCodeName());
            }

            @Override
            public void onVideoSizeChanged(VideoSize v) {
                if (v.height > 0) {
                    natHeight = v.height;
                    Vb.serverQuality(serverIdx, v.height);
                    fitSurface(v.width * v.pixelWidthHeightRatio, v.height);
                    updateButtons();
                }
            }
        });
        exo.setMediaSource(src);
        if (resumeAt > 0) exo.seekTo(resumeAt);
        exo.setPlaybackParameters(new PlaybackParameters(speed));
        exo.prepare();
        exo.setPlayWhenReady(false);
        final ExoPlayer mine = exo;
        Vb.MAIN.postDelayed(() -> {
            if (gen == generation && !nat && exo == mine && exo != null) nativeFailed(gen, "not ready in " + NATIVE_WAIT_MS / 1000 + " s");
        }, NATIVE_WAIT_MS);
    }

    /** ExoPlayer could not play the page's stream: let the page's own video play it. */
    private void nativeFailed(int gen, String why) {
        if (gen != generation) return;
        Log.i(TAG, "native gave up (" + why + "), using the page's video");
        natBroken = true;
        releaseNative();
    }

    private void nativeReady() {
        nat = true;
        prepared = true;
        smoothGraceUntil = System.currentTimeMillis() + 6000;
        if (smoothServer != serverIdx) flushSmooth();
        smoothServer = serverIdx;
        started = true;
        webPaused = false;
        duration = exo.getDuration() > 0 ? exo.getDuration() : 0;
        long took = System.currentTimeMillis() - findStarted;
        Log.i(TAG, "playing natively after " + took + " ms on " + Vb.SERVERS.get(serverIdx).name);
        if (probe == null) Vb.serverResult(serverIdx, true, took);
        js("v.muted=true;v.pause();");
        // The page is only needed for its subtitles now; hidden, its own layer stops covering the
        // picture. It keeps running (scripts, tracks), it is just not drawn.
        webHolder.setVisibility(View.INVISIBLE);
        exo.setPlayWhenReady(true);
        cover.setVisibility(View.VISIBLE); // the page stays hidden underneath
        surface.bringToFront();
        natSub.bringToFront();
        center.bringToFront();
        spinner.bringToFront();
        overlay.bringToFront();
        spinner.setVisibility(View.GONE);
        center.setVisibility(View.GONE);
        updateButtons();
        showControls();
        loadSubs();
    }

    private void releaseNative() {
        nat = false;
        if (webHolder != null) webHolder.setVisibility(View.VISIBLE);
        natHeight = 0;
        if (exo != null) {
            try {
                exo.release();
            } catch (Exception ignored) {
            }
            exo = null;
        }
        if (surface != null) surface.setVisibility(View.GONE);
        if (natSub != null) natSub.setVisibility(View.GONE);
    }

    /** Letterbox the picture: the surface takes the film's shape, as large as the screen allows. */
    private void fitSurface(float w, float h) {
        int sw = root.getWidth(), sh = root.getHeight();
        if (sw == 0 || sh == 0 || w <= 0 || h <= 0) return;
        float k = Math.min(sw / w, sh / h);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) surface.getLayoutParams();
        lp.width = Math.round(w * k);
        lp.height = Math.round(h * k);
        lp.gravity = Gravity.CENTER;
        surface.setLayoutParams(lp);
    }

    private void vPlay() {
        if (nat && exo != null) exo.setPlayWhenReady(true);
        else js("v.play();");
    }

    private void vPause() {
        if (nat && exo != null) exo.setPlayWhenReady(false);
        else js("v.pause();");
    }

    private void vSeek(long ms) {
        if (nat && exo != null) exo.seekTo(ms);
        else js("v.currentTime=" + ms / 1000.0 + ";");
    }

    /** The lines of a track as the page's box gets them, kept here for drawing over ExoPlayer's picture. */
    private static Object[] cueArrays(String json) {
        try {
            JSONArray a = new JSONArray(json);
            int[][] t = new int[a.length()][];
            String[] x = new String[a.length()];
            for (int i = 0; i < a.length(); i++) {
                JSONArray c = a.getJSONArray(i);
                t[i] = new int[]{c.getInt(0), c.getInt(1)};
                x[i] = c.getString(2);
            }
            return new Object[]{t, x};
        } catch (Exception e) {
            return new Object[]{new int[0][], new String[0]};
        }
    }

    private static String cueAt(int[][] t, String[] x, long ms) {
        int lo = 0, hi = t.length - 1;
        while (lo <= hi) {
            int m = (lo + hi) >>> 1;
            if (t[m][1] <= ms) lo = m + 1;
            else if (t[m][0] > ms) hi = m - 1;
            else return x[m];
        }
        return "";
    }

    private final Runnable subTick = new Runnable() {
        @Override
        public void run() {
            if (!nat || exo == null) return;
            long t = exo.getCurrentPosition() - subOffset;
            String a = cueAt(natCueA, natTextA, t), b = cueAt(natCueB, natTextB, t);
            String txt = a.length() > 0 && b.length() > 0 ? a + "\n" + b : a + b;
            if (!txt.contentEquals(natSub.getText())) natSub.setText(txt);
            natSub.setVisibility(txt.length() > 0 ? View.VISIBLE : View.GONE);
            Vb.MAIN.postDelayed(this, 100);
        }
    };

    /** True while the subtitle panel is open: the words move left of it, so timing can be judged. */
    private boolean subAside;

    private void subsAside(boolean on) {
        subAside = on;
        if (nat) placeNativeSubs();
        else if (web != null && prepared) {
            web.evaluateJavascript("(function(){var S=window.__vbx;if(S)S.box.style.right='" + (on ? "432px" : "6vw") + "';})()", null);
        }
    }

    private void placeNativeSubs() {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) natSub.getLayoutParams();
        lp.rightMargin = dp(subAside ? 432 : 60);
        lp.bottomMargin = Math.round(root.getHeight() * (subLifted ? 0.37f : 0.06f));
        natSub.setLayoutParams(lp);
    }

    // ---------------------------------------------------------------- subtitles

    /** Where this title's timing correction is kept: per film, or per season of a series. */
    private String subPrefKey() {
        return item.type + item.id + (Vb.TYPE_TV.equals(item.type) ? "_s" + season : "");
    }

    /**
     * The page's own English and Persian subtitle tracks, as {@code {n, en, fa}}: n tracks in all;
     * en / fa are the lines, or "wait" while the page is still fetching them, or null if it has
     * no such track. Asking wakes a track up ("hidden" loads it without the page drawing it).
     */
    private static final String PAGE_TRACKS = "(function(){var v=document.querySelector('video');if(!v)return '{}';"
            + "var pick=function(re){for(var i=0;i<v.textTracks.length;i++){var t=v.textTracks[i];"
            + "if(t.kind!=='subtitles'&&t.kind!=='captions')continue;if(re.test(t.language||'')||re.test(t.label||''))return t;}return null;};"
            + "var read=function(t){if(!t)return null;if(t.mode==='disabled')t.mode='hidden';if(!t.cues||t.cues.length<5)return 'wait';"
            + "var o=[];for(var j=0;j<t.cues.length;j++){var c=t.cues[j];o.push([Math.round(c.startTime*1000),Math.round(c.endTime*1000),c.text||'']);}return o;};"
            + "return JSON.stringify({n:v.textTracks.length,en:read(pick(/^en|english/i)),fa:read(pick(/^fa$|^fa-|^per|^fas|persian|farsi|\u0641\u0627\u0631\u0633/i))});})()";

    /** Work out this film's subtitles for the server now playing (once), then draw them. */
    private void loadSubs() {
        final String k = key() + "@" + serverIdx;
        if (k.equals(subKey)) {
            applySubs(); // the same page again
            return;
        }
        subKey = k;
        subEn = subFa = null;
        subFilesEn = subFilesFa = null;
        subHasOwn = false;
        subOffset = Vb.prefs().getInt("sub_off_" + subPrefKey(), 0);
        subLoading = true;
        updateButtons();
        readPageTracks(k, 0);
    }

    /** First the stream's own tracks: they are the ones whose timing is certain. */
    private void readPageTracks(final String k, final int tries) {
        if (!k.equals(subKey) || web == null) return;
        web.evaluateJavascript(PAGE_TRACKS, res -> {
            if (!k.equals(subKey) || isFinishing()) return;
            VbSubs.Track en = null, fa = null;
            boolean wait = false;
            int n = 0;
            try {
                JSONObject o = new JSONObject(new org.json.JSONArray("[" + res + "]").getString(0));
                n = o.optInt("n");
                Object e = o.opt("en"), f = o.opt("fa");
                if (e instanceof org.json.JSONArray) en = VbSubs.fromPage((org.json.JSONArray) e);
                if (f instanceof org.json.JSONArray) fa = VbSubs.fromPage((org.json.JSONArray) f);
                wait = "wait".equals(e) || "wait".equals(f);
            } catch (Exception ignored) {
            }
            // Players add their tracks a moment after the film starts, and fetch the lines on demand.
            if ((wait && tries < 20) || (n == 0 && tries < 8)) {
                Vb.MAIN.postDelayed(() -> readPageTracks(k, tries + 1), 1000);
                return;
            }
            Log.i(TAG, "subtitles: the stream has " + n + " tracks; English " + (en == null ? "no" : en.cues.size() + " lines")
                    + ", Persian " + (fa == null ? "no" : fa.cues.size() + " lines"));
            // What the stream carries can be shown at once; the rest follows when it has been found.
            if (en == null && fa == null && !pageSubFiles.isEmpty()) {
                final long dur = duration;
                Vb.async(() -> new VbSubs.Track[]{pageSubFile(VbSubs.EN, dur), pageSubFile(VbSubs.FA, dur)}, (r, err) -> {
                    if (!k.equals(subKey) || isFinishing()) return;
                    VbSubs.Track pe = r == null ? null : r[0], pf = r == null ? null : r[1];
                    gotOwnTracks(k, pe, pf, !nat);
                });
                return;
            }
            gotOwnTracks(k, en, fa, !nat);
        });
    }

    /**
     * The stream's own tracks are known. {@code sure}: an empty answer can be trusted (in native
     * playback the page's video is held still, so its tracks may simply not have loaded).
     */
    private void gotOwnTracks(String k, VbSubs.Track en, VbSubs.Track fa, boolean sure) {
        {
            subEn = en;
            subFa = fa;
            subHasOwn = en != null || fa != null;
            if (subHasOwn || sure) Vb.serverHasSubs(serverIdx, subHasOwn);
            applySubs();
            // Nothing on this stream to check a file against: a downloaded file is still shown
            // (marked unchecked), and its timing can be moved by hand in the panel.
            readFiles(k, en, fa);
        }
    }

    /** Then downloaded files for whatever the stream does not carry, measured against what it does. */
    private void readFiles(final String k, final VbSubs.Track ownEn, final VbSubs.Track ownFa) {
        final boolean series = Vb.TYPE_TV.equals(item.type);
        final int se = season, ep = episode;
        final long dur = duration;
        final String pk = key();
        final int pickEn = Vb.prefs().getInt("sub_pick_" + pk + "_en", 0), pickFa = Vb.prefs().getInt("sub_pick_" + pk + "_fa", 0);
        Vb.async(() -> {
            Object[] out = new Object[4];
            String imdb = imdbId;
            if (imdb == null || imdb.length() == 0) imdb = Vb.detail(item.type, item.id).imdbId;
            if (imdb == null || imdb.length() == 0) return out;
            VbSubs.Track en = ownEn, fa = ownFa;
            if (en == null) {
                try {
                    List<VbSubs.File> files = VbSubs.list(imdb, series, se, ep, VbSubs.EN);
                    out[0] = files;
                    // No English track on the stream: an English file is right only if it fits the Persian track.
                    if (!files.isEmpty()) en = VbSubs.pick(files, pickEn, dur, ownFa == null ? null : ownFa.cues, true, ownFa != null);
                } catch (Exception e) {
                    Log.i(TAG, "subtitles (en): " + e);
                }
            }
            if (fa == null) {
                try {
                    List<VbSubs.File> files = VbSubs.list(imdb, series, se, ep, VbSubs.FA);
                    out[1] = files;
                    // Against the stream's English if there is one (then it must fit); else against the English file.
                    // Against the stream's English if there is one (then it must fit); else against the English file.
                    if (!files.isEmpty()) fa = VbSubs.pick(files, pickFa, dur, en == null ? null : en.cues, en != null && en.checked, ownEn != null);
                } catch (Exception e) {
                    Log.i(TAG, "subtitles (fa): " + e);
                }
            }
            // No Persian that fits: translate the English, which keeps its timing line for line.
            if (fa == null && en != null) {
                try {
                    fa = VbSubs.translate(en);
                } catch (Exception e) {
                    Log.i(TAG, "subtitles (translation): " + e);
                }
            }
            out[2] = en;
            out[3] = fa;
            return out;
        }, (out, err) -> {
            if (!k.equals(subKey) || isFinishing()) return;
            subLoading = false;
            subHasOwn = ownEn != null || ownFa != null;
            if (out != null) {
                @SuppressWarnings("unchecked") List<VbSubs.File> en = (List<VbSubs.File>) out[0];
                @SuppressWarnings("unchecked") List<VbSubs.File> fa = (List<VbSubs.File>) out[1];
                subFilesEn = en;
                subFilesFa = fa;
                subEn = (VbSubs.Track) out[2];
                subFa = (VbSubs.Track) out[3];
            } else {
                subEn = ownEn;
                subFa = ownFa;
            }
            Log.i(TAG, "subtitles: English " + describe(subEn, subFilesEn) + " | Persian " + describe(subFa, subFilesFa));
            applySubs();
        });
    }

    /** One line about a language's subtitles, for the panel and the log. */
    private String describe(VbSubs.Track t, List<VbSubs.File> files) {
        if (t == null) {
            if (files == null || files.isEmpty()) return "none found";
            return subHasOwn ? "none of the " + files.size() + " files fits this copy of the film" : "none usable";
        }
        if (t.own) return "the stream's own (in time)";
        if (t.machine) return "machine translation of the English" + (t.checked ? " (in time)" : " (timing not checked)");
        String which = "file " + (t.index + 1) + " of " + t.count;
        if (t.checked) {
            return which + ", fitted to the stream (" + String.format(java.util.Locale.US, "%+.1f s", t.shift / 1000f)
                    + (t.scale != 1 ? ", stretched" : "") + ")";
        }
        return which + ", timing not checked";
    }

    /**
     * Hand the lines to the page. They are drawn there, in a box over the picture, by a timer
     * that reads the video's own clock ten times a second, so they follow seeking, pausing and
     * speed without the app having to keep time.
     */
    private void applySubs() {
        updateButtons();
        refreshSubPanel();
        if (!prepared || (web == null && !nat)) return;
        boolean en = subMode == 1 || subMode == 3, fa = subMode == 2 || subMode == 3;
        // Asked for Persian but there is none (or the other way round): show the one that exists.
        if (fa && !en && subFa == null && subEn != null) en = true;
        if (en && !fa && subEn == null && subFa != null) fa = true;
        String a = VbSubs.js(en ? subEn : null), b = VbSubs.js(fa ? subFa : null);
        if (nat) {
            Object[] ca = cueArrays(a), cb = cueArrays(b);
            natCueA = (int[][]) ca[0];
            natTextA = (String[]) ca[1];
            natCueB = (int[][]) cb[0];
            natTextB = (String[]) cb[1];
            natSub.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, root.getHeight() * (en && fa ? 0.039f : 0.046f) * subScale());
            placeNativeSubs();
            Vb.MAIN.removeCallbacks(subTick);
            Vb.MAIN.post(subTick);
            return;
        }
        web.evaluateJavascript("(function(){var S=window.__vbx;if(!S){"
                + "var d=document.createElement('div');d.id='vbxsub';"
                + "d.style.cssText='visibility:visible!important;position:fixed!important;left:6vw;right:6vw;bottom:6vh;z-index:2147483647!important;"
                + "text-align:center;pointer-events:none;font-family:sans-serif;font-weight:700;color:#fff;font-size:4.6vh;line-height:1.35;"
                + "white-space:pre-line;text-shadow:0 0 5px #000,2px 2px 3px #000,-2px -2px 3px #000,2px -2px 3px #000,-2px 2px 3px #000;transition:bottom .15s';"
                + "var mk=function(){var e=document.createElement('div');e.dir='auto';e.style.cssText='visibility:visible!important';d.appendChild(e);return e;};"
                + "var ea=mk(),eb=mk();(document.body||document.documentElement).appendChild(d);"
                + "S=window.__vbx={A:[],B:[],off:0,box:d};"
                + "var at=function(c,t){var lo=0,hi=c.length-1;while(lo<=hi){var m=(lo+hi)>>1;if(c[m][1]<=t)lo=m+1;else if(c[m][0]>t)hi=m-1;else return c[m][2];}return '';};"
                + "setInterval(function(){var v=document.querySelector('video');if(!v)return;var t=v.currentTime*1000-S.off;"
                + "var x=at(S.A,t),y=at(S.B,t);if(ea.textContent!==x)ea.textContent=x;if(eb.textContent!==y)eb.textContent=y;},100);}"
                + "S.A=" + a + ";S.B=" + b + ";S.off=" + subOffset + ";S.box.style.bottom='" + (subLifted ? "37vh" : "6vh") + "';S.box.style.right='" + (subAside ? "432px" : "6vw") + "';"
                // Two languages at once are four lines: a little smaller, so they cover less of the picture.
                + "S.box.style.fontSize='" + String.format(java.util.Locale.US, "%.2fvh", (en && fa ? 3.9f : 4.6f) * subScale()) + "';})()", null);
    }

    /** Keep the words clear of the control band while it is up. */
    private void liftSubs(boolean up) {
        if (subLifted == up) return;
        subLifted = up;
        if (nat) {
            placeNativeSubs();
            return;
        }
        if (web != null && prepared) {
            web.evaluateJavascript("(function(){var S=window.__vbx;if(S)S.box.style.bottom='" + (up ? "37vh" : "6vh") + "';})()", null);
        }
    }

    private void setSubMode(int m) {
        subMode = m;
        Vb.prefs().edit().putInt("sub_mode", m).apply();
        applySubs();
    }

    /** Move to the next server not known to come without subtitles, from the same moment. */
    private void serverWithSubs() {
        save();
        resumeAt = lastPos;
        failed = false;
        retries = 0;
        order.clear();
        int first = -1;
        for (int i : Vb.serverOrder()) {
            if (i == serverIdx) continue;
            if (first < 0 && Vb.serverHasSubs(i) != Boolean.FALSE) first = i;
            else order.add(i);
        }
        if (first < 0) {
            if (order.isEmpty()) return;
            first = order.remove(0);
        }
        serverIdx = first;
        natBroken = false;
        find();
    }

    private void moveSubs(int byMs) {
        subOffset += byMs;
        Vb.prefs().edit().putInt("sub_off_" + subPrefKey(), subOffset).apply();
        if (web != null && prepared && !nat) web.evaluateJavascript("(function(){var S=window.__vbx;if(S)S.off=" + subOffset + ";})()", null);
        refreshSubPanel();
    }

    /** Take the next file of a language. The stream's own track has no other file. */
    private void otherFile(final String lang) {
        final boolean en = VbSubs.EN.equals(lang);
        final List<VbSubs.File> files = en ? subFilesEn : subFilesFa;
        final VbSubs.Track cur = en ? subEn : subFa, other = en ? subFa : subEn;
        if (files == null || files.isEmpty() || subLoading || (cur != null && cur.own)) return;
        if (files.size() < 2 && cur != null && !cur.machine) return;
        final String k = subKey, pk = key();
        final int from = ((cur == null ? -1 : cur.index) + 1) % files.size();
        final long dur = duration;
        // It has to fit the other language whenever that one's timing is certain.
        final boolean must = other != null && other.checked;
        subLoading = true;
        refreshSubPanel();
        Vb.async(() -> VbSubs.pick(files, from, dur, other == null ? null : other.cues, must, must), (t, err) -> {
            if (!k.equals(subKey) || isFinishing()) return;
            subLoading = false;
            if (t != null) {
                if (en) subEn = t;
                else subFa = t;
                Vb.prefs().edit().putInt("sub_pick_" + pk + "_" + lang, t.index).apply();
            }
            applySubs();
        });
    }

    private String subTiming() {
        if (subOffset == 0) return "Timing: as in the file";
        return String.format(java.util.Locale.US, "Timing: words %.1f s %s", Math.abs(subOffset) / 1000f, subOffset > 0 ? "later" : "earlier");
    }

    private void refreshSubPanel() {
        if (subInfo == null || subDialog == null || !subDialog.isShowing()) return;
        if (subTimeValue != null) {
            subTimeValue.setText(subOffset == 0 ? "0.0 s" : String.format(java.util.Locale.US, "%+.1f s", subOffset / 1000f));
        }
        StringBuilder sb = new StringBuilder();
        if (subLoading) sb.append("Looking for subtitles…");
        else {
            sb.append("English  ·  ").append(shortState(subEn, subFilesEn));
            sb.append("\nPersian  ·  ").append(shortState(subFa, subFilesFa));
        }
        subInfo.setText(sb.toString());
    }

    /** A few words on one language's subtitles, for the panel's status lines. */
    private String shortState(VbSubs.Track t, List<VbSubs.File> files) {
        if (t == null) return files == null || files.isEmpty() ? "none found" : "none fits";
        if (t.own) return "the stream's own, in time";
        if (t.machine) return t.checked ? "translated, in time" : "translated, timing unchecked";
        String which = "file " + (t.index + 1) + " of " + t.count;
        return which + (t.checked ? ", in time" : ", timing unchecked");
    }

    /** The subtitle panel: language, timing, another file. It sits in a corner so the film stays in view. */
    private TextView subTimeValue;

    /** A small pill for the subtitle panel. */
    private TextView chip(String label) {
        TextView t = VbUi.pill(this, label);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13);
        t.setPadding(dp(13), dp(6), dp(13), dp(6));
        return t;
    }

    /** A section heading of the panel. */
    private TextView heading(String s) {
        TextView t = VbUi.label(this, s, 11, VbUi.DIM, true);
        t.setLetterSpacing(0.08f);
        return t;
    }

    private LinearLayout chipRow(LinearLayout col, String title, int topDp) {
        col.addView(heading(title), VbUi.lp(-2, -2, 0, dp(topDp), 0, dp(6)));
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        col.addView(row, new LinearLayout.LayoutParams(-2, -2));
        return row;
    }

    private void addChip(LinearLayout row, TextView t) {
        row.addView(t, VbUi.lp(-2, -2, 0, 0, dp(6), 0));
    }

    /** One group of choices where exactly one is selected. */
    private void choiceRow(LinearLayout row, String[] labels, int current, final java.util.function.IntConsumer pick, List<TextView> out) {
        for (int i = 0; i < labels.length; i++) {
            final int k = i;
            final TextView t = chip(labels[i]);
            t.setSelected(i == current);
            VbUi.restyle(t);
            t.setOnClickListener(v -> {
                pick.accept(k);
                for (int j = 0; j < out.size(); j++) {
                    out.get(j).setSelected(j == k);
                    VbUi.restyle(out.get(j));
                }
            });
            out.add(t);
            addChip(row, t);
        }
    }

    /**
     * The subtitle panel: a compact card on the right, over the picture (the control bar is
     * hidden while it is open). Sections: language, size, timing, source; one status line.
     */
    private void subtitlePanel() {
        setShown(false);
        subsAside(true);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(22), dp(18), dp(22), dp(20));
        col.setBackground(VbUi.round(0xF2111827, dp(18), 0, 0));
        col.addView(VbUi.label(this, "Subtitles", 17, Color.WHITE, true));

        final List<TextView> modes = new ArrayList<>();
        choiceRow(chipRow(col, "LANGUAGE", 12), new String[]{"Off", "English", "فارسی", "Both"}, subMode, this::setSubMode, modes);

        choiceRow(chipRow(col, "SIZE", 12), new String[]{"S", "M", "L", "XL"}, Vb.prefs().getInt("sub_size", 1), z -> {
            Vb.prefs().edit().putInt("sub_size", z).apply();
            applySubs();
        }, new ArrayList<>());

        LinearLayout timeRow = chipRow(col, "TIMING", 12);
        TextView earlier = chip("−0.5 s");
        earlier.setOnClickListener(v -> moveSubs(-500));
        addChip(timeRow, earlier);
        subTimeValue = VbUi.label(this, "", 13, Color.WHITE, true);
        subTimeValue.setGravity(Gravity.CENTER);
        timeRow.addView(subTimeValue, VbUi.lp(dp(64), -2, 0, 0, dp(6), 0));
        TextView later = chip("+0.5 s");
        later.setOnClickListener(v -> moveSubs(500));
        addChip(timeRow, later);
        TextView reset = chip("Reset");
        reset.setOnClickListener(v -> moveSubs(-subOffset));
        addChip(timeRow, reset);

        LinearLayout srcRow = chipRow(col, "SOURCE", 12);
        TextView otherEn = chip("Next English");
        otherEn.setOnClickListener(v -> otherFile(VbSubs.EN));
        addChip(srcRow, otherEn);
        TextView otherFa = chip("Next فارسی");
        otherFa.setOnClickListener(v -> otherFile(VbSubs.FA));
        addChip(srcRow, otherFa);
        if (!subHasOwn && prepared && !subLoading) {
            // This stream has no subtitles to time anything by: offer a server that does.
            TextView other = chip("Server with subtitles");
            other.setOnClickListener(v -> {
                if (subDialog != null) subDialog.dismiss();
                serverWithSubs();
            });
            LinearLayout r2 = new LinearLayout(this);
            addChip(r2, other);
            col.addView(r2, VbUi.lp(-2, -2, 0, dp(8), 0, 0));
        }

        subInfo = VbUi.label(this, "", 12, VbUi.DIM, false);
        subInfo.setLineSpacing(0, 1.15f);
        col.addView(subInfo, VbUi.lp(-2, -2, 0, dp(16), 0, 0));

        subDialog = new android.app.Dialog(this, android.R.style.Theme_DeviceDefault_Dialog_NoActionBar);
        subDialog.setContentView(col);
        android.view.Window w = subDialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setDimAmount(0f);
            w.setGravity(Gravity.CENTER_VERTICAL | Gravity.RIGHT);
            w.setLayout(dp(360), android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.x = dp(36);
            w.setAttributes(lp);
        }
        subDialog.setOnDismissListener(d -> {
            subInfo = null;
            subTimeValue = null;
            subsAside(false);
            reveal(subBtn);
        });
        subDialog.show();
        refreshSubPanel();
        modes.get(subMode).requestFocus();
    }

    private boolean playing() {
        try {
            return prepared && !webPaused;
        } catch (Exception e) {
            return false;
        }
    }

    /** "player.videasy.net" -> "videasy": a site's name without its ending. */
    private static String name(String host) {
        String r = root(host);
        int dot = r.indexOf('.');
        return dot < 0 ? r : r.substring(0, dot);
    }

    /** "embed.example.co" -> "example.co" (good enough to keep a site's own sub-domains together). */
    private static String root(String host) {
        String[] p = host.split("\\.");
        return p.length <= 2 ? host : p[p.length - 2] + "." + p[p.length - 1];
    }

    /** A touch in the middle of the hidden page, where the play button is. */
    private void tap() {
        if (web == null || web.getWidth() == 0) return;
        long t = SystemClock.uptimeMillis();
        float x = web.getWidth() / 2f, y = web.getHeight() / 2f;
        MotionEvent down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0);
        MotionEvent up = MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, x, y, 0);
        web.dispatchTouchEvent(down);
        web.dispatchTouchEvent(up);
        down.recycle();
        up.recycle();
    }

    private void closePage() {
        if (web == null) return;
        try {
            web.stopLoading();
            web.loadUrl("about:blank");
            webHolder.removeView(web);
            web.destroy();
        } catch (Exception ignored) {
        }
        web = null;
    }

    /** The video stopped: ask the same server again from where it was, then move on to the next. */
    private void playbackFailed(String why) {
        if (failed) return;
        Log.i(TAG, "playback failed (" + why + "), retry " + retries);
        save();
        prepared = false;
        releaseNative();
        resumeAt = lastPos;
        if (retries < 1) {
            retries++;
            find();
            return;
        }
        retries = 0;
        nextServer(why);
    }

    private void onCompletion() {
        if (!prepared || failed) return;
        webEnded = false;
        // A dropped connection can surface as an early "completion": treat that as a stall.
        if (duration > 0 && lastPos < duration - 20_000) {
            playbackFailed("ended early");
            return;
        }
        Vb.savePosition(key(), duration, duration);
        if (!jump(1)) finish();
    }

    private void save() {
        if (prepared && duration > 0 && item != null && lastPos > 0) Vb.savePosition(key(), lastPos, duration);
    }

    private void onTick() {
        long nowMs = System.currentTimeMillis();
        long dt = smoothTick == 0 ? 0 : Math.min(nowMs - smoothTick, 1000);
        smoothTick = nowMs;
        // Smoothness: while the viewer wants the film to play, is it playing or stuck loading?
        // Loading just after the start or a seek is expected and not counted.
        if (prepared && !failed && !webPaused && seekTarget < 0 && nowMs > smoothGraceUntil) {
            if (waitingSince > 0) smoothBufMs += dt;
            else smoothPlayMs += dt;
        }
        if (nat && exo != null) {
            webPos = exo.getCurrentPosition();
            long d = exo.getDuration();
            if (d != C.TIME_UNSET && d > 0) webDur = d;
            webBuffered = exo.getBufferedPosition();
            webPaused = !exo.getPlayWhenReady();
            if (exo.getPlaybackState() == Player.STATE_BUFFERING) {
                if (waitingSince == 0) {
                    waitingSince = nowMs;
                    spinner.setVisibility(View.VISIBLE);
                }
            } else if (waitingSince != 0) {
                waitingSince = 0;
                spinner.setVisibility(View.GONE);
            }
        }
        if (prepared) {
            try {
                long p = webPos;
                if (webDur > 0) duration = webDur;
                if (seekTarget < 0) {
                    if (p != lastPos && playing()) {
                        waitingSince = 0;
                        if (retries > 0 && p > resumeAt + 15_000) retries = 0;
                        if (probe != null && !probe.equals("done") && p > 3000) {
                            Log.i(TAG, "PROBE " + probe + " OK pos=" + p + " dur=" + duration);
                            probe = "done";
                        }
                    }
                    lastPos = p;
                }
            } catch (Exception ignored) {
            }
            long shownPos = seekTarget >= 0 ? seekTarget : lastPos;
            now.setText(Vb.time(shownPos));
            total.setText(duration > 0 ? Vb.time(duration) : "");
            bar.set(duration > 0 ? shownPos / (float) duration : 0, duration > 0 ? webBuffered / (float) duration : 0);
            if (nowMs - lastSave > 5000) {
                lastSave = nowMs;
                save();
            }
            if (webEnded) onCompletion();
        }
        if (!failed && prepared && waitingSince > 0 && nowMs - waitingSince > STALL_MS) {
            waitingSince = nowMs;
            playbackFailed("stalled");
        }
    }

    // ---------------------------------------------------------------- controls

    private void updateButtons() {
        boolean p = playing() || !prepared;
        playBtn.set(p ? Ctl.PAUSE : Ctl.PLAY, p ? "Pause" : "Play");
        String sp = speed == Math.round(speed) ? String.valueOf(Math.round(speed)) : String.valueOf(speed);
        speedBtn.setValue(sp + "×");
        String srv = serverIdx < 0 ? "…" : Vb.SERVERS.get(serverIdx).name.replaceAll(" \\(.*\\)", "");
        serverBtn.setValue(srv + (nat && natHeight > 0 ? "  " + natHeight + "p" : ""));
        // Short, so the pill stays small: the panel says the rest.
        String sub;
        if (subMode == 0) sub = "Off";
        else if (!prepared || (subLoading && subEn == null && subFa == null)) sub = "…";
        else if (subEn == null && subFa == null) sub = "None";
        else {
            boolean en = subMode == 1 || subMode == 3, fa = subMode == 2 || subMode == 3;
            boolean showEn = en && subEn != null || fa && subFa == null;
            boolean showFa = fa && subFa != null || en && subEn == null;
            sub = showEn && showFa ? "EN + فا" : showFa ? "فارسی" : "EN";
        }
        subBtn.setValue(sub);
    }

    private void applySpeed() {
        if (nat && exo != null) exo.setPlaybackParameters(new PlaybackParameters(speed));
        else if (prepared) js("v.playbackRate=" + speed + ";");
    }

    private void nextSpeed() {
        int i = 2;
        for (int k = 0; k < SPEEDS.length; k++) if (Math.abs(SPEEDS[k] - speed) < 0.01f) i = k;
        speed = SPEEDS[(i + 1) % SPEEDS.length];
        Vb.prefs().edit().putFloat("speed", speed).apply();
        applySpeed();
        updateButtons();
        showControls();
    }

    private void say(String s) {
        center.setText(s);
        center.setVisibility(View.VISIBLE);
    }

    private void showControls() {
        setShown(true);
        scheduleHide();
    }

    private void setShown(boolean s) {
        if (s == shown) return;
        shown = s;
        liftSubs(s);
        overlay.animate().cancel();
        if (s) {
            overlay.setVisibility(View.VISIBLE);
            overlay.animate().alpha(1f).setDuration(160).start();
        } else {
            if (row.contains(getCurrentFocus()) || bar.isFocused()) root.requestFocus();
            overlay.animate().alpha(0f).setDuration(240).withEndAction(() -> {
                if (!shown) overlay.setVisibility(View.INVISIBLE);
            }).start();
        }
    }

    /** Show the controls with {@code target} focused, and hide them again after a while. */
    private void reveal(View target) {
        setShown(true);
        if (target != null && !target.isFocused()) target.requestFocus();
        scheduleHide();
    }

    private void scheduleHide() {
        Vb.MAIN.removeCallbacks(hide);
        Vb.MAIN.postDelayed(hide, HIDE_MS);
    }

    private void toggle() {
        if (failed) {
            begin();
            return;
        }
        if (!prepared) return;
        if (playing()) {
            vPause();
            webPaused = true;
            save();
        } else {
            vPlay();
            webPaused = false;
            center.setVisibility(View.GONE);
        }
        updateButtons();
        showControls();
    }

    /** Accumulate D-pad presses into one seek; holding the key speeds it up. */
    private void nudge(int dir, int repeat) {
        if (!prepared || duration <= 0) return;
        long step = repeat < 8 ? 10_000 : repeat < 25 ? 30_000 : 60_000;
        if (seekTarget < 0) seekTarget = lastPos;
        seekTarget = Math.max(0, Math.min(duration - 3000, seekTarget + dir * step));
        long delta = seekTarget - lastPos;
        bar.setBubble(Vb.time(seekTarget) + "   " + (delta >= 0 ? "+" : "−") + Vb.time(Math.abs(delta)));
        now.setText(Vb.time(seekTarget));
        bar.set(seekTarget / (float) duration, webBuffered / (float) duration);
        Vb.MAIN.removeCallbacks(hide);
        Vb.MAIN.removeCallbacks(commitSeek);
        Vb.MAIN.postDelayed(commitSeek, 650);
    }

    private void commitSeekNow() {
        Vb.MAIN.removeCallbacks(commitSeek);
        commitSeek();
    }

    private void commitSeek() {
        if (!prepared || seekTarget < 0) return;
        vSeek(seekTarget);
        smoothGraceUntil = System.currentTimeMillis() + 8000;
        lastPos = webPos = seekTarget;
        seekTarget = -1;
        bar.setBubble(null);
        scheduleHide();
    }

    private void pickServer() {
        // Best first, as the app ranks them, each with what has been seen of it.
        final List<Integer> ranked = Vb.serverOrder();
        String[] names = new String[ranked.size()];
        int cur = 0;
        for (int k = 0; k < names.length; k++) {
            int i = ranked.get(k);
            names[k] = Vb.SERVERS.get(i).name + "   —   " + Vb.serverSummary(i);
            if (i == serverIdx) cur = k;
        }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Play from (best first)")
                .setSingleChoiceItems(names, cur, (d, k) -> {
                    final int which = ranked.get(k);
                    d.dismiss();
                    if (which == serverIdx && !failed) return;
                    save();
                    resumeAt = lastPos;
                    failed = false;
                    retries = 0;
                    // The chosen one first; if it has nothing, carry on through the rest.
                    order.clear();
                    for (int i : Vb.serverOrder()) if (i != which) order.add(i);
                    serverIdx = which;
                    natBroken = false;
                    find();
                })
                .show();
    }

    /** Go to the next (+1) or previous (-1) episode, across seasons. False if there is none. */
    private boolean jump(int by) {
        if (!Vb.TYPE_TV.equals(item.type) || seasonNumbers == null) return false;
        int si = -1;
        for (int i = 0; i < seasonNumbers.length; i++) if (seasonNumbers[i] == season) si = i;
        if (si < 0) return false;
        int s = season, e = episode + by;
        if (e < 1) {
            if (si == 0) return false;
            s = seasonNumbers[si - 1];
            e = Math.max(seasonCounts[si - 1], 1);
        } else if (e > seasonCounts[si]) {
            if (si + 1 >= seasonNumbers.length) return false;
            s = seasonNumbers[si + 1];
            e = 1;
        }
        save();
        season = s;
        episode = e;
        begin();
        return true;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        if (!ours(code)) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && shown && code != KeyEvent.KEYCODE_BACK) scheduleHide();
            return super.dispatchKeyEvent(e);
        }
        if (e.getAction() != KeyEvent.ACTION_DOWN) return true;
        int rep = e.getRepeatCount();
        boolean ok = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_NUMPAD_ENTER;
        switch (code) {
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_SPACE:
                if (rep == 0) {
                    toggle();
                    if (!playing()) reveal(playBtn);
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                if (playing() || failed) return true;
                toggle();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                if (playing()) {
                    toggle();
                    reveal(playBtn);
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_REWIND:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                reveal(bar);
                nudge(code == KeyEvent.KEYCODE_MEDIA_REWIND ? -1 : 1, rep);
                return true;
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                jump(1);
                return true;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                jump(-1);
                return true;
        }
        if (failed && !row.contains(getCurrentFocus())) {
            // Nothing plays: OK tries again; Down reaches the buttons (another server).
            if (ok && rep == 0) toggle();
            else if (code == KeyEvent.KEYCODE_DPAD_DOWN || code == KeyEvent.KEYCODE_DPAD_UP) reveal(serverBtn);
            return true;
        }
        if (!shown) {
            if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                reveal(bar);
                nudge(code == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1, rep);
            } else if (ok) {
                if (rep == 0) {
                    toggle();
                    reveal(playBtn);
                }
            } else {
                reveal(playBtn);
            }
            return true;
        }
        if (seekTarget < 0) scheduleHide();
        View f = getCurrentFocus();
        if (f == bar) {
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_LEFT:
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    nudge(code == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1, rep);
                    break;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    if (seekTarget >= 0) commitSeekNow();
                    playBtn.requestFocus();
                    break;
                case KeyEvent.KEYCODE_DPAD_UP:
                    // Up from the seek bar: nothing more above it, so the controls go and only the
                    // film is left on screen (as after a while without a key).
                    if (seekTarget >= 0) commitSeekNow();
                    if (rep == 0 && !failed && prepared) setShown(false);
                    break;
                default:
                    if (ok && rep == 0) bar.performClick();
            }
            return true;
        }
        int i = row.indexOf(f);
        if (i < 0) {
            playBtn.requestFocus();
            return true;
        }
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (i > 0) row.get(i - 1).requestFocus();
                break;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (i + 1 < row.size()) row.get(i + 1).requestFocus();
                break;
            case KeyEvent.KEYCODE_DPAD_UP:
                if (prepared && duration > 0) bar.requestFocus();
                break;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                break;
            default:
                // ±10 s may be held down; the other buttons act once per press.
                if (ok && (rep == 0 || f instanceof Ctl && ((Ctl) f).repeats())) f.performClick();
        }
        return true;
    }

    @Override
    public void onBackPressed() {
        if (shown && !failed && prepared) {
            if (seekTarget >= 0) commitSeekNow();
            setShown(false); // first Back hides the controls, the next one leaves the player
            return;
        }
        super.onBackPressed();
    }

    /** The keys the player handles itself; everything else (Back, volume, Home) goes on as usual. */
    private static boolean ours(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
            case KeyEvent.KEYCODE_MEDIA_NEXT:
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
            case KeyEvent.KEYCODE_SPACE:
                return true;
            default:
                return false;
        }
    }

    /** Seek bar: buffered part behind the played part, a thumb, and the seek target above it. */
    private static final class Bar extends View {
        static final int HEIGHT = 40;            // dp; the bubble is drawn above it, outside (no clipping)
        static final int TRACK_FROM_BOTTOM = 18; // dp from the bottom edge to the track's centre
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final Rect tb = new Rect();
        private final float density;
        float played, loaded;
        private String bubble, idle;
        private final Path arrow = new Path();

        Bar(Context c) {
            super(c);
            density = c.getResources().getDisplayMetrics().density;
            setFocusable(true);
            setClickable(true);
            text.setTextSize(16 * c.getResources().getDisplayMetrics().scaledDensity);
            text.setTypeface(VbUi.font(null, true));
            text.setTextAlign(Paint.Align.CENTER);
        }

        void set(float p, float b) {
            played = Math.max(0, Math.min(1, p));
            loaded = Math.max(0, Math.min(1, b));
            invalidate();
        }

        /** Shown over the thumb while the bar has focus and no seek is pending: the time there. */
        void setIdle(String s) {
            if (s.equals(idle)) return;
            idle = s;
            if (isFocused()) invalidate();
        }

        void setBubble(String s) {
            bubble = s;
            invalidate();
        }

        @Override
        protected void onFocusChanged(boolean f, int dir, Rect prev) {
            super.onFocusChanged(f, dir, prev);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            boolean focus = isFocused();
            float w = getWidth(), h = getHeight();
            float cy = h - TRACK_FROM_BOTTOM * density;
            float t = (focus ? 6 : 4) * density;
            float knob = (focus ? 10 : 0) * density;
            float pad = 13 * density; // so the knob never gets clipped at the ends
            float x0 = pad, x1 = w - pad, span = x1 - x0;
            r.set(x0, cy - t / 2, x1, cy + t / 2);
            paint.setColor(focus ? 0x55FFFFFF : 0x33FFFFFF);
            c.drawRoundRect(r, t, t, paint);
            r.right = x0 + span * Math.max(loaded, played);
            paint.setColor(focus ? 0x99FFFFFF : 0x66FFFFFF);
            c.drawRoundRect(r, t, t, paint);
            r.right = x0 + span * played;
            paint.setColor(VbUi.ACCENT);
            c.drawRoundRect(r, t, t, paint);
            float kx = x0 + span * played;
            if (!focus) {
                paint.setColor(Color.WHITE);
                c.drawCircle(kx, cy, 6 * density, paint);
                return;
            }
            paint.setColor(Color.WHITE);
            c.drawCircle(kx, cy, knob, paint);
            String label = bubble != null ? bubble : idle;
            if (label == null) return;
            // A white tag over the thumb with an arrow on each side: Left/Right move it.
            text.getTextBounds(label, 0, label.length(), tb);
            float aw = 14 * density;
            float bw = tb.width() + 28 * density + 2 * aw, bh = 32 * density;
            float bx = Math.max(0, Math.min(w - bw, kx - bw / 2));
            float by = cy - knob - 10 * density - bh;
            r.set(bx, by, bx + bw, by + bh);
            paint.setColor(0xF2FFFFFF);
            c.drawRoundRect(r, bh / 2, bh / 2, paint);
            text.setColor(0xFF05080E);
            c.drawText(label, r.centerX(), r.centerY() - tb.exactCenterY(), text);
            paint.setColor(0x9905080E);
            float my = r.centerY(), ah = 4.5f * density;
            arrow.reset(); // left
            arrow.moveTo(r.left + 9 * density, my);
            arrow.lineTo(r.left + 9 * density + ah, my - ah);
            arrow.lineTo(r.left + 9 * density + ah, my + ah);
            arrow.close();
            arrow.moveTo(r.right - 9 * density, my); // right
            arrow.lineTo(r.right - 9 * density - ah, my - ah);
            arrow.lineTo(r.right - 9 * density - ah, my + ah);
            arrow.close();
            c.drawPath(arrow, paint);
        }
    }

    /** A round icon button with its name under it; white and larger while focused. */
    private static final class Ctl extends View {
        static final int PLAY = 0, PAUSE = 1, BACK10 = 2, FWD10 = 3, PREV = 4, NEXT = 5, TEXT = 6;
        /** The tallest button (play) and how much a focused button grows: the row is sized for both. */
        private static final float MAX_DP = 60, GROW = 1.08f;
        private final Paint value = new Paint(Paint.ANTI_ALIAS_FLAG);
        private String val = "";
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF r = new RectF();
        private final float density, size;
        private int kind;
        private String name;

        Ctl(Context c, int kind, String name, int sizeDp) {
            super(c);
            density = c.getResources().getDisplayMetrics().density;
            size = sizeDp * density;
            this.kind = kind;
            this.name = name;
            setFocusable(true);
            setClickable(true);
            text.setTextSize(13 * c.getResources().getDisplayMetrics().scaledDensity);
            text.setTextAlign(Paint.Align.CENTER);
            value.setTextSize(17 * c.getResources().getDisplayMetrics().scaledDensity);
            value.setTextAlign(Paint.Align.CENTER);
            value.setTypeface(VbUi.font(null, true));
            setContentDescription(name);
        }

        /** The text shown inside a TEXT button ("۱×", "۱۰۸۰p"). */
        void setValue(String v) {
            if (v.equals(val)) return;
            val = v;
            setContentDescription(name + " " + v);
            requestLayout();
            invalidate();
        }

        /** Width of a TEXT button's capsule: at least a circle, wider for longer values. */
        private float capsule() {
            return Math.max(size, value.measureText(val) + 30 * density);
        }

        boolean repeats() {
            return kind == BACK10 || kind == FWD10;
        }

        void set(int k, String n) {
            if (k == kind && n.equals(name)) return;
            kind = k;
            name = n;
            setContentDescription(n);
            invalidate();
        }

        /** Height of the shape area: the largest button grown on focus, plus a margin, so nothing is cut. */
        private float shapeArea() {
            return MAX_DP * density * GROW + 10 * density;
        }

        @Override
        protected void onMeasure(int ws, int hs) {
            int w;
            if (kind == TEXT) {
                w = Math.round(Math.max(capsule() * GROW + 16 * density, text.measureText(name) + 20 * density));
            } else {
                w = MeasureSpec.getSize(ws);
                if (MeasureSpec.getMode(ws) == MeasureSpec.UNSPECIFIED) w = Math.round(size * 1.6f);
            }
            setMeasuredDimension(w, Math.round(shapeArea() + 22 * density));
        }

        @Override
        protected void onFocusChanged(boolean f, int dir, Rect prev) {
            super.onFocusChanged(f, dir, prev);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            boolean focus = isFocused();
            float w = getWidth();
            float top = shapeArea();                    // every button's centre is on the same line
            float g = focus ? GROW : 1f;
            float rad = size / 2 * g;
            float cx = w / 2, cy = top / 2;
            boolean main = kind == PLAY || kind == PAUSE; // always on a disc
            int ink = focus ? 0xFF05080E : Color.WHITE;
            // Idle: the icon alone (play and text buttons on a soft tinted shape); focused: solid
            // white. Focus is shown by fill and size only, never by a frame.
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(focus ? Color.WHITE : main ? 0x33FFFFFF : kind == TEXT ? 0x1FFFFFFF : 0x00FFFFFF);
            if (kind == TEXT) {
                float hw = capsule() * g / 2;
                r.set(cx - hw, cy - rad, cx + hw, cy + rad);
                c.drawRoundRect(r, rad, rad, paint);
                value.setColor(ink);
                Paint.FontMetrics fm = value.getFontMetrics();
                c.drawText(val, cx, cy - (fm.ascent + fm.descent) / 2, value);
            } else {
                c.drawCircle(cx, cy, rad, paint);
                drawIcon(c, cx, cy, rad * (main ? 0.95f : 1.1f), ink);
            }
            if (!focus) return; // only the focused button says what it is
            text.setColor(Color.WHITE);
            text.setTypeface(VbUi.font(null, true));
            c.drawText(name, cx, top + 16 * density, text);
        }

        /** Icons on a 24-unit grid centred on (cx, cy); {@code s} is the button radius. */
        private void drawIcon(Canvas c, float cx, float cy, float s, int ink) {
            float u = s / 12f * 0.9f;
            float ox = cx - 12 * u, oy = cy - 12 * u;
            paint.setColor(ink);
            paint.setStyle(Paint.Style.FILL);
            path.reset();
            switch (kind) {
                case PLAY:
                    path.moveTo(ox + 8.5f * u, oy + 5 * u);
                    path.lineTo(ox + 19 * u, oy + 12 * u);
                    path.lineTo(ox + 8.5f * u, oy + 19 * u);
                    path.close();
                    c.drawPath(path, paint);
                    break;
                case PAUSE:
                    r.set(ox + 6.5f * u, oy + 5 * u, ox + 10 * u, oy + 19 * u);
                    c.drawRoundRect(r, u, u, paint);
                    r.set(ox + 14 * u, oy + 5 * u, ox + 17.5f * u, oy + 19 * u);
                    c.drawRoundRect(r, u, u, paint);
                    break;
                case PREV:
                case NEXT: {
                    boolean next = kind == NEXT;
                    float d = next ? 1 : -1;
                    // a triangle pointing the way, and a bar at its tip
                    path.moveTo(cx - d * 5.5f * u, cy - 6.5f * u);
                    path.lineTo(cx + d * 4 * u, cy);
                    path.lineTo(cx - d * 5.5f * u, cy + 6.5f * u);
                    path.close();
                    c.drawPath(path, paint);
                    float bx = cx + d * 5.5f * u;
                    r.set(Math.min(bx, bx + d * 2.4f * u), cy - 6.5f * u, Math.max(bx, bx + d * 2.4f * u), cy + 6.5f * u);
                    c.drawRoundRect(r, 0.8f * u, 0.8f * u, paint);
                    break;
                }
                case BACK10:
                case FWD10: {
                    boolean fwd = kind == FWD10;
                    float rr = 8 * u;
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(1.9f * u);
                    paint.setStrokeCap(Paint.Cap.ROUND);
                    r.set(cx - rr, cy - rr, cx + rr, cy + rr);
                    // an open circle, gap at the top, with an arrow head showing the direction
                    if (fwd) c.drawArc(r, -60, 300, false, paint);
                    else c.drawArc(r, -120, -300, false, paint);
                    paint.setStyle(Paint.Style.FILL);
                    double a = Math.toRadians(fwd ? -60 : -120);
                    float ax = cx + (float) Math.cos(a) * rr, ay = cy + (float) Math.sin(a) * rr;
                    float dx = fwd ? 1 : -1;
                    path.moveTo(ax + dx * 3.2f * u, ay - 0.2f * u);
                    path.lineTo(ax - dx * 2.4f * u, ay - 3.4f * u);
                    path.lineTo(ax - dx * 1.4f * u, ay + 2.8f * u);
                    path.close();
                    c.drawPath(path, paint);
                    Paint.Style keep = paint.getStyle();
                    float ts = text.getTextSize();
                    Typeface tf = text.getTypeface();
                    int tc = text.getColor();
                    text.setTextSize(6.8f * u);
                    text.setTypeface(VbUi.font(null, true));
                    text.setColor(ink);
                    c.drawText("10", cx, cy + 2.4f * u, text);
                    text.setTextSize(ts);
                    text.setTypeface(tf);
                    text.setColor(tc);
                    paint.setStyle(keep);
                    break;
                }
            }
            paint.setStyle(Paint.Style.FILL);
        }
    }

    /** Loading indicator: a turning arc over a faint ring, drawn only while visible. */
    private static final class Ring extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();

        Ring(Context c) {
            super(c);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeWidth(5 * c.getResources().getDisplayMetrics().density);
            setVisibility(GONE);
        }

        @Override
        protected void onDraw(Canvas c) {
            float sw = paint.getStrokeWidth();
            r.set(sw, sw, getWidth() - sw, getHeight() - sw);
            paint.setColor(0x33FFFFFF);
            c.drawOval(r, paint);
            long t = SystemClock.uptimeMillis();
            float start = (t % 1000) * 0.36f;
            float sweep = 60 + 200 * (float) Math.abs(Math.sin(t / 700.0));
            paint.setColor(Color.WHITE);
            c.drawArc(r, start, sweep, false, paint);
            if (getVisibility() == VISIBLE) postInvalidateOnAnimation();
        }
    }
}
