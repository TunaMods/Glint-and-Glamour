package net.tunamods.customglint.common.client;

import net.minecraft.nbt.CompoundTag;
import net.tunamods.customglint.common.CustomGlint;

import javax.annotation.Nullable;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

public final class EntityGlintCache {
    private EntityGlintCache() {}

    public static final class Entry {
        @Nullable public final CustomGlint.Data data;
        public final boolean glowing;
        public final int[] glowColors;
        public final EntityGlintRender.Resolution resolution;
        public Entry(@Nullable CustomGlint.Data data, boolean glowing, int[] glowColors, float glowSpeed,
                     boolean glowInterp) {
            this.data = data;
            this.glowing = glowing;
            this.glowColors = glowColors;
            this.resolution = new EntityGlintRender.Resolution(data, glowing, glowColors, glowSpeed, glowInterp);
        }

        // The 1.9.0 form, kept for mods that build one: speed 1, smooth.
        public Entry(@Nullable CustomGlint.Data data, boolean glowing, int[] glowColors) {
            this(data, glowing, glowColors, 1.0f, true);
        }
    }

    private static final ConcurrentMap<UUID, Entry> CACHE = new ConcurrentHashMap<>();

    public static void put(UUID id, @Nullable CompoundTag glintTag) {
        if (glintTag == null || glintTag.isEmpty()) {
            CACHE.remove(id);
            return;
        }
        CustomGlint.Data data = CustomGlint.fromTag(glintTag);
        boolean glowing = CustomGlint.tagGlowing(glintTag);
        int[] glow = CustomGlint.tagGlowColors(glintTag);
        if (data == null && !glowing && glow.length == 0) {
            CACHE.remove(id);
            return;
        }
        CACHE.put(id, new Entry(data, glowing, glow, CustomGlint.tagGlowSpeed(glintTag),
                CustomGlint.tagGlowInterpolate(glintTag)));
    }

    @Nullable
    public static Entry get(UUID id) {
        return CACHE.get(id);
    }

    public static void remove(UUID id) {
        CACHE.remove(id);
    }

    public static void clear() {
        CACHE.clear();
    }
}
