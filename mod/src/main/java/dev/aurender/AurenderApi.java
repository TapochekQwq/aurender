package dev.aurender;

import java.util.function.BiConsumer;

/**
 * The small part of Aurender other mods may call (by reflection, so they need no Aurender jar to build).
 * <p>
 * A mod that draws something of its own on top of the game (an arrow, a marker) can put what it needs to draw it in
 * the recording with {@link #record}, and draw it again while a recording is watched or rendered by asking
 * {@link #replayEvents} on every frame. Aurender replays the game with its normal renderer, so the drawing code that
 * ran live runs again; it only needs the recorded data and the age from this API instead of live state.
 * <p>
 * Only JDK types are used here, so the calls can be made through method handles.
 */
public final class AurenderApi {
    /** Bumped when a method here changes in a way callers must notice. */
    public static final int VERSION = 1;

    private AurenderApi() {}

    /** True while a recording is being written, so an event put in now ends up in the file. */
    public static boolean recording() {
        Recorder r = Recorder.active;
        return r != null && r.isStreaming();
    }

    /**
     * Puts an event in the recording, stamped with the recording's clock. Does nothing when no recording is being
     * made. {@code channel} names the mod and the kind of event (for example {@code "client:knockback-arrow"}).
     */
    public static void record(String channel, byte[] data) {
        Recorder r = Recorder.active;
        if (r != null && channel != null && data != null) {
            r.emitCustom(channel, data);
        }
    }

    /** True while a recording is being watched or rendered, so the frame being drawn is a replayed one. */
    public static boolean replaying() {
        Replay r = Replay.active;
        return r != null && r.isShowingFrames();
    }

    /**
     * For the frame being drawn: calls {@code visitor} with the age in ns and the data of every event of
     * {@code channel} that started at most {@code windowNs} earlier (newest first). Nothing is called when no
     * recording is being replayed. The age follows the recording's clock, so it is right at any render frame rate,
     * while paused, and after a jump in the viewer.
     */
    public static void replayEvents(String channel, long windowNs, BiConsumer<Long, byte[]> visitor) {
        Replay r = Replay.active;
        if (r != null && channel != null && visitor != null) {
            r.customEvents(channel, windowNs, visitor);
        }
    }
}
