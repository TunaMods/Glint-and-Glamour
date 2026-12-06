package net.tunamods.customglint.module.command;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.ResourceLocationArgument;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.rule.GlintRules;
import net.tunamods.customglint.module.rule.GlintRules.Kind;
import net.tunamods.customglint.module.rule.GlintRules.Rule;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;

// Hung off /glint, so it takes that command's op level 2.
public final class GlintRuleCommand {

    private static final String LANG = "commands.customglint.rule.";

    private GlintRuleCommand() {}

    // Both providers read the server's own lists, so modded loot tables and mobs tab-complete too.
    private static final SuggestionProvider<CommandSourceStack> SUGGEST_TABLES = (ctx, builder) ->
            SharedSuggestionProvider.suggestResource(
                    ctx.getSource().getServer().reloadableRegistries().getKeys(Registries.LOOT_TABLE), builder);

    private static final SuggestionProvider<CommandSourceStack> SUGGEST_ENTITIES = (ctx, builder) ->
            SharedSuggestionProvider.suggestResource(BuiltInRegistries.ENTITY_TYPE.keySet(), builder);

    // Only items that already have a rule, so remove never offers something it can't act on.
    private static final SuggestionProvider<CommandSourceStack> SUGGEST_RULE_ITEMS = (ctx, builder) ->
            SharedSuggestionProvider.suggestResource(GlintRules.ruleItems(), builder);

    static LiteralArgumentBuilder<CommandSourceStack> node() {
        // remove <item> clears all of the item's rules; remove <item> <kind> narrows it to one kind.
        RequiredArgumentBuilder<CommandSourceStack, ResourceLocation> removeItem =
                Commands.argument("item", ResourceLocationArgument.id())
                    .suggests(SUGGEST_RULE_ITEMS)
                    .executes(ctx -> remove(ctx.getSource(), ResourceLocationArgument.getId(ctx, "item"), null));
        for (Kind kind : Kind.values()) {
            removeItem.then(Commands.literal(kind.id)
                    .executes(ctx -> remove(ctx.getSource(), ResourceLocationArgument.getId(ctx, "item"), kind)));
        }
        return Commands.literal("rule")
            .then(Commands.literal("loot")
                .then(Commands.argument("table", ResourceLocationArgument.id())
                    .suggests(SUGGEST_TABLES)
                    .executes(ctx -> add(ctx.getSource(), Kind.LOOT, ResourceLocationArgument.getId(ctx, "table")))))
            .then(Commands.literal("drop")
                .then(Commands.argument("entity", ResourceLocationArgument.id())
                    .suggests(SUGGEST_ENTITIES)
                    .executes(ctx -> add(ctx.getSource(), Kind.DROP, ResourceLocationArgument.getId(ctx, "entity")))))
            .then(Commands.literal("item")
                .executes(ctx -> add(ctx.getSource(), Kind.ITEM, null)))
            .then(Commands.literal("list")
                .executes(ctx -> list(ctx.getSource())))
            .then(Commands.literal("remove")
                .then(removeItem))
            .then(Commands.literal("reload")
                .executes(ctx -> reload(ctx.getSource())));
    }

    private static int add(CommandSourceStack source, Kind kind, @Nullable ResourceLocation target) {
        ServerPlayer player = source.getPlayer();
        if (player == null) {
            source.sendFailure(Component.translatable(LANG + "need_player"));
            return 0;
        }
        ItemStack held = player.getItemInHand(InteractionHand.MAIN_HAND);
        boolean hasLayers = CustomGlint.read(held) != null;
        // Loot and drop rules copy the glow outline too, so a glow-only item is a valid template for them. An
        // item rule renders the layers alone, so it needs at least one.
        if (held.isEmpty() || !(hasLayers || (kind != Kind.ITEM && CustomGlint.isGlowing(held)))) {
            source.sendFailure(Component.translatable(LANG + "need_item"));
            return 0;
        }

        if (kind == Kind.LOOT && !source.getServer().reloadableRegistries().getKeys(Registries.LOOT_TABLE).contains(target)) {
            source.sendFailure(Component.translatable(LANG + "unknown_loot", String.valueOf(target)));
            return 0;
        }
        if (kind == Kind.DROP && !BuiltInRegistries.ENTITY_TYPE.containsKey(target)) {
            source.sendFailure(Component.translatable(LANG + "unknown_entity", String.valueOf(target)));
            return 0;
        }

        ResourceLocation item = BuiltInRegistries.ITEM.getKey(held.getItem());
        Rule rule = new Rule(kind, target, item, CustomGlint.itemGlintTag(held));
        boolean replaced = GlintRules.put(rule) != null;
        boolean saved = GlintRules.save();
        if (kind == Kind.ITEM) GlintRules.syncAll();

        Component line = Component.translatable(LANG + (replaced ? "replaced" : "added"), describe(rule));
        source.sendSuccess(() -> line, true);
        if (kind == Kind.ITEM && CustomGlint.isGlowing(held))
            source.sendSuccess(() -> Component.translatable(LANG + "item_no_glow"), false);
        if (!saved) source.sendFailure(Component.translatable(LANG + "save_failed", GlintRules.file().toString()));
        return 1;
    }

    private static int list(CommandSourceStack source) {
        List<Rule> rules = GlintRules.all();
        if (rules.isEmpty()) {
            source.sendSuccess(() -> Component.translatable(LANG + "none"), false);
            return 0;
        }
        source.sendSuccess(() -> Component.translatable(LANG + "list_header", GlintRules.file().toString()), false);
        for (Rule r : rules) {
            Component line = Component.literal("- ").append(describe(r));
            source.sendSuccess(() -> line, false);
        }
        return rules.size();
    }

    private static int remove(CommandSourceStack source, ResourceLocation item, @Nullable Kind kind) {
        List<Rule> removed = GlintRules.remove(item, kind);
        if (removed.isEmpty()) {
            source.sendFailure(kind == null ? Component.translatable(LANG + "no_rules", item.toString())
                    : Component.translatable(LANG + "no_rules_of_kind", item.toString(), kind.id));
            return 0;
        }
        boolean saved = GlintRules.save();
        if (removed.stream().anyMatch(r -> r.kind() == Kind.ITEM)) GlintRules.syncAll();
        for (Rule r : removed) {
            // LOOT and DROP wrote the glint into each stack's NBT, so those items keep it; ITEM never wrote anything.
            Component line = Component.translatable(LANG + (r.kind() == Kind.ITEM ? "removed" : "removed_kept"), describe(r));
            source.sendSuccess(() -> line, true);
        }
        if (!saved) source.sendFailure(Component.translatable(LANG + "remove_save_failed", GlintRules.file().toString()));
        return removed.size();
    }

    private static int reload(CommandSourceStack source) {
        int n = GlintRules.load();
        GlintRules.syncAll();
        String file = GlintRules.file().toString();
        source.sendSuccess(() -> n == 1 ? Component.translatable(LANG + "reloaded_one", file)
                : Component.translatable(LANG + "reloaded", n, file), true);
        return n;
    }

    // e.g. loot minecraft:entities/wither, minecraft:nether_star: wave, sparkle + glow
    private static Component describe(Rule r) {
        StringBuilder sb = new StringBuilder(r.kind().id);
        if (r.target() != null) sb.append(' ').append(r.target()).append(',');
        sb.append(' ').append(r.item()).append(": ");
        CustomGlint.Data data = CustomGlint.fromTag(r.glint());
        List<String> designs = new ArrayList<>();
        if (data != null) {
            for (CustomGlint.Layer l : data.layers())
                designs.add(CustomGlint.designName(l.design()));
        }
        Component glint = designs.isEmpty() ? Component.translatable(LANG + "no_layers") : Component.literal(String.join(", ", designs));
        if (CustomGlint.tagGlowing(r.glint())) glint = Component.translatable(LANG + "with_glow", glint);
        return Component.literal(sb.toString()).append(glint);
    }
}
