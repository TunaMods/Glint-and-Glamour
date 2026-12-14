package net.tunamods.customglint.common.client;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.lwjgl.system.MemoryStack;

import javax.annotation.Nullable;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * Sodium's bulk vertex writer, reached reflectively so there's no dependency on it: a VertexBufferWriter takes a run
 * of vertices as one memory copy. Sodium 0.8 names the instance push {@code sodium$push}; when that isn't there the
 * public static {@code copyInto} does the same with one more copy. Render thread only.
 */
public final class SodiumBridge {
    private SodiumBridge() {}

    @Nullable private static final MethodHandle TRY_OF, PUSH;

    static {
        MethodHandle tryOf = null, push = null;
        try {
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            Class<?> writer = Class.forName("net.caffeinemc.mods.sodium.api.vertex.buffer.VertexBufferWriter");
            MethodType pushType = MethodType.methodType(void.class, Object.class, MemoryStack.class, long.class, int.class,
                    VertexFormat.class);
            tryOf = lookup.findStatic(writer, "tryOf", MethodType.methodType(writer, VertexConsumer.class, VertexFormat.class))
                    .asType(MethodType.methodType(Object.class, VertexConsumer.class, VertexFormat.class));
            try {
                push = lookup.findVirtual(writer, "sodium$push",
                        MethodType.methodType(void.class, MemoryStack.class, long.class, int.class, VertexFormat.class))
                        .asType(pushType);
            } catch (NoSuchMethodException e) {
                push = lookup.findStatic(writer, "copyInto",
                        MethodType.methodType(void.class, writer, MemoryStack.class, long.class, int.class, VertexFormat.class))
                        .asType(pushType);
            }
        } catch (Throwable ignored) {
            // no Sodium (or an API that differs): every write takes the vanilla path
            tryOf = null;
            push = null;
        }
        TRY_OF = tryOf;
        PUSH = push;
    }

    // Sodium's own entity renderer is installed. A glint over a model then draws one walk per buffer, since a
    // multi-consumer takes the whole draw off Sodium's cuboid writer.
    public static final boolean RENDERS_ENTITIES = classPresent(
            "net.caffeinemc.mods.sodium.client.render.immediate.model.EntityRenderer");

    private static boolean classPresent(String name) {
        try {
            Class.forName(name, false, SodiumBridge.class.getClassLoader());
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    static boolean present() {
        return TRY_OF != null && PUSH != null;
    }

    // null with no Sodium, or for a consumer that can't take vertices of this format in bulk
    @Nullable
    static Object writer(VertexConsumer vc, VertexFormat format) {
        if (!present()) return null;
        try {
            return (Object) TRY_OF.invokeExact(vc, format);
        } catch (Throwable t) {
            return null;
        }
    }

    // false if the push failed; the caller then writes those vertices the vanilla way
    static boolean push(Object writer, MemoryStack stack, long ptr, int count, VertexFormat format) {
        if (PUSH == null) return false;
        try {
            PUSH.invokeExact(writer, stack, ptr, count, format);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // Sodium's own fast path for a baked quad into a builder in a format it encodes (VertexConsumerMixin's putBulkData
    // wraps): the writer, BakedModelEncoder, then the sprite marked active. Called here directly, it writes the same
    // vertices without the Operation that MixinExtras allocates for every wrapped call.
    @Nullable private static final MethodHandle FAST_FORMAT, OF, ENCODE, ENCODE_ARRAYS, PACK, SPRITE_UTIL, MARK_SPRITE;

    static {
        MethodHandle fastFormat = null, of = null, encode = null, encodeArrays = null, pack = null, spriteUtil = null,
                markSprite = null;
        try {
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            Class<?> writer = Class.forName("net.caffeinemc.mods.sodium.api.vertex.buffer.VertexBufferWriter");
            Class<?> quadView = Class.forName("net.caffeinemc.mods.sodium.client.model.quad.ModelQuadView");
            Class<?> encoder = Class.forName("net.caffeinemc.mods.sodium.client.render.immediate.model.BakedModelEncoder");
            Class<?> util = Class.forName("net.caffeinemc.mods.sodium.api.texture.SpriteUtil");
            // BufferBuilderAccessor sits in a mixin package, which can't be loaded; the accessor is on BufferBuilder
            fastFormat = lookup.findVirtual(BufferBuilder.class, "sodium$fastFormat", MethodType.methodType(boolean.class));
            of = lookup.findStatic(writer, "of", MethodType.methodType(writer, VertexConsumer.class))
                    .asType(MethodType.methodType(Object.class, VertexConsumer.class));
            encode = lookup.findStatic(encoder, "writeQuadVertices", MethodType.methodType(void.class, writer,
                            PoseStack.Pose.class, quadView, int.class, int.class, int.class, boolean.class))
                    .asType(MethodType.methodType(void.class, Object.class, PoseStack.Pose.class, Object.class,
                            int.class, int.class, int.class, boolean.class));
            encodeArrays = lookup.findStatic(encoder, "writeQuadVertices", MethodType.methodType(void.class, writer,
                            PoseStack.Pose.class, quadView, float.class, float.class, float.class, float.class,
                            float[].class, boolean.class, int[].class, int.class))
                    .asType(MethodType.methodType(void.class, Object.class, PoseStack.Pose.class, Object.class,
                            float.class, float.class, float.class, float.class, float[].class, boolean.class,
                            int[].class, int.class));
            pack = lookup.findStatic(Class.forName("net.caffeinemc.mods.sodium.api.util.ColorABGR"), "pack",
                    MethodType.methodType(int.class, float.class, float.class, float.class, float.class));
            spriteUtil = lookup.findStaticGetter(util, "INSTANCE", util).asType(MethodType.methodType(Object.class));
            markSprite = lookup.findVirtual(util, "markSpriteActive",
                            MethodType.methodType(void.class, TextureAtlasSprite.class))
                    .asType(MethodType.methodType(void.class, Object.class, TextureAtlasSprite.class));
        } catch (Throwable ignored) {
            // no Sodium, or an API that differs: base ends take putBulkData
            fastFormat = null;
        }
        FAST_FORMAT = fastFormat;
        OF = of;
        ENCODE = encode;
        ENCODE_ARRAYS = encodeArrays;
        PACK = pack;
        SPRITE_UTIL = spriteUtil;
        MARK_SPRITE = markSprite;
    }

    // A plain BufferBuilder in a format Sodium encodes: the ends its putBulkData wrapper sends to BakedModelEncoder.
    static boolean encodes(VertexConsumer vc) {
        if (FAST_FORMAT == null || vc.getClass() != BufferBuilder.class) return false;
        try {
            return (boolean) FAST_FORMAT.invokeExact((BufferBuilder) vc);
        } catch (Throwable t) {
            return false;
        }
    }

    // Only for an end encodes() accepted. Sodium skips a quad with fewer than 32 ints the same way.
    static void encode(VertexConsumer vc, PoseStack.Pose pose, BakedQuad quad, float r, float g, float b, float a,
                       int light, int overlay) {
        if (quad.getVertices().length < 32) return;
        try {
            int color = (int) PACK.invokeExact(r, g, b, a);
            ENCODE.invokeExact((Object) OF.invokeExact(vc), pose, (Object) quad, color, light, overlay, false);
            markActive(quad);
        } catch (Throwable t) {
            throw new IllegalStateException("Sodium quad encoder failed", t);
        }
    }

    static void encode(VertexConsumer vc, PoseStack.Pose pose, BakedQuad quad, float[] brightness, float r, float g,
                       float b, float a, int[] lights, int overlay, boolean readExistingColor) {
        if (quad.getVertices().length < 32) return;
        try {
            ENCODE_ARRAYS.invokeExact((Object) OF.invokeExact(vc), pose, (Object) quad, r, g, b, a, brightness,
                    readExistingColor, lights, overlay);
            markActive(quad);
        } catch (Throwable t) {
            throw new IllegalStateException("Sodium quad encoder failed", t);
        }
    }

    private static void markActive(BakedQuad quad) throws Throwable {
        TextureAtlasSprite sprite = quad.getSprite();
        if (sprite != null) MARK_SPRITE.invokeExact((Object) SPRITE_UTIL.invokeExact(), sprite);
    }
}
