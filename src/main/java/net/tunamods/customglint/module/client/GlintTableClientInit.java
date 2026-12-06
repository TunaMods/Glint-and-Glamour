package net.tunamods.customglint.module.client;

import net.minecraft.client.gui.screens.MenuScreens;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.tunamods.customglint.module.compat.epicfight.client.EpicFightEntityGlow;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.event.lifecycle.FMLClientSetupEvent;
import net.tunamods.customglint.module.blueprint.FoundTreasures;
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
            FoundTreasures.setClientFound(Set.of()); // and its own treasure log
            GlintTableScreen.clearSavedBuild();
            GlintTableModelClient.clearTracked();
            EpicFightEntityGlow.clear();
        });
    }

    private static List<ItemStack> profilerTrims(boolean glowing) {
        List<ItemStack> out = new ArrayList<>();
        for (int i = 0; i < 90; i++) {
            CustomGlint.Layer layer = new CustomGlint.Layer(CustomGlint.PATTERNS[2 + i % (CustomGlint.PATTERNS.length - 2)],
                    new int[]{ CustomGlint.VIBRANT_COLORS[i % CustomGlint.VIBRANT_COLORS.length],
                            CustomGlint.VIBRANT_COLORS[(i + 4) % CustomGlint.VIBRANT_COLORS.length] },
                    1.0f, true, 1.0f, false);
            out.add(GlintTrimItem.finishedTrim(new CustomGlint.Layer[]{ layer }, glowing, new int[0], "", 0));
        }
        return out;
    }

    private static void onClientSetup(FMLClientSetupEvent event) {
        event.enqueueWork(() -> {
            GlintProfilerScreen.addGridScenario("gui_trims", "Glint Trims, a design each", () -> profilerTrims(false));
            GlintProfilerScreen.addGridScenario("gui_trims_glowing",
                    "glowing Glint Trims on auto glow (tint handler and glow ring)", () -> profilerTrims(true));
            CompatProfileScenes.register();
            MenuScreens.register(ModMenuTypes.GLINT_TABLE_MENU.get(), GlintTableScreen::new);
            MenuScreens.register(ModMenuTypes.GLINT_BAG_MENU.get(), GlintBagScreen::new);
        });
    }
}
