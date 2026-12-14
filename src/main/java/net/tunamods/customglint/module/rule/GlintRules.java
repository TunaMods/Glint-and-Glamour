package net.tunamods.customglint.module.rule;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.logging.LogUtils;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.TagParser;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.registries.ForgeRegistries;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.ModConfigPaths;
import net.tunamods.customglint.module.network.GlintRulesSyncPacket;
import net.tunamods.customglint.module.network.ModNetworking;
import org.slf4j.Logger;

import javax.annotation.Nullable;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * "This item always comes with this glint", set with /glint rule and saved to config/glint-and-glamour/rules.json.
 * LOOT applies when the item rolls from one loot table (GlintLootModifier); DROP when one mob type drops it, drops a
 * mod adds in code included (LivingDropsEvent). Both write the glint into the stack, so it stays after the rule goes.
 * ITEM writes nothing: every stack renders with it, looked up on the client. None replaces a glint a stack has.
 * Items and targets stay ids and are never dropped on load, so a rule for a mod missing for one launch survives the
 * next save.
 */
public final class GlintRules {
    private GlintRules() {}

    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public enum Kind {
        LOOT("loot", "table"), DROP("drop", "entity"), ITEM("item", null);

        // Name in the JSON type field and in /glint rule list.
        public final String id;
        // JSON field for the target id; null for ITEM.
        @Nullable final String targetKey;

        Kind(String id, @Nullable String targetKey) {
            this.id = id;
            this.targetKey = targetKey;
        }

        @Nullable
        static Kind byId(String id) {
            for (Kind k : values()) if (k.id.equals(id)) return k;
            return null;
        }
    }

    // target is the loot table (LOOT) or entity type (DROP), null for ITEM. glint is the inner customglint tag
    // copied off the item the rule was made from.
    public record Rule(Kind kind, @Nullable ResourceLocation target, ResourceLocation item, CompoundTag glint) {
        boolean sameSlot(Rule o) {
            return kind == o.kind && item.equals(o.item) && Objects.equals(target, o.target);
        }
    }

    private static final List<Rule> RULES = new ArrayList<>();

    public static Path file() {
        return ModConfigPaths.CONFIG_DIR.resolve("rules.json");
    }

    public static List<Rule> all() {
        return Collections.unmodifiableList(RULES);
    }

    // Replaces and returns the rule for the same kind, target and item, if any. Call save and syncAll after.
    @Nullable
    public static Rule put(Rule rule) {
        for (int i = 0; i < RULES.size(); i++) {
            if (RULES.get(i).sameSlot(rule)) return RULES.set(i, rule);
        }
        RULES.add(rule);
        return null;
    }

    // Only kind's rules when kind is non-null. Call save and syncAll after.
    public static List<Rule> remove(ResourceLocation item, @Nullable Kind kind) {
        List<Rule> removed = new ArrayList<>();
        RULES.removeIf(r -> {
            boolean match = r.item.equals(item) && (kind == null || r.kind == kind);
            if (match) removed.add(r);
            return match;
        });
        return removed;
    }

    public static List<ResourceLocation> ruleItems() {
        List<ResourceLocation> out = new ArrayList<>();
        for (Rule r : RULES) if (!out.contains(r.item)) out.add(r.item);
        return out;
    }

    public static void applyLoot(ResourceLocation table, Collection<ItemStack> loot) {
        for (Rule r : RULES) {
            if (r.kind != Kind.LOOT || !table.equals(r.target)) continue;
            for (ItemStack stack : loot) applyTo(r, stack);
        }
    }

    public static void applyDrops(EntityType<?> type, Collection<ItemEntity> drops) {
        ResourceLocation typeId = ForgeRegistries.ENTITY_TYPES.getKey(type);
        if (typeId == null) return;
        for (Rule r : RULES) {
            if (r.kind != Kind.DROP || !typeId.equals(r.target)) continue;
            for (ItemEntity drop : drops) applyTo(r, drop.getItem());
        }
    }

    private static void applyTo(Rule r, ItemStack stack) {
        if (stack.isEmpty() || CustomGlint.has(stack)) return;
        if (!r.item.equals(ForgeRegistries.ITEMS.getKey(stack.getItem()))) return;
        CustomGlint.writeItemTag(stack, r.glint);
    }

    public static Map<ResourceLocation, CompoundTag> itemRules() {
        Map<ResourceLocation, CompoundTag> out = new LinkedHashMap<>();
        for (Rule r : RULES) if (r.kind == Kind.ITEM) out.put(r.item, r.glint);
        return out;
    }

    public static void syncTo(ServerPlayer player) {
        ModNetworking.CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), new GlintRulesSyncPacket(itemRules()));
    }

    public static void syncAll() {
        ModNetworking.CHANNEL.send(PacketDistributor.ALL.noArg(), new GlintRulesSyncPacket(itemRules()));
    }

    // Set when the file on disk holds something the rules in memory do not: it would not parse, or an entry
    // in it was skipped. The next save keeps a copy of that file first, so a hand-edit with one mistake in it
    // doesn't cost every rule (or the one bad entry) for good.
    private static boolean fileHasMoreThanMemory;

    /** Replaces the in-memory rules with the file's. A missing file means no rules; a bad entry is logged and
     *  skipped, and the rest still load. Returns how many rules loaded. */
    public static int load() {
        RULES.clear();
        fileHasMoreThanMemory = false;
        Path file = file();
        if (!Files.exists(file)) return 0;
        JsonArray rules;
        try {
            JsonElement root = JsonParser.parseString(Files.readString(file));
            rules = root.getAsJsonObject().getAsJsonArray("rules");
        } catch (Exception e) {
            LOGGER.error("Could not read {}: {}. It is left as it is; a copy is kept if a rule change saves over it.",
                    file, e.toString());
            fileHasMoreThanMemory = true;
            return 0;
        }
        if (rules == null) return 0;
        for (int i = 0; i < rules.size(); i++) {
            try {
                RULES.add(fromJson(rules.get(i).getAsJsonObject()));
            } catch (Exception e) {
                LOGGER.warn("Skipping rule {} in {}: {}", i + 1, file, e.getMessage());
                fileHasMoreThanMemory = true;
            }
        }
        return RULES.size();
    }

    // Written beside the file and moved into place, so a crash mid-write leaves the old file whole.
    public static boolean save() {
        JsonArray rules = new JsonArray();
        for (Rule r : RULES) rules.add(toJson(r));
        JsonObject root = new JsonObject();
        root.add("rules", rules);
        Path file = file();
        try {
            Files.createDirectories(file.getParent());
            if (fileHasMoreThanMemory && Files.exists(file)) {
                Path kept = file.resolveSibling("rules.unreadable-" + System.currentTimeMillis() + ".json");
                Files.copy(file, kept, StandardCopyOption.REPLACE_EXISTING);
                LOGGER.warn("{} had entries that did not load; the file as it was is kept at {}", file, kept);
            }
            Path temp = file.resolveSibling("rules.json.tmp");
            Files.writeString(temp, GSON.toJson(root));
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            fileHasMoreThanMemory = false;
            return true;
        } catch (Exception e) {
            LOGGER.error("Could not write {}: {}", file, e.toString());
            return false;
        }
    }

    private static JsonObject toJson(Rule r) {
        JsonObject o = new JsonObject();
        o.addProperty("type", r.kind.id);
        if (r.kind.targetKey != null) o.addProperty(r.kind.targetKey, r.target.toString());
        o.addProperty("item", r.item.toString());
        o.addProperty("glint", r.glint.toString()); // SNBT, the same text /data get prints
        return o;
    }

    private static Rule fromJson(JsonObject o) throws Exception {
        String type = str(o, "type");
        Kind kind = Kind.byId(type);
        if (kind == null) throw new IllegalArgumentException("unknown type \"" + type + "\" (use loot, drop or item)");
        ResourceLocation target = null;
        if (kind.targetKey != null) target = id(o, kind.targetKey);
        ResourceLocation item = id(o, "item");
        CompoundTag glint;
        try {
            glint = TagParser.parseTag(str(o, "glint"));
        } catch (Exception e) {
            throw new IllegalArgumentException("\"glint\" is not valid SNBT: " + e.getMessage());
        }
        if (CustomGlint.fromTag(glint) == null && !CustomGlint.tagGlowing(glint))
            throw new IllegalArgumentException("\"glint\" has no layers and no glow");
        return new Rule(kind, target, item, glint);
    }

    private static String str(JsonObject o, String key) {
        if (!o.has(key) || !o.get(key).isJsonPrimitive()) throw new IllegalArgumentException("missing \"" + key + "\"");
        return o.get(key).getAsString();
    }

    private static ResourceLocation id(JsonObject o, String key) {
        ResourceLocation id = ResourceLocation.tryParse(str(o, key));
        if (id == null) throw new IllegalArgumentException("bad id in \"" + key + "\"");
        return id;
    }
}
