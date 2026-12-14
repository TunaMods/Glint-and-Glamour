package net.tunamods.customglint.module.compat.epicknights;

/** NBT names for Epic Knights armor decorations, shared by the attach, remove and render mixins. Server-safe. */
public final class EpicKnightsDecorations {
    private EpicKnightsDecorations() {}

    // Epic Knights' compound on the armor holding its attached decorations
    public static final String DECORATION_TAG = "ArmorDecoration";
    // inside DECORATION_TAG, one compound per decoration
    public static final String ITEMS_KEY = "Items";
    public static final String NAME_KEY = "name";
    // ours, in a stored decoration: the glint tag the item carried when it was attached
    public static final String GLINT_KEY = "customglint";
}
