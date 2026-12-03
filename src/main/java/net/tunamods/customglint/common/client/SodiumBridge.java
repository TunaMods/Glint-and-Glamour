package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import org.lwjgl.system.MemoryStack;

import javax.annotation.Nullable;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Embeddium's bulk vertex writer, reached reflectively: a VertexBufferWriter takes a run of vertices as one memory
 * copy. With Oculus installed (pack on or off) Iris injects into BufferBuilder.endVertex twice, and each vertex
 * written the vanilla way allocates its callback objects (470 KB a frame for one MekaSuit's glint). Render thread
 * only.
 */
public final class SodiumBridge {
    private SodiumBridge() {}

    @Nullable private static final MethodHandle TRY_OF, PUSH, GET;
    // POSITION_TEX's description, the format every glint RenderType draws in; the registry for any other
    @Nullable private static final Object POSITION_TEX, REGISTRY;

    static {
        MethodHandle tryOf = null, push = null, get = null;
        Object positionTex = null, registryInstance = null;
        try {
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            Class<?> writer = Class.forName("net.caffeinemc.mods.sodium.api.vertex.buffer.VertexBufferWriter");
            Class<?> description = Class.forName("net.caffeinemc.mods.sodium.api.vertex.format.VertexFormatDescription");
            Class<?> registry = Class.forName("net.caffeinemc.mods.sodium.api.vertex.format.VertexFormatRegistry");
            tryOf = lookup.findStatic(writer, "tryOf", MethodType.methodType(writer, VertexConsumer.class))
                    .asType(MethodType.methodType(Object.class, VertexConsumer.class));
            push = lookup.findVirtual(writer, "push", MethodType.methodType(void.class, MemoryStack.class, long.class,
                    int.class, description))
                    .asType(MethodType.methodType(void.class, Object.class, MemoryStack.class, long.class, int.class, Object.class));
            registryInstance = lookup.findStatic(registry, "instance", MethodType.methodType(registry)).invoke();
            get = lookup.findVirtual(registry, "get", MethodType.methodType(description, VertexFormat.class));
            positionTex = get.invoke(registryInstance, DefaultVertexFormat.POSITION_TEX);
        } catch (Throwable ignored) {
            // no Embeddium (or a Sodium API that differs): every write takes the vanilla path
            tryOf = null;
            push = null;
            get = null;
            positionTex = null;
            registryInstance = null;
        }
        TRY_OF = tryOf;
        PUSH = push;
        GET = get;
        POSITION_TEX = positionTex;
        REGISTRY = registryInstance;
    }

    static boolean present() {
        return TRY_OF != null;
    }

    // null with no Embeddium, or for a consumer it doesn't extend
    @Nullable
    static Object writer(VertexConsumer vc) {
        if (TRY_OF == null) return null;
        try {
            return (Object) TRY_OF.invokeExact(vc);
        } catch (Throwable t) {
            return null;
        }
    }

    static boolean pushPositionTex(Object writer, MemoryStack stack, long ptr, int count) {
        return pushDescribed(writer, stack, ptr, count, POSITION_TEX);
    }

    private static final Map<VertexFormat, Object> DESCRIPTIONS = new IdentityHashMap<>();

    // false if it couldn't, or Embeddium has no description of the format
    static boolean push(Object writer, MemoryStack stack, long ptr, int count, VertexFormat format) {
        Object description = DESCRIPTIONS.computeIfAbsent(format, SodiumBridge::describe);
        return description != NONE && pushDescribed(writer, stack, ptr, count, description);
    }

    private static boolean pushDescribed(Object writer, MemoryStack stack, long ptr, int count, @Nullable Object description) {
        if (PUSH == null || description == null) return false;
        try {
            PUSH.invokeExact(writer, stack, ptr, count, description);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // NONE stands in for a format with no description, so computeIfAbsent caches the miss too
    private static final Object NONE = new Object();

    private static Object describe(VertexFormat format) {
        if (GET == null || REGISTRY == null) return NONE;
        try {
            Object d = GET.invoke(REGISTRY, format);
            return d != null ? d : NONE;
        } catch (Throwable t) {
            return NONE;
        }
    }
}
