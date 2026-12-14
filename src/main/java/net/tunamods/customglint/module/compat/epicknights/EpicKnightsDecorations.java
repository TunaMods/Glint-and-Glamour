package net.tunamods.customglint.module.compat.epicknights;

import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;

import javax.annotation.Nullable;

/** Epic Knights' stored armor decorations, shared by the attach, remove and render mixins. Server-safe. */
public final class EpicKnightsDecorations {
    private EpicKnightsDecorations() {}

    public static final ResourceLocation DECORATION_COMPONENT = ResourceLocation.fromNamespaceAndPath("magistuarmory", "armor_decoration");
    public static final String ITEMS_KEY = "Items";
    public static final String NAME_KEY = "name";
    // Ours, the glint the decoration carried when it was attached
    public static final String GLINT_KEY = "customglint";

    // Read in place, so callers must not change the list.
    @Nullable
    @SuppressWarnings("deprecation")
    public static ListTag stored(ItemStack armor) {
        DataComponentType<?> type = BuiltInRegistries.DATA_COMPONENT_TYPE.get(DECORATION_COMPONENT);
        if (type == null || !(armor.get(type) instanceof CustomData data)) return null;
        CompoundTag tag = data.getUnsafe();
        if (!tag.contains(ITEMS_KEY, Tag.TAG_LIST)) return null;
        ListTag items = tag.getList(ITEMS_KEY, Tag.TAG_COMPOUND);
        return items.isEmpty() ? null : items;
    }
}
