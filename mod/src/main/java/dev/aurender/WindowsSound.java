package dev.aurender;

import net.fabricmc.loader.api.FabricLoader;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link SoundCapture} on Windows, through {@code aurender-audio.exe} (native/aurender-audio.cpp, bundled in the jar
 * and unpacked to aurender/bin on first use). The helper uses Windows' process loopback, as OBS's Application Audio
 * Capture does, so track 0 (Minecraft) is this game's own sound and nothing else: no other program, no desktop sound.
 * Other programs named in the {@code soundPrograms} setting go on track 1, the mic (when {@code recordMic}) on track 2;
 * track 3 stays silent. The helper writes one continuous stream, eight channels of 48 kHz s16 at real-time pace
 * (silence where nothing plays), the same shape pw-record gives {@link PipeWireSound}, so everything after the read
 * (clock, segments, cuts, sound files, render mixing) is the same code. Needs Windows 10 version 2004 or newer.
 */
final class WindowsSound implements SoundCapture {
    /** How far behind real time the helper's stream runs; the read time minus this is when the sound happened. */
    private static final int DELAY_MS = 60;
    private static final long SEGMENT_FRAMES = 10L * SoundClock.RATE;
    private static final int FRAME_BYTES = SoundFiles.CHANNELS * 2;
    private static final int MAX_RESTARTS = 5;
    private static final Set<Process> LIVE = Collections.synchronizedSet(new HashSet<Process>());
    private static final AtomicBoolean HOOKED = new AtomicBoolean();
    private static final byte[] END = new byte[0];

    private final long t0;
    private final Problems problems;
    private final SoundClock clock = new SoundClock();
    private final SoundSegments segments;
    private final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<byte[]>();
    private final File helper;
    private final List<String> args;

    private volatile Process recorder;
    private volatile boolean stopping;
    private boolean stopRequested;
    private volatile boolean everGotSound;
    private int restarts;
    /** Guarded by this. */
    private int openWindows;
    private boolean finished;
    private Thread writer;

    // reader thread only
    private long frames;

    private WindowsSound(long t0, File dir, String prefix, Problems problems, File helper, List<String> args) {
        this.t0 = t0;
        this.problems = problems;
        this.helper = helper;
        this.args = args;
        this.segments = new SoundSegments(dir, prefix, SoundFiles.CHANNELS, SEGMENT_FRAMES, AurenderMod.ffmpegPath);
    }

    static SoundCapture start(long t0, File dir, String prefix, Problems problems) {
        File exe;
        try {
            exe = unpackHelper();
        } catch (IOException e) {
            AurenderMod.LOG.warn("[sound] " + e.getMessage());
            if (Once.firstProblem()) {
                problems.tell("Sound isn't being recorded: " + e.getMessage() + ".");
            }
            return NONE;
        }
        List<String> args = new ArrayList<String>();
        args.add(exe.getAbsolutePath());
        args.add("--minecraft");
        args.add(Long.toString(PipeWireSound.pid()));
        for (String program : programs(AurenderMod.soundPrograms)) {
            args.add("--program");
            args.add(program);
        }
        if (AurenderMod.recordMic) {
            args.add("--mic");
        }
        args.add("--delay");
        args.add(Integer.toString(DELAY_MS));
        hookShutdown();
        WindowsSound s = new WindowsSound(t0, dir, prefix, problems, exe, args);
        try {
            s.startRecorder();
        } catch (IOException e) {
            s.problem("the sound helper could not be started: " + e.getMessage());
            return NONE;
        }
        s.writer = new Thread(s::writeLoop, "Aurender-Sound-Write");
        s.writer.setDaemon(true);
        s.writer.start();
        Thread check = new Thread(() -> {
            sleep(5000);
            if (!s.stopping && !s.everGotSound) {
                s.problem("the sound helper gave no sound in 5 s");
            }
        }, "Aurender-Sound-Check");
        check.setDaemon(true);
        check.start();
        AurenderMod.LOG.info("[sound] recording sound with " + exe.getName() + " " + args.subList(1, args.size()));
        return s;
    }

    /** The exe names from the setting: comma separated, only plain file names, ".exe" added when missing. */
    static List<String> programs(String setting) {
        List<String> out = new ArrayList<String>();
        if (setting == null) {
            return out;
        }
        for (String part : setting.split(",")) {
            String n = part.trim();
            if (n.isEmpty() || !n.matches("[A-Za-z0-9 ._()\\-]+") || n.startsWith(".")) {
                continue;
            }
            if (!n.toLowerCase(Locale.ROOT).endsWith(".exe")) {
                n += ".exe";
            }
            if (!out.contains(n) && out.size() < 8) {
                out.add(n);
            }
        }
        return out;
    }

    /** The helper from the jar, written to aurender/bin (named by its content, so a running older one is never replaced). */
    private static File unpackHelper() throws IOException {
        byte[] data;
        InputStream in = WindowsSound.class.getResourceAsStream("/aurender-audio.exe");
        if (in == null) {
            throw new IOException("this build of Aurender has no Windows sound helper (aurender-audio.exe)");
        }
        try {
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            byte[] buf = new byte[1 << 16];
            int k;
            while ((k = in.read(buf)) > 0) {
                all.write(buf, 0, k);
            }
            data = all.toByteArray();
        } finally {
            in.close();
        }
        File dir = new File(FabricLoader.getInstance().getGameDir().toFile(), AurenderMod.MOD_ID + "/bin");
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("could not create " + dir);
        }
        File f = new File(dir, "aurender-audio-" + Integer.toHexString(Arrays.hashCode(data)) + ".exe");
        if (f.isFile() && f.length() == data.length) {
            return f;
        }
        File tmp = new File(dir, f.getName() + "." + System.nanoTime() + ".tmp");
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write(data);
        } finally {
            out.close();
        }
        try {
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            tmp.delete();
            if (!f.isFile()) { // not just "another game already put it there"
                throw new IOException("could not write the sound helper to " + dir + ": " + e.getMessage());
            }
        }
        return f;
    }

    // ---- the helper process -------------------------------------------------------------------------------------

    private void startRecorder() throws IOException {
        final Process p = new ProcessBuilder(args).start();
        LIVE.add(p);
        recorder = p;
        // stdin stays open: the helper ends when it closes (this game ending or stopping the helper)
        logLines(p.getErrorStream());
        Thread t = new Thread(() -> readLoop(p), "Aurender-Sound-Read");
        t.setDaemon(true);
        t.setPriority(Thread.MAX_PRIORITY);
        t.start();
    }

    /** Reads the helper's stream: whole frames are stamped and handed to the writer. */
    private void readLoop(Process p) {
        byte[] buf = new byte[1 << 16];
        int carry = 0;
        try {
            InputStream in = p.getInputStream();
            int k;
            while ((k = in.read(buf, carry, buf.length - carry)) > 0) {
                long now = System.nanoTime();
                int have = carry + k;
                int whole = have / FRAME_BYTES * FRAME_BYTES;
                if (whole > 0) {
                    frames += whole / FRAME_BYTES;
                    clock.stamp(frames, Math.round(now - t0 - DELAY_MS * 1_000_000.0));
                    queue.add(Arrays.copyOf(buf, whole));
                    everGotSound = true;
                }
                carry = have - whole;
                System.arraycopy(buf, whole, buf, 0, carry);
            }
        } catch (IOException e) {
            if (!stopping) {
                AurenderMod.LOG.warn("[sound] reading the sound helper failed: " + e);
            }
        }
        LIVE.remove(p);
        p.destroy();
        if (stopping) {
            return;
        }
        // it stopped by itself: start a new one (its samples start a new run on the clock)
        clock.breakRun();
        if (restarts++ < MAX_RESTARTS) {
            AurenderMod.LOG.warn("[sound] the sound helper ended (" + exitCode(p) + "); starting it again");
            sleep(1000);
            try {
                synchronized (this) { // with kill(): a stop either sees this one or stops it from starting
                    if (!stopping) {
                        startRecorder();
                    }
                }
            } catch (IOException e) {
                problem("the sound helper could not be started again: " + e.getMessage());
            }
        } else {
            problem("the sound helper keeps stopping (" + exitCode(p) + ")");
        }
    }

    private void writeLoop() {
        try {
            while (true) {
                byte[] b = queue.take();
                if (b == END) {
                    return;
                }
                segments.append(b, 0, b.length);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- SoundCapture ---------------------------------------------------------------------------------------------

    public void keepFrom(long t) {
        long n = clock.sampleAtOrBefore(t - 1_000_000_000.0);
        if (n > 0) {
            segments.dropBefore(n);
        }
    }

    public synchronized Window open(long from, long to) {
        if (finished) {
            return NO_WINDOW;
        }
        openWindows++;
        long n = clock.sampleAtOrBefore(from - 1_000_000_000.0);
        final AutoCloseable pin = segments.pin(Math.max(0, n));
        return new Window() {
            private boolean closed;

            public File save(long first, long last, File recording) {
                return WindowsSound.this.save(first, last, recording);
            }

            public void close() {
                synchronized (WindowsSound.this) {
                    if (closed) {
                        return;
                    }
                    closed = true;
                }
                try {
                    pin.close();
                } catch (Exception ignored) {
                    // nothing to undo
                }
                synchronized (WindowsSound.this) {
                    openWindows--;
                }
                deleteWhenDone();
            }
        };
    }

    private File save(long first, long last, File recording) {
        long t = System.nanoTime();
        try {
            // the sound up to the last frame comes a few ms after it (the helper's delay, the read)
            long deadline = t + 3_000_000_000L;
            while (!(clock.coveredUntil() >= last + 30_000_000L) && !(stopping && recorder == null) && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            long need = clock.samples();
            while (segments.frames() < need && segments.failure() == null && System.nanoTime() < deadline + 2_000_000_000L) {
                Thread.sleep(5);
            }
            if (!everGotSound) {
                AurenderMod.LOG.warn("[sound] " + recording.getName() + ": no sound was recorded");
                return null;
            }
            File out = SoundFiles.of(recording);
            SoundCut.Result r;
            SoundSegments.Reader rd = segments.reader();
            try {
                r = SoundFiles.write(clock.cursor(), rd, first, last, out, AurenderMod.ffmpegPath);
            } finally {
                rd.close();
            }
            if (r.frames > 0 && r.silent == r.frames) {
                out.delete();
                AurenderMod.LOG.warn("[sound] " + recording.getName() + ": no sound was recorded in its stretch");
                return null;
            }
            AurenderMod.LOG.info(String.format(Locale.ROOT, "[sound] %s: %s in %.1f s; clock: %s",
                    out.getName(), r, (System.nanoTime() - t) / 1e9, clock.describe()));
            return out;
        } catch (Throwable e) {
            AurenderMod.LOG.error("[sound] could not save the sound of " + recording.getName() + "; the recording has none", e);
            return null;
        }
    }

    public void stop(final long at) {
        synchronized (this) {
            if (stopRequested) {
                return;
            }
            stopRequested = true;
        }
        Thread t = new Thread(() -> {
            // let the sound up to the stop come in, then end it all
            long deadline = System.nanoTime() + 2_000_000_000L;
            while (!(clock.coveredUntil() >= at + 50_000_000L) && everGotSound && System.nanoTime() < deadline) {
                sleep(10);
            }
            stopping = true;
            kill();
            queue.add(END);
            try {
                if (writer != null) {
                    writer.join(); // everything queued is on disk before the segments close
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            segments.close();
            AurenderMod.LOG.info("[sound] stopped: " + clock.describe());
            synchronized (WindowsSound.this) {
                finished = true;
            }
            deleteWhenDone();
        }, "Aurender-Sound-Stop");
        t.setDaemon(true);
        t.start();
    }

    /** Once stopped and no save reads them any more, the segment files go. */
    private void deleteWhenDone() {
        boolean delete;
        synchronized (this) {
            delete = finished && openWindows == 0;
        }
        if (delete) {
            segments.deleteAll();
        }
    }

    private synchronized void kill() {
        stopping = true;
        Process p = recorder;
        if (p != null) {
            try {
                p.getOutputStream().close(); // the helper ends by itself when its stdin closes
            } catch (IOException ignored) {
                // it is going anyway
            }
            p.destroy();
            LIVE.remove(p);
        }
        recorder = null;
    }

    // ---- small things -------------------------------------------------------------------------------------------

    private void problem(String what) {
        AurenderMod.LOG.warn("[sound] " + what);
        if (Once.firstProblem()) {
            problems.tell("Sound isn't being recorded: " + what + ".");
        }
    }

    /** The helper's diagnostics go to the log; a "problem: ..." line is also said in chat (once per game session). */
    private void logLines(final InputStream in) {
        Thread t = new Thread(() -> {
            try {
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(in, "UTF-8"));
                String line;
                int n = 0;
                while ((line = r.readLine()) != null) {
                    if (n++ < 40) {
                        AurenderMod.LOG.info("[sound] helper: " + line);
                    }
                    if (line.startsWith("problem: ")) {
                        problem(line.substring("problem: ".length()));
                    }
                }
            } catch (IOException ignored) {
                // the process ended
            }
        }, "Aurender-Sound-Log");
        t.setDaemon(true);
        t.start();
    }

    private static String exitCode(Process p) {
        try {
            return "exit " + p.exitValue();
        } catch (IllegalThreadStateException running) {
            return "still running";
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The helper ends with the game. */
    private static void hookShutdown() {
        if (HOOKED.compareAndSet(false, true)) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                synchronized (LIVE) {
                    for (Process p : LIVE) {
                        p.destroy();
                    }
                }
            }, "Aurender-Sound-Exit"));
        }
    }
}
