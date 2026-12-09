package net.tunamods.customglint.module.menu;

import com.mojang.serialization.Codec;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.attachment.AttachmentType;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;
import net.neoforged.neoforge.registries.NeoForgeRegistries;
import net.tunamods.customglint.CustomGlintMod;

import java.util.ArrayList;
import java.util.List;

public final class ModAttachments {
    private ModAttachments() {}

    public static final DeferredRegister<AttachmentType<?>> ATTACHMENT_TYPES =
            DeferredRegister.create(NeoForgeRegistries.Keys.ATTACHMENT_TYPES, CustomGlintMod.MOD_ID);

    public static final DeferredHolder<AttachmentType<?>, AttachmentType<List<String>>> STORED_DESIGNS =
            ATTACHMENT_TYPES.register("stored_designs", () ->
                    AttachmentType.<List<String>>builder(() -> new ArrayList<>())
                            .serialize(Codec.STRING.listOf().fieldOf("designs"))
                            .copyOnDeath()
                            .build());

    public static final DeferredHolder<AttachmentType<?>, AttachmentType<List<ItemStack>>> PRINTED_TRIMS =
            ATTACHMENT_TYPES.register("printed_trims", () ->
                    AttachmentType.<List<ItemStack>>builder(() -> new ArrayList<>())
                            .serialize(ItemStack.CODEC.listOf().fieldOf("trims"))
                            .copyOnDeath()
                            .build());

    // Per player, so every table the player opens shares it.
    public static final DeferredHolder<AttachmentType<?>, AttachmentType<ItemContainerContents>> GLINT_TABLE_CONTENTS =
            ATTACHMENT_TYPES.register("glint_table_contents", () ->
                    AttachmentType.<ItemContainerContents>builder(() -> ItemContainerContents.EMPTY)
                            .serialize(ItemContainerContents.CODEC.fieldOf("contents"))
                            .copyOnDeath()
                            .build());

    public static final DeferredHolder<AttachmentType<?>, AttachmentType<Boolean>> GUIDE_GIVEN =
            ATTACHMENT_TYPES.register("guide_given", () ->
                    AttachmentType.builder(() -> false)
                            .serialize(Codec.BOOL.fieldOf("given"))
                            .copyOnDeath()
                            .build());

    // By name, for the Glint Guide's treasure log.
    public static final DeferredHolder<AttachmentType<?>, AttachmentType<List<String>>> FOUND_TREASURES =
            ATTACHMENT_TYPES.register("found_treasures", () ->
                    AttachmentType.<List<String>>builder(() -> new ArrayList<>())
                            .serialize(Codec.STRING.listOf().fieldOf("treasures"))
                            .copyOnDeath()
                            .build());

    public static void register(IEventBus bus) {
        ATTACHMENT_TYPES.register(bus);
    }
}
