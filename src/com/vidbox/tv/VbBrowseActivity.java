package com.vidbox.tv;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.AbsListView;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * The app's main screen. "Home" is a page of rows (a title and a line of cards); the other tabs
 * are a poster grid that loads more as you go down.
 *
 * Remote: the page moves only when it has to. Up and Down go one row; if that row is already in
 * full view nothing scrolls, otherwise the page moves just far enough to show it. Up from the first
 * row or the top of a grid reaches the open tab. Holding OK on a title in "Continue watching" or
 * the watchlist takes it out. Back goes to the tabs first, then to Home, and only from the Home tab
 * leaves the app.
 */
public class VbBrowseActivity extends Activity {
    private static final int COLS = 7; // so that two whole rows fit under the tabs
    private static final String HOME = "Home", MOVIES = "Movies", SHOWS = "TV Shows", GENRES = "Genres",
            WATCHLIST = "Watchlist", SEARCH = "Search";

    private static final String EMPTY_WATCHLIST = "Nothing here yet.\nOpen a title and choose “Add to watchlist”.\nHold OK on one here to take it out.";

    private final List<Vb.Item> items = new ArrayList<>();
    private final List<TextView> tabs = new ArrayList<>();
    private final Grid adapter = new Grid();
    private GridView grid;
    private TextView status;
    private TextView searchBox;
    private VbKeyboard keyboard;
    private TextView version;
    private ImageView backdrop;
    private String backdropUrl;
    private int backdropGen;
    private HorizontalScrollView genreScroll;
    private LinearLayout genreRow, tabRow;

    private String mode = HOME;
    private String query = "";
    private String genreType = Vb.TYPE_MOVIE;
    private int genre = 0;
    private int page = 0, totalPages = 1, generation = 0, selected = -1;
    private boolean loading = false;
    private int posterW, posterH, screenH;

    // Home tab
    private VbUi.Page homeScroll;
    private LinearLayout homeRows;
    private Row continueRow;
    private boolean homeBuilt;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Vb.init(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().setBackgroundDrawable(new ColorDrawable(VbUi.BG));

        int pad = VbUi.dp(this, 32);
        int gap = VbUi.dp(this, 14);
        int screenW = getResources().getDisplayMetrics().widthPixels;
        screenH = getResources().getDisplayMetrics().heightPixels;
        posterW = (screenW - 2 * pad - (COLS - 1) * gap) / COLS;
        posterH = posterW * 3 / 2;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, VbUi.dp(this, 20), pad, 0);

        // --- top bar
        tabRow = new LinearLayout(this);
        tabRow.setGravity(Gravity.CENTER_VERTICAL);
        tabRow.addView(VbUi.label(this, "Watch", 20, VbUi.ACCENT, true), VbUi.lp(-2, -2, 0, 0, VbUi.dp(this, 24), 0));
        for (String name : new String[]{HOME, MOVIES, SHOWS, GENRES, WATCHLIST, SEARCH}) addTab(name);
        // Right end of the bar: the installed version, and an update's progress while one is coming in.
        tabRow.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        version = VbUi.label(this, "", 13, VbUi.DIM, false);
        tabRow.addView(version);
        root.addView(tabRow, VbUi.lp(-1, -2, 0, 0, 0, VbUi.dp(this, 12)));

        // --- search (Search tab only): what has been typed, and the app's own keyboard under it.
        // Results follow the typing. Down into the results hides the keyboard so the posters get
        // the screen; Up from the first row of results brings it back.
        searchBox = VbUi.label(this, "", 18, VbUi.TEXT, false);
        searchBox.setSingleLine(true);
        searchBox.setBackground(VbUi.round(VbUi.PANEL, VbUi.dp(this, 10), 0, 0));
        searchBox.setPadding(VbUi.dp(this, 16), VbUi.dp(this, 8), VbUi.dp(this, 16), VbUi.dp(this, 8));
        root.addView(searchBox, VbUi.lp(-1, -2, 0, 0, 0, VbUi.dp(this, 8)));
        keyboard = new VbKeyboard(this, text -> {
            query = text.trim();
            showQuery();
            Vb.MAIN.removeCallbacks(runSearch);
            Vb.MAIN.postDelayed(runSearch, 400);
        });
        root.addView(keyboard.view, VbUi.lp(-1, -2, 0, 0, 0, VbUi.dp(this, 10)));
        showQuery();

        // --- kind and genre chips (Genres tab only)
        genreScroll = new HorizontalScrollView(this);
        genreScroll.setHorizontalScrollBarEnabled(false);
        genreRow = new LinearLayout(this);
        genreScroll.addView(genreRow);
        root.addView(genreScroll, VbUi.lp(-1, -2, 0, 0, 0, 0)); // the grid brings its own margin

        // --- grid, status line and the Home rows share the rest of the screen
        FrameLayout body = new FrameLayout(this);
        grid = new GridView(this);
        VbUi.noWash(grid);
        grid.setNumColumns(COLS);
        grid.setHorizontalSpacing(gap);
        grid.setVerticalSpacing(VbUi.dp(this, 14));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setSelector(new ColorDrawable(Color.TRANSPARENT));
        grid.setVerticalScrollBarEnabled(false);
        grid.setClipToPadding(false);
        grid.setClipChildren(false);
        // Room around the cards so the focused one, drawn slightly larger, is not cut off.
        int room = VbUi.dp(this, 10);
        grid.setPadding(room, room, room, room);
        posterW = (screenW - 2 * pad - 2 * room - (COLS - 1) * gap) / COLS;
        posterH = posterW * 3 / 2;
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((p, v, pos, id) -> open(items.get(pos)));
        // Hold OK on a title of the watchlist to take it out.
        grid.setOnItemLongClickListener((p, v, pos, id) -> {
            if (!WATCHLIST.equals(mode)) return false;
            askRemove(items.get(pos), false);
            return true;
        });
        grid.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                selected = pos;
                mark();
                if (grid.hasFocus() && pos >= 0 && pos < items.size()) showBackdrop(items.get(pos));
                if (pos >= items.size() - 2 * COLS) loadMore();
            }

            @Override
            public void onNothingSelected(AdapterView<?> p) {
                selected = -1;
                mark();
            }
        });
        grid.setOnFocusChangeListener((v, f) -> {
            if (f) VbUi.gone(keyboard.view, true);
            mark();
        });
        grid.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(AbsListView v, int s) {}

            @Override
            public void onScroll(AbsListView v, int first, int visible, int total) {
                if (total > 0 && first + visible >= total - COLS) loadMore();
            }
        });
        body.addView(grid, new FrameLayout.LayoutParams(-1, -1));
        status = VbUi.label(this, "", 18, VbUi.DIM, false);
        status.setGravity(Gravity.CENTER);
        body.addView(status, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
        homeScroll = new VbUi.Page(this);
        homeRows = new LinearLayout(this);
        homeRows.setOrientation(LinearLayout.VERTICAL);
        homeRows.setClipChildren(false);
        homeRows.setPadding(0, 0, 0, VbUi.dp(this, 16));
        homeScroll.addView(homeRows, new FrameLayout.LayoutParams(-1, -2));
        body.addView(homeScroll, new FrameLayout.LayoutParams(-1, -1));
        root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1f));

        // Behind the page: the focused title's picture, as a soft wash of its colours. It is decoded
        // tiny and stretched over the screen, which blurs it for free, and darkened in the same
        // draw by a colour filter: one image, no blur effect and no extra translucent layer.
        FrameLayout page = new FrameLayout(this);
        backdrop = new ImageView(this);
        backdrop.setScaleType(ImageView.ScaleType.CENTER_CROP);
        backdrop.setColorFilter(0xB805080E);
        backdrop.setAlpha(0f);
        page.addView(backdrop, new FrameLayout.LayoutParams(-1, -1));
        page.addView(root, new FrameLayout.LayoutParams(-1, -1));
        setContentView(page);

        select(HOME);
        tabs.get(0).requestFocus();
        VbUpdate.onStatus(this, getIntent());
    }

    @Override
    protected void onStart() {
        super.onStart();
        VbNews.show(this, () -> VbUpdate.check(this, version));
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        VbUpdate.onStatus(this, i);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Only what can have changed while a title was open; the page and the focus stay as they were.
        if (HOME.equals(mode) && homeBuilt) fill(continueRow, Vb.getContinueWatching());
        Vb.MAIN.removeCallbacks(retryHome);
        if (HOME.equals(mode) && !homeBuilt) buildHome();
        if (WATCHLIST.equals(mode)) refreshWatchlist();
    }

    @Override
    protected void onPause() {
        super.onPause();
        Vb.MAIN.removeCallbacks(retryHome);
    }

    /** Where Up and Down lead where the nearest thing on the screen is not the right one. */
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int code = e.getKeyCode();
        // At the end of a row Left/Right stay put; only Up/Down change rows.
        if (VbUi.keepIn(tabRow, e) || VbUi.keepIn(genreRow, e)) return true;
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (grid.hasFocus()) {
            if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                super.dispatchKeyEvent(e);
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_UP && down && selected < COLS) {
                aboveGrid();
                return true;
            }
        } else if (code == KeyEvent.KEYCODE_DPAD_UP && down && genreRow.hasFocus()) {
            tab(GENRES).requestFocus();
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    /** Up from a grid's first row: the chosen genre, the keyboard, or the open tab. */
    private void aboveGrid() {
        if (SEARCH.equals(mode)) {
            VbUi.gone(keyboard.view, false);
            keyboard.focus();
            return;
        }
        if (GENRES.equals(mode)) {
            for (int i = genreRow.getChildCount() - 1; i >= 0; i--) {
                if (genreRow.getChildAt(i).isSelected()) {
                    genreRow.getChildAt(i).requestFocus();
                    return;
                }
            }
        }
        tab(mode).requestFocus();
    }

    // ---------------------------------------------------------------- search

    private final Runnable runSearch = () -> {
        if (SEARCH.equals(mode)) reload();
    };

    private void showQuery() {
        boolean none = keyboard.text().isEmpty();
        searchBox.setText(none ? "Search films and series…" : keyboard.text() + "▏");
        searchBox.setTextColor(none ? VbUi.DIM : VbUi.TEXT);
    }

    // ---------------------------------------------------------------- tabs

    private void addTab(final String name) {
        TextView t = VbUi.pill(this, name);
        t.setTag(name);
        t.setOnClickListener(v -> select(name));
        tabRow.addView(t, VbUi.lp(-2, -2, 0, 0, VbUi.dp(this, 8), 0));
        tabs.add(t);
    }

    private TextView tab(String name) {
        for (TextView t : tabs) if (name.equals(t.getTag())) return t;
        return tabs.get(0);
    }

    private void select(String name) {
        mode = name;
        for (TextView t : tabs) {
            t.setSelected(name.equals(t.getTag()));
            VbUi.restyle(t);
        }
        boolean isHome = HOME.equals(mode);
        VbUi.gone(homeScroll, !isHome);
        VbUi.gone(grid, isHome);
        VbUi.gone(searchBox, !SEARCH.equals(mode));
        VbUi.gone(keyboard.view, !SEARCH.equals(mode));
        VbUi.gone(genreScroll, !GENRES.equals(mode));
        if (GENRES.equals(mode) && genreRow.getChildCount() == 0) loadGenres();
        if (isHome) {
            generation++;
            items.clear();
            adapter.notifyDataSetChanged();
            status.setText("");
            buildHome();
            return;
        }
        reload();
        if (SEARCH.equals(mode)) Vb.MAIN.post(keyboard::focus);
    }

    @Override
    public void onBackPressed() {
        View tab = tab(mode);
        if (!tabRow.hasFocus()) {
            // From the page: back to the top and to this page's tab.
            if (HOME.equals(mode)) homeScroll.glide(0);
            else grid.setSelection(0);
            if (SEARCH.equals(mode)) VbUi.gone(keyboard.view, false);
            tab.requestFocus();
        } else if (!HOME.equals(mode)) {
            select(HOME);
            tab(HOME).requestFocus();
        } else {
            super.onBackPressed();
        }
    }

    // ---------------------------------------------------------------- Home

    private static final class Row {
        LinearLayout box, line;
        VbUi.Strip scroll;
        boolean wide;
        String shown; // the titles on show (null: none yet), so an unchanged list is not redrawn
        List<Vb.Item> list = new ArrayList<>();
    }

    private Row row(String title, String hint, boolean wide) {
        Row r = new Row();
        r.wide = wide;
        r.box = new LinearLayout(this);
        r.box.setTag(r);
        r.box.setOrientation(LinearLayout.VERTICAL);
        r.box.setClipChildren(false);
        TextView head = VbUi.label(this, title, 18, VbUi.TEXT, true);
        head.setPadding(0, VbUi.dp(this, 6), 0, 0);
        if (hint != null) {
            android.text.SpannableString h = new android.text.SpannableString("   ·  " + hint);
            h.setSpan(new android.text.style.ForegroundColorSpan(VbUi.DIM), 0, h.length(), 0);
            h.setSpan(new android.text.style.RelativeSizeSpan(0.72f), 0, h.length(), 0);
            head.append(h);
        }
        r.box.addView(head);
        r.scroll = new VbUi.Strip(this);
        r.line = new LinearLayout(this);
        // Room around the cards so the focused one, drawn slightly larger, is not cut off.
        r.line.setPadding(VbUi.dp(this, 8), VbUi.dp(this, 10), VbUi.dp(this, 8), VbUi.dp(this, 8));
        r.line.setClipToPadding(false);
        r.line.setClipChildren(false);
        r.scroll.addView(r.line);
        r.box.addView(r.scroll, new LinearLayout.LayoutParams(-1, -2));
        r.box.setVisibility(View.GONE);
        homeRows.addView(r.box, new LinearLayout.LayoutParams(-1, -2));
        return r;
    }

    private int posterRowH; // of a poster in a Home row

    /** Picture height of a row's cards. Posters are sized so that two whole rows fit under the tabs. */
    private int cardH(Row r) {
        if (r.wide) return screenH * 20 / 100;
        if (posterRowH == 0) {
            int any = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
            View head = VbUi.label(this, "X", 18, VbUi.TEXT, true), card = VbUi.card(this, 0);
            head.measure(any, any);
            card.measure(any, any);
            tabRow.measure(any, any);
            int page = screenH - VbUi.dp(this, 20 + 12) - tabRow.getMeasuredHeight();
            int around = head.getMeasuredHeight() + VbUi.dp(this, 6 + 10 + 8) + card.getMeasuredHeight();
            posterRowH = Math.max(screenH * 18 / 100, Math.min(screenH * 28 / 100, page / 2 - around - VbUi.dp(this, 2)));
        }
        return posterRowH;
    }

    private static int cardW(Row r, int h) {
        return r.wide ? h * 16 / 9 : h * 2 / 3;
    }

    private void fill(final Row r, List<Vb.Item> list) {
        int n = Math.min(list.size(), 20);
        StringBuilder key = new StringBuilder();
        for (int i = 0; i < n; i++) {
            Vb.Item it = list.get(i);
            key.append(it.type).append(it.id).append('_').append(it.season).append('_').append(it.episode)
                    .append('_').append(it.resumePosition).append(',');
        }
        // Nothing new (coming back from a title): leave the row, its focus and scroll alone.
        if (key.toString().equals(r.shown)) return;
        r.shown = key.toString();
        r.line.animate().cancel();
        r.line.setAlpha(1f);
        int at = r.line.hasFocus() ? r.line.indexOfChild(r.line.getFocusedChild()) : -1;
        Vb.Item was = at >= 0 && at < r.list.size() ? r.list.get(at) : null;
        r.list = new ArrayList<>(list.subList(0, n));
        r.line.removeAllViews();
        int h = cardH(r), w = cardW(r, h);
        for (int i = 0; i < n; i++) {
            final Vb.Item it = list.get(i);
            final View card = VbUi.card(this, h);
            String caption = null;
            if (r == continueRow && Vb.TYPE_TV.equals(it.type)) caption = "S" + it.season + " E" + it.episode + " · " + it.title;
            VbUi.bind(card, it, w, r.wide, caption, i >= (r.wide ? 5 : 9));
            card.setFocusable(true);
            card.setOnClickListener(v -> open(it));
            if (r == continueRow) {
                card.setOnLongClickListener(v -> {
                    askRemove(it, true);
                    return true;
                });
            }
            card.setOnFocusChangeListener((v, has) -> {
                VbUi.focus(v, has);
                if (!has) return;
                showBackdrop(it);
                if (v.isLaidOut()) reveal(r, v);
                else v.post(() -> {
                    if (v.isFocused()) reveal(r, v);
                });
            });
            // Left and Right stay inside the row: at its ends they do nothing. Up and Down go one row.
            final boolean first = i == 0, last = i == n - 1;
            card.setOnKeyListener((v, code, ev) -> {
                if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    if (ev.getAction() == KeyEvent.ACTION_DOWN) step(r, v, code == KeyEvent.KEYCODE_DPAD_UP ? -1 : 1);
                    return true;
                }
                return first && code == KeyEvent.KEYCODE_DPAD_LEFT || last && code == KeyEvent.KEYCODE_DPAD_RIGHT;
            });
            r.line.addView(card, VbUi.lp(w, -2, 0, 0, VbUi.dp(this, 14), 0));
        }
        VbUi.gone(r.box, n == 0);
        if (at < 0) return;
        if (n == 0) {
            focusHome();
            return;
        }
        // Keep focus on the same title if it is still there, else at the same place in the row.
        int to = Math.min(at, n - 1);
        for (int i = 0; i < n; i++) if (was != null && was.id == list.get(i).id && was.type.equals(list.get(i).type)) to = i;
        r.line.getChildAt(to).requestFocus();
    }

    /** Show the whole row and the whole card, moving only what is not in view already. */
    private void reveal(Row r, View card) {
        if (r.box == firstRow() && r.box.getBottom() <= homeScroll.getHeight()) homeScroll.glide(0);
        else homeScroll.reveal(r.box);
        r.scroll.reveal(card);
    }

    private View firstRow() {
        for (int i = 0; i < homeRows.getChildCount(); i++) if (hasCards(homeRows.getChildAt(i))) return homeRows.getChildAt(i);
        return null;
    }

    /** On show, and with titles in it rather than the empty places of ones still to come. */
    private static boolean hasCards(View box) {
        Row r = (Row) box.getTag();
        return box.getVisibility() == View.VISIBLE && r.shown != null && r.line.getChildCount() > 0;
    }

    /** From a card to the row above (-1) or below (1), to the card nearest in line with it. */
    private void step(Row from, View card, int dir) {
        for (int i = homeRows.indexOfChild(from.box) + dir; i >= 0 && i < homeRows.getChildCount(); i += dir) {
            if (!hasCards(homeRows.getChildAt(i))) continue;
            Row to = (Row) homeRows.getChildAt(i).getTag();
            int x = (card.getLeft() + card.getRight()) / 2 - from.scroll.goal() + to.scroll.goal();
            View best = null;
            int off = Integer.MAX_VALUE;
            for (int k = 0; k < to.line.getChildCount(); k++) {
                View c = to.line.getChildAt(k);
                int d = Math.abs((c.getLeft() + c.getRight()) / 2 - x);
                if (d < off) {
                    off = d;
                    best = c;
                }
            }
            if (best != null) best.requestFocus();
            return;
        }
        if (dir < 0) {
            homeScroll.glide(0);
            tab(HOME).requestFocus();
        }
    }

    /** The first card of Home, or its tab while there is none. */
    private void focusHome() {
        View box = firstRow();
        if (box == null) tab(HOME).requestFocus();
        else ((Row) box.getTag()).line.getChildAt(0).requestFocus();
    }

    /** Before a row's titles arrive: its name and the empty places of its cards, breathing slowly,
     *  so the page has its shape from the start and does not jump as they come in. */
    private void waiting(Row r) {
        int h = cardH(r), w = cardW(r, h);
        for (int i = 0; i < getResources().getDisplayMetrics().widthPixels / w + 1; i++) {
            View v = VbUi.card(this, h);
            VbUi.gone(((VbUi.Card) v.getTag()).tag, true);
            r.line.addView(v, VbUi.lp(w, -2, 0, 0, VbUi.dp(this, 14), 0));
        }
        r.box.setVisibility(View.VISIBLE);
        breathe(r, true);
    }

    private void breathe(final Row r, final boolean down) {
        r.line.animate().alpha(down ? 0.45f : 1f).setDuration(700).withEndAction(() -> {
            if (r.shown == null && !isFinishing() && r.box.getVisibility() == View.VISIBLE) breathe(r, !down);
        }).start();
    }

    /** Ask, then take a title out of "Continue watching" or the watchlist. */
    private void askRemove(final Vb.Item it, final boolean recent) {
        String from = recent ? "Continue watching" : "your watchlist";
        VbUi.choose(this, it.title, null, new String[]{"Remove from " + from, "Cancel"}, -1, which -> {
            if (which != 0) return;
            if (recent) {
                Vb.forgetRecent(it);
                fill(continueRow, Vb.getContinueWatching());
            } else {
                if (Vb.isInWatchlist(it.id, it.type)) Vb.toggleWatchlist(it);
                refreshWatchlist();
            }
        });
    }

    /** Put {@code it}'s picture behind the page, after a short pause so moving along a row stays light. */
    private void showBackdrop(Vb.Item it) {
        final String url = it == null ? null : VbUi.sized(it.getBackdropUrl(), 300);
        if (url == null ? backdropUrl == null : url.equals(backdropUrl)) return;
        backdropUrl = url;
        final int g = ++backdropGen;
        Vb.MAIN.postDelayed(() -> {
            if (g != backdropGen || isFinishing()) return;
            backdrop.animate().alpha(0f).setDuration(150).withEndAction(() -> {
                if (g != backdropGen || url == null) return;
                VbUi.image(backdrop, url, 48);
                backdrop.animate().alpha(1f).setDuration(350).start();
            }).start();
        }, 250);
    }

    private Row newRow(String title) {
        Row r = row(title, null, false);
        waiting(r);
        return r;
    }

    private void load(final Row r, final Vb.Job<Vb.Page> job) {
        Vb.async(job, (p, err) -> {
            if (isFinishing()) return;
            if (p != null) fill(r, p.items);
            else VbUi.gone(r.box, true);
            homeLoaded(err);
        });
    }

    private int homePending, homeFailed;

    /** One Home row has answered. If none of them could be loaded, say so instead of an empty page. */
    private void homeLoaded(Exception err) {
        homePending--;
        if (err != null) homeFailed++;
        if (homePending > 0 || !HOME.equals(mode)) return;
        boolean nothing = homeFailed > 0 && visibleRows() == 0;
        status.setText(nothing ? "Could not reach the catalogue.\nTrying again by itself…" : "");
        if (nothing) {
            homeBuilt = false;
            Vb.MAIN.removeCallbacks(retryHome);
            Vb.MAIN.postDelayed(retryHome, 8_000);
        }
    }

    private final Runnable retryHome = () -> {
        if (!isFinishing() && HOME.equals(mode) && !homeBuilt) buildHome();
    };

    private int visibleRows() {
        int n = 0;
        for (int i = 0; i < homeRows.getChildCount(); i++) if (homeRows.getChildAt(i).getVisibility() == View.VISIBLE) n++;
        return n;
    }

    private void buildHome() {
        if (homeBuilt) {
            fill(continueRow, Vb.getContinueWatching());
            return;
        }
        homeBuilt = true;
        homeRows.removeAllViews();
        status.setText("");
        continueRow = row("Continue watching", "Hold OK to remove", true);
        fill(continueRow, Vb.getContinueWatching());
        final String m = Vb.TYPE_MOVIE, t = Vb.TYPE_TV;
        homePending = 9;
        homeFailed = 0;
        load(newRow("Trending films"), () -> Vb.list("/trending/movie/day", m, 1));
        load(newRow("Trending series"), () -> Vb.list("/trending/tv/day", t, 1));
        load(newRow("In cinemas now"), () -> Vb.list("/movie/now_playing", m, 1));
        load(newRow("Netflix"), () -> Vb.list("/discover/tv?with_networks=213&sort_by=popularity.desc", t, 1));
        load(newRow("Prime Video"), () -> Vb.list("/discover/tv?with_networks=1024&sort_by=popularity.desc", t, 1));
        load(newRow("Apple TV+"), () -> Vb.list("/discover/tv?with_networks=2552&sort_by=popularity.desc", t, 1));
        load(newRow("Disney+"), () -> Vb.list("/discover/tv?with_networks=2739&sort_by=popularity.desc", t, 1));
        load(newRow("Top rated films"), () -> Vb.list("/movie/top_rated", m, 1));
        load(newRow("Top rated series"), () -> Vb.list("/tv/top_rated", t, 1));
    }

    // ---------------------------------------------------------------- grid tabs

    private void loadGenres() {
        final String type = genreType;
        Vb.async(() -> Vb.genres(type), (list, err) -> {
            if (isFinishing() || !type.equals(genreType)) return;
            boolean hadFocus = genreRow.hasFocus();
            genreRow.removeAllViews();
            // First the kind, then that kind's genres.
            for (final String kind : new String[]{Vb.TYPE_MOVIE, Vb.TYPE_TV}) {
                TextView chip = VbUi.pill(this, Vb.TYPE_MOVIE.equals(kind) ? "Films" : "Series");
                chip.setSelected(kind.equals(genreType));
                VbUi.restyle(chip);
                chip.setOnClickListener(v -> {
                    if (kind.equals(genreType)) return;
                    genreType = kind;
                    genre = 0;
                    loadGenres();
                });
                genreRow.addView(chip, VbUi.lp(-2, -2, 0, 0, VbUi.dp(this, 8), 0));
            }
            View gapView = new View(this);
            gapView.setBackgroundColor(VbUi.LINE);
            genreRow.addView(gapView, VbUi.lp(VbUi.dp(this, 1), VbUi.dp(this, 22), VbUi.dp(this, 6), 0, VbUi.dp(this, 14), 0));
            if (list == null) {
                status.setText("Could not load the genres.\n" + reason(err));
                return;
            }
            for (final Vb.Genre g : list) {
                final TextView chip = VbUi.pill(this, g.name);
                chip.setTag(g.id);
                chip.setOnClickListener(v -> pickGenre(g.id));
                genreRow.addView(chip, VbUi.lp(-2, -2, 0, 0, VbUi.dp(this, 8), 0));
            }
            genreScroll.scrollTo(0, 0);
            if (hadFocus) genreRow.getChildAt(Vb.TYPE_MOVIE.equals(genreType) ? 0 : 1).requestFocus();
            if (!list.isEmpty()) pickGenre(list.get(0).id);
        });
    }

    private void pickGenre(int id) {
        genre = id;
        for (int i = 0; i < genreRow.getChildCount(); i++) {
            View c = genreRow.getChildAt(i);
            if (!(c.getTag() instanceof Integer)) continue;
            c.setSelected(((Integer) c.getTag()) == id);
            VbUi.restyle((TextView) c);
        }
        if (GENRES.equals(mode)) reload();
    }

    private void refreshWatchlist() {
        // In place, so the focus and the scroll stay where they were.
        List<Vb.Item> now = Vb.getWatchlist();
        boolean same = now.size() == items.size();
        for (int i = 0; same && i < now.size(); i++) same = now.get(i).id == items.get(i).id && now.get(i).type.equals(items.get(i).type);
        if (same) return;
        boolean had = grid.hasFocus();
        items.clear();
        items.addAll(now);
        adapter.notifyDataSetChanged();
        status.setText(items.isEmpty() ? EMPTY_WATCHLIST : "");
        if (items.isEmpty()) {
            selected = -1;
            if (had) tab(WATCHLIST).requestFocus();
        } else if (selected >= items.size()) grid.setSelection(items.size() - 1);
    }

    private void reload() {
        generation++;
        items.clear();
        adapter.notifyDataSetChanged();
        page = 0;
        totalPages = 1;
        loading = false;
        selected = -1;
        if (WATCHLIST.equals(mode)) {
            items.addAll(Vb.getWatchlist());
            adapter.notifyDataSetChanged();
            status.setText(items.isEmpty() ? EMPTY_WATCHLIST : "");
            return;
        }
        if (SEARCH.equals(mode) && query.length() == 0) {
            status.setText("Results appear here as you type.");
            return;
        }
        if (GENRES.equals(mode) && genre == 0) {
            status.setText("Loading…");
            return;
        }
        loadMore();
    }

    private void loadMore() {
        if (loading || page >= totalPages || WATCHLIST.equals(mode) || HOME.equals(mode)) return;
        if (SEARCH.equals(mode) && query.length() == 0) return;
        loading = true;
        final int gen = generation;
        final int next = page + 1;
        final String m = mode, q = query, gt = genreType;
        final int g = genre;
        if (items.isEmpty()) status.setText("Loading…");
        Vb.async(() -> SEARCH.equals(m) ? Vb.search(q, next)
                : GENRES.equals(m) ? Vb.popular(gt, next, g)
                : Vb.popular(MOVIES.equals(m) ? Vb.TYPE_MOVIE : Vb.TYPE_TV, next, 0), (p, err) -> {
            if (gen != generation || isFinishing()) return;
            loading = false;
            if (p == null) {
                if (items.isEmpty()) status.setText("Could not load this page.\n" + reason(err));
                else Toast.makeText(this, "Could not load more: " + reason(err), Toast.LENGTH_SHORT).show();
                return;
            }
            page = next;
            totalPages = Math.max(p.totalPages, 1);
            items.addAll(p.items);
            adapter.notifyDataSetChanged();
            status.setText(items.isEmpty() ? "Nothing found." : "");
        });
    }

    static String reason(Exception e) {
        if (e == null) return "";
        if (e instanceof java.net.UnknownHostException || e instanceof java.net.ConnectException) return "No connection.";
        if (e instanceof java.net.SocketTimeoutException) return "The server took too long to answer.";
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    private void open(Vb.Item it) {
        Intent i = new Intent(this, VbDetailActivity.class);
        try {
            i.putExtra("item_json", it.toJson().toString());
        } catch (Exception e) {
            return;
        }
        startActivity(i);
    }

    /** Paint the focus ring on the selected card only (GridView keeps focus itself). */
    private void mark() {
        boolean focused = grid.hasFocus();
        int first = grid.getFirstVisiblePosition();
        for (int i = 0; i < grid.getChildCount(); i++) {
            VbUi.focus(grid.getChildAt(i), focused && first + i == selected);
        }
    }

    private final class Grid extends BaseAdapter {
        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int pos) {
            return items.get(pos);
        }

        @Override
        public long getItemId(int pos) {
            return pos;
        }

        @Override
        public View getView(int pos, View v, ViewGroup parent) {
            if (v == null) v = VbUi.card(VbBrowseActivity.this, posterH);
            VbUi.bind(v, items.get(pos), posterW, false, null, false);
            v.setScaleX(1f);
            v.setScaleY(1f);
            VbUi.focus(v, grid.hasFocus() && pos == selected);
            return v;
        }
    }
}
