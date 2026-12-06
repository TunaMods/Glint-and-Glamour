package net.tunamods.customglint.module.item;

import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.FMLEnvironment;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.guide.GlintGuide;
import net.tunamods.customglint.module.guide.client.GlintGuideClient;

public class GlintGuideItem extends Item {

    // The Quasar trim's layers.
    static final CustomGlint.Data TYPE_GLINT = new CustomGlint.Data(new CustomGlint.Layer[]{
            new CustomGlint.Layer(CustomGlint.PLASMA, new int[]{ 0xFFFF40C0, 0xFF40C0FF }, 1.0f, true, 2.5f, true),
            new CustomGlint.Layer(CustomGlint.SPARKLE, new int[]{ 0xFFFFFFFF, 0xFFFFE066 }, 0.3f, true, 4.0f, true),
            new CustomGlint.Layer(CustomGlint.HALO, new int[]{ 0xFFFF80E0 }, 0.6f, true, 2.0f, true) });

    // Glow is per-stack NBT, never type-wide, so GlintGuide.create writes these.
    public static final int[] GLOW_COLORS = { 0xFFFF40C0, 0xFF40C0FF };

    public GlintGuideItem(Properties properties) {
        super(properties);
    }

    // The Quasar trim's name color.
    private static final int NAME_RGB = 0xFF40C0;

    @Override
    public Component getName(ItemStack stack) {
        return super.getName(stack).copy().withStyle(style -> style.withColor(NAME_RGB));
    }

    @Override
    public ItemStack getDefaultInstance() {
        return GlintGuide.create();
    }

    @Override
    public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
        if (level.isClientSide() && FMLEnvironment.dist == Dist.CLIENT) GlintGuideClient.open();
        return InteractionResultHolder.sidedSuccess(player.getItemInHand(hand), level.isClientSide());
    }
}