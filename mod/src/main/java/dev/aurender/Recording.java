package dev.aurender;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.UUID;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;

/** A recording loaded fully into memory for offline playback. */
final class Recording {
    static final class Pkt {
        long t;
        int tick;
        int id;
        byte[] data;
    }

    String playerName;
    UUID playerId;
    /** The F5 view, final FOV and FPS counter as they changed live. */
    final LookTrack look = new LookTrack();
    /** What was held and what the crosshair was on, as it changed live and after every tick. */
    final InputTrack inputs = new InputTrack();
    /** The open screen and the mouse over it (live look 3). */
    final ScreenTrack screens = new ScreenTrack();
    /** The game's settings, window size and GUI scale, as the file starts and as they changed. */
    final SettingsTrack settings = new SettingsTrack();
    /** Client ticks completed when the world first existed; replay world ticks start counting here. */
    int joinTick;
    long seed;
    /** Wall-clock time (epoch ms) of the first frame. */
    long clockMs = -1;
    /** Every particle class in the recording, and those that hold a reference that cannot be recorded. */
    final java.util.HashSet<String> classSeen = new java.util.HashSet<String>();
    final java.util.HashSet<String> nonInjectable = new java.util.HashSet<String>();
    /** Particle bucket keys ("tick|class") by tick, to find the unclaimed ones once a tick is safely past. */
    final java.util.TreeMap<Integer, java.util.HashSet<String>> keysByTick =
            new java.util.TreeMap<Integer, java.util.HashSet<String>>();
    /** Emitter calls by tick: {entityId, particleTypeId, consumed}. */
    final java.util.HashMap<Integer, java.util.List<int[]>> emitters = new java.util.HashMap<Integer, java.util.List<int[]>>();
    /** Recorded particles by tick, class and quantised position; several can share a key. */
    final java.util.HashMap<String, java.util.ArrayList<ParticleState.Rec>> particles =
            new java.util.HashMap<String, java.util.ArrayList<ParticleState.Rec>>();

    /** An event another mod put in the recording (AurenderApi), at recording time {@code t}. */
    static final class Custom {
        final long t;
        final String channel;
        final byte[] data;

        Custom(long t, String channel, byte[] data) {
            this.t = t;
            this.channel = channel;
            this.data = data;
        }
    }

    /** Events from other mods, oldest first. */
    final List<Custom> customs = new ArrayList<Custom>();

    final List<Pkt> packets = new ArrayList<Pkt>();
    final TreeMap<Integer, PlayerState> ticks = new TreeMap<Integer, PlayerState>();
    /** Wall-clock time at which each client tick started in the live game. */
    final java.util.HashMap<Integer, Long> tickStart = new java.util.HashMap<Integer, Long>();

    long[] frameT = new long[0];
    long[] frameStart = new long[0];
    /** Instant at which the live loop had applied everything for this frame: first tick start, else frame start. */
    long[] frameApplied = new long[0];
    double[] frameG = new double[0];
    float[] frameYaw = new float[0];
    float[] framePitch = new float[0];
    float[] frameVignette = new float[0];
    double[] frameProbe = new double[0];
    int frameCount;

    /**
     * False only when the file starts with another tag than Aurender's (an old SubFrame file, say). A file that
     * cannot be read at all counts as Aurender's, so it stays listed and can still be deleted.
     */
    static boolean isAurender(File f) {
        try (DataInputStream in = new DataInputStream(new GZIPInputStream(new FileInputStream(f)))) {
            return in.readInt() == Recorder.MAGIC;
        } catch (IOException unreadable) {
            return true;
        }
    }

    static Recording load(File f) throws IOException {
        Recording r = new Recording();
        DataInputStream in = new DataInputStream(new BufferedInputStream(
                new GZIPInputStream(new FileInputStream(f), 1 << 16), 1 << 16));
        try {
            if (in.readInt() != Recorder.MAGIC) {
                throw new IOException("Not an Aurender recording: " + f);
            }
            int version = in.readInt();
            if (version != Recorder.VERSION) {
                throw new IOException("Recording version " + version + " is from an older Aurender and no longer plays (this one reads "
                        + Recorder.VERSION + ")");
            }
            r.playerName = in.readUTF();
            String uuid = in.readUTF();
            r.playerId = uuid.isEmpty() ? null : UUID.fromString(uuid);
            r.settings.start(SettingsTrack.read(in));
            r.seed = in.readLong();
            r.clockMs = in.readLong();
            r.readRecords(in);
        } finally {
            in.close();
        }
        java.util.Collections.sort(r.customs, new java.util.Comparator<Custom>() {
            public int compare(Custom a, Custom b) {
                return a.t < b.t ? -1 : a.t > b.t ? 1 : 0;
            }
        });
        r.computeApplied();
        r.keepPristine();
        r.look.finish();
        r.inputs.finish();
        r.screens.finish();
        r.settings.finish();
        if (r.frameCount < 2) {
            throw new IOException("Recording has no rendered frames");
        }
        return r;
    }

    private void readRecords(DataInputStream in) throws IOException {
        try {
            while (true) {
                int len = in.readInt();
                byte[] rec = new byte[len];
                in.readFully(rec);
                DataInputStream d = new DataInputStream(new java.io.ByteArrayInputStream(rec));
                switch (d.readByte()) {
                    case Recorder.REC_PACKET: {
                        Pkt p = new Pkt();
                        p.t = d.readLong();
                        p.tick = d.readInt();
                        p.id = d.readInt();
                        p.data = new byte[d.readInt()];
                        d.readFully(p.data);
                        packets.add(p);
                        break;
                    }
                    case Recorder.REC_TICK: {
                        int n = d.readInt();
                        ticks.put(n, PlayerState.read(d));
                        break;
                    }
                    case Recorder.REC_FRAME: {
                        addFrame(d.readLong(), d.readDouble(), d.readFloat(), d.readFloat(), d.readFloat());
                        frameStart[frameCount - 1] = d.readLong();
                        for (int i = 0; i < Probe.SIZE; i++) {
                            frameProbe[(frameCount - 1) * Probe.SIZE + i] = d.readDouble();
                        }
                        break;
                    }
                    case Recorder.REC_TICKSTART: {
                        int n = d.readInt();
                        tickStart.put(n, d.readLong());
                        break;
                    }
                    case Recorder.REC_PARTICLE: {
                        int tk = d.readInt();
                        String cls = d.readUTF();
                        String key = tk + "|" + cls;
                        int qx = d.readInt(), qy = d.readInt(), qz = d.readInt();
                        long pseed = d.readLong();
                        java.util.ArrayList<ParticleState.Rec> q = particles.get(key);
                        if (q == null) {
                            q = new java.util.ArrayList<ParticleState.Rec>();
                            particles.put(key, q);
                        }
                        ParticleState.Rec pr = ParticleState.read(d, pseed);
                        pr.cls = cls;
                        pr.tick = tk;
                        classSeen.add(cls);
                        if (!pr.injectable) {
                            nonInjectable.add(cls);
                        }
                        java.util.HashSet<String> ks = keysByTick.get(tk);
                        if (ks == null) {
                            ks = new java.util.HashSet<String>();
                            keysByTick.put(tk, ks);
                        }
                        ks.add(key);
                        pr.x = qx / 1024.0;
                        pr.y = qy / 1024.0;
                        pr.z = qz / 1024.0;
                        q.add(pr);
                        break;
                    }
                    case Recorder.REC_EMITTER: {
                        int tk = d.readInt();
                        java.util.List<int[]> l = emitters.get(tk);
                        if (l == null) {
                            l = new java.util.ArrayList<int[]>();
                            emitters.put(tk, l);
                        }
                        l.add(new int[]{d.readInt(), d.readInt(), 0});
                        break;
                    }
                    case Recorder.REC_LOOK: {
                        long t = d.readLong();
                        look.add(t, new LookTrack.Look(d.readByte(), d.readFloat(), d.readFloat(), d.readInt()));
                        break;
                    }
                    case Recorder.REC_INPUT:
                        inputs.add(InputTrack.Sample.read(d));
                        break;
                    case Recorder.REC_SCREEN:
                        screens.add(ScreenTrack.Sample.read(d));
                        break;
                    case Recorder.REC_MOUSE:
                        screens.addMouse(d.readLong(), d.readInt(), d.readInt());
                        break;
                    case Recorder.REC_SETTINGS: {
                        long t = d.readLong();
                        settings.add(t, SettingsTrack.read(d));
                        break;
                    }
                    case Recorder.REC_CUSTOM: {
                        long t = d.readLong();
                        String channel = d.readUTF();
                        byte[] data = new byte[d.readInt()];
                        d.readFully(data);
                        customs.add(new Custom(t, channel, data));
                        break;
                    }
                    case Recorder.REC_JOIN:
                        joinTick = d.readInt();
                        break;
                    default:
                        break;
                }
            }
        } catch (EOFException end) {
            // normal end of stream
        } catch (ZipException truncated) {
            AurenderMod.LOG.warn("Recording ends abruptly: " + truncated.getMessage());
        }
    }

    private void addFrame(long t, double g, float yaw, float pitch, float vignette) {
        if (frameCount == frameT.length) {
            int n = Math.max(1024, frameCount * 2);
            frameT = java.util.Arrays.copyOf(frameT, n);
            frameG = java.util.Arrays.copyOf(frameG, n);
            frameYaw = java.util.Arrays.copyOf(frameYaw, n);
            framePitch = java.util.Arrays.copyOf(framePitch, n);
            frameVignette = java.util.Arrays.copyOf(frameVignette, n);
            frameStart = java.util.Arrays.copyOf(frameStart, n);
            frameProbe = java.util.Arrays.copyOf(frameProbe, n * Probe.SIZE);
        }
        frameVignette[frameCount] = vignette;
        frameT[frameCount] = t;
        frameG[frameCount] = g;
        frameYaw[frameCount] = yaw;
        framePitch[frameCount] = pitch;
        frameCount++;
    }

    /**
     * The live loop applies queued packets at the start of an iteration, then runs ticks, then renders. So the
     * moment a frame's world state was settled is the start of its first tick, or its render start if no tick ran.
     */
    private void computeApplied() {
        frameApplied = new long[frameCount];
        for (int k = 0; k < frameCount; k++) {
            long applied = frameStart[k];
            if (k > 0) {
                int firstTick = (int) Math.floor(frameG[k - 1]) + 1;
                if (Math.floor(frameG[k]) >= firstTick) {
                    long s = tickStartTime(firstTick);
                    if (s >= 0 && s < applied) {
                        applied = s;
                    }
                }
            }
            if (k > 0 && applied < frameApplied[k - 1]) {
                applied = frameApplied[k - 1];
            }
            frameApplied[k] = applied;
        }
    }

    /** Events of {@code channel} that started at most {@code windowNs} before recording time {@code t}, newest first. */
    void customAt(String channel, long t, long windowNs, java.util.function.BiConsumer<Long, byte[]> visitor) {
        int lo = 0, hi = customs.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (customs.get(mid).t <= t) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        for (int i = lo - 1; i >= 0; i--) {
            Custom c = customs.get(i);
            if (t - c.t > windowNs) {
                break;
            }
            if (c.channel.equals(channel)) {
                visitor.accept(t - c.t, c.data);
            }
        }
    }

    long startTime() {
        return frameT[0];
    }

    long endTime() {
        return frameT[frameCount - 1];
    }

    /** Index i such that frameT[i] <= t < frameT[i+1], clamped. */
    private int segment(long t) {
        int lo = 0, hi = frameCount - 2;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (frameT[mid] <= t) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return lo;
    }

    private double frac(int i, long t) {
        double span = frameT[i + 1] - frameT[i];
        if (span <= 0) {
            return 0;
        }
        return Math.max(0, Math.min(1, (t - frameT[i]) / span));
    }

    /** Continuous game time (ticks completed + partial tick) at wall-clock time t, on the smoothed clock (smoothGameTime). */
    double gameTimeAt(long t) {
        if (smoothFrames != frameCount) {
            smoothG = smoothGameTime(frameT, frameG, frameCount, CLOCK_WINDOW_NS);
            smoothFrames = frameCount;
        }
        int i = segment(t);
        double f = frac(i, t);
        return smoothG[i] + (smoothG[i + 1] - smoothG[i]) * f;
    }

    /** How far either side the game's clock is smoothed over. */
    static final long CLOCK_WINDOW_NS = 20_000_000L;

    private double[] smoothG;
    private int smoothFrames = -1;

    /**
     * The game's clock without its steps. The live timer moves on about once a millisecond and frames are recorded
     * unevenly, so the recorded game time holds still, then jumps (a clump every ~2 ms). Everything between two ticks
     * (a swing, other players, the hand's sway) moved in those clumps, and a blended frame showed it as a few sharp
     * copies whatever the subframes. The real clock runs straight (20 ticks a second), so each frame's game time is
     * read from a straight line fitted through the recorded ones within {@code windowNs} either side: the steps go,
     * a real change of pace (the game falling behind after a stall) stays, a window away. Never runs backwards. The
     * given array is left as it is.
     */
    static double[] smoothGameTime(long[] t, double[] g, int n, long windowNs) {
        double[] out = new double[n];
        if (n == 0) {
            return out;
        }
        long t0 = t[0];
        double g0 = g[0];
        // running sums over the window [lo, hi) in seconds and ticks from the first frame (small numbers, exact enough)
        double st = 0, sg = 0, stt = 0, stg = 0;
        int lo = 0, hi = 0;
        for (int i = 0; i < n; i++) {
            while (hi < n && t[hi] - t[i] <= windowNs) {
                double x = (t[hi] - t0) / 1e9, y = g[hi] - g0;
                st += x; sg += y; stt += x * x; stg += x * y;
                hi++;
            }
            while (t[i] - t[lo] > windowNs) {
                double x = (t[lo] - t0) / 1e9, y = g[lo] - g0;
                st -= x; sg -= y; stt -= x * x; stg -= x * y;
                lo++;
            }
            int k = hi - lo;
            double x = (t[i] - t0) / 1e9;
            double var = k * stt - st * st;
            double v;
            if (k < 3 || var <= 1e-18) {
                v = g[i];
            } else {
                double slope = (k * stg - st * sg) / var;
                v = g0 + sg / k + slope * (x - st / k);
            }
            out[i] = i > 0 ? Math.max(out[i - 1], v) : v;
        }
        return out;
    }

    /**
     * Packets the live game had processed when it drew the frame at time t. The live loop processes
     * packets at the start of an iteration, i.e. roughly when the previous frame ended, so the cutoff
     * is the last recorded frame strictly before t.
     */
    long packetCutoff(long t) {
        int lo = 0, hi = frameCount - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (frameApplied[mid] <= t) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return frameApplied[lo];
    }

    /** Vignette brightness going into the live frame drawn at t: the value the previous frame ended with. */
    float vignetteAt(long t) {
        return frameVignette[segment(t - 1)];
    }

    /** Packets processed before tick n ran: those that arrived before it started. -1 if unknown. */
    long tickStartTime(int n) {
        Long t = tickStart.get(n);
        return t == null ? -1 : t;
    }

    /** The recorded particles as loaded: a playthrough claims (removes) them, a fresh start puts them all back. */
    private final java.util.HashMap<String, java.util.ArrayList<ParticleState.Rec>> particlesLoaded =
            new java.util.HashMap<String, java.util.ArrayList<ParticleState.Rec>>();
    private final java.util.TreeMap<Integer, java.util.HashSet<String>> keysLoaded = new java.util.TreeMap<Integer, java.util.HashSet<String>>();

    private void keepPristine() {
        for (java.util.Map.Entry<String, java.util.ArrayList<ParticleState.Rec>> e : particles.entrySet()) {
            particlesLoaded.put(e.getKey(), new java.util.ArrayList<ParticleState.Rec>(e.getValue()));
        }
        for (java.util.Map.Entry<Integer, java.util.HashSet<String>> e : keysByTick.entrySet()) {
            keysLoaded.put(e.getKey(), new java.util.HashSet<String>(e.getValue()));
        }
    }

    /**
     * A fresh start of the replay (the first one, a restart, a jump back, a render after watching): every recorded
     * particle and particle burst is there to be claimed again. Without this a second playthrough had none of them, so
     * the sparks of the player's own hits were missing from renders made after watching.
     */
    void resetClaims() {
        particles.clear();
        for (java.util.Map.Entry<String, java.util.ArrayList<ParticleState.Rec>> e : particlesLoaded.entrySet()) {
            particles.put(e.getKey(), new java.util.ArrayList<ParticleState.Rec>(e.getValue()));
        }
        keysByTick.clear();
        for (java.util.Map.Entry<Integer, java.util.HashSet<String>> e : keysLoaded.entrySet()) {
            keysByTick.put(e.getKey(), new java.util.HashSet<String>(e.getValue()));
        }
        for (java.util.List<int[]> l : emitters.values()) {
            for (int[] e : l) {
                e[2] = 0;
            }
        }
    }

    /** Removes and returns the recorded particles up to this tick that no replayed spawn claimed. */
    java.util.List<ParticleState.Rec> dueParticles(int upToTick) {
        java.util.List<ParticleState.Rec> out = new java.util.ArrayList<ParticleState.Rec>();
        java.util.Iterator<java.util.Map.Entry<Integer, java.util.HashSet<String>>> it =
                keysByTick.headMap(upToTick, true).entrySet().iterator();
        while (it.hasNext()) {
            java.util.Map.Entry<Integer, java.util.HashSet<String>> e = it.next();
            for (String key : e.getValue()) {
                java.util.ArrayList<ParticleState.Rec> q = particles.remove(key);
                if (q != null) {
                    out.addAll(q);
                }
            }
            it.remove();
        }
        return out;
    }

    /** The next recorded particle for this key, or null. */
    ParticleState.Rec takeParticle(int tick, String cls, double x, double y, double z, double maxDist) {
        java.util.ArrayList<ParticleState.Rec> q = particles.get(tick + "|" + cls);
        if (q == null) {
            return null;
        }
        int best = -1;
        double bestD = maxDist * maxDist;
        for (int i = 0; i < q.size(); i++) {
            ParticleState.Rec r = q.get(i);
            double d = (r.x - x) * (r.x - x) + (r.y - y) * (r.y - y) + (r.z - z) * (r.z - z);
            if (d <= bestD) {
                bestD = d;
                best = i;
            }
        }
        return best < 0 ? null : q.remove(best);
    }

    /** The index of the frame recorded at exactly this time, or -1. */
    int frameIndexOf(long t) {
        int i = java.util.Arrays.binarySearch(frameT, 0, frameCount, t);
        return i >= 0 ? i : -1;
    }

    /** No mouse report for longer than this: the camera was still, and stays still in between. */
    static final long TURN_GAP_NS = 10_000_000L;

    /** The camera angles per recorded frame, gliding between mouse reports (smoothTurns); made at the first use. */
    private float[] turnYaw, turnPitch;
    private int turnFrames = -1;

    float yawAt(long t) {
        smoothed();
        int i = segment(t);
        return (float) (turnYaw[i] + (turnYaw[i + 1] - turnYaw[i]) * frac(i, t));
    }

    float pitchAt(long t) {
        smoothed();
        int i = segment(t);
        return (float) (turnPitch[i] + (turnPitch[i + 1] - turnPitch[i]) * frac(i, t));
    }

    private void smoothed() {
        if (turnFrames != frameCount) {
            float[][] s = smoothTurns(frameT, frameYaw, framePitch, frameCount, TURN_GAP_NS);
            turnYaw = s[0];
            turnPitch = s[1];
            turnFrames = frameCount;
        }
    }

    /** Mouse reports either side whose moments are evened out together (smoothTurns). */
    static final int REPORT_WINDOW = 8;

    /**
     * The camera between mouse reports. The game records far more frames (~2,900 a second) than the mouse sends reports
     * (~1,000), so the recorded angle holds still for a few frames, then jumps: a staircase, which a blended frame showed
     * as a fixed number of sharp copies whatever the subframes. And the game notices each report at an uneven moment
     * (0.2 to 1.7 ms apart for a mouse that sends one every ms), so even gliding from report to report the camera
     * turned in bursts, 5-10x faster then slower, which showed as soft steps.
     * <p>
     * So each report (a frame where the yaw or the pitch changed) keeps its angle, its moment is evened out (a straight
     * line through the moments of the REPORT_WINDOW reports either side, by report number: the mouse sends at a steady
     * rate), and the camera glides from report to report. Reports further apart than {@code maxGapNs} mean the camera
     * stood still: it stays still until just before the next one. Returns {yaw, pitch} per frame; the given arrays are
     * left as they are.
     */
    static float[][] smoothTurns(long[] t, float[] yaw, float[] pitch, int n, long maxGapNs) {
        float[] y = java.util.Arrays.copyOf(yaw, n), p = java.util.Arrays.copyOf(pitch, n);
        if (n < 2) {
            return new float[][]{y, p};
        }
        // the reports: the first frame, then every frame where the angle changed
        int[] rep = new int[n];
        int m = 0;
        rep[m++] = 0;
        for (int i = 1; i < n; i++) {
            if (yaw[i] != yaw[i - 1] || pitch[i] != pitch[i - 1]) {
                rep[m++] = i;
            }
        }
        // runs of reports without a still stretch between them; within a run, the moments evened out
        double[] when = new double[m];
        int runStart = 0;
        for (int r = 1; r <= m; r++) {
            if (r < m && t[rep[r]] - t[rep[r - 1]] <= maxGapNs) {
                continue;
            }
            evenOut(t, rep, runStart, r, when);
            runStart = r;
        }
        // each frame: between two reports of a run, on the line between them; in a still stretch, held, gliding to the
        // next report only over the last stretch before it (at most a report's time)
        int r = 0;
        for (int i = 0; i < n; i++) {
            while (r + 1 < m && when[r + 1] <= t[i]) {
                r++;
            }
            if (r + 1 >= m || t[i] < when[r]) {
                y[i] = yaw[rep[r]];
                p[i] = pitch[rep[r]];
                continue;
            }
            double from = when[r], to = when[r + 1];
            if (t[rep[r + 1]] - t[rep[r]] > maxGapNs) {
                from = Math.max(from, to - 1_000_000L);
            }
            double f = to > from ? Math.max(0, Math.min(1, (t[i] - from) / (to - from))) : 1;
            y[i] = (float) (yaw[rep[r]] + (yaw[rep[r + 1]] - yaw[rep[r]]) * f);
            p[i] = (float) (pitch[rep[r]] + (pitch[rep[r + 1]] - pitch[rep[r]]) * f);
        }
        return new float[][]{y, p};
    }

    /** The moments of reports [a, b) evened out: a straight line by report number through those within REPORT_WINDOW. */
    private static void evenOut(long[] t, int[] rep, int a, int b, double[] when) {
        long base = t[rep[a]];
        for (int r = a; r < b; r++) {
            int lo = Math.max(a, r - REPORT_WINDOW), hi = Math.min(b - 1, r + REPORT_WINDOW);
            int k = hi - lo + 1;
            double v = t[rep[r]];
            if (k >= 3) {
                double sx = 0, sy = 0, sxx = 0, sxy = 0;
                for (int q = lo; q <= hi; q++) {
                    double x = q - r, w = t[rep[q]] - base;
                    sx += x; sy += w; sxx += x * x; sxy += x * w;
                }
                double var = k * sxx - sx * sx;
                if (var > 0) {
                    v = base + (sy - (k * sxy - sx * sy) / var * sx) / k; // the line at x = 0 (report r)
                }
            }
            when[r] = r > a ? Math.max(v, when[r - 1] + 1) : v;
        }
    }

    PlayerState stateAt(int tick) {
        java.util.Map.Entry<Integer, PlayerState> e = ticks.floorEntry(tick);
        return e == null ? null : e.getValue();
    }
}
