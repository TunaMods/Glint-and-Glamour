package net.tunamods.customglint.common.client;

import net.minecraft.client.renderer.RenderType;
import org.joml.Matrix4f;

import javax.annotation.Nullable;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Everything this mod asks Iris / Oculus. Reflective, so no compileOnly dep: a handle is null when the shader mod or
 * the member it names is missing, and its question answers no. Handles rather than Method.invoke, since several are
 * asked per glint draw.
 */
final class IrisBridge {
    private IrisBridge() {}

    private static MethodHandle handle(Method m) throws IllegalAccessException {
        m.setAccessible(true);
        return MethodHandles.lookup().unreflect(m);
    }

    private static final MethodType TO_OBJECT = MethodType.methodType(Object.class);
    private static final MethodType TO_BOOLEAN = MethodType.methodType(boolean.class);
    private static final MethodType OBJECT_TO_OBJECT = MethodType.methodType(Object.class, Object.class);
    private static final MethodType OBJECT_TO_BOOLEAN = MethodType.methodType(boolean.class, Object.class);

    // IrisApi.getInstance().isShaderPackInUse(). The net.irisshaders path is right on Forge (Oculus) too.
    @Nullable private static final MethodHandle PACK_IN_USE;
    // Iris.currentPackName, a private static field: neither IrisApi nor Iris exposes a public accessor in 1.8.0,
    // and an access transformer only reaches Minecraft classes, so there is no cleaner route to it.
    @Nullable private static final MethodHandle PACK_NAME;
    @Nullable private static final MethodHandle PIPELINE_MANAGER;
    @Nullable private static final MethodHandle PIPELINE_NULLABLE;
    @Nullable private static final MethodHandle SHOULD_OVERRIDE;
    @Nullable private static final Class<?> SHADER_PIPELINE;
    @Nullable private static final MethodHandle PHASE;
    @Nullable private static final Object PHASE_HAND_SOLID;
    @Nullable private static final Object PHASE_HAND_TRANSLUCENT;
    @Nullable private static final MethodHandle SHADOWS_RENDERING;
    @Nullable private static final MethodHandle GBUFFER_PROJECTION;
    @Nullable private static final MethodHandle TAG_LINES;
    @Nullable private static final MethodHandle TAG_AFTER_DECALS;

    static {
        MethodHandle packInUse = null, packName = null, manager = null, nullable = null, override = null,
                phase = null, shadows = null, projection = null, tagLines = null, tagAfterDecals = null;
        Class<?> shaderPipeline = null;
        Object handSolid = null, handTranslucent = null;
        try {
            Class<?> api = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
            packInUse = MethodHandles.filterReturnValue(
                    handle(api.getMethod("getInstance")),
                    handle(api.getMethod("isShaderPackInUse"))).asType(TO_BOOLEAN);
        } catch (Throwable ignored) {}
        try {
            Field f = Class.forName("net.irisshaders.iris.Iris").getDeclaredField("currentPackName");
            f.setAccessible(true);
            packName = MethodHandles.lookup().unreflectGetter(f).asType(TO_OBJECT);
        } catch (Throwable ignored) {}
        try {
            manager = handle(Class.forName("net.irisshaders.iris.Iris").getMethod("getPipelineManager"))
                    .asType(TO_OBJECT);
            nullable = handle(Class.forName("net.irisshaders.iris.pipeline.PipelineManager")
                    .getMethod("getPipelineNullable")).asType(OBJECT_TO_OBJECT);
        } catch (Throwable ignored) {
            manager = null;
            nullable = null;
        }
        try {
            shaderPipeline = Class.forName("net.irisshaders.iris.pipeline.ShaderRenderingPipeline");
            override = handle(shaderPipeline.getMethod("shouldOverrideShaders")).asType(OBJECT_TO_BOOLEAN);
        } catch (Throwable ignored) {
            shaderPipeline = null;
            override = null;
        }
        try {
            phase = handle(Class.forName("net.irisshaders.iris.pipeline.WorldRenderingPipeline")
                    .getMethod("getPhase")).asType(OBJECT_TO_OBJECT);
            for (Object c : Class.forName("net.irisshaders.iris.pipeline.WorldRenderingPhase").getEnumConstants()) {
                String n = ((Enum<?>) c).name();
                if (n.equals("HAND_SOLID")) handSolid = c;
                else if (n.equals("HAND_TRANSLUCENT")) handTranslucent = c;
            }
        } catch (Throwable ignored) {
            phase = null;
        }
        try {
            shadows = handle(Class.forName("net.irisshaders.iris.shadows.ShadowRenderingState")
                    .getMethod("areShadowsCurrentlyBeingRendered")).asType(TO_BOOLEAN);
        } catch (Throwable ignored) {}
        try {
            Class<?> crs = Class.forName("net.irisshaders.iris.uniforms.CapturedRenderingState");
            projection = handle(crs.getMethod("getGbufferProjection"))
                    .bindTo(crs.getField("INSTANCE").get(null)).asType(TO_OBJECT);
        } catch (Throwable ignored) {}
        try {
            Class<?> ttCls = Class.forName("net.irisshaders.batchedentityrendering.impl.TransparencyType");
            Class<?> bshCls = Class.forName("net.irisshaders.batchedentityrendering.impl.BlendingStateHolder");
            @SuppressWarnings({"rawtypes", "unchecked"})
            Object lines = Enum.valueOf((Class<? extends Enum>) ttCls, "LINES");
            @SuppressWarnings({"rawtypes", "unchecked"})
            Object waterMask = Enum.valueOf((Class<? extends Enum>) ttCls, "WATER_MASK");
            MethodHandle set = handle(bshCls.getMethod("setTransparencyType", ttCls));
            MethodType toVoid = MethodType.methodType(void.class, Object.class);
            tagLines = MethodHandles.insertArguments(set, 1, lines).asType(toVoid);
            tagAfterDecals = MethodHandles.insertArguments(set, 1, waterMask).asType(toVoid);
        } catch (Throwable ignored) {
            tagLines = null;
            tagAfterDecals = null;
        }
        PACK_IN_USE = packInUse;
        PACK_NAME = packName;
        PIPELINE_MANAGER = manager;
        PIPELINE_NULLABLE = nullable;
        SHOULD_OVERRIDE = override;
        SHADER_PIPELINE = shaderPipeline;
        PHASE = phase;
        PHASE_HAND_SOLID = handSolid;
        PHASE_HAND_TRANSLUCENT = handTranslucent;
        SHADOWS_RENDERING = shadows;
        GBUFFER_PROJECTION = projection;
        TAG_LINES = tagLines;
        TAG_AFTER_DECALS = tagAfterDecals;
    }

    // pack on or off
    static boolean installed() {
        return PACK_IN_USE != null;
    }

    static boolean packInUse() {
        if (PACK_IN_USE == null) return false;
        try {
            return (boolean) PACK_IN_USE.invokeExact();
        } catch (Throwable t) {
            return false;
        }
    }

    @Nullable
    static String packName() {
        if (PACK_NAME == null) return null;
        try {
            return (String) (Object) PACK_NAME.invokeExact();
        } catch (Throwable t) {
            return null;
        }
    }

    // The current pipeline, or null with no shader mod / none built yet.
    @Nullable
    private static Object pipeline() throws Throwable {
        if (PIPELINE_MANAGER == null || PIPELINE_NULLABLE == null) return null;
        Object manager = (Object) PIPELINE_MANAGER.invokeExact();
        return manager == null ? null : (Object) PIPELINE_NULLABLE.invokeExact(manager);
    }

    // Iris's own "am I overriding/masking shaders right now" gate, mirrored exactly; see resolveGlintShader
    // for why this and not our renderingWorld flag. Iris's MixinGameRenderer asks it as
    //   pipeline instanceof ShaderRenderingPipeline && ((ShaderRenderingPipeline) pipeline).shouldOverrideShaders()
    // so the instanceof matters: a non-shader pipeline must read false, not throw.
    static boolean shouldOverrideShaders() {
        if (SHOULD_OVERRIDE == null || SHADER_PIPELINE == null) return false;
        try {
            Object pipe = pipeline();
            return SHADER_PIPELINE.isInstance(pipe) && (boolean) SHOULD_OVERRIDE.invokeExact(pipe);
        } catch (Throwable t) {
            return false;
        }
    }

    // Under a pack Iris draws the first-person hand in its own HAND_SOLID / HAND_TRANSLUCENT phase, outside
    // renderItemInHand and renderHandsWithItems, and with a THIRD_PERSON display context.
    static boolean handPass() {
        if (PHASE == null) return false;
        try {
            Object pipe = pipeline();
            if (pipe == null) return false;
            Object ph = (Object) PHASE.invokeExact(pipe);
            return ph != null && (ph == PHASE_HAND_SOLID || ph == PHASE_HAND_TRANSLUCENT);
        } catch (Throwable t) {
            return false;
        }
    }

    // The shadow pass re-runs the entity and item render pipeline to fill the shadow map. The outline path there
    // gets a buffer of another vertex format ("Not filled all elements of the vertex" on endVertex), and would
    // write outline depth into the shadow map, so it is skipped while shadows render.
    static boolean shadowPass() {
        if (SHADOWS_RENDERING == null) return false;
        try {
            return (boolean) SHADOWS_RENDERING.invokeExact();
        } catch (Throwable t) {
            return false;
        }
    }

    // The projection Iris draws gbuffers with. Unused here (see the TRIED note on
    // GlowOutlineRenderer.snapshotHeldFpProjection); CustomGlintRenderer keeps it public for other mods.
    @Nullable
    static Matrix4f gbufferProjection() {
        if (GBUFFER_PROJECTION == null) return null;
        try {
            Object m = (Object) GBUFFER_PROJECTION.invokeExact();
            return m instanceof Matrix4f mat ? mat : null;
        } catch (Throwable t) {
            return null;
        }
    }

    // Under a shader mod every RenderType carries a TransparencyType (default GENERAL_TRANSPARENT), and the batched
    // FullyBufferedMultiBufferSource flushes by it in enum order: OPAQUE, OPAQUE_DECAL, GENERAL_TRANSPARENT, DECAL,
    // WATER_MASK, LINES. A glint in the same bucket as the geometry under it can flush first, onto empty depth, and
    // its EQUAL test then fails. LINES is the last bucket, so all base geometry flushes before the glint.
    static void tagLines(RenderType rt) {
        if (TAG_LINES == null) return;
        try {
            TAG_LINES.invokeExact((Object) rt);
        } catch (Throwable ignored) {}
    }

    // WATER_MASK, the bucket between DECAL (where every glint not tagged LINES draws) and LINES. Nothing in the
    // shader mod reads the bucket but the flush order, so this only says "after the glints, before the late
    // ones". For a type that has to land between two glint passes (the trim cover).
    //
    // Within a bucket the shader mod orders types by a graph of which followed which inside each entity, and
    // breaks its cycles with a minimum-weight feedback arc set every frame. One type shared by every armor piece
    // and drawn between that piece's own glint types (the cover between trim glints) joins every glint type in
    // the scene into one cycle: 24 zombies in trim-glinted armor made it 40 ms and 59 MB of garbage a frame,
    // pack on or off, since the batching runs whenever the shader mod is installed. In a bucket of its own the
    // cover links nothing.
    static void tagAfterDecals(RenderType rt) {
        if (TAG_AFTER_DECALS == null) return;
        try {
            TAG_AFTER_DECALS.invokeExact((Object) rt);
        } catch (Throwable ignored) {}
    }

    // TRUE when the active pack's glint program never reads gl_Color (Iris feeds ColorModulator through it), FALSE
    // when it does, null when the source can't be reached. Reflective calls: asked once per pack, not per draw.
    @Nullable
    @SuppressWarnings({"unchecked", "rawtypes"})
    static Boolean glintProgramIgnoresColor() {
        try {
            Class<?> iris = Class.forName("net.irisshaders.iris.Iris");
            Object pack = ((Optional<?>) iris.getMethod("getCurrentPack").invoke(null)).orElse(null);
            if (pack == null) return null;
            Object dim = iris.getMethod("getCurrentDimension").invoke(null);
            Class<?> nsId = Class.forName("net.irisshaders.iris.shaderpack.materialmap.NamespacedId");
            Object programSet = pack.getClass().getMethod("getProgramSet", nsId).invoke(pack, dim);
            if (programSet == null) return null;
            Class<?> programId = Class.forName("net.irisshaders.iris.shaderpack.loading.ProgramId");
            Object armorGlint = Enum.valueOf((Class<? extends Enum>) programId, "ArmorGlint");
            Object source = ((Optional<?>) programSet.getClass().getMethod("get", programId)
                    .invoke(programSet, armorGlint)).orElse(null);
            // No glint program at all: Iris falls back to one that does read gl_Color, so the colour survives.
            if (source == null) return Boolean.FALSE;
            String frag = (String) ((Optional<?>) source.getClass().getMethod("getFragmentSource")
                    .invoke(source)).orElse(null);
            if (frag == null) return null;
            if (frag.contains("gl_Color")) return Boolean.FALSE;
            // Most packs read the colour in the vertex stage and hand it on: Complementary r5.7.1 writes
            // `glColor = gl_Color;` in gbuffers_armor_glint's vertex half and `color *= glColor;` in its fragment
            // half.
            String vert = (String) ((Optional<?>) source.getClass().getMethod("getVertexSource")
                    .invoke(source)).orElse(null);
            if (vert == null) return Boolean.TRUE;
            Matcher m = COLOR_HANDOFF.matcher(vert);
            while (m.find()) {
                if (Pattern.compile("\\b" + Pattern.quote(m.group(1)) + "\\b").matcher(frag).find()) return Boolean.FALSE;
            }
            return Boolean.TRUE;
        } catch (Throwable t) {
            return null;
        }
    }

    // A vertex-stage assignment that carries gl_Color: `name = gl_Color;`, `name = gl_Color * x;` and the like.
    private static final Pattern COLOR_HANDOFF = Pattern.compile("\\b(\\w+)\\s*=[^;=]*\\bgl_Color\\b");
}
