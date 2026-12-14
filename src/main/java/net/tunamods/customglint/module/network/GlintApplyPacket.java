package net.tunamods.customglint.module.network;

import io.netty.handler.codec.DecoderException;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintWandItem;
import net.tunamods.customglint.module.item.ModItemGlints;

import java.util.ArrayList;
import java.util.List;

/**
 * C→S: the wand editor applied or removed a custom glint. Carries the built layers plus the glow / custom-name
 * block, and optionally an item id to spawn the result onto. Also the home of the layer + glow-and-name wire
 * format, which {@link GiveGlintTrimPacket}, {@link GlintImportPacket} and {@link GlintPrintPacket} reuse.
 */
public class GlintApplyPacket implements CustomPacketPayload {

    public static final Type<GlintApplyPacket> TYPE =
            new Type<>(CustomGlint.res("glint_apply"));

    public static final StreamCodec<FriendlyByteBuf, GlintApplyPacket> STREAM_CODEC =
            StreamCodec.of(GlintApplyPacket::encode, GlintApplyPacket::decode);

    // Well above any real build, low enough that a crafted count can't drive a huge allocation.
    static final int MAX_WIRE_COUNT = 256;
    static final int MAX_LAYERS = CustomGlint.MAX_LAYERS;

    // Longest trim name, in characters: what the name boxes in the editor and the Glint Table accept, and
    // what every packet carrying a name reads. A name off the wire becomes the stack's hover name, so the
    // default 32767 let a modified client store a book's worth of text on an item.
    public static final int MAX_NAME_LENGTH = 32;

    // An item id or a design.
    public static final int MAX_ID_LENGTH = 256;

    // A trim name colour travels as (rgb << 8) | alpha.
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
        buf.writeEnum(pkt.wandHand);
        buf.writeBoolean(pkt.remove);
        if (!pkt.remove) {
            writeLayers(buf, pkt.layers);
            buf.writeUtf(pkt.itemId);
            writeGlowAndName(buf, pkt.glowing, pkt.glowColors, pkt.trimName, pkt.trimNameColor);
        }
        buf.writeBoolean(pkt.wandOnly);
    }

    public static GlintApplyPacket decode(FriendlyByteBuf buf) {
        // Bounds-check the hand ordinal ourselves; readEnum() has none.
        int handOrd = buf.readVarInt();
        InteractionHand[] hands = InteractionHand.values();
        InteractionHand hand = (handOrd >= 0 && handOrd < hands.length) ? hands[handOrd] : InteractionHand.MAIN_HAND;
        boolean remove = buf.readBoolean();
        if (remove) {
            boolean wandOnly = buf.readBoolean();
            return new GlintApplyPacket(hand, true, new CustomGlint.Layer[0], "", false, new int[0], "", 0xFFFFFFFF, wandOnly);
        }
        // readLayers/readGlowAndName reject a bad count and drain the sender's bytes, so the trailing
        // fields below stay aligned. An empty colour array is still valid.
        CustomGlint.Layer[] layers = readLayers(buf, MAX_LAYERS);
        String itemId = buf.readUtf(MAX_ID_LENGTH);
        GlowName gn = readGlowAndName(buf);
        boolean wandOnly = buf.readBoolean();
        return new GlintApplyPacket(hand, false, layers, itemId, gn.glowing(), gn.glowColors(), gn.name(), gn.nameColor(), wandOnly);
    }

    /** Reads a color array, draining every int the sender wrote (so the buffer stays aligned) while keeping
     *  at most the first {@link CustomGlint#MAX_COLORS_PER_LAYER}. */
    static int[] readCappedColors(FriendlyByteBuf buf) {
        int sent = buf.readVarInt();
        if (sent < 0 || sent > MAX_WIRE_COUNT) throw new DecoderException("Bad color count: " + sent);
        int len = Math.min(sent, CustomGlint.MAX_COLORS_PER_LAYER);
        int[] colors = new int[len];
        for (int j = 0; j < sent; j++) {
            int c = buf.readInt();
            if (j < len) colors[j] = c;
        }
        return colors;
    }

    /** Trailing glow + custom-name wire block shared by GlintApplyPacket, GiveGlintTrimPacket, and
     *  GlintImportPacket: glowing flag, glow-color array, name string, packed name color. */
    record GlowName(boolean glowing, int[] glowColors, String name, int nameColor) {}

    static void writeGlowAndName(FriendlyByteBuf buf, boolean glowing, int[] glowColors, String name, int nameColor) {
        buf.writeBoolean(glowing);
        buf.writeVarInt(glowColors.length);
        for (int c : glowColors) buf.writeInt(c);
        buf.writeUtf(name);
        buf.writeInt(nameColor);
    }

    static GlowName readGlowAndName(FriendlyByteBuf buf) {
        boolean glowing = buf.readBoolean();
        int[] glowColors = readCappedColors(buf);
        String name = buf.readUtf(MAX_NAME_LENGTH);
        int nameColor = buf.readInt();
        return new GlowName(glowing, glowColors, name, nameColor);
    }

    /** Shared layer-array wire format (used by GiveGlintTrimPacket and GlintPrintPacket). Symmetric with
     *  {@link #readLayers}. */
    static void writeLayers(FriendlyByteBuf buf, CustomGlint.Layer[] layers) {
        buf.writeVarInt(layers.length);
        for (CustomGlint.Layer layer : layers) {
            buf.writeUtf(layer.design().toString());
            buf.writeVarInt(layer.colors().length);
            for (int c : layer.colors()) buf.writeInt(c);
            buf.writeFloat(layer.speed());
            buf.writeBoolean(layer.interpolate());
            buf.writeFloat(layer.patternScale());
            buf.writeBoolean(layer.simultaneous());
            buf.writeVarInt(layer.scrollDir());
            buf.writeFloat(layer.scrollOffset());
            buf.writeInt(layer.seed());
        }
    }

    /** Reads a layer array, draining every layer the sender wrote (so the buffer stays aligned) while keeping
     *  at most {@code cap}. Malformed design strings fall back to the vanilla glint; a non-positive speed is
     *  clamped, so a crafted packet can't throw on the network thread or desync the trailing fields. */
    static CustomGlint.Layer[] readLayers(FriendlyByteBuf buf, int cap) {
        int sent = buf.readVarInt();
        if (sent < 0 || sent > MAX_WIRE_COUNT) throw new DecoderException("Bad layer count: " + sent);
        int keep = Math.max(0, Math.min(sent, cap));
        List<CustomGlint.Layer> layers = new ArrayList<>(keep);
        for (int i = 0; i < sent; i++) {
            String design = buf.readUtf(MAX_ID_LENGTH);
            int[] colors = readCappedColors(buf);
            float speed = buf.readFloat();
            boolean interp = buf.readBoolean();
            float scale = buf.readFloat();
            boolean simultaneous = buf.readBoolean();
            int scrollDir = buf.readVarInt();
            float scrollOffset = buf.readFloat();
            int seed = buf.readInt();
            if (layers.size() >= keep) continue; // drained for alignment; not stored
            ResourceLocation designRl = ResourceLocation.tryParse(design);
            // A design with no colors only reads back for chromatic. Any other would make the whole glint
            // unreadable once written: has() true, read() null, and the materials already spent.
            if (designRl == null || (colors.length == 0 && !CustomGlint.isChromatic(designRl))) continue;
            layers.add(new CustomGlint.Layer(designRl, colors, speed, interp, scale, simultaneous, scrollDir,
                    scrollOffset, seed).sanitized());
        }
        return layers.toArray(new CustomGlint.Layer[0]);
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
            // Roll a stable oil-slick seed into any unseeded chromatic layer ONCE here, so the applied item
            // (and the wand copy) share the same pattern; the editor sends unseeded layers.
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
                // Give-item path: the sender must also be someone who could have had the item anyway. The id comes
                // off the wire and names any item in the game; the wand is handed to survival players as a glint
                // editor, not as a creative inventory.
                if (!player.getAbilities().instabuild && !player.hasPermissions(2)) return;
                ResourceLocation itemRl = ResourceLocation.tryParse(pkt.itemId);
                if (itemRl == null) return;
                Item item = BuiltInRegistries.ITEM.getOptional(itemRl).orElse(null);
                if (item == null) return;
                // An item that keeps its own look is handed over as it comes, its own glint and all.
                ItemStack given = new ItemStack(item);
                if (ModItemGlints.keepsOwnLook(given)) given = item.getDefaultInstance();
                else applyAll(pkt, given, seeded);
                if (!player.addItem(given)) player.drop(given, false);
                applyAll(pkt, wand, seeded);
            }
        });
    }

    private static void applyAll(GlintApplyPacket pkt, ItemStack stack, CustomGlint.Layer[] seeded) {
        CustomGlint.write(stack, seeded);
        applyGlow(pkt, stack);
        applyCustomName(stack, pkt.trimName, pkt.trimNameColor);
    }

    private static void applyGlow(GlintApplyPacket pkt, ItemStack stack) {
        CustomGlint.clearGlowColors(stack);
        CustomGlint.setGlowing(stack, pkt.glowing);
        if (pkt.glowColors.length > 0) CustomGlint.setGlowColors(stack, pkt.glowColors);
    }

    /** Names a stack from the editor's name field. An empty name leaves the stack unnamed. The editor packs
     *  the colour as {@code (rgb << 8) | alpha}, so shift the alpha back off before building the style. */
    static void applyCustomName(ItemStack stack, String name, int packedColor) {
        if (name.isEmpty()) return;
        Component displayName = Component.literal(name)
                .withStyle(s -> s.withColor(TextColor.fromRgb(nameRgb(packedColor))));
        stack.set(DataComponents.CUSTOM_NAME, displayName);
    }
}
