package net.tunamods.customglint.common;

import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.entity.living.LivingDropsEvent;
import net.minecraftforge.event.entity.player.ItemFishedEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.fml.common.Mod;
import net.tunamods.customglint.common.client.CustomGlintClientInit;
import net.tunamods.customglint.common.client.EntityGlintClientInit;
import net.tunamods.customglint.common.entity.EntityGlintEvents;
import net.tunamods.customglint.common.network.ApiNetworking;

/** The api jar, which ships alone (jarJar'd by other mods) and nested in the full jar. Server-safe. */
@Mod(CustomGlintApiMod.MOD_ID)
public class CustomGlintApiMod {
    public static final String MOD_ID = "customglint_api";

    public CustomGlintApiMod() {
        DistExecutor.safeRunWhenOn(Dist.CLIENT, () -> CustomGlintClientInit::run);

        ApiNetworking.register();
        MinecraftForge.EVENT_BUS.register(EntityGlintEvents.class);
        DistExecutor.safeRunWhenOn(Dist.CLIENT, () -> EntityGlintClientInit::run);

        MinecraftForge.EVENT_BUS.addListener(this::onCraft);
        MinecraftForge.EVENT_BUS.addListener(this::onFish);
        MinecraftForge.EVENT_BUS.addListener(this::onMobDrop);
    }

    private void onCraft(PlayerEvent.ItemCraftedEvent event) {
        CustomGlint.applyCraftGlint(event.getCrafting());
    }

    private void onFish(ItemFishedEvent event) {
        event.getDrops().forEach(CustomGlint::applyFishingGlint);
    }

    private void onMobDrop(LivingDropsEvent event) {
        event.getDrops().forEach(entity -> CustomGlint.applyMobDropGlint(entity.getItem()));
    }
}
