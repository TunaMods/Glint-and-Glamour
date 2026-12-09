package net.tunamods.customglint.common.client;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;

import javax.annotation.Nullable;
import java.nio.ByteBuffer;

/**
 * One kept buffer over the memory Sodium pushes vertices from, for the glow mask's writers to read and recolor
 * them in place.
 *
 * <p>{@code MemoryUtil.memGetFloat} and {@code memPutInt} wrap the address in a {@code MemorySegment} per call on
 * LWJGL 3.4. The JIT drops those when it inlines far enough and stopped doing so between two builds that did not
 * touch the writers: 2.7 MB a frame for 84 glowing Artifacts, 1.9 MB for 144 armor pieces and items, 1 MB for twelve
 * figures (JFR 024651, all of it under the two {@code push} methods). A buffer's own accessors allocate nothing.
 *
 * <p>The buffer is remade when a push lies outside it. A push from a {@code MemoryStack} gets the whole stack,
 * so the next one from that stack is inside. Render thread only.
 */
public final class PushedVertices {
    private PushedVertices() {}

    @Nullable private static ByteBuffer view;
    private static long base, end;

    public static ByteBuffer over(@Nullable MemoryStack stack, long ptr, long bytes) {
        if (view == null || ptr < base || ptr + bytes > end) {
            long from = ptr, size = bytes;
            if (stack != null) {
                long stackBase = stack.getAddress();
                if (ptr >= stackBase && ptr + bytes <= stackBase + stack.getSize()) {
                    from = stackBase;
                    size = stack.getSize();
                }
            }
            view = MemoryUtil.memByteBuffer(from, (int) size);
            base = from;
            end = from + size;
        }
        return view;
    }

    // Where an address inside the last buffer handed out sits in it.
    public static int at(long address) {
        return (int) (address - base);
    }
}
