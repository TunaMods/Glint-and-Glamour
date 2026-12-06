package net.tunamods.customglint.module.network;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;
import net.tunamods.customglint.module.item.GlintWandItem;
import net.tunamods.customglint.module.menu.GlintTableMenu;

import java.util.function.BiConsumer;


public class ModNetworking {

    // Bumped whenever a payload is added or its format changes, so a mismatched client is refused at login with
    // a clear message instead of failing on the first unknown payload.
    private static final String PROTOCOL = "4";

    private static final int MAX_SYNC_ENTRIES = 1024;

    public static void register(IEventBus modEventBus) {
        modEventBus.addListener(ModNetworking::onRegisterPayloads);
    }

    /**
     * Capacity to pre-size a sync packet's list with. A crafted server sending a count of Integer.MAX_VALUE would
     * otherwise allocate a multi-GB backing array before a single element is read. Callers still loop the
     * real count, so a faked one underflows the buffer and throws cleanly.
     */
    static int syncListCapacity(int count) {
        return Math.max(0, Math.min(count, MAX_SYNC_ENTRIES));
    }

    /**
     * Whether the player is holding a Glint Wand. The wand has no recipe (creative/command only), so holding
     * one is the authorization for everything the wand editor asks the server to do. Those packets are all
     * client-sent, so each handler re-checks this before minting items or writing shared files; without it a
     * modified client could ask with no wand at all. No game-mode check, so it works in survival too.
     */
    static boolean holdsWand(Player player) {
        return player.getMainHandItem().getItem() instanceof GlintWandItem
                || player.getOffhandItem().getItem() instanceof GlintWandItem;
    }

    /** Runs {@code action} on the server thread when the sender has a Glint Table open, the shape every
     *  table packet's handler needs. Silently drops the packet otherwise. */
    static void withGlintTable(IPayloadContext ctx, BiConsumer<ServerPlayer, GlintTableMenu> action) {
        ctx.enqueueWork(() -> {
            if (ctx.player() instanceof ServerPlayer sp && sp.containerMenu instanceof GlintTableMenu menu) {
                action.accept(sp, menu);
            }
        });
    }

    private static void onRegisterPayloads(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar registrar = event.registrar(PROTOCOL);

        registrar.playToServer(GlintApplyPacket.TYPE, GlintApplyPacket.STREAM_CODEC, GlintApplyPacket::handle);
        registrar.playToClient(GlintDesignSyncPacket.TYPE, GlintDesignSyncPacket.STREAM_CODEC, GlintDesignSyncPacket::handle);
        registrar.playToClient(GlintMountArmorSyncPacket.TYPE, GlintMountArmorSyncPacket.STREAM_CODEC, GlintMountArmorSyncPacket::handle);
        registrar.playToServer(GiveGlintTrimPacket.TYPE, GiveGlintTrimPacket.STREAM_CODEC, GiveGlintTrimPacket::handle);
        registrar.playToServer(GlintPrintPacket.TYPE, GlintPrintPacket.STREAM_CODEC, GlintPrintPacket::handle);
        registrar.playToServer(GlintGiveDesignPacket.TYPE, GlintGiveDesignPacket.STREAM_CODEC, GlintGiveDesignPacket::handle);
        registrar.playToServer(GlintDepositPacket.TYPE, GlintDepositPacket.STREAM_CODEC, GlintDepositPacket::handle);
        registrar.playToServer(GlintWithdrawPacket.TYPE, GlintWithdrawPacket.STREAM_CODEC, GlintWithdrawPacket::handle);
        registrar.playToClient(GlintStoredSyncPacket.TYPE, GlintStoredSyncPacket.STREAM_CODEC, GlintStoredSyncPacket::handle);
        registrar.playToClient(GlintPrintedSyncPacket.TYPE, GlintPrintedSyncPacket.STREAM_CODEC, GlintPrintedSyncPacket::handle);
        registrar.playToServer(GlintDeletePrintedPacket.TYPE, GlintDeletePrintedPacket.STREAM_CODEC, GlintDeletePrintedPacket::handle);
        registrar.playToServer(GlintImportPacket.TYPE, GlintImportPacket.STREAM_CODEC, GlintImportPacket::handle);
        registrar.playToClient(GlintServerBlueprintsSyncPacket.TYPE, GlintServerBlueprintsSyncPacket.STREAM_CODEC, GlintServerBlueprintsSyncPacket::handle);
        registrar.playToServer(GlintDeleteServerBlueprintPacket.TYPE, GlintDeleteServerBlueprintPacket.STREAM_CODEC, GlintDeleteServerBlueprintPacket::handle);
        registrar.playToServer(GlintWandSaveBlueprintPacket.TYPE, GlintWandSaveBlueprintPacket.STREAM_CODEC, GlintWandSaveBlueprintPacket::handle);
        registrar.playToServer(GlintWandDeleteBlueprintPacket.TYPE, GlintWandDeleteBlueprintPacket.STREAM_CODEC, GlintWandDeleteBlueprintPacket::handle);
        registrar.playToServer(GlintWandRequestBlueprintsPacket.TYPE, GlintWandRequestBlueprintsPacket.STREAM_CODEC, GlintWandRequestBlueprintsPacket::handle);
        registrar.playToClient(GlintRulesSyncPacket.TYPE, GlintRulesSyncPacket.STREAM_CODEC, GlintRulesSyncPacket::handle);
        registrar.playToClient(GlintTreasuresSyncPacket.TYPE, GlintTreasuresSyncPacket.STREAM_CODEC, GlintTreasuresSyncPacket::handle);
    }
}
