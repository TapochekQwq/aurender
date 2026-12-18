package dev.aurender;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.network.EnumConnectionState;
import net.minecraft.network.EnumPacketDirection;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.Packet;
import net.minecraft.network.PacketBuffer;
import dev.aurender.mixin.NetworkManagerAccessor;
import dev.aurender.mixin.DataWatcherAccessor;
import net.minecraft.util.ChatComponentText;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * One connection. While connected it quietly spools every clientbound play packet to a temporary file (deleted
 * when you leave). While the replay buffer is on or a recording runs, the take records (the local player's
 * client-only state per tick, the camera per frame, particles and so on) go to one shared {@link TakeStore}.
 * A recording (start key, auto-record, auto-split) or a replay (save-replay key) is a stretch of that stream: when
 * it is saved, the spooled packets (so the world is complete when it starts) and its stretch of the take are
 * written to one file in the background. The sound ({@link SoundCapture}) is recorded alongside the take stream, and
 * each saved file gets its stretch of it as a sound file next to it.
 */
final class Recorder {
    static final int MAGIC = 0x41555231; // "AUR1"
    /**
     * 20: the open screen and what is in it (REC_SCREEN), the mouse while a screen is open (REC_MOUSE), and the game's
     * settings, window size and GUI scale: in the header as the file starts, then every change (REC_SETTINGS). The
     * client's own inventory clicks are in the packets. Older files do not load.
     */
    static final int VERSION = 20;
    static final int REC_PACKET = 1, REC_TICK = 2, REC_FRAME = 3, REC_JOIN = 4, REC_TICKSTART = 5, REC_PARTICLE = 6, REC_EMITTER = 7,
            REC_LOOK = 8, REC_INPUT = 9, REC_SCREEN = 10, REC_MOUSE = 11, REC_SETTINGS = 12,
            /** Events other mods put in the recording through AurenderApi. Older readers skip records they do not know. */
            REC_CUSTOM = 13;
    /** Only in the take store, never in a file: the header values (player, settings). */
    private static final int REC_HEADER = 100;
    private static final long SEGMENT_NS = 5_000_000_000L;

    static volatile Recorder active;
    /** The connection this recorder is listening to, so a different connection closing does not stop it. */
    private NetworkManager connection;

    // one clock pair, so the clock time of any recorded instant is known; the sound is stamped on the same t0
    private final long t0 = System.nanoTime();
    private final long wall0 = System.currentTimeMillis();
    private final long seed = new java.util.Random().nextLong();
    private final File dir;
    private final File spoolFile;
    private final RecordWriter spool;
    private final TakeStore store;
    private final WorldChanges worldChanges = new WorldChanges();
    private final List<Thread> assemblers = Collections.synchronizedList(new ArrayList<Thread>());
    private final String stamp;
    /** The sound being recorded while streaming (NONE when off or not possible). Changed only under this. */
    private volatile SoundCapture sound = SoundCapture.NONE;
    private boolean soundOn;
    private int soundSeq;
    /** When the stream last stopped with the sound still running (-1 = streaming, or no sound). Guarded by this. */
    private long soundIdleSince = -1;
    /** The sound outlives the stream this long, so an auto-split (stop, then start) keeps the same capture. */
    private static final long SOUND_GRACE_NS = 10_000_000_000L;

    /** Take records go to the store: the replay buffer is on, or a recording runs. */
    private volatile boolean streaming;
    /** The recording being made, or null. */
    private volatile Take current;
    /** The connection ended (guarded by this): no new recordings or saves, so none is missed by the cleanup. */
    private boolean closed;

    private volatile int tick;
    private boolean sawWorld;
    private boolean autoStarted;
    /** The world the client had last tick, and when it was first seen to change (-1 = no change pending). */
    private Object lastWorld;
    private long worldChangeT = -1;
    private int particleTick = -1, particleSeq;
    private long renderStart;

    // statistics for the recording log
    private volatile int packetsSaved, packetsFailed;
    private final StringBuilder takeNotes = new StringBuilder();

    // header values last put in the store
    private String headerName, headerId;
    private java.util.TreeMap<String, String> headerSettings = new java.util.TreeMap<String, String>();

    private interface Body {
        void write(DataOutputStream d) throws IOException;
    }

    /** One recording while it is being made. */
    private static final class Take {
        final File file;
        /** Started with the start key (kept however short) rather than by Aurender (auto-record, auto-split). */
        final boolean byPlayer;
        final long startT;
        final int startTick;
        int frames, particles, gapsOver33, gapsOver100;
        long lastFrameNs, maxGapNs;
        /** The store's dropped count when this recording started (see TakeStore's safety valve). */
        final long droppedAtStart;

        Take(File file, boolean byPlayer, long startT, int startTick, long droppedAtStart) {
            this.file = file;
            this.byPlayer = byPlayer;
            this.startT = startT;
            this.startTick = startTick;
            this.droppedAtStart = droppedAtStart;
        }
    }

    /** What to do once a background save has finished. */
    private interface Done {
        void saved(File f);

        void failed(Exception e);
    }

    private Recorder(File dir, File spoolFile, String stamp) throws IOException {
        this.dir = dir;
        this.spoolFile = spoolFile;
        this.spool = new RecordWriter(spoolFile);
        this.store = new TakeStore(dir, ".seg-" + stamp, SEGMENT_NS);
        this.stamp = stamp;
    }

    /** A connection started: begin spooling packets. Nothing is saved until a recording or replay is. */
    static void start(NetworkManager nm) {
        if (active != null || Replay.active != null) {
            return;
        }
        File dir = Library.root();
        try {
            String ts = new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date());
            Recorder r = new Recorder(dir, new File(dir, ".spool-" + ts + ".tmp"), ts);
            ((NetworkManagerAccessor) nm).aurender$getChannel().pipeline()
                    .addBefore("packet_handler", "aurender_tap", new PacketTap());
            Determinism.seed = r.seed;
            Determinism.active = true;
            r.connection = nm;
            active = r;
            AurenderMod.LOG.info("Aurender is listening (not recording). Press the start key to record.");
        } catch (Exception e) {
            AurenderMod.LOG.error("Could not start the packet spool", e);
        }
    }

    /** The connection ended: finish any recording, let running saves finish, then delete the spool and the store. */
    static void stop() {
        stop(null);
    }

    /** Same, but a connection other than the one being listened to closing is ignored. */
    static void stop(NetworkManager closing) {
        Recorder r = active;
        if (r == null || (closing != null && r.connection != null && r.connection != closing)) {
            return; // an old or unrelated connection closed (a server switch, a list ping), ours is still running
        }
        active = null;
        // the disconnect comes on the network thread; a save started on the client thread is either in the list
        // below or refused
        synchronized (r) {
            r.closed = true;
            if (r.current != null) {
                r.stopCapture(r.now(), false, false);
            }
            r.streaming = false;
            r.stopSound(); // after the recording's sound window is open, which keeps its part
        }
        long deadline = System.currentTimeMillis() + 60000;
        List<Thread> running;
        synchronized (r.assemblers) {
            running = new ArrayList<Thread>(r.assemblers);
        }
        for (Thread a : running) {
            try {
                a.join(Math.max(1, deadline - System.currentTimeMillis()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        r.spool.close();
        r.store.close();
        r.store.deleteAll();
        if (!r.spoolFile.delete()) {
            r.spoolFile.deleteOnExit();
        }
        if (Replay.active == null) {
            Determinism.active = false;
        }
    }

    static boolean isCapturing() {
        Recorder r = active;
        return r != null && r.current != null;
    }

    /** The keys do nothing while a replay is shown or rendered (a chat line would end up in the video). */
    private static boolean replaying(String key) {
        if (Replay.active == null) {
            return false;
        }
        AurenderMod.LOG.info(key + " key: the viewer or a render is running, ignored");
        return true;
    }

    /** Start key. */
    static void startKey() {
        if (replaying("Start")) {
            return;
        }
        Recorder r = active;
        Minecraft mc = Minecraft.getMinecraft();
        if (r == null && mc.theWorld != null && mc.thePlayer != null && mc.getNetHandler() != null) {
            // in a world but the listener is missing (the login hook missed it): start it now
            start(mc.getNetHandler().getNetworkManager());
            r = active;
        }
        if (r == null || mc.theWorld == null || mc.thePlayer == null) {
            chat("Join a world first, then press the start key.");
        } else if (r.current != null) {
            chat("Already recording. Press the stop key to finish.");
        } else {
            r.startCapture(true, false);
        }
    }

    /** Stop key. */
    static void stopKey() {
        if (replaying("Stop")) {
            return;
        }
        Recorder r = active;
        if (r == null || r.current == null) {
            chat("Not recording.");
        } else {
            r.stopCapture(r.now(), false, true);
        }
    }

    /** Save-replay key: the last replay length of play becomes a replay. A sound says how it went; no chat. */
    static void saveReplayKey() {
        if (replaying("Save replay")) {
            return;
        }
        Recorder r = active;
        Minecraft mc = Minecraft.getMinecraft();
        if (r == null || !AurenderMod.replayBuffer || !r.streaming || mc.theWorld == null) {
            AurenderMod.LOG.info("Save replay: the replay buffer is off or there is no world, nothing saved");
            ReplaySounds.failed();
            return;
        }
        r.saveReplay();
    }

    static void chat(final String message) {
        final Minecraft mc = Minecraft.getMinecraft();
        Runnable show = new Runnable() {
            public void run() {
                if (mc.thePlayer != null) {
                    mc.thePlayer.addChatMessage(new ChatComponentText("[Aurender] " + message));
                }
            }
        };
        if (mc.isCallingFromMinecraftThread()) {
            show.run();
        } else {
            mc.addScheduledTask(show);
        }
        AurenderMod.LOG.info(message);
    }

    /** A new file name in that kind's files folder: rec-20261129-105652.aur, with -2, -3... when taken. */
    private static final Set<String> handedOut = new HashSet<String>();

    private static synchronized File freshFile(Library.Kind kind, String prefix) {
        String ts = new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date());
        File d = Library.files(kind);
        for (int i = 1; ; i++) {
            File f = new File(d, prefix + ts + (i == 1 ? "" : "-" + i) + ".aur");
            if (!f.exists() && handedOut.add(f.getAbsolutePath())) {
                return f;
            }
        }
    }

    /** Begins a recording. Must run on the client thread. Quiet = no chat line (auto-split). */
    synchronized void startCapture(boolean byPlayer, boolean quiet) {
        if (current != null || closed) {
            return;
        }
        try {
            takeNotes.setLength(0);
            current = new Take(freshFile(Library.Kind.RECORDINGS, "rec-"), byPlayer, now(), tick, store.dropped());
            if (!streaming) {
                beginStream();
            } else {
                // the recording's first frame needs the player where it is right now, not at the end of the tick
                snapshot();
            }
            if (quiet) {
                AurenderMod.LOG.info("Recording started (auto-split): " + current.file.getName());
            } else {
                chat("Recording started.");
            }
        } catch (Exception e) {
            current = null;
            AurenderMod.LOG.error("Could not start recording", e);
            chat("Could not start recording: " + e);
        }
    }

    /**
     * Ends the recording at {@code to} and writes it in the background. A recording Aurender started by itself
     * that is shorter than the minimum game time is thrown away instead. Quiet = no chat lines (auto-split);
     * {@code byKey} = the stop key, which says so when a short one was thrown away.
     */
    synchronized void stopCapture(long to, boolean quiet, boolean byKey) {
        final Take t = current;
        if (t == null) {
            return;
        }
        current = null;
        LiveCapture.close();
        long length = to - t.startT;
        if (!t.byPlayer && length < AurenderMod.minGameSeconds * 1_000_000_000L) {
            AurenderMod.LOG.info(String.format("Recording %s thrown away: %.1f s is shorter than the minimum game time (%d s)",
                    t.file.getName(), length / 1e9, AurenderMod.minGameSeconds));
            if (byKey) {
                chat("Recording stopped. It was shorter than the minimum game time, so it was not saved.");
            }
            updateStream();
            return;
        }
        writeTakeLog(t, to);
        long dropped = store.dropped() - t.droppedAtStart;
        if (dropped > 0) {
            AurenderMod.LOG.warn(t.file.getName() + ": the disk fell behind, so " + dropped
                    + " frame and particle records were left out (the camera may look choppy there; ticks and packets are all in)");
        }
        long from = recordingFrom(t, to);
        TakeStore.Window w = store.open(from, to);
        SoundCapture.Window soundWindow = sound.open(from, to);
        updateStream();
        if (!quiet) {
            chat("Recording stopped. Saving " + t.file.getName() + "...");
        }
        assemble(t.file, w, soundWindow, new Done() {
            public void saved(File f) {
                if (quiet) {
                    AurenderMod.LOG.info("Saved " + f.getName());
                } else {
                    chat("Saved " + f.getName() + ". Find it on the Aurender settings page (OneConfig menu, Right Shift).");
                }
            }

            public void failed(Exception e) {
                chat("Could not save the recording: " + e);
            }
        });
    }

    /** Where a recording's saved stretch starts: its start, or for a rolling recording the last max length. */
    private static long recordingFrom(Take t, long to) {
        if (AurenderMod.rollingRecording && AurenderMod.maxRecordMinutes > 0) {
            return Math.max(t.startT, to - AurenderMod.maxRecordMinutes * 60_000_000_000L);
        }
        return t.startT;
    }

    /** Saves the last replay length as a replay, in the background. Client thread. */
    private synchronized void saveReplay() {
        if (closed) {
            ReplaySounds.failed();
            return;
        }
        long to = now();
        long from = to - AurenderMod.replaySeconds * 1_000_000_000L;
        File out = freshFile(Library.Kind.REPLAYS, "replay-");
        TakeStore.Window w = store.open(from, to);
        SoundCapture.Window soundWindow = sound.open(from, to);
        AurenderMod.LOG.info("Saving replay " + out.getName() + " (" + AurenderMod.replaySeconds + " s)");
        // the sound plays once the replay (and its sound file) is saved, so it is after the replay's end
        assemble(out, w, soundWindow, new Done() {
            public void saved(File f) {
                AurenderMod.LOG.info("Saved replay " + f.getName());
                ReplaySounds.saved();
            }

            public void failed(Exception e) {
                ReplaySounds.failed();
            }
        });
    }

    /**
     * Take records should go to the store while the replay buffer is on (in a world) or a recording runs. Starting
     * the stream puts in the header values and the player's state right away, so a window can start there.
     */
    private void updateStream() {
        boolean want = current != null
                || (AurenderMod.replayBuffer && sawWorld && Minecraft.getMinecraft().theWorld != null);
        if (want && !streaming) {
            beginStream();
        } else if (!want && streaming) {
            streaming = false;
            store.keepFrom(Long.MAX_VALUE);
            synchronized (this) {
                soundIdleSince = sound != SoundCapture.NONE ? now() : -1;
            }
        } else if (!streaming && soundIdleSince >= 0 && now() - soundIdleSince > SOUND_GRACE_NS) {
            stopSound();
        } else if (streaming && soundOn != AurenderMod.recordSound) {
            // Record sound switched on the settings page while streaming
            if (soundOn) {
                stopSound();
            } else {
                startSound();
            }
        }
    }

    private void beginStream() {
        store.keepFrom(now());
        streaming = true;
        startSound();
        header(true, GameOptions.capture(Minecraft.getMinecraft(), false));
        snapshot();
    }

    /** The sound starts with the take stream (when Record sound is on), or goes on if it hasn't stopped yet. */
    private synchronized void startSound() {
        soundIdleSince = -1;
        if (!AurenderMod.recordSound && sound != SoundCapture.NONE) {
            stopSound(); // switched off while it was still running after the last stream
        }
        soundOn = AurenderMod.recordSound;
        // closed: the disconnect (network thread) got here first, and nothing would stop a capture started now
        if (!soundOn || sound != SoundCapture.NONE || closed) {
            return;
        }
        sound = SoundCapture.start(t0, dir, ".sound-" + stamp + "-" + (++soundSeq), new SoundCapture.Problems() {
            public void tell(String message) {
                chat(message);
            }
        });
    }

    /** Ends the sound once what was recorded up to now is in; windows already open keep their part. */
    private synchronized void stopSound() {
        SoundCapture s = sound;
        sound = SoundCapture.NONE;
        soundOn = false;
        soundIdleSince = -1;
        s.stop(now());
    }

    /**
     * The per-take header values go to the store whenever they change (and when the stream starts): the player and
     * the settings as of now, so a file that starts later knows them from its start.
     */
    private void header(boolean force, final java.util.TreeMap<String, String> settings) {
        Minecraft mc = Minecraft.getMinecraft();
        final String name = mc.getSession().getProfile().getName();
        final String id = mc.getSession().getProfile().getId() == null ? "" : mc.getSession().getProfile().getId().toString();
        if (!force && name.equals(headerName) && id.equals(headerId) && settings.equals(headerSettings)) {
            return;
        }
        headerName = name;
        headerId = id;
        headerSettings = settings;
        store.appendSticky(now(), record(REC_HEADER, new Body() {
            public void write(DataOutputStream d) throws IOException {
                d.writeUTF(name);
                d.writeUTF(id);
                SettingsTrack.write(d, settings);
            }
        }));
    }

    // ---- live look 3: screens, the mouse, settings ----

    /** Which screen samples and mouse positions go into the file (ScreenTrack). */
    private final ScreenTrack.Changes screenChanges = new ScreenTrack.Changes();
    private final SettingsTrack.Changes settingsChanges = new SettingsTrack.Changes();
    private ScreenTrack.State lastScreen = ScreenTrack.State.NO_SCREEN;
    /** When the settings were last read on a frame (while a screen is open, at most every 2 ms). */
    private long settingsScanT = Long.MIN_VALUE / 2;

    /** A screen sample into the take. */
    private void emitScreen(final ScreenTrack.Sample s) {
        // a frame's change may go when the disk is far behind (the tick's own sample puts it right); a tick's never does
        emit(REC_SCREEN, !s.tickEnd, new Body() {
            public void write(DataOutputStream d) throws IOException {
                s.write(d);
            }
        });
    }

    /** The mouse at time t (window pixels from the bottom left) into the take; it may go when the disk is far behind. */
    private void emitMouse(final long t, final int x, final int y) {
        emit(REC_MOUSE, true, new Body() {
            public void write(DataOutputStream d) throws IOException {
                d.writeLong(t);
                d.writeInt(x);
                d.writeInt(y);
            }
        });
    }

    /** The settings now; their changes since the last read go into the take. */
    private java.util.TreeMap<String, String> settingsNow(Minecraft mc, long t) {
        final java.util.TreeMap<String, String> now = GameOptions.capture(mc, lastScreen.kind != ScreenTrack.NONE);
        final java.util.TreeMap<String, String> changed = settingsChanges.next(now);
        if (changed != null) {
            final long at = t;
            emit(REC_SETTINGS, new Body() {
                public void write(DataOutputStream d) throws IOException {
                    d.writeLong(at);
                    SettingsTrack.write(d, changed);
                }
            });
        }
        return now;
    }

    /** The screen and the mouse of this live frame, and the settings while a screen is open (a slider being dragged). */
    private void screenFrame(Minecraft mc, long t) {
        ScreenTrack.State s = ScreenCapture.now(mc);
        boolean opened = s.kind != ScreenTrack.NONE && lastScreen.kind == ScreenTrack.NONE;
        lastScreen = s;
        ScreenTrack.Sample sample = screenChanges.frame(t, tick, s);
        if (sample != null) {
            emitScreen(sample);
        }
        int[] m = LiveLook.liveMouse();
        if (screenChanges.mouse(s, m[0], m[1], opened)) {
            emitMouse(t, m[0], m[1]);
        }
        if (s.kind != ScreenTrack.NONE && t - settingsScanT >= 2_000_000L) {
            settingsScanT = t;
            settingsNow(mc, t);
        }
    }

    /** After a tick, or when the stream starts: the screen and the mouse whatever changed, and the settings. */
    private void screenKeyframe(Minecraft mc, long t, int n, boolean tickEnd) {
        ScreenTrack.State s = ScreenCapture.now(mc);
        lastScreen = s;
        emitScreen(screenChanges.always(t, n, tickEnd, s));
        int[] m = LiveLook.liveMouse();
        if (screenChanges.mouse(s, m[0], m[1], true)) {
            emitMouse(t, m[0], m[1]);
        }
        header(false, settingsNow(mc, t));
    }

    /** The item on the cursor as last written into the packets. */
    private net.minecraft.item.ItemStack lastCursor;

    /**
     * The client's own inventory clicks: it moves the items itself and the server never sends the result back to the
     * player who clicked, so a recording had the items standing still (or jumping later). Each slot the click changed
     * goes into the packets now as a set-slot packet, after a marker that names them (the replay keeps the hotbar's
     * pick-up bounce out of them, which live never showed for a click). {@code before}: the slots before the click.
     */
    void ownClick(int window, net.minecraft.inventory.Container c, net.minecraft.item.ItemStack[] before, net.minecraft.item.ItemStack cursor) {
        try {
            List<net.minecraft.network.play.server.S2FPacketSetSlot> slots = new ArrayList<net.minecraft.network.play.server.S2FPacketSetSlot>();
            ByteBuf marker = Unpooled.buffer();
            int n = Math.min(before.length, c.inventorySlots.size());
            for (int i = 0; i < n; i++) {
                net.minecraft.item.ItemStack now = c.getSlot(i).getStack();
                if (!net.minecraft.item.ItemStack.areItemStacksEqual(now, before[i])) {
                    slots.add(new net.minecraft.network.play.server.S2FPacketSetSlot(window, i, net.minecraft.item.ItemStack.copyItemStack(now)));
                    marker.writeInt(window);
                    marker.writeShort(i);
                }
            }
            if (!slots.isEmpty()) {
                // the marker and its slots stay together: no server packet from the netty thread in between
                synchronized (packetLock) {
                    packet(new net.minecraft.network.play.server.S3FPacketCustomPayload(Replay.OWN_SLOTS, new PacketBuffer(marker)));
                    for (net.minecraft.network.play.server.S2FPacketSetSlot p : slots) {
                        packet(p);
                    }
                }
            }
            syncCursor(cursor);
        } catch (Throwable t) {
            AurenderMod.LOG.error("Recording an inventory click failed", t);
        }
    }

    /** The item on the cursor, when it changed since last written (a click, closing the inventory drops it). */
    private void syncCursor(net.minecraft.item.ItemStack now) throws IOException {
        if (net.minecraft.item.ItemStack.areItemStacksEqual(now, lastCursor)) {
            return;
        }
        lastCursor = net.minecraft.item.ItemStack.copyItemStack(now);
        packet(new net.minecraft.network.play.server.S2FPacketSetSlot(-1, -1, net.minecraft.item.ItemStack.copyItemStack(now)));
    }

    /** The player's state as of the last tick, as a tick record now: a window can begin here. */
    private void snapshot() {
        final EntityPlayerSP p = Minecraft.getMinecraft().thePlayer;
        if (p != null) {
            final int n = tick;
            final PlayerState s = PlayerState.capture(p);
            emit(REC_TICK, new Body() {
                public void write(DataOutputStream d) throws IOException {
                    d.writeInt(n);
                    s.write(d);
                }
            });
            lookKeyframe();
            // taken now, between ticks: not tick n's own sample (that one was written at its end, or not at all)
            keyboardScanT = now();
            emitInput(inputChanges.always(keyboardScanT, n, inputSampler.sample(Minecraft.getMinecraft(), true)));
            screenKeyframe(Minecraft.getMinecraft(), keyboardScanT, n, false);
        }
    }

    /** What decides the look, per live frame; written only when it changes (LookTrack). */
    private final LookTrack.Changes lookChanges = new LookTrack.Changes();

    private void emitLook(final LookTrack.Sample s) {
        // a change can go with the frames when the disk is far behind (the next tick's keyframe puts the look right); a
        // keyframe never does
        emit(REC_LOOK, !s.keyframe, new Body() {
            public void write(DataOutputStream d) throws IOException {
                d.writeLong(s.t);
                d.writeByte(s.look.view);
                d.writeFloat(s.look.worldFov);
                d.writeFloat(s.look.handFov);
                d.writeInt(s.look.fps);
            }
        });
    }

    /** What is held and targeted, per live frame when it changes and after every tick (InputTrack). */
    private final InputTrack.Changes inputChanges = new InputTrack.Changes();
    private final Inputs.Sampler inputSampler = new Inputs.Sampler();
    /** When the whole keyboard was last read (it is the costly part, so at most every 2 ms). */
    private long keyboardScanT = Long.MIN_VALUE / 2;
    /** Which frames keep their camera sample (the camera sample rate). */
    private final CameraSampler cameraSampler = new CameraSampler();

    private void emitInput(final InputTrack.Sample s) {
        // a frame's change may go when the disk is far behind (the tick's own sample puts it right); a tick's never does
        emit(REC_INPUT, !s.tickEnd, new Body() {
            public void write(DataOutputStream d) throws IOException {
                s.write(d);
            }
        });
    }

    /** After a tick record: the look again, so a file that starts at this tick knows it from its first frame. */
    private void lookKeyframe() {
        LookTrack.Sample k = lookChanges.keyframe();
        if (k != null) {
            emitLook(k);
        }
    }

    /** Writes aurender/logs/record-<name>.log: how smooth the live game was, and anything that failed to save. */
    private void writeTakeLog(Take t, long to) {
        try {
            double secs = (to - t.startT) / 1e9;
            FileLog log = new FileLog(new File(Library.logs(), "record-" + Library.baseName(t.file) + ".log"));
            log.line("Aurender recording log for " + t.file.getName());
            log.line(String.format("take: %.1f s, %d frames (%.0f per second), %d ticks (%d to %d)", secs, t.frames,
                    t.frames / Math.max(0.001, secs), tick - t.startTick, t.startTick, (long) tick));
            if (AurenderMod.rollingRecording && AurenderMod.maxRecordMinutes > 0) {
                log.line("rolling recording: only the last " + AurenderMod.maxRecordMinutes + " min are saved");
            }
            log.line(String.format("live frame gaps: longest %.1f ms, %d over 33 ms, %d over 100 ms (your game stalls would show here)",
                    t.maxGapNs / 1e6, t.gapsOver33, t.gapsOver100));
            log.line("packets saved so far this session: " + packetsSaved + ", failed to save: " + packetsFailed
                    + (packetsFailed > 0 ? "  <-- these are missing from the recording" : ""));
            log.line("particles recorded: " + t.particles);
            long dropped = store.dropped() - t.droppedAtStart;
            if (dropped > 0) {
                log.line("frame and particle records left out because the disk fell behind: " + dropped);
            }
            log.line("java " + System.getProperty("java.version") + ", mods: " + net.fabricmc.loader.api.FabricLoader.getInstance().getAllMods().size());
            StringBuilder mods = new StringBuilder();
            for (net.fabricmc.loader.api.ModContainer m : net.fabricmc.loader.api.FabricLoader.getInstance().getAllMods()) {
                mods.append(m.getMetadata().getId()).append(' ')
                        .append(m.getMetadata().getVersion().getFriendlyString()).append("; ");
            }
            log.line(mods.toString());
            if (takeNotes.length() > 0) {
                log.line(takeNotes.toString());
            }
            log.close();
            AurenderMod.LOG.info(String.format("Take log: %.1f s, %d frames, longest live gap %.1f ms, %d packets failed",
                    secs, t.frames, t.maxGapNs / 1e6, packetsFailed));
        } catch (Exception e) {
            AurenderMod.LOG.error("Could not write the recording log", e);
        }
    }

    /** A packet could not be saved (called by the packet tap). */
    void packetFailed(String what, Throwable t) {
        packetsFailed++;
        if (takeNotes.length() < 4000) {
            takeNotes.append("packet failed: ").append(what).append(" - ").append(t).append("; ");
        }
    }

    // ---- saving -------------------------------------------------------------------------------------------------

    /**
     * Writes the file on its own thread (the client never waits for the disk), then its sound file (a failed sound
     * never costs the recording), then closes the windows.
     */
    private void assemble(final File out, final TakeStore.Window w, final SoundCapture.Window soundWindow, final Done done) {
        Thread a = new Thread(new Runnable() {
            public void run() {
                File part = new File(dir, "." + out.getName() + ".tmp");
                try {
                    spool.flushAndWait();
                    long[] frames = write(part, w);
                    if (!part.renameTo(out)) {
                        throw new IOException("could not move the finished file to " + out);
                    }
                    w.close();
                    done.saved(out); // the recording is there; the replay sound plays after the window's end anyway
                    // its time 0 is the file's first frame, so rendering needs no clock math
                    soundWindow.save(frames[0], frames[1], out);
                } catch (Exception e) {
                    AurenderMod.LOG.error("Could not save " + out.getName(), e);
                    part.delete();
                    done.failed(e);
                } finally {
                    w.close();
                    soundWindow.close();
                    assemblers.remove(Thread.currentThread());
                }
            }
        }, "Aurender-Assemble");
        assemblers.add(a);
        a.start();
    }

    /**
     * One recording or replay file: the header (values as of the window's start, and the clock time of its first
     * frame), the spooled packets minus the old world's (see {@link WorldChanges}), then the window's take records
     * from its first tick record on, so the file starts with a full player state. Returns the clock times of its
     * first and last frame.
     */
    private long[] write(File out, TakeStore.Window w) throws IOException {
        final byte[][] header = {null};
        final int[] cut = {-1};
        final long[] firstFrameT = {-1};
        final long[] lastFrameT = {-1};
        final int[] index = {0};
        w.read(new TakeStore.Visitor() {
            public boolean record(long t, byte[] rec) {
                if (cut[0] < 0) {
                    if (rec[0] == REC_HEADER) {
                        header[0] = rec;
                    } else if (rec[0] == REC_TICK) {
                        cut[0] = index[0];
                    }
                } else if (rec[0] == REC_FRAME) {
                    firstFrameT[0] = readLong(rec, 1);
                    return false;
                }
                index[0]++;
                return true;
            }
        });
        if (firstFrameT[0] < 0) {
            Throwable f = store.failure();
            throw new IOException("nothing was recorded in that stretch" + (f != null ? " (" + f + ")" : ""));
        }
        long change = worldChanges.lastAtOrBefore(firstFrameT[0]);
        final DataOutputStream o = new DataOutputStream(new BufferedOutputStream(
                new GZIPOutputStream(new FileOutputStream(out), 1 << 16), 1 << 16));
        int left = 0;
        try {
            o.writeInt(MAGIC);
            o.writeInt(VERSION);
            if (header[0] != null) {
                DataInputStream h = new DataInputStream(new ByteArrayInputStream(header[0], 1, header[0].length - 1));
                o.writeUTF(h.readUTF());
                o.writeUTF(h.readUTF());
                SettingsTrack.write(o, SettingsTrack.read(h));
            } else {
                o.writeUTF(headerName == null ? "" : headerName);
                o.writeUTF(headerId == null ? "" : headerId);
                SettingsTrack.write(o, headerSettings);
            }
            o.writeLong(seed);
            o.writeLong(wall0 + firstFrameT[0] / 1_000_000L);
            left = copySpool(o, change, w.to());
            final int from = cut[0];
            index[0] = 0;
            w.read(new TakeStore.Visitor() {
                public boolean record(long t, byte[] rec) throws IOException {
                    if (index[0]++ < from) {
                        return true;
                    }
                    if (rec[0] == REC_HEADER) {
                        // the settings changed inside the file: all of them as one settings change at that moment
                        // (the changes written before the file starts are not in it)
                        DataInputStream h = new DataInputStream(new ByteArrayInputStream(rec, 1, rec.length - 1));
                        h.readUTF();
                        h.readUTF();
                        final java.util.TreeMap<String, String> all = SettingsTrack.read(h);
                        final long at = t;
                        rec = Recorder.record(REC_SETTINGS, new Body() {
                            public void write(DataOutputStream d) throws IOException {
                                d.writeLong(at);
                                SettingsTrack.write(d, all);
                            }
                        });
                    }
                    o.writeInt(rec.length);
                    o.write(rec);
                    if (rec[0] == REC_FRAME) {
                        lastFrameT[0] = readLong(rec, 1);
                    }
                    return true;
                }
            });
        } finally {
            o.close();
        }
        AurenderMod.LOG.info("Wrote " + out.getName() + (left > 0 ? "; " + left + " packets of the world before the last world change left out" : ""));
        return new long[]{firstFrameT[0], lastFrameT[0]};
    }

    /**
     * Copies the spooled records (a file still open just ends early), minus the old world's packets and those that
     * came after the file's end (never played). Returns how many old-world packets were left out.
     */
    private int copySpool(DataOutputStream out, long worldChange, long fileEnd) throws IOException {
        int left = 0;
        DataInputStream in = new DataInputStream(new BufferedInputStream(
                new GZIPInputStream(new FileInputStream(spoolFile), 1 << 16), 1 << 16));
        try {
            while (true) {
                byte[] rec;
                try {
                    int len = in.readInt();
                    rec = new byte[len];
                    in.readFully(rec);
                } catch (IOException end) {
                    break; // end of the readable data
                }
                // a packet record: type, long t, int tick, int id, ...
                if (rec[0] == REC_PACKET && rec.length >= 17) {
                    long t = readLong(rec, 1);
                    if (t > fileEnd) {
                        continue;
                    }
                    if (t < worldChange && WorldChanges.describesOldWorld(readInt(rec, 13))) {
                        left++;
                        continue;
                    }
                }
                out.writeInt(rec.length);
                out.write(rec);
            }
        } finally {
            in.close();
        }
        return left;
    }

    private static long readLong(byte[] b, int at) {
        long v = 0;
        for (int i = 0; i < 8; i++) {
            v = (v << 8) | (b[at + i] & 0xFF);
        }
        return v;
    }

    private static int readInt(byte[] b, int at) {
        return ((b[at] & 0xFF) << 24) | ((b[at + 1] & 0xFF) << 16) | ((b[at + 2] & 0xFF) << 8) | (b[at + 3] & 0xFF);
    }

    // ---- recording ----------------------------------------------------------------------------------------------

    private static byte[] record(int type, Body body) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            DataOutputStream d = new DataOutputStream(bos);
            d.writeByte(type);
            body.write(d);
            return bos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Packets and the join marker describe the world, so they always go to the spool; the rest only while streaming. */
    private void emit(int type, Body body) {
        emit(type, type == REC_FRAME || type == REC_PARTICLE, body);
    }

    /** Droppable: the take store may leave it out when the disk is far behind (see TakeStore's safety valve). */
    private void emit(int type, boolean droppable, Body body) {
        boolean world = type == REC_PACKET || type == REC_JOIN;
        if (!world && !streaming) {
            return;
        }
        byte[] rec = record(type, body);
        if (world) {
            spool.add(rec);
        } else if (droppable) {
            store.appendDroppable(now(), rec);
        } else {
            store.append(now(), rec);
        }
    }

    private long now() {
        return System.nanoTime() - t0;
    }

    /** An event from another mod (AurenderApi.record), stamped with the clock of this take. */
    void emitCustom(final String channel, final byte[] data) {
        final long t = now();
        emit(REC_CUSTOM, false, new Body() {
            public void write(DataOutputStream d) throws IOException {
                d.writeLong(t);
                d.writeUTF(channel);
                d.writeInt(data.length);
                d.write(data);
            }
        });
    }

    /** True while records are being written to a take. */
    boolean isStreaming() {
        return streaming;
    }

    /** The clock of this connection's recordings (ns, the frame times in its files), or -1 when not connected. */
    static long clock() {
        Recorder r = active;
        return r == null ? -1 : r.now();
    }

    /**
     * Writes a decoded packet back to bytes. On a real server, spawn-player and spawn-mob packets arrive with their
     * entity metadata only as a list (the DataWatcher they write from is null), so writing them throws; rebuild the
     * DataWatcher from the list first. Singleplayer packets are built by the server and write fine.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    /**
     * Writing a packet out reads any data buffer it holds (a custom payload keeps its bytes in one), which would leave
     * the packet empty for the game that still has to process it. The read positions are noted and put back.
     */
    private static java.util.List<Object[]> bufferPositions(Packet p) {
        java.util.List<Object[]> out = new java.util.ArrayList<Object[]>();
        for (Class<?> c = p.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (!java.lang.reflect.Modifier.isStatic(f.getModifiers()) && ByteBuf.class.isAssignableFrom(f.getType())) {
                    try {
                        f.setAccessible(true);
                        Object b = f.get(p);
                        if (b instanceof ByteBuf) {
                            out.add(new Object[]{b, ((ByteBuf) b).readerIndex()});
                        }
                    } catch (Throwable ignored) {
                        // not readable: nothing to put back
                    }
                }
            }
        }
        return out;
    }

    static byte[] serialize(Packet p) throws IOException {
        java.util.List<Object[]> positions = bufferPositions(p);
        try {
            return serializeUnguarded(p);
        } finally {
            for (Object[] o : positions) {
                try {
                    ((ByteBuf) o[0]).readerIndex((Integer) o[1]);
                } catch (Throwable ignored) {
                    // buffer already released
                }
            }
        }
    }

    private static byte[] serializeUnguarded(Packet p) throws IOException {
        ByteBuf buf = Unpooled.buffer();
        try {
            try {
                p.writePacketData(new PacketBuffer(buf));
            } catch (NullPointerException missingWatcher) {
                buf.clear();
                java.lang.reflect.Field watcherField = null, listField = null;
                for (java.lang.reflect.Field f : p.getClass().getDeclaredFields()) {
                    if (f.getType() == net.minecraft.entity.DataWatcher.class) {
                        watcherField = f;
                    } else if (f.getType() == java.util.List.class) {
                        listField = f;
                    }
                }
                if (watcherField == null || listField == null) {
                    throw missingWatcher;
                }
                watcherField.setAccessible(true);
                listField.setAccessible(true);
                java.util.List<net.minecraft.entity.DataWatcher.WatchableObject> list =
                        (java.util.List<net.minecraft.entity.DataWatcher.WatchableObject>) listField.get(p);
                net.minecraft.entity.DataWatcher watcher = new net.minecraft.entity.DataWatcher(null);
                java.util.Map<Integer, net.minecraft.entity.DataWatcher.WatchableObject> map =
                        ((DataWatcherAccessor) watcher).aurender$getWatchedObjects();
                if (list != null) {
                    for (net.minecraft.entity.DataWatcher.WatchableObject o : list) {
                        map.put(o.getDataValueId(), o);
                    }
                }
                watcherField.set(p, watcher);
                p.writePacketData(new PacketBuffer(buf));
            }
            byte[] out = new byte[buf.readableBytes()];
            buf.readBytes(out);
            return out;
        } catch (IllegalAccessException e) {
            throw new IOException(e);
        } finally {
            buf.release();
        }
    }

    /** Called on the netty thread, before the packet is processed, so the packet is still unmodified. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    void packet(Packet p) throws IOException {
        // one at a time: the netty thread's packets and the client's own (ownClick holds it for a whole group)
        synchronized (packetLock) {
            packetLocked(p);
        }
    }

    /** Guards the order of packets in the spool (the replay reads an own click's marker and its slots as one group). */
    private final Object packetLock = new Object();

    private void packetLocked(Packet p) throws IOException {
        final Integer id = EnumConnectionState.PLAY.getPacketId(EnumPacketDirection.CLIENTBOUND, p);
        if (id == null) {
            return;
        }
        final byte[] data = serialize(p);
        packetsSaved++;
        final long t = now();
        final int tk = tick;
        worldChanges.packet(id, data, t);
        emit(REC_PACKET, new Body() {
            public void write(DataOutputStream d) throws IOException {
                d.writeLong(t);
                d.writeInt(tk);
                d.writeInt(id);
                d.writeInt(data.length);
                d.write(data);
            }
        });
    }

    /** Start of a rendered frame, after this loop iteration's packets and ticks have run. */
    void onRenderStart() {
        renderStart = now();
        Take take = current;
        LiveCapture.startFrame(take != null && AurenderMod.captureLive, take == null ? 0 : take.startT, renderStart);
    }

    int currentTick() {
        return tick;
    }

    /** A particle emitter (crit sparks etc.) was created, by a packet or by the player's own hit. */
    void emitter(final int tk, final int entityId, final int typeId) {
        emit(REC_EMITTER, new Body() {
            public void write(DataOutputStream d) throws IOException {
                d.writeInt(tk);
                d.writeInt(entityId);
                d.writeInt(typeId);
            }
        });
    }

    /** Called for every particle the client creates: seeds its own Random and records its random-derived fields. */
    void particle(net.minecraft.client.particle.EntityFX fx) throws IOException {
        final int tk = tick;
        if (tk != particleTick) {
            particleTick = tk;
            particleSeq = 0;
        }
        final long pseed = Determinism.mix(Determinism.mix(seed, tk), particleSeq++);
        ParticleState.reseed(fx, pseed);
        if (!streaming) {
            return;
        }
        Take t = current;
        if (t != null) {
            t.particles++;
        }
        final int kx = ParticleState.quantise(fx.posX), ky = ParticleState.quantise(fx.posY), kz = ParticleState.quantise(fx.posZ);
        final String cls = fx.getClass().getName();
        ByteArrayOutputStream fields = new ByteArrayOutputStream();
        ParticleState.write(new DataOutputStream(fields), fx);
        final byte[] payload = fields.toByteArray();
        emit(REC_PARTICLE, new Body() {
            public void write(DataOutputStream d) throws IOException {
                d.writeInt(tk);
                d.writeUTF(cls);
                d.writeInt(kx);
                d.writeInt(ky);
                d.writeInt(kz);
                d.writeLong(pseed);
                d.write(payload);
            }
        });
    }

    /**
     * Start of a client tick. The live loop processes queued packets right before running ticks, so a packet that
     * arrived before this instant was applied before this tick and one that arrived after it was applied after.
     */
    void onTickStart() {
        if (!streaming) {
            return;
        }
        final int n = tick + 1;
        final long t = now();
        emit(REC_TICKSTART, new Body() {
            public void write(DataOutputStream d) throws IOException {
                d.writeInt(n);
                d.writeLong(t);
            }
        });
    }

    /**
     * The client changed a block itself: placing, breaking, opening a door. It shows that at once and the server
     * confirms it a ping later, but a recording only had the server's packet, so the player's own blocks showed up
     * late. The change goes into the packets now, as a block-change packet; the server's later one changes nothing
     * (or puts the block back, as it did live, when the server refused).
     */
    void predictedBlock(net.minecraft.world.World world, net.minecraft.util.BlockPos pos) {
        try {
            packet(new net.minecraft.network.play.server.S23PacketBlockChange(world, pos));
        } catch (Throwable t) {
            AurenderMod.LOG.error("Recording a block the player changed failed", t);
        }
    }

    private net.minecraft.util.BlockPos lastBreakPos;
    private int lastBreakProgress = Integer.MIN_VALUE;

    /**
     * The crack on the block the player is mining. The client draws it itself and the server never sends it back
     * to the miner, so it was missing from replays (also OverflowAnimations' 1.7 "hit while using"). It goes into
     * the packets as the block-break-animation packet other players' cracks arrive in, whenever it changes.
     */
    void breakProgress(int breakerId, net.minecraft.util.BlockPos pos, int progress) {
        EntityPlayerSP p = Minecraft.getMinecraft().thePlayer;
        if (p == null || breakerId != p.getEntityId() || pos == null) {
            return;
        }
        if (progress == lastBreakProgress && pos.equals(lastBreakPos)) {
            return;
        }
        lastBreakPos = new net.minecraft.util.BlockPos(pos);
        lastBreakProgress = progress;
        try {
            packet(new net.minecraft.network.play.server.S25PacketBlockBreakAnim(breakerId, lastBreakPos, progress));
        } catch (Throwable t) {
            AurenderMod.LOG.error("Recording the mining crack failed", t);
        }
    }

    /** Window id of the container (chest, furnace, ...) open in the live game; 0 = none. */
    private int liveWindow;

    /**
     * Closing a chest happens in the client only: the server sends no packet for it, so the replayed client would
     * keep the chest open. A close-window packet goes into the recorded packets. (Which screen is open, the player's
     * own inventory too, is in the screen track.) The item on the cursor is kept in step too (closing drops it).
     */
    private void trackScreens(Minecraft mc, net.minecraft.entity.player.EntityPlayer p) {
        try {
            int window = p.openContainer != null && p.openContainer != p.inventoryContainer ? p.openContainer.windowId : 0;
            if (liveWindow != 0 && window != liveWindow) {
                packet(new net.minecraft.network.play.server.S2EPacketCloseWindow(liveWindow));
            }
            liveWindow = window;
            syncCursor(p.inventory.getItemStack());
        } catch (Throwable t) {
            AurenderMod.LOG.error("Recording a screen change failed", t);
        }
    }

    /**
     * Auto-split: a new world (Join Game, or a Respawn into another dimension) ends the recording and starts the
     * next one. The client builds a new world object for exactly those, so a different object is a world change.
     * Hypixel sends two quick respawns when it moves you, so the split waits until the new world is in place
     * (world there, loading-terrain screen closed); the old recording ends where the first change was seen.
     */
    private void noticeWorldChange(Minecraft mc, EntityPlayerSP p) {
        Object world = mc.theWorld;
        if (world == null) {
            return;
        }
        if (lastWorld != null && world != lastWorld && worldChangeT < 0) {
            worldChangeT = now();
        }
        lastWorld = world;
        if (worldChangeT < 0 || p == null || mc.currentScreen instanceof net.minecraft.client.gui.GuiDownloadTerrain) {
            return;
        }
        long changeT = worldChangeT;
        worldChangeT = -1;
        Take t = current;
        // a recording started during the change already belongs to the new world
        if (AurenderMod.autoSplit && t != null && t.startT < changeT) {
            stopCapture(changeT, true, false);
            startCapture(false, true);
        }
    }

    /** End of a client tick: the state after tick n is stored as snapshot n. */
    void onTick() {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.theWorld != null) {
            // singleplayer pauses the world while the loading-terrain screen is open; those ticks do not count
            if (!sawWorld && !(mc.currentScreen instanceof net.minecraft.client.gui.GuiDownloadTerrain)) {
                // ticks completed before the world existed: the live game ran no world ticks during them
                final int joinTick = tick;
                emit(REC_JOIN, new Body() {
                    public void write(DataOutputStream d) throws IOException {
                        d.writeInt(joinTick);
                    }
                });
            }
            if (!(mc.currentScreen instanceof net.minecraft.client.gui.GuiDownloadTerrain)) {
                sawWorld = true;
            }
        } else if (sawWorld) {
            // the disconnect event does not reach us on every exit path (e.g. leaving a singleplayer world)
            stop();
            return;
        }
        final EntityPlayerSP p = mc.thePlayer;
        final int n = ++tick;
        noticeWorldChange(mc, p);
        if (AurenderMod.autoRecord && !autoStarted && sawWorld && p != null) {
            autoStarted = true;
            startCapture(false, false);
        }
        if (p != null) {
            trackScreens(mc, p);
        }
        Take t = current;
        long maxNs = AurenderMod.maxRecordMinutes * 60_000_000_000L;
        if (t != null && maxNs > 0 && !AurenderMod.rollingRecording && now() - t.startT >= maxNs) {
            chat("Reached the " + AurenderMod.maxRecordMinutes + " min recording limit (Max recording length on the settings page).");
            stopCapture(now(), false, false);
        }
        updateStream();
        if (!streaming) {
            sound.keepFrom(now()); // still running for a moment after the stream (see SOUND_GRACE_NS): nothing to keep
            return;
        }
        // whole segments older than anything still wanted go: the replay buffer's length, the recording's stretch
        long nowT = now();
        long keep = Long.MAX_VALUE;
        t = current;
        if (t != null) {
            keep = recordingFrom(t, nowT);
        }
        if (AurenderMod.replayBuffer) {
            keep = Math.min(keep, nowT - AurenderMod.replaySeconds * 1_000_000_000L);
        }
        store.keepFrom(keep);
        sound.keepFrom(keep);
        if (p == null) {
            return;
        }
        final PlayerState s = PlayerState.capture(p);
        emit(REC_TICK, new Body() {
            public void write(DataOutputStream d) throws IOException {
                d.writeInt(n);
                s.write(d);
            }
        });
        lookKeyframe();
        keyboardScanT = now();
        emitInput(inputChanges.tickEnd(keyboardScanT, n, inputSampler.sample(mc, true)));
        screenKeyframe(mc, keyboardScanT, n, true);
    }

    /** End of a rendered frame: the camera angles are applied by the mouse during the frame, so read them now. */
    void onFrame(float partial) {
        EntityPlayerSP p = Minecraft.getMinecraft().thePlayer;
        if (p == null || !streaming) {
            return;
        }
        Take take = current;
        if (take != null) {
            long nowNs = System.nanoTime();
            if (take.lastFrameNs != 0) {
                long gap = nowNs - take.lastFrameNs;
                take.maxGapNs = Math.max(take.maxGapNs, gap);
                if (gap > 33_000_000L) {
                    take.gapsOver33++;
                }
                if (gap > 100_000_000L) {
                    take.gapsOver100++;
                }
            }
            take.lastFrameNs = nowNs;
        }
        final long t = now();
        final double g = tick + partial;
        final float yaw = p.prevRotationYaw + (p.rotationYaw - p.prevRotationYaw) * partial;
        final float pitch = p.prevRotationPitch + (p.rotationPitch - p.prevRotationPitch) * partial;
        // the vignette adapts a little on every rendered frame, so its value depends on frame count, not time
        final float vignette = Minecraft.getMinecraft().ingameGUI.prevVignetteBrightness;
        final double[] probe = Probe.capture(partial);
        final long start = renderStart;
        if (cameraSampler.keep(t, AurenderMod.cameraRate, LiveCapture.liveArmed())) {
            emit(REC_FRAME, new Body() {
                public void write(DataOutputStream d) throws IOException {
                    d.writeLong(t);
                    d.writeDouble(g);
                    d.writeFloat(yaw);
                    d.writeFloat(pitch);
                    d.writeFloat(vignette);
                    d.writeLong(start);
                    for (double x : probe) {
                        d.writeDouble(x);
                    }
                }
            });
        }
        for (LookTrack.Sample s : lookChanges.frame(t, LiveLook.lookNow())) {
            emitLook(s);
        }
        boolean scanKeyboard = t - keyboardScanT >= 2_000_000L;
        if (scanKeyboard) {
            keyboardScanT = t;
        }
        InputTrack.Sample in = inputChanges.frame(t, tick, inputSampler.sample(Minecraft.getMinecraft(), scanKeyboard));
        if (in != null) {
            emitInput(in);
        }
        screenFrame(Minecraft.getMinecraft(), t);
        if (take != null) {
            take.frames++;
            LiveCapture.endFrame(take.file, t, LiveLook.truthNow());
        }
    }
}
