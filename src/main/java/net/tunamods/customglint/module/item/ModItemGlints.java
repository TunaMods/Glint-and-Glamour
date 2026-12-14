package net.tunamods.customglint.module.item;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.tunamods.customglint.common.CustomGlint;

/**
 * Type-wide glints rather than NBT, so a stack made any other way (/give, the guide's pages, another mod's loot) shows
 * them, and every stack of the item stacks with the others.
 */
public final class ModItemGlints {
    private ModItemGlints() {}

    // Common setup, main thread.
    public static void register() {
        CustomGlint.registerItemGlint(ModItems.GLINT_TEAR_SIMULTANEOUS.get(), ModItems.GLINT_TEAR_SIMULTANEOUS.get().typeGlint());
        CustomGlint.registerItemGlint(ModItems.GLINT_TEAR_SEQUENTIAL.get(), ModItems.GLINT_TEAR_SEQUENTIAL.get().typeGlint());
        CustomGlint.registerItemGlint(ModItems.GLINT_LAYER_TEAR.get(), GlintLayerTearItem.TYPE_GLINT);
        CustomGlint.registerItemGlint(ModItems.GLINT_BLACK_TEAR.get(), GlintBlackTearItem.TYPE_GLINT);
        CustomGlint.registerItemGlint(ModItems.GLINT_MOB_TEAR.get(), GlintMobTearItem.TYPE_GLINT);
        CustomGlint.registerItemGlint(ModItems.RAINBOW_DYE.get(), RainbowDyeItem.TYPE_GLINT);
        CustomGlint.registerItemGlint(ModItems.GLINT_GUIDE.get(), GlintGuideItem.TYPE_GLINT);
    }

    // No player path may add to, change or strip these items' glint and glow. The Glint Bag's is its auto-collect
    // light; a loaded Mob Glint Tear's came from the player, so it is exempt. Commands and glint rules skip this.
    public static boolean keepsOwnLook(ItemStack stack) {
        Item item = stack.getItem();
        if (item instanceof GlintMobTearItem) return !GlintMobTearItem.isLoaded(stack);
        return item instanceof GlintTearItem || item instanceof GlintLayerTearItem || item instanceof GlintBlackTearItem
                || item instanceof RainbowDyeItem || item instanceof GlintGuideItem || item instanceof GlintBagItem;
    }

    // A single-layer glint, as the old getDefaultInstance() wrote it.
    static CustomGlint.Data single(ResourceLocation design, int[] colors, boolean simultaneous) {
        return new CustomGlint.Data(new CustomGlint.Layer[]{
                new CustomGlint.Layer(design, colors, 1.0f, true, 1.0f, simultaneous) });
    }

    // Server side, from inventoryTick, so an older stack stacks with plain ones. Only an exact copy of typeGlint
    // goes; a glint applied on purpose stays.
    static void dropLegacyGlint(ItemStack stack, Level level, CustomGlint.Data typeGlint) {
        if (level.isClientSide || !CustomGlint.has(stack)) return;
        if (!typeGlint.equals(CustomGlint.read(stack))) return;
        CustomGlint.remove(stack);
        CompoundTag tag = stack.getTag();
        // an empty tag still differs from none, and would keep the stacks apart
        if (tag != null && tag.isEmpty()) stack.setTag(null);
    }
}
