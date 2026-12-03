package net.tunamods.customglint.module.recipe;

import net.minecraft.core.NonNullList;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.CraftingContainer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.level.Level;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;

/**
 * Shared shape for the single-property trim modifier recipes: one glint trim plus 1-8 of a modifier item
 * ({@link #modifier()}) → the same trim with one property changed by the count. Scale (slime), speed
 * (redstone), and alpha (glass) each supply only the item and the {@link #apply} step.
 */
public abstract class AbstractTrimModifierRecipe extends CustomRecipe {
    protected static final int MAX_MODIFIERS = 8;

    protected AbstractTrimModifierRecipe(ResourceLocation id, CraftingBookCategory category) {
        super(id, category);
    }

    protected abstract Item modifier();

    // count is 1 to MAX_MODIFIERS.
    protected abstract void apply(ItemStack result, int count);

    // Alpha needs a colour to tint; scale and speed don't.
    protected boolean requiresColors() { return false; }

    // For the JEI preview result.
    protected void decorateResult(ItemStack result) { }

    public final Item modifierItem() { return modifier(); }

    // Exactly as crafting would.
    public final void applyCount(ItemStack result, int count) { apply(result, count); }

    @Override
    public boolean matches(CraftingContainer pInv, Level pLevel) {
        ItemStack trim = ItemStack.EMPTY;
        int count = 0;
        for (int i = 0; i < pInv.getContainerSize(); i++) {
            ItemStack s = pInv.getItem(i);
            if (s.isEmpty()) continue;
            if (s.getItem() instanceof GlintTrimItem && GlintTrimItem.getPattern(s) != null) {
                if (!trim.isEmpty()) return false;
                trim = s;
            } else if (s.is(modifier())) {
                count++;
            } else {
                return false;
            }
        }
        if (trim.isEmpty() || count < 1 || count > MAX_MODIFIERS) return false;
        // A multi-layer trim keeps each layer's own value; see GlintTrimItem.isMultiLayer.
        if (GlintTrimItem.isMultiLayer(trim)) return false;
        return !requiresColors() || GlintTrimItem.getColors(trim).length > 0;
    }

    @Override
    public ItemStack assemble(CraftingContainer pInv, RegistryAccess pRegistryAccess) {
        ItemStack trim = ItemStack.EMPTY;
        int count = 0;
        for (int i = 0; i < pInv.getContainerSize(); i++) {
            ItemStack s = pInv.getItem(i);
            if (s.isEmpty()) continue;
            if (s.getItem() instanceof GlintTrimItem) trim = s;
            else if (s.is(modifier())) count++;
        }
        if (trim.isEmpty()) return ItemStack.EMPTY;
        if (requiresColors() && GlintTrimItem.getColors(trim).length == 0) return ItemStack.EMPTY;
        ItemStack result = trim.copy();
        result.setCount(1);
        apply(result, count);
        return result;
    }

    @Override
    public ItemStack getResultItem(RegistryAccess pRegistryAccess) {
        ItemStack result = GlintTrimItem.example(CustomGlint.WAVE, 0xFFFF0000);
        decorateResult(result);
        return result;
    }

    @Override
    public boolean isSpecial() { return true; }

    @Override
    public NonNullList<Ingredient> getIngredients() {
        NonNullList<Ingredient> list = NonNullList.create();
        list.add(Ingredient.of(GlintTrimItem.example(CustomGlint.WAVE, 0xFFFF0000)));
        list.add(Ingredient.of(modifier()));
        return list;
    }

    @Override
    public boolean canCraftInDimensions(int pWidth, int pHeight) {
        return pWidth * pHeight >= 2;
    }
}
