package com.vidbox.tv;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * A few minutes of a stream's sound, fetched apart from the playing film and turned into the
 * record {@link VbSync} times subtitles by. The pieces come from the stream's lightest rendition
 * (the sound is the same in all of them), are put together in a file in the cache folder, and
 * are decoded by the device's own decoder.
 */
final class VbAudio {
    private static final String TAG = "Vidbox";
    private static final ExecutorService POOL = Executors.newFixedThreadPool(3);

    private VbAudio() {}

    /** Asked between pieces of work. */
    interface Pace {
        /** The work is no longer wanted. */
        boolean stop();

        /** Returns when the film has enough ahead of it that fetching sound will not hold it up. */
        void breathe();
    }

    /** The sound of the stream from {@code fromS} to {@code toS} seconds, or null if it cannot be had. */
    static VbSync.Window window(VbHls.Stream s, double fromS, double toS, Pace pace) {
        File f = null;
        try {
            if (!s.hls) return fromFile(s, fromS, toS, pace);
            VbHls.Playlist p = s.soundList();
            if (p.unreadable) return null;
            List<VbHls.Seg> segs = new ArrayList<>();
            for (VbHls.Seg g : p.segs) if (g.start + g.dur > fromS && g.start < toS) segs.add(g);
            if (segs.isEmpty()) return null;
            f = File.createTempFile("vbsound", ".bin", Vb.cacheFile(".").getCanonicalFile());
            long bytes = 0, t0 = System.currentTimeMillis();
            try (OutputStream out = new FileOutputStream(f)) {
                if (p.initUrl != null) out.write(VbHls.bytes(p.initUrl, s.headers, p.initOff, p.initLen, 4_000_000));
                // Three at a time, written in order.
                for (int i = 0; i < segs.size(); i += 3) {
                    if (pace.stop()) return null;
                    pace.breathe();
                    List<Future<byte[]>> batch = new ArrayList<>();
                    for (int j = i; j < Math.min(i + 3, segs.size()); j++) {
                        final VbHls.Seg g = segs.get(j);
                        batch.add(POOL.submit(() -> piece(s, g)));
                    }
                    for (Future<byte[]> b : batch) {
                        byte[] d = b.get();
                        out.write(d);
                        bytes += d.length;
                    }
                }
            }
            long t1 = System.currentTimeMillis();
            VbSync.Window w = decode(f.getPath(), null, (long) (segs.get(0).start * 1000), -1, -1, pace);
            Log.i(TAG, String.format(java.util.Locale.US, "sound: %.0f-%.0f s, %d pieces, %.1f MB in %d ms, decoded in %d ms%s",
                    fromS, toS, segs.size(), bytes / 1e6, t1 - t0, System.currentTimeMillis() - t1,
                    w == null ? ", unusable" : w.stereo ? "" : ", one channel"));
            return w;
        } catch (Throwable e) {
            Log.i(TAG, "sound: " + e);
            return null;
        } finally {
            if (f != null) f.delete();
        }
    }

    private static byte[] piece(VbHls.Stream s, VbHls.Seg g) throws Exception {
        byte[] d = VbHls.bytes(g.url, s.headers, g.off, g.len, 60_000_000);
        if (g.keyUrl == null) return d;
        byte[] key = VbHls.bytes(g.keyUrl, s.headers, -1, -1, 1024);
        byte[] iv = g.iv;
        if (iv == null) {
            iv = new byte[16];
            for (int i = 0; i < 8; i++) iv[15 - i] = (byte) (g.seq >>> (8 * i));
        }
        javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(javax.crypto.Cipher.DECRYPT_MODE, new javax.crypto.spec.SecretKeySpec(key, "AES"), new javax.crypto.spec.IvParameterSpec(iv));
        return c.doFinal(d);
    }

    /** A stream that is one file: the device reads the part asked for straight from its address. */
    private static VbSync.Window fromFile(VbHls.Stream s, double fromS, double toS, Pace pace) throws Exception {
        long t0 = System.currentTimeMillis();
        VbSync.Window w = decode(s.url, s.headers, -1, (long) (fromS * 1e6), (long) (toS * 1e6), pace);
        Log.i(TAG, "sound: " + (long) fromS + "-" + (long) toS + " s of a file in " + (System.currentTimeMillis() - t0) + " ms"
                + (w == null ? ", unusable" : ""));
        return w;
    }

    /**
     * Decode the sound of {@code source} (a path, or an address with {@code headers}).
     * {@code startMs}: where in the film it starts, or -1 to take that from the first sample read
     * after seeking to {@code fromUs}; decoding stops at {@code toUs} if that is not negative.
     */
    private static VbSync.Window decode(String source, java.util.Map<String, String> headers, long startMs, long fromUs, long toUs, Pace pace) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec codec = null;
        try {
            if (headers != null) ex.setDataSource(source, headers);
            else ex.setDataSource(source);
            int track = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat m = ex.getTrackFormat(i);
                String mime = m.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    track = i;
                    fmt = m;
                    break;
                }
            }
            if (track < 0) return null;
            ex.selectTrack(track);
            if (fromUs >= 0) ex.seekTo(fromUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC);
            codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
            codec.configure(fmt, null, null, 0);
            codec.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            VbSync.Sound sound = null;
            int rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE), channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
            boolean floats = false, inDone = false;
            short[] buf = new short[16384];
            int idle = 0, loops = 0;
            while (true) {
                if ((++loops & 255) == 0 && pace.stop()) return null;
                if (!inDone) {
                    int in = codec.dequeueInputBuffer(5_000);
                    if (in >= 0) {
                        ByteBuffer b = codec.getInputBuffer(in);
                        int n = b == null ? -1 : ex.readSampleData(b, 0);
                        long t = ex.getSampleTime();
                        if (n < 0 || (toUs >= 0 && t > toUs)) {
                            codec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            if (startMs < 0) startMs = t / 1000;
                            codec.queueInputBuffer(in, 0, n, t, 0);
                            ex.advance();
                        }
                    }
                }
                int out = codec.dequeueOutputBuffer(info, 5_000);
                if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = codec.getOutputFormat();
                    rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    floats = of.containsKey("pcm-encoding") && of.getInteger("pcm-encoding") == 4;
                } else if (out >= 0) {
                    idle = 0;
                    ByteBuffer b = codec.getOutputBuffer(out);
                    if (b != null && info.size > 0) {
                        if (sound == null) sound = new VbSync.Sound(rate, channels, Math.max(startMs, 0));
                        b.position(info.offset).limit(info.offset + info.size);
                        b.order(ByteOrder.nativeOrder());
                        final int whole = buf.length / Math.max(channels, 1) * Math.max(channels, 1); // whole frames only
                        if (floats) {
                            java.nio.FloatBuffer fb = b.asFloatBuffer();
                            while (fb.hasRemaining()) {
                                int n = Math.min(whole, fb.remaining());
                                for (int i = 0; i < n; i++) buf[i] = (short) Math.max(-32768, Math.min(32767, fb.get() * 32767f));
                                sound.add(buf, n);
                            }
                        } else {
                            java.nio.ShortBuffer sb = b.asShortBuffer();
                            while (sb.hasRemaining()) {
                                int n = Math.min(whole, sb.remaining());
                                sb.get(buf, 0, n);
                                sound.add(buf, n);
                            }
                        }
                    }
                    codec.releaseOutputBuffer(out, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                } else if (inDone && ++idle > 400) {
                    break; // the decoder never said it was finished
                }
            }
            return sound == null ? null : sound.finish();
        } finally {
            try {
                if (codec != null) {
                    codec.stop();
                    codec.release();
                }
            } catch (Exception ignored) {
            }
            ex.release();
        }
    }
}
