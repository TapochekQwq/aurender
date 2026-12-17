package dev.aurender;

import java.io.File;
import java.util.Locale;

/**
 * Records the game's sound the whole time the {@link Recorder} streams (replay buffer on, or a recording running),
 * as four tracks ({@link SoundFiles#TRACKS}: Minecraft, Discord, Mic, Desktop), on the Recorder's own clock. A saved
 * recording or replay gets its stretch of it as a sound file next to it ({@link SoundFiles}), cut to the sample so its
 * time 0 is the recording's first frame. Linux records through PipeWire ({@link PipeWireSound}), Windows through a small helper program
 * ({@link WindowsSound}); other systems record no sound yet ({@link #NONE}), behind this same interface.
 *
 * <p>Never blocks the game thread: capture, packing and cuts run on their own threads.
 */
interface SoundCapture {
    /** Sound from before {@code t} is no longer needed (Recorder clock, ns since its t0): the replay buffer and recordings. */
    void keepFrom(long t);

    /** Pins the sound of [from, to] (Recorder clock) for a save. Close it when the save is done. */
    Window open(long from, long to);

    /** Stops recording once the sound up to {@code at} is in; the files go once every window is closed. */
    void stop(long at);

    /** A pinned stretch of sound, saved from the background assembler. */
    interface Window extends AutoCloseable {
        /**
         * Writes the sound from clock time {@code first} to {@code last} (the saved file's first and last frame) next
         * to {@code recording}. Returns the sound file, or null when there is no sound for it (none recorded, or the cut
         * failed: logged, the recording itself is never touched).
         */
        File save(long first, long last, File recording);

        @Override
        void close();
    }

    Window NO_WINDOW = new Window() {
        public File save(long first, long last, File recording) {
            return null;
        }

        public void close() {
        }
    };

    /** No sound recorded. */
    SoundCapture NONE = new SoundCapture() {
        public void keepFrom(long t) {
        }

        public Window open(long from, long to) {
            return NO_WINDOW;
        }

        public void stop(long at) {
        }
    };

    /**
     * Starts recording sound for one stream of the Recorder: {@code t0} is its clock's zero (System.nanoTime), the
     * temporary files go in {@code dir} named {@code prefix}-n. NONE when this system can't, or when it fails to start
     * (said once per game session in chat through {@code problem}).
     */
    static SoundCapture start(long t0, File dir, String prefix, Problems problem) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            return WindowsSound.start(t0, dir, prefix, problem);
        }
        if (!os.contains("linux")) {
            Problems.unsupported(os);
            return NONE;
        }
        return PipeWireSound.start(t0, dir, prefix, problem);
    }

    /** Where a capture's trouble goes: one chat line per game session, everything in the log. */
    interface Problems {
        void tell(String message);

        static void unsupported(String os) {
            synchronized (Problems.class) {
                if (!Once.unsupported) {
                    Once.unsupported = true;
                    AurenderMod.LOG.info("[sound] no sound capture on " + os + " yet: recordings have no sound");
                }
            }
        }
    }

    /** Once-per-session flags. */
    final class Once {
        static boolean unsupported;
        static boolean told;

        private Once() {
        }

        /** True the first time in this game session (the chat line is said only then). */
        static synchronized boolean firstProblem() {
            if (told) {
                return false;
            }
            told = true;
            return true;
        }
    }
}
