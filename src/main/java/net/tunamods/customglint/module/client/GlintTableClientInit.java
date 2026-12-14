package net.tunamods.customglint.module.client;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.RegisterMenuScreensEvent;
import net.neoforged.neoforge.client.event.RegisterPictureInPictureRenderersEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.client.GlintProfilerScreen;
import net.tunamods.customglint.module.compat.client.CompatProfileScenes;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.module.blueprint.FoundTreasures;
import net.tunamods.customglint.module.guide.client.GuideBlockRenderState;
import net.tunamods.customglint.module.guide.client.GuideBlockRenderer;
import net.tunamods.customglint.module.guide.client.GuideBook;
import net.tunamods.customglint.module.menu.ModMenuTypes;
import net.tunamods.customglint.module.gui.GlintBagScreen;
import net.tunamods.customglint.module.gui.GlintTableScreen;
import net.tunamods.customglint.module.network.GlintDesignSyncPacket;
import net.tunamods.customglint.module.network.GlintPrintedSyncPacket;
import net.tunamods.customglint.module.network.GlintServerBlueprintsSyncPacket;
import net.tunamods.customglint.module.network.GlintStoredSyncPacket;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Client-only wiring for the Glint Table and the Glint Guide: binds the menu types to their screens. */
public final class GlintTableClientInit {
    private GlintTableClientInit() {}

    public static void register(IEventBus modEventBus) {
        modEventBus.addListener(GlintTableClientInit::onRegisterScreens);
        // The Glint Guide's turning block (its block pages).
        modEventBus.addListener((RegisterPictureInPictureRenderersEvent event) ->
                event.register(GuideBlockRenderState.class, GuideBlockRenderer::new));
        // Drop the client-side sync mirrors on disconnect so a later session can't read stale data from the
        // previous server before its first sync arrives.
        NeoForge.EVENT_BUS.addListener((ClientPlayerNetworkEvent.LoggingOut event) -> {
            GlintStoredSyncPacket.clearClient();
            GlintPrintedSyncPacket.clearClient();
            GlintServerBlueprintsSyncPacket.clearClient();
            GlintDesignSyncPacket.clearClient();
            GlintTableScreen.clearSavedBuild();
            GlintTableModelClient.clearTracked();
            CustomGlint.setRuleItemGlints(Map.of()); // the next server sends its own item rules on join
            FoundTreasures.setClientFound(Set.of()); // and its own treasure log
            GuideBook.clearCache(); // its armor trim stacks hold the old world's registry holders
        });
        GlintProfilerScreen.addGridScenario("gui_trims", "Glint Trims, a design each", () -> profilerTrims(false));
        GlintProfilerScreen.addGridScenario("gui_trims_glowing",
                "glowing Glint Trims on auto glow (glow tint and halo)", () -> profilerTrims(true));
        CompatProfileScenes.register();
    }

    // A grid of finished trims for /glintprofile, a design and color pair each. As many as the gui_plain grid they
    // are measured against.
    private static List<ItemStack> profilerTrims(boolean glowing) {
        List<ItemStack> out = new ArrayList<>();
        for (int i = 0; i < GlintProfilerScreen.GRID_ITEMS; i++) {
            CustomGlint.Layer layer = new CustomGlint.Layer(CustomGlint.PATTERNS[2 + i % (CustomGlint.PATTERNS.length - 2)],
                    new int[]{ CustomGlint.VIBRANT_COLORS[i % CustomGlint.VIBRANT_COLORS.length],
                            CustomGlint.VIBRANT_COLORS[(i + 4) % CustomGlint.VIBRANT_COLORS.length] },
                    1.0f, true, 1.0f, false);
            out.add(GlintTrimItem.finishedTrim(new CustomGlint.Layer[]{ layer }, glowing, new int[0], "", 0));
        }
        return out;
    }

    private static void onRegisterScreens(RegisterMenuScreensEvent event) {
        event.register(ModMenuTypes.GLINT_TABLE_MENU.get(), GlintTableScreen::new);
        event.register(ModMenuTypes.GLINT_BAG_MENU.get(), GlintBagScreen::new);
    }
}
