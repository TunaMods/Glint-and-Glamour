package net.tunamods.customglint.common.network;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.DistExecutor;
import net.minecraftforge.network.NetworkEvent;
import net.tunamods.customglint.common.client.EntityGlintClientInit;

import java.util.function.Supplier;

/**
 * S→C: pushes a LivingEntity's per-instance glint NBT (the inner {@code customglint} compound)
 * to tracking players. Empty tag clears the cache entry. Broadcast on start-tracking and after
 * any server-side mutation.
 */
public class GlintEntitySyncPacket {

    private final int entityId;
    private final CompoundTag glintTag;

    public GlintEntitySyncPacket(int entityId, CompoundTag glintTag) {
        this.entityId = entityId;
        this.glintTag = glintTag == null ? new CompoundTag() : glintTag;
    }

    public static void encode(GlintEntitySyncPacket pkt, FriendlyByteBuf buf) {
        buf.writeVarInt(pkt.entityId);
        buf.writeNbt(pkt.glintTag);
    }

    public static GlintEntitySyncPacket decode(FriendlyByteBuf buf) {
        return new GlintEntitySyncPacket(buf.readVarInt(), buf.readNbt()); // ctor substitutes an empty tag for null
    }

    public static void handle(GlintEntitySyncPacket pkt, Supplier<NetworkEvent.Context> ctx) {
        ctx.get().enqueueWork(() -> DistExecutor.unsafeRunWhenOn(Dist.CLIENT, () -> () -> EntityGlintClientInit.applySync(pkt.entityId, pkt.glintTag)));
        ctx.get().setPacketHandled(true);
    }

}
