package net.tunamods.customglint.module.command;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.PacketDistributor;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.ModConfigPaths;
import net.tunamods.customglint.module.blueprint.ServerBlueprints;
import net.tunamods.customglint.module.blueprint.TrimJson;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.GlowTrimItem;
import net.tunamods.customglint.module.menu.GlintTableMenu;
import net.tunamods.customglint.module.menu.ModAttachments;
import net.tunamods.customglint.module.network.GlintStoredSyncPacket;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;

/** Runs on the server only: no client class may be referenced here. */
public class GlintCommand {

    private static final String LANG = "commands.customglint.glint.";

    // below 0.25x the glint reads as static
    private static final float SPEED_MIN = 0.25f, SPEED_MAX = 8.0f;
    // past 4x the design tiles too finely to read on an item
    private static final float SCALE_MIN = 0.25f, SCALE_MAX = 4.0f;

    private static final String[] SCROLL_NAMES = { "static", "e", "ne", "n", "nw", "w", "sw", "s", "se" };

    private static final Map<String, Integer> COLORS = new LinkedHashMap<>();

    static {
        COLORS.put("red",        CustomGlint.RED);
        COLORS.put("orange",     CustomGlint.ORANGE);
        COLORS.put("yellow",     CustomGlint.YELLOW);
        COLORS.put("lime",       CustomGlint.LIME);
        COLORS.put("green",      CustomGlint.GREEN);
        COLORS.put("cyan",       CustomGlint.CYAN);
        COLORS.put("light_blue", CustomGlint.LIGHT_BLUE);
        COLORS.put("blue",       CustomGlint.BLUE);
        COLORS.put("purple",     CustomGlint.PURPLE);
        COLORS.put("magenta",    CustomGlint.MAGENTA);
        COLORS.put("pink",       CustomGlint.PINK);
        COLORS.put("brown",      CustomGlint.BROWN);
        COLORS.put("white",      CustomGlint.WHITE);
        COLORS.put("light_gray", CustomGlint.LIGHT_GRAY);
        COLORS.put("gray",       CustomGlint.GRAY);
        COLORS.put("black",      CustomGlint.BLACK);
    }

    private static final SuggestionProvider<CommandSourceStack> SUGGEST_DESIGNS =
        (ctx, builder) -> {
            String remaining = builder.getRemaining().toLowerCase(Locale.ROOT);
            for (String name : GlintTrimItem.PATTERNS) {
                if (name.startsWith(remaining)) builder.suggest(name);
            }
            return builder.buildFuture();
        };

    private static final SuggestionProvider<CommandSourceStack> SUGGEST_SCROLL =
        (ctx, builder) -> {
            String remaining = builder.getRemaining().toLowerCase(Locale.ROOT);
            for (String name : SCROLL_NAMES) {
                if (name.startsWith(remaining)) builder.suggest(name);
            }
            return builder.buildFuture();
        };

    private static final SuggestionProvider<CommandSourceStack> SUGGEST_COLORS =
        (ctx, builder) -> {
            String remaining = builder.getRemaining();
            boolean quoted = remaining.startsWith("\"");
            String inner   = quoted ? remaining.substring(1) : remaining;
            int lastComma  = inner.lastIndexOf(',');
            String prefix  = lastComma >= 0 ? inner.substring(0, lastComma + 1) : "";
            String partial = lastComma >= 0 ? inner.substring(lastComma + 1)    : inner;
            for (String name : COLORS.keySet()) {
                if (name.startsWith(partial.toLowerCase(Locale.ROOT))) {
                    String value = prefix + name;
                    builder.suggest(quoted ? "\"" + value + "\"" : value);
                }
            }
            return builder.buildFuture();
        };

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        dispatcher.register(Commands.literal("glint")
            .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
            .then(Commands.literal("apply")
                .then(Commands.argument("design", StringArgumentType.word())
                    .suggests(SUGGEST_DESIGNS)
                    .then(Commands.argument("colors", StringArgumentType.string())
                        .suggests(SUGGEST_COLORS)
                        .executes(applyAt(0))
                        .then(Commands.argument("speed", FloatArgumentType.floatArg(SPEED_MIN, SPEED_MAX))
                            .executes(applyAt(1))
                            .then(Commands.argument("smooth", BoolArgumentType.bool())
                                .executes(applyAt(2))
                                .then(Commands.argument("scale", FloatArgumentType.floatArg(SCALE_MIN, SCALE_MAX))
                                    .executes(applyAt(3))
                                    .then(Commands.argument("simultaneous", BoolArgumentType.bool())
                                        .executes(applyAt(4))
                                        .then(Commands.argument("direction", StringArgumentType.word())
                                            .suggests(SUGGEST_SCROLL)
                                            .executes(applyAt(5))))))))))
            .then(Commands.literal("remove")
                .executes(ctx -> remove(ctx.getSource())))
            .then(Commands.literal("glow")
                .then(Commands.argument("enabled", BoolArgumentType.bool())
                    .executes(ctx -> glow(ctx.getSource(),
                        BoolArgumentType.getBool(ctx, "enabled")))))
            .then(Commands.literal("cheat")
                .executes(ctx -> cheat(ctx.getSource())))
            .then(Commands.literal("extract")
                .executes(ctx -> extract(ctx.getSource())))
            .then(Commands.literal("export")
                .then(Commands.argument("name", StringArgumentType.word())
                    .executes(ctx -> export(ctx.getSource(),
                        StringArgumentType.getString(ctx, "name")))))
            .then(GlintRuleCommand.node())
            .then(Commands.literal("entity")
                .then(Commands.argument("targets", EntityArgument.entities())
                    .then(Commands.literal("apply")
                        .then(Commands.argument("design", StringArgumentType.word())
                            .suggests(SUGGEST_DESIGNS)
                            .then(Commands.argument("colors", StringArgumentType.string())
                                .suggests(SUGGEST_COLORS)
                                .executes(applyEntityAt(0))
                                .then(Commands.argument("glowing", BoolArgumentType.bool())
                                    .executes(applyEntityAt(1))
                                    .then(Commands.argument("speed", FloatArgumentType.floatArg(SPEED_MIN, SPEED_MAX))
                                        .executes(applyEntityAt(2))
                                        .then(Commands.argument("smooth", BoolArgumentType.bool())
                                            .executes(applyEntityAt(3))
                                            .then(Commands.argument("scale", FloatArgumentType.floatArg(SCALE_MIN, SCALE_MAX))
                                                .executes(applyEntityAt(4))
                                                .then(Commands.argument("simultaneous", BoolArgumentType.bool())
                                                    .executes(applyEntityAt(5))
                                                    .then(Commands.argument("direction", StringArgumentType.word())
                                                        .suggests(SUGGEST_SCROLL)
                                                        .executes(applyEntityAt(6)))))))))))
                    .then(Commands.literal("remove")
                        .executes(ctx -> removeEntity(ctx.getSource(),
                            EntityArgument.getEntities(ctx, "targets"))))
                    .then(Commands.literal("glow")
                        .then(Commands.argument("enabled", BoolArgumentType.bool())
                            .executes(ctx -> glowEntity(ctx.getSource(),
                                EntityArgument.getEntities(ctx, "targets"),
                                BoolArgumentType.getBool(ctx, "enabled"))))))));
    }

    // Both apply chains take their optional arguments in a fixed order, so the node at depth N has exactly
    // the first N of them parsed. One executor factory per chain therefore covers every depth: read an
    // argument once the depth reaches it, otherwise substitute the default.
    private static Command<CommandSourceStack> applyAt(int level) {
        return ctx -> apply(ctx.getSource(),
            StringArgumentType.getString(ctx, "design"),
            StringArgumentType.getString(ctx, "colors"),
            level >= 1 ? FloatArgumentType.getFloat(ctx, "speed") : 1.0f,
            level >= 2 ? BoolArgumentType.getBool(ctx, "smooth") : true,
            level >= 3 ? FloatArgumentType.getFloat(ctx, "scale") : 1.0f,
            level >= 4 && BoolArgumentType.getBool(ctx, "simultaneous"),
            level >= 5 ? GlintTrimItem.scrollFromName(StringArgumentType.getString(ctx, "direction"))
                       : CustomGlint.SCROLL_E);
    }

    // The entity chain takes glowing first, so its depths do not line up with applyAt's.
    private static Command<CommandSourceStack> applyEntityAt(int level) {
        return ctx -> applyEntity(ctx.getSource(),
            EntityArgument.getEntities(ctx, "targets"),
            StringArgumentType.getString(ctx, "design"),
            StringArgumentType.getString(ctx, "colors"),
            level >= 2 ? FloatArgumentType.getFloat(ctx, "speed") : 1.0f,
            level >= 3 ? BoolArgumentType.getBool(ctx, "smooth") : true,
            level >= 4 ? FloatArgumentType.getFloat(ctx, "scale") : 1.0f,
            level >= 5 && BoolArgumentType.getBool(ctx, "simultaneous"),
            level >= 1 && BoolArgumentType.getBool(ctx, "glowing"),
            level >= 6 ? GlintTrimItem.scrollFromName(StringArgumentType.getString(ctx, "direction"))
                       : CustomGlint.SCROLL_E);
    }

    private static CustomGlint.Layer[] oneLayer(Identifier design, int[] colors, float speed, boolean smooth,
                                                float scale, boolean simultaneous, int scrollDir) {
        return CustomGlint.ensureChromaticSeeds(new CustomGlint.Layer[]{
                new CustomGlint.Layer(design, colors, speed, smooth, scale, simultaneous, scrollDir, 0.0f) });
    }

    private static int apply(CommandSourceStack source, String designName, String colorsArg,
                              float speed, boolean smooth, float scale, boolean simultaneous, int scrollDir) {
        ServerPlayer player = requirePlayer(source);
        if (player == null) return 0;

        Identifier design = resolveDesign(source, designName);
        if (design == null) return 0;
        int[] colors = parseColors(source, colorsArg);
        if (colors == null) return 0;

        ItemStack stack = requireHeldItem(source, player);
        if (stack == null) return 0;

        CustomGlint.write(stack, oneLayer(design, colors, speed, smooth, scale, simultaneous, scrollDir));
        source.sendSuccess(() -> Component.translatable(LANG + "applied"), false);
        return 1;
    }

    private static int glow(CommandSourceStack source, boolean enabled) {
        ItemStack stack = requireHeldItem(source);
        if (stack == null) return 0;

        CustomGlint.setGlowing(stack, enabled);
        source.sendSuccess(() -> Component.translatable(LANG + (enabled ? "glow_on" : "glow_off")), false);
        return 1;
    }

    private static int remove(CommandSourceStack source) {
        ItemStack stack = requireHeldItem(source);
        if (stack == null) return 0;

        if (!CustomGlint.has(stack) && !CustomGlint.hasTrim(stack)) {
            source.sendFailure(Component.translatable(LANG + "no_glint"));
            return 0;
        }

        CustomGlint.remove(stack);
        CustomGlint.removeTrim(stack); // the glint on its armor trim is a glint on the item too
        source.sendSuccess(() -> Component.translatable(LANG + "removed"), false);
        return 1;
    }

    private static int cheat(CommandSourceStack source) {
        ServerPlayer player = requirePlayer(source);
        if (player == null) return 0;

        // Copy before mutating; the decoded attachment list is immutable.
        List<String> stored = new ArrayList<>(player.getData(ModAttachments.STORED_DESIGNS.get()));
        int before = stored.size();
        if (!stored.contains(GlowTrimItem.STORAGE_KEY)) stored.add(GlowTrimItem.STORAGE_KEY);
        for (String name : GlintTrimItem.PATTERNS) if (!stored.contains(name)) stored.add(name);

        int n = stored.size() - before;
        player.setData(ModAttachments.STORED_DESIGNS.get(), stored);
        GlintTableMenu.syncStoredTo(player);
        GlintTableMenu.checkDesignAdvancements(player);

        source.sendSuccess(() -> n == 0 ? Component.translatable(LANG + "cheat_none")
                : n == 1 ? Component.translatable(LANG + "cheat_one") : Component.translatable(LANG + "cheat_many", n), false);
        return 1;
    }

    private static int extract(CommandSourceStack source) {
        ServerPlayer player = requirePlayer(source);
        if (player == null) return 0;

        ItemStack held = requireHeldItem(source, player);
        if (held == null) return 0;

        CustomGlint.Data data = requireGlint(source, held);
        if (data == null) return 0;

        // The trim every other path builds, then the held item's glint state over it as it stands, so the
        // manual glow colors, the glow speed and each layer's seed all come across, one layer or many.
        ItemStack trim = GlintTrimItem.finishedTrim(data.layers(), CustomGlint.isGlowing(held),
                CustomGlint.getGlowColors(held), "", 0);
        CustomGlint.writeState(trim, CustomGlint.readState(held));

        if (!player.getInventory().add(trim)) player.drop(trim, false);
        source.sendSuccess(() -> Component.translatable(LANG + "extracted"), false);
        return 1;
    }

    private static int export(CommandSourceStack source, String name) {
        ItemStack held = requireHeldItem(source);
        if (held == null) return 0;

        CustomGlint.Data data = requireGlint(source, held);
        if (data == null) return 0;

        if (!ServerBlueprints.saveNamed(name, TrimJson.toJson(name, data.layers(), held))) {
            source.sendFailure(Component.translatable(LANG + "export_failed", name));
            return 0;
        }
        source.sendSuccess(() -> Component.translatable(LANG + "exported", ModConfigPaths.trimFile(name).toString()), false);
        return 1;
    }

    private static int applyEntity(CommandSourceStack source, Collection<? extends Entity> targets,
                                   String designName, String colorsArg,
                                   float speed, boolean smooth, float scale, boolean simultaneous,
                                   boolean glowing, int scrollDir) {
        Identifier design = resolveDesign(source, designName);
        if (design == null) return 0;
        int[] colors = parseColors(source, colorsArg);
        if (colors == null) return 0;

        CustomGlint.Layer[] layers = oneLayer(design, colors, speed, smooth, scale, simultaneous, scrollDir);
        int count = forEachLiving(source, targets, LANG + "no_entities", le -> {
            CustomGlint.writeEntity(le, layers);
            CustomGlint.setEntityGlowing(le, glowing);
            return true;
        });
        if (count == 0) return 0;
        source.sendSuccess(() -> Component.translatable(LANG + "entity_applied", entityCount(count)), false);
        return count;
    }

    private static int removeEntity(CommandSourceStack source, Collection<? extends Entity> targets) {
        int count = forEachLiving(source, targets, LANG + "no_glinted_entities", le -> {
            if (!CustomGlint.hasEntity(le)) return false;
            CustomGlint.removeEntity(le);
            return true;
        });
        if (count == 0) return 0;
        source.sendSuccess(() -> Component.translatable(LANG + "entity_removed", entityCount(count)), false);
        return count;
    }

    private static int glowEntity(CommandSourceStack source, Collection<? extends Entity> targets, boolean enabled) {
        int count = forEachLiving(source, targets, LANG + "no_entities", le -> {
            CustomGlint.setEntityGlowing(le, enabled);
            return true;
        });
        if (count == 0) return 0;
        source.sendSuccess(() -> Component.translatable(LANG + (enabled ? "entity_glow_on" : "entity_glow_off"), entityCount(count)), false);
        return count;
    }

    private static int forEachLiving(CommandSourceStack source, Collection<? extends Entity> targets,
                                     String emptyKey, Predicate<LivingEntity> action) {
        int count = 0;
        for (Entity e : targets) {
            if (e instanceof LivingEntity le && action.test(le)) count++;
        }
        if (count == 0) source.sendFailure(Component.translatable(emptyKey));
        return count;
    }

    private static Component entityCount(int n) {
        return n == 1 ? Component.translatable(LANG + "one_entity") : Component.translatable(LANG + "entities", n);
    }

    @Nullable
    private static Identifier resolveDesign(CommandSourceStack source, String designName) {
        String key = designName.toLowerCase(Locale.ROOT);
        if (!GlintTrimItem.PATTERNS.contains(key)) {
            source.sendFailure(Component.translatable(LANG + "unknown_design", designName, String.join(", ", GlintTrimItem.PATTERNS)));
            return null;
        }
        return CustomGlint.designFromName(key);
    }

    @Nullable
    private static int[] parseColors(CommandSourceStack source, String colorsArg) {
        String[] parts = colorsArg.split(",");
        if (parts.length > CustomGlint.MAX_COLORS_PER_LAYER)
            parts = Arrays.copyOf(parts, CustomGlint.MAX_COLORS_PER_LAYER);
        int[] colors = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            String name = parts[i].trim().toLowerCase(Locale.ROOT);
            Integer c = COLORS.get(name);
            if (c == null) {
                source.sendFailure(Component.translatable(LANG + "unknown_color", name, String.join(", ", COLORS.keySet())));
                return null;
            }
            colors[i] = c;
        }
        return colors;
    }

    @Nullable
    private static ServerPlayer requirePlayer(CommandSourceStack source) {
        ServerPlayer player = source.getPlayer();
        if (player == null) source.sendFailure(Component.translatable(LANG + "need_player"));
        return player;
    }

    @Nullable
    private static ItemStack requireHeldItem(CommandSourceStack source) {
        ServerPlayer player = requirePlayer(source);
        return player == null ? null : requireHeldItem(source, player);
    }

    @Nullable
    private static ItemStack requireHeldItem(CommandSourceStack source, ServerPlayer player) {
        ItemStack stack = player.getItemInHand(InteractionHand.MAIN_HAND);
        if (stack.isEmpty()) {
            source.sendFailure(Component.translatable(LANG + "need_item"));
            return null;
        }
        return stack;
    }

    // A glint with no layers counts as none: Data.CODEC sets no minimum, and extract reads layer 0.
    @Nullable
    private static CustomGlint.Data requireGlint(CommandSourceStack source, ItemStack held) {
        CustomGlint.Data data = CustomGlint.read(held);
        if (data == null || data.layers().length == 0) {
            source.sendFailure(Component.translatable(LANG + "no_glint"));
            return null;
        }
        return data;
    }
}
