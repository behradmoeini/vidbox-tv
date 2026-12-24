package com.vidbox.tv;

import java.util.ArrayList;
import java.util.List;

/**
 * Does a subtitle file belong to the film that is playing, and by how much is it out? Answered
 * from the film's own sound, so nothing is taken on trust: not the file's name, not the server's
 * word that a track is "English", not a guess about which copy of the film this is.
 *
 * People talk while a subtitle is on screen and mostly do not while none is. In a film's sound
 * the talking sits in the middle (the same in the left and right channels, or in the centre
 * channel of surround sound) while music and noise are spread to the sides. So for every 20 ms
 * of sound {@link Sound} works out how much of the voice range is "in the middle", and
 * {@link #fit} slides a file's lines along that record: at the right shift the lines cover the
 * talking and the gaps cover the rest, far better than at any other shift. A file for another
 * cut, or for another film, has no shift that stands out, and is refused.
 *
 * Measured on real streams (2026-12-23). A film, eight minutes of sound: files that belong score
 * 9 to 11 on {@code z} and 2.5 to 3.9 on {@code ratio}, also when 58 s out or made for another
 * frame rate; another film's files stay under 4.5 and 1.25. An episode, five minutes in two
 * stretches: files that belong 7.7 to 9.9 and 2.4 to 3.2; a file of another film that had been
 * filed under the episode reached 5.8 and 1.95, at an odd shift and stretch. Hence the bars in
 * {@link Fit#good}: 7 and 2 for a file that needs little moving, 9 and 2.5 for one that needs a
 * big shift or a stretch, where a chance fit has thousands more places to turn up.
 *
 * Plain Java, no Android, so it can be run on a computer against recorded sound.
 */
final class VbSync {
    private VbSync() {}

    static final int HOP_MS = 20;
    /** How far a file may be out and still be found, and the steps the search takes. */
    static final int RANGE_MS = 180_000, STEP_MS = 50;
    /** Film speed against the 25 frames a second of European television, both ways. */
    static final double[] STRETCH = {1.0, 25.0 / 23.976, 23.976 / 25.0};
    /** What a fit has to reach to be believed: as it lies or nearly, and when it has to be moved far or stretched. */
    static final double MIN_Z = 7.0, MIN_RATIO = 2.0, FAR_Z = 9.0, FAR_RATIO = 2.5;
    static final int NEAR_MS = 30_000;

    /** A stretch of the film's sound, as "how much talking" every 20 ms. */
    static final class Window {
        /** Where in the film it starts. */
        long startMs;
        float[] f;
        /** Running sums of {@code f}, one longer. */
        double[] sum;
        /** False when the sound had one channel: talking cannot be told from music as well. */
        boolean stereo;

        long endMs() {
            return startMs + (long) f.length * HOP_MS;
        }
    }

    /** Turns decoded sound into a {@link Window}. Feed it 16-bit samples as they are decoded. */
    static final class Sound {
        private final int rate, channels, hop;
        private final long startMs;
        // Voice range, 300 to 3400 Hz: a high-pass and a low-pass for the middle and for the sides.
        private final Biquad midHp, midLp, sideHp, sideLp;
        private double midE, sideE;
        private int inHop;
        private float[] mid = new float[4096], side = new float[4096];
        private int n;
        private double sideTotal, midTotal;

        Sound(int rate, int channels, long startMs) {
            this.rate = rate;
            this.channels = Math.max(1, channels);
            this.startMs = startMs;
            hop = rate * HOP_MS / 1000;
            midHp = Biquad.highPass(rate, 300);
            midLp = Biquad.lowPass(rate, 3400);
            sideHp = Biquad.highPass(rate, 300);
            sideLp = Biquad.lowPass(rate, 3400);
        }

        /** {@code count} samples (not frames), interleaved by channel. */
        void add(short[] pcm, int count) {
            for (int i = 0; i + channels <= count; i += channels) {
                double m, s;
                if (channels == 1) {
                    m = pcm[i];
                    s = 0;
                } else if (channels == 2) {
                    m = (pcm[i] + pcm[i + 1]) * 0.5;
                    s = (pcm[i] - pcm[i + 1]) * 0.5;
                } else {
                    // Surround: front left, front right, centre, ... The centre carries the talking.
                    m = pcm[i + 2];
                    s = (pcm[i] + pcm[i + 1]) * 0.5;
                }
                m = midLp.step(midHp.step(m));
                midE += m * m;
                if (channels > 1) {
                    s = sideLp.step(sideHp.step(s));
                    sideE += s * s;
                }
                if (++inHop == hop) {
                    if (n == mid.length) {
                        mid = java.util.Arrays.copyOf(mid, n * 2);
                        side = java.util.Arrays.copyOf(side, n * 2);
                    }
                    mid[n] = (float) Math.log(midE / hop + 1);
                    side[n] = (float) Math.log(sideE / hop + 1);
                    midTotal += midE;
                    sideTotal += sideE;
                    n++;
                    midE = sideE = 0;
                    inHop = 0;
                }
            }
        }

        /** The record so far, or null if there is too little of it to be of use. */
        Window finish() {
            if (n < 30_000 / HOP_MS) return null;
            Window w = new Window();
            w.startMs = startMs;
            // Sound with the same thing in both channels is as good as one channel.
            w.stereo = channels > 1 && sideTotal > midTotal * 0.0001;
            float[] f = new float[n];
            for (int i = 0; i < n; i++) f[i] = w.stereo ? mid[i] - side[i] : mid[i];
            normalise(f);
            // Against the ten seconds around it: a loud scene must not count as one long speech.
            int half = 5_000 / HOP_MS;
            double[] run = new double[n + 1];
            for (int i = 0; i < n; i++) run[i + 1] = run[i] + f[i];
            float[] g = new float[n];
            for (int i = 0; i < n; i++) {
                int a = Math.max(0, i - half), b = Math.min(n, i + half);
                g[i] = (float) (f[i] - (run[b] - run[a]) / (b - a));
            }
            normalise(g);
            w.f = g;
            w.sum = new double[n + 1];
            for (int i = 0; i < n; i++) w.sum[i + 1] = w.sum[i] + g[i];
            return w;
        }

        private static void normalise(float[] f) {
            double m = 0, v = 0;
            for (float x : f) m += x;
            m /= f.length;
            for (float x : f) v += (x - m) * (x - m);
            double sd = Math.sqrt(v / f.length) + 1e-9;
            for (int i = 0; i < f.length; i++) f[i] = (float) ((f[i] - m) / sd);
        }
    }

    /** A second-order filter. */
    private static final class Biquad {
        private final double b0, b1, b2, a1, a2;
        private double x1, x2, y1, y2;

        private Biquad(double b0, double b1, double b2, double a0, double a1, double a2) {
            this.b0 = b0 / a0;
            this.b1 = b1 / a0;
            this.b2 = b2 / a0;
            this.a1 = a1 / a0;
            this.a2 = a2 / a0;
        }

        static Biquad lowPass(double rate, double hz) {
            double w = 2 * Math.PI * hz / rate, c = Math.cos(w), al = Math.sin(w) / Math.sqrt(2);
            return new Biquad((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + al, -2 * c, 1 - al);
        }

        static Biquad highPass(double rate, double hz) {
            double w = 2 * Math.PI * hz / rate, c = Math.cos(w), al = Math.sin(w) / Math.sqrt(2);
            return new Biquad((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + al, -2 * c, 1 - al);
        }

        double step(double x) {
            double y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
            x2 = x1;
            x1 = x;
            y2 = y1;
            y1 = y;
            return y;
        }
    }

    /** How a file sits against the film's sound. */
    static final class Fit {
        /** Time on the film = time in the file x {@code scale} + {@code shiftMs}. */
        int shiftMs;
        double scale = 1;
        /** How far the best shift stands above the others, and how many times the next best it is. */
        double z, ratio;
        /** Seconds of the file's lines that fell inside the sound that was heard. */
        double heardS;
        /** The windows, taken one by one, agree on the shift (a file for another cut does not). */
        boolean steady = true;

        boolean good() {
            boolean near = scale == 1 && Math.abs(shiftMs) <= NEAR_MS;
            return steady && z >= (near ? MIN_Z : FAR_Z) && ratio >= (near ? MIN_RATIO : FAR_RATIO);
        }

        /** Far above the bar: more sound would not change the answer. */
        boolean clear() {
            return good() && z >= MIN_Z + 1.5 && ratio >= MIN_RATIO + 0.2;
        }

        @Override
        public String toString() {
            return String.format(java.util.Locale.US, "%+.2f s%s z=%.1f ratio=%.2f%s over %.0f s of lines",
                    shiftMs / 1000.0, scale != 1 ? " stretched" : "", z, ratio, steady ? "" : " UNSTEADY", heardS);
        }
    }

    /**
     * The best way to lay lines {@code [start, end]} (ms, in file time) over the sound in
     * {@code windows}; null if too few of them fall inside it to tell. Whether it is to be
     * believed is {@link Fit#good}.
     */
    static Fit fit(List<Window> windows, int[] starts, int[] ends) {
        if (windows == null || windows.isEmpty() || starts.length < 20) return null;
        Fit best = null;
        for (double k : STRETCH) {
            Fit f = fit(windows, starts, ends, k);
            if (f != null && (best == null || f.z > best.z)) best = f;
        }
        if (best == null) return null;
        // Each window alone, near the answer: they must agree, or the file is for another cut.
        if (windows.size() > 1) {
            int lo = Integer.MAX_VALUE, hi = Integer.MIN_VALUE, told = 0;
            for (Window w : windows) {
                List<Window> one = new ArrayList<>();
                one.add(w);
                double[] c = curve(one, starts, ends, best.scale, best.shiftMs - 3000, best.shiftMs + 3000, null);
                if (c == null) continue;
                int at = 0;
                for (int i = 1; i < c.length; i++) if (c[i] > c[at]) at = i;
                int shift = best.shiftMs - 3000 + at * STEP_MS;
                lo = Math.min(lo, shift);
                hi = Math.max(hi, shift);
                told++;
            }
            if (told > 1 && hi - lo > 500) best.steady = false;
        }
        return best;
    }

    private static Fit fit(List<Window> windows, int[] starts, int[] ends, double k) {
        double[] heard = new double[1];
        double[] c = curve(windows, starts, ends, k, -RANGE_MS, RANGE_MS, heard);
        // Under 45 s of lines inside the sound is too little to tell anything from.
        if (c == null || heard[0] < 45) return null;
        int at = 0;
        for (int i = 1; i < c.length; i++) if (c[i] > c[at]) at = i;
        // The shifts more than two seconds from the best: what "no fit" looks like for this file.
        int guard = 2000 / STEP_MS, count = 0;
        double m = 0, v = 0, next = 0;
        for (int i = 0; i < c.length; i++) {
            if (Math.abs(i - at) <= guard || Double.isNaN(c[i])) continue;
            m += c[i];
            count++;
            if (c[i] > next) next = c[i];
        }
        if (count < 100) return null;
        m /= count;
        for (int i = 0; i < c.length; i++) {
            if (Math.abs(i - at) <= guard || Double.isNaN(c[i])) continue;
            v += (c[i] - m) * (c[i] - m);
        }
        Fit f = new Fit();
        f.scale = k;
        f.z = (c[at] - m) / (Math.sqrt(v / count) + 1e-9);
        f.ratio = c[at] / Math.max(next, 1e-9);
        f.heardS = heard[0];
        // Between the steps: the top of the curve through the best point and its neighbours.
        double fine = 0;
        if (at > 0 && at + 1 < c.length && !Double.isNaN(c[at - 1]) && !Double.isNaN(c[at + 1])) {
            double d = c[at - 1] - 2 * c[at] + c[at + 1];
            if (d < 0) fine = 0.5 * (c[at - 1] - c[at + 1]) / d;
        }
        f.shiftMs = (int) Math.round(-RANGE_MS + (at + fine) * STEP_MS);
        return f;
    }

    /**
     * For every shift from {@code fromMs} to {@code toMs}: the talking under the lines less the
     * talking between them. NaN where under 30 s of lines fall inside the sound; null if that is
     * so for every shift.
     */
    private static double[] curve(List<Window> windows, int[] starts, int[] ends, double k, int fromMs, int toMs, double[] heard) {
        int steps = (toMs - fromMs) / STEP_MS + 1;
        double[] in = new double[steps];
        long[] inN = new long[steps];
        double total = 0;
        long totalN = 0;
        for (Window w : windows) {
            total += w.sum[w.f.length];
            totalN += w.f.length;
            long ws = w.startMs, we = w.endMs();
            for (int j = 0; j < starts.length; j++) {
                long s = (long) (starts[j] * k), e = Math.min((long) (ends[j] * k), s + 6000);
                // The shifts that bring this line into this window at all.
                int a = (int) Math.max(0, Math.ceil((ws - e - fromMs) / (double) STEP_MS));
                int b = (int) Math.min(steps - 1, Math.floor((we - s - fromMs) / (double) STEP_MS));
                for (int i = a; i <= b; i++) {
                    long o = fromMs + (long) i * STEP_MS;
                    int x = (int) Math.max(0, Math.min(w.f.length, (s + o - ws) / HOP_MS));
                    int y = (int) Math.max(0, Math.min(w.f.length, (e + o - ws) / HOP_MS));
                    if (y > x) {
                        in[i] += w.sum[y] - w.sum[x];
                        inN[i] += y - x;
                    }
                }
            }
        }
        boolean any = false;
        double most = 0;
        for (int i = 0; i < steps; i++) {
            if (inN[i] < 30_000 / HOP_MS || inN[i] >= totalN) {
                in[i] = Double.NaN;
                continue;
            }
            most = Math.max(most, inN[i] * HOP_MS / 1000.0);
            in[i] = in[i] / inN[i] - (total - in[i]) / (totalN - inN[i]);
            any = true;
        }
        if (heard != null) heard[0] = most;
        return any ? in : null;
    }

    /** {@link #fit} for a list of lines. */
    static Fit fit(List<Window> windows, List<VbSubs.Cue> cues) {
        if (cues == null) return null;
        int[] s = new int[cues.size()], e = new int[cues.size()];
        for (int i = 0; i < s.length; i++) {
            s[i] = cues.get(i).start;
            e[i] = cues.get(i).end;
        }
        return fit(windows, s, e);
    }
}
