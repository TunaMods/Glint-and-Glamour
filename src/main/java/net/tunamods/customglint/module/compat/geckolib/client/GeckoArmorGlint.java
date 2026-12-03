package net.tunamods.customglint.module.compat.geckolib.client;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.module.compat.client.WornGlintTee;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** GeckoLib armor draws through vanilla's armor render type, so it takes the ARMOR surface. */
public final class GeckoArmorGlint {
    private GeckoArmorGlint() {}

    private static final WornGlintTee TEE = new WornGlintTee(CustomGlintRenderer.ARMOR, GlintProfiler.Stat.COMPAT_GECKOLIB);

    // actuallyRender's own arguments, from its HEAD to its RETURN. Render thread only.
    private static RenderType currentType;
    private static MultiBufferSource currentSource;

    private static final String GEO_ITEM = "software.bernie.geckolib.animatable.GeoItem";
    private static final Map<Item, Boolean> GEO_ARMOR = new ConcurrentHashMap<>();

    // Client setup. In the world the tee glints GeckoLib armor inside GeckoLib's own draw, so the vanilla
    // armor layer leaves it alone there; its re-render of the piece ran the Geo render again, which the tee
    // caught as well. Off the world (the inventory preview) the tee is off and the armor layer glints it.
    public static void wire() {
        CustomGlintRenderer.addArmorGlintedElsewhere(stack -> CustomGlintRenderer.isRenderingWorld()
                && GEO_ARMOR.computeIfAbsent(stack.getItem(), item -> WornGlintTee.implementsNamed(item.getClass(), GEO_ITEM)));
    }

    public static void stash(Entity entity, ItemStack stack) {
        TEE.arm(entity instanceof LivingEntity living ? living : null, stack);
    }

    // The glow trace follows this texture, so cutout holes don't outline.
    public static RenderType stashTexture(RenderType rt) {
        currentType = rt;
        return rt;
    }

    // wrapGlint asks this source for the mesh's own buffer again.
    public static MultiBufferSource stashBufferSource(MultiBufferSource bufferSource) {
        currentSource = bufferSource;
        return bufferSource;
    }

    public static VertexConsumer wrapGlint(VertexConsumer base) {
        return TEE.wrap(base, currentSource, currentType);
    }

    // The stack stays named: GeckoLib may run actuallyRender again for the same piece before the next
    // prepForRender.
    public static void flush() {
        TEE.flush(false);
        currentType = null;
        currentSource = null;
    }
}
