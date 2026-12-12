package net.tunamods.customglint.common.mixin;

import com.google.common.collect.MapMaker;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import org.spongepowered.asm.mixin.Final;
import net.tunamods.customglint.common.client.NoShrinkMap;
import net.tunamods.customglint.common.client.StartedFixedBuffers;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;
import java.util.SequencedMap;
import java.util.Set;

/**
 * Draws the glint layers a source's items sent to the private GUI source (CustomGlintRenderer#glintBuffer, for a
 * source whose fixed buffers refuse our types) once that source has drawn everything it started, so the glint
 * draws after its item and tests against the item's depth. endBatch() ends each type through endBatch(RenderType),
 * so a source that flushes either way reaches the empty check.
 *
 * <p>Also reuses the BufferBuilder of every fixed-buffer type. getBuffer makes a new one each time such a type starts
 * a batch, and the GUI flushes after every icon, so an icon's sheet and each glint layer started one per icon: 101 KB a
 * frame in a screen of 8x8 icons (JFR). A stable builder also lets CustomGlintRenderer.combine hand back the same
 * GlintLink. A builder is only reused after its batch ended, reset to what its constructor leaves, and never for a
 * format Iris extends at construction (BLOCK, NEW_ENTITY, POSITION_COLOR_TEX_LIGHTMAP) while a pack is active. Each
 * fixed ByteBufferBuilder belongs to one type, so a reused builder keeps the format and mode it was built with.
 */
@Mixin(MultiBufferSource.BufferSource.class)
public class BufferSourceMixin {

    @Shadow @Final @Mutable protected Map<RenderType, BufferBuilder> startedBuilders;

    // Vanilla's HashMap makes a node for every type that starts a batch, and a GUI flushes after every icon: a node
    // per type per icon (34 KB a frame in a screen of 8x8 icons, JFR, under getBuffer from applyGlint and glintBuffer).
    // An open-addressing map with the same equals semantics allocates nothing per put, once it stops resizing: a world
    // batch starts a few hundred glint types and removes each at its end, so a map that shrinks regrew every frame
    // (rehash under glintBuffer, JFR). The field is declared Map and no installed mod reads it but this mixin (every
    // mod jar searched), so the type swap is invisible to them.
    @Inject(method = "<init>", at = @At("RETURN"))
    private void cg_openAddressedStarted(CallbackInfo ci) {
        startedBuilders = new NoShrinkMap<>();
    }

    // endBatch() walks the fixed types that have a batch to end, not every fixed type (StartedFixedBuffers).
    @Redirect(method = "endBatch()V",
            at = @At(value = "INVOKE", target = "Ljava/util/SequencedMap;keySet()Ljava/util/Set;"), require = 0)
    private Set<RenderType> cg_startedFixed(SequencedMap<RenderType, ByteBufferBuilder> fixed) {
        return StartedFixedBuffers.of(fixed, startedBuilders);
    }

    // keyed by the fixed ByteBufferBuilder, which belongs to one type in one source; weak, so an evicted type's goes
    @Unique
    private static final Map<ByteBufferBuilder, BufferBuilder> CG_BUILDERS = new MapMaker().weakKeys().makeMap();

    @Inject(method = "endBatch(Lnet/minecraft/client/renderer/RenderType;)V", at = @At("RETURN"))
    private void cg_drainOverflow(RenderType renderType, CallbackInfo ci) {
        if (startedBuilders.isEmpty())
            CustomGlintRenderer.drainOverflowFor((MultiBufferSource.BufferSource) (Object) this);
    }

    @WrapOperation(method = "getBuffer",
            at = @At(value = "NEW", target = "(Lcom/mojang/blaze3d/vertex/ByteBufferBuilder;Lcom/mojang/blaze3d/vertex/VertexFormat$Mode;Lcom/mojang/blaze3d/vertex/VertexFormat;)Lcom/mojang/blaze3d/vertex/BufferBuilder;",
                     ordinal = 0),
            require = 0)
    private BufferBuilder cg_reuseBuilder(ByteBufferBuilder bytes, VertexFormat.Mode mode, VertexFormat format,
                                          Operation<BufferBuilder> original) {
        if (cg_irisExtends(format) && CustomGlintRenderer.isShaderPackActive()) {
            return original.call(bytes, mode, format);
        }
        BufferBuilder cached = CG_BUILDERS.get(bytes);
        if (cached != null) {
            BufferBuilderAccessor acc = (BufferBuilderAccessor) cached;
            // a mod's source could hold one ByteBufferBuilder under two types; a builder only serves its own layout
            if (!acc.cg$building() && acc.cg$format() == format && acc.cg$mode() == mode) {
                acc.cg$setVertices(0);
                acc.cg$setVertexPointer(-1L);
                acc.cg$setElementsToFill(0);
                acc.cg$setBuilding(true);
                return cached;
            }
        }
        BufferBuilder made = original.call(bytes, mode, format);
        CG_BUILDERS.put(bytes, made);
        return made;
    }

    @Unique
    private static boolean cg_irisExtends(VertexFormat format) {
        return format == DefaultVertexFormat.BLOCK || format == DefaultVertexFormat.NEW_ENTITY
                || format == DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP;
    }
}
