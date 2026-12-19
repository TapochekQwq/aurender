package dev.aurender;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.particle.EffectRenderer;
import net.minecraft.network.NetworkManager;
import net.minecraft.entity.Entity;
import net.minecraft.world.World;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.lwjgl.input.Keyboard;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Properties;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Fabric/Ornithe entrypoint and guarded bridge used by the mixin platform hooks. */
public final class AurenderMod implements ClientModInitializer {
    public static final String MOD_ID = "aurender";
    static final Logger LOG = LogManager.getLogger("Aurender");

    static int gpuQp = 17;
    static boolean crosshairOverlay = true;
    static int clientMenuKey = Keyboard.KEY_RSHIFT;
    static volatile long lastBeat;
    static int outputFps = 60;
    /** Frames drawn per output frame when blending (subframe fps = output fps x subframes). */
    static int subframes = 32;
    /** Intensity of the in-mod frame blending: how many output frame intervals each frame's subframes span (above 0). */
    static double shutter = 0.5;
    /** How the subframes of one frame are weighted (BlendPlan.WEIGHTINGS, or BlendPlan.CUSTOM: {@link #customWeights}). */
    static String weighting = "equal";
    /** The player's own weighting numbers, like "1 2 4 2 1" (used when the weighting is custom). */
    static String customWeights = "1 2 4 2 1";
    /** Gamma of the blend, on Interpolini's scale: 1 = plain average (the default), 2.2 = the look Aurender had before (BlendPlan). */
    static double blendGamma = BlendPlan.GAMMA;
    /** Which sound tracks go into a video, at what volume, mixed or separate (the render panel's Audio section). */
    static AudioMix audio = AudioMix.DEFAULT;
    /** The colour grade of a video: brightness, contrast, saturation, hue and a LUT (the render panel's Color section). */
    static ColourGrade colour = ColourGrade.DEFAULT;
    static int warmupFrames = 60;
    static boolean exportVideo = true;
    static boolean blend = true;
    static boolean outputPng;
    static int maxSeconds;
    /** A recording stops and saves itself after this many minutes (a forgotten one can't fill the disk); 0 = never. */
    static int maxRecordMinutes = 60;
    static boolean useRecordedSettings;
    static boolean asyncReadback = true;
    static boolean disableVignette;
    static boolean autoRecord;
    /** At the max recording length, keep recording and keep only the last max length instead of stopping. */
    static boolean rollingRecording;
    /** Every world change ends the recording and starts the next one. */
    static boolean autoSplit = true;
    /** Recordings Aurender started by itself that are shorter than this are thrown away. */
    static int minGameSeconds = 60;
    /** The camera is saved at most this often per second while recording (0 = every frame); renders blend between. */
    static int cameraRate = 480;
    /** Keep the last replay length of play ready for the save-replay key. Off until the player turns it on. */
    static boolean replayBuffer;
    static int replaySeconds = 20;
    /** The sound when a replay is saved (ReplaySounds.NAMES), and the volume of it and of the failure sound (0-100). */
    static String savedSound = "pling";
    static int soundVolume = 50;
    static boolean showIndicator = true;
    /** The hide switches (settings page, Hide tab): parts of the screen left out of the viewer and of videos. */
    static boolean hideHud, hideHand, hideCrosshair, hideChat, hideScoreboard, hideNametags, hideTabList, hideMenus, hideCursor;
    /** Setting name to hide switch, in page order. */
    static final String[] HIDE_SETTINGS = {"hideHud", "hideHand", "hideCrosshair", "hideChat", "hideScoreboard", "hideNametags", "hideTabList",
            "hideMenus", "hideCursor"};
    static boolean captureLive = Boolean.getBoolean("aurender.diff");
    /** captureLive: a live frame is saved for the diff test this often (ms). */
    static int liveEveryMs = 100;
    static String ffmpegPath = "ffmpeg";
    /** The cursor drawn over replayed screens: empty = the desktop's, else a .png or Xcursor file (CursorImage). */
    static String cursorFile = "";
    /** The render menu's encoder row: the ffmpeg output arguments of every render; empty = automatic (Encoders.autoArgs). */
    static String encoderArgs = "";
    /** Linux VAAPI render node for AMD/Intel GPU encoding; empty = the first /dev/dri/renderD* there is. */
    static String vaapiDevice = "";
    /** Recordings and replays get the game's sound (SoundCapture): four tracks, the mic one only with recordMic. */
    static boolean recordSound = true;
    static boolean recordMic = true;
    /** Windows: programs (exe names, comma separated) whose sound goes on the second track, next to the game's own. */
    static String soundPrograms = "";
    /** Render size; 0 = the game window's size. Set in the replay menu (presets or typed), kept in aurender.properties. */
    static int renderWidth, renderHeight;

    // The start/stop recording keys are OneConfig keybinds on the settings page (AurenderConfig).

    private static final java.util.Map<String, Integer> PROBLEMS = new java.util.HashMap<String, Integer>();
    private static boolean effectRendererWarned;
    /** Work for the end of the next client tick (see {@link #nextTick}). */
    private static final ConcurrentLinkedQueue<Runnable> NEXT_TICK = new ConcurrentLinkedQueue<Runnable>();

    /**
     * Runs {@code r} at the end of the next client tick, or at the start of the next frame if that comes first (the
     * viewer runs no client ticks of its own), outside any screen's input handling: for actions that swap the screen
     * or load a world from a OneConfig click (Compose would otherwise still be dispatching on the old screen).
     */
    static void nextTick(Runnable r) {
        NEXT_TICK.add(r);
    }

    private static void runQueued() {
        for (Runnable r; (r = NEXT_TICK.poll()) != null; ) {
            try {
                r.run();
            } catch (Throwable t) {
                problem("next tick", t);
            }
        }
    }

    @Override
    public void onInitializeClient() {
        try {
            loadTestSettings();
            loadConfig();
            deleteStaleTemps();
            Encoders.autoArgsIfKnown(); // finds the automatic encoder line in the background, so the render menu can show it
            if (SelfTest.enabled()) {
                selfTest = new SelfTest();
            }
            LOG.info("Aurender initialized");
        } catch (Throwable t) {
            problem("initialize", t);
        }
    }

    static void problem(String where, Throwable t) {
        Integer n = PROBLEMS.get(where);
        n = n == null ? 1 : n + 1;
        PROBLEMS.put(where, n);
        if (n <= 3) {
            LOG.error("Aurender error in " + where + " (occurrence " + n + "), carrying on", t);
        }
        if (n == 1 && where.startsWith("onRender") && Replay.active != null) {
            try {
                Replay.abort();
            } catch (Throwable ignored) {
            }
        }
    }

    public static void onLoginSuccess(NetworkManager manager) {
        try {
            Recorder.start(manager);
        } catch (Throwable t) {
            problem("onConnect", t);
        }
    }

    /**
     * While a replay is shown or rendered: the frame rate the player had when it was recorded, at the moment being shown
     * (luka's FPS counter shows this instead of the replay's own drawing speed). -1 otherwise.
     */
    public static int replayFps() {
        try {
            return Replay.recordedFps();
        } catch (Throwable notReady) {
            return -1;
        }
    }

    /**
     * The clock for the enchantment shine: the recorded time while a replay is shown or rendered, the game's wall clock
     * otherwise. Vanilla scrolls the shine by {@code Minecraft.getSystemTime()}, which in a render runs at the render's
     * speed instead of the video's, so at high frame rates the shine raced and jumped. luka's cbui uses this too.
     */
    public static long glintMillis() {
        long t;
        try {
            t = Replay.shownMillis();
        } catch (Throwable notReady) {
            t = -1;
        }
        return t >= 0 ? t : net.minecraft.client.Minecraft.getSystemTime();
    }

    public static void onDisconnect(NetworkManager manager) {
        try {
            Recorder.stop(manager);
        } catch (Throwable t) {
            problem("onDisconnect", t);
        }
    }

    /**
     * Inside the client's own place / break / use (PlayerControllerMP), where it changes blocks before the server
     * says so. Client thread only; reset every tick in case an exception skipped the end.
     */
    private static int predicting;

    public static void predicting(boolean start) {
        predicting = Math.max(0, predicting + (start ? 1 : -1));
    }

    /** A block changed in the client's world: recorded when the client did it itself (see {@link #predicting}). */
    public static void onClientBlockSet(World world, net.minecraft.util.BlockPos pos) {
        try {
            Recorder r = Recorder.active;
            if (predicting > 0 && r != null) {
                r.predictedBlock(world, pos);
            }
        } catch (Throwable t) {
            problem("onClientBlockSet", t);
        }
    }

    /** A block's crack changed in the client's world (the player's own mining is only ever drawn by the client). */
    public static void onBreakProgress(int breakerId, net.minecraft.util.BlockPos pos, int progress) {
        try {
            Recorder r = Recorder.active;
            if (r != null) {
                r.breakProgress(breakerId, pos, progress);
            }
        } catch (Throwable t) {
            problem("onBreakProgress", t);
        }
    }

    public static void onClientTickStart() {
        try {
            predicting = 0;
            lastBeat = System.nanoTime();
            Recorder recorder = Recorder.active;
            if (recorder != null) {
                recorder.onTickStart();
            }
        } catch (Throwable t) {
            problem("onClientTickStart", t);
        }
    }

    public static void onClientTickEnd() {
        try {
            lastBeat = System.nanoTime();
            if (selfTest != null) {
                selfTest.onTick();
            }
            RenderJob.tick();
            RenderServer.tick();
            runQueued();
            Minecraft mc = Minecraft.getMinecraft();
            mainMenuKey(mc);
            if (mc.effectRenderer != null && !(mc.effectRenderer instanceof DeterministicEffectRenderer)) {
                if (mc.effectRenderer.getClass() == EffectRenderer.class) {
                    mc.effectRenderer = new DeterministicEffectRenderer(mc.theWorld, mc.getTextureManager());
                } else if (!effectRendererWarned) {
                    effectRendererWarned = true;
                    LOG.warn("Another mod replaced the particle renderer; particle matching is disabled");
                }
            }
            Recorder recorder = Recorder.active;
            if (recorder != null) {
                recorder.onTick();
            }
        } catch (Throwable t) {
            problem("onClientTickEnd", t);
        }
    }

    private static boolean menuKeyWasDown;

    /** In the game's main menu, the client menu key (Right Shift) opens the OneConfig menu. */
    private static void mainMenuKey(Minecraft mc) {
        boolean down = mc.currentScreen instanceof net.minecraft.client.gui.GuiMainMenu && Keyboard.isKeyDown(clientMenuKey);
        boolean pressed = down && !menuKeyWasDown;
        menuKeyWasDown = down;
        if (pressed) {
            try {
                org.polyfrost.oneconfig.api.ui.v1.OneConfigUI.open();
            } catch (Throwable t) {
                problem("main menu key", t);
            }
        }
    }

    /** The loading screen is about to be drawn: the window exists (minimised at once for Linux renders). */
    public static void onSplashScreen() {
        HiddenWindow.poll();
    }

    public static void onRenderStart() {
        HiddenWindow.poll();
        runQueued();
        try {
            if (selfTest != null) {
                selfTest.onRenderStart();
            }
            lastBeat = System.nanoTime();
            Recorder recorder = Recorder.active;
            if (recorder != null) {
                recorder.onRenderStart();
            }
        } catch (Throwable t) {
            problem("onRenderStart", t);
        }
    }

    public static void onRenderEnd(float partialTick) {
        try {
            lastBeat = System.nanoTime();
            Recorder recorder = Recorder.active;
            if (recorder != null) {
                recorder.onFrame(partialTick);
            }
            Replay replay = Replay.active;
            if (replay != null) {
                replay.onRenderEnd();
            }
        } catch (Throwable t) {
            problem("onRenderEnd", t);
        }
    }

    public static void renderIndicator() {
        RecIndicator.render();
    }


    private static long lastCrosshairProbe;

    /** Replay diagnostics: once a second, whether the game asked to draw the crosshair and what it answered. */
    public static void probeCrosshair(boolean visible) {
        try {
            if (Replay.active == null) return;
            long now = System.currentTimeMillis();
            if (now - lastCrosshairProbe < 1000) return;
            lastCrosshairProbe = now;
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getMinecraft();
            LOG.info("[crosshair-probe] showCrosshair=" + visible + " screen=" + (mc.currentScreen == null ? "none" : mc.currentScreen.getClass().getName())
                    + " thirdPerson=" + mc.gameSettings.thirdPersonView + " hideGUI=" + mc.gameSettings.hideGUI
                    + " spectator=" + (mc.playerController != null && mc.playerController.isSpectator()));
        } catch (Throwable ignored) {
        }
    }

    // ---- live look 3: the client's own inventory clicks ----

    private static net.minecraft.item.ItemStack[] clickBefore;

    /** PlayerControllerMP#windowClick starts (never in a replay: the sandbox cancels it first): the slots as they are. */
    public static void windowClickStart(net.minecraft.entity.player.EntityPlayer player) {
        clickBefore = null;
        try {
            if (Recorder.active == null || Replay.active != null || player == null || player.openContainer == null) {
                return;
            }
            java.util.List<net.minecraft.inventory.Slot> slots = player.openContainer.inventorySlots;
            clickBefore = new net.minecraft.item.ItemStack[slots.size()];
            for (int i = 0; i < clickBefore.length; i++) {
                clickBefore[i] = net.minecraft.item.ItemStack.copyItemStack(slots.get(i).getStack());
            }
        } catch (Throwable t) {
            problem("windowClickStart", t);
        }
    }

    /** The click is done in the client: what it changed goes into the recording (Recorder.ownClick). */
    public static void windowClickEnd(int windowId, net.minecraft.entity.player.EntityPlayer player) {
        net.minecraft.item.ItemStack[] before = clickBefore;
        clickBefore = null;
        Recorder r = Recorder.active;
        if (before == null || r == null || player == null) {
            return;
        }
        try {
            r.ownClick(windowId, player.openContainer, before, player.inventory.getItemStack());
        } catch (Throwable t) {
            problem("windowClickEnd", t);
        }
    }

    /** The options file is not written now: a replay has the recorded settings in, or the self-test plays its script. */
    public static boolean keepOptionsFile() {
        return GameOptions.applying || LiveLookScript.running || (Replay.active != null && Replay.active.hasRecordedSettings());
    }

    public static boolean shouldCancelCrosshair() {
        return CrosshairOverlay.shouldCancelVanilla() || lookHides("crosshair");
    }

    /**
     * The replay being drawn (viewer or render) leaves this out (hud, hand, crosshair, chat, scoreboard, nametags,
     * tablist): by the hide switches on the settings page, or a replay editor render's own (RenderLook). Never in the
     * self-test's diff, which measures the replay with everything drawn.
     */
    public static boolean lookHides(String what) {
        Replay r = Replay.active;
        if (r == null || r.isDiff()) {
            return false;
        }
        switch (what) {
            case "hud":
                if (hideHud) return true;
                break;
            case "hand":
                if (hideHand) return true;
                break;
            case "crosshair":
                if (hideCrosshair) return true;
                break;
            case "chat":
                if (hideChat) return true;
                break;
            case "scoreboard":
                if (hideScoreboard) return true;
                break;
            case "nametags":
                if (hideNametags) return true;
                break;
            case "tablist":
                return hideTabList;
            case "menus":
                return hideMenus;
            case "cursor":
                return hideCursor;
            default:
                return false;
        }
        if (!RenderJob.active()) {
            return false;
        }
        switch (what) {
            case "hud":
                return RenderLook.hideHud;
            case "hand":
                return RenderLook.hideHand;
            case "crosshair":
                return RenderLook.hideCrosshair;
            case "chat":
                return RenderLook.hideChat;
            case "scoreboard":
                return RenderLook.hideScoreboard;
            case "nametags":
                return RenderLook.hideNametags;
            default:
                return false;
        }
    }

    /** Aurender switched Dynamic FPS off (for a replay or a test): its "disabled" notice is not drawn. */
    public static boolean dynamicFpsPausedByAurender() {
        return DynamicFps.pausedByUs();
    }

    /** This game is a replay editor render (it must not save the player's options). */
    public static boolean inRenderJob() {
        return RenderJob.active();
    }

    public static void onEntityJoined(Entity entity, World world) {
        Determinism.onEntityJoin(entity, world);
    }

    public static void onWorldLoaded(World world) {
        Determinism.onWorldLoad(world);
    }

    private static void deleteStaleTemps() {
        File[] files = Library.root().listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.getName().startsWith(".") && file.getName().endsWith(".tmp") && !file.delete()) {
                    file.deleteOnExit();
                }
            }
        }
    }

    static SelfTest selfTest;

    /** Developer hook: <gameDir>/aurender/selftest.properties becomes system properties for the automated checks. */
    private static void loadTestSettings() {
        File f = new File(FabricLoader.getInstance().getGameDir().toFile(), MOD_ID + "/selftest.properties");
        if (!f.isFile()) {
            return;
        }
        try (FileInputStream in = new FileInputStream(f)) {
            Properties p = new Properties();
            p.load(in);
            for (String k : p.stringPropertyNames()) {
                System.setProperty(k, p.getProperty(k));
            }
            LOG.info("Loaded " + p.size() + " test settings from " + f.getName());
        } catch (Exception e) {
            LOG.warn("Could not read " + f, e);
        }
    }

    private static void loadConfig() {
        File file = FabricLoader.getInstance().getConfigDir().resolve(MOD_ID + ".properties").toFile();
        Properties p = new Properties();
        if (file.isFile()) {
            try (FileInputStream in = new FileInputStream(file)) {
                p.load(in);
            } catch (Exception e) {
                LOG.warn("Could not read " + file, e);
            }
        }
        outputFps = integer(p, "outputFps", outputFps, 1, Integer.MAX_VALUE);
        if (p.containsKey("subframesPerFrame")) {
            subframes = integer(p, "subframesPerFrame", subframes, 1, Integer.MAX_VALUE);
            shutter = positive(p, "shutter", shutter);
        } else if (p.containsKey("subframes")) {
            // before the render revamp (ticket 04) "subframes" was the number blended: the same render in the new terms
            int blended = integer(p, "subframes", 16, 1, Integer.MAX_VALUE);
            double old = decimal(p, "shutter", shutter);
            subframes = BlendPlan.drawnFromOld(blended, old);
            shutter = BlendPlan.intensityFromOld(blended, old);
        }
        p.remove("subframes");
        weighting = BlendPlan.normalizeName(p.getProperty("weighting", weighting));
        customWeights = p.getProperty("customWeights", customWeights).trim();
        double g = decimal(p, "gamma", blendGamma);
        blendGamma = BlendPlan.usableGamma(g) ? g : blendGamma;
        // the earlier keys held the old default (2.2) the file was given, never a choice: gamma starts at 1 now
        p.remove("blendGamma"); // the first ticket-04 build's scale (1 = 2.2), never released
        p.remove("blendingGamma"); // 7baf66a, default 2.2
        audio = AudioMix.load(p, audio);
        colour = ColourGrade.load(p, colour);
        warmupFrames = integer(p, "warmupFrames", warmupFrames, 0, 1000);
        maxSeconds = integer(p, "maxSeconds", maxSeconds, 0, 100000);
        maxRecordMinutes = integer(p, "maxRecordMinutes", maxRecordMinutes, 0, 1440);
        gpuQp = integer(p, "gpuQuality", gpuQp, 1, 51);
        liveEveryMs = integer(p, "liveEveryMs", liveEveryMs, 1, Integer.MAX_VALUE);
        p.remove("liveStride");
        exportVideo = bool(p, "exportVideo", exportVideo);
        blend = bool(p, "blend", blend);
        outputPng = bool(p, "outputPng", outputPng);
        useRecordedSettings = bool(p, "useRecordedSettings", useRecordedSettings);
        asyncReadback = bool(p, "asyncReadback", asyncReadback);
        autoRecord = bool(p, "autoRecord", autoRecord);
        rollingRecording = bool(p, "rollingRecording", rollingRecording);
        autoSplit = bool(p, "autoSplit", autoSplit);
        minGameSeconds = integer(p, "minGameSeconds", minGameSeconds, 0, Integer.MAX_VALUE);
        cameraRate = integer(p, "cameraRate", cameraRate, 0, Integer.MAX_VALUE);
        replayBuffer = bool(p, "replayBuffer", replayBuffer);
        replaySeconds = integer(p, "replaySeconds", replaySeconds, 1, Integer.MAX_VALUE);
        savedSound = ReplaySounds.nameAt(ReplaySounds.indexOf(p.getProperty("savedSound", savedSound)));
        soundVolume = integer(p, "soundVolume", soundVolume, 0, 100);
        crosshairOverlay = bool(p, "crosshairOverlay", crosshairOverlay);
        showIndicator = bool(p, "showIndicator", showIndicator);
        // "Show containers" (before live look 3) became the hide switch "Menus"
        if (p.containsKey("showContainers")) {
            if (!p.containsKey("hideMenus")) {
                hideMenus = !bool(p, "showContainers", true);
            }
            p.remove("showContainers");
        }
        for (String h : HIDE_SETTINGS) {
            setHide(h, bool(p, h, hide(h)));
        }
        disableVignette = bool(p, "disableVignette", disableVignette);
        // the file keeps the player's own value: -Daurender.diff (a self-test switch) turns it on for this run only
        boolean captureInFile = bool(p, "captureLive", false);
        captureLive = captureInFile || Boolean.getBoolean("aurender.diff");
        ffmpegPath = p.getProperty("ffmpegPath", ffmpegPath);
        cursorFile = p.getProperty("cursorFile", cursorFile);
        // one encoder row since export-enc-args: the old blended and raw rows become it (their built-in defaults mean
        // automatic), and the old Auto/CPU/GPU choice and the lossless default are no longer read
        // (only once: a config without rawEncoderArgs is already the new one, and a typed old default stays typed)
        encoderArgs = p.containsKey("rawEncoderArgs") ? Encoders.migrate(p.getProperty("encoderArgs"), p.getProperty("rawEncoderArgs"))
                : p.getProperty("encoderArgs", encoderArgs).trim();
        String devArgs = System.getProperty("aurender.encoderArgs");
        if (devArgs != null) {
            encoderArgs = devArgs.replace('~', ' ').trim();
        }
        for (String gone : new String[]{"rawEncoderArgs", "encoder", "hevcLossless"}) {
            p.remove(gone);
        }
        vaapiDevice = p.getProperty("vaapiDevice", vaapiDevice);
        recordSound = bool(p, "recordSound", recordSound);
        recordMic = bool(p, "recordMic", recordMic);
        soundPrograms = p.getProperty("soundPrograms", soundPrograms);
        // the OBS link of step 3b is gone (Aurender records the sound itself); its settings go from the file too
        for (String gone : new String[]{"obsEnabled", "obsPort", "obsPassword", "obsDriveRecordings"}) {
            p.remove(gone);
        }
        renderWidth = integer(p, "renderWidth", 0, 0, 7680) / 2 * 2;
        renderHeight = integer(p, "renderHeight", 0, 0, 4320) / 2 * 2;
        if (renderWidth < 16 || renderHeight < 16) {
            renderWidth = renderHeight = 0;
        }

        p.setProperty("outputFps", Integer.toString(outputFps));
        p.setProperty("subframesPerFrame", Integer.toString(subframes));
        p.setProperty("shutter", Double.toString(shutter));
        p.setProperty("weighting", weighting);
        p.setProperty("customWeights", customWeights);
        p.setProperty("gamma", Double.toString(blendGamma));
        audio.store(p);
        colour.store(p);
        p.setProperty("warmupFrames", Integer.toString(warmupFrames));
        p.setProperty("maxSeconds", Integer.toString(maxSeconds));
        p.setProperty("maxRecordMinutes", Integer.toString(maxRecordMinutes));
        p.setProperty("gpuQuality", Integer.toString(gpuQp));
        p.setProperty("liveEveryMs", Integer.toString(liveEveryMs));
        p.setProperty("exportVideo", Boolean.toString(exportVideo));
        p.setProperty("blend", Boolean.toString(blend));
        p.setProperty("outputPng", Boolean.toString(outputPng));
        p.setProperty("useRecordedSettings", Boolean.toString(useRecordedSettings));
        p.setProperty("asyncReadback", Boolean.toString(asyncReadback));
        p.setProperty("autoRecord", Boolean.toString(autoRecord));
        p.setProperty("rollingRecording", Boolean.toString(rollingRecording));
        p.setProperty("autoSplit", Boolean.toString(autoSplit));
        p.setProperty("minGameSeconds", Integer.toString(minGameSeconds));
        p.setProperty("cameraRate", Integer.toString(cameraRate));
        p.setProperty("replayBuffer", Boolean.toString(replayBuffer));
        p.setProperty("replaySeconds", Integer.toString(replaySeconds));
        p.setProperty("savedSound", savedSound);
        p.setProperty("soundVolume", Integer.toString(soundVolume));
        p.setProperty("crosshairOverlay", Boolean.toString(crosshairOverlay));
        p.setProperty("showIndicator", Boolean.toString(showIndicator));
        for (String h : HIDE_SETTINGS) {
            p.setProperty(h, Boolean.toString(hide(h)));
        }
        p.setProperty("disableVignette", Boolean.toString(disableVignette));
        p.setProperty("captureLive", Boolean.toString(captureInFile));
        p.setProperty("ffmpegPath", ffmpegPath);
        p.setProperty("cursorFile", cursorFile);
        p.setProperty("vaapiDevice", vaapiDevice);
        p.setProperty("recordSound", Boolean.toString(recordSound));
        p.setProperty("recordMic", Boolean.toString(recordMic));
        p.setProperty("soundPrograms", soundPrograms);
        p.setProperty("renderWidth", Integer.toString(renderWidth));
        p.setProperty("renderHeight", Integer.toString(renderHeight));
        p.setProperty("encoderArgs", encoderArgs);
        file.getParentFile().mkdirs();
        try (FileOutputStream out = new FileOutputStream(file)) {
            p.store(out, "Aurender settings");
        } catch (Exception e) {
            LOG.warn("Could not write " + file, e);
        }
    }

    /**
     * The settings page changed one setting: apply it with the same bounds as {@link #loadConfig()} and save that key
     * to aurender.properties (the file stays the settings; the page only mirrors it). Only that key is written, so
     * export settings changed in the render menu for this session are neither saved nor reset (the encoder row is the
     * one the render menu saves through here). Returns the value as applied (clamped), for the page to show.
     */
    static String applySetting(String key, String value) {
        Properties given = new Properties();
        given.setProperty(key, value == null ? "" : value);
        String applied;
        switch (key) {
            case "autoRecord":
                autoRecord = bool(given, key, autoRecord);
                applied = Boolean.toString(autoRecord);
                break;
            case "maxRecordMinutes":
                maxRecordMinutes = integer(given, key, maxRecordMinutes, 0, 1440);
                applied = Integer.toString(maxRecordMinutes);
                break;
            case "rollingRecording":
                rollingRecording = bool(given, key, rollingRecording);
                applied = Boolean.toString(rollingRecording);
                break;
            case "autoSplit":
                autoSplit = bool(given, key, autoSplit);
                applied = Boolean.toString(autoSplit);
                break;
            case "minGameSeconds":
                minGameSeconds = integer(given, key, minGameSeconds, 0, Integer.MAX_VALUE);
                applied = Integer.toString(minGameSeconds);
                break;
            case "cameraRate":
                cameraRate = integer(given, key, cameraRate, 0, Integer.MAX_VALUE);
                applied = Integer.toString(cameraRate);
                break;
            case "replayBuffer":
                replayBuffer = bool(given, key, replayBuffer);
                applied = Boolean.toString(replayBuffer);
                break;
            case "replaySeconds":
                replaySeconds = integer(given, key, replaySeconds, 1, Integer.MAX_VALUE);
                applied = Integer.toString(replaySeconds);
                break;
            case "savedSound":
                savedSound = ReplaySounds.nameAt(ReplaySounds.indexOf(given.getProperty(key)));
                applied = savedSound;
                break;
            case "soundVolume":
                soundVolume = integer(given, key, soundVolume, 0, 100);
                applied = Integer.toString(soundVolume);
                break;
            case "showIndicator":
                showIndicator = bool(given, key, showIndicator);
                applied = Boolean.toString(showIndicator);
                break;
            case "ffmpegPath":
                ffmpegPath = given.getProperty(key);
                applied = ffmpegPath;
                break;
            case "cursorFile":
                cursorFile = given.getProperty(key);
                applied = cursorFile;
                break;
            case "encoderArgs":
                encoderArgs = given.getProperty(key).trim();
                applied = encoderArgs;
                break;
            case "vaapiDevice":
                vaapiDevice = given.getProperty(key);
                applied = vaapiDevice;
                break;
            case "warmupFrames":
                warmupFrames = integer(given, key, warmupFrames, 0, 1000);
                applied = Integer.toString(warmupFrames);
                break;
            case "asyncReadback":
                asyncReadback = bool(given, key, asyncReadback);
                applied = Boolean.toString(asyncReadback);
                break;
            case "recordSound":
                recordSound = bool(given, key, recordSound);
                applied = Boolean.toString(recordSound);
                break;
            case "recordMic":
                recordMic = bool(given, key, recordMic);
                applied = Boolean.toString(recordMic);
                break;
            case "soundPrograms":
                soundPrograms = given.getProperty(key);
                applied = soundPrograms;
                break;
            case "hideHud":
            case "hideHand":
            case "hideCrosshair":
            case "hideChat":
            case "hideScoreboard":
            case "hideNametags":
            case "hideTabList":
            case "hideMenus":
            case "hideCursor":
                setHide(key, bool(given, key, hide(key)));
                applied = Boolean.toString(hide(key));
                break;
            case "useRecordedSettings":
                useRecordedSettings = bool(given, key, useRecordedSettings);
                applied = Boolean.toString(useRecordedSettings);
                break;
            default:
                throw new IllegalArgumentException("not a settings page setting: " + key);
        }
        File file = FabricLoader.getInstance().getConfigDir().resolve(MOD_ID + ".properties").toFile();
        Properties p = new Properties();
        if (file.isFile()) {
            try (FileInputStream in = new FileInputStream(file)) {
                p.load(in);
            } catch (Exception e) {
                // writing now would drop every other setting in the file
                LOG.warn("Could not read " + file + "; " + key + " is changed for this session only", e);
                return applied;
            }
        }
        p.setProperty(key, applied);
        file.getParentFile().mkdirs();
        try (FileOutputStream out = new FileOutputStream(file)) {
            p.store(out, "Aurender settings");
        } catch (Exception e) {
            LOG.warn("Could not write " + file, e);
        }
        return applied;
    }

    /** A hide switch by its setting name. */
    static boolean hide(String key) {
        switch (key) {
            case "hideHud": return hideHud;
            case "hideHand": return hideHand;
            case "hideCrosshair": return hideCrosshair;
            case "hideChat": return hideChat;
            case "hideScoreboard": return hideScoreboard;
            case "hideNametags": return hideNametags;
            case "hideTabList": return hideTabList;
            case "hideMenus": return hideMenus;
            case "hideCursor": return hideCursor;
            default: throw new IllegalArgumentException(key);
        }
    }

    private static void setHide(String key, boolean on) {
        switch (key) {
            case "hideHud": hideHud = on; break;
            case "hideHand": hideHand = on; break;
            case "hideCrosshair": hideCrosshair = on; break;
            case "hideChat": hideChat = on; break;
            case "hideScoreboard": hideScoreboard = on; break;
            case "hideNametags": hideNametags = on; break;
            case "hideTabList": hideTabList = on; break;
            case "hideMenus": hideMenus = on; break;
            case "hideCursor": hideCursor = on; break;
            default: throw new IllegalArgumentException(key);
        }
    }

    private static boolean bool(Properties p, String key, boolean fallback) {
        return Boolean.parseBoolean(p.getProperty(key, Boolean.toString(fallback)));
    }

    private static int integer(Properties p, String key, int fallback, int min, int max) {
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(p.getProperty(key, Integer.toString(fallback)))));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** A value above 0 (an intensity); anything else keeps the fallback. */
    private static double positive(Properties p, String key, double fallback) {
        double v = decimal(p, key, fallback);
        return BlendPlan.usable(v) ? v : fallback;
    }

    private static double decimal(Properties p, String key, double fallback) {
        try {
            return Double.parseDouble(p.getProperty(key, Double.toString(fallback)));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
