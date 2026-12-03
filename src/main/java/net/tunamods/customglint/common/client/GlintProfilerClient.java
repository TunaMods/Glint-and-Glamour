package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.platform.GlUtil;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.logging.LogUtils;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraftforge.client.event.RegisterClientCommandsEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.fml.ModList;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.versions.forge.ForgeVersion;
import net.tunamods.customglint.common.GlintDev;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.GlintProfiler.Stat;
import org.slf4j.Logger;

import com.sun.management.ThreadMXBean;

import javax.annotation.Nullable;
import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.LongSupplier;

/**
 * The client side of {@link GlintProfiler}: the {@code /glintprofile} command, frame sampling and the report.
 *
 * <p>{@code /glintprofile} runs the scripted suite in {@link GlintProfilerScreen}. {@code /glintprofile live
 * <seconds>} records whatever is on screen while the game is played normally (a Glint Table, a modded armor
 * set, a shader pack). Both write a text report under {@code config/glint-and-glamour/profile/}.
 */
public final class GlintProfilerClient {
    private GlintProfilerClient() {}

    static final Logger LOGGER = LogUtils.getLogger();
    private static final Stat[] STATS = Stat.values();

    // Mods that change which render path a glint takes.
    private static final String[] WATCHED_MODS = {
            "oculus", "iris", "embeddium", "rubidium", "immediatelyfast", "gnetum", "enhancedvisuals", "jei", "emi",
            "epicfight", "geckolib", "mekanism", "artifacts", "magistuarmory", "iceandfire", "immersive_armors",
            "sophisticatedbackpacks", "elytraslot", "firstperson", "punchy"
    };

    public static void init() {
        if (!GlintDev.toolsEnabled()) return;
        MinecraftForge.EVENT_BUS.addListener(GlintProfilerClient::onRegisterCommands);
        MinecraftForge.EVENT_BUS.addListener(GlintProfilerClient::onRenderTick);
    }

    private static void onRegisterCommands(RegisterClientCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("glintprofile")
                .requires(s -> s.hasPermission(2))
                .executes(ctx -> { startSuite(null); return 1; })
                .then(Commands.literal("only")
                        .then(Commands.argument("match", StringArgumentType.word())
                                .executes(ctx -> { startSuite(StringArgumentType.getString(ctx, "match")); return 1; })))
                .then(Commands.literal("jfr")
                        .executes(ctx -> { startSuite(null, true); return 1; })
                        .then(Commands.argument("match", StringArgumentType.word())
                                .executes(ctx -> { startSuite(StringArgumentType.getString(ctx, "match"), true); return 1; })))
                .then(Commands.literal("live")
                        .executes(ctx -> { startLive(15); return 1; })
                        .then(Commands.argument("seconds", IntegerArgumentType.integer(1, 300))
                                .executes(ctx -> { startLive(IntegerArgumentType.getInteger(ctx, "seconds")); return 1; })))
                .then(Commands.literal("stop")
                        .executes(ctx -> { stopLive(); return 1; })));
    }

    private static void startSuite(@Nullable String match) {
        startSuite(match, false);
    }

    // match narrows the run to scenarios whose name contains it, plus their baselines. jfr also records each
    // scenario's measured frames.
    private static void startSuite(@Nullable String match, boolean jfr) {
        Minecraft mc = Minecraft.getInstance();
        if (GlintProfiler.isOn()) { say("A profile run is already in progress."); return; }
        // Next loop turn, not now: the chat screen that ran this command closes itself right after, and would
        // take a screen opened here with it.
        mc.tell(() -> mc.setScreen(new GlintProfilerScreen(match, jfr)));
    }

    private static Sampler live;
    private static long liveEndsAt;

    private static void startLive(int seconds) {
        if (GlintProfiler.isOn()) { say("A profile run is already in progress."); return; }
        live = new Sampler(Math.min(seconds * 1000, 300_000));
        liveEndsAt = System.nanoTime() + seconds * 1_000_000_000L;
        GlintProfiler.start();
        live.start();
        say("Recording glint and glow costs for " + seconds + " s. Play normally; /glintprofile stop ends it early.");
    }

    private static void stopLive() {
        if (live == null) { say("No live recording is running."); return; }
        finishLive();
    }

    private static void onRenderTick(TickEvent.RenderTickEvent event) {
        if (live == null || event.phase != TickEvent.Phase.START) return;
        long now = System.nanoTime();
        live.frame(now);
        if (now >= liveEndsAt || live.full()) finishLive();
    }

    private static void finishLive() {
        Result r = live.finish("live", "live_recording", null, "whatever was on screen", 0);
        live = null;
        GlintProfiler.stop();
        writeReport(List.of(r), "live");
    }

    static final class Sampler {
        private final long[] frames;
        private int n;
        private long last, drawNanos, allocAtStart, gcCountAtStart, gcMillisAtStart;

        Sampler(int capacity) {
            frames = new long[Math.max(1, capacity)];
        }

        void start() {
            n = 0;
            last = 0L;
            drawNanos = 0L;
            GlintProfiler.reset();
            allocAtStart = allocatedBytes();
            gcCountAtStart = gcCount();
            gcMillisAtStart = gcMillis();
        }

        // once per rendered frame, at the same point in each
        void frame(long now) {
            if (last != 0L && n < frames.length) frames[n++] = now - last;
            last = now;
        }

        void addDraw(long nanos) {
            drawNanos += nanos;
        }

        boolean full() {
            return n >= frames.length;
        }

        int count() {
            return n;
        }

        Result finish(String group, String name, @Nullable String baseline, String note, int units) {
            Result r = new Result();
            r.group = group;
            r.name = name;
            r.baseline = baseline;
            r.note = note;
            r.units = units;
            r.frames = Arrays.copyOf(frames, n);
            Arrays.sort(r.frames);
            r.drawNanos = drawNanos;
            long alloc = allocatedBytes();
            r.allocBytes = alloc < 0 || allocAtStart < 0 ? -1 : alloc - allocAtStart;
            r.gcCount = gcCount() - gcCountAtStart;
            r.gcMillis = gcMillis() - gcMillisAtStart;
            GlintProfiler.snapshot(r.counts, r.nanos, r.bytes);
            for (Map.Entry<String, LongSupplier> e : GlintProfiler.gauges().entrySet()) {
                try {
                    r.gauges.put(e.getKey(), e.getValue().getAsLong());
                } catch (RuntimeException ex) {
                    r.gauges.put(e.getKey(), -1L);
                }
            }
            return r;
        }
    }

    static final class Result {
        String group, name, baseline, note;
        int units;
        long[] frames = new long[0]; // sorted nanoseconds
        long drawNanos, allocBytes, gcCount, gcMillis;
        final long[] counts = new long[GlintProfiler.size()];
        final long[] nanos = new long[GlintProfiler.size()];
        final long[] bytes = new long[GlintProfiler.size()];
        final Map<String, Long> gauges = new TreeMap<>();

        long percentile(double p) {
            if (frames.length == 0) return 0L;
            return frames[Math.min(frames.length - 1, (int) (frames.length * p))];
        }

        double perFrame(Stat s) {
            return frames.length == 0 ? 0.0 : counts[s.ordinal()] / (double) frames.length;
        }

        double msPerFrame(Stat s) {
            return frames.length == 0 ? 0.0 : nanos[s.ordinal()] / 1.0e6 / frames.length;
        }

        double kbPerFrame(Stat s) {
            return frames.length == 0 ? 0.0 : bytes[s.ordinal()] / 1024.0 / frames.length;
        }

        double allocKbPerFrame() {
            return allocBytes < 0 || frames.length == 0 ? -1.0 : allocBytes / 1024.0 / frames.length;
        }
    }

    private static long allocatedBytes() {
        try {
            if (ManagementFactory.getThreadMXBean() instanceof ThreadMXBean bean) {
                return bean.getThreadAllocatedBytes(Thread.currentThread().getId());
            }
        } catch (Throwable ignored) {
            // no com.sun.management on this JVM, or measurement switched off
        }
        return -1L;
    }

    private static long gcCount() {
        long total = 0;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) total += Math.max(0, gc.getCollectionCount());
        return total;
    }

    private static long gcMillis() {
        long total = 0;
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) total += Math.max(0, gc.getCollectionTime());
        return total;
    }

    static void writeReport(List<Result> results, String kind) {
        List<String> out = new ArrayList<>();
        header(out, kind);
        List<String> flags = new ArrayList<>();
        String group = null;
        for (Result r : results) {
            if (!r.group.equals(group)) {
                group = r.group;
                out.add("");
                out.add("== " + group + " ==");
            }
            Result base = null;
            if (r.baseline != null) for (Result b : results) if (b.name.equals(r.baseline)) base = b;
            scenario(out, r, base);
            flag(flags, r, base);
        }
        out.add("");
        out.add("== flags ==");
        if (flags.isEmpty()) out.add("none");
        else out.addAll(flags);

        Path dir = FMLPaths.CONFIGDIR.get().resolve("glint-and-glamour").resolve("profile");
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        Path file = dir.resolve("profile-" + kind + "-" + stamp + ".txt");
        try {
            Files.createDirectories(dir);
            Files.write(file, out, StandardCharsets.UTF_8);
            Files.write(dir.resolve("latest-" + kind + ".txt"), out, StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOGGER.error("[customglint] could not write the profile report to {}", file, e);
            say("Profile finished, but the report could not be written: " + e.getMessage());
            return;
        }
        Minecraft.getInstance().gui.getChat().addMessage(Component.literal("Glint profile written: ")
                .append(Component.literal(file.getFileName().toString()).setStyle(Style.EMPTY
                        .withUnderlined(true)
                        .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_FILE, file.toString())))));
        say(flags.isEmpty() ? "No flags raised." : flags.size() + " flag(s) raised, listed at the end of the report.");
    }

    private static void header(List<String> out, String kind) {
        Minecraft mc = Minecraft.getInstance();
        out.add("Glint & Glamour profile (" + kind + "), " + LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
        out.add("minecraft " + SharedConstants.getCurrentVersion().getName() + ", forge " + ForgeVersion.getVersion()
                + ", api " + modVersion("customglint_api") + ", full mod " + modVersion("customglint"));
        out.add("java " + System.getProperty("java.version") + ", max heap " + (Runtime.getRuntime().maxMemory() >> 20) + " MB");
        out.add("gpu " + GlUtil.getRenderer() + ", gl " + GlUtil.getOpenGLVersion());
        out.add("window " + mc.getWindow().getWidth() + "x" + mc.getWindow().getHeight() + ", gui scale "
                + mc.getWindow().getGuiScale() + ", render distance " + mc.options.renderDistance().get()
                + ", graphics " + mc.options.graphicsMode().get());
        String pack = CustomGlintRenderer.currentPackName();
        out.add("shader mod " + (CustomGlintRenderer.isShaderModInstalled() ? "installed" : "absent")
                + ", pack " + (CustomGlintRenderer.isShaderPackActive() ? "active (" + pack + ")" : "off"));
        StringBuilder mods = new StringBuilder("mods present:");
        for (String id : WATCHED_MODS) if (ModList.get().isLoaded(id)) mods.append(' ').append(id);
        out.add(mods.toString());
        out.add("frame ms is the interval between frames with vsync and the frame limit off; draw ms is CPU time "
                + "inside the scenario's own draw calls. Counters are per frame, render thread only.");
        out.add(GlintProfiler.measuresAllocation()
                ? "A timed counter shows its ms and the KB allocated inside it, per frame. Timed sections nest "
                        + "(glint.draw and model.glowCapture can run inside others), so an outer one includes the inner one."
                : "This JVM doesn't report per-thread allocation, so timed counters show ms only.");
    }

    private static String modVersion(String id) {
        return ModList.get().getModContainerById(id).map(c -> c.getModInfo().getVersion().toString()).orElse("absent");
    }

    private static void scenario(List<String> out, Result r, @Nullable Result base) {
        out.add("");
        out.add("[" + r.name + "] " + r.note + (r.units > 0 ? " (" + r.units + " objects)" : "")
                + ", " + r.frames.length + " frames");
        if (r.frames.length == 0) { out.add("  no frames sampled"); return; }
        long median = r.percentile(0.5);
        StringBuilder line = new StringBuilder("  frame ms: median ").append(ms(median))
                .append(", p95 ").append(ms(r.percentile(0.95)))
                .append(", p99 ").append(ms(r.percentile(0.99)))
                .append(", max ").append(ms(r.frames[r.frames.length - 1]))
                .append(" (").append(String.format(Locale.ROOT, "%.0f", 1.0e9 / Math.max(1, median))).append(" fps)");
        if (base != null && base.frames.length > 0) {
            long b = base.percentile(0.5);
            line.append(", vs ").append(base.name).append(' ').append(signed((median - b) / 1.0e6))
                    .append(" ms (").append(signed(100.0 * (median - b) / Math.max(1, b))).append("%)");
        }
        out.add(line.toString());
        if (r.drawNanos > 0) {
            double draw = r.drawNanos / 1.0e6 / r.frames.length;
            String cmp = base != null && base.drawNanos > 0 && base.frames.length > 0
                    ? ", vs " + base.name + " " + signed(draw - base.drawNanos / 1.0e6 / base.frames.length) + " ms" : "";
            out.add("  draw ms: " + num(draw) + cmp);
        }
        double alloc = r.allocKbPerFrame();
        out.add("  alloc: " + (alloc < 0 ? "n/a" : num(alloc) + " KB/frame")
                + (base != null && base.allocKbPerFrame() >= 0 && alloc >= 0
                        ? ", vs " + base.name + " " + signed(alloc - base.allocKbPerFrame()) + " KB" : "")
                + ", gc " + r.gcCount + " (" + r.gcMillis + " ms)");
        StringBuilder counters = new StringBuilder();
        for (Stat s : STATS) {
            if (r.counts[s.ordinal()] == 0) continue;
            if (counters.length() > 0) counters.append(" | ");
            counters.append(s.label).append(' ').append(num(r.perFrame(s)));
            if (s.timed) {
                counters.append(" (").append(num(r.msPerFrame(s))).append(" ms");
                if (GlintProfiler.measuresAllocation()) counters.append(", ").append(num(r.kbPerFrame(s))).append(" KB");
                counters.append(')');
            }
        }
        out.add("  per frame: " + (counters.length() == 0 ? "nothing counted" : counters));
        StringBuilder gauges = new StringBuilder();
        for (Map.Entry<String, Long> e : r.gauges.entrySet()) {
            if (gauges.length() > 0) gauges.append(" | ");
            gauges.append(e.getKey()).append(' ').append(e.getValue());
        }
        if (gauges.length() > 0) out.add("  at end: " + gauges);
    }

    // What a healthy steady state never does. Each rule names the stat it read, so a flag can be checked against
    // the scenario's own counter line.
    private static void flag(List<String> flags, Result r, @Nullable Result base) {
        if (r.frames.length == 0) return;
        String at = "[" + r.name + "] ";
        if (r.perFrame(Stat.READ_PARSE) > 0.5)
            flags.add(at + "glint NBT parsed " + num(r.perFrame(Stat.READ_PARSE)) + " times a frame in steady state (nbt.parse)");
        if (r.perFrame(Stat.READ_UNCACHED) > 0.5)
            flags.add(at + "uncached CustomGlint.read on the render thread " + num(r.perFrame(Stat.READ_UNCACHED)) + " times a frame (nbt.read)");
        if (r.perFrame(Stat.NBT_WRITE) > 0.5)
            flags.add(at + "glint NBT written " + num(r.perFrame(Stat.NBT_WRITE)) + " times a frame on the render thread (nbt.write)");
        if (r.units > 0 && r.perFrame(Stat.READ_CACHED) / r.units > 3.0)
            flags.add(at + "readCached runs " + num(r.perFrame(Stat.READ_CACHED) / r.units) + " times per object per frame (nbt.readCached)");
        if (r.perFrame(Stat.RT_BUILD) > 0.05)
            flags.add(at + "RenderTypes still being built in steady state, " + num(r.perFrame(Stat.RT_BUILD)) + " a frame: a cache is thrashing (rt.build)");
        if (r.perFrame(Stat.BUILDER_ALLOC) > 0.05)
            flags.add(at + "native buffers allocated in steady state, " + num(r.perFrame(Stat.BUILDER_ALLOC)) + " a frame (buffer.nativeAlloc)");
        if (r.perFrame(Stat.FIXED_PUT) > 0.05)
            flags.add(at + "fixed buffers registered in steady state, " + num(r.perFrame(Stat.FIXED_PUT)) + " a frame (buffer.fixedPut)");
        if (r.perFrame(Stat.TINT_UPLOAD) > 0.5)
            flags.add(at + "tinted design textures re-uploaded " + num(r.perFrame(Stat.TINT_UPLOAD)) + " times a frame (texture.tintUpload)");
        if (r.units > 0 && r.perFrame(Stat.TRIM_TINT) / r.units > 8.0)
            flags.add(at + "trim tint handler runs " + num(r.perFrame(Stat.TRIM_TINT) / r.units) + " times per trim per frame (item.trimTint)");
        if (r.perFrame(Stat.TABLE_PREVIEW_BUILD) > 0.5)
            flags.add(at + "Glint Table preview rebuilt " + num(r.perFrame(Stat.TABLE_PREVIEW_BUILD)) + " times a frame (table.previewBuild)");
        for (Stat s : STATS) {
            if (s.timed && r.kbPerFrame(s) > 32.0)
                flags.add(at + num(r.kbPerFrame(s)) + " KB a frame allocated inside " + s.label);
        }
        if (r.gcCount > 0 && r.frames.length < 2000)
            flags.add(at + r.gcCount + " garbage collection(s) in " + r.frames.length + " frames, " + r.gcMillis + " ms");
        if (base == null || base.frames.length == 0) return;
        long median = r.percentile(0.5), b = base.percentile(0.5);
        if (median - b > 250_000L && median > b * 1.25)
            flags.add(at + "frame time " + signed(100.0 * (median - b) / Math.max(1, b)) + "% over " + base.name
                    + " (" + ms(b) + " to " + ms(median) + " ms)");
        double alloc = r.allocKbPerFrame(), baseAlloc = base.allocKbPerFrame();
        if (alloc >= 0 && baseAlloc >= 0 && alloc - baseAlloc > 64.0)
            flags.add(at + "allocates " + num(alloc - baseAlloc) + " KB a frame more than " + base.name);
    }

    private static String ms(long nanos) {
        return String.format(Locale.ROOT, "%.3f", nanos / 1.0e6);
    }

    private static String num(double v) {
        return String.format(Locale.ROOT, Math.abs(v) >= 100 ? "%.0f" : Math.abs(v) >= 10 ? "%.1f" : "%.3f", v);
    }

    private static String signed(double v) {
        return (v >= 0 ? "+" : "") + num(v);
    }

    static void say(String text) {
        Minecraft.getInstance().gui.getChat().addMessage(Component.literal("[glint profile] " + text));
    }
}
