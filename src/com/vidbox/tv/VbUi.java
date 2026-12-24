package com.vidbox.tv;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.LruCache;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;

/**
 * The look every screen shares, and a small cached image loader.
 *
 * Focus is shown one way everywhere: a button turns white with dark text; a poster card gets a
 * white ring, grows a little, and its title turns white (and scrolls if it is too long to fit).
 * Everything is flat colour: no blur and no stacked translucent layers, which the TV's graphics
 * chip is too weak for.
 */
final class VbUi {
    // The same colours and font as «شبکه نمایش خانگی» (Hengam): deep navy, slate, sky blue, Vazirmatn.
    static final int BG = 0xFF05080E;
    static final int PANEL = 0xFF111827;
    static final int ACCENT = 0xFF38BDF8;
    static final int TEXT = 0xFFF1F5F9;
    static final int DIM = 0xFF94A3B8;
    static final int LINE = 0xFF1E293B; // hairlines and idle fills

    private VbUi() {}

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    private static Typeface regular, bold;

    /** Vazirmatn (assets/fonts, SIL OFL), regular or bold; the system font if it cannot be read. */
    static Typeface font(Context c, boolean isBold) {
        if (regular == null && c != null) {
            try {
                regular = Typeface.createFromAsset(c.getAssets(), "fonts/Vazirmatn-Regular.ttf");
                bold = Typeface.createFromAsset(c.getAssets(), "fonts/Vazirmatn-Bold.ttf");
            } catch (RuntimeException e) {
                regular = Typeface.DEFAULT;
                bold = Typeface.DEFAULT_BOLD;
            }
        }
        if (regular == null) return isBold ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT;
        return isBold ? bold : regular;
    }

    static TextView label(Context c, String s, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setTypeface(font(c, bold));
        return t;
    }

    static LinearLayout.LayoutParams lp(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.setMargins(l, t, r, b);
        return p;
    }

    static GradientDrawable round(int fill, float radiusPx, int strokePx, int strokeColor) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(radiusPx);
        if (strokePx > 0) g.setStroke(strokePx, strokeColor);
        return g;
    }

    /** Off with the platform's own grey wash over whatever has focus: the app shows focus itself. */
    static void noWash(View v) {
        if (android.os.Build.VERSION.SDK_INT >= 26) v.setDefaultFocusHighlightEnabled(false);
    }

    static void gone(View v, boolean gone) {
        v.setVisibility(gone ? View.GONE : View.VISIBLE);
    }

    // ---------------------------------------------------------------- buttons

    /**
     * A D-pad button: white when focused, accent-tinted when {@code setSelected(true)}.
     * Call {@link #restyle(TextView)} after changing the selected state.
     */
    static TextView pill(Context c, String s) {
        final TextView t = label(c, s, 15, TEXT, true);
        noWash(t);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(c, 16), dp(c, 8), dp(c, 16), dp(c, 8));
        t.setFocusable(true);
        t.setFocusableInTouchMode(false);
        t.setClickable(true);
        t.setSingleLine(true);
        t.setOnFocusChangeListener((v, f) -> restyle(t));
        restyle(t);
        return t;
    }

    static void restyle(TextView t) {
        float r = dp(t.getContext(), 20);
        if (t.isFocused()) {
            t.setBackground(round(Color.WHITE, r, 0, 0));
            t.setTextColor(BG);
        } else if (t.isSelected()) {
            t.setBackground(round(0x4038BDF8, r, 0, 0));
            t.setTextColor(ACCENT);
        } else {
            t.setBackground(round(0x14FFFFFF, r, 0, 0));
            t.setTextColor(TEXT);
        }
    }

    // ---------------------------------------------------------------- scrolling

    /**
     * A page of rows that moves only when told to ({@link #glide}): the platform's own scrolling on
     * every change of focus is off, so a row already in full view leaves the page where it is.
     */
    static final class Page extends android.widget.ScrollView {
        private android.animation.ValueAnimator anim;
        private int target;

        Page(Context c) {
            super(c);
            setVerticalScrollBarEnabled(false);
            noWash(this);
        }

        @Override
        protected int computeScrollDeltaToGetChildRectOnScreen(android.graphics.Rect rect) {
            return 0;
        }

        /** Where the page is, or is on its way to. */
        int goal() {
            return anim != null && anim.isRunning() ? target : getScrollY();
        }

        void glide(int y) {
            y = Math.max(0, Math.min(y, getChildAt(0).getHeight() - getHeight()));
            if (y == goal()) return;
            if (anim != null) anim.cancel();
            target = y;
            anim = slide(getScrollY(), y, v -> scrollTo(0, v));
        }

        /** Bring {@code box}, a child of the page, into full view by the shortest way; nothing if it is. */
        void reveal(View box) {
            int y = goal(), h = getHeight(), top = box.getTop(), bottom = box.getBottom();
            if (h == 0) return;
            if (top < y) glide(top);
            else if (bottom > y + h) glide(Math.min(top, bottom - h));
        }
    }

    /** A row of cards that moves only when the focused card is at its edge, and only as far as needed. */
    static final class Strip extends android.widget.HorizontalScrollView {
        private android.animation.ValueAnimator anim;
        private int target;

        Strip(Context c) {
            super(c);
            setHorizontalScrollBarEnabled(false);
            setClipToPadding(false);
            setClipChildren(false);
        }

        @Override
        protected int computeScrollDeltaToGetChildRectOnScreen(android.graphics.Rect rect) {
            return 0;
        }

        int goal() {
            return anim != null && anim.isRunning() ? target : getScrollX();
        }

        /** Keeps a margin beside the card, so it is not cut when drawn larger and the next one peeks in. */
        void reveal(View card) {
            int x = goal(), w = getWidth(), edge = dp(getContext(), 28);
            if (w == 0) return;
            int to = card.getLeft() - edge < x ? card.getLeft() - edge
                    : card.getRight() + edge > x + w ? card.getRight() + edge - w : x;
            to = Math.max(0, Math.min(to, getChildAt(0).getWidth() - w));
            if (to == x) return;
            if (anim != null) anim.cancel();
            target = to;
            anim = slide(getScrollX(), to, v -> scrollTo(v, 0));
        }
    }

    private static android.animation.ValueAnimator slide(int from, int to, java.util.function.IntConsumer step) {
        android.animation.ValueAnimator a = android.animation.ValueAnimator.ofInt(from, to);
        a.setDuration(200);
        a.setInterpolator(new android.view.animation.DecelerateInterpolator());
        a.addUpdateListener(v -> step.accept((Integer) v.getAnimatedValue()));
        a.start();
        return a;
    }

    /**
     * Left/Right inside {@code row} stay in it: at its ends they do nothing, instead of the
     * platform's focus search jumping to the nearest thing of another row. True: the key was eaten.
     */
    static boolean keepIn(android.view.ViewGroup row, android.view.KeyEvent e) {
        int code = e.getKeyCode();
        if (code != android.view.KeyEvent.KEYCODE_DPAD_LEFT && code != android.view.KeyEvent.KEYCODE_DPAD_RIGHT) return false;
        View f = row.findFocus();
        if (f == null || e.getAction() != android.view.KeyEvent.ACTION_DOWN) return false;
        return android.view.FocusFinder.getInstance().findNextFocus(row, f,
                code == android.view.KeyEvent.KEYCODE_DPAD_LEFT ? View.FOCUS_LEFT : View.FOCUS_RIGHT) == null;
    }

    // ---------------------------------------------------------------- choices

    interface Pick {
        void on(int which);
    }

    /**
     * A choice in the app's own look, in place of the system's dialog: a dark rounded panel, the
     * title in bold, an optional note under it, and one button per option ({@code current} is drawn
     * as chosen and focused first; -1 for none, the first option is focused).
     */
    static android.app.Dialog choose(android.app.Activity a, String title, CharSequence note, String[] options, int current, final Pick pick) {
        final android.app.Dialog d = new android.app.Dialog(a);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(a, 28), dp(a, 24), dp(a, 28), dp(a, 24));
        box.setBackground(round(PANEL, dp(a, 24), 0, 0));
        TextView t = label(a, title, 20, TEXT, true);
        t.setMaxLines(2);
        t.setEllipsize(TextUtils.TruncateAt.END);
        box.addView(t);
        if (note != null && note.length() > 0) {
            TextView n = label(a, "", 14, DIM, false);
            n.setText(note);
            box.addView(n, lp(-2, -2, 0, dp(a, 4), 0, 0));
        }
        LinearLayout list = new LinearLayout(a);
        list.setOrientation(LinearLayout.VERTICAL);
        TextView first = null;
        for (int i = 0; i < options.length; i++) {
            final int which = i;
            TextView b = pill(a, options[i]);
            b.setEllipsize(TextUtils.TruncateAt.END);
            b.setPadding(dp(a, 20), dp(a, 10), dp(a, 20), dp(a, 10));
            b.setSelected(i == current);
            restyle(b);
            b.setOnClickListener(v -> {
                d.dismiss();
                pick.on(which);
            });
            list.addView(b, lp(-1, -2, 0, i == 0 ? 0 : dp(a, 8), 0, 0));
            if (first == null || i == current) first = b;
        }
        // The title stays; only the options scroll when there are many.
        android.widget.ScrollView scroll = new android.widget.ScrollView(a);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setFocusable(false); // only the options take the focus
        scroll.addView(list);
        LinearLayout.LayoutParams sl = new LinearLayout.LayoutParams(-1, -2, 1f);
        sl.topMargin = dp(a, 18);
        box.addView(scroll, sl);
        d.setContentView(box);
        android.view.Window w = d.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            // As tall as its options, but never edge to edge.
            int most = a.getResources().getDisplayMetrics().heightPixels * 84 / 100;
            box.measure(View.MeasureSpec.makeMeasureSpec(dp(a, 460), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            w.setLayout(dp(a, 460), box.getMeasuredHeight() > most ? most : android.view.ViewGroup.LayoutParams.WRAP_CONTENT);
            w.setDimAmount(0.75f);
        }
        d.show();
        // After the first layout: a view without a size yet cannot take the focus, and it would land
        // on the first option instead of the current one.
        final TextView to = first;
        if (to != null) to.post(to::requestFocus);
        return d;
    }

    /** Lines as a bulleted list for {@link #choose}; a long line goes on under its own text. */
    static CharSequence bullets(Context c, java.util.List<String> lines) {
        android.text.SpannableStringBuilder out = new android.text.SpannableStringBuilder();
        for (String s : lines) {
            if (out.length() > 0) out.append('\n');
            int from = out.length();
            out.append(s);
            out.setSpan(new android.text.style.BulletSpan(dp(c, 10), ACCENT), from, out.length(), 0);
        }
        out.setSpan(new android.text.style.ForegroundColorSpan(TEXT), 0, out.length(), 0);
        return out;
    }

    // ---------------------------------------------------------------- poster cards

    /** The views of one poster card; kept in the card's tag. */
    static final class Card {
        FrameLayout frame;
        ImageView image;
        TextView title, tag;
        View progress;
    }

    /** A card: picture (with a "TV" tag and a resume bar), one-line title underneath. */
    static View card(Context c, int imageH) {
        LinearLayout card = new LinearLayout(c);
        noWash(card);
        card.setOrientation(LinearLayout.VERTICAL);
        Card h = new Card();
        h.frame = new FrameLayout(c);
        h.frame.setBackground(round(PANEL, dp(c, 8), 0, 0));
        h.frame.setClipToOutline(true);
        h.image = new ImageView(c);
        h.image.setScaleType(ImageView.ScaleType.CENTER_CROP);
        h.frame.addView(h.image, new FrameLayout.LayoutParams(-1, -1));
        h.tag = label(c, "TV", 11, BG, true);
        h.tag.setBackground(round(ACCENT, dp(c, 4), 0, 0));
        h.tag.setPadding(dp(c, 6), dp(c, 2), dp(c, 6), dp(c, 2));
        FrameLayout.LayoutParams tl = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.LEFT);
        tl.setMargins(dp(c, 6), dp(c, 6), 0, 0);
        h.frame.addView(h.tag, tl);
        h.progress = new View(c);
        h.progress.setBackgroundColor(ACCENT);
        h.frame.addView(h.progress, new FrameLayout.LayoutParams(0, dp(c, 4), Gravity.BOTTOM | Gravity.LEFT));
        card.addView(h.frame, new LinearLayout.LayoutParams(-1, imageH));
        h.title = label(c, "", 13, DIM, false);
        h.title.setSingleLine(true);
        h.title.setEllipsize(TextUtils.TruncateAt.END);
        h.title.setMarqueeRepeatLimit(-1);
        h.title.setHorizontalFadingEdgeEnabled(false);
        h.title.setPadding(dp(c, 2), dp(c, 6), dp(c, 2), 0);
        card.addView(h.title, new LinearLayout.LayoutParams(-1, -2));
        card.setTag(h);
        return card;
    }

    /** Fill a card. {@code wide}: the landscape still instead of the poster; {@code later}: not on the screen yet. */
    static void bind(View card, Vb.Item it, int imageW, boolean wide, String caption, boolean later) {
        Card h = (Card) card.getTag();
        h.title.setText(caption != null ? caption : it.title);
        gone(h.tag, wide || !Vb.TYPE_TV.equals(it.type));
        String url = wide ? it.getBackdropUrl() : it.getPosterUrl();
        image(h.image, sized(url, wide ? 300 : 185), imageW, later);
        int w = 0;
        if (it.resumePosition > 0 && it.duration > 0) {
            w = (int) Math.max(dp(card.getContext(), 6), imageW * it.resumePosition / it.duration);
        }
        h.progress.getLayoutParams().width = w;
        h.progress.requestLayout();
    }

    /** The one focus indication for cards. */
    static void focus(View card, boolean on) {
        Card h = (Card) card.getTag();
        Context c = card.getContext();
        h.frame.setForeground(on ? round(Color.TRANSPARENT, dp(c, 8), dp(c, 3), Color.WHITE) : null);
        h.title.setTextColor(on ? Color.WHITE : DIM);
        marquee(h.title, on);
        float s = on ? 1.06f : 1f;
        card.animate().cancel(); // one still growing would otherwise finish after focus has left
        if (card.getScaleX() != s) card.animate().scaleX(s).scaleY(s).setDuration(120).start();
    }

    /** Scroll a one-line title that does not fit (while {@code on}); otherwise cut it with an ellipsis. */
    static void marquee(TextView t, boolean on) {
        CharSequence s = t.getText();
        int room = t.getWidth() - t.getPaddingLeft() - t.getPaddingRight();
        boolean scroll = on && room > 0 && t.getPaint().measureText(s, 0, s.length()) > room;
        // A title that fits keeps the ellipsis mode, so it can never move.
        TextUtils.TruncateAt mode = scroll ? TextUtils.TruncateAt.MARQUEE : TextUtils.TruncateAt.END;
        if (t.getEllipsize() != mode) t.setEllipsize(mode);
        t.setSelected(scroll); // the platform marquee runs only on a selected or focused view
    }

    // ---------------------------------------------------------------- images

    /** TMDB serves each picture at several widths; ask for one near what is drawn. */
    static String sized(String url, int width) {
        if (url == null) return null;
        return url.replaceFirst("/t/p/w\\d+/", "/t/p/w" + width + "/");
    }

    /** Pictures on the screen now come before those further along a row ({@code later}). */
    private static final class Fetch implements Runnable, Comparable<Fetch> {
        private static final java.util.concurrent.atomic.AtomicLong SEQ = new java.util.concurrent.atomic.AtomicLong();
        final Runnable job;
        final boolean later;
        final long seq = SEQ.incrementAndGet();

        Fetch(boolean later, Runnable job) {
            this.later = later;
            this.job = job;
        }

        @Override
        public void run() {
            job.run();
        }

        @Override
        public int compareTo(Fetch o) {
            return later != o.later ? (later ? 1 : -1) : Long.compare(seq, o.seq);
        }
    }

    private static final ExecutorService POOL = new java.util.concurrent.ThreadPoolExecutor(6, 6, 0,
            java.util.concurrent.TimeUnit.MILLISECONDS, new java.util.concurrent.PriorityBlockingQueue<>());
    private static final LruCache<String, Bitmap> MEM =
            new LruCache<String, Bitmap>((int) (Runtime.getRuntime().maxMemory() / 6)) {
                @Override
                protected int sizeOf(String key, Bitmap value) {
                    return value.getByteCount();
                }
            };

    /** Load {@code url} into {@code view}, downsampled to about {@code widthPx}. Safe for recycled views. */
    static void image(final ImageView view, final String url, final int widthPx) {
        image(view, url, widthPx, false);
    }

    /** @param later not on the screen yet: loaded after what is */
    static void image(final ImageView view, final String url, final int widthPx, boolean later) {
        if (url == null) {
            view.setTag(null);
            view.setImageDrawable(null);
            return;
        }
        if (url.equals(view.getTag()) && view.getDrawable() != null) return;
        view.setTag(url);
        final String key = url + "@" + widthPx;
        Bitmap hit = MEM.get(key);
        if (hit != null) {
            view.setImageBitmap(hit);
            return;
        }
        view.setImageDrawable(null);
        final Context app = view.getContext().getApplicationContext();
        POOL.execute(new Fetch(later, () -> {
            if (!url.equals(view.getTag())) return; // scrolled past: the view shows another title by now
            try {
                File dir = new File(app.getCacheDir(), "vb_img");
                if (!dir.exists()) dir.mkdirs();
                File f = new File(dir, Vb.md5(url));
                if (!f.exists() || f.length() == 0) {
                    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(10_000);
                    c.setReadTimeout(20_000);
                    c.setRequestProperty("User-Agent", Vb.UA);
                    byte[] data;
                    try {
                        data = Vb.readAll(c.getInputStream());
                    } finally {
                        c.disconnect();
                    }
                    File tmp = new File(dir, f.getName() + ".tmp");
                    try (FileOutputStream os = new FileOutputStream(tmp)) {
                        os.write(data);
                    }
                    tmp.renameTo(f);
                }
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(f.getPath(), o);
                int sample = 1;
                while (o.outWidth / (sample * 2) >= widthPx) sample *= 2;
                o = new BitmapFactory.Options();
                o.inSampleSize = sample;
                o.inPreferredConfig = Bitmap.Config.RGB_565;
                final Bitmap bmp = BitmapFactory.decodeFile(f.getPath(), o);
                if (bmp == null) {
                    f.delete();
                    return;
                }
                MEM.put(key, bmp);
                Vb.MAIN.post(() -> {
                    if (url.equals(view.getTag())) view.setImageBitmap(bmp);
                });
            } catch (Exception ignored) {
            }
        }));
    }
}
