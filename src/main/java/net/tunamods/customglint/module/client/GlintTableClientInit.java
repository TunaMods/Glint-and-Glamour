package net.tunamods.customglint.module.client;

import net.minecraft.client.gui.screens.MenuScreens;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import net.tunamods.customglint.module.gui.GlintBagScreen;
import net.tunamods.customglint.module.gui.GlintTableScreen;
import net.tunamods.customglint.module.menu.ModMenuTypes;
import net.tunamods.customglint.module.network.GlintPrintedSyncPacket;
import net.tunamods.customglint.module.network.GlintServerBlueprintsSyncPacket;
import net.tunamods.customglint.module.network.GlintStoredSyncPacket;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.client.GlintProfilerScreen;
import net.tunamods.customglint.module.compat.client.CompatProfileScenes;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;

import java.util.Map;
import java.util.Set;

public final class GlintTableClientInit {
    private GlintTableClientInit() {}

    public static void register(IEventBus modEventBus) {
        modEventBus.addListener(GlintTableClientInit::onClientSetup);
        GlintTableModelClient.register(modEventBus);
        MinecraftForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingOut event) -> {
            GlintStoredSyncPacket.clearClient();
            GlintPrintedSyncPacket.clearClient();
            GlintServerBlueprintsSyncPacket.clearClient();
            CustomGlint.setRuleItemGlints(Map.of()); // the next server sends its own item rules on join
            GlintTableScreen.clearSavedBuild();
            GlintTableModelClient.clearTracked();
        });
    }

    private static void onClientSetup(FMLClientSetupEvent event) {
        event.enqueueWork(() -> {
            MenuScreens.register(ModMenuTypes.GLINT_TABLE_MENU.get(), GlintTableScreen::new);
            MenuScreens.register(ModMenuTypes.GLINT_BAG_MENU.get(), GlintBagScreen::new);
        });
    }
}
