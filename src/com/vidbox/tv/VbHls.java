package com.vidbox.tv;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Looks at a stream before anyone has to watch it. A server's page says "here is the film"; this
 * reads the address it gave and finds out for itself: is it a whole film or an advert, how sharp
 * is its best picture, do its pieces really come, and how fast do they come on this connection.
 * A stream is only played, or kept as a spare, after it has passed {@link #check}.
 *
 * It also gives {@link VbAudio} the list of a stream's pieces, so a few minutes of its sound can
 * be fetched to time the subtitles by.
 */
final class VbHls {
    private VbHls() {}

    /** One piece of a stream. */
    static final class Seg {
        String url;
        /** Where in the film it starts, and how long it is, in seconds. */
        double start, dur;
        long off = -1, len = -1;
        /** Set when the piece is locked with AES-128. */
        String keyUrl;
        byte[] iv;
        long seq;
    }

    /** The pieces of one rendition. */
    static final class Playlist {
        final List<Seg> segs = new ArrayList<>();
        String initUrl;
        long initOff = -1, initLen = -1;
        boolean ended, unreadable;
        double durS;
    }

    static final class Variant {
        String url;
        int bandwidth, height;
    }

    static final class Rendition {
        String url, lang, name;
        boolean def;
    }

    /** A stream that has been looked at. */
    static final class Stream {
        String url;
        Map<String, String> headers;
        boolean hls;
        /** Sharpest first. */
        final List<Variant> variants = new ArrayList<>();
        final List<Rendition> audio = new ArrayList<>();
        /** The pieces of the sharpest rendition. */
        Playlist top;
        int height, bandwidth;
        long durationMs;
        /** Megabits a second its first piece came at, and how many it needs; 0 when not known. */
        double mbps, needMbps;
        long checkMs;
        /** The pieces to take sound from (the lightest rendition), read when first asked for. */
        private Playlist soundList;

        /** Comes fast enough to play without stopping: half as fast again as it needs. */
        boolean fastEnough() {
            return mbps == 0 || needMbps == 0 || mbps >= needMbps * 1.5;
        }

        /**
         * The pieces the player will take the sound from: a rendition of its own, else the
         * picture's. (Not {@link #soundList}'s lightest one: a server's renditions can differ in
         * whether they carry sound at all.)
         */
        Playlist playedSound() throws Exception {
            for (Rendition r : audio) if (r.url != null) return soundList();
            return top;
        }

        synchronized Playlist soundList() throws Exception {
            if (soundList != null) return soundList;
            String u = null;
            for (Rendition r : audio) {
                if (r.url == null) continue;
                boolean en = r.lang != null && r.lang.toLowerCase().startsWith("en");
                if (u == null || en || r.def) u = r.url;
                if (en) break;
            }
            if (u == null && variants.size() > 1) {
                Variant low = variants.get(0);
                for (Variant v : variants) if (v.bandwidth > 0 && (low.bandwidth == 0 || v.bandwidth < low.bandwidth)) low = v;
                if (low != variants.get(0)) u = low.url;
            }
            soundList = u == null ? top : playlist(u, text(u, headers));
            if (soundList.segs.isEmpty()) soundList = top;
            return soundList;
        }

        @Override
        public String toString() {
            return String.format(java.util.Locale.US, "%s %dp %.1f Mbit/s needed, %s, %d min, checked in %d ms", hls ? "HLS" : "file", height, needMbps,
                    mbps == 0 ? "speed not measured (piece too small)" : String.format(java.util.Locale.US, "came at %.1f", mbps), durationMs / 60_000, checkMs);
        }
    }

    /** The stream is not one to play; the message says why. */
    static final class Refused extends Exception {
        /** A short clip in front of the film: the page will ask for the film next. */
        final boolean advert;
        /** Good but for its sound, which is missing: kept in case nothing else is found. */
        Stream mute;

        Refused(String why, boolean advert) {
            super(why);
            this.advert = advert;
        }
    }

    /**
     * Read the stream at {@code url} as the page would (same headers) and measure it.
     * {@code runtimeMin}: how long the film should be, 0 if not known. {@code screenH}: the
     * screen's height; the rendition measured is the sharpest one the screen can show, which is
     * the one that will be played.
     */
    static Stream check(String url, Map<String, String> headers, boolean hls, int runtimeMin, int screenH) throws Exception {
        long t0 = System.currentTimeMillis();
        Stream s = new Stream();
        s.url = url;
        s.headers = headers;
        s.hls = hls;
        if (!hls) {
            // A plain file: it has to answer, be big enough to be a film, and come at some speed.
            long[] got = sample(url, headers, -1, -1, 1_500_000, 2500, null);
            if (got[2] > 0 && got[2] < 30_000_000) throw new Refused("a " + got[2] / 1_000_000 + " MB file", true);
            s.mbps = speed(got);
            s.checkMs = System.currentTimeMillis() - t0;
            return s;
        }
        String body = text(url, headers);
        if (!body.startsWith("#EXTM3U")) throw new Refused("not a playlist", false);
        if (body.contains("#EXT-X-STREAM-INF")) {
            master(s, url, body);
            if (s.variants.isEmpty()) throw new Refused("an empty playlist", false);
            Variant best = s.variants.get(s.variants.size() - 1);
            for (Variant v : s.variants) {
                if (screenH <= 0 || v.height <= screenH + 8) {
                    best = v;
                    break;
                }
            }
            s.height = best.height;
            s.bandwidth = best.bandwidth;
            s.top = playlist(best.url, text(best.url, headers));
        } else {
            Variant only = new Variant();
            only.url = url;
            // One rendition and nothing said about it: its address often names it ("...-1080p-...").
            Matcher m = Pattern.compile("(?<![0-9])(2160|1440|1080|720|576|480|360)p?(?![0-9])").matcher(url.replaceAll("\\?.*", ""));
            if (m.find()) s.height = only.height = Integer.parseInt(m.group(1));
            s.variants.add(only);
            s.top = playlist(url, body);
        }
        if (s.top.segs.isEmpty()) throw new Refused("a playlist with nothing in it", false);
        if (!s.top.ended) throw new Refused("a live broadcast, not a film", false);
        s.durationMs = (long) (s.top.durS * 1000);
        if (s.durationMs < 120_000) throw new Refused("a " + s.durationMs / 1000 + " s clip", true);
        if (runtimeMin > 10 && s.durationMs < runtimeMin * 60_000L * 0.6) {
            throw new Refused("only " + s.durationMs / 60_000 + " min of a " + runtimeMin + " min film", false);
        }
        // Its first real piece, as fast as it comes.
        Seg first = s.top.segs.get(Math.min(1, s.top.segs.size() - 1));
        byte[] head = new byte[1_500_000];
        long[] got = sample(first.url, headers, first.off, first.len, 1_500_000, 2500, head);
        // Some servers wrap their pieces in a picture file's header, which no player here can read.
        if (first.keyUrl == null && !looksLikeMedia(head, (int) Math.min(got[0], 2048))) {
            throw new Refused("its pieces are not video as a player knows it", false);
        }
        // A server's page may ask for the sound and the picture apart; its sound alone also reads as a whole film.
        byte[] start = first.keyUrl != null ? null : java.util.Arrays.copyOf(head, (int) Math.min(got[0], head.length));
        if (!VbAudio.hasPicture(s, start)) throw new Refused("it is sound alone, without a picture", false);
        s.mbps = speed(got);
        s.needMbps = s.bandwidth > 0 ? s.bandwidth / 1e6 : (got[3] == 1 && first.dur > 0 ? got[0] * 8 / first.dur / 1e6 : 0);
        s.checkMs = System.currentTimeMillis() - t0;
        return s;
    }

    /** The start of a piece: MPEG transport stream, MP4 boxes, or plain AAC / MP3 sound (after an ID3 tag or not). */
    static boolean looksLikeMedia(byte[] b, int n) {
        if (n < 16) return false;
        for (int i = 0; i + 376 < n && i < 1000; i++) {
            if (b[i] == 0x47 && b[i + 188] == 0x47 && b[i + 376] == 0x47) return true;
        }
        String box = new String(b, 4, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
        if (box.equals("ftyp") || box.equals("styp") || box.equals("moof") || box.equals("sidx") || box.equals("moov")
                || box.equals("emsg") || box.equals("prft") || box.equals("free") || box.equals("mdat")) return true;
        if (b[0] == 'I' && b[1] == 'D' && b[2] == '3') return true;
        return (b[0] & 0xFF) == 0xFF && (b[1] & 0xE0) == 0xE0;
    }

    private static double speed(long[] got) {
        // Too small a sample says more about the time to connect than about the line.
        if (got[0] < 300_000 && got[1] < 1500) return 0;
        return got[0] * 8 / 1e6 / (Math.max(got[1], 1) / 1000.0);
    }

    private static final Pattern ATTR = Pattern.compile("([A-Z0-9-]+)=(\"[^\"]*\"|[^,]*)");

    private static Map<String, String> attrs(String line) {
        Map<String, String> m = new HashMap<>();
        Matcher x = ATTR.matcher(line.substring(line.indexOf(':') + 1));
        while (x.find()) {
            String v = x.group(2);
            if (v.startsWith("\"") && v.endsWith("\"") && v.length() >= 2) v = v.substring(1, v.length() - 1);
            m.put(x.group(1), v);
        }
        return m;
    }

    private static String join(String base, String rel) throws Exception {
        return new URL(new URL(base), rel.trim()).toString();
    }

    private static int num(String s) {
        try {
            return s == null ? 0 : (int) Double.parseDouble(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }

    private static void master(Stream s, String url, String body) throws Exception {
        String[] lines = body.replace("\r", "").split("\n");
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i].trim();
            if (l.startsWith("#EXT-X-MEDIA:")) {
                Map<String, String> a = attrs(l);
                if (!"AUDIO".equals(a.get("TYPE"))) continue;
                Rendition r = new Rendition();
                r.url = a.get("URI") == null ? null : join(url, a.get("URI"));
                r.lang = a.get("LANGUAGE");
                r.name = a.get("NAME");
                r.def = "YES".equals(a.get("DEFAULT"));
                s.audio.add(r);
            } else if (l.startsWith("#EXT-X-STREAM-INF:")) {
                Map<String, String> a = attrs(l);
                int j = i + 1;
                while (j < lines.length && (lines[j].trim().isEmpty() || lines[j].trim().startsWith("#"))) j++;
                if (j >= lines.length) break;
                Variant v = new Variant();
                v.url = join(url, lines[j]);
                v.bandwidth = num(a.get("BANDWIDTH"));
                String res = a.get("RESOLUTION");
                if (res != null && res.contains("x")) v.height = num(res.substring(res.indexOf('x') + 1));
                s.variants.add(v);
                i = j;
            }
        }
        Collections.sort(s.variants, (a, b) -> a.height != b.height ? b.height - a.height : b.bandwidth - a.bandwidth);
    }

    static Playlist playlist(String url, String body) throws Exception {
        Playlist p = new Playlist();
        String[] lines = body.replace("\r", "").split("\n");
        double dur = -1, at = 0;
        long off = -1, len = -1, seq = 0, next = 0;
        String keyUrl = null;
        byte[] iv = null;
        for (String raw : lines) {
            String l = raw.trim();
            if (l.isEmpty()) continue;
            if (l.startsWith("#EXTINF:")) {
                String v = l.substring(8);
                int c = v.indexOf(',');
                try {
                    dur = Double.parseDouble((c < 0 ? v : v.substring(0, c)).trim());
                } catch (Exception e) {
                    dur = 0;
                }
            } else if (l.startsWith("#EXT-X-BYTERANGE:")) {
                String v = l.substring(17).trim();
                int a = v.indexOf('@');
                len = Long.parseLong(a < 0 ? v : v.substring(0, a));
                off = a < 0 ? next : Long.parseLong(v.substring(a + 1));
                next = off + len;
            } else if (l.startsWith("#EXT-X-MAP:")) {
                Map<String, String> a = attrs(l);
                if (a.get("URI") != null) p.initUrl = join(url, a.get("URI"));
                String r = a.get("BYTERANGE");
                if (r != null) {
                    int x = r.indexOf('@');
                    p.initLen = Long.parseLong(x < 0 ? r : r.substring(0, x));
                    p.initOff = x < 0 ? 0 : Long.parseLong(r.substring(x + 1));
                }
            } else if (l.startsWith("#EXT-X-KEY:")) {
                Map<String, String> a = attrs(l);
                String m = a.get("METHOD");
                if (m == null || "NONE".equals(m)) {
                    keyUrl = null;
                    iv = null;
                } else if ("AES-128".equals(m) && a.get("URI") != null) {
                    keyUrl = join(url, a.get("URI"));
                    iv = hex(a.get("IV"));
                } else {
                    p.unreadable = true; // locked in a way only a licensed player can open
                }
            } else if (l.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                seq = num(l.substring(22));
            } else if (l.startsWith("#EXT-X-ENDLIST")) {
                p.ended = true;
            } else if (!l.startsWith("#") && dur >= 0) {
                Seg s = new Seg();
                s.url = join(url, l);
                s.start = at;
                s.dur = dur;
                s.off = off;
                s.len = len;
                s.keyUrl = keyUrl;
                s.iv = iv;
                s.seq = seq++;
                p.segs.add(s);
                at += dur;
                dur = -1;
                off = len = -1;
            }
        }
        p.durS = at;
        return p;
    }

    private static byte[] hex(String s) {
        if (s == null) return null;
        if (s.startsWith("0x") || s.startsWith("0X")) s = s.substring(2);
        if (s.length() != 32) return null;
        byte[] b = new byte[16];
        for (int i = 0; i < 16; i++) b[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return b;
    }

    // ---------------------------------------------------------------- fetching

    static HttpURLConnection open(String url, Map<String, String> headers, long off, long len) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8_000);
        c.setReadTimeout(12_000);
        c.setInstanceFollowRedirects(true);
        boolean ua = false;
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                String k = e.getKey();
                if (k == null || e.getValue() == null || k.equalsIgnoreCase("Range") || k.equalsIgnoreCase("Accept-Encoding")
                        || k.equalsIgnoreCase("Host") || k.equalsIgnoreCase("Content-Length")) continue;
                if (k.equalsIgnoreCase("User-Agent")) ua = true;
                c.setRequestProperty(k, e.getValue());
            }
        }
        if (!ua) c.setRequestProperty("User-Agent", Vb.UA);
        if (off >= 0 && len > 0) c.setRequestProperty("Range", "bytes=" + off + "-" + (off + len - 1));
        return c;
    }

    /** A playlist or other small text, as the page would get it. */
    static String text(String url, Map<String, String> headers) throws Exception {
        return new String(bytes(url, headers, -1, -1, 4_000_000), "UTF-8").replace("\uFEFF", "").trim();
    }

    static byte[] bytes(String url, Map<String, String> headers, long off, long len, int max) throws Exception {
        HttpURLConnection c = open(url, headers, off, len);
        try {
            int code = c.getResponseCode();
            if (code != 200 && code != 206) throw new Refused("the server answered " + code, false);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[32 * 1024];
            try (InputStream in = c.getInputStream()) {
                int r;
                while ((r = in.read(buf)) != -1) {
                    out.write(buf, 0, r);
                    if (out.size() > max) throw new Refused("more than " + max / 1_000_000 + " MB where a small file was expected", false);
                }
            }
            return out.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    /**
     * Read from {@code url} until {@code maxBytes} or {@code maxMs}: {bytes read, ms taken from
     * the first byte, the size the server gave (or -1), 1 if it was read to its end}.
     */
    private static long[] sample(String url, Map<String, String> headers, long off, long len, int maxBytes, int maxMs, byte[] head) throws Exception {
        HttpURLConnection c = open(url, headers, off, len);
        try {
            int code = c.getResponseCode();
            if (code != 200 && code != 206) throw new Refused("its pieces answer " + code, false);
            long size = -1;
            try {
                size = Long.parseLong(c.getHeaderField("Content-Length"));
            } catch (Exception ignored) {
            }
            long n = 0, t0 = System.currentTimeMillis();
            boolean end = false;
            byte[] buf = new byte[32 * 1024];
            try (InputStream in = c.getInputStream()) {
                while (n < maxBytes && System.currentTimeMillis() - t0 < maxMs) {
                    int r = in.read(buf);
                    if (r < 0) {
                        end = true;
                        break;
                    }
                    if (head != null && n < head.length) System.arraycopy(buf, 0, head, (int) n, (int) Math.min(r, head.length - n));
                    n += r;
                }
            }
            if (n == 0) throw new Refused("its pieces come empty", false);
            return new long[]{n, System.currentTimeMillis() - t0, size, end ? 1 : 0};
        } finally {
            c.disconnect();
        }
    }
}
