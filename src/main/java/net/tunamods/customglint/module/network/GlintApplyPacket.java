package net.tunamods.customglint.module.network;

import io.netty.handler.codec.DecoderException;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.GlintWandItem;
import net.tunamods.customglint.module.item.ModItemGlints;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.TextColor;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/** Writes the wand and, unless wandOnly, the other hand's item; a non-empty itemId mints a fresh glinted item instead. */
public class GlintApplyPacket {

    public static final int MAX_WIRE_COUNT = 256;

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

    public static void encode(GlintApplyPacket pkt, FriendlyByteBuf buf) {
        buf.writeEnum(pkt.wandHand);
        buf.writeBoolean(pkt.remove);
        if (!pkt.remove) {
            writeLayers(buf, pkt.layers);
            buf.writeUtf(pkt.itemId);
            buf.writeBoolean(pkt.glowing);
            writeColors(buf, pkt.glowColors);
            buf.writeUtf(pkt.trimName);
            buf.writeInt(pkt.trimNameColor);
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
        CustomGlint.Layer[] layers = readLayers(buf, CustomGlint.MAX_LAYERS);
        String itemId = buf.readUtf(MAX_ID_LENGTH);
        boolean glowing = buf.readBoolean();
        int[] glowColors = readCappedColors(buf, CustomGlint.MAX_COLORS_PER_LAYER);
        String trimName = buf.readUtf(MAX_NAME_LENGTH);
        int trimNameColor = buf.readInt();
        boolean wandOnly = buf.readBoolean();
        return new GlintApplyPacket(hand, false, layers, itemId, glowing, glowColors, trimName, trimNameColor, wandOnly);
    }

    public static void handle(GlintApplyPacket pkt, Supplier<NetworkEvent.Context> ctx) {
        NetHandlers.withSender(ctx, player -> {
            InteractionHand otherHand = pkt.wandHand == InteractionHand.MAIN_HAND
                    ? InteractionHand.OFF_HAND : InteractionHand.MAIN_HAND;
            ItemStack wand = player.getItemInHand(pkt.wandHand);
            boolean wandIsWand = !wand.isEmpty() && wand.getItem() instanceof GlintWandItem;
            if (pkt.remove) {
                if (!pkt.wandOnly) {
                    ItemStack target = player.getItemInHand(otherHand);
                    if (!target.isEmpty() && !ModItemGlints.keepsOwnLook(target)) CustomGlint.remove(target);
                }
                if (wandIsWand) CustomGlint.remove(wand);
            } else if (pkt.itemId.isEmpty()) {
                // Roll fresh per-trim seeds once at commit (the editor doesn't track them) so the wand and
                // the target item share the same chromatic pattern.
                CustomGlint.Layer[] layers = CustomGlint.ensureChromaticSeeds(pkt.layers);
                if (!pkt.wandOnly) {
                    ItemStack target = player.getItemInHand(otherHand);
                    if (!target.isEmpty() && !ModItemGlints.keepsOwnLook(target)) {
                        CustomGlint.write(target, layers);
                        applyGlow(pkt, target);
                        applyName(pkt, target);
                    }
                }
                if (wandIsWand) {
                    CustomGlint.write(wand, layers);
                    applyGlow(pkt, wand);
                    applyName(pkt, wand);
                }
            } else {
                // Give-item path: require the sender to actually hold a wand, and to be someone who could have
                // had the item anyway. The id comes off the wire and names any item in the game; the wand
                // is handed to survival players as a glint editor, not as a creative inventory.
                if (!wandIsWand) return;
                if (!player.getAbilities().instabuild && !player.hasPermissions(2)) return;
                CustomGlint.Layer[] layers = CustomGlint.ensureChromaticSeeds(pkt.layers);
                ResourceLocation itemRl = ResourceLocation.tryParse(pkt.itemId);
                if (itemRl == null) return;
                Item item = ForgeRegistries.ITEMS.getValue(itemRl);
                if (item == null) return;
                // An item that keeps its own look is handed over as it comes, its own glint and all.
                ItemStack given = new ItemStack(item);
                if (ModItemGlints.keepsOwnLook(given)) {
                    given = item.getDefaultInstance();
                } else {
                    CustomGlint.write(given, layers);
                    applyGlow(pkt, given);
                    applyName(pkt, given);
                }
                player.addItem(given);
                if (wandIsWand) {
                    CustomGlint.write(wand, layers);
                    applyGlow(pkt, wand);
                    applyName(pkt, wand);
                }
            }
        });
    }

    private static void applyGlow(GlintApplyPacket pkt, ItemStack stack) {
        CustomGlint.clearGlowColors(stack);
        CustomGlint.setGlowing(stack, pkt.glowing);
        if (pkt.glowColors.length > 0) CustomGlint.setGlowColors(stack, pkt.glowColors);
    }

    private static void applyName(GlintApplyPacket pkt, ItemStack stack) {
        if (!pkt.trimName.isEmpty()) {
            stack.setHoverName(GlintTrimItem.coloredName(pkt.trimName, nameRgb(pkt.trimNameColor)));
        }
    }

    // Shared Layer/color wire format. Used by the editor packets and the Glint Table print packet, so the
    // read/write pairs below must stay in lockstep.

    /** Serializes a Layer[]: design, colors, speed, interpolate, scale, simultaneous, scrollDir, scrollOffset. */
    public static void writeLayers(FriendlyByteBuf buf, CustomGlint.Layer[] layers) {
        buf.writeVarInt(layers.length);
        for (CustomGlint.Layer l : layers) {
            buf.writeUtf(l.design().toString());
            buf.writeVarInt(l.colors().length);
            for (int c : l.colors()) buf.writeInt(c);
            buf.writeFloat(l.speed());
            buf.writeBoolean(l.interpolate());
            buf.writeFloat(l.patternScale());
            buf.writeBoolean(l.simultaneous());
            buf.writeVarInt(l.scrollDir());
            buf.writeFloat(l.scrollOffset());
        }
    }

    /** Inverse of {@link #writeLayers}. Drains the full sent array but keeps at most {@code cap} layers, and
     *  substitutes a sane default for any non-finite or non-positive float. Throws on a count past the cap. */
    public static CustomGlint.Layer[] readLayers(FriendlyByteBuf buf, int cap) {
        int n = buf.readVarInt();
        if (n < 0 || n > MAX_WIRE_COUNT) throw new DecoderException("Bad layer count: " + n);
        List<CustomGlint.Layer> layers = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String design = buf.readUtf(MAX_ID_LENGTH);
            int sentLen = buf.readVarInt();
            if (sentLen < 0 || sentLen > MAX_WIRE_COUNT) throw new DecoderException("Bad color count: " + sentLen);
            int keepLen = Math.min(sentLen, CustomGlint.MAX_COLORS_PER_LAYER);
            int[] colors = new int[keepLen];
            for (int j = 0; j < sentLen; j++) { int c = buf.readInt(); if (j < keepLen) colors[j] = c; }
            float speed = buf.readFloat();
            if (speed <= 0 || !Float.isFinite(speed)) speed = 1.0f;
            boolean interp = buf.readBoolean();
            float scale = buf.readFloat();
            if (scale <= 0 || !Float.isFinite(scale)) scale = 1.0f;
            boolean sim = buf.readBoolean();
            int scrollDir = buf.readVarInt();
            if (scrollDir < CustomGlint.SCROLL_STATIC || scrollDir > CustomGlint.SCROLL_SE) scrollDir = CustomGlint.SCROLL_E;
            float scrollOffset = buf.readFloat();
            if (!Float.isFinite(scrollOffset)) scrollOffset = 0.0f;
            ResourceLocation rl = ResourceLocation.tryParse(design);
            // A design with no colors only reads back for chromatic. Any other would make the whole glint
            // unreadable once written: has() true, read() null, and the materials already spent.
            if (rl != null && layers.size() < cap && (colors.length > 0 || CustomGlint.isChromatic(rl)))
                layers.add(new CustomGlint.Layer(rl, colors, speed, interp, scale, sim, scrollDir, scrollOffset));
        }
        return layers.toArray(new CustomGlint.Layer[0]);
    }

    /** Writes a {@code writeVarInt(len) + len*writeInt} color array; the counterpart to {@link #readCappedColors}. */
    public static void writeColors(FriendlyByteBuf buf, int[] colors) {
        buf.writeVarInt(colors.length);
        for (int c : colors) buf.writeInt(c);
    }

    /** Inverse of {@link #writeColors}. Drains the full sent length but keeps at most {@code cap} entries.
     *  Throws on a count past the cap. */
    public static int[] readCappedColors(FriendlyByteBuf buf, int cap) {
        int n = buf.readVarInt();
        if (n < 0 || n > MAX_WIRE_COUNT) throw new DecoderException("Bad color count: " + n);
        int keep = Math.min(n, cap);
        int[] out = new int[keep];
        for (int i = 0; i < n; i++) { int c = buf.readInt(); if (i < keep) out[i] = c; }
        return out;
    }
}
