package net.tunamods.customglint.common;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.living.LivingDropsEvent;
import net.neoforged.neoforge.event.entity.player.ItemFishedEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.tunamods.customglint.common.client.CustomGlintClientInit;

/** Entry point of the api jar. Server-safe apart from the dist-guarded client init. */
@Mod(CustomGlintApiMod.MOD_ID)
public class CustomGlintApiMod {
    public static final String MOD_ID = "customglint_api";

    public CustomGlintApiMod(IEventBus modEventBus) {
        CustomGlintComponents.register(modEventBus);

        // Client-only render init (BEWLR outline textures, texture-cache reload listener). Referenced
        // solely inside this dist guard, so a dedicated server never loads CustomGlintRenderer.
        if (FMLEnvironment.dist == Dist.CLIENT) {
            CustomGlintClientInit.run(modEventBus);
        }

        NeoForge.EVENT_BUS.addListener(this::onCraft);
        NeoForge.EVENT_BUS.addListener(this::onFish);
        NeoForge.EVENT_BUS.addListener(this::onMobDrop);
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
