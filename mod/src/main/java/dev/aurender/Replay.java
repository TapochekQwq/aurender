package dev.aurender;

import net.minecraft.client.entity.AbstractClientPlayer;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.RenderHelper;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.settings.KeyBinding;
import com.mojang.authlib.GameProfile;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.gui.GuiDownloadTerrain;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.network.NetHandlerPlayClient;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.entity.Entity;
import net.minecraft.util.EnumParticleTypes;
import net.minecraft.network.EnumConnectionState;
import net.minecraft.network.EnumPacketDirection;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.Packet;
import net.minecraft.network.PacketBuffer;
import net.minecraft.util.Timer;
import dev.aurender.mixin.MinecraftAccessor;
import org.lwjgl.opengl.Display;

import java.io.File;
import java.util.Locale;
import java.util.UUID;

/**
 * Plays a recording back on a virtual clock and renders it offline. Each output frame is the average
 * (in linear light, weighted, see BlendPlan) of N subframes spread across the shutter window; the game's real-time loop is
 * frozen, so ticks, packets and the camera are all driven from here.
 */
final class Replay {
    static volatile Replay active;
    /** Set when a replay was opened from a clip list, so closing it goes back there. */
    static boolean returnToList;

    /** Ticks before the first recorded frame that are replayed one by one. */
    private static final int PREROLL_TICKS = 100;
    /** More ticks than this (half a second) in one frame is a fast-forward, not a slow frame: those play silently. */
    private static final int CATCH_UP_TICKS = 10;

    private static final String[] TIMER_FIELD = {"timer", "field_71428_T"};

    private final Minecraft mc = Minecraft.getMinecraft();
    private final Recording rec;
    private File outFile;
    private int outFps;
    /** Blended renders: which subframes each frame averages and their weights (weighting and intensity). */
    private BlendPlan plan;
    /** The sound tracks, volumes and mix of the render, as they were when it started. */
    private AudioMix audio = AudioMix.DEFAULT;
    /** The colour grade of the render being made, and its GPU pass (null: the grade changes nothing). */
    private ColourGrade colourGrade = ColourGrade.DEFAULT;
    private ColourPass colourPass;
    /** Next grid moment to draw, and whether the accumulators hold the frames after the last written one. */
    private long nextGrid;
    private boolean blendCarried;
    private double frameDur; // nanoseconds of recorded time per output frame

    // viewer: plays in real time with one subframe per displayed frame, so settings can be changed while watching
    private boolean preview;
    private boolean paused;
    private double tCur;
    private long lastReal;

    private EmbeddedChannel channel;
    private NetworkManager net;
    private NetHandlerPlayClient handler;
    private Timer savedTimer;
    private ViewerScreen screen;
    private ChunkWait chunks;

    // render log (render mode only)
    private FileLog rlog;
    private int fTicks, fSettle, fPackets, identicalRun, tickFailures;
    private long prevHash = Long.MIN_VALUE, nsTicks, nsRender, nsWrite, lastProgressNs;
    private long lastProgressFrame;
    private long sumFrameNs, sumRenderNs, sumWriteNs, sumTicksNs, sumWaitNs;
    private int outW, outH;
    private boolean windowWarned;
    private int entryFbo;
    private int pendingErrors;
    private String encoderUsed = "(none)";
    private boolean waitingForWindow;
    private int windowStableFrames;
    private long windowHiddenSince;
    private Accumulator acc;
    private FrameSink sink;

    private boolean overrodeSettings;
    private int savedFramerate;
    /** The player's own F5 view: the replay shows the recorded one, and puts this back when it ends. */
    private int savedView;
    /** The window title before the replay ("luka"), put back when it ends. */
    private String savedTitle;
    /** The render has its own size (not the window's): the game's size is set back to the window's when it ends. */
    private boolean customSize;
    private boolean savedHideGui, savedVsync;

    private int packetIdx;
    private int ticksRun;
    private int limbTick = -1;
    private float limbPhase, limbAmount, limbPrevAmount, bodyYaw, prevBodyYaw;
    private volatile long frameIndex;
    private Boolean savedShowGlErrors;
    /** Private off-screen target, used when the game itself draws into the window (no off-screen game framebuffer). */
    private boolean useRt;
    private int rtFbo, rtTex, rtDepth;
    private boolean hiddenLogged;
    /** The game redraws into the window whatever target is bound on some clients, so a minimised window cannot be rendered. */
    private boolean windowDependent;
    private int drawChecks;
    private Boolean savedFboEnable;
    private boolean diagNext = true;
    private Integer savedChunkUpdates;
    private boolean probed;
    private boolean vulkanNoted;
    private int vulkanCompiledAfter = -1;
    private int crosshairFailures;
    /** Test only (-Daurender.frameMarker=true): a square coloured by the frame number, to check the readback is current. */
    private static final boolean FRAME_MARKER = Boolean.getBoolean("aurender.frameMarker");
    private int pinnedResizes;
    private int warmup;
    private boolean running;
    /** Recording time of the frame being drawn (-1 before the first): the glint clock. */
    private volatile long shownT = -1;
    /** The recorded look (F5 view, FOV, FPS counter) at the frame being drawn; the first one until a frame is drawn. */
    private volatile LookTrack.Look shownLook;

    /** The recorded look to draw with now, or null (the recording has none). */
    LookTrack.Look shownLook() {
        return finished ? null : shownLook;
    }

    /** The recorded inputs at the frame being drawn (live look 2); null when the recording has none. */
    private volatile InputTrack.State shownInput;
    /** Live look 3: the screen open, the mouse and the settings at the frame being drawn. */
    private volatile ScreenTrack.State shownScreen = ScreenTrack.State.NO_SCREEN;
    private volatile int[] shownMouse;
    private volatile java.util.Map<String, String> shownSettings;
    /** The recorded screens, rebuilt and drawn over the game (LiveLook draws them). */
    final ReplayScreens screens = new ReplayScreens();
    /** The recorded settings last put into the game ("use recorded settings"), and the player's own from before. */
    private java.util.Map<String, String> appliedSettings, playerSettings;

    /** The screen the player had open at the frame being drawn (NO_SCREEN before live look 3's "after"). */
    ScreenTrack.State shownScreen() {
        return finished || LiveLook.oldBehaviour ? ScreenTrack.State.NO_SCREEN : shownScreen;
    }

    /** The mouse at the frame being drawn ({x, y}, live window pixels from the bottom left), or null. */
    int[] shownMouse() {
        return shownMouse;
    }

    /** The recorded settings at the frame being drawn (with the live window size and GUI scale). */
    java.util.Map<String, String> shownSettings() {
        return shownSettings;
    }

    /** The recorded settings are in the game ("use recorded settings", or the diff): the options file is not written. */
    boolean hasRecordedSettings() {
        return overrodeSettings && playerSettings != null;
    }

    /** The recorded time of the frame being drawn (ns), -1 before the first. */
    /** True once frames of this replay are being drawn. */
    boolean isShowingFrames() {
        return running && !finished && shownT >= 0;
    }

    /** Events other mods recorded (AurenderApi) that started at most {@code windowNs} before the frame on screen. */
    void customEvents(String channel, long windowNs, java.util.function.BiConsumer<Long, byte[]> visitor) {
        long t = shownT;
        if (!running || finished || t < 0) {
            return;
        }
        rec.customAt(channel, t, windowNs, visitor);
    }

    long shownT() {
        return shownT;
    }

    InputTrack.State shownInput() {
        return finished || LiveLook.oldBehaviour ? null : shownInput;
    }

    /** The self-test's diff (the render path with nothing hidden). */
    boolean isDiff() {
        return diffMode;
    }

    /** Recorded time of the frame being drawn, in milliseconds, or -1 while no replay is showing. */
    static long shownMillis() {
        Replay r = active;
        if (r == null || !r.running || r.finished || r.shownT < 0) {
            return -1;
        }
        return r.shownT / 1_000_000L;
    }

    /** The game's FPS counter as it was live at the moment being shown (it changes once a second), or -1. */
    static int recordedFps() {
        Replay r = active;
        LookTrack.Look l = r == null || !r.running ? null : r.shownLook();
        return l == null ? -1 : l.fps;
    }
    private boolean finished;

    private final File recFile;
    private final RenderRange range;
    /** Absolute recording times (ns) of the selected render range; the whole recording when nothing is selected. */
    private long rangeStartT, rangeEndT;
    private double pendingSeekT = -1;
    private boolean loopRange;
    // handing the screen to the client's own menu (Right Shift and similar)
    private boolean menuReleased, clientScreenSeen, menuDrove, menuWasPaused, pendingPaused;
    private long menuReleaseT, menuSavedPos, menuLastTick;
    private final boolean diffMode;
    private FrameDiff diff;
    private LiveCapture.Reader liveIn;
    /** The latest recording time drawn in the diff: the replay cannot go back past a tick, so no frame before it. */
    private long diffLastT = Long.MIN_VALUE;
    /** The last diff test's totals (read by the self-test), or null. */
    static volatile FrameDiff.Result lastDiff;
    private float lastPartial;
    private int particlesMatched, particlesUnmatched, emittersInjected, particlesInjected, particlesInjectFailed;
    private final java.util.TreeMap<String, int[]> particleStats = new java.util.TreeMap<String, int[]>();

    private Replay(Recording rec, File recFile, File outFile, boolean diffMode, boolean preview) {
        this.rec = rec;
        this.recFile = recFile;
        this.range = RenderRange.load(recFile);
        this.diffMode = diffMode;
        this.preview = preview;
        this.outFile = outFile;
        this.shownLook = rec.look.at(rec.startTime());
        readRenderSettings();
        applyRange();
        this.warmup = AurenderMod.warmupFrames;
    }

    /** Output fps, subframes and shutter are read when a render starts, so the viewer menu can change them. */
    private static boolean lukaMotionBlurOn() {
        try {
            return Class.forName("dev.motionblur.MotionBlurSettings").getField("enabled").getBoolean(null);
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean forcedBlend;
    /** Raw high-fps renders: the seconds each rendered frame counts as in luka's own Motion Blur (0 = leave the blur alone). */
    private double blurDt;

    /** True while a blended render has luka's Motion Blur switched off; finish() puts it back. */
    private boolean motionBlurPaused;

    /**
     * luka's Motion Blur on or off for the length of a blended render: the in-mod blending is the blur there, and the live
     * blur would otherwise run on every subframe on wall-clock time (stacked on top, and depending on how fast the PC draws).
     * Only the switch the blur reads is touched, not its saved settings.
     */
    private static void setLukaMotionBlur(boolean on) {
        try {
            Class.forName("dev.motionblur.MotionBlurSettings").getField("enabled").setBoolean(null, on);
            Class.forName("dev.motionblur.BlurRenderer").getMethod("reset").invoke(null);
        } catch (Throwable t) {
            AurenderMod.LOG.warn("[render] could not switch luka's Motion Blur " + (on ? "back on" : "off") + ": " + t);
        }
    }

    /** Runs the game's own Motion Blur on every frame of an offline render, as if the game ran at the output frame rate. */
    private static void setBlurClock(double dt) {
        try {
            Class<?> r = Class.forName("dev.motionblur.BlurRenderer");
            r.getField("fixedDt").setDouble(null, dt);
            r.getMethod("reset").invoke(null);
        } catch (Throwable t) {
            AurenderMod.LOG.warn("[render] could not set the Motion Blur clock: " + t);
        }
    }

    private void readRenderSettings() {
        forcedBlend = false;
        blurDt = 0;
        outFps = AurenderMod.outputFps;
        audio = AurenderMod.audio;
        colourGrade = AurenderMod.colour;
        int subframes = AurenderMod.blend ? Math.max(1, AurenderMod.subframes) : 1;
        boolean blending = AurenderMod.blend;
        if (!AurenderMod.blend && lukaMotionBlurOn() && outFps <= 120) {
            // the live motion blur is a screen effect that cannot run while frames are rendered offline: the same look comes from
            // blending subframes, so a render with luka's Motion Blur on is blended even when "raw high-fps frames" was picked
            // at least 8 blended, as before ticket 04 (subframes then meant the number blended)
            double intensity = BlendPlan.usable(AurenderMod.shutter) ? AurenderMod.shutter : 1.0;
            subframes = (int) Math.max(AurenderMod.subframes, Math.min(Integer.MAX_VALUE, Math.ceil(8 / intensity)));
            blending = true;
            forcedBlend = true;
            AurenderMod.LOG.info("[render] Motion Blur is on: blending " + subframes + " subframes per frame instead of writing raw frames");
        }
        // blending off: one frame drawn per output frame, nothing blended (the intensity doesn't count then)
        plan = blending ? new BlendPlan(subframes, AurenderMod.shutter, AurenderMod.weighting, AurenderMod.customWeights, AurenderMod.blendGamma)
                : new BlendPlan(1, 1.0, "equal");
        blendCarried = false;
        frameDur = 1e9 / outFps;
        blurDt = (outFps > 120 && !plan.blends() && lukaMotionBlurOn()) ? 1.0 / outFps : 0;
    }

    /** Renders the whole recording to an mp4 straight away. */
    static void start(File file) {
        start(file, false, false);
    }

    /** Opens the viewer: real-time playback with a menu (Esc) for options and for starting the render. */
    static void startPreview(File file) {
        start(file, false, true);
    }

    /** Whether this clip is the one playing now (it can't be renamed or deleted then). */
    static boolean isPlaying(File file) {
        Replay r = active;
        return r != null && r.recFile.getAbsoluteFile().equals(file.getAbsoluteFile());
    }

    /** Whether a clip can be opened now: no replay running and no world loaded. */
    static boolean canOpen() {
        return active == null && Minecraft.getMinecraft().theWorld == null;
    }

    /**
     * Open from a clip list: the viewer, and closing it goes back to the list. False when it failed to start (a replay
     * or world that got there first is not a failure: nothing happens then).
     */
    static boolean openFromList(File file) {
        if (!canOpen()) {
            return true;
        }
        returnToList = true;
        startPreview(file);
        if (active == null) {
            returnToList = false;
            return false;
        }
        return true;
    }

    /** Re-renders the frames LiveCapture saved, one unblended subframe each, and reports how far they are from the live ones. */
    static void startDiff(File file) {
        start(file, true, false);
    }

    /** An output name that does not exist yet (video or PNG folder), so a render never overwrites an earlier one. */
    private static File freeOutput(File dir, String base) {
        File f = new File(dir, base + ".mp4");
        for (int n = 2; f.exists() || new File(dir, base + (n == 2 ? "" : "-" + (n - 1)) + "-frames").exists(); n++) {
            f = new File(dir, base + "-" + n + ".mp4");
        }
        return f;
    }

    /** How the last replay ended ("finished", "error", "closed", ...): read by RenderJob. */
    static volatile String lastFinish;
    /** Why the last render stopped early, for the player (the clip list shows it), else null. */
    static volatile String renderProblem;
    /** The ffmpeg output arguments were refused: the one message the player gets for it. */
    static final String REFUSED = "The render stopped: ffmpeg refused the encoder arguments";
    /** A render lifted the frame limit (renders draw as fast as they can); the player's own goes back at the end. */
    private boolean uncapped;
    /** Set when the render has to stop at the next frame (ffmpeg quit): the reason it ends with. */
    private String stopWhy;

    /**
     * Renders part of a recording into the given video (RenderJob, for the replay editor). The range is the job's own:
     * the recording's saved viewer selection is neither used nor changed. False when it could not start.
     */
    static boolean startJob(File file, double startS, double endS, File out, double speed) {
        jobSpeed = speed;
        jobOut = out;
        jobStart = startS;
        jobEnd = endS;
        try {
            start(file, false, false);
        } finally {
            jobOut = null;
        }
        return active != null;
    }

    private static File jobOut;
    private static double jobStart, jobEnd;
    /** Recorded seconds per video second for a job clip: 0.5 is slow motion at half speed, 2 is double speed. */
    private static double jobSpeed = 1;

    /** Share of the range rendered so far, 0..1. */
    double jobProgress() {
        double len = rangeEndT - rangeStartT;
        return len > 0 ? Math.max(0, Math.min(1, frameIndex * frameDur / len)) : 0;
    }

    private static void start(File file, boolean diffMode, boolean preview) {
        Minecraft mc = Minecraft.getMinecraft();
        if (active != null) {
            return;
        }
        if (mc.theWorld != null) {
            AurenderMod.LOG.warn("Leave the world first, then start a replay from the main menu.");
            return;
        }
        Replay r = null;
        try {
            Recording rec = Recording.load(file);
            String base = file.getName().replaceAll("\\.aur$", "");
            r = new Replay(rec, file, jobOut != null ? jobOut : freeOutput(Library.videosFor(file), base), diffMode, preview);
            if (jobOut != null) {
                r.range.start = Math.max(0, jobStart);
                r.range.end = jobEnd > jobStart ? jobEnd : (rec.endTime() - rec.startTime()) / 1e9;
                r.applyRange();
                // slow motion / speed: each video frame covers speed times the usual stretch of recorded time
                r.frameDur *= jobSpeed;
            }
            r.begin();
            active = r;
        } catch (Throwable t) {
            AurenderMod.LOG.error("Could not start replay", t);
            active = null;
            if (r != null && r.savedTimer != null) {
                // begin() got part of the way (the game's clock frozen, settings changed): undo it, back to the menu
                try {
                    r.finish("error");
                } catch (Throwable t2) {
                    AurenderMod.LOG.error("Could not undo the failed replay start", t2);
                }
            }
            DynamicFps.resume();
        }
    }

    static void abort() {
        Replay r = active;
        if (r != null) {
            r.finish("aborted");
        }
    }

    private static final boolean READ_WINDOW_TEST = Boolean.getBoolean("aurender.test.readWindow");

    private void begin() throws Exception {
        DynamicFps.pause();
        GameSettings gs = mc.gameSettings;
        savedView = gs.thirdPersonView;
        savedHideGui = gs.hideGUI;
        savedVsync = gs.enableVsync;
        if (savedTitle == null) {
            savedTitle = Display.getTitle();
        }
        muteGlErrorChat(true);
        if (!preview) {
            speedUpChunkBuilding(true);
        }
        // by default the replay uses your CURRENT settings, so changing render distance, resource packs or OptiFine
        // options after recording applies to the replay; the diff test needs the recorded ones. The F5 view, FOV and
        // FPS counter always come from the recording (LiveLook)
        overrodeSettings = diffMode || AurenderMod.useRecordedSettings;
        if (overrodeSettings) {
            // the settings as they were when the recording starts; with live look 3 also every change at its moment
            playerSettings = GameOptions.capture(mc, false);
            appliedSettings = rec.settings.at(rec.startTime());
            GameOptions.apply(mc, appliedSettings);
        }
        gs.hideGUI = false; // true would also hide the first-person hand
        if (RenderJob.active()) {
            RenderLook.applySettings(gs);
        }
        if (!preview) {
            uncap();
        }
        gs.enableVsync = false;
        Display.setVSyncEnabled(false);

        savedTimer = ((MinecraftAccessor) mc).aurender$getTimer();
        ((MinecraftAccessor) mc).aurender$setTimer(new FrozenTimer());

        chunks = new ChunkWait();
        Determinism.seed = rec.seed;
        Determinism.active = true;
        Inputs.reset();
        connect();
    }

    /** Builds the fake connection and joins the recorded world. Also used to restart from the beginning. */
    private void connect() {
        packetIdx = 0;
        // every start is a fresh playthrough: all recorded particles and bursts can be claimed again, and the render
        // log's particle numbers describe this playthrough only
        rec.resetClaims();
        particleStats.clear();
        particlesMatched = particlesUnmatched = emittersInjected = particlesInjected = particlesInjectFailed = 0;
        recordedContainer = null;
        ownSlots = null;
        ownSlotsLeft = 0;
        screens.reset();
        // every start is a fresh start: nothing of an earlier viewing stays in the chat or in chat mods' memory of it
        ReplayChat.reset(mc);
        net = new NetworkManager(EnumPacketDirection.CLIENTBOUND);
        channel = new EmbeddedChannel(net);
        net.setConnectionState(EnumConnectionState.PLAY);
        // Forge's patched handleJoinGame asks the connection's dispatcher for the dimension
        UUID id = rec.playerId != null ? rec.playerId : UUID.randomUUID();
        handler = new NetHandlerPlayClient(mc, null, net, new GameProfile(id, rec.playerName));
        net.setNetHandler(handler);

        // a take can start long after joining: the packets before it are applied at once, and only the last few
        // ticks before the first frame are run (enough for entities to finish gliding to their positions)
        long startRef = diffMode ? rec.startTime() : preview ? (pendingSeekT >= 0 ? (long) pendingSeekT : rec.startTime())
                : previewPlan != null ? rec.startTime() + previewPlan.firstMomentNs : rangeStartT;
        int firstTick = (int) Math.floor(rec.gameTimeAt(startRef));
        // packets older than this are applied at once; the last stretch is replayed tick by tick so that effects
        // from just before the take (hurt animations, knockback, particles) play out and fade as they did live
        int cut = Math.max(rec.joinTick, firstTick - PREROLL_TICKS);
        ticksRun = cut;
        ReplayClock.start(Minecraft.getSystemTime(), startRef, Thread.currentThread());
        if (screen == null) {
            screen = new ViewerScreen(); // one per replay: a seek back re-joins, the panel and timeline stay as they were
        }
        mc.displayGuiScreen(screen);
        // the world as it was: login, chunks, spawns (without the sounds of everything before, all at once)
        CatchUpMute.set(true);
        try {
            processPacketsByTick(cut);
        } finally {
            CatchUpMute.set(false);
        }
        AurenderMod.LOG.info("Replay started: " + rec.frameCount + " frames, " + rec.packets.size()
                + " packets, output " + outFile);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void processPackets(long upToT) {
        while (packetIdx < rec.packets.size() && rec.packets.get(packetIdx).t <= upToT) {
            Recording.Pkt p = rec.packets.get(packetIdx++);
            if (p.id == 0x3F && recorderMarker(p.data)) {
                continue;
            }
            fPackets++;
            applyRecorded(p);
        }
        drainOutbound();
    }

    int currentTick() {
        return ticksRun;
    }

    /** Decodes one recorded packet and applies it; chat mods' clocks read when it arrived live meanwhile (ReplayChat). */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void applyRecorded(Recording.Pkt p) {
        try {
            Packet packet = EnumConnectionState.PLAY.getPacket(EnumPacketDirection.CLIENTBOUND, p.id);
            if (packet == null) {
                return;
            }
            packet.readPacketData(new PacketBuffer(Unpooled.wrappedBuffer(p.data)));
            ReplayChat.packetWallMs = rec.clockMs + (p.t - rec.startTime()) / 1_000_000L;
            applyPacket(packet);
        } catch (Throwable t) {
            AurenderMod.LOG.error("Packet " + p.id + " failed in replay", t);
        } finally {
            ReplayChat.packetWallMs = -1;
        }
    }

    /** Throws away what the replayed client tried to send (there is no server), counting world actions (Inputs). */
    private void drainOutbound() {
        Object m;
        while ((m = channel.readOutbound()) != null) {
            Inputs.outbound(m);
        }
    }

    /** The replayed game made an emitter itself (from a packet): mark the matching live record as covered. */
    void emitterSeen(int tick, int entityId, int typeId) {
        for (int dt : new int[]{0, -1, 1}) {
            java.util.List<int[]> l = rec.emitters.get(tick + dt);
            if (l == null) {
                continue;
            }
            for (int[] e : l) {
                if (e[2] == 0 && e[0] == entityId && e[1] == typeId) {
                    e[2] = 1;
                    return;
                }
            }
        }
    }

    /** Recreates emitters the live game made from local input (own hits), which a replay has no input for. */
    private void injectEmitters() {
        java.util.List<int[]> l = rec.emitters.get(ticksRun);
        if (l == null || mc.theWorld == null || !(mc.effectRenderer instanceof DeterministicEffectRenderer)) {
            return;
        }
        for (int[] e : l) {
            if (e[2] != 0) {
                continue;
            }
            Entity target = mc.theWorld.getEntityByID(e[0]);
            EnumParticleTypes type = EnumParticleTypes.getParticleFromId(e[1]);
            e[2] = 1;
            if (target != null && type != null) {
                ((DeterministicEffectRenderer) mc.effectRenderer).inject(target, type);
                emittersInjected++;
            }
        }
    }

    /** Rebuilds recorded particles that no replayed spawn claimed (made live from the player's own input). */
    private void injectParticles(int upToTick) {
        if (!(mc.effectRenderer instanceof DeterministicEffectRenderer) || mc.theWorld == null) {
            return;
        }
        for (ParticleState.Rec r : rec.dueParticles(upToTick)) {
            if (!r.injectable) {
                continue;
            }
            try {
                net.minecraft.client.particle.EntityFX fx = ParticleState.rebuild(r);
                // it would have been updated once in the tick it was created, and once in each tick since
                for (int i = ticksRun - r.tick; i > 0 && !fx.isDead; i--) {
                    fx.onUpdate();
                }
                if (!fx.isDead) {
                    ((DeterministicEffectRenderer) mc.effectRenderer).injectEffect(fx);
                    particlesInjected++;
                }
            } catch (Throwable t) {
                if (particlesInjectFailed++ < 3) {
                    AurenderMod.LOG.error("Could not rebuild particle " + r.cls, t);
                }
            }
        }
    }

    /**
     * The marker before the set-slot packets of the player's own inventory click (Recorder.ownClick): which slots
     * (window, slot) they are. The game makes a hotbar item it gets by packet bounce; a click of the player's own never did.
     */
    static final String OWN_SLOTS = "aurender|own";
    /** The slots the own-click packets that follow set, {window, slot} each; null when none follow. */
    private java.util.List<int[]> ownSlots;
    private int ownSlotsLeft;

    /** A custom-payload packet: true (and handled) when it is one of the recorder's markers. */
    private boolean recorderMarker(byte[] data) {
        String channel = markerChannel(data);
        if (channel == null || !channel.startsWith("aurender|")) {
            return false;
        }
        if (OWN_SLOTS.equals(channel)) {
            ownSlots = new java.util.ArrayList<int[]>();
            int at = payloadStart(data);
            for (int i = at; i + 6 <= data.length; i += 6) {
                int window = ((data[i] & 0xFF) << 24) | ((data[i + 1] & 0xFF) << 16) | ((data[i + 2] & 0xFF) << 8) | (data[i + 3] & 0xFF);
                int slot = (short) (((data[i + 4] & 0xFF) << 8) | (data[i + 5] & 0xFF));
                ownSlots.add(new int[]{window, slot});
            }
            ownSlotsLeft = ownSlots.size();
        }
        return true; // older markers (the inventory ones) mean nothing any more
    }

    /** Where a custom-payload packet's data starts: after the channel name (VarInt length + UTF-8). */
    private static int payloadStart(byte[] data) {
        int len = 0, shift = 0, i = 0;
        while (i < data.length && i < 5) {
            int b = data[i++] & 0xFF;
            len |= (b & 0x7F) << shift;
            shift += 7;
            if ((b & 0x80) == 0) {
                break;
            }
        }
        return i + len;
    }

    /** The channel of a custom-payload packet's data, or null when it cannot be read. */
    private static String markerChannel(byte[] data) {
        // the channel name comes first: a VarInt length, then UTF-8
        int len = 0, shift = 0, i = 0;
        while (i < data.length && i < 5) {
            int b = data[i++] & 0xFF;
            len |= (b & 0x7F) << shift;
            shift += 7;
            if ((b & 0x80) == 0) {
                break;
            }
        }
        if (len < 1 || len > 32 || i + len > data.length) {
            return null;
        }
        try {
            return new String(data, i, len, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            return null;
        }
    }

    /** The container screen (chest, furnace, ...) the recorded player has open: drawn over the picture, never shown as a screen. */
    private GuiContainer recordedContainer;

    /** The recorded container if the recorded player still has it open, else null. */
    GuiContainer openRecordedContainer() {
        GuiContainer g = recordedContainer;
        return g != null && mc.thePlayer != null && mc.thePlayer.openContainer == g.inventorySlots ? g : null;
    }
    int containersOpened;

    /**
     * Applies one recorded packet. Some packets open or close a screen in the live game (open window, close window,
     * sign editor). In the replay that took the screen away from the viewer, so playback stopped until the player
     * closed it by hand. Here whatever screen was open before stays open; a container the packet opened is kept
     * aside and drawn over the picture instead (ReplayScreens, while the screen track says it is open).
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void applyPacket(Packet packet) {
        if (ownSlotsLeft > 0 && packet instanceof net.minecraft.network.play.server.S2FPacketSetSlot) {
            applyKeepingScreen(packet);
            if (--ownSlotsLeft == 0) {
                // the player moved these items themselves: no pick-up bounce on the hotbar
                for (int[] ws : ownSlots) {
                    if (ws[0] == 0 && ws[1] >= 36 && ws[1] < 45 && mc.thePlayer != null) {
                        net.minecraft.item.ItemStack st = mc.thePlayer.inventoryContainer.getSlot(ws[1]).getStack();
                        if (st != null) {
                            st.animationsToGo = 0;
                        }
                    }
                }
                ownSlots = null;
            }
            return;
        }
        applyKeepingScreen(packet);
    }

    /** Applies a packet; whatever screen the viewer has stays (see applyPacket). */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void applyKeepingScreen(Packet packet) {
        GuiScreen before = mc.currentScreen;
        // While a recorded container is open, the packet sees it as the open screen, as the live game had it: mods decide
        // by the open screen what a packet may do (betterscreens' "prevent closing screens" ignores the server's close
        // unless a container is open, so a Hypixel menu the server closed stayed drawn over the rest of the replay)
        GuiScreen live = openRecordedContainer();
        boolean swapped = live != null && !(before instanceof GuiDownloadTerrain);
        if (swapped) {
            mc.currentScreen = live;
        }
        packet.processPacket(handler);
        GuiScreen now = mc.currentScreen;
        if (swapped && now == live) {
            mc.currentScreen = before;
            return;
        }
        if (swapped && now instanceof GuiDownloadTerrain) {
            return; // a respawn: the loading-terrain screen comes and goes as in the live game (see below)
        }
        if (swapped && now == null) {
            // the container closed (as it did live); the viewer keeps its screen
            mc.currentScreen = before;
            syncMenuBlur(before);
            if (mc.inGameHasFocus) {
                mc.setIngameNotInFocus();
            }
            return;
        }
        if (!swapped && (now == before || now instanceof GuiDownloadTerrain || (before instanceof GuiDownloadTerrain && now == null))) {
            // the loading-terrain screen comes and goes as in the live game; reclaimScreen takes over once it is gone
            return;
        }
        // Also with no screen open (the packets before a clip or preview start are applied at once, before the viewer
        // has its screen back): a menu opened then became the real screen, and its recorded close put it back as
        // "the screen before", so it stayed over the whole replay and render. Whatever was open before stays.
        if (now instanceof GuiContainer) {
            recordedContainer = (GuiContainer) now;
            containersOpened++;
            if (containersOpened <= 20) {
                AurenderMod.LOG.info("[viewer] the recording opened " + now.getClass().getName() + "; drawn over the replay (tick "
                        + ticksRun + ", packet " + packetIdx + ", t " + String.format(java.util.Locale.ROOT, "%.3f", tCur / 1e9) + ")");
            }
        }
        mc.currentScreen = before;
        // the packet's displayGuiScreen also started (or ended) luka's menu blur; the screen that stays is the viewer's
        syncMenuBlur(before);
        if (mc.inGameHasFocus) {
            // closing a screen (displayGuiScreen(null)) grabbed the mouse for play
            mc.setIngameNotInFocus();
        }
    }

    private static java.lang.reflect.Method menuBlur;
    private static boolean menuBlurLooked;

    /**
     * Tells luka's menu blur (cbui GuiBlur) which screen is really open. A chest the recording opened started the blur
     * through displayGuiScreen, and it ran until the recording closed the chest: in recordings that never saved the
     * close, the whole rest of the replay was blurred.
     */
    private static void syncMenuBlur(GuiScreen screen) {
        if (!menuBlurLooked) {
            menuBlurLooked = true;
            try {
                menuBlur = Class.forName("dev.cbui.render.GuiBlur").getMethod("onScreen", GuiScreen.class);
            } catch (Throwable t) {
                menuBlur = null; // luka's menu mod is not installed
            }
        }
        if (menuBlur != null) {
            try {
                menuBlur.invoke(null, screen);
            } catch (Throwable t) {
                AurenderMod.LOG.warn("[viewer] could not reset the menu blur: " + t);
                menuBlur = null;
            }
        }
    }

    /** A recorded screen that covers the middle of the picture was drawn over this frame (the crosshair stays under it). */
    boolean coversCrosshair;

    /** Applies recorded packets that arrived while the live game had completed at most this many ticks. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private void processPacketsByTick(int maxTick) {
        int lastTick = Integer.MIN_VALUE;
        while (packetIdx < rec.packets.size() && rec.packets.get(packetIdx).tick <= maxTick) {
            Recording.Pkt p = rec.packets.get(packetIdx++);
            if (p.id == 0x3F && recorderMarker(p.data)) {
                continue;
            }
            if (p.tick != lastTick) {
                // a tick ran here live: entities that died or unloaded leave now, as they did then (EntityPurge)
                purgeEntities();
                lastTick = p.tick;
            }
            applyRecorded(p);
        }
        drainOutbound();
    }

    private void purgeEntities() {
        net.minecraft.client.multiplayer.WorldClient w = mc.theWorld;
        if (w != null) {
            final dev.aurender.mixin.WorldAccessor a = (dev.aurender.mixin.WorldAccessor) w;
            EntityPurge.run(w, a.aurender$getUnloadedEntityList(), a::aurender$onEntityRemoved);
        }
    }

    private void tickOnce() {
        // packets that arrived before this tick started were applied before it in the live game; ticks from before
        // the take have no recorded start time, so those use the tick number the packet arrived in
        long start = rec.tickStartTime(ticksRun + 1);
        if (start >= 0) {
            processPackets(start);
        } else {
            processPacketsByTick(ticksRun);
        }
        injectEmitters();
        // entities update after the player in the live tick, so they must see the player where the tick leaves it
        PlayerState next = rec.stateAt(ticksRun + 1);
        if (mc.thePlayer != null && next != null) {
            mc.thePlayer.setPosition(next.x, next.y, next.z);
            if (!LiveLook.oldBehaviour) {
                // the hand (ItemRenderer) is updated inside the tick: a hotbar switch shows on the same tick as live
                next.applyHotbar(mc.thePlayer);
            }
        }
        // Live look 2: the game's input handling runs on the recorded inputs, as it did live (mods hooked into it react),
        // which it only does with no screen open: the viewer's screen is out of the way for the tick. Not while a menu
        // of the player's is open (it reads the real keys), nor while the client's own menu has the screen.
        GuiScreen viewer = null;
        InputTrack.State inputs = null;
        GuiScreen open = mc.currentScreen;
        if (!LiveLook.oldBehaviour && !menuReleased && !rec.inputs.isEmpty()
                && (open == null || open == screen || open instanceof GuiDownloadTerrain)) {
            inputs = rec.inputs.atTickEnd(ticksRun + 1);
            if (open == screen && inputs != null) {
                viewer = screen;
                mc.currentScreen = null;
            }
        }
        long tk0 = System.nanoTime();
        Inputs.beginTick(inputs);
        if (!LiveLook.oldBehaviour) {
            // the game's clock reads when this tick ran live (vanilla's UI timers, see ReplayClock)
            ReplayClock.enter(start >= 0 ? start : shownT);
        }
        try {
            mc.runTick();
        } catch (Throwable t) {
            AurenderMod.LOG.error("Tick failed in replay", t);
            if (rlog != null && tickFailures++ < 20) {
                java.io.StringWriter sw = new java.io.StringWriter();
                t.printStackTrace(new java.io.PrintWriter(sw));
                rlog.important("TICK FAILED at tick " + ticksRun + ": " + sw.toString().replace("\r", "").replace("\n", " | "));
            }
        } finally {
            ReplayClock.exit();
            Inputs.endTick();
            if (viewer != null) {
                if (mc.currentScreen != null && mc.currentScreen != viewer) {
                    Inputs.screenLeftOpen(mc.currentScreen);
                }
                mc.currentScreen = viewer;
            }
        }
        nsTicks += System.nanoTime() - tk0;
        fTicks++;
        ticksRun++;
        screens.tick();
        applyPlayerState();
        // particles the replay did not make (the player's own hits) are rebuilt at the end of the tick they were made in,
        // as the live game showed them; waiting longer (it was 2 ticks) made them pop in half-way through their motion.
        // A late replayed spawn of the same particle then finds nothing to match and is dropped.
        injectParticles(ticksRun - 1);
        drainOutbound();
        reclaimScreen();
    }

    /** The join packet opens the download-terrain screen; take it over, but leave the viewer's own menus alone. */
    private void reclaimScreen() {
        // the loading-terrain screen closes itself when the position packet is processed, as in the live game
        if (mc.theWorld != null && mc.currentScreen == null) {
            if (menuReleased) {
                long waited = System.nanoTime() - menuReleaseT;
                if (!clientScreenSeen && waited < 3_000_000_000L) {
                    driveClientTicks();
                    return;
                }
                finishMenuRelease();
            }
            mc.displayGuiScreen(screen);
        } else if (menuReleased && mc.currentScreen != null && mc.currentScreen != screen) {
            if (!clientScreenSeen) {
                AurenderMod.LOG.info("[viewer] the client opened " + mc.currentScreen.getClass().getName());
            }
            clientScreenSeen = true;
        }
    }

    /**
     * Gives the screen back to the game for a moment so the client can react to a key it only handles with no screen
     * open (the mod menu key). Closing the client's menu returns to the viewer, at the same place and pause state.
     */
    void releaseForClientMenu() {
        if (!running || !preview || menuReleased || mc.currentScreen != screen) {
            return;
        }
        menuReleased = true;
        clientScreenSeen = false;
        menuDrove = false;
        menuWasPaused = paused;
        menuSavedPos = posNs();
        menuReleaseT = System.nanoTime();
        menuLastTick = 0;
        mc.displayGuiScreen(null);
    }

    /** The client's key handling runs inside the game's own client tick, which the viewer otherwise only runs with the replay clock. */
    private void driveClientTicks() {
        long now = System.nanoTime();
        if (now - menuLastTick < 50_000_000L) {
            return;
        }
        menuLastTick = now;
        try {
            menuDrove = true;
            mc.runTick();
        } catch (Throwable t) {
            AurenderMod.LOG.warn("[viewer] client tick while handing over input failed: " + t);
        }
    }

    private void finishMenuRelease() {
        menuReleased = false;
        if (menuDrove) {
            // the world kept ticking while the client had control: go back to where the viewer was
            paused = menuWasPaused; // the seek back keeps it through the re-join
            seekRel(menuSavedPos);
        } else if (menuWasPaused) {
            paused = true;
        }
    }

    private void applyPlayerState() {
        EntityPlayerSP p = mc.thePlayer;
        PlayerState s = rec.stateAt(ticksRun);
        if (p != null && s != null) {
            s.applyTo(p);
            if (s.hasPose) {
                return;
            }
            // a clip from before the real pose was saved: work it out from the recorded movement
            advanceLimbs();
            p.limbSwing = limbPhase;
            p.limbSwingAmount = limbAmount;
            p.prevLimbSwingAmount = limbPrevAmount;
            p.renderYawOffset = bodyYaw;
            p.prevRenderYawOffset = prevBodyYaw;
            p.rotationYawHead = s.yaw;
            p.prevRotationYawHead = s.pyaw;
        }
    }

    /**
     * The walk animation comes from how far the player moved in each tick. The replay places the player directly, so the game sees no movement
     * and the legs would stand still; this is the game's own calculation run on the recorded positions. It starts over after a seek back or a
     * jump forward, so a tick always gets the same pose however it was reached.
     */
    private void advanceLimbs() {
        if (limbTick < 0 || ticksRun < limbTick || ticksRun > limbTick + 1) {
            limbTick = 0;
            limbPhase = limbAmount = limbPrevAmount = 0f;
            PlayerState first = rec.stateAt(1);
            bodyYaw = prevBodyYaw = first == null ? 0f : first.yaw;
        }
        for (; limbTick < ticksRun; limbTick++) {
            PlayerState s = rec.stateAt(limbTick + 1);
            if (s == null) {
                continue;
            }
            double dx = s.x - s.px, dz = s.z - s.pz;
            float target = Math.min(1f, (float) Math.sqrt(dx * dx + dz * dz) * 4f);
            limbPrevAmount = limbAmount;
            limbAmount += (target - limbAmount) * 0.4f;
            limbPhase += limbAmount;
            turnBody(s, dx, dz);
        }
    }

    /** The game's body rotation on the recorded movement: the body leans toward the way the player is travelling and stays within 75 degrees of the head. */
    private static float wrapDegrees(float degrees) {
        degrees %= 360f;
        return degrees >= 180f ? degrees - 360f : degrees < -180f ? degrees + 360f : degrees;
    }

    private void turnBody(PlayerState s, double dx, double dz) {
        prevBodyYaw = bodyYaw;
        float wanted = bodyYaw;
        if (dx * dx + dz * dz > 0.0025) {
            wanted = (float) Math.toDegrees(Math.atan2(dz, dx)) - 90f;
        }
        if (s.swing > 0f) {
            wanted = s.yaw;
        }
        bodyYaw += wrapDegrees(wanted - bodyYaw) * 0.3f;
        float off = wrapDegrees(s.yaw - bodyYaw);
        off = Math.max(-75f, Math.min(75f, off));
        bodyYaw = s.yaw - off;
        if (off * off > 2500f) {
            bodyYaw += off * 0.2f;
        }
    }

    /**
     * The game reads mouse and keyboard input for the open screen only inside a client tick. The replay freezes the
     * game clock and runs ticks itself, so while paused (or in the menu) no tick runs and clicks and keys would never
     * be read. Read them here, once per displayed frame.
     */
    private void pumpInput() {
        // a mod screen that closes itself leaves no screen open: take the replay screen back so input keeps working
        reclaimScreen();
        net.minecraft.client.gui.GuiScreen s = mc.currentScreen;
        if (s != null) {
            try {
                s.handleInput();
                inputPumps++;
            } catch (Throwable t) {
                AurenderMod.LOG.error("Reading input failed", t);
            }
        }
    }

    int inputPumps;

    /** Called from the render-tick END hook, while the game framebuffer is bound. */
    void onRenderEnd() {
        if (finished) {
            return;
        }
        entryFbo = org.lwjgl.opengl.GL11.glGetInteger(0x8CA6);
        pumpInput();
        if (finished) {
            return;
        }
        if (!running) {
            // let the real render loop run a while so chunk meshes for the starting view are built
            if (mc.theWorld != null && mc.thePlayer != null && --warmup <= 0) {
                if (preview) {
                    // the viewer starts still too (see cameraKick)
                    cameraKick = 2;
                    running = true;
                    tCur = pendingSeekT >= 0 ? pendingSeekT : rec.startTime();
                    pendingSeekT = -1;
                    if (pendingPaused) {
                        paused = true;
                        pendingPaused = false;
                    }
                    lastReal = System.nanoTime();
                } else {
                    startOutput();
                }
            } else {
                reclaimScreen();
            }
            return;
        }
        if (preview) {
            previewStep();
            return;
        }
        if (diffMode) {
            diffStep();
            return;
        }
        if (stopWhy != null) {
            finish(stopWhy);
            return;
        }
        FrameGrid grid = renderGrid();
        long tEnd = grid.start(frameIndex + 1);
        boolean capped = AurenderMod.maxSeconds > 0 && frameIndex * frameDur >= AurenderMod.maxSeconds * 1e9;
        if (previewPlan != null ? frameIndex > previewPlan.frame : !grid.fits(frameIndex, rangeEndT) || capped) {
            finish("finished");
            return;
        }
        if (!windowReady()) {
            return;
        }
        boolean dry = settling();
        // The game's own off-screen framebuffer, when it uses one: the frame is drawn into it and read from it, as the
        // game does each frame. Before, the frame was drawn with whatever was bound (the window, between the game's
        // frames): fine on OpenGL, but the Vulkan renderer reads its main framebuffer for "the window", which still
        // held the game's own frame from before, so every Vulkan render ran one frame late.
        boolean gameFb = !useRt && OpenGlHelper.isFramebufferEnabled() && mc.getFramebuffer() != null
                && mc.getFramebuffer().framebufferObject > 0;
        if (useRt) {
            org.lwjgl.opengl.GL30.glBindFramebuffer(org.lwjgl.opengl.GL30.GL_FRAMEBUFFER, rtFbo);
            org.lwjgl.opengl.GL11.glViewport(0, 0, outW, outH);
        } else if (gameFb) {
            mc.getFramebuffer().bindFramebuffer(true);
        }
        long frameStart = System.nanoTime();
        fTicks = 0;
        fSettle = 0;
        fPackets = 0;
        nsTicks = 0;
        nsRender = 0;
        nsWrite = 0;
        if (acc == null) {
            // raw output: one untouched frame per 1/fps of recorded time, to be blended (or not) by other software
            renderSubframe(grid.start(frameIndex));
        } else {
            blendFrame(dry);
            // restoring the buffer bindings raises a harmless INVALID_OPERATION on setups where the game draws straight
            // into the window; clear it so the readback check below only reports real problems
            org.lwjgl.opengl.GL11.glGetError();
        }
        if (drawsCrosshairItself()) {
            try {
                CrosshairOverlay.draw();
            } catch (Throwable t) {
                if (crosshairFailures++ < 3) {
                    AurenderMod.LOG.warn("Could not draw the crosshair on the finished frame: " + t);
                }
            }
            org.lwjgl.opengl.GL11.glGetError();
        }
        if (colourPass != null && !dry) {
            // the colour grade, on the finished frame (crosshair included) just before it is read back
            colourPass.apply();
        }
        int pendingGlError = org.lwjgl.opengl.GL11.glGetError();
        if (pendingGlError != 0 && rlog != null && pendingErrors++ < 3) {
            rlog.important("frame " + frameIndex + ": GL error " + pendingGlError + " was already pending before the frame was read back (raised while drawing or blending)");
        }
        if (FRAME_MARKER) {
            // test only: a square in the corner whose red is the frame number, drawn just before the readback
            org.lwjgl.opengl.GL11.glPushAttrib(org.lwjgl.opengl.GL11.GL_ALL_ATTRIB_BITS);
            org.lwjgl.opengl.GL11.glMatrixMode(org.lwjgl.opengl.GL11.GL_PROJECTION);
            org.lwjgl.opengl.GL11.glPushMatrix();
            org.lwjgl.opengl.GL11.glLoadIdentity();
            org.lwjgl.opengl.GL11.glOrtho(0, outW, outH, 0, -1, 1);
            org.lwjgl.opengl.GL11.glMatrixMode(org.lwjgl.opengl.GL11.GL_MODELVIEW);
            org.lwjgl.opengl.GL11.glPushMatrix();
            org.lwjgl.opengl.GL11.glLoadIdentity();
            org.lwjgl.opengl.GL11.glDisable(org.lwjgl.opengl.GL11.GL_TEXTURE_2D);
            org.lwjgl.opengl.GL11.glDisable(org.lwjgl.opengl.GL11.GL_DEPTH_TEST);
            org.lwjgl.opengl.GL11.glDisable(org.lwjgl.opengl.GL11.GL_BLEND);
            org.lwjgl.opengl.GL11.glColor4f(((frameIndex * 8) % 256) / 255f, 0f, 1f, 1f);
            org.lwjgl.opengl.GL11.glBegin(org.lwjgl.opengl.GL11.GL_QUADS);
            org.lwjgl.opengl.GL11.glVertex2f(0, 0);
            org.lwjgl.opengl.GL11.glVertex2f(0, 32);
            org.lwjgl.opengl.GL11.glVertex2f(32, 32);
            org.lwjgl.opengl.GL11.glVertex2f(32, 0);
            org.lwjgl.opengl.GL11.glEnd();
            org.lwjgl.opengl.GL11.glPopMatrix();
            org.lwjgl.opengl.GL11.glMatrixMode(org.lwjgl.opengl.GL11.GL_PROJECTION);
            org.lwjgl.opengl.GL11.glPopMatrix();
            org.lwjgl.opengl.GL11.glMatrixMode(org.lwjgl.opengl.GL11.GL_MODELVIEW);
            org.lwjgl.opengl.GL11.glPopAttrib();
        }
        long wr0 = System.nanoTime();
        if (READ_WINDOW_TEST) {
            // test only: read with the window bound, as some setups leave it (checks the renderer's fallback picture)
            org.lwjgl.opengl.GL30.glBindFramebuffer(org.lwjgl.opengl.GL30.GL_FRAMEBUFFER, 0);
        }
        try {
            if (sink != null && !dry) {
                sink.writeFrame();
            }
        } catch (Exception e) {
            AurenderMod.LOG.error("Writing frame failed", e);
            if (rlog != null) {
                rlog.important("frame " + frameIndex + ": WRITING THE FRAME FAILED: " + e);
            }
            if (sink instanceof FfmpegSink) {
                // ffmpeg quit (its reason is logged as "ffmpeg: ..."): arguments it took in the small test but not at
                // this size, frame rate or file type. The render stops at the next frame instead of drawing for nothing
                AurenderMod.LOG.error("[render] " + REFUSED + " (ffmpeg stopped taking frames): " + encoderUsed);
                renderProblem = REFUSED + ".";
                stopWhy = "error: ffmpeg refused the encoder arguments";
            }
            sink = null;
        }
        nsWrite = System.nanoTime() - wr0;
        if (rlog != null && !dry) {
            logFrame(tEnd, System.nanoTime() - frameStart);
        }
        if (useRt) {
            org.lwjgl.opengl.GL30.glBindFramebuffer(org.lwjgl.opengl.GL30.GL_FRAMEBUFFER, entryFbo);
        } else if (gameFb) {
            mc.getFramebuffer().unbindFramebuffer();
        }
        if (dry) {
            return;
        }
        if (frameIndex == 0) {
            renderFirstFrameNs = System.nanoTime();
        }
        frameIndex++;
        if (frameIndex % 60 == 0) {
            double done = (frameIndex * frameDur) / (rangeEndT - rangeStartT) * 100;
            Display.setTitle(String.format("Aurender replay %.0f%%", done));
        }
    }

    /**
     * Draws the subframes this frame still needs and blends them. Each subframe is drawn once and added to every frame
     * whose window it falls in (more than one when the intensity is over 1), so the slots of the next frames carry over.
     * A settle frame (not written) starts that carry-over afresh, so nothing is added twice.
     */
    private void blendFrame(boolean dry) {
        long k = frameIndex;
        int slots = acc.slots();
        if (!blendCarried || dry) {
            for (int s = 0; s < slots; s++) {
                acc.clear(s);
            }
            nextGrid = plan.first(k);
        }
        long end = plan.end(k);
        for (long j = nextGrid; j < end; j++) {
            // the first frames of an intensity over 1 reach back before the range: those moments show its first moment
            renderSubframe((long) Math.max(rangeStartT, plan.time(j, rangeStartT, frameDur)));
            acc.capture();
            for (int m = 0; m < slots; m++) {
                float wgt = plan.weight(j, k + m);
                if (wgt > 0f) {
                    acc.addCaptured((int) ((k + m) % slots), wgt);
                }
            }
        }
        nextGrid = end;
        int slot = (int) (k % slots);
        acc.resolve(slot);
        acc.clear(slot);
        blendCarried = !dry;
    }

    /** One displayed frame of the viewer: advance the virtual clock by real time, unless paused or in a menu. */
    private void previewStep() {
        long now = System.nanoTime();
        boolean menuOpen = mc.currentScreen != screen;
        if (!paused && !menuOpen) {
            tCur += (now - lastReal);
        }
        lastReal = now;
        if (PreviewFrame.ready() && (!paused || tCur != PreviewFrame.at())) {
            PreviewFrame.clear(); // played or moved: back to the live picture
        }
        if (loopRange && range.isSet() && tCur >= rangeEndT) {
            seekRel(inNs());
            return;
        }
        if (tCur >= rec.endTime()) {
            restart(true);
            return;
        }
        renderSubframe((long) tCur);
    }

    /** Re-joins the recorded world from the start; the user's settings changes are kept. */
    private void restart(boolean asPreview) {
        preview = asPreview;
        running = false;
        warmup = AurenderMod.warmupFrames;
        frameIndex = 0;
        paused = false;
        if (channel != null) {
            channel.close();
        }
        mc.loadWorld(null);
        connect();
    }

    // ---- viewer controls, called from ViewerScreen and the render panel ----

    private static final boolean CROSSHAIR_DIAG = Boolean.getBoolean("aurender.crosshairdiag");

    /** Developer check (-Daurender.crosshairdiag): every 2 s of video the crosshair handling changes: 0 = game only, 1 = game's cancelled, 2 = cancelled and drawn here. */
    private int crosshairPhase() {
        return CROSSHAIR_DIAG ? (int) ((frameIndex / 120) % 3) : 2;
    }

    private boolean crosshairActive() {
        // the diff test runs the render path, crosshair included
        return AurenderMod.crosshairOverlay && running && !preview && !finished && !CrosshairOverlay.lunarCrosshairActive();
    }

    /** True while the game's own crosshair is cancelled for the subframes of a render. */
    boolean cancelsCrosshair() {
        return crosshairActive() && crosshairPhase() >= 1;
    }

    /** True while a render draws the crosshair once on the finished frame. */
    boolean drawsCrosshairItself() {
        return crosshairActive() && crosshairPhase() == 2;
    }

    private void applyRange() {
        if (range.isSet()) {
            rangeStartT = rec.startTime() + Math.round(range.start * 1e9);
            rangeEndT = Math.min(rec.endTime(), rec.startTime() + Math.round(range.end * 1e9));
            if (rangeEndT <= rangeStartT) {
                rangeStartT = rec.startTime();
                rangeEndT = rec.endTime();
            }
        } else {
            rangeStartT = rec.startTime();
            rangeEndT = rec.endTime();
        }
    }

    private java.util.List<KillMarks.Kill> killList;

    /** The kills the recording player got, in timeline order (found once, from the recorded chat). */
    java.util.List<KillMarks.Kill> kills() {
        if (killList == null) {
            try {
                killList = KillMarks.scan(rec);
            } catch (Throwable t) {
                AurenderMod.LOG.warn("Could not look for kills: " + t);
                killList = new java.util.ArrayList<KillMarks.Kill>();
            }
        }
        return killList;
    }

    /** Length of the recording in ns. */
    long totalNs() {
        return rec.endTime() - rec.startTime();
    }

    /** Where the viewer is, in ns from the start of the recording. */
    long posNs() {
        return (long) Math.max(0, Math.min(totalNs(), tCur - rec.startTime()));
    }

    boolean rangeActive() {
        return range.isSet();
    }

    long inNs() {
        return rangeStartT - rec.startTime();
    }

    long outNs() {
        return rangeEndT - rec.startTime();
    }

    boolean isLooping() {
        return loopRange;
    }

    void toggleLoop() {
        loopRange = !loopRange;
    }

    /** Jumps the viewer to a time (ns from the start). Going back means re-joining the recorded world and catching up. */
    void seekRel(long ns) {
        if (!running || !preview) {
            return;
        }
        double t = rec.startTime() + Math.max(0, Math.min(totalNs() - 1, ns));
        if (t != tCur) {
            PreviewFrame.clear(); // now, not after a re-join: the live picture comes back at once
        }
        if (t >= tCur) {
            tCur = t;
        } else {
            pendingSeekT = t;
            // re-joining starts the clip playing again: a paused viewer stays paused on the new spot
            pendingPaused = paused;
            restart(true);
        }
    }

    /** The render's frames: from the in point, each covering frameDur of recorded time (more or less for a speed job). */
    private FrameGrid renderGrid() {
        return new FrameGrid(rangeStartT, outFps, Math.round(frameDur * outFps));
    }

    /** Frame steps and out points follow the render's frame grid (ns from the start, from the in point if there is one). */
    private FrameGrid viewerGrid() {
        return new FrameGrid(range.isSet() ? inNs() : 0, AurenderMod.outputFps);
    }

    /** Pauses and moves one output frame back (-1) or forward (1), onto the frames the render will make. */
    void stepFrame(int dir) {
        paused = true;
        long pos = posNs();
        seekRel(dir < 0 ? viewerGrid().prev(pos) : viewerGrid().next(pos));
    }

    /** An out point that makes the frame on screen the last frame of the render (the end of that frame). */
    long outPointHere() {
        return viewerGrid().next(posNs());
    }

    private static final long MIN_RANGE_NS = 200_000_000L;

    /** Sets the first and last moment to render (ns from the start) and saves them next to the recording. */
    void setRange(long inNs, long outNs) {
        long total = totalNs();
        inNs = Math.max(0, Math.min(total - MIN_RANGE_NS, inNs));
        outNs = Math.max(inNs + MIN_RANGE_NS, Math.min(total, outNs));
        range.start = inNs / 1e9;
        range.end = outNs / 1e9;
        range.save(recFile);
        applyRange();
    }

    void clearRange() {
        range.start = range.end = -1;
        range.save(recFile);
        applyRange();
    }

    String rangeLabel() {
        return range.isSet() ? RenderRange.format(range.start) + " - " + RenderRange.format(range.end) : null;
    }

    boolean isPreview() {
        return preview;
    }

    boolean isPaused() {
        return paused;
    }

    void togglePause() {
        paused = !paused;
    }

    void restartPreview() {
        PreviewFrame.clear();
        restart(true);
    }

    /**
     * Renders the selection (or the whole recording) with the current export settings. From the viewer, the viewer
     * comes back afterwards at the same spot, paused, with the outcome in the panel (renderOutcome).
     */
    void startRender() {
        renderFromViewer = preview && running;
        if (renderFromViewer) {
            viewerT = tCur;
            viewerPaused = paused;
            // every render from the viewer is a video of its own
            outFile = freeOutput(Library.videosFor(recFile), recFile.getName().replaceAll("\\.aur$", ""));
        }
        renderedTo = null;
        renderStopped = null;
        renderSerial++;
        readRenderSettings();
        uncap();
        restart(false);
    }

    /** While Apply's render runs: which frames it draws (ticket 07); null otherwise. */
    private PreviewPlan previewPlan;

    /**
     * Apply (ticket 07): the video frame at the viewer's spot, made through the render path with the current export
     * settings (subframes, blend, colour, output size) and shown in place of the picture (PreviewFrame). The viewer
     * pauses; the paused picture stays on screen meanwhile; then the viewer is back at the same spot, paused.
     */
    void applyPreview() {
        if (!preview || !running || finished) {
            return;
        }
        paused = true;
        PreviewFrame.hold(mc.getFramebuffer());
        readRenderSettings();
        previewPlan = PreviewPlan.at(posNs(), totalNs(), range.isSet(), inNs(), outNs(), outFps, plan);
        AurenderMod.LOG.info("[preview] " + previewPlan);
        // the render counts its frames from the preview's anchor (the in point, or the start outside the cut)
        rangeStartT = rec.startTime() + previewPlan.anchorNs;
        if (!previewPlan.inCut) {
            rangeEndT = rec.endTime();
        }
        renderFromViewer = true;
        viewerT = tCur;
        viewerPaused = true;
        renderedTo = null;
        renderStopped = null;
        renderSerial++;
        uncap();
        restart(false);
    }

    /** True while Apply's render runs. */
    boolean applyingPreview() {
        return previewPlan != null;
    }

    /** A render started from the viewer goes back to the viewer afterwards, at the spot and pause state it was started from. */
    private boolean renderFromViewer;
    private double viewerT;
    private boolean viewerPaused;
    /** Counts renders, so a render's watchdog stops with its render. */
    private volatile int renderSerial;
    /** When the current render's first frame was written (ns), for the time left; 0 before. */
    private long renderFirstFrameNs;
    /** The last render from the viewer: the video (or PNG folder) it made, or why it stopped; both null when there is nothing to show. */
    private volatile File renderedTo;
    private volatile String renderStopped;

    /** Stops the render at the next frame (or now, while it is still starting); a render from the viewer goes back to it. */
    void cancelRender() {
        if (preview || finished) {
            return;
        }
        if (running) {
            stopWhy = "cancelled";
        } else {
            finish("cancelled");
        }
    }

    boolean rendering() {
        return !preview && !diffMode && !finished;
    }

    /** Seconds of render left, from the speed so far; -1 while unknown. */
    double renderSecondsLeft() {
        double p = jobProgress();
        if (renderFirstFrameNs == 0 || p < 0.01) {
            return -1;
        }
        double spent = (System.nanoTime() - renderFirstFrameNs) / 1e9;
        return spent * (1 - p) / p;
    }

    /** What the last render from the viewer made (video file or PNG folder), or null. */
    File renderedTo() {
        return renderedTo;
    }

    /** Why the last render from the viewer stopped early ("cancelled" or the problem), or null. */
    String renderStopped() {
        return renderStopped;
    }

    /**
     * The panel's "use recorded settings" switch, while the replay runs: on, the settings the recording had at this
     * moment apply (and change with it, see renderSubframe); off, the player's own come back.
     */
    void useRecordedSettings(boolean on) {
        if (diffMode || on == overrodeSettings) {
            return;
        }
        overrodeSettings = on;
        if (on) {
            playerSettings = GameOptions.capture(mc, false);
            appliedSettings = rec.settings.at((long) Math.max(rec.startTime(), shownT));
            GameOptions.apply(mc, appliedSettings);
        } else if (playerSettings != null) {
            GameOptions.apply(mc, playerSettings);
            playerSettings = null;
            appliedSettings = null;
        }
    }

    /** The game's own option screens (video, packs, shaders), from the viewer's Esc menu; Done comes back to the viewer. */
    void openOptions() {
        mc.displayGuiScreen(new net.minecraft.client.gui.GuiOptions(screen, mc.gameSettings));
    }

    /** The panel's Back: the outcome of the last render is no longer shown. */
    void clearRenderOutcome() {
        renderedTo = null;
        renderStopped = null;
    }

    ViewerScreen screen() {
        return screen;
    }

    /**
     * The picture is drawn beside the render panel (ViewerFrame): while the viewer, or a render started from it, shows
     * its own screen. Not for render jobs (no viewer), the diff test, or while the client's own menu has the screen.
     */
    boolean framed() {
        return !finished && !diffMode && !RenderJob.active() && !menuReleased && mc.currentScreen == screen;
    }

    private boolean ownDraw;

    /** True while the replay draws a frame itself (renderSubframe), as opposed to the game's own drawing. */
    boolean drawingOwnFrame() {
        return ownDraw;
    }

    /**
     * Renders draw as fast as the game can: the frame limit goes to the FPS slider's maximum, which the game reads as
     * "no limit" (260 in plain Minecraft, more where a mod widens the slider). The viewer keeps the player's own limit.
     */
    private void uncap() {
        GameSettings gs = mc.gameSettings;
        if (!uncapped) {
            savedFramerate = gs.limitFramerate;
            uncapped = true;
        }
        gs.limitFramerate = (int) GameSettings.Options.FRAMERATE_LIMIT.getValueMax();
    }

    void quit() {
        finish("closed");
    }

    private void startOutput() {
        customSize = AurenderMod.renderWidth > 0 && !preview && !diffMode;
        int w = customSize ? AurenderMod.renderWidth : mc.displayWidth;
        int h = customSize ? AurenderMod.renderHeight : mc.displayHeight;
        if (diffMode) {
            try {
                loadLiveFrames(w, h);
            } catch (Throwable t) {
                AurenderMod.LOG.error("Could not load live frames for the diff", t);
                finish("error");
                return;
            }
            running = true;
            return;
        }
        try {
            if (plan.blends()) {
                plan.weights(); // built here, so numbers too big to blend stop the render with an error, not the game
                acc = new Accumulator(w, h, plan.overlap(), plan.gamma);
                blendCarried = false;
                AurenderMod.LOG.info("[render] blending: " + plan);
                if (lukaMotionBlurOn()) {
                    setLukaMotionBlur(false);
                    motionBlurPaused = true;
                    AurenderMod.LOG.info("[render] luka Motion Blur is off for this blended render (the blending is the blur); it comes back after");
                }
            }
            try {
                colourPass = ColourPass.forRender(w, h, colourGrade);
            } catch (java.io.IOException e) {
                AurenderMod.LOG.error("[render] the LUT could not be read: " + e.getMessage());
                renderProblem = "The LUT could not be read: " + e.getMessage();
                finish("error: the LUT could not be read");
                return;
            }
            if (colourPass != null) {
                AurenderMod.LOG.info("[render] colour: " + colourGrade);
            }
            if (blurDt > 0) {
                setBlurClock(blurDt);
                AurenderMod.LOG.info("[render] luka Motion Blur runs on every frame as if the game ran at " + outFps + " fps (same strength and mode as in game)");
            }
            if (previewPlan != null) {
                sink = new PreviewSink(w, h);
            } else if (AurenderMod.exportVideo) {
                if (AurenderMod.outputPng) {
                    File dir = new File(outFile.getParentFile(), outFile.getName().replaceAll("\\.mp4$", "") + "-frames");
                    sink = new PngSink(dir, w, h, outFps);
                } else {
                    String args = Encoders.args();
                    if (!Encoders.probe(args)) {
                        AurenderMod.LOG.error("[render] " + REFUSED + ": " + args + "; ffmpeg said: " + Encoders.refusal(args));
                        renderProblem = REFUSED + ".";
                        finish("error: ffmpeg refused the encoder arguments");
                        return;
                    }
                    // H.264 level 6.2 (the top one NVENC accepts) allows about 4.18 M macroblocks per second: raw high-fps renders
                    // (e.g. 960 fps at 1080p) exceed it and NVENC fails with "Invalid Level", leaving an empty file
                    // (only the automatic line: the player's own arguments are used as typed)
                    if (AurenderMod.encoderArgs.trim().isEmpty() && args.contains("h264_nvenc") && Encoders.gpuMaxFps(args, w, h) < outFps) {
                        String hevc = Encoders.hevcGpuArgs();
                        if (hevc != null) {
                            AurenderMod.LOG.warn("[render] " + outFps + " fps at " + w + "x" + h + " is above H.264's limit; using HEVC on the GPU");
                            args = hevc;
                        }
                    }
                    // Some GPU encoders refuse frame rates above their level (about 2,000 fps at 1080p for HEVC; the NVIDIA driver
                    // tested on 2026-11-24 took 20,000 directly). A short test encode at the real size and rate decides; when it
                    // is refused, the encoder is told a rate it accepts and FfmpegSink rescales the finished file's timestamps
                    // to the real one: same frames, GPU speed
                    int encodeFps = outFps;
                    if (Encoders.isGpu(args) && !Encoders.acceptsRate(args, w, h, outFps)) {
                        encodeFps = Math.min(outFps, Encoders.gpuMaxFps(args, w, h));
                        while (encodeFps > 30 && !Encoders.acceptsRate(args, w, h, encodeFps)) {
                            encodeFps /= 2;
                        }
                        AurenderMod.LOG.warn("[render] the GPU encoder refuses " + outFps + " fps at " + w + "x" + h + "; encoding at "
                                + encodeFps + " fps, then setting the file's frame rate to " + outFps);
                    }
                    Integer testRate = Integer.getInteger("aurender.test.encodeFps"); // rig check of the rescaling path
                    if (testRate != null && testRate < outFps) {
                        encodeFps = testRate;
                    }
                    AurenderMod.LOG.info("[render] encoder arguments: " + args);
                    encoderUsed = args;
                    sink = new FfmpegSink(AurenderMod.ffmpegPath, w, h, outFps, encodeFps, args, outFile, null);
                }
            }
        } catch (Throwable t) {
            AurenderMod.LOG.error("Could not start offline renderer", t);
            finish("error");
            return;
        }
        outW = w;
        outH = h;
        // other mods leave a render alone while this is set (luka's "Limit FPS when unfocused" would throttle it to 30 fps)
        System.setProperty("luka.rendering", "true");
        if (customSize) {
            pinSize();
            // the HUD keeps its share of the picture: the GUI scale is the live one grown with the picture (LiveLook)
            java.util.Map<String, String> live = rec.settings.at(rangeStartT);
            AurenderMod.LOG.info("[render] render size " + w + "x" + h + " (window " + Display.getWidth() + "x" + Display.getHeight() + "), GUI scale "
                    + SettingsTrack.number(live, GameOptions.SCALE, 0) + " live at " + SettingsTrack.number(live, GameOptions.HEIGHT, 0) + " high -> "
                    + ScreenTrack.guiScale(SettingsTrack.number(live, GameOptions.SCALE, 2), SettingsTrack.number(live, GameOptions.HEIGHT, h), h));
        }
        try {
            String base = outFile.getName().replaceAll("\\.mp4$", "");
            rlog = new FileLog(new File(Library.logs(), (previewPlan != null ? "preview-" : "render-") + base + ".log"));
            rlog.important("Aurender " + (previewPlan != null ? "preview" : "render") + " log for " + recFile.getName()
                    + (previewPlan != null ? ": " + previewPlan : ""));
            for (String l : RenderDiag.environment(rec).split("\n")) {
                rlog.line(l);
            }
            rlog.line("encoder: " + encoderUsed);
            rlog.important("drawing target: framebuffer bound when each frame starts = " + entryFbo + ", game uses an off-screen framebuffer = "
                    + OpenGlHelper.isFramebufferEnabled() + ", game framebuffer object id=" + mc.getFramebuffer().framebufferObject
                    + " texture=" + mc.getFramebuffer().framebufferTexture);
            rlog.important("start state: " + RenderDiag.snapshot());
            createRenderTarget();
        } catch (Throwable t) {
            AurenderMod.LOG.error("Could not open the render log", t);
        }
        if (previewPlan != null) {
            frameIndex = previewPlan.firstFrame; // the frames before it are not needed (see PreviewPlan)
        }
        lastProgressNs = System.nanoTime();
        cameraKick = 2;
        settleStart = System.nanoTime();
        dryLeft = DRY_MIN;
        running = true;
        startWatchdog();
    }

    /**
     * A render that starts in the middle of a recording used to write a broken first frame (the world black, the HUD
     * drawn twice), and skins and chunks could still be loading. So before the first frame is written, frames of the
     * first moment are drawn the same way and thrown away until the world has settled: at least DRY_MIN of them and
     * SETTLE_MIN_MS, the chunk builders idle (and the Vulkan renderer's queue empty), the players' skins loaded (at most
     * SKIN_WAIT_MS: offline players never get one), and never longer than SETTLE_MAX_MS.
     */
    private static final int DRY_MIN = 3, SETTLE_MIN_MS = 500, SKIN_WAIT_MS = 4000, SETTLE_MAX_MS = 15000;
    private long settleStart;
    private int dryLeft, dryDrawn;

    /**
     * Throwaway frames left that draw from a spot 24 blocks above the camera. The Normal renderer (Argentum) works out
     * which chunks and entities are visible again only when the camera moves; when a replay's camera starts still it
     * could keep a list made while the world was arriving, and drew nothing but sky, hand and HUD for the whole render
     * (rig recording rec-20261125-183422; the Vulkan renderer and the game without Argentum drew it fine). Moving the
     * camera away and back makes it look again before the first real frame.
     */
    private int cameraKick;

    /** True while the frame about to be drawn is a throwaway one (see DRY_MIN). */
    private boolean settling() {
        if (settleStart == 0) {
            return false;
        }
        long ms = (System.nanoTime() - settleStart) / 1_000_000L;
        boolean chunksReady = chunks.idle() && chunks.vulkanPending() <= 0;
        boolean skins = skinsLoaded();
        boolean enough = dryLeft <= 0 && ms >= SETTLE_MIN_MS;
        if ((enough && chunksReady && (skins || ms >= SKIN_WAIT_MS)) || ms >= SETTLE_MAX_MS) {
            String what = "[render] world settled after " + ms + " ms and " + dryDrawn + " throwaway frames (chunks "
                    + (chunksReady ? "ready" : "still building") + ", skins " + (skins ? "loaded" : "not all loaded: " + skinsMissing()) + ")";
            AurenderMod.LOG.info(what);
            if (rlog != null) {
                rlog.important(what);
                rlog.line("  settled state: " + RenderDiag.snapshot());
            }
            settleStart = 0;
            return false;
        }
        dryLeft--;
        dryDrawn++;
        try {
            // leave the chunk builders and the skin downloads some room
            Thread.sleep(2);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return true;
    }

    /**
     * Every player in the world that has a skin to download has it (else the default skin would show in the first
     * frames). The game loads a skin only for players in the tab list, from the tab list's profile: players missing
     * there (server NPCs, often in view in lobbies) are drawn with the default skin whatever happens, and offline names
     * have no textures, so neither is waited for (waiting on them held every render's start for the full SKIN_WAIT_MS).
     */
    private boolean skinsLoaded() {
        return skinsMissing().isEmpty();
    }

    /** The names of the players whose skins can still arrive and haven't (see skinsLoaded). */
    private java.util.List<String> skinsMissing() {
        java.util.List<String> missing = new java.util.ArrayList<String>();
        if (mc.theWorld == null || handler == null) {
            return missing;
        }
        try {
            for (Object o : mc.theWorld.playerEntities) {
                if (!(o instanceof AbstractClientPlayer) || ((AbstractClientPlayer) o).hasSkin()) {
                    continue;
                }
                net.minecraft.client.network.NetworkPlayerInfo info = handler.getPlayerInfo(((AbstractClientPlayer) o).getUniqueID());
                if (info != null && info.getGameProfile().getProperties().containsKey("textures")) {
                    // the UUID's version tells real accounts (4) from server-made ones (NPCs, nicks) in the log
                    missing.add(info.getGameProfile().getName() + " (UUID v" + ((AbstractClientPlayer) o).getUniqueID().version() + ")");
                }
            }
        } catch (Throwable t) {
            missing.clear();
        }
        return missing;
    }

    /**
     * If no frame is finished for several seconds, write every thread's stack into the render log, so a hang inside the
     * game, another mod or the driver can be seen afterwards instead of guessed at.
     */
    private void startWatchdog() {
        final FileLog log = rlog;
        final int serial = renderSerial;
        if (log == null) {
            return;
        }
        Thread t = new Thread("Aurender watchdog") {
            @Override
            public void run() {
                long seen = -1;
                long since = System.nanoTime();
                int dumps = 0;
                while (Replay.active == Replay.this && renderSerial == serial && !preview && dumps < 3) {
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException e) {
                        return;
                    }
                    long now = System.nanoTime();
                    if (frameIndex != seen) {
                        seen = frameIndex;
                        since = now;
                    } else if (now - since > 8_000_000_000L) {
                        StringBuilder sb = new StringBuilder("NO FRAME FOR 8 s at frame " + seen + ", thread stacks: ");
                        for (java.util.Map.Entry<Thread, StackTraceElement[]> en : Thread.getAllStackTraces().entrySet()) {
                            String n = en.getKey().getName();
                            if (!n.equals("Client thread") && !n.startsWith("Aurender") && !n.contains("Render") && !n.contains("ffmpeg")) {
                                continue;
                            }
                            sb.append("[").append(n).append(" ").append(en.getKey().getState()).append(": ");
                            StackTraceElement[] st = en.getValue();
                            for (int i = 0; i < Math.min(st.length, 25); i++) {
                                sb.append(st[i]).append(" < ");
                            }
                            sb.append("] ");
                        }
                        log.important(sb.toString());
                        dumps++;
                        since = now;
                    }
                }
            }
        };
        t.setDaemon(true);
        t.start();
    }

    /**
     * Rendering does not depend on the window: when the player alt-tabs or minimises the game, the game keeps being
     * drawn into an off-screen buffer of the render size. The game itself reacts to a minimised window by resizing
     * its buffers to nothing, so the size is put back before every frame.
     */
    private boolean windowReady() {
        if (windowDependent && !Display.isVisible()) {
            if (!waitingForWindow) {
                waitingForWindow = true;
                windowHiddenSince = System.nanoTime();
                String m = "render PAUSED at frame " + frameIndex + ": this client draws into the game window and the window is minimised. "
                        + "Bring the game window back and the render continues by itself.";
                AurenderMod.LOG.warn("[render] " + m);
                if (rlog != null) {
                    rlog.important(m);
                }
            }
            Display.setTitle("Aurender render PAUSED - bring this window back (frame " + frameIndex + ")");
            windowStableFrames = 0;
            return false;
        }
        if (waitingForWindow) {
            if (++windowStableFrames < 6) {
                return false;
            }
            waitingForWindow = false;
            String m = String.format("render RESUMED at frame %d after %.1f s paused", frameIndex, (System.nanoTime() - windowHiddenSince) / 1e9);
            AurenderMod.LOG.info("[render] " + m);
            if (rlog != null) {
                rlog.important(m);
            }
            prevHash = Long.MIN_VALUE;
            identicalRun = 0;
        }
        if (mc.displayWidth != outW || mc.displayHeight != outH) {
            pinSize();
        }
        boolean hidden = !Display.isVisible() || !Display.isActive();
        if (hidden && !hiddenLogged) {
            hiddenLogged = true;
            diagNext = true;
            String m = "frame " + frameIndex + ": the window is hidden or in the background (visible=" + Display.isVisible()
                    + ", active=" + Display.isActive() + "), rendering carries on off-screen";
            AurenderMod.LOG.info("[render] " + m);
            if (rlog != null) {
                rlog.important(m);
            }
        } else if (!hidden && hiddenLogged) {
            hiddenLogged = false;
            if (rlog != null) {
                rlog.important("frame " + frameIndex + ": window back in the foreground");
            }
        }
        return true;
    }

    /** Puts the game's view of the window size back to the render size (what a normal window resize does). */
    private void pinSize() {
        try {
            ((MinecraftAccessor) mc).aurender$resize(outW, outH);
            if (pinnedResizes++ < 3 && rlog != null) {
                rlog.important("frame " + frameIndex + ": window size was " + Display.getWidth() + "x" + Display.getHeight()
                        + ", game size set back to " + outW + "x" + outH);
            }
        } catch (Throwable t) {
            if (pinnedResizes++ < 3) {
                AurenderMod.LOG.warn("Could not set the render size back: " + t);
            }
            mc.displayWidth = outW;
            mc.displayHeight = outH;
        }
    }

    /** A colour + depth/stencil target of the render size, for games that draw straight into the window. */
    private void createRenderTarget() {
        useRt = false;
        if (OpenGlHelper.isFramebufferEnabled() || preview || diffMode) {
            return;
        }
        // Prefer the game's own off-screen framebuffer (what most setups use anyway): some clients redraw into the
        // window whatever buffer is bound, and a hidden window has nothing to draw into.
        if (!OpenGlHelper.framebufferSupported && rlog != null) {
            rlog.important("the graphics driver reports no framebuffer support, drawing into the window");
        }
        if (OpenGlHelper.framebufferSupported) {
            try {
                savedFboEnable = mc.gameSettings.fboEnable;
                mc.gameSettings.fboEnable = true;
                pinSize();
                if (rlog != null) {
                    rlog.important("tried switching the game framebuffers on: fboEnable was " + savedFboEnable + ", now enabled="
                            + OpenGlHelper.isFramebufferEnabled() + ", game framebuffer id=" + mc.getFramebuffer().framebufferObject
                            + " " + mc.getFramebuffer().framebufferWidth + "x" + mc.getFramebuffer().framebufferHeight);
                }
                if (OpenGlHelper.isFramebufferEnabled() && mc.getFramebuffer().framebufferObject > 0) {
                    if (rlog != null) {
                        rlog.important("game framebuffers were off; switched them on for this render (game framebuffer id="
                                + mc.getFramebuffer().framebufferObject + " " + mc.getFramebuffer().framebufferWidth + "x" + mc.getFramebuffer().framebufferHeight + ")");
                    }
                    AurenderMod.LOG.info("[render] game framebuffers switched on for the render");
                    return;
                }
            } catch (Throwable t) {
                AurenderMod.LOG.warn("[render] could not switch the game framebuffers on: " + t);
                if (rlog != null) {
                    rlog.important("could not switch the game framebuffers on: " + t);
                }
            }
            mc.gameSettings.fboEnable = savedFboEnable;
            savedFboEnable = null;
            try {
                pinSize();
            } catch (Throwable ignored) {
                // keep going with the window as the target
            }
        }
        try {
            int prev = org.lwjgl.opengl.GL11.glGetInteger(0x8CA6);
            rtTex = org.lwjgl.opengl.GL11.glGenTextures();
            org.lwjgl.opengl.GL11.glBindTexture(org.lwjgl.opengl.GL11.GL_TEXTURE_2D, rtTex);
            org.lwjgl.opengl.GL11.glTexParameteri(org.lwjgl.opengl.GL11.GL_TEXTURE_2D, org.lwjgl.opengl.GL11.GL_TEXTURE_MIN_FILTER, org.lwjgl.opengl.GL11.GL_NEAREST);
            org.lwjgl.opengl.GL11.glTexParameteri(org.lwjgl.opengl.GL11.GL_TEXTURE_2D, org.lwjgl.opengl.GL11.GL_TEXTURE_MAG_FILTER, org.lwjgl.opengl.GL11.GL_NEAREST);
            org.lwjgl.opengl.GL11.glTexImage2D(org.lwjgl.opengl.GL11.GL_TEXTURE_2D, 0, org.lwjgl.opengl.GL11.GL_RGBA8, outW, outH, 0,
                    org.lwjgl.opengl.GL11.GL_RGBA, org.lwjgl.opengl.GL11.GL_UNSIGNED_BYTE, (java.nio.ByteBuffer) null);
            rtDepth = org.lwjgl.opengl.GL30.glGenRenderbuffers();
            org.lwjgl.opengl.GL30.glBindRenderbuffer(org.lwjgl.opengl.GL30.GL_RENDERBUFFER, rtDepth);
            org.lwjgl.opengl.GL30.glRenderbufferStorage(org.lwjgl.opengl.GL30.GL_RENDERBUFFER, org.lwjgl.opengl.GL30.GL_DEPTH24_STENCIL8, outW, outH);
            rtFbo = org.lwjgl.opengl.GL30.glGenFramebuffers();
            org.lwjgl.opengl.GL30.glBindFramebuffer(org.lwjgl.opengl.GL30.GL_FRAMEBUFFER, rtFbo);
            org.lwjgl.opengl.GL30.glFramebufferTexture2D(org.lwjgl.opengl.GL30.GL_FRAMEBUFFER, org.lwjgl.opengl.GL30.GL_COLOR_ATTACHMENT0,
                    org.lwjgl.opengl.GL11.GL_TEXTURE_2D, rtTex, 0);
            org.lwjgl.opengl.GL30.glFramebufferRenderbuffer(org.lwjgl.opengl.GL30.GL_FRAMEBUFFER, org.lwjgl.opengl.GL30.GL_DEPTH_STENCIL_ATTACHMENT,
                    org.lwjgl.opengl.GL30.GL_RENDERBUFFER, rtDepth);
            int status = org.lwjgl.opengl.GL30.glCheckFramebufferStatus(org.lwjgl.opengl.GL30.GL_FRAMEBUFFER);
            org.lwjgl.opengl.GL30.glBindFramebuffer(org.lwjgl.opengl.GL30.GL_FRAMEBUFFER, prev);
            useRt = status == org.lwjgl.opengl.GL30.GL_FRAMEBUFFER_COMPLETE;
            if (!useRt) {
                AurenderMod.LOG.warn("[render] off-screen render target incomplete (status " + status + "), drawing into the window");
                deleteRenderTarget();
            }
            org.lwjgl.opengl.GL11.glGetError();
        } catch (Throwable t) {
            AurenderMod.LOG.warn("[render] could not create an off-screen render target: " + t);
            useRt = false;
            deleteRenderTarget();
        }
    }

    /** Which framebuffers are bound and where the viewport is, plus the centre pixel the game just drew (for the render log). */
    private String glState() {
        try {
            java.nio.IntBuffer vp = org.lwjgl.BufferUtils.createIntBuffer(16);
            org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL11.GL_VIEWPORT, vp);
            int draw = org.lwjgl.opengl.GL11.glGetInteger(0x8CA6);
            int read = org.lwjgl.opengl.GL11.glGetInteger(0x8CAA);
            int pack = org.lwjgl.opengl.GL11.glGetInteger(0x88ED);
            String px = "n/a";
            if (pack == 0) {
                java.nio.ByteBuffer b = org.lwjgl.BufferUtils.createByteBuffer(16);
                org.lwjgl.opengl.GL11.glReadPixels(outW / 2, outH / 2, 1, 1, org.lwjgl.opengl.GL11.GL_RGB, org.lwjgl.opengl.GL11.GL_UNSIGNED_BYTE, b);
                px = (b.get(0) & 255) + "," + (b.get(1) & 255) + "," + (b.get(2) & 255);
            }
            org.lwjgl.opengl.GL11.glGetError();
            return "drawFbo=" + draw + " readFbo=" + read + " (private target=" + rtFbo + " used=" + useRt + ", game framebuffer id="
                    + mc.getFramebuffer().framebufferObject + " " + mc.getFramebuffer().framebufferWidth + "x" + mc.getFramebuffer().framebufferHeight
                    + ", framebuffers enabled=" + OpenGlHelper.isFramebufferEnabled() + ") viewport=" + vp.get(0) + "," + vp.get(1) + "," + vp.get(2) + "," + vp.get(3)
                    + " display=" + mc.displayWidth + "x" + mc.displayHeight + " centrePixel=" + px;
        } catch (Throwable t) {
            return "glState failed: " + t;
        }
    }

    private void deleteRenderTarget() {
        try {
            if (rtFbo != 0) {
                org.lwjgl.opengl.GL30.glDeleteFramebuffers(rtFbo);
            }
            if (rtDepth != 0) {
                org.lwjgl.opengl.GL30.glDeleteRenderbuffers(rtDepth);
            }
            if (rtTex != 0) {
                org.lwjgl.opengl.GL11.glDeleteTextures(rtTex);
            }
        } catch (Throwable ignored) {
            // context may be gone
        }
        rtFbo = rtDepth = rtTex = 0;
    }

    /** Logs one finished output frame: freezes, slow frames, window changes and periodic progress. */
    private void logFrame(double tEnd, long wallNs) {
        long h = sink != null ? sink.lastHash() : 0;
        int glErr = sink != null ? sink.lastGlError() : 0;
        if (glErr != 0) {
            rlog.important("frame " + frameIndex + ": GL ERROR " + glErr + " while reading the frame back | " + RenderDiag.snapshot());
        }
        net.minecraft.client.shader.Framebuffer fb = mc.getFramebuffer();
        boolean windowOk = fb.framebufferWidth == outW && fb.framebufferHeight == outH;
        if (!windowOk && !windowWarned) {
            windowWarned = true;
            rlog.important("frame " + frameIndex + ": WINDOW CHANGED (framebuffer " + fb.framebufferWidth + "x" + fb.framebufferHeight
                    + ", started at " + outW + "x" + outH + ", visible=" + Display.isVisible() + ") | " + RenderDiag.snapshot());
        } else if (windowOk && windowWarned) {
            windowWarned = false;
            rlog.important("frame " + frameIndex + ": window back to normal");
        }
        int freezeMin = Math.max(10, outFps / 2); // half a second: shorter stills are just a still scene
        if (sink != null && h == prevHash) {
            identicalRun++;
            if (identicalRun == freezeMin) {
                String m = "FREEZE START: frame " + frameIndex + " is identical to the previous " + freezeMin + " (half a second or more; a real freeze lasts seconds) | virtual t=" + String.format("%.3f", (tEnd - rec.startTime()) / 1e9)
                        + "s g=" + String.format("%.3f", rec.gameTimeAt((long) tEnd)) + " ticksRun=" + ticksRun + " | " + RenderDiag.snapshot();
                rlog.important(m);
                AurenderMod.LOG.warn("[render] " + m);
            } else if (identicalRun > freezeMin && identicalRun % 480 == 0) {
                rlog.important("still frozen after " + identicalRun + " identical frames (frame " + frameIndex + ") | " + RenderDiag.snapshot());
            }
        } else {
            if (identicalRun >= freezeMin) {
                String m = "FREEZE END: " + identicalRun + " identical frames, picture changes again at frame " + frameIndex;
                rlog.important(m);
                AurenderMod.LOG.warn("[render] " + m);
            }
            identicalRun = 0;
        }
        prevHash = h;
        sumFrameNs += wallNs;
        sumRenderNs += nsRender;
        sumWriteNs += nsWrite;
        sumTicksNs += nsTicks;
        sumWaitNs += sink != null ? sink.lastWaitNs() : 0;
        double wallMs = wallNs / 1e6;
        if (wallMs > 150) {
            rlog.important(String.format("SLOW FRAME %d: %.0f ms (ticks %.0f ms for %d ticks, render %.0f ms incl. %d extra draws waiting for chunks, write %.0f ms, %d packets) | chunks: %s | %s",
                    frameIndex, wallMs, nsTicks / 1e6, fTicks, nsRender / 1e6, fSettle, nsWrite / 1e6, fPackets, chunks.describe(), RenderDiag.snapshot()));
        }
        if (frameIndex - lastProgressFrame >= 240) {
            long now = System.nanoTime();
            rlog.line(String.format("progress: frame %d, video %.2fs of %.2fs, %.0f frames/s, g=%.2f ticksRun=%d, last frame: %d ticks %d packets %d extra draws",
                    frameIndex, frameIndex * frameDur / 1e9, (rangeEndT - rangeStartT) / 1e9,
                    (frameIndex - lastProgressFrame) / ((now - lastProgressNs) / 1e9), rec.gameTimeAt((long) tEnd), ticksRun, fTicks, fPackets, fSettle));
            rlog.line("  world: " + RenderDiag.snapshot());
            diagNext = true;
            long n = Math.max(1, frameIndex - lastProgressFrame);
            rlog.line(String.format("  average per frame: total %.2f ms = render %.2f + ticks %.2f + readback/queue %.2f (of which waiting for ffmpeg %.2f) + other %.2f",
                    sumFrameNs / 1e6 / n, sumRenderNs / 1e6 / n, sumTicksNs / 1e6 / n, sumWriteNs / 1e6 / n, sumWaitNs / 1e6 / n,
                    (sumFrameNs - sumRenderNs - sumTicksNs - sumWriteNs) / 1e6 / n));
            sumFrameNs = sumRenderNs = sumWriteNs = sumTicksNs = sumWaitNs = 0;
            lastProgressNs = now;
            lastProgressFrame = frameIndex;
        }
    }

    private void renderSubframe(long t) {
        shownT = t;
        double g = rec.gameTimeAt(t);
        int target = (int) Math.floor(g);
        if (target - ticksRun > CATCH_UP_TICKS) {
            // fast-forwarding (the ticks before the first frame, a jump): only the last tick is heard
            CatchUpMute.set(true);
            try {
                while (ticksRun < target - 1) {
                    tickOnce();
                }
            } finally {
                CatchUpMute.set(false);
            }
        }
        while (ticksRun < target) {
            tickOnce();
        }
        processPackets(rec.packetCutoff(t));
        float partial = (float) (g - target);
        lastPartial = partial;
        EntityPlayerSP p = mc.thePlayer;
        if (p != null) {
            p.rotationYaw = p.prevRotationYaw = rec.yawAt(t);
            p.rotationPitch = p.prevRotationPitch = rec.pitchAt(t);
        }
        shownLook = rec.look.isEmpty() ? null : rec.look.at(t);
        shownInput = rec.inputs.isEmpty() ? null : rec.inputs.at(t);
        shownScreen = rec.screens.at(t);
        shownMouse = rec.screens.mouseAt(t);
        shownSettings = rec.settings.at(t);
        if (overrodeSettings && !LiveLook.oldBehaviour && shownSettings != appliedSettings) {
            // "use recorded settings": a setting changed mid-game changes here at its moment
            appliedSettings = shownSettings;
            GameOptions.apply(mc, shownSettings);
        }
        if (ReplayClock.newlyTripped()) {
            AurenderMod.LOG.warn("[viewer] a frame waited over 2 s on the game's clock; it runs on real time for the rest of this replay");
            if (rlog != null) {
                rlog.important("frame " + frameIndex + ": the game's clock is on real time from here (a frame waited on it for over 2 s)");
            }
        }
        Timer timer = ((MinecraftAccessor) mc).aurender$getTimer();
        timer.renderPartialTicks = partial;
        mc.ingameGUI.prevVignetteBrightness = rec.vignetteAt(t);
        if (RenderJob.active()) {
            RenderLook.applyWorld(mc);
        }
        // chunk meshes build on other threads: draw until none were pending at the start of the last draw
        boolean idleBefore = chunks.idle();
        long rd0 = System.nanoTime();
        // throwaway frames before the first one: the camera visits a spot 24 blocks up and comes back (see cameraKick)
        net.minecraft.entity.Entity kicked = cameraKick > 0 ? mc.getRenderViewEntity() : null;
        if (kicked != null) {
            kicked.posY += 24;
            kicked.prevPosY += 24;
            kicked.lastTickPosY += 24;
        }
        try {
            ownDraw = true;
            mc.entityRenderer.updateCameraAndRender(partial, System.nanoTime());
        } finally {
            ownDraw = false;
            if (kicked != null) {
                kicked.posY -= 24;
                kicked.prevPosY -= 24;
                kicked.lastTickPosY -= 24;
                cameraKick--;
            }
        }
        if (useRt && drawChecks < 5) {
            drawChecks++;
            if (org.lwjgl.opengl.GL11.glGetInteger(0x8CA6) != rtFbo && !windowDependent) {
                windowDependent = true;
                if (rlog != null) {
                    rlog.important("frame " + frameIndex + ": this client draws straight into the game window; the render will wait while the window is minimised");
                }
            }
        }
        if (diagNext && rlog != null) {
            diagNext = false;
            rlog.important("frame " + frameIndex + ": after the game drew: " + glState());
        }
        if (!preview) {
            // The draw queued whatever chunk meshes were missing. Instead of redrawing the whole frame until they
            // are done, give the builders time and upload their results, then draw once more.
            for (int round = 0; round < 6 && !(idleBefore && chunks.idle()); round++) {
                long deadline = System.nanoTime() + 3_000_000_000L;
                int pumps = 0;
                while (!chunks.idle() && System.nanoTime() < deadline) {
                    mc.renderGlobal.updateChunks(System.nanoTime() + 3_000_000L);
                    fSettle++;
                    if (chunks.stalled()) {
                        break; // nothing is being built and the list is stuck: the timeout handling below takes over
                    }
                    if (++pumps > 3) {
                        try {
                            Thread.sleep(1);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                    if (pumps == 1500 && rlog != null) {
                        rlog.important("frame " + frameIndex + ": still waiting for chunk builders after 1500 polls | " + chunks.describe());
                    }
                }
                if (!chunks.idle()) {
                    // the builders did not settle within the deadline: waiting longer per frame would stall the render
                    if (rlog != null) {
                        rlog.important("frame " + frameIndex + ": chunk list did not settle, not waiting for the chunk list any more in this render | " + chunks.describe());
                    }
                    if (rlog != null && !probed) {
                        probed = true;
                        rlog.important("frame " + frameIndex + ": " + chunks.probe());
                    }
                    chunks.giveUp();
                }
                idleBefore = chunks.idle();
                mc.entityRenderer.updateCameraAndRender(partial, System.nanoTime());
            }
        }
        if (!preview && chunks.vulkanPending() >= 0) {
            if (!vulkanNoted && rlog != null) {
                vulkanNoted = true;
                rlog.important("frame " + frameIndex + ": Vulkan renderer: each frame waits until the terrain in view is built");
            }
            // Vulkan builds terrain while frames are drawn: each draw schedules the sections in view and its own threads
            // build them. Draw until nothing is being built and no new section got finished, twice in a row, then the
            // picture is complete; one more draw makes sure the last finished sections are in it
            long deadline = System.nanoTime() + 2_000_000_000L;
            int quiet = 0, draws = 0, building, lastCompiled = vulkanCompiledAfter; // what the last frame's wait ended on
            int firstCompiled = -1;
            String why = "settled";
            while ((building = chunks.vulkanPending()) >= 0 && quiet < 2 && System.nanoTime() < deadline) {
                int compiled = chunks.vulkanCompiled();
                if (firstCompiled < 0) {
                    firstCompiled = compiled;
                }
                if (building == 0 && compiled == lastCompiled) {
                    quiet++;
                } else {
                    quiet = 0;
                    if (building > 0 && chunks.vulkanStalled(building)) {
                        why = "stuck";
                        break;
                    }
                }
                lastCompiled = compiled;
                if (quiet >= 2) {
                    break;
                }
                mc.entityRenderer.updateCameraAndRender(partial, System.nanoTime());
                draws++;
                fSettle++;
            }
            vulkanCompiledAfter = chunks.vulkanCompiled();
            if (frameIndex < 5 && rlog != null) {
                rlog.line("frame " + frameIndex + ": Vulkan terrain wait: " + draws + " extra draws, sections finished " + firstCompiled + " -> "
                        + chunks.vulkanCompiled() + ", queued in view distance " + chunks.vulkanQueued() + ", "
                        + (System.nanoTime() >= deadline ? "2 s limit" : why));
            }
            if (quiet < 2 && System.nanoTime() >= deadline) {
                boolean off = chunks.vulkanTimedOut();
                if (rlog != null) {
                    rlog.important("frame " + frameIndex + ": Vulkan terrain still building after 2 s"
                            + (off ? "; not waiting for it any more in this render" : ""));
                }
            }
        }
        nsRender += System.nanoTime() - rd0;
    }

    private void loadLiveFrames(int w, int h) throws java.io.IOException {
        liveIn = new LiveCapture.Reader(recFile);
        if (liveIn.w != w || liveIn.h != h) {
            liveIn.close();
            throw new java.io.IOException("Window is " + w + "x" + h + " but live frames are "
                    + liveIn.w + "x" + liveIn.h + ": run the diff with the same window size");
        }
        // the self-test's "before" diff keeps its own log, to compare frame by frame with the one after
        diff = new FrameDiff(Library.logs(), recFile.getName().replaceAll("\\.aur$", "") + (LiveLook.oldBehaviour ? ".before" : ""), w, h);
        lastDiff = null;
        AurenderMod.LOG.info("Diff: comparing the saved live frames of " + recFile.getName());
    }

    /**
     * One saved live frame: the replay draws the recorded frame with the same time, and the frames around it (see
     * FrameDiff.OFFSETS), each as one unblended subframe, the way a render draws it, and compares.
     */
    private void diffStep() {
        LiveCapture.Sample live;
        try {
            live = liveIn.next();
        } catch (java.io.IOException e) {
            AurenderMod.LOG.error("Reading live frames failed", e);
            finish("error");
            return;
        }
        if (live == null) {
            logProbeSummary();
            lastDiff = diff.finish();
            for (String line : lastDiff.summary.split("\n")) {
                AurenderMod.LOG.info("DIFF RESULT: " + line);
            }
            finish("diff finished");
            return;
        }
        int k = rec.frameIndexOf(live.t);
        if (k < 0) {
            diff.notInRecording();
            return;
        }
        FrameDiff.Shot[] shots = new FrameDiff.Shot[2 * FrameDiff.OFFSETS + 1];
        FrameDiff.Truth used = null;
        boolean gameFb = OpenGlHelper.isFramebufferEnabled() && mc.getFramebuffer() != null && mc.getFramebuffer().framebufferObject > 0;
        for (int o = -FrameDiff.OFFSETS; o <= FrameDiff.OFFSETS; o++) {
            int i = k + o;
            if (i < 0 || i >= rec.frameCount || rec.frameT[i] < diffLastT) {
                continue;
            }
            if (gameFb) {
                mc.getFramebuffer().bindFramebuffer(true);
            }
            LiveCapture.armReplay();
            renderSubframe(rec.frameT[i]);
            diffLastT = rec.frameT[i];
            if (drawsCrosshairItself()) {
                CrosshairOverlay.draw();
            }
            byte[] full = LiveCapture.readFramebuffer(liveIn.w, liveIn.h);
            byte[] world = LiveCapture.takeReplayWorld();
            shots[o + FrameDiff.OFFSETS] = new FrameDiff.Shot(world != null ? world : full, full);
            if (o == 0) {
                used = LiveLook.truthNow();
                logProbeMismatch(k);
            }
            if (gameFb) {
                mc.getFramebuffer().unbindFramebuffer();
            }
        }
        if (used == null) {
            diff.notInRecording();
            return;
        }
        diff.add(live.t, (live.t - rec.startTime()) / 1e9, live.shot, live.truth, shots, used);
    }

    private final int[] probeCounts = new int[Probe.SIZE];
    private final int[] probeLiveNonzero = new int[Probe.SIZE];
    private final int[] probeShown = new int[Probe.SIZE];
    private int probeFrames;

    /** Counts, per field, the frames whose camera / opponent state differs from the live game, and prints a few examples. */
    private void logProbeMismatch(int k) {
        double[] now = Probe.capture(lastPartial);
        probeFrames++;
        for (int i = 0; i < Probe.SIZE; i++) {
            double live = rec.frameProbe[k * Probe.SIZE + i];
            double tol = i == 3 || i == 4 ? 0.01 : 0.002;
            if (live != 0) {
                probeLiveNonzero[i]++;
            }
            if (Math.abs(live - now[i]) > tol) {
                probeCounts[i]++;
                if (i == 24 && probeShown[i] < 6) {
                    String liveCls = "?", nowCls = "?";
                    for (String key : rec.particles.keySet()) {
                        String c = key.split("[|]")[1];
                        if ((double) c.hashCode() == live) {
                            liveCls = c;
                        }
                        if ((double) c.hashCode() == now[i]) {
                            nowCls = c;
                        }
                    }
                    AurenderMod.LOG.info("PROBE nearest particle class at frame " + k + ": live=" + liveCls + " replay=" + nowCls);
                }
                if (probeShown[i]++ < 3) {
                    AurenderMod.LOG.info(String.format(java.util.Locale.ROOT,
                            "PROBE %s frame %d (ticksRun %d, g %.3f): live=%.4f replay=%.4f",
                            Probe.NAMES[i], k, ticksRun, rec.frameG[k], live, now[i]));
                }
            }
        }
    }

    /** Called for every particle the replayed game creates: restore the recorded random values if there is a match. */
    boolean particle(net.minecraft.client.particle.EntityFX fx) throws IllegalAccessException {
        ParticleState.Rec r = null;
        for (int dt : new int[]{0, -1, 1}) {
            // ambient potion swirls pick their spot from the player's own random stream, which a replay cannot
            // reproduce, so they get a wide search; everything else spawns at a precise place
            double radius = fx instanceof net.minecraft.client.particle.EntitySpellParticleFX ? 2.5 : 0.6;
            r = rec.takeParticle(ticksRun + dt, fx.getClass().getName(), fx.posX, fx.posY, fx.posZ, radius);
            if (r != null) {
                break;
            }
        }
        int[] stat = particleStats.get(fx.getClass().getSimpleName());
        if (stat == null) {
            stat = new int[2];
            particleStats.put(fx.getClass().getSimpleName(), stat);
        }
        stat[r == null ? 1 : 0]++;
        if (r == null) {
            if (particlesUnmatched++ < 0) {
                String cls = fx.getClass().getName();
                StringBuilder near = new StringBuilder();
                for (String k : rec.particles.keySet()) {
                    String[] parts = k.split("[|]");
                    if (parts[1].equals(cls) && Math.abs(Integer.parseInt(parts[0]) - ticksRun) <= 2 && near.length() < 300) {
                        near.append(' ').append(k.replace(cls, "C"));
                    }
                }
                AurenderMod.LOG.info("PARTICLE UNMATCHED " + ParticleState.key(ticksRun, fx).replace(cls, "C") + " near:" + near);
            }
            // the recording is the authority for particle types it contains: an unclaimed replay spawn is a random
            // extra, and the real ones that the replay failed to make are rebuilt from the recording
            String c = fx.getClass().getName();
            return !(rec.classSeen.contains(c) && !rec.nonInjectable.contains(c));
        }
        particlesMatched++;
        ParticleState.apply(r, fx);
        ParticleState.reseed(fx, r.seed);
        return true;
    }

    /** Particle bookkeeping of a render, written to the render log: what the recording had and what the replay made of it. */
    private void logParticleSummary() {
        if (rlog == null) {
            return;
        }
        int recorded = 0, injectable = 0;
        java.util.TreeMap<String, int[]> byClass = new java.util.TreeMap<String, int[]>();
        for (java.util.Map.Entry<String, java.util.ArrayList<ParticleState.Rec>> e : rec.particles.entrySet()) {
            String cls = e.getKey().split("[|]")[1];
            cls = cls.substring(cls.lastIndexOf('.') + 1);
            int[] c = byClass.get(cls);
            if (c == null) {
                c = new int[2];
                byClass.put(cls, c);
            }
            c[0] += e.getValue().size();
            for (ParticleState.Rec r : e.getValue()) {
                recorded++;
                if (r.injectable) {
                    injectable++;
                    c[1]++;
                }
            }
        }
        rlog.important("PARTICLES in the recording not yet claimed at the end: " + recorded + " (" + injectable + " can be rebuilt); by class (count/rebuildable): "
                + describe(byClass));
        rlog.important("PARTICLES replay: matched with a recorded one=" + particlesMatched + ", spawned with no recorded match=" + particlesUnmatched
                + ", rebuilt from the recording=" + particlesInjected + ", rebuild failed=" + particlesInjectFailed
                + ", emitters injected=" + emittersInjected + ", particle setting=" + mc.gameSettings.particleSetting
                + ", effect renderer=" + mc.effectRenderer.getClass().getSimpleName());
        for (java.util.Map.Entry<String, int[]> e : particleStats.entrySet()) {
            rlog.line("  spawned " + e.getKey() + ": matched=" + e.getValue()[0] + " unmatched=" + e.getValue()[1]);
        }
    }

    private static String describe(java.util.Map<String, int[]> m) {
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<String, int[]> e : m.entrySet()) {
            sb.append(e.getKey()).append('=').append(e.getValue()[0]).append('/').append(e.getValue()[1]).append(' ');
        }
        return sb.toString();
    }

    private void logProbeSummary() {
        AurenderMod.LOG.info("PARTICLES matched=" + particlesMatched + " unmatched=" + particlesUnmatched
                + " emittersInjected=" + emittersInjected + " particlesRebuilt=" + particlesInjected
                + " rebuildFailed=" + particlesInjectFailed);
        int emitTotal = 0, emitConsumed = 0;
        for (java.util.List<int[]> l : rec.emitters.values()) {
            for (int[] e : l) {
                emitTotal++;
                emitConsumed += e[2];
            }
        }
        AurenderMod.LOG.info("EMITTERS recorded=" + emitTotal + " consumed(seen or injected)=" + emitConsumed);
        java.util.TreeMap<String, Integer> recorded = new java.util.TreeMap<String, Integer>();
        for (java.util.Map.Entry<String, java.util.ArrayList<ParticleState.Rec>> e : rec.particles.entrySet()) {
            String cls = e.getKey().split("[|]")[1];
            cls = cls.substring(cls.lastIndexOf('.') + 1);
            Integer c = recorded.get(cls);
            recorded.put(cls, (c == null ? 0 : c) + e.getValue().size());
        }
        AurenderMod.LOG.info("PARTICLES left unclaimed in recording (by class, after replay): " + recorded);
        for (java.util.Map.Entry<String, int[]> e : particleStats.entrySet()) {
            AurenderMod.LOG.info("PARTICLE CLASS " + e.getKey() + " matched=" + e.getValue()[0] + " unmatched=" + e.getValue()[1]);
        }
        StringBuilder sb = new StringBuilder("PROBE SUMMARY over " + probeFrames + " frames, mismatches:");
        for (int i = 0; i < Probe.SIZE; i++) {
            sb.append(' ').append(Probe.NAMES[i]).append('=').append(probeCounts[i]);
        }
        AurenderMod.LOG.info(sb.toString());
        AurenderMod.LOG.info("PROBE live frames where the value was non-zero: pHurt=" + probeLiveNonzero[12]
                + " zHurt=" + probeLiveNonzero[10] + " using(blocking)=" + probeLiveNonzero[18] + " of " + probeFrames);
    }

    /**
     * OptiFine prints "OpenGL Error" lines into the chat when the game's own drawing raises one. They would end up in
     * the video, and the render log already records GL errors, so they are switched off while rendering.
     */
    private void speedUpChunkBuilding(boolean on) {
        try {
            java.lang.reflect.Field f = GameSettings.class.getField("ofChunkUpdates");
            if (on) {
                savedChunkUpdates = f.getInt(mc.gameSettings);
                f.setInt(mc.gameSettings, 5);
            } else if (savedChunkUpdates != null) {
                f.setInt(mc.gameSettings, savedChunkUpdates);
            }
        } catch (Throwable ignored) {
            // OptiFine not installed: vanilla has no such limit
        }
    }

    private void muteGlErrorChat(boolean mute) {
        try {
            java.lang.reflect.Field f = GameSettings.class.getField("ofShowGlErrors");
            if (mute) {
                savedShowGlErrors = f.getBoolean(mc.gameSettings);
                f.setBoolean(mc.gameSettings, false);
            } else if (savedShowGlErrors != null) {
                f.setBoolean(mc.gameSettings, savedShowGlErrors);
            }
        } catch (Throwable ignored) {
            // OptiFine not installed
        }
    }

    /**
     * The render's own ending: its video is closed (and gets its sound), the blending, render target, frame limit and
     * render size go back. Nothing happens for the viewer or the diff test.
     */
    private void endRender(String why) {
        if (blurDt > 0) {
            setBlurClock(0);
            blurDt = 0;
        }
        if (motionBlurPaused) {
            motionBlurPaused = false;
            setLukaMotionBlur(true);
            AurenderMod.LOG.info("[render] luka Motion Blur is back on");
        }
        if (!preview && !diffMode) {
            try {
                logParticleSummary();
            } catch (Throwable t) {
                AurenderMod.LOG.warn("Could not write the particle summary: " + t);
            }
        }
        if (rlog != null) {
            rlog.important("render " + why + " after " + frameIndex + " frames");
            rlog.close();
            rlog = null;
        }
        if (sink != null) {
            sink.close();
            if ("cancelled".equals(why) && !(sink instanceof PreviewSink)) {
                // the player stopped it: the part made so far is not kept
                ClipFiles.deleteOutput(outFile, sink instanceof PngSink);
            } else if (sink instanceof FfmpegSink) {
                // the finished video gets the recording's sound (none: nothing happens). Render jobs wait for it,
                // since the clips are joined next; a render from the menus gets it in the background
                SoundMux.afterRender(outFile, recFile, (rangeStartT - rec.startTime()) / 1e9, frameDur * outFps / 1e9, audio,
                        RenderJob.active());
            }
            sink = null;
        }
        if (acc != null) {
            acc.delete();
            acc = null;
        }
        if (colourPass != null) {
            colourPass.delete();
            colourPass = null;
        }
        deleteRenderTarget();
        if (savedFboEnable != null) {
            mc.gameSettings.fboEnable = savedFboEnable;
            try {
                mc.getFramebuffer().deleteFramebuffer();
                ((MinecraftAccessor) mc).aurender$resize(Math.max(1, Display.getWidth()), Math.max(1, Display.getHeight()));
            } catch (Throwable t) {
                AurenderMod.LOG.warn("Could not restore the game framebuffer setting: " + t);
            }
            savedFboEnable = null;
        }
        if (uncapped) {
            mc.gameSettings.limitFramerate = savedFramerate;
            uncapped = false;
        }
        System.clearProperty("luka.rendering");
        if (customSize) {
            customSize = false;
            try {
                ((MinecraftAccessor) mc).aurender$resize(Math.max(1, Display.getWidth()), Math.max(1, Display.getHeight()));
            } catch (Throwable t) {
                AurenderMod.LOG.warn("Could not set the game back to the window size: " + t);
            }
        }
        Display.setTitle(savedTitle != null ? savedTitle : "Minecraft 1.8.9");
    }

    /** A render from the viewer ended: back to the viewer where it was started, paused there, with the outcome in the panel. */
    private void backToViewer(String why) {
        boolean made = why.startsWith("finished") && frameIndex > 0;
        PreviewPlan shown = previewPlan;
        byte[] previewPx = null;
        int pw = 0, ph = 0;
        if (shown != null) {
            made = why.startsWith("finished") && frameIndex > shown.frame && sink instanceof PreviewSink && ((PreviewSink) sink).last() != null;
            if (made) {
                previewPx = ((PreviewSink) sink).last();
                pw = ((PreviewSink) sink).width();
                ph = ((PreviewSink) sink).height();
            }
        }
        endRender(why);
        lastFinish = why;
        AurenderMod.LOG.info((shown != null ? "Preview " : "Render ") + why + " after " + frameIndex + " frames, back to the viewer");
        if (shown != null) {
            previewPlan = null;
            applyRange(); // the preview's render counted from its own anchor
            if (made) {
                PreviewFrame.show(previewPx, pw, ph, viewerT, shown.frame, shown.inCut);
            } else {
                PreviewFrame.clear();
                renderStopped = "cancelled".equals(why) ? null : renderProblem != null ? renderProblem : "The preview stopped: " + why;
            }
        } else if (made) {
            renderedTo = AurenderMod.outputPng
                    ? new File(outFile.getParentFile(), outFile.getName().replaceAll("\\.mp4$", "") + "-frames") : outFile;
        } else {
            renderStopped = "cancelled".equals(why) ? null : renderProblem != null ? renderProblem : "The render stopped: " + why;
        }
        renderProblem = null;
        stopWhy = null;
        renderFromViewer = false;
        renderFirstFrameNs = 0;
        pendingSeekT = viewerT;
        pendingPaused = viewerPaused;
        restart(true);
    }

    private void finish(String why) {
        if (finished) {
            return;
        }
        if (renderFromViewer && !preview && !diffMode && !"closed".equals(why) && !"aborted".equals(why)) {
            backToViewer(why);
            return;
        }
        endRender(why);
        finished = true;
        active = null;
        PreviewFrame.clear();
        ViewerFrame.release();
        if (screen != null) {
            screen.disposeRetainedScene();
        }
        LiveLook.replayEnded();
        Inputs.endTick();
        // keys the viewer passed on to the key bindings (see ViewerScreen) are not pressed in the game that comes back
        KeyBinding.unPressAllKeys();
        lastFinish = why;
        Determinism.active = false;
        DynamicFps.resume();
        AurenderMod.LOG.info("Replay " + why + " after " + frameIndex + " frames");
        if (liveIn != null) {
            liveIn.close();
        }
        ((MinecraftAccessor) mc).aurender$setTimer(savedTimer);
        GameSettings gs = mc.gameSettings;
        gs.thirdPersonView = savedView;
        ReplayClock.stop();
        if (overrodeSettings && playerSettings != null) {
            GameOptions.apply(mc, playerSettings);
            playerSettings = null;
        }
        muteGlErrorChat(false);
        speedUpChunkBuilding(false);
        gs.hideGUI = savedHideGui;
        gs.enableVsync = savedVsync;
        Display.setVSyncEnabled(savedVsync);
        if (channel != null) {
            channel.close();
        }
        mc.loadWorld(null);
        if (returnToList) {
            returnToList = false;
            AurenderConfig.reopenOn(recFile);
        } else {
            mc.displayGuiScreen(new GuiMainMenu());
        }
    }
}
