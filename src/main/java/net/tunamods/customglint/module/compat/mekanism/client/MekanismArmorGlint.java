package net.tunamods.customglint.module.compat.mekanism.client;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.client.extensions.common.IClientItemExtensions;
import net.tunamods.customglint.common.GlintProfiler;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.module.compat.client.WornGlintTee;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Mekanism draws the MekaSuit, Jetpacks, Free Runners and the Scuba set through ICustomArmor.render from a layer of its
 * own. They are still ArmorItems, so the vanilla armor layer would glint a plain armor model no Mekanism piece uses;
 * wire has it leave them to this in the world.
 *
 * <p>ENTITY surface (EQUAL, NO_LAYERING): MekanismRenderType sets no layering shard, so it writes raw depth, and
 * ARMOR's VIEW_OFFSET_Z_LAYERING tests at D-epsilon and never matches, which made every layer vanish.
 */
public final class MekanismArmorGlint {
    private MekanismArmorGlint() {}

    private static final WornGlintTee TEE = new WornGlintTee(CustomGlintRenderer.ENTITY, GlintProfiler.Stat.COMPAT_MEKANISM);

    private static final String SPECIAL_GEAR = "mekanism.client.render.armor.ISpecialGear";
    private static final Map<Item, Boolean> SPECIAL = new ConcurrentHashMap<>();

    public static void wire() {
        CustomGlintRenderer.addArmorGlintedElsewhere(stack -> CustomGlintRenderer.isRenderingWorld()
                && SPECIAL.computeIfAbsent(stack.getItem(), item -> WornGlintTee.implementsNamed(
                        IClientItemExtensions.of(item).getClass(), SPECIAL_GEAR)));
    }

    // Every getFoilBufferDirect call until flush belongs to this piece, so wrap can't catch unrelated draws.
    public static void arm(LivingEntity entity, ItemStack stack) {
        TEE.armWornPiece(entity, stack);
    }

    public static boolean isArmed() {
        return TEE.isArmed();
    }

    public static VertexConsumer wrap(VertexConsumer base, MultiBufferSource source, RenderType rt) {
        return TEE.wrap(base, source, rt);
    }

    public static void flush() {
        TEE.flushWornPiece();
    }
}
