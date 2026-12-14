package net.tunamods.customglint.module.network;

import net.minecraft.util.Prediction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.GlintWandItem;
import net.tunamods.customglint.module.item.ModItemGlints;

public class GlintApplyPacket implements CustomPacketPayload {

    public static final Type<GlintApplyPacket> TYPE =
            new Type<>(CustomGlint.res("glint_apply"));

    public static final StreamCodec<FriendlyByteBuf, GlintApplyPacket> STREAM_CODEC =
            StreamCodec.of(GlintApplyPacket::encode, GlintApplyPacket::decode);

    // Longest trim name, in characters: what the name boxes in the editor and the Glint Table accept, and
    // what every packet carrying a name reads. A name off the wire becomes the stack's hover name, so the
    // default 32767 let a modified client store a book's worth of text on an item.
    public static final int MAX_NAME_LENGTH = 32;

    // A trim name color travels as (rgb << 8) | alpha.
    public static int packNameColor(int rgb) { return (rgb << 8) | 0xFF; }
    public static int nameRgb(int packed) { return (packed >>> 8) & 0xFFFFFF; }

    public final InteractionHand wandHand;
    public final boolean remove;
    public final CustomGlint.Layer[] layers;
    public final String itemId;
    public final boolean glowing;
    public final int[] glowColors;
    public final String trimName;
    public final int trimNameColor;
    public final boolean wandOnly;

    public GlintApplyPacket(InteractionHand wandHand, boolean remove, CustomGlint.Layer[] layers, String itemId, boolean glowing, int[] glowColors) {
        this(wandHand, remove, layers, itemId, glowing, glowColors, "", 0xFFFFFFFF, false);
    }

    public GlintApplyPacket(InteractionHand wandHand, boolean remove, CustomGlint.Layer[] layers, String itemId, boolean glowing, int[] glowColors, String trimName, int trimNameColor) {
        this(wandHand, remove, layers, itemId, glowing, glowColors, trimName, trimNameColor, false);
    }

    public GlintApplyPacket(InteractionHand wandHand, boolean remove, CustomGlint.Layer[] layers, String itemId, boolean glowing, int[] glowColors, String trimName, int trimNameColor, boolean wandOnly) {
        this.wandHand = wandHand;
        this.remove = remove;
        this.layers = layers;
        this.itemId = itemId;
        this.glowing = glowing;
        this.glowColors = glowColors;
        this.trimName = trimName;
        this.trimNameColor = trimNameColor;
        this.wandOnly = wandOnly;
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void encode(FriendlyByteBuf buf, GlintApplyPacket pkt) {
        buf.writeVarInt(pkt.wandHand.ordinal());
        buf.writeBoolean(pkt.remove);
        if (!pkt.remove) {
            NetworkCodecs.writeLayers(buf, pkt.layers);
            buf.writeUtf(pkt.itemId);
            buf.writeBoolean(pkt.glowing);
            NetworkCodecs.writeColors(buf, pkt.glowColors);
            buf.writeUtf(pkt.trimName);
            buf.writeInt(pkt.trimNameColor);
        }
        buf.writeBoolean(pkt.wandOnly);
    }

    public static GlintApplyPacket decode(FriendlyByteBuf buf) {
        // readEnum() does not bounds-check the ordinal.
        int handOrd = buf.readVarInt();
        InteractionHand[] hands = InteractionHand.values();
        InteractionHand hand = (handOrd >= 0 && handOrd < hands.length) ? hands[handOrd] : InteractionHand.MAIN_HAND;
        boolean remove = buf.readBoolean();
        if (remove) {
            boolean wandOnly = buf.readBoolean();
            return new GlintApplyPacket(hand, true, new CustomGlint.Layer[0], "", false, new int[0], "", 0xFFFFFFFF, wandOnly);
        }
        CustomGlint.Layer[] layers = NetworkCodecs.readLayers(buf, NetworkCodecs.MAX_TRIM_LAYERS);
        String itemId = buf.readUtf(NetworkCodecs.MAX_ID_LENGTH);
        boolean glowing = buf.readBoolean();
        int[] glowColors = NetworkCodecs.readCappedColors(buf);
        String trimName = buf.readUtf(MAX_NAME_LENGTH);
        int trimNameColor = buf.readInt();
        boolean wandOnly = buf.readBoolean();
        return new GlintApplyPacket(hand, false, layers, itemId, glowing, glowColors, trimName, trimNameColor, wandOnly);
    }

    public static void handle(GlintApplyPacket pkt, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer player)) return;
            InteractionHand otherHand = pkt.wandHand == InteractionHand.MAIN_HAND
                    ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
            ItemStack wand = player.getItemInHand(pkt.wandHand);
            // The editor only opens from a wand in that hand. Without it a modified client could glint any held
            // item for free, past the Glint Table's material cost.
            if (wand.isEmpty() || !(wand.getItem() instanceof GlintWandItem)) return;
            // Seeded once, so the applied item and the wand copy share a slick; the editor sends unseeded layers.
            CustomGlint.Layer[] seeded = CustomGlint.ensureChromaticSeeds(pkt.layers);
            if (pkt.remove) {
                if (!pkt.wandOnly) {
                    ItemStack target = player.getItemInHand(otherHand);
                    if (!target.isEmpty() && !ModItemGlints.keepsOwnLook(target)) CustomGlint.remove(target);
                }
                CustomGlint.remove(wand);
            } else if (pkt.itemId.isEmpty()) {
                if (!pkt.wandOnly) {
                    ItemStack target = player.getItemInHand(otherHand);
                    if (!target.isEmpty() && !ModItemGlints.keepsOwnLook(target)) applyAll(pkt, target, seeded);
                }
                applyAll(pkt, wand, seeded);
            } else {
                // The sender must also be someone who could have had the item anyway. The id comes off the wire
                // and names any item in the game; the wand is handed to survival players as a glint editor, not
                // as a creative inventory.
                if (!player.getAbilities().instabuild
                        && !player.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER)) return;
                Identifier itemRl = Identifier.tryParse(pkt.itemId);
                if (itemRl == null) return;
                Item item = BuiltInRegistries.ITEM.getOptional(itemRl).orElse(null);
                if (item == null) return;
                // An item that keeps its own look is handed over as it comes, its own glint and all.
                ItemStack given = new ItemStack(item);
                if (ModItemGlints.keepsOwnLook(given)) given = item.getDefaultInstance();
                else applyAll(pkt, given, seeded);
                if (!player.addItem(given)) player.drop(given, false, Prediction.SERVER_ONLY);
                applyAll(pkt, wand, seeded);
            }
        });
    }

    private static void applyAll(GlintApplyPacket pkt, ItemStack stack, CustomGlint.Layer[] seeded) {
        CustomGlint.write(stack, seeded);
        CustomGlint.clearGlowColors(stack);
        CustomGlint.setGlowing(stack, pkt.glowing);
        if (pkt.glowColors.length > 0) CustomGlint.setGlowColors(stack, pkt.glowColors);
        if (!pkt.trimName.isEmpty()) {
            stack.set(DataComponents.CUSTOM_NAME, GlintTrimItem.coloredName(pkt.trimName, nameRgb(pkt.trimNameColor)));
        }
    }
}
