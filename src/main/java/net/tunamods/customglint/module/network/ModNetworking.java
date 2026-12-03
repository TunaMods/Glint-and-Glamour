package net.tunamods.customglint.module.network;

import net.tunamods.customglint.common.CustomGlint;

import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.simple.SimpleChannel;

import java.util.Optional;

/**
 * The standalone mod's packet channel. The ids below are wire format: never renumber one, never reuse a
 * retired one. The API jar has its own separate channel ({@code customglint_api:main}) for entity sync.
 */
public class ModNetworking {

    // Bumped whenever a packet is added or its format changes, so a mismatched client is refused at login with a
    // clear message instead of failing on the first unknown packet.
    private static final String PROTOCOL = "4";

    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            CustomGlint.res("main"),
            () -> PROTOCOL,
            PROTOCOL::equals,
            PROTOCOL::equals
    );

    public static void register() {
        CHANNEL.registerMessage(0, GlintApplyPacket.class, GlintApplyPacket::encode, GlintApplyPacket::decode, GlintApplyPacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(1, GlintDesignSyncPacket.class, GlintDesignSyncPacket::encode, GlintDesignSyncPacket::decode, GlintDesignSyncPacket::handle, Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(2, GlintMountArmorSyncPacket.class, GlintMountArmorSyncPacket::encode, GlintMountArmorSyncPacket::decode, GlintMountArmorSyncPacket::handle, Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(3, GiveGlintTrimPacket.class, GiveGlintTrimPacket::encode, GiveGlintTrimPacket::decode, GiveGlintTrimPacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        // 4: (reserved) was GlintEntitySyncPacket, moved to ApiNetworking under customglint_api:main
        CHANNEL.registerMessage(5, GlintPrintPacket.class, GlintPrintPacket::encode, GlintPrintPacket::decode, GlintPrintPacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(6, GlintDepositPacket.class, GlintDepositPacket::encode, GlintDepositPacket::decode, GlintDepositPacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(7, GlintWithdrawPacket.class, GlintWithdrawPacket::encode, GlintWithdrawPacket::decode, GlintWithdrawPacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(8, GlintGiveDesignPacket.class, GlintGiveDesignPacket::encode, GlintGiveDesignPacket::decode, GlintGiveDesignPacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(9, GlintStoredSyncPacket.class, GlintStoredSyncPacket::encode, GlintStoredSyncPacket::decode, GlintStoredSyncPacket::handle, Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(10, GlintPrintedSyncPacket.class, GlintPrintedSyncPacket::encode, GlintPrintedSyncPacket::decode, GlintPrintedSyncPacket::handle, Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(11, GlintImportPacket.class, GlintImportPacket::encode, GlintImportPacket::decode, GlintImportPacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(12, GlintDeletePrintedPacket.class, GlintDeletePrintedPacket::encode, GlintDeletePrintedPacket::decode, GlintDeletePrintedPacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(13, GlintServerBlueprintsSyncPacket.class, GlintServerBlueprintsSyncPacket::encode, GlintServerBlueprintsSyncPacket::decode, GlintServerBlueprintsSyncPacket::handle, Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(14, GlintDeleteServerBlueprintPacket.class, GlintDeleteServerBlueprintPacket::encode, GlintDeleteServerBlueprintPacket::decode, GlintDeleteServerBlueprintPacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(15, GlintWandSaveBlueprintPacket.class, GlintWandSaveBlueprintPacket::encode, GlintWandSaveBlueprintPacket::decode, GlintWandSaveBlueprintPacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(16, GlintWandDeleteBlueprintPacket.class, GlintWandDeleteBlueprintPacket::encode, GlintWandDeleteBlueprintPacket::decode, GlintWandDeleteBlueprintPacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(17, GlintWandRequestBlueprintsPacket.class, GlintWandRequestBlueprintsPacket::encode, GlintWandRequestBlueprintsPacket::decode, GlintWandRequestBlueprintsPacket::handle, Optional.of(NetworkDirection.PLAY_TO_SERVER));
        CHANNEL.registerMessage(18, GlintRulesSyncPacket.class, GlintRulesSyncPacket::encode, GlintRulesSyncPacket::decode, GlintRulesSyncPacket::handle, Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        CHANNEL.registerMessage(19, GlintTreasuresSyncPacket.class, GlintTreasuresSyncPacket::encode, GlintTreasuresSyncPacket::decode, GlintTreasuresSyncPacket::handle, Optional.of(NetworkDirection.PLAY_TO_CLIENT));
    }
}
