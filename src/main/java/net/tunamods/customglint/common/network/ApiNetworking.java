package net.tunamods.customglint.common.network;

import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.simple.SimpleChannel;
import net.tunamods.customglint.common.CustomGlintApiMod;

import java.util.Optional;

/** In the api jar, so mods bundling only the api get entity glint sync. Separate from the full jar's
 *  customglint:main so the two protocols version independently. */
public final class ApiNetworking {
    private ApiNetworking() {}

    private static final String PROTOCOL = "1";

    public static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
            new ResourceLocation(CustomGlintApiMod.MOD_ID, "main"),
            () -> PROTOCOL,
            PROTOCOL::equals,
            PROTOCOL::equals
    );

    public static void register() {
        CHANNEL.registerMessage(0, GlintEntitySyncPacket.class,
                GlintEntitySyncPacket::encode, GlintEntitySyncPacket::decode, GlintEntitySyncPacket::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT));
    }
}
