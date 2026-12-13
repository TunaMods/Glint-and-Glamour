package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.pipeline.BindGroupLayout;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.pipeline.DepthStencilState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.CompareOp;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.BindGroupLayouts;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.rendertype.LayeringTransform;
import net.minecraft.client.renderer.rendertype.OutputTarget;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.TextureTransform;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Util;
import org.joml.Matrix4f;

import javax.annotation.Nullable;
import java.util.function.Supplier;

import net.tunamods.customglint.common.CustomGlint;

import static net.tunamods.customglint.CustomGlintMod.MOD_ID;

/**
 * The 26.1 render-pipeline foundation for the glint backend. Split out of
 * {@link CustomGlintRenderer} so the immutable GPU building blocks live in one place and can be reused
 * by every {@code forXxx} RenderType factory.
 *
 * <p>The 1.20-era {@code RenderStateShard}/{@code CompositeState}
 * model is gone; GPU state is now an immutable {@link RenderPipeline} wrapped by a {@link RenderSetup}
 * and finalized with {@link RenderType#create(String, RenderSetup)}. Per-RenderType setup runnables
 * (the old {@code setShaderColor}/{@code setTextureMatrix} hooks) no longer exist, color rides the
 * vertex color (custom {@code customglint:core/glint_color} shader, on the ENTITY vertex format), animation
 * rides a per-draw {@link TextureTransform} supplier, and per-call-site depth state is set via
 * {@link DepthStencilState} (the stencil two-pass was removed).
 *
 * <p>26.2 renders reversed-Z: depth clears to 0 (far), nearer fragments have LARGER depth, and the "nearer or
 * equal" test is {@link CompareOp#GREATER_THAN_OR_EQUAL}. Comments across the glint code still call that test
 * "LEQUAL" (its name before 26.2, and in {@link #GLINT_LEQUAL}); read it as nearer-or-equal.
 */
public final class GlintPipelines {
    private GlintPipelines() {}

    // base.toBuilder() with base's colour targets re-applied. NeoForge 26.2's toBuilder copies
    // the targets but leaves the builder's active-target count at 0, so build() swaps them for
    // ColorTargetState.DEFAULT: no blend. That drew the glint opaque (black with a white design) and,
    // with no blend, sent glint nodes to the solid phase where an EQUAL test can run before the surface.
    private static RenderPipeline.Builder derive(RenderPipeline base) {
        RenderPipeline.Builder builder = base.toBuilder();
        ColorTargetState[] targets = base.getColorTargetStates();
        for (int i = 0; i < targets.length; i++) {
            if (targets[i] != null) builder.withColorTargetState(i, targets[i]);
        }
        return builder;
    }

    // True for a pipeline of this mod's: every one is located under customglint:.
    public static boolean isOwn(RenderPipeline pipeline) {
        return MOD_ID.equals(pipeline.getLocation().getNamespace());
    }

    // The scene-depth sampler bound by every pass that decides occlusion in-shader.
    private static final BindGroupLayout DEPTH_SAMPLER = BindGroupLayout.builder().withSampler("DepthSampler").build();

    // The glow ring composite's inputs: the mask, the scene depth at the ring pixel, and the mask's own depth.
    private static final BindGroupLayout GLOW_COMPOSITE_SAMPLERS = BindGroupLayout.builder()
            .withSampler("MaskSampler")
            .withSampler("DepthSampler")
            .withSampler("MaskDepthSampler")
            .build();

    // Custom colored-glint shader (vanilla core/glint plus a per-vertex Color so simultaneous
    // multi-color layers batch in one draw). Files live at
    // assets/customglint/shaders/core/glint_color.{vsh,fsh}.
    public static final Identifier GLINT_COLOR_SHADER =
            CustomGlint.res("core/glint_color");

    // Custom GUI item-outline FRAGMENT shader: emits the flat per-vertex colour masked by the bound
    // texture's alpha (pairs with vanilla core/position_tex_color.vsh). Used by
    // GUI_ITEM_OUTLINE for the inventory-icon glow halo. File at
    // assets/customglint/shaders/core/gui_item_outline.fsh.
    public static final Identifier GUI_ITEM_OUTLINE_SHADER =
            CustomGlint.res("core/gui_item_outline");

    // GUI blit pipeline for the inventory-icon glow halo. Derived from vanilla GUI_TEXTURED
    // (2D pose, POSITION_TEX_COLOR, TRANSLUCENT blend, Sampler0) with only the fragment shader swapped
    // to GUI_ITEM_OUTLINE_SHADER, so a BlitRenderState of the item's atlas slot draws
    // the slot's silhouette in a flat colour (the blit's vertex colour = the glow colour) rather than the
    // item texture tinted. GuiRendererMixin blits this at 1-px offsets behind the real item.
    public static final RenderPipeline GUI_ITEM_OUTLINE = derive(RenderPipelines.GUI_TEXTURED)
            .withLocation(CustomGlint.res("pipeline/gui_item_outline"))
            .withFragmentShader(GUI_ITEM_OUTLINE_SHADER)
            .build();

    // Custom GUI item-GLINT shader (vertex + fragment): draws the animated glint live over a glinted
    // item's cached icon so the base icon stays cached instead of re-baking every frame. Files at
    // assets/customglint/shaders/core/gui_item_glint.{vsh,fsh}.
    public static final Identifier GUI_ITEM_GLINT_SHADER =
            CustomGlint.res("core/gui_item_glint");

    // Vertex format for GUI_ITEM_GLINT. Stock elements only: UV1/UV2 carry the per-layer
    // animation payload (scroll scalars f,f1 and packed patternScale,guiScale) since the batched GUI
    // draw path has no per-draw uniform hook. UV0 = atlas slot coords, Color = the animated layer colour.
    public static final VertexFormat GUI_GLINT_FORMAT = VertexFormat.builder(0)
            .addAttribute("Position", GpuFormat.RGB32_FLOAT)
            .addAttribute("UV0", GpuFormat.RG32_FLOAT)
            .addAttribute("UV1", GpuFormat.RG16_SINT)
            .addAttribute("UV2", GpuFormat.RG16_SINT)
            .addAttribute("Color", GpuFormat.RGBA8_UNORM)
            .build();

    // Live GUI glint overlay pipeline. Derived from vanilla GUI_TEXTURED (2D pose, no depth) with
    // the custom vertex+fragment shader, the two-UV-payload vertex format, a second sampler (Sampler1
    // = the grayscale design; Sampler0 = the cached item slot), and BlendFunction.GLINT so
    // the overlay squares + adds onto the icon exactly like the world glint. GuiRendererMixin emits
    // one GuiItemGlintRenderState per glint layer as a glyph, so it draws on top of the icon.
    public static final RenderPipeline GUI_ITEM_GLINT = derive(RenderPipelines.GUI_TEXTURED)
            .withLocation(CustomGlint.res("pipeline/gui_item_glint"))
            .withVertexShader(GUI_ITEM_GLINT_SHADER)
            .withFragmentShader(GUI_ITEM_GLINT_SHADER)
            .withVertexBinding(0, GUI_GLINT_FORMAT)
            .withPrimitiveTopology(PrimitiveTopology.QUADS)
            .withBindGroupLayout(BindGroupLayouts.SAMPLER1)
            .withColorTargetState(new ColorTargetState(BlendFunction.GLINT))
            .build();

    // Custom GUI procedural-chromatic shader (vertex + fragment): the GUI analog of CHROMATIC_SHADER,
    // drawing the live oil-slick over a glinted item's cached icon. Files at
    // assets/customglint/shaders/core/gui_chromatic.{vsh,fsh}.
    public static final Identifier GUI_CHROMATIC_SHADER = CustomGlint.res("core/gui_chromatic");

    // Live GUI chromatic-overlay pipeline. Like GUI_ITEM_GLINT (GUI_TEXTURED base, the two-UV
    // payload vertex format, Sampler1, BlendFunction.GLINT) but with the procedural-chromatic
    // shader pair: Sampler0 = the cached item slot (silhouette mask), Sampler1 = the palette
    // strip. GuiItemChromaticRenderState emits one glyph per chromatic glint layer.
    public static final RenderPipeline GUI_ITEM_CHROMATIC = derive(RenderPipelines.GUI_TEXTURED)
            .withLocation(CustomGlint.res("pipeline/gui_item_chromatic"))
            .withVertexShader(GUI_CHROMATIC_SHADER)
            .withFragmentShader(GUI_CHROMATIC_SHADER)
            .withVertexBinding(0, GUI_GLINT_FORMAT)
            .withPrimitiveTopology(PrimitiveTopology.QUADS)
            .withBindGroupLayout(BindGroupLayouts.SAMPLER1)
            .withColorTargetState(new ColorTargetState(BlendFunction.GLINT))
            .build();

    // The two GUI overlays on an icon whose armor trim has a glint, for both of its glints: the trim's, on the trim's
    // texels alone, and the piece's own, kept off them. Sampler2 is the trim sprite's atlas. Where the sprite sits
    // on it, and which of the two glints a glyph is, ride a normal and a line width added to the vertex format
    // (GuiItemGlintRenderState.setTrimPlace), so every glyph of every such icon shares one pipeline and batches.
    public static final VertexFormat GUI_GLINT_TRIM_FORMAT = VertexFormat.builder(0)
            .addAttribute("Position", GpuFormat.RGB32_FLOAT)
            .addAttribute("UV0", GpuFormat.RG32_FLOAT)
            .addAttribute("UV1", GpuFormat.RG16_SINT)
            .addAttribute("UV2", GpuFormat.RG16_SINT)
            .addAttribute("Color", GpuFormat.RGBA8_UNORM)
            .addAttribute("Normal", GpuFormat.RGBA8_SNORM)
            .addAttribute("LineWidth", GpuFormat.R32_FLOAT)
            .build();
    public static final RenderPipeline GUI_ITEM_GLINT_TRIM = trimMasked(GUI_ITEM_GLINT);
    public static final RenderPipeline GUI_ITEM_CHROMATIC_TRIM = trimMasked(GUI_ITEM_CHROMATIC);

    private static RenderPipeline trimMasked(RenderPipeline base) {
        return derive(base)
                .withLocation(base.getLocation().withSuffix("_trim"))
                .withShaderDefine("TRIM_MASK")
                .withVertexBinding(0, GUI_GLINT_TRIM_FORMAT)
                .withBindGroupLayout(BindGroupLayouts.SAMPLER2)
                .build();
    }

    // Silhouette shader for the isolated glow target: writes a per-fragment distance falloff into the
    // mask's alpha (read by the composite as a 0..1 thickness scale) so the ring thins with distance like
    // the old geometry-dilated ring did.
    public static final Identifier GLOW_SILHOUETTE_SHADER =
            CustomGlint.res("core/glow_silhouette");

    // Base colored-glint pipeline. Derived from vanilla RenderPipelines.GLINT so it inherits
    // the matrices/fog/globals uniform blocks, then: custom shader, vertex format with color,
    // BlendFunction.GLINT (carried over from the vanilla glint color target), depth test
    // EQUAL with no depth write, cull off. Depth/stencil/layering that vary per call site are
    // applied on the derived pipelines / setups, not here.
    public static final RenderPipeline GLINT_COLOR = derive(RenderPipelines.GLINT)
            .withLocation(CustomGlint.res("pipeline/glint_color"))
            .withVertexShader(GLINT_COLOR_SHADER)
            .withFragmentShader(GLINT_COLOR_SHADER)
            // ENTITY, though the shaders read position, color and UV0 alone: BufferBuilder writes a vertex in one
            // go only for ENTITY and BLOCK and takes an element-by-element path for every other format. With
            // POSITION_TEX_COLOR that path was 45 to 65% of the render thread (JFR, world_glint and the backpack
            // icons: 47 ns a vertex). Every pipeline built from this one inherits it.
            .withVertexBinding(0, DefaultVertexFormat.ENTITY)
            .withDepthStencilState(new DepthStencilState(CompareOp.EQUAL, false))
            .withCull(false)
            .build();

    // GLINT_COLOR with CompareOp.GREATER_THAN_OR_EQUAL depth (still no write) for entity LAYER
    // surfaces (sheep wool, slime outer cube, saddles, …). Those layers are drawn by a DIFFERENT pipeline than
    // our glint and sit flush on / translucent over the base body, so an EQUAL test flickers per-fragment on
    // the ~1 ULP depth difference between the two rasterisations (the same failure GLINT_BLOCK hit).
    // LEQUAL is deterministic (never flickers); paired with a toward-camera VIEW_OFFSET_Z nudge at the
    // call site it sits the glint just in front of the layer surface. The base body keeps GLINT_COLOR
    // (EQUAL): it rasterises identically to its own draw, so EQUAL is stable and tighter there.
    public static final RenderPipeline GLINT_LEQUAL = derive(GLINT_COLOR)
            .withLocation(CustomGlint.res("pipeline/glint_lequal"))
            .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false))
            .build();

    // Procedural chromatic glint

    // Custom procedural-chromatic shader (vertex + fragment): synthesises an oil-slick from value-noise
    // instead of sampling a design texture; Sampler1 carries the up-to-8-colour palette. Files at
    // assets/customglint/shaders/core/chromatic.{vsh,fsh}.
    public static final Identifier CHROMATIC_SHADER = CustomGlint.res("core/chromatic");

    // Chromatic pipeline, GLINT_COLOR with the chromatic shader pair and a second sampler
    // (Sampler1 = the palette strip; Sampler0 stays bound to a 1×1 white dummy the shader
    // never reads, satisfying the inherited binding). Same GLINT blend / EQUAL-no-write depth / no-cull.
    public static final RenderPipeline CHROMATIC = derive(GLINT_COLOR)
            .withLocation(CustomGlint.res("pipeline/chromatic"))
            .withVertexShader(CHROMATIC_SHADER)
            .withFragmentShader(CHROMATIC_SHADER)
            .withBindGroupLayout(BindGroupLayouts.SAMPLER1)
            .build();

    // Block-glint shader pair (vertex + fragment): GLINT_COLOR plus a second sampler
    // (Sampler1 = the block atlas) that the fragment shader alpha-tests to mask the glint to the
    // block model's cutout shape. Files at assets/customglint/shaders/core/glint_block.{vsh,fsh}.
    public static final Identifier GLINT_BLOCK_SHADER = CustomGlint.res("core/glint_block");

    /**
     * Glint pipeline for block-model entity layers (mooshroom mushrooms, snow-golem pumpkin). Two differences
     * from {@link #GLINT_COLOR}:
     * <ul>
     * <li><b>{@link CompareOp#GREATER_THAN_OR_EQUAL} depth</b> (no write) + a {@code VIEW_OFFSET_Z} bias at the
     *     call site. The block is drawn by a DIFFERENT pipeline, so {@code EQUAL} flickers per-fragment on the
     *     ~1 ULP depth difference between the two rasterisations; LEQUAL + a toward-camera nudge sits the glint
     *     just in front instead.</li>
     * <li><b>{@code Sampler1} = the block atlas + the {@link #GLINT_BLOCK_SHADER} pair</b>, which alpha-tests
     *     the block texture so the glint is masked to the cutout silhouette. With EQUAL gone, depth no longer
     *     does the cutout masking (it would tile over the whole quad plane), so the shader does it.</li>
     * </ul>
     */
    public static final RenderPipeline GLINT_BLOCK = derive(GLINT_COLOR)
            .withLocation(CustomGlint.res("pipeline/glint_block"))
            .withVertexShader(GLINT_BLOCK_SHADER)
            .withFragmentShader(GLINT_BLOCK_SHADER)
            .withBindGroupLayout(BindGroupLayouts.SAMPLER1)
            .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false))
            .build();

    // Chromatic block-glint shader pair: CHROMATIC plus a THIRD sampler (Sampler2 = the
    // block atlas; Sampler1 is already the palette) the fragment shader alpha-tests to mask the oil-slick to
    // the block's cutout shape. Files at assets/customglint/shaders/core/chromatic_block.{vsh,fsh}.
    public static final Identifier CHROMATIC_BLOCK_SHADER = CustomGlint.res("core/chromatic_block");

    // Chromatic counterpart of GLINT_BLOCK for chromatic glint on block-model layers: LEQUAL depth
    // (no write) + the CHROMATIC_BLOCK_SHADER pair + Sampler2 = the block atlas, so the
    // oil-slick is masked to the block's cutout shape exactly like GLINT_BLOCK does for normal glint.
    public static final RenderPipeline CHROMATIC_BLOCK = derive(CHROMATIC)
            .withLocation(CustomGlint.res("pipeline/chromatic_block"))
            .withVertexShader(CHROMATIC_BLOCK_SHADER)
            .withFragmentShader(CHROMATIC_BLOCK_SHADER)
            .withBindGroupLayout(BindGroupLayouts.SAMPLER2)
            .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false))
            .build();

    // Procedural chromatic POST-IRIS overlay
    //
    // Under an active shader pack the chromatic glint can't draw in-phase: Iris replaces our procedural
    // program with one of its own (the glint goes flat white, the chromatic analog of the GLINT_COLOR
    // white bug IrisCompat fixes for normal glint, except here there is no pack program that can recreate
    // a procedural oil-slick, so assignPipeline can't help). Instead, under a pack the chromatic layer is
    // queued (EntityGlintRender.queueChromaticModel) and re-rendered AFTER Iris finishes the frame, onto an
    // isolated target, then composited back. The overlay pipeline samples the committed scene depth itself
    // for occlusion (DepthSampler) instead of relying on a GPU depth test against Iris's gbuffer, see
    // core/chromatic_overlay.{vsh,fsh}.

    // Custom procedural-chromatic OVERLAY shader (vertex + fragment): the post-Iris counterpart of
    // CHROMATIC_SHADER, with a per-fragment scene-depth occlusion test. Files at
    // assets/customglint/shaders/core/chromatic_overlay.{vsh,fsh}.
    public static final Identifier CHROMATIC_OVERLAY_SHADER = CustomGlint.res("core/chromatic_overlay");

    // Post-Iris chromatic overlay pipeline, CHROMATIC with the overlay shader pair, an extra
    // DepthSampler (the scene depth, sampled in-shader for occlusion), and depth test ALWAYS
    // with no write: occlusion is decided by the shader, and the geometry is re-rendered into our OWN target
    // (whose depth attachment is unrelated to the sampled scene depth), so the GPU depth test is not used.
    public static final RenderPipeline CHROMATIC_OVERLAY = derive(CHROMATIC)
            .withLocation(CustomGlint.res("pipeline/chromatic_overlay"))
            .withVertexShader(CHROMATIC_OVERLAY_SHADER)
            .withFragmentShader(CHROMATIC_OVERLAY_SHADER)
            .withBindGroupLayout(DEPTH_SAMPLER)
            .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, false))
            .build();

    // LOOSE-occlusion fragment shader for the chromatic overlay: shares CHROMATIC_OVERLAY_SHADER's
    // vertex stage, swaps only the fragment for a flat generous bias (no fwidth slope). File at
    // assets/customglint/shaders/core/chromatic_overlay_loose.fsh.
    public static final Identifier CHROMATIC_OVERLAY_LOOSE_SHADER = CustomGlint.res("core/chromatic_overlay_loose");

    // CHROMATIC_OVERLAY with the loose fragment shader, for TRANSLUCENT entity-layer shells (slime
    // outer cube) whose committed scene depth is re-sorted every frame under Iris. The chromatic twin of
    // GLINT_OVERLAY_LOOSE: the standard variant's slope-scaled bias self-occludes that wobble and
    // drops the slick out per-face, this flat 0.10-block bias absorbs it while still occluding against
    // clearly nearer opaque geometry. Same samplers/blend/depth as CHROMATIC_OVERLAY; only the
    // fragment program differs.
    public static final RenderPipeline CHROMATIC_OVERLAY_LOOSE = derive(CHROMATIC_OVERLAY)
            .withLocation(CustomGlint.res("pipeline/chromatic_overlay_loose"))
            .withFragmentShader(CHROMATIC_OVERLAY_LOOSE_SHADER)
            .build();

    /** {@link #CHROMATIC_OVERLAY} for thin double-sided equipment (elytra wings, capes) drawn post-Iris:
     *  depth test {@link CompareOp#GREATER_THAN_OR_EQUAL} (still no write) against the isolated target's OWN
     *  depth. The two folded wings overlap along the spine at near-coincident depth, which the in-shader
     *  scene occlusion (a biased inequality) can't separate, so both draw and the additive slick doubles into
     *  a bright seam. The overlay drain primes the isolated depth with the nearest surface first ({@link
     *  #WING_DEPTH}), and this LEQUAL then keeps only that nearest surface per pixel. (World occlusion is
     *  still the fragment shader's DepthSampler test.)
     *
     *  <p>TRIED back-face culling here instead of the depth pre-pass: it de-doubles, but the elytra mesh has
     *  a MIRRORED right wing ({@code CubeListBuilder.mirror()} swaps the box corners, so its winding is
     *  reversed, which is why vanilla draws elytra {@code noCull}). Culling therefore eats the wrong faces
     *  and the wing's underside loses its glint entirely. Do not re-enable cull on any wing pipeline. */
    public static final RenderPipeline CHROMATIC_OVERLAY_WING = derive(CHROMATIC_OVERLAY)
            .withLocation(CustomGlint.res("pipeline/chromatic_overlay_wing"))
            .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false))
            .build();

    // Normal-glint POST-IRIS overlay
    //
    // Under an active shader pack a NORMAL (non-chromatic) glint layer can't draw in-phase either: Iris
    // substitutes our GLINT_COLOR program for one of its own, and every gbuffer entity program it can pick
    // is OPAQUE (EMISSIVE_ENTITIES replaces the surface rather than adding onto it; IrisCompat picks it to
    // keep our per-vertex colour, but the trade is that the design paints SOLID over the item). The glint
    // program (ARMOR_GLINT) does blend additively but Iris rewrites gl_Color→ColorModulator there, dropping
    // our multi-colour. So no single Iris program gives colour AND translucency; instead the layer is queued
    // (EntityGlintRender.queueGlintOverlayXxx) and re-rendered AFTER Iris finishes the frame onto an isolated
    // target with OUR shader + OUR GLINT blend, then composited back, exactly the chromatic overlay path,
    // reusing the same drain + composite (CHROMATIC_COMPOSITE_PIPE). Off the shader path this never runs;
    // normal glint draws in-phase as before.

    // Custom NORMAL-glint OVERLAY shader (vertex + fragment): the post-Iris counterpart of
    // GLINT_COLOR_SHADER, sampling the scrolling grayscale design (Sampler0) tinted by the
    // per-vertex colour, cut out against a model/atlas texture (Sampler1), with a per-fragment scene-depth
    // occlusion test. Files at assets/customglint/shaders/core/glint_overlay.{vsh,fsh}.
    public static final Identifier GLINT_OVERLAY_SHADER = CustomGlint.res("core/glint_overlay");

    // Post-Iris normal-glint overlay pipeline: GLINT_COLOR (GLINT blend, ENTITY format, no
    // cull) with the overlay shader pair, a Sampler1 (the cutout texture), a DepthSampler
    // (scene depth, sampled in-shader for occlusion), and depth test ALWAYS with no write (the
    // geometry re-renders into our OWN target, so the GPU depth test isn't used; occlusion is the shader's).
    public static final RenderPipeline GLINT_OVERLAY = derive(GLINT_COLOR)
            .withLocation(CustomGlint.res("pipeline/glint_overlay"))
            .withVertexShader(GLINT_OVERLAY_SHADER)
            .withFragmentShader(GLINT_OVERLAY_SHADER)
            .withBindGroupLayout(BindGroupLayouts.SAMPLER1)
            .withBindGroupLayout(DEPTH_SAMPLER)
            .withDepthStencilState(new DepthStencilState(CompareOp.ALWAYS_PASS, false))
            .build();

    // LOOSE-occlusion fragment shader for the overlay: shares GLINT_OVERLAY_SHADER's vertex stage,
    // swaps only the fragment for a flat generous bias (no fwidth slope). File at
    // assets/customglint/shaders/core/glint_overlay_loose.fsh.
    public static final Identifier GLINT_OVERLAY_LOOSE_SHADER = CustomGlint.res("core/glint_overlay_loose");

    // GLINT_OVERLAY with the loose fragment shader, for TRANSLUCENT entity-layer shells (slime outer
    // cube) whose committed scene depth is re-sorted every frame under Iris. The tight variant's ~mm floor
    // self-occludes that wobble and drops the shell out per-face; this flat 0.10-block bias absorbs it while
    // still occluding against clearly nearer opaque geometry. Same samplers/blend/depth as
    // GLINT_OVERLAY; only the fragment program differs.
    public static final RenderPipeline GLINT_OVERLAY_LOOSE = derive(GLINT_OVERLAY)
            .withLocation(CustomGlint.res("pipeline/glint_overlay_loose"))
            .withFragmentShader(GLINT_OVERLAY_LOOSE_SHADER)
            .build();

    // GLINT_OVERLAY for thin double-sided equipment (elytra wings, capes) drawn post-Iris: depth
    // test CompareOp.GREATER_THAN_OR_EQUAL (no write) against the isolated target's OWN depth. The two
    // folded wings overlap along the spine at near-coincident depth that the biased in-shader occlusion can't
    // split, so the overlay drain first primes the isolated depth with the nearest surface (
    // WING_DEPTH) and this LEQUAL keeps only that one per pixel instead of additively doubling the seam.
    // (World occlusion is still the fragment shader's DepthSampler test.) Cull stays OFF, see the mirrored-
    // wing note on CHROMATIC_OVERLAY_WING. Quad items use it too, so a 3D item (a backpack) hides
    // its own far faces, which the scene-depth test can't under Iris's squashed hand depth.
    public static final RenderPipeline GLINT_OVERLAY_WING = derive(GLINT_OVERLAY)
            .withLocation(CustomGlint.res("pipeline/glint_overlay_wing"))
            .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false))
            .build();

    // Wing depth pre-pass (folded-elytra spine-seam fix, shader path only)

    // Depth-only wing pre-pass shader (vertex + fragment): writes depth on the wing cutout shape and nothing
    // to colour. Files at assets/customglint/shaders/core/overlay_depth.{vsh,fsh}.
    public static final Identifier OVERLAY_DEPTH_SHADER = CustomGlint.res("core/overlay_depth");

    /**
     * Wing depth PRE-PASS pipeline. Re-rendered first in the overlay drain to prime the isolated target's
     * depth with the NEAREST wing surface, so the wing colour pass ({@link #GLINT_OVERLAY_WING} / {@link
     * #CHROMATIC_OVERLAY_WING}, LEQUAL) drops every farther overlapping surface instead of additively doubling
     * it into a bright spine seam.
     * <ul>
     * <li><b>{@link CompareOp#GREATER_THAN_OR_EQUAL} depth + WRITE</b> against the isolated target's own depth
     *     (cleared to far each frame): keeps the minimum (nearest) wing depth per pixel, order-independently.</li>
     * <li><b>Cull OFF</b>, matching the colour pass, so the mirrored wing's faces seed the depth too (see the
     *     note on {@link #CHROMATIC_OVERLAY_WING}). With no cull the pre-pass sees BOTH faces of a wing and
     *     keeps the nearer one, which is what culling was there to do, so nothing is lost by dropping it.</li>
     * <li><b>{@link #OVERLAY_DEPTH_SHADER}</b> alpha-tests {@code Sampler0} (the equipment texture) to the
     *     wing silhouette and outputs {@code vec4(0)}, a no-op under the inherited GLINT blend, so this pass
     *     never touches colour. gl_Position is bit-identical to both colour-pass vertex shaders, so their
     *     LEQUAL test against this depth is exact.</li>
     * </ul>
     */
    public static final RenderPipeline WING_DEPTH = derive(GLINT_COLOR)
            .withLocation(CustomGlint.res("pipeline/wing_depth"))
            .withVertexShader(OVERLAY_DEPTH_SHADER)
            .withFragmentShader(OVERLAY_DEPTH_SHADER)
            .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true))
            .build();

    // Fragment shader for the chromatic overlay composite (passthrough blit; blend is on the pipeline).
    // File at assets/customglint/shaders/post/chromatic_composite.fsh.
    public static final Identifier CHROMATIC_COMPOSITE_SHADER = CustomGlint.res("post/chromatic_composite");

    // Composites the isolated overlay target back onto the main target. Blend is ADDITIVE, NOT GLINT: the
    // overlay pipeline already applied the GLINT square once when it rendered into the isolated target, so the
    // target holds src². Compositing that with GLINT would square it AGAIN (src⁴), much more
    // contrasty/vibrant than the single-square in-phase draw (the "chromatic too vibrant under shaders"
    // report). A plain additive blend adds src² straight onto the scene, exactly matching the in-phase
    // src² + dst. screenquad vertex + the passthrough fragment above; driven via
    // RenderPass.setPipeline, so it must be registered through RegisterRenderPipelinesEvent.
    public static final RenderPipeline CHROMATIC_COMPOSITE_PIPE = RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
            .withLocation(CustomGlint.res("pipeline/chromatic_composite"))
            .withVertexShader(CustomGlint.res("core/screenquad"))
            .withFragmentShader(CHROMATIC_COMPOSITE_SHADER)
            .withBindGroupLayout(BindGroupLayouts.IN_SAMPLER)
            .withColorTargetState(new ColorTargetState(BlendFunction.ADDITIVE))
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .build();

    // CLAMP + NEAREST: no wrap past the edges, no interpolation between texels. What every binding read by
    // exact texel wants, palette strips, the block-atlas cutout mask, and the scene-depth sample.
    private static GpuSampler clampNearest() {
        return RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
    }

    // CLAMP + NEAREST sampler for the palette strip, colours are read by exact texelFetch, so no
    // wrap or interpolation is wanted.
    public static GpuSampler paletteSampler() {
        return clampNearest();
    }

    // REPEAT + LINEAR sampler for the scrolling, tiling grayscale glint texture. LINEAR (not NEAREST):
    // the animation scrolls the design via a texture matrix, and with NEAREST a slow scroll only changes
    // the sampled texel when it crosses a texel boundary, smooth in the high-res world view (the steps
    // spread across many pixels) but visibly CHOPPY at low speed in the small GUI item slot (few pixels,
    // synchronized steps). LINEAR interpolates between texels so sub-texel movement is smooth at any
    // resolution and speed, matching vanilla's glint (which also filters). Wrap/filter live on the
    // per-binding GpuSampler now (was glTexParameteri on the texture).
    public static GpuSampler glintSampler() {
        return RenderSystem.getSamplerCache().getRepeat(FilterMode.LINEAR);
    }

    // Builds a chromatic RenderType: whiteTex on Sampler0 (dummy), paletteTex on
    // Sampler1, the given layering, and the seed/speed/count-packed animation matrix from
    // chromaticMatrix.
    public static RenderType chromaticType(String name, Identifier whiteTex, Identifier paletteTex,
                                           LayeringTransform layering, Supplier<Matrix4f> animation) {
        return chromaticType(name, whiteTex, paletteTex, null, layering, animation);
    }

    // trim picks CHROMATIC_TRIM_IN / _OUT and binds its atlas.
    public static RenderType chromaticType(String name, Identifier whiteTex, Identifier paletteTex,
                                           @Nullable TrimMask trim, LayeringTransform layering,
                                           Supplier<Matrix4f> animation) {
        RenderPipeline pipeline = trim == null ? CHROMATIC : trim.inside() ? CHROMATIC_TRIM_IN : CHROMATIC_TRIM_OUT;
        RenderSetup.RenderSetupBuilder b = RenderSetup.builder(pipeline)
                .withTexture("Sampler0", whiteTex, GlintPipelines::glintSampler)
                .withTexture("Sampler1", paletteTex, GlintPipelines::paletteSampler);
        if (trim != null) b.withTexture("TrimSampler", trim.atlas(), GlintPipelines::clampNearest);
        return animated(name, b, layering, animation);
    }

    private static RenderType animated(String name, RenderSetup.RenderSetupBuilder setup, LayeringTransform layering,
                                       Supplier<Matrix4f> animation) {
        return RenderType.create(name, setup.setLayeringTransform(layering)
                .setTextureTransform(new TextureTransform(name + "|tex", animation))
                .createRenderSetup());
    }

    // Builds a post-Iris chromatic OVERLAY RenderType on CHROMATIC_OVERLAY: modelTex
    // on Sampler0 (the model texture, its alpha drives the cutout silhouette, so a rectangular elytra/armor
    // mesh rings only the real wing/armor shape), paletteTex on Sampler1, sceneDepth on
    // DepthSampler (the per-frame holder bound by CustomGlintRenderer.bindSceneDepth),
    // LayeringTransform.NO_LAYERING (it draws to its own target, not over the model), and the
    // seed/speed/count-packed animation matrix.
    public static RenderType chromaticOverlayType(String name, Identifier modelTex, Identifier paletteTex,
                                                  Identifier sceneDepth, Supplier<Matrix4f> animation) {
        return chromaticOverlayType(name, modelTex, paletteTex, sceneDepth, animation, false);
    }

    // wing=true routes onto CHROMATIC_OVERLAY_WING for thin double-sided equipment (elytra
    // wings), so the additive slick doesn't double where the two wing faces overlap.
    public static RenderType chromaticOverlayType(String name, Identifier modelTex, Identifier paletteTex,
                                                  Identifier sceneDepth, Supplier<Matrix4f> animation, boolean wing) {
        return chromaticOverlayType(wing ? CHROMATIC_OVERLAY_WING : CHROMATIC_OVERLAY, name, modelTex, paletteTex,
                sceneDepth, animation);
    }

    // Worn armor with a trim: CHROMATIC_OVERLAY_TRIM_IN / _OUT, with the trim atlas bound.
    public static RenderType chromaticOverlayType(String name, Identifier modelTex, Identifier paletteTex,
                                                  Identifier sceneDepth, Supplier<Matrix4f> animation, TrimMask trim) {
        return chromaticOverlayType(trim.inside() ? CHROMATIC_OVERLAY_TRIM_IN : CHROMATIC_OVERLAY_TRIM_OUT, name,
                modelTex, paletteTex, sceneDepth, animation, trim);
    }

    public static RenderType itemChromaticOverlayType(String name, Identifier modelTex, Identifier paletteTex,
                                                      Identifier sceneDepth, Supplier<Matrix4f> animation, TrimMask offTrim) {
        return chromaticOverlayType(CHROMATIC_OVERLAY_WING_TRIM_OUT, name, modelTex, paletteTex, sceneDepth, animation,
                offTrim);
    }

    // LOOSE-occlusion counterpart of chromaticOverlayType on CHROMATIC_OVERLAY_LOOSE, for
    // translucent entity-layer shells (slime outer cube). Identical payload; only the fragment shader's bias
    // differs.
    public static RenderType chromaticOverlayLooseType(String name, Identifier modelTex, Identifier paletteTex,
                                                       Identifier sceneDepth, Supplier<Matrix4f> animation) {
        return chromaticOverlayType(CHROMATIC_OVERLAY_LOOSE, name, modelTex, paletteTex, sceneDepth, animation);
    }

    private static RenderType chromaticOverlayType(RenderPipeline pipeline, String name, Identifier modelTex,
                                                   Identifier paletteTex, Identifier sceneDepth, Supplier<Matrix4f> animation) {
        return chromaticOverlayType(pipeline, name, modelTex, paletteTex, sceneDepth, animation, null);
    }

    private static RenderType chromaticOverlayType(RenderPipeline pipeline, String name, Identifier modelTex,
                                                   Identifier paletteTex, Identifier sceneDepth, Supplier<Matrix4f> animation,
                                                   @Nullable TrimMask trim) {
        RenderSetup.RenderSetupBuilder b = RenderSetup.builder(pipeline)
                .withTexture("Sampler0", modelTex)   // model texture: the cutout alpha-test silhouette
                .withTexture("Sampler1", paletteTex, GlintPipelines::paletteSampler)
                .withTexture("DepthSampler", sceneDepth, GlintPipelines::clampNearest);
        if (trim != null) b.withTexture("TrimSampler", trim.atlas(), GlintPipelines::clampNearest);
        return animated(name, b, LayeringTransform.NO_LAYERING, animation);
    }

    // Builds a post-Iris NORMAL-glint OVERLAY RenderType on GLINT_OVERLAY: grayDesign
    // on Sampler0 (the scrolling grayscale pattern, animated by animation exactly like the in-phase
    // RT), cutoutTex on Sampler1 (its alpha cuts the glint to the real model/sprite silhouette; pass
    // a white dummy for a full-shape fill), sceneDepth on DepthSampler (the per-frame holder bound by
    // CustomGlintRenderer.bindSceneDepth), and LayeringTransform.NO_LAYERING (it draws to its
    // own target). The per-layer glint colour rides the vertices (the drain passes it as tintedColor), so it
    // is not baked into the RenderType, mirroring the in-phase glint. Counterpart of
    // chromaticOverlayType for non-procedural designs.
    public static RenderType glintOverlayType(String name, Identifier grayDesign, Identifier cutoutTex,
                                              Identifier sceneDepth, Supplier<Matrix4f> animation) {
        return glintOverlayType(GLINT_OVERLAY, name, grayDesign, cutoutTex, sceneDepth, animation);
    }

    // wing=true routes onto GLINT_OVERLAY_WING for thin double-sided equipment (elytra
    // wings), so the additive glint doesn't double where the two wing faces overlap.
    public static RenderType glintOverlayType(String name, Identifier grayDesign, Identifier cutoutTex,
                                              Identifier sceneDepth, Supplier<Matrix4f> animation, boolean wing) {
        return glintOverlayType(wing ? GLINT_OVERLAY_WING : GLINT_OVERLAY, name, grayDesign, cutoutTex, sceneDepth, animation);
    }

    // Worn armor with a trim: GLINT_OVERLAY_TRIM_IN / _OUT, with the trim atlas bound.
    public static RenderType glintOverlayType(String name, Identifier grayDesign, Identifier cutoutTex,
                                              Identifier sceneDepth, Supplier<Matrix4f> animation, TrimMask trim) {
        return glintOverlayType(trim.inside() ? GLINT_OVERLAY_TRIM_IN : GLINT_OVERLAY_TRIM_OUT, name, grayDesign,
                cutoutTex, sceneDepth, animation, trim);
    }

    public static RenderType itemGlintOverlayType(String name, Identifier grayDesign, Identifier cutoutTex,
                                                  Identifier sceneDepth, Supplier<Matrix4f> animation, TrimMask offTrim) {
        return glintOverlayType(GLINT_OVERLAY_WING_TRIM_OUT, name, grayDesign, cutoutTex, sceneDepth, animation, offTrim);
    }

    // LOOSE-occlusion counterpart of glintOverlayType on GLINT_OVERLAY_LOOSE, for
    // translucent entity-layer shells (slime outer cube). Identical payload; only the fragment shader's bias
    // differs.
    public static RenderType glintOverlayLooseType(String name, Identifier grayDesign, Identifier cutoutTex,
                                                   Identifier sceneDepth, Supplier<Matrix4f> animation) {
        return glintOverlayType(GLINT_OVERLAY_LOOSE, name, grayDesign, cutoutTex, sceneDepth, animation);
    }

    private static RenderType glintOverlayType(RenderPipeline pipeline, String name, Identifier grayDesign,
                                               Identifier cutoutTex, Identifier sceneDepth, Supplier<Matrix4f> animation) {
        return glintOverlayType(pipeline, name, grayDesign, cutoutTex, sceneDepth, animation, null);
    }

    private static RenderType glintOverlayType(RenderPipeline pipeline, String name, Identifier grayDesign,
                                               Identifier cutoutTex, Identifier sceneDepth, Supplier<Matrix4f> animation,
                                               @Nullable TrimMask trim) {
        RenderSetup.RenderSetupBuilder b = RenderSetup.builder(pipeline)
                .withTexture("Sampler0", grayDesign, GlintPipelines::glintSampler)
                .withTexture("Sampler1", cutoutTex)   // model/atlas texture: the cutout alpha-test silhouette
                .withTexture("DepthSampler", sceneDepth, GlintPipelines::clampNearest);
        if (trim != null) b.withTexture("TrimSampler", trim.atlas(), GlintPipelines::clampNearest);
        return animated(name, b, LayeringTransform.NO_LAYERING, animation);
    }

    // Depth-only pre-pass RenderType for folded elytra/cape wings on WING_DEPTH:
    // cutout (the equipment texture) on Sampler0 drives the wing-shape alpha-test. It writes depth, not
    // colour, so no design/animation/scene depth is needed and the normal and chromatic wing colour passes
    // share it (depth depends only on geometry + cutout). Runs first in the overlay drain, into the isolated
    // target's depth, so the wing colour pass LEQUAL-tests against it.
    public static RenderType wingDepthType(String name, Identifier cutout) {
        RenderSetup setup = RenderSetup.builder(WING_DEPTH)
                .withTexture("Sampler0", cutout)
                .setLayeringTransform(LayeringTransform.NO_LAYERING)
                .createRenderSetup();
        return RenderType.create(name, setup);
    }

    // Chromatic block-model-layer RenderType on CHROMATIC_BLOCK: whiteTex on Sampler0
    // (dummy), paletteTex on Sampler1, and blockAtlas on Sampler2 (the cutout mask the
    // fragment shader alpha-tests). The block analog of chromaticType.
    public static RenderType chromaticBlockType(String name, Identifier whiteTex, Identifier paletteTex,
                                                Identifier blockAtlas, LayeringTransform layering, Supplier<Matrix4f> animation) {
        return animated(name, RenderSetup.builder(CHROMATIC_BLOCK)
                .withTexture("Sampler0", whiteTex, GlintPipelines::glintSampler)
                .withTexture("Sampler1", paletteTex, GlintPipelines::paletteSampler)
                .withTexture("Sampler2", blockAtlas, GlintPipelines::clampNearest), layering, animation);
    }

    // The chromatic animation matrix: the pattern-scale on the noise UV, taken about the UV CENTRE exactly
    // like itemAnimationMatrix / armorAnimationMatrix do for the texture designs. Scaling
    // from the raw origin instead pins the noise to the (0,0) corner of the surface, so turning the scale
    // knob looked like the slick was growing out of the item's top-left corner rather than getting denser in
    // place. The per-layer payload the immutable pipeline can't pass as a uniform is packed into spare matrix
    // slots the 2D UV transform never touches, m20=morph speed, m21=colour count,
    // m23=per-trim seed. The visible flow is driven by GameTime in the shader, so this matrix
    // itself need not animate.
    public static Matrix4f chromaticMatrix(double speed, float patternScale, int colorCount, float seedPacked) {
        float s = Math.max(0.0001f, patternScale); // floor: a 0 scale collapses the UV transform to a point
        Matrix4f m = animationMatrix().translation(0.5f, 0.5f, 0.0f);
        m.scale(s, s, 1.0f);
        m.translate(-0.5f, -0.5f, 0.0f);
        m.m20((float) speed);
        m.m21((float) colorCount);
        m.m23(seedPacked);
        return m;
    }

    // Builds a glint RenderType off GLINT_COLOR for the given grayscale texture,
    // layering transform, and animation matrix supplier. Item vs armor vs horse/mount differ only in
    // the layering (item/mount: LayeringTransform.NO_LAYERING; humanoid/elytra armor:
    // LayeringTransform.VIEW_OFFSET_Z_LAYERING to match armor_cutout_no_cull).
    public static RenderType glintType(String name, Identifier grayTexture,
                                       LayeringTransform layering, Supplier<Matrix4f> animation) {
        return glintType(name, GLINT_COLOR, grayTexture, layering, animation);
    }

    // As glintType(String, Identifier, LayeringTransform, Supplier) but on a specific glint
    // pipeline.
    public static RenderType glintType(String name, RenderPipeline pipeline, Identifier grayTexture,
                                       LayeringTransform layering, Supplier<Matrix4f> animation) {
        return glintType(name, pipeline, grayTexture, null, null, layering, animation);
    }

    // Block-model-layer glint RenderType on GLINT_BLOCK: grayTexture on Sampler0 (the glint
    // design) and blockAtlas on Sampler1 (the cutout mask the fragment shader alpha-tests). NEAREST
    // on the mask so the cutout edge stays crisp.
    public static RenderType blockGlintType(String name, Identifier grayTexture, Identifier blockAtlas,
                                            LayeringTransform layering, Supplier<Matrix4f> animation) {
        return animated(name, RenderSetup.builder(GLINT_BLOCK)
                .withTexture("Sampler0", grayTexture, GlintPipelines::glintSampler)
                .withTexture("Sampler1", blockAtlas, GlintPipelines::clampNearest), layering, animation);
    }

    // One-pass color layers and trim masks
    //
    // Variants of the glint programs above, picked by shader defines in the same files.
    //
    // MULTI draws every color of a simultaneous layer in one pass (glint_color): Sampler1 is the layer's
    // palette, one texel per color with its alpha, and each color samples the design at its own phase. It
    // writes the square root of the summed squares, so the GLINT blend adds what one pass per color added.
    // The phase step between neighboring colors rides TextureMat[2].xy (see withPhaseStep).
    //
    // TRIM_INSIDE / TRIM_OUTSIDE read the armor trim atlas (TrimSampler) at the piece's trim sprite and keep
    // the glint on the trim's texels only, or off them. The sprite rect rides TextureMat rows 2 and 3 of
    // columns 0 and 1 (see withTrimRect), which the 2D UV transform never reads.

    // The trim atlas a trim-masked glint reads.
    private static final BindGroupLayout TRIM_SAMPLER = BindGroupLayout.builder().withSampler("TrimSampler").build();

    private static RenderPipeline variant(RenderPipeline base, String location, String define,
                                          @Nullable BindGroupLayout layout) {
        RenderPipeline.Builder b = derive(base)
                .withLocation(CustomGlint.res("pipeline/" + location))
                .withShaderDefine(define);
        if (layout != null) b.withBindGroupLayout(layout);
        return b.build();
    }

    public static final RenderPipeline GLINT_MULTI = variant(GLINT_COLOR, "glint_multi", "MULTI", BindGroupLayouts.SAMPLER1);
    public static final RenderPipeline GLINT_LEQUAL_MULTI = variant(GLINT_LEQUAL, "glint_lequal_multi", "MULTI", BindGroupLayouts.SAMPLER1);
    public static final RenderPipeline GLINT_TRIM_IN = variant(GLINT_COLOR, "glint_trim_in", "TRIM_INSIDE", TRIM_SAMPLER);
    public static final RenderPipeline GLINT_TRIM_OUT = variant(GLINT_COLOR, "glint_trim_out", "TRIM_OUTSIDE", TRIM_SAMPLER);
    public static final RenderPipeline GLINT_MULTI_TRIM_IN = variant(GLINT_MULTI, "glint_multi_trim_in", "TRIM_INSIDE", TRIM_SAMPLER);
    public static final RenderPipeline GLINT_MULTI_TRIM_OUT = variant(GLINT_MULTI, "glint_multi_trim_out", "TRIM_OUTSIDE", TRIM_SAMPLER);
    public static final RenderPipeline CHROMATIC_TRIM_IN = variant(CHROMATIC, "chromatic_trim_in", "TRIM_INSIDE", TRIM_SAMPLER);
    public static final RenderPipeline CHROMATIC_TRIM_OUT = variant(CHROMATIC, "chromatic_trim_out", "TRIM_OUTSIDE", TRIM_SAMPLER);
    public static final RenderPipeline GLINT_OVERLAY_TRIM_IN = variant(GLINT_OVERLAY, "glint_overlay_trim_in", "TRIM_INSIDE", TRIM_SAMPLER);
    public static final RenderPipeline GLINT_OVERLAY_TRIM_OUT = variant(GLINT_OVERLAY, "glint_overlay_trim_out", "TRIM_OUTSIDE", TRIM_SAMPLER);
    public static final RenderPipeline CHROMATIC_OVERLAY_TRIM_IN = variant(CHROMATIC_OVERLAY, "chromatic_overlay_trim_in", "TRIM_INSIDE", TRIM_SAMPLER);
    public static final RenderPipeline CHROMATIC_OVERLAY_TRIM_OUT = variant(CHROMATIC_OVERLAY, "chromatic_overlay_trim_out", "TRIM_OUTSIDE", TRIM_SAMPLER);
    // A flat item's overlays are on the wing pipelines, so the piece's glint kept off its trim is too.
    public static final RenderPipeline GLINT_OVERLAY_WING_TRIM_OUT = variant(GLINT_OVERLAY_WING, "glint_overlay_wing_trim_out", "TRIM_OUTSIDE", TRIM_SAMPLER);
    public static final RenderPipeline CHROMATIC_OVERLAY_WING_TRIM_OUT = variant(CHROMATIC_OVERLAY_WING, "chromatic_overlay_wing_trim_out", "TRIM_OUTSIDE", TRIM_SAMPLER);

    // A piece's trim sprite on the armor trim atlas, and which side of it a glint keeps.
    public record TrimMask(Identifier atlas, float u0, float v0, float u1, float v1, boolean inside) {}

    // The next color's phase offset in a MULTI pass. The per-color passes shift each color by 1/colors of a
    // phase along the scroll direction (along U for a static layer), outside the pattern scale.
    public static Matrix4f withPhaseStep(Matrix4f m, float stepU, float stepV) {
        m.m20(stepU);
        m.m21(stepV);
        return m;
    }

    public static Matrix4f withTrimRect(Matrix4f m, @Nullable TrimMask trim) {
        if (trim == null) return m;
        m.m02(trim.u0());
        m.m03(trim.v0());
        m.m12(trim.u1());
        m.m13(trim.v1());
        return m;
    }

    // The phase step between neighboring colors of a layer with this scroll and color count.
    public static float[] phaseStep(int scrollDir, int colorCount) {
        float[] dir = scrollDir == CustomGlint.SCROLL_STATIC ? SU_STATIC_PHASE : scrollUnit(scrollDir);
        int n = Math.max(1, colorCount);
        return new float[]{dir[0] / n, dir[1] / n};
    }

    // A glint type on any of the glint_color pipelines. palette goes to Sampler1 (MULTI), trim's atlas to
    // TrimSampler.
    public static RenderType glintType(String name, RenderPipeline pipeline, Identifier grayTexture,
                                       @Nullable Identifier palette, @Nullable TrimMask trim,
                                       LayeringTransform layering, Supplier<Matrix4f> animation) {
        RenderSetup.RenderSetupBuilder b = RenderSetup.builder(pipeline)
                .withTexture("Sampler0", grayTexture, GlintPipelines::glintSampler);
        if (palette != null) b.withTexture("Sampler1", palette, GlintPipelines::paletteSampler);
        if (trim != null) b.withTexture("TrimSampler", trim.atlas(), GlintPipelines::clampNearest);
        return animated(name, b, layering, animation);
    }

    // Item-glint animation (forGlint variant)

    /** Unit UV-drift vector for a {@link CustomGlint} {@code SCROLL_*} direction. The pattern *appears* to
     *  move opposite to the UV drift, so these are negated from the screen direction: e.g. East (pattern
     *  moves right) drifts UV left (-U). Texture-V runs DOWN, so North (pattern up) drifts +V.
     *  {@code SCROLL_STATIC} returns (0,0). */
    public static float[] scrollUnit(int scrollDir) {
        return switch (scrollDir) {
            case CustomGlint.SCROLL_E  -> SU_E;
            case CustomGlint.SCROLL_NE -> SU_NE;
            case CustomGlint.SCROLL_N  -> SU_N;
            case CustomGlint.SCROLL_NW -> SU_NW;
            case CustomGlint.SCROLL_W  -> SU_W;
            case CustomGlint.SCROLL_SW -> SU_SW;
            case CustomGlint.SCROLL_S  -> SU_S;
            case CustomGlint.SCROLL_SE -> SU_SE;
            default -> SU_STATIC; // SCROLL_STATIC
        };
    }

    // Shared immutable unit-drift vectors (callers only read them), avoids a per-draw float[] allocation,
    // since the animation-matrix suppliers evaluate scrollUnit every frame. 0.70710677 = 1/√2, the
    // diagonal component that keeps the diagonal directions unit length.
    private static final float[] SU_E = {-1f, 0f}, SU_NE = {-0.70710677f, 0.70710677f},
            SU_N = {0f, 1f}, SU_NW = {0.70710677f, 0.70710677f}, SU_W = {1f, 0f},
            SU_SW = {0.70710677f, -0.70710677f}, SU_S = {0f, -1f}, SU_SE = {-0.70710677f, -0.70710677f},
            SU_STATIC = {0f, 0f},
            // a static layer fans its colors out along U alone (see scrollTranslation)
            SU_STATIC_PHASE = {1f, 0f};

    // The item-glint scroll matrix: a plain centre-scale plus an additive drift along scrollDir
    // at the wall-clock rate (or a frozen scrollOffset when scrollDir == SCROLL_STATIC).
    // The motif orientation is fixed (no rotation) so changing direction only changes the drift, not the
    // pattern, and it matches the GUI overlay shader (gui_item_glint.fsh) exactly. scaleU/scaleV
    // are atlas-calibrated. (Earlier builds baked the vanilla three-rotation glint scroll here, which gives
    // a richer "flow" but cannot be separated into an independent drift direction.)
    public static Matrix4f itemAnimationMatrix(double speed, float scaleU, float scaleV, float patternScale,
                                               int colorIdx, int colorCount, int scrollDir, float scrollOffset) {
        float phase = (float) colorIdx / Math.max(1, colorCount);
        // Drift first, then scale about the texture centre (0.5, 0.5). Centre-pivot scaling keeps the pattern
        // from sliding off as patternScale grows (was most visible drifting a shield's glint downward).
        Matrix4f m = scrollTranslation(speed, phase, scrollDir, scrollOffset);
        m.translate(0.5f, 0.5f, 0.0f);
        m.scale(scaleU * patternScale, scaleV * patternScale, 1.0f);
        m.translate(-0.5f, -0.5f, 0.0f);
        return m;
    }

    // Armor / horse-armor / entity-body scroll matrix: the directional-drift form of
    // itemAnimationMatrix (so the scrollDir/scrollOffset controls work on worn armor and
    // entities the same as on flat items), but scaled by patternScale alone, these surfaces sample
    // their own 0..1 model UV, so there is no block-atlas scaleU/scaleV calibration. Replaces the old
    // rotation-only glint matrix, which ignored the scroll direction entirely.
    public static Matrix4f armorAnimationMatrix(double speed, float patternScale, int colorIdx, int colorCount,
                                                int scrollDir, float scrollOffset) {
        float phase = (float) colorIdx / Math.max(1, colorCount);
        Matrix4f m = scrollTranslation(speed, phase, scrollDir, scrollOffset);
        m.translate(0.5f, 0.5f, 0.0f);
        m.scale(patternScale);
        m.translate(-0.5f, -0.5f, 0.0f);
        return m;
    }

    /** A new matrix translated by the animated UV drift the item and armor scroll matrices share. Timing mirrors
     *  vanilla's enchantment-glint cadence (GlintTexture): wall-clock scaled 8x by speed, then folded through a
     *  110000 ms slow carrier and a 30000 ms fast wobble that sum into the drift. Every glint RenderType
     *  evaluates this each frame, so it builds no array on the way. */
    private static Matrix4f scrollTranslation(double speed, float phase, int scrollDir, float scrollOffset) {
        if (scrollDir == CustomGlint.SCROLL_STATIC) {
            // No animation, so each color of a simultaneous layer would otherwise sample the SAME UV and
            // stack exactly on top of one another. Spread them by their phase (same per-color offset the
            // animated path folds into f) so the colors fan out across the pattern instead of overlapping.
            return animationMatrix().translation(scrollOffset + phase, 0.0f, 0.0f);
        }
        long t = (long) (Util.getMillis() * 8.0 * speed);
        float f  = (float) (t % 110000L) / 110000.0F + phase;
        float f1 = (float) (t % 30000L)  /  30000.0F;
        float[] dir = scrollUnit(scrollDir);
        return animationMatrix().translation((f + f1) * dir[0], (f + f1) * dir[1], 0.0f);
    }

    // On while GlintBatch.prepare reads its draws' texture matrices: it copies each into the draw's own before it
    // asks for the next, so they share one. Off, a matrix goes to vanilla's
    // RenderType.prepare, whose uniform storage keeps the last transform it wrote to skip an equal one; a shared
    // matrix there would equal itself and the next glint type's write would be skipped.
    static boolean sharedAnimationMatrix;
    private static final Matrix4f ANIMATION_SCRATCH = new Matrix4f();

    private static Matrix4f animationMatrix() {
        return sharedAnimationMatrix ? ANIMATION_SCRATCH : new Matrix4f();
    }

    // Isolated glow-outline pipeline (parallel framegraph outline target)
    //
    // Replaces the dead-end per-pixel-depth stencil band ring the 1.20.1/1.21.1 builds used (the stencil
    // two-pass outline, removed in 26.1). That ring flickered/dropped at silhouette edges because the
    // dilated band's depth is unusable there regardless of bias, confirmed dead end. Two stages:
    //  1. GLOW_MASK_PIPE, ONE render of each glowing model into our own isolated mask target,
    //     depth test ALWAYS_PASS (marks the whole outer shape). core/glow_silhouette decides occlusion
    //     per-fragment by sampling the full-res scene depth (DepthSampler) and encodes shape + visibility
    //     + object id into alpha. Collapses the earlier two passes (full-shape + visible) and
    //     the separate depth-downsample pass into one, halving per-mob CPU emit and GPU silhouette fill.
    //  2. GLOW_COMPOSITE_ID_PIPE, one fullscreen pass that turns the mask into rings (post/glow_outline_id),
    //     per-object id-aware so adjacent/overlapping glows keep separate outlines instead of merging. The
    //     mask packs object id + visibility into alpha; the composite rings a pixel where a DIFFERENT
    //     object's visible silhouette is within reach.

    // SINGLE combined-mask pipeline (replaces the old separate GLOW_SILHOUETTE + GLOW_SHAPE passes).
    // One model render per mob produces both shape and per-fragment visibility, encoded in alpha by
    // core/glow_silhouette, occlusion against the WORLD is decided in-shader by sampling the full-res
    // scene depth (DepthSampler) and writing a visibility flag in alpha.
    //
    // Depth state: GREATER_THAN_OR_EQUAL (reversed-Z nearer-or-equal) + depth WRITE against the mask target's OWN depth (cleared to far
    // each frame, separate from the sampled scene depth). This is purely an INTER-MOB early-Z optimization
    // for the "cram space of glowing mobs" case: without it the old ALWAYS_PASS mask fully rasterized
    // every mob behind every other mob (no early rejection) → enormous full-res overdraw. With it, only
    // the front-most mob per pixel runs the fragment shader; the hidden ones are early-Z rejected. It does
    // NOT change the result: a nearer mob only suppresses pixels that are interior to its own silhouette,
    // which the composite discards anyway, and the nearer mob's world-visibility flag is the correct one
    // there (anything behind it is occluded by it). DepthSampler is added on top of OUTLINE_NO_CULL's
    // Sampler0; output target is overridden at draw time via RenderSystem.outputColor/DepthTextureOverride
    // to our mask target.
    public static final RenderPipeline GLOW_MASK_PIPE = derive(RenderPipelines.OUTLINE_NO_CULL)
            .withLocation(CustomGlint.res("pipeline/glow_mask"))
            .withVertexShader(GLOW_SILHOUETTE_SHADER)
            .withFragmentShader(GLOW_SILHOUETTE_SHADER)
            .withBindGroupLayout(DEPTH_SAMPLER)
            // ENTITY: the mask consumer writes that layout directly (GlintBatch.mask).
            .withVertexBinding(0, DefaultVertexFormat.ENTITY)
            .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, true, 0.0f, 0.0f))
            .withColorTargetState(ColorTargetState.DEFAULT)
            .build();

    // Combined glow-mask RenderType for GLOW_MASK_PIPE: Sampler0 = the entity texture (drives
    // the silhouette alpha-discard), DepthSampler = the full-res scene depth (bound by Identifier via a
    // per-frame-updated holder, see CustomGlintRenderer.bindSceneDepth) so the shader can do the
    // per-fragment occlusion test. Clamp/nearest on the depth so edge UVs don't wrap.
    public static RenderType glowMaskType(String name, Identifier texture, Identifier sceneDepth) {
        RenderSetup setup = RenderSetup.builder(GLOW_MASK_PIPE)
                .withTexture("Sampler0", texture)
                .withTexture("DepthSampler", sceneDepth, GlintPipelines::clampNearest)
                .setOutputTarget(OutputTarget.MAIN_TARGET)
                .createRenderSetup();
        return RenderType.create(name, setup);
    }

    // Bilinear upscale of the half-res ring onto the main target (blended).
    public static final RenderPipeline GLOW_UPSCALE_PIPE = RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
            .withLocation(CustomGlint.res("pipeline/glow_upscale"))
            .withVertexShader(CustomGlint.res("core/screenquad"))
            .withFragmentShader(CustomGlint.res("post/glow_upscale"))
            .withBindGroupLayout(BindGroupLayouts.IN_SAMPLER)
            .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
            .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
            .build();

    // The widest ring in post/glow_outline_id's THICKNESS table (first-person held), in mask texels.
    public static final int MAX_GLOW_SEARCH = 7;

    // Per-object id-aware ring composite, single fullscreen pass (replaces the separable glow_dilate
    // pair). Reads the mask (per-object id + visibility packed in alpha by core/glow_silhouette) and rings
    // each object separately, so adjacent/overlapping glows don't fuse into one union ring. screenquad
    // vertex + post/glow_outline_id fragment; driven via RenderPass.setPipeline, so every variant must be
    // registered through RegisterRenderPipelinesEvent, see CustomGlintClientInit.
    // One variant per kernel radius (index = GLOW_SEARCH, index 0 unused). The kernel is the cost of the pass
    // and most rings need far less than 7. A compile-time radius keeps a fixed loop the driver can unroll.
    public static final RenderPipeline[] GLOW_COMPOSITE_ID_PIPES = new RenderPipeline[MAX_GLOW_SEARCH + 1];
    static {
        for (int s = 1; s <= MAX_GLOW_SEARCH; s++) {
            GLOW_COMPOSITE_ID_PIPES[s] = RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
                    .withLocation(CustomGlint.res("pipeline/glow_outline_id_" + s))
                    .withVertexShader(CustomGlint.res("core/screenquad"))
                    .withFragmentShader(CustomGlint.res("post/glow_outline_id"))
                    .withShaderDefine("GLOW_SEARCH", s)
                    .withBindGroupLayout(BindGroupLayouts.PROJECTION)
                    .withBindGroupLayout(GLOW_COMPOSITE_SAMPLERS)
                    .withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT))
                    .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                    .build();
        }
    }

    // The same composites for a mask that holds one object and no other (a held item, a GUI figure): SINGLE_OBJECT
    // drops every texel inside the shape before the kernel, where a ring could only come from another object.
    public static final RenderPipeline[] GLOW_COMPOSITE_SINGLE_PIPES = new RenderPipeline[MAX_GLOW_SEARCH + 1];
    static {
        for (int s = 1; s <= MAX_GLOW_SEARCH; s++) {
            GLOW_COMPOSITE_SINGLE_PIPES[s] = derive(GLOW_COMPOSITE_ID_PIPES[s])
                    .withLocation(CustomGlint.res("pipeline/glow_outline_id_single_" + s))
                    .withShaderDefine("SINGLE_OBJECT")
                    .build();
        }
    }

    public static RenderPipeline glowCompositePipe(int search, boolean single) {
        return (single ? GLOW_COMPOSITE_SINGLE_PIPES : GLOW_COMPOSITE_ID_PIPES)[Math.clamp(search, 1, MAX_GLOW_SEARCH)];
    }

    // The composite's exterior early-out. GLOW_ROW_SCAN_PIPES write each pixel's nearest visible source in its
    // row (post/glow_rowscan) into a target the mask's size, and GLOW_COMPOSITE_ROW_PIPES are the composite
    // reading it (USE_ROW_SCAN): a pixel with no source in reach leaves after one column of taps instead of the
    // whole disk, and the kernel skips each row's texels nearer than the row's distance. One variant per radius,
    // like the composite.
    private static final BindGroupLayout ROW_SCAN_SAMPLERS = BindGroupLayout.builder().withSampler("MaskSampler").build();
    private static final BindGroupLayout ROW_SAMPLER = BindGroupLayout.builder().withSampler("RowSampler").build();
    public static final RenderPipeline[] GLOW_ROW_SCAN_PIPES = new RenderPipeline[MAX_GLOW_SEARCH + 1];
    public static final RenderPipeline[] GLOW_COMPOSITE_ROW_PIPES = new RenderPipeline[MAX_GLOW_SEARCH + 1];
    static {
        for (int s = 1; s <= MAX_GLOW_SEARCH; s++) {
            GLOW_ROW_SCAN_PIPES[s] = RenderPipeline.builder(RenderPipelines.GLOBALS_SNIPPET)
                    .withLocation(CustomGlint.res("pipeline/glow_rowscan_" + s))
                    .withVertexShader(CustomGlint.res("core/screenquad"))
                    .withFragmentShader(CustomGlint.res("post/glow_rowscan"))
                    .withShaderDefine("GLOW_SEARCH", s)
                    .withBindGroupLayout(ROW_SCAN_SAMPLERS)
                    .withColorTargetState(ColorTargetState.DEFAULT)
                    .withPrimitiveTopology(PrimitiveTopology.TRIANGLES)
                    .build();
            GLOW_COMPOSITE_ROW_PIPES[s] = derive(GLOW_COMPOSITE_ID_PIPES[s])
                    .withLocation(CustomGlint.res("pipeline/glow_outline_id_row_" + s))
                    .withShaderDefine("USE_ROW_SCAN")
                    .withBindGroupLayout(ROW_SAMPLER)
                    .build();
        }
    }

    public static RenderPipeline glowRowScanPipe(int search) {
        return GLOW_ROW_SCAN_PIPES[Math.clamp(search, 1, MAX_GLOW_SEARCH)];
    }

    public static final RenderPipeline[] GLOW_COMPOSITE_ROW_SINGLE_PIPES = new RenderPipeline[MAX_GLOW_SEARCH + 1];
    static {
        for (int s = 1; s <= MAX_GLOW_SEARCH; s++) {
            GLOW_COMPOSITE_ROW_SINGLE_PIPES[s] = derive(GLOW_COMPOSITE_ROW_PIPES[s])
                    .withLocation(CustomGlint.res("pipeline/glow_outline_id_row_single_" + s))
                    .withShaderDefine("SINGLE_OBJECT")
                    .build();
        }
    }

    public static RenderPipeline glowCompositeRowPipe(int search, boolean single) {
        return (single ? GLOW_COMPOSITE_ROW_SINGLE_PIPES : GLOW_COMPOSITE_ROW_PIPES)[Math.clamp(search, 1, MAX_GLOW_SEARCH)];
    }
}
