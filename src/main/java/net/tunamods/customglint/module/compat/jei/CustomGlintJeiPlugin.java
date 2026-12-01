package net.tunamods.customglint.module.compat.jei;

import mezz.jei.api.IModPlugin;
import mezz.jei.api.JeiPlugin;
import mezz.jei.api.constants.RecipeTypes;
import mezz.jei.api.constants.VanillaTypes;
import mezz.jei.api.gui.builder.IRecipeLayoutBuilder;
import mezz.jei.api.gui.ingredient.ICraftingGridHelper;
import mezz.jei.api.ingredients.subtypes.ISubtypeInterpreter;
import mezz.jei.api.ingredients.subtypes.UidContext;
import mezz.jei.api.recipe.IFocusGroup;
import mezz.jei.api.recipe.category.extensions.vanilla.crafting.ICraftingCategoryExtension;
import mezz.jei.api.registration.IRecipeRegistration;
import mezz.jei.api.registration.ISubtypeRegistration;
import mezz.jei.api.registration.IVanillaCategoryExtensionRegistration;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.NonNullList;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.SmithingRecipe;
import net.minecraft.world.item.crafting.SmithingRecipeInput;
import net.minecraft.world.item.crafting.SmithingTransformRecipe;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.GlowTrimItem;
import net.tunamods.customglint.module.item.ModComponents;
import net.tunamods.customglint.module.item.ModItems;
import net.tunamods.customglint.module.menu.GlintTableMenu;
import net.tunamods.customglint.module.recipe.GlintBlackTearRecipe;
import net.tunamods.customglint.module.recipe.GlintTrimAlphaRecipe;
import net.tunamods.customglint.module.recipe.GlintGlowTrimRecipe;
import net.tunamods.customglint.module.recipe.GlintLayerTearRecipe;
import net.tunamods.customglint.module.recipe.GlintTearApplyRecipe;
import net.tunamods.customglint.module.recipe.GlintTrimBlankDuplicateRecipe;
import net.tunamods.customglint.module.recipe.GlintTrimDuplicateRecipe;
import net.tunamods.customglint.module.recipe.GlintTrimDyeRecipe;
import net.tunamods.customglint.module.recipe.GlintTrimMergeRecipe;
import net.tunamods.customglint.module.recipe.GlintTrimScaleRecipe;
import net.tunamods.customglint.module.recipe.GlintTrimSpeedRecipe;
import net.tunamods.customglint.module.recipe.GlowTrimDyeRecipe;
import net.tunamods.customglint.module.recipe.GlowTrimMergeRecipe;
import net.tunamods.customglint.module.recipe.TrimPowderRecipe;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

@JeiPlugin
public class CustomGlintJeiPlugin implements IModPlugin {

    private static final ResourceLocation UID = CustomGlint.res("jei_plugin");

    // Display-only subclass: isSpecial()=true on the parent suppresses auto-discovery;
    // this class flips it back to false so JEI renders these explicit paired entries.
    private static class TearDisplay extends GlintTearApplyRecipe {
        private final ResourceLocation design;
        private final int[] colors;
        private final boolean simultaneous;

        TearDisplay(ResourceLocation design, int[] colors, boolean simultaneous) {
            super(CraftingBookCategory.MISC);
            this.design = design;
            this.colors = colors;
            this.simultaneous = simultaneous;
        }

        @Override
        public boolean isSpecial() { return false; }

        @Override
        public NonNullList<Ingredient> getIngredients() {
            ItemStack trim = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(trim, design);
            for (int col : colors) GlintTrimItem.addColor(trim, col);
            CustomGlint.write(trim, design, colors, 1.0f, true, 1.0f, !simultaneous);
            NonNullList<Ingredient> list = NonNullList.create();
            list.add(Ingredient.of(simultaneous
                ? ModItems.GLINT_TEAR_SIMULTANEOUS.get().getDefaultInstance()
                : ModItems.GLINT_TEAR_SEQUENTIAL.get().getDefaultInstance()));
            list.add(Ingredient.of(trim));
            return list;
        }

        @Override
        public ItemStack getResultItem(HolderLookup.Provider pRegistryAccess) {
            ItemStack result = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(result, design);
            for (int col : colors) GlintTrimItem.addColor(result, col);
            CustomGlint.write(result, design, colors, 1.0f, true, 1.0f, simultaneous);
            return result;
        }
    }

    private static class DyeDisplay extends GlintTrimDyeRecipe {
        private final ResourceLocation design;
        private final Item dye;
        private final int dyeColor;

        DyeDisplay(ResourceLocation design, Item dye, int dyeColor) {
            super(CraftingBookCategory.MISC);
            this.design = design; this.dye = dye; this.dyeColor = dyeColor;
        }

        @Override public boolean isSpecial() { return false; }

        @Override
        public NonNullList<Ingredient> getIngredients() {
            ItemStack trim = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(trim, design);
            NonNullList<Ingredient> list = NonNullList.create();
            list.add(Ingredient.of(trim));
            list.add(Ingredient.of(dye));
            return list;
        }

        @Override
        public ItemStack getResultItem(HolderLookup.Provider r) {
            ItemStack result = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(result, design);
            GlintTrimItem.addColor(result, dyeColor);
            return result;
        }
    }

    private static class MergeDisplay extends GlintTrimMergeRecipe {
        private final ResourceLocation design;
        private final int[] colors; // one color per input trim

        MergeDisplay(ResourceLocation design, int[] colors) {
            super(CraftingBookCategory.MISC);
            this.design = design; this.colors = colors;
        }

        @Override public boolean isSpecial() { return false; }

        @Override
        public NonNullList<Ingredient> getIngredients() {
            NonNullList<Ingredient> list = NonNullList.create();
            for (int color : colors) {
                ItemStack trim = new ItemStack(ModItems.GLINT_TRIM.get());
                GlintTrimItem.setPattern(trim, design);
                GlintTrimItem.addColor(trim, color);
                list.add(Ingredient.of(trim));
            }
            return list;
        }

        @Override
        public ItemStack getResultItem(HolderLookup.Provider r) {
            ItemStack result = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(result, design);
            for (int color : colors) GlintTrimItem.addColor(result, color);
            return result;
        }
    }

    /** Display-only: the real GlowTrimMergeRecipe is isSpecial()=true (JEI skips it). Shows N single-colour
     *  Glow Trims combining into one multi-colour Glow Trim. Mirrors {@link MergeDisplay}. */
    private static class GlowMergeDisplay extends GlowTrimMergeRecipe {
        private final int[] colors; // one color per input trim

        GlowMergeDisplay(int[] colors) {
            super(CraftingBookCategory.MISC);
            this.colors = colors;
        }

        @Override public boolean isSpecial() { return false; }

        @Override
        public NonNullList<Ingredient> getIngredients() {
            NonNullList<Ingredient> list = NonNullList.create();
            for (int color : colors) {
                ItemStack trim = new ItemStack(ModItems.GLOW_TRIM.get());
                GlowTrimItem.addColor(trim, color);
                list.add(Ingredient.of(trim));
            }
            return list;
        }

        @Override
        public ItemStack getResultItem(HolderLookup.Provider r) {
            ItemStack result = new ItemStack(ModItems.GLOW_TRIM.get());
            for (int color : colors) GlowTrimItem.addColor(result, color);
            return result;
        }
    }

    private static class DuplicateDisplay extends GlintTrimDuplicateRecipe {
        DuplicateDisplay() { super(CraftingBookCategory.MISC); }
        @Override public boolean isSpecial() { return false; }
    }

    private static class BlankDuplicateDisplay extends GlintTrimBlankDuplicateRecipe {
        private final ResourceLocation design;

        BlankDuplicateDisplay(ResourceLocation design) {
            super(CraftingBookCategory.MISC);
            this.design = design;
        }

        @Override public boolean isSpecial() { return false; }

        @Override
        public NonNullList<Ingredient> getIngredients() {
            ItemStack trim = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(trim, design);
            // Positional 3x3: slot 4 is the centre (the trim), slot 7 the bottom centre (glowstone),
            // the rest diamonds. Mirrors GlintTrimBlankDuplicateRecipe's shape.
            NonNullList<Ingredient> list = NonNullList.withSize(9, Ingredient.EMPTY);
            for (int i = 0; i < 9; i++) {
                if (i == 4) list.set(i, Ingredient.of(trim));
                else if (i == 7) list.set(i, Ingredient.of(Items.GLOWSTONE_DUST));
                else list.set(i, Ingredient.of(Items.DIAMOND));
            }
            return list;
        }

        @Override
        public ItemStack getResultItem(HolderLookup.Provider r) {
            ItemStack result = new ItemStack(ModItems.GLINT_TRIM.get(), 2);
            GlintTrimItem.setPattern(result, design);
            return result;
        }
    }

    private static class LayerTearDisplay extends GlintLayerTearRecipe {
        private final ResourceLocation design1;
        private final int color1;
        private final ResourceLocation design2;
        private final int color2;

        LayerTearDisplay(ResourceLocation d1, int c1, ResourceLocation d2, int c2) {
            super(CraftingBookCategory.MISC);
            this.design1 = d1; this.color1 = c1; this.design2 = d2; this.color2 = c2;
        }

        @Override public boolean isSpecial() { return false; }

        @Override
        public NonNullList<Ingredient> getIngredients() {
            ItemStack t1 = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(t1, design1);
            GlintTrimItem.addColor(t1, color1);
            ItemStack t2 = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(t2, design2);
            GlintTrimItem.addColor(t2, color2);
            NonNullList<Ingredient> list = NonNullList.create();
            list.add(Ingredient.of(ModItems.GLINT_LAYER_TEAR.get().getDefaultInstance()));
            list.add(Ingredient.of(t1));
            list.add(Ingredient.of(t2));
            return list;
        }

        @Override
        public ItemStack getResultItem(HolderLookup.Provider r) {
            ItemStack result = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(result, design1);
            GlintTrimItem.addColor(result, color1);
            CustomGlint.Layer l1 = new CustomGlint.Layer(design1, new int[]{color1}, 1.0f, true, 1.0f, false);
            CustomGlint.Layer l2 = new CustomGlint.Layer(design2, new int[]{color2}, 1.0f, true, 1.0f, false);
            CustomGlint.write(result, new CustomGlint.Layer[]{l1, l2});
            return result;
        }
    }

    private static class SpeedDisplay extends GlintTrimSpeedRecipe {
        private final ResourceLocation design;
        private final int color;
        private final int count;

        SpeedDisplay(ResourceLocation design, int color, int count) {
            super(CraftingBookCategory.MISC);
            this.design = design; this.color = color; this.count = count;
        }

        @Override public boolean isSpecial() { return false; }

        @Override
        public NonNullList<Ingredient> getIngredients() {
            ItemStack trim = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(trim, design);
            GlintTrimItem.addColor(trim, color);
            NonNullList<Ingredient> list = NonNullList.create();
            list.add(Ingredient.of(trim));
            for (int i = 0; i < count; i++) list.add(Ingredient.of(Items.REDSTONE));
            return list;
        }

        @Override
        public ItemStack getResultItem(HolderLookup.Provider r) {
            ItemStack result = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(result, design);
            GlintTrimItem.addColor(result, color);
            GlintTrimItem.setSpeed(result, (float) count); // mirrors GlintTrimSpeedRecipe: one redstone = +1 speed
            return result;
        }
    }

    private static class ScaleDisplay extends GlintTrimScaleRecipe {
        private final ResourceLocation design;
        private final int color;
        private final int count;

        ScaleDisplay(ResourceLocation design, int color, int count) {
            super(CraftingBookCategory.MISC);
            this.design = design; this.color = color; this.count = count;
        }

        @Override public boolean isSpecial() { return false; }

        @Override
        public NonNullList<Ingredient> getIngredients() {
            ItemStack trim = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(trim, design);
            GlintTrimItem.addColor(trim, color);
            NonNullList<Ingredient> list = NonNullList.create();
            list.add(Ingredient.of(trim));
            for (int i = 0; i < count; i++) list.add(Ingredient.of(Items.SLIME_BALL));
            return list;
        }

        @Override
        public ItemStack getResultItem(HolderLookup.Provider r) {
            ItemStack result = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(result, design);
            GlintTrimItem.addColor(result, color);
            GlintTrimItem.setScale(result, count * 0.5f); // mirrors GlintTrimScaleRecipe: one slime ball = +0.5 scale
            return result;
        }
    }

    private static class AlphaDisplay extends GlintTrimAlphaRecipe {
        private final ResourceLocation design;
        private final int color;
        private final int count;

        AlphaDisplay(ResourceLocation design, int color, int count) {
            super(CraftingBookCategory.MISC);
            this.design = design; this.color = color; this.count = count;
        }

        @Override public boolean isSpecial() { return false; }

        @Override
        public NonNullList<Ingredient> getIngredients() {
            ItemStack trim = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(trim, design);
            GlintTrimItem.addColor(trim, color);
            NonNullList<Ingredient> list = NonNullList.create();
            list.add(Ingredient.of(trim));
            for (int i = 0; i < count; i++) list.add(Ingredient.of(Items.GLASS));
            return list;
        }

        @Override
        public ItemStack getResultItem(HolderLookup.Provider r) {
            // Mirrors GlintTrimAlphaRecipe.assemble: N glass sets the alpha, 8 glass = fully opaque.
            ItemStack result = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(result, design);
            int alpha = Math.round(count * 255f / 8f);
            GlintTrimItem.setColors(result, new int[]{ (alpha << 24) | (color & 0xFFFFFF) });
            return result;
        }
    }

    private static class BlackTearDisplay extends GlintBlackTearRecipe {
        private final ItemStack glinted;

        BlackTearDisplay(ItemStack glinted) {
            super(CraftingBookCategory.MISC);
            this.glinted = glinted;
        }

        @Override public boolean isSpecial() { return false; }

        @Override
        public NonNullList<Ingredient> getIngredients() {
            NonNullList<Ingredient> list = NonNullList.create();
            list.add(Ingredient.of(ModItems.GLINT_BLACK_TEAR.get().getDefaultInstance()));
            list.add(Ingredient.of(glinted));
            return list;
        }

        @Override
        public ItemStack getResultItem(HolderLookup.Provider r) {
            ItemStack result = glinted.copy();
            CustomGlint.remove(result);
            return result;
        }
    }

    private static class SmithingDisplay extends SmithingTransformRecipe {
        private final ResourceLocation design;
        private final int[] colors;
        private final Item base;
        private final ItemStack trim;
        private final boolean simultaneous;

        SmithingDisplay(ItemStack trim, ResourceLocation design, int[] colors, Item base, boolean simultaneous) {
            super(Ingredient.of(trim), Ingredient.of(base), Ingredient.of(Items.GLOWSTONE_DUST), CustomGlint.glinted(base, design, colors, 1.0f, true, 1.0f, simultaneous));
            this.trim = trim; this.design = design; this.colors = colors; this.base = base; this.simultaneous = simultaneous;
        }

        @Override public boolean isSpecial() { return false; }

        @Override
        public NonNullList<Ingredient> getIngredients() {
            NonNullList<Ingredient> list = NonNullList.create();
            list.add(Ingredient.of(trim));
            list.add(Ingredient.of(base));
            list.add(Ingredient.of(Items.GLOWSTONE_DUST));
            return list;
        }

        @Override
        public ItemStack assemble(SmithingRecipeInput pInput, HolderLookup.Provider pRegistryAccess) {
            ItemStack result = new ItemStack(base);
            CustomGlint.write(result, design, colors, 1.0f, true, 1.0f, simultaneous);
            return result;
        }

        @Override
        public ItemStack getResultItem(HolderLookup.Provider r) {
            ItemStack result = new ItemStack(base);
            CustomGlint.write(result, design, colors, 1.0f, true, 1.0f, simultaneous);
            return result;
        }
    }

    /** Smithing display: Glow Trim (template) + base + Glowstone Dust → base with glowColors + glowing.
     *  Mirrors {@link SmithingDisplay} but glow-only (does not touch glint Data). */
    private static class GlowSmithingDisplay extends SmithingTransformRecipe {
        private final int[] colors;
        private final Item base;
        private final ItemStack trim;

        GlowSmithingDisplay(int[] colors, Item base) {
            super(Ingredient.of(glowTrim(colors)), Ingredient.of(base), Ingredient.of(Items.GLOWSTONE_DUST), glowResult(base, colors));
            this.trim = glowTrim(colors); this.colors = colors; this.base = base;
        }

        private static ItemStack glowTrim(int[] colors) {
            ItemStack t = new ItemStack(ModItems.GLOW_TRIM.get());
            for (int c : colors) GlowTrimItem.addColor(t, c);
            return t;
        }

        private static ItemStack glowResult(Item base, int[] colors) {
            ItemStack result = new ItemStack(base);
            CustomGlint.setGlowColors(result, colors);
            CustomGlint.setGlowing(result, true);
            return result;
        }

        @Override public boolean isSpecial() { return false; }

        @Override
        public NonNullList<Ingredient> getIngredients() {
            NonNullList<Ingredient> list = NonNullList.create();
            list.add(Ingredient.of(trim));
            list.add(Ingredient.of(base));
            list.add(Ingredient.of(Items.GLOWSTONE_DUST));
            return list;
        }

        @Override
        public ItemStack assemble(SmithingRecipeInput pInput, HolderLookup.Provider pRegistryAccess) {
            return glowResult(base, colors);
        }

        @Override
        public ItemStack getResultItem(HolderLookup.Provider r) {
            return glowResult(base, colors);
        }
    }

    private static class GlowTrimDisplay extends GlintGlowTrimRecipe {
        private final ResourceLocation design;
        private final int color;

        GlowTrimDisplay(ResourceLocation design, int color) {
            super(CraftingBookCategory.MISC);
            this.design = design; this.color = color;
        }

        @Override public boolean isSpecial() { return false; }

        @Override
        public NonNullList<Ingredient> getIngredients() {
            ItemStack trim = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(trim, design);
            GlintTrimItem.addColor(trim, color);
            // Positional 3x3: slot 4 is the centre (the trim), the surrounding 8 are glowstone.
            NonNullList<Ingredient> list = NonNullList.withSize(9, Ingredient.EMPTY);
            for (int i = 0; i < 9; i++) {
                if (i == 4) list.set(i, Ingredient.of(trim));
                else list.set(i, Ingredient.of(Items.GLOWSTONE_DUST));
            }
            return list;
        }

        @Override
        public ItemStack getResultItem(HolderLookup.Provider r) {
            ItemStack result = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(result, design);
            GlintTrimItem.addColor(result, color);
            GlintTrimItem.setGlowing(result, true);
            // The glow outline is driven by the api glint component's glowing flag, not the trim's own flag,
            // so we mirror GlintGlowTrimRecipe.assemble, which sets both, and the JEI result shows the real outline.
            CustomGlint.setGlowing(result, true);
            return result;
        }
    }

    // Display-only: the real TrimPowderRecipe is isSpecial()=true (JEI skips it, and its output is random); this
    // flips that off so JEI renders the recycle recipe. The extension below drives its slots.
    private static class TrimPowderDisplay extends TrimPowderRecipe {
        TrimPowderDisplay() { super(CraftingBookCategory.MISC); }
        @Override public boolean isSpecial() { return false; }
    }

    // Custom crafting layout for the recycle recipe: 4 powder + 2 glowstone in, and the output slot cycles a
    // blank trim of every design, since the real result is random and showing one design would be misleading.
    private static class TrimPowderExtension implements ICraftingCategoryExtension<TrimPowderDisplay> {
        private final List<List<ItemStack>> inputs = new ArrayList<>();
        private final List<ItemStack> outputs = new ArrayList<>();

        TrimPowderExtension() {
            for (int i = 0; i < 4; i++) inputs.add(List.of(new ItemStack(ModItems.TRIM_POWDER.get())));
            for (int i = 0; i < 2; i++) inputs.add(List.of(new ItemStack(Items.GLOWSTONE_DUST)));
            for (String name : GlintTrimItem.PATTERNS) {
                ItemStack trim = new ItemStack(ModItems.GLINT_TRIM.get());
                GlintTrimItem.setPattern(trim, CustomGlint.designFromName(name));
                outputs.add(trim);
            }
        }

        @Override
        public void setRecipe(RecipeHolder<TrimPowderDisplay> holder, IRecipeLayoutBuilder builder,
                              ICraftingGridHelper helper, IFocusGroup focuses) {
            helper.createAndSetInputs(builder, inputs, 0, 0); // 0,0 → shapeless layout
            helper.createAndSetOutputs(builder, outputs); // multiple stacks in one slot → JEI rotates them
        }

        // Width/height 0 marks the recipe shapeless (arrangement doesn't matter), so JEI packs the ingredients
        // and draws the shapeless indicator.
        @Override public int getWidth(RecipeHolder<TrimPowderDisplay> holder) { return 0; }
        @Override public int getHeight(RecipeHolder<TrimPowderDisplay> holder) { return 0; }
    }

    // Renders a fixed 3x3 shaped layout for a display recipe whose getIngredients() is a 9-slot positional list
    // (glow-trim-plus-glowstone and the duplicate recipes), so JEI shows them shaped instead of shapeless.
    private static class ShapedDisplayExtension<R extends CraftingRecipe> implements ICraftingCategoryExtension<R> {
        @Override
        public void setRecipe(RecipeHolder<R> holder, IRecipeLayoutBuilder builder,
                              ICraftingGridHelper helper, IFocusGroup focuses) {
            R recipe = holder.value();
            List<List<ItemStack>> inputs = new ArrayList<>();
            for (Ingredient ing : recipe.getIngredients()) inputs.add(List.of(ing.getItems()));
            helper.createAndSetInputs(builder, inputs, 3, 3);
            helper.createAndSetOutputs(builder, List.of(recipe.getResultItem(RegistryAccess.EMPTY)));
        }

        @Override public int getWidth(RecipeHolder<R> holder) { return 3; }
        @Override public int getHeight(RecipeHolder<R> holder) { return 3; }
    }

    // Display-only: the real GlowTrimDyeRecipe is isSpecial()=true (JEI skips it). The extension below drives
    // its slots so the result tracks the cycling dye instead of showing a single fixed color.
    private static class GlowDyeDisplay extends GlowTrimDyeRecipe {
        GlowDyeDisplay() { super(CraftingBookCategory.MISC); }
        @Override public boolean isSpecial() { return false; }
    }

    // Custom layout for Glow Trim + dye: a blank Glow Trim plus the dye slot cycling all 16 dyes, and the result
    // slot cycling the matching colored Glow Trim. Both the dye and result lists are in DyeColor order and the
    // same length (16), so JEI's shared cycle timer advances them in lockstep: dye N shows result N.
    private static class GlowDyeExtension implements ICraftingCategoryExtension<GlowDyeDisplay> {
        private final List<List<ItemStack>> inputs = new ArrayList<>();
        private final List<ItemStack> outputs = new ArrayList<>();

        GlowDyeExtension() {
            inputs.add(List.of(new ItemStack(ModItems.GLOW_TRIM.get()))); // blank Glow Trim (static)
            List<ItemStack> dyes = new ArrayList<>();
            for (int i = 0; i < 16; i++) dyes.add(new ItemStack(GlintTableMenu.DYE_ITEMS[i]));
            inputs.add(dyes);
            for (int i = 0; i < 16; i++) {
                ItemStack trim = new ItemStack(ModItems.GLOW_TRIM.get());
                GlowTrimItem.addColor(trim, GlintTrimItem.DYE_COLORS[i]);
                outputs.add(trim);
            }
        }

        @Override
        public void setRecipe(RecipeHolder<GlowDyeDisplay> holder, IRecipeLayoutBuilder builder,
                              ICraftingGridHelper helper, IFocusGroup focuses) {
            helper.createAndSetInputs(builder, inputs, 0, 0);
            helper.createAndSetOutputs(builder, outputs); // 16 outputs cycle in sync with the 16 input dyes
        }

        @Override public int getWidth(RecipeHolder<GlowDyeDisplay> holder) { return 0; }
        @Override public int getHeight(RecipeHolder<GlowDyeDisplay> holder) { return 0; }
    }

    @Override
    public ResourceLocation getPluginUid() {
        return UID;
    }

    @Override
    public void registerVanillaCategoryExtensions(IVanillaCategoryExtensionRegistration registration) {
        registration.getCraftingCategory().addExtension(TrimPowderDisplay.class, new TrimPowderExtension());
        registration.getCraftingCategory().addExtension(GlowDyeDisplay.class, new GlowDyeExtension());
        // Force a shaped 3x3 layout (positional, no shapeless indicator) for the recipes whose ingredients sit
        // in fixed slots; otherwise JEI renders these CustomRecipes as shapeless.
        registration.getCraftingCategory().addExtension(GlowTrimDisplay.class, new ShapedDisplayExtension<GlowTrimDisplay>());
        registration.getCraftingCategory().addExtension(DuplicateDisplay.class, new ShapedDisplayExtension<DuplicateDisplay>());
        registration.getCraftingCategory().addExtension(BlankDuplicateDisplay.class, new ShapedDisplayExtension<BlankDuplicateDisplay>());
    }

    @Override
    public void registerItemSubtypes(ISubtypeRegistration registration) {
        // Every Glint/Glow Trim is the same Item; its design/colors/glow live in the config component. Without a
        // subtype interpreter JEI collapses all trims into one entry, hiding every design variant. The config
        // records are value-equal (List<Integer> colors), so returning the component distinguishes each variant.
        // (JEI 19.21 has no registerFromDataComponentTypes; that's a newer-JEI helper.)
        //
        // Split by the component ONLY for the INGREDIENT context (the ingredient list / bookmarks). For RECIPE
        // lookup return null (one shared subtype) so clicking ANY trim surfaces every trim-modifying display
        // recipe (tear / dye / merge / duplicate / speed / scale / opacity / glow / smithing); each is built
        // from a fixed sample design+colors and would otherwise only match that exact variant, hiding the rest.
        registration.registerSubtypeInterpreter(ModItems.GLINT_TRIM.get(), new ISubtypeInterpreter<>() {
            @Override
            public Object getSubtypeData(ItemStack stack, UidContext context) {
                if (context == UidContext.Recipe) return null;
                return stack.get(ModComponents.TRIM.get());
            }
            @Override
            public String getLegacyStringSubtypeInfo(ItemStack stack, UidContext context) {
                if (context == UidContext.Recipe) return "";
                Object c = stack.get(ModComponents.TRIM.get());
                return c == null ? "" : c.toString();
            }
        });
        registration.registerSubtypeInterpreter(ModItems.GLOW_TRIM.get(), new ISubtypeInterpreter<>() {
            @Override
            public Object getSubtypeData(ItemStack stack, UidContext context) {
                if (context == UidContext.Recipe) return null;
                return stack.get(ModComponents.GLOW_TRIM.get());
            }
            @Override
            public String getLegacyStringSubtypeInfo(ItemStack stack, UidContext context) {
                if (context == UidContext.Recipe) return "";
                Object c = stack.get(ModComponents.GLOW_TRIM.get());
                return c == null ? "" : c.toString();
            }
        });
    }

    @Override
    public void registerRecipes(IRecipeRegistration registration) {
        registration.addIngredientInfo(new ItemStack(ModItems.GLINT_WAND.get()), VanillaTypes.ITEM_STACK,
            Component.literal("Right-click to open the Glint Editor and paint animated enchantment glints onto any item."));
        registration.addIngredientInfo(new ItemStack(ModItems.GLINT_TABLE_ITEM.get()), VanillaTypes.ITEM_STACK,
            Component.literal("Place it down and right-click to open the slot-based trim builder. Store designs, paint them with dyes, set brightness and animation, then print finished Glint Trims to apply at a smithing table."));
        List<ItemStack> trimVariants = new ArrayList<>();
        for (String patternName : GlintTrimItem.PATTERNS) {
            ItemStack trimVariant = new ItemStack(ModItems.GLINT_TRIM.get());
            ResourceLocation patternRl;
            if (patternName.equals("vanilla")) {
                patternRl = CustomGlint.VANILLA;
            } else if (patternName.contains(":")) {
                int c = patternName.indexOf(':');
                patternRl = ResourceLocation.fromNamespaceAndPath(patternName.substring(0, c), "textures/glint/" + patternName.substring(c + 1) + ".png");
            } else {
                patternRl = CustomGlint.res("textures/glint/" + patternName + ".png");
            }
            GlintTrimItem.setPattern(trimVariant, patternRl);
            trimVariants.add(trimVariant);
        }
        registration.addIngredientInfo(trimVariants, VanillaTypes.ITEM_STACK,
            Component.literal("Smithing template carrying a glint design. Craft with dyes to add colors, then apply to any item with Glowstone Dust at a smithing table."));
        registration.addIngredientInfo(ModItems.GLINT_TEAR_SIMULTANEOUS.get().getDefaultInstance(), VanillaTypes.ITEM_STACK,
            Component.literal("Craft with any glinted item to set all layers to Simultaneous mode: all colors render at once."));
        registration.addIngredientInfo(ModItems.GLINT_TEAR_SEQUENTIAL.get().getDefaultInstance(), VanillaTypes.ITEM_STACK,
            Component.literal("Craft with any glinted item to set all layers to Sequential mode: colors cycle one at a time."));
        registration.addIngredientInfo(ModItems.GLINT_LAYER_TEAR.get().getDefaultInstance(), VanillaTypes.ITEM_STACK,
            Component.literal("Craft with two Glint Trims to merge their layer arrays into a single multi-layer trim (up to 8 layers)."));
        registration.addIngredientInfo(ModItems.GLINT_BLACK_TEAR.get().getDefaultInstance(), VanillaTypes.ITEM_STACK,
            Component.literal("Craft with any glinted item to strip all glint data from it."));
        registration.addIngredientInfo(ModItems.RAINBOW_DYE.get().getDefaultInstance(), VanillaTypes.ITEM_STACK,
            Component.literal("Use it in the Glint Table to give a color shard any custom hex color. One Rainbow Dye is consumed per custom color."));

        ResourceLocation wave    = CustomGlint.res("textures/glint/wave.png");
        ResourceLocation stripes = CustomGlint.res("textures/glint/stripes.png");
        ResourceLocation sparkle = CustomGlint.res("textures/glint/sparkle.png");
        ResourceLocation vanilla = CustomGlint.VANILLA;
        ResourceLocation crystal = CustomGlint.res("textures/glint/crystal.png");
        ResourceLocation swirl   = CustomGlint.res("textures/glint/swirl.png");
        ResourceLocation aurora  = CustomGlint.res("textures/glint/aurora.png");

        List<CraftingRecipe> tearDisplays = new ArrayList<>();
        for (boolean sim : new boolean[]{false, true}) {
            tearDisplays.add(new TearDisplay(wave,    new int[]{0xFFFF0000, 0xFF0000FF}, sim));
            tearDisplays.add(new TearDisplay(stripes, new int[]{0xFF00FF00, 0xFFFFFF00}, sim));
            tearDisplays.add(new TearDisplay(sparkle, new int[]{0xFF8800CC, 0xFFFF00FF, 0xFFFF80A0}, sim));
            tearDisplays.add(new TearDisplay(vanilla, new int[]{0xFFFF0000, 0xFFFF8000, 0xFFFFFF00, 0xFF00FF00}, sim));
            tearDisplays.add(new TearDisplay(crystal, new int[]{0xFF00FFFF, 0xFF00AAFF, 0xFF0000FF, 0xFF8800CC, 0xFFFF80A0}, sim));
            tearDisplays.add(new TearDisplay(swirl,   new int[]{0xFFFF0000, 0xFFFF8000, 0xFFFFFF00, 0xFF00FF00, 0xFF00FFFF, 0xFF0000FF, 0xFF8800CC, 0xFFFF80A0}, sim));
        }
        registration.addRecipes(RecipeTypes.CRAFTING, wrapCrafting(tearDisplays));

        List<CraftingRecipe> dyeDisplays = new ArrayList<>();
        dyeDisplays.add(new DyeDisplay(wave,    Items.RED_DYE,    GlintTrimItem.DYE_COLORS[14]));
        dyeDisplays.add(new DyeDisplay(stripes, Items.BLUE_DYE,   GlintTrimItem.DYE_COLORS[11]));
        dyeDisplays.add(new DyeDisplay(sparkle, Items.CYAN_DYE,   GlintTrimItem.DYE_COLORS[9]));
        dyeDisplays.add(new DyeDisplay(vanilla, Items.YELLOW_DYE, GlintTrimItem.DYE_COLORS[4]));
        dyeDisplays.add(new DyeDisplay(crystal, Items.PURPLE_DYE, GlintTrimItem.DYE_COLORS[10]));
        dyeDisplays.add(new DyeDisplay(swirl,   Items.LIME_DYE,   GlintTrimItem.DYE_COLORS[5]));
        registration.addRecipes(RecipeTypes.CRAFTING, wrapCrafting(dyeDisplays));

        int[] mergeColors = { 0xFFFF0000, 0xFF0000FF, 0xFF00FFFF, 0xFFFFFF00, 0xFF8800CC, 0xFF00FF00, 0xFFFF8000, 0xFFFF80A0 };
        List<CraftingRecipe> mergeDisplays = new ArrayList<>();
        for (int n = 2; n <= 8; n++) {
            mergeDisplays.add(new MergeDisplay(wave, Arrays.copyOfRange(mergeColors, 0, n)));
        }
        registration.addRecipes(RecipeTypes.CRAFTING, wrapCrafting(mergeDisplays));

        List<CraftingRecipe> duplicateDisplays = new ArrayList<>();
        duplicateDisplays.add(new DuplicateDisplay());
        duplicateDisplays.add(new BlankDuplicateDisplay(wave));
        registration.addRecipes(RecipeTypes.CRAFTING, wrapCrafting(duplicateDisplays));

        List<CraftingRecipe> layerTearDisplays = new ArrayList<>();
        layerTearDisplays.add(new LayerTearDisplay(wave,    0xFFFF0000, sparkle, 0xFF0000FF));
        layerTearDisplays.add(new LayerTearDisplay(vanilla, 0xFFFF8000, crystal, 0xFF00FFFF));
        layerTearDisplays.add(new LayerTearDisplay(stripes, 0xFF00FF00, swirl,   0xFF8800CC));
        registration.addRecipes(RecipeTypes.CRAFTING, wrapCrafting(layerTearDisplays));

        List<CraftingRecipe> blackTearDisplays = new ArrayList<>();
        blackTearDisplays.add(new BlackTearDisplay(CustomGlint.glinted(Items.DIAMOND_SWORD,     wave,    new int[]{0xFFFF0000})));
        blackTearDisplays.add(new BlackTearDisplay(CustomGlint.glinted(Items.GOLDEN_CHESTPLATE, sparkle, new int[]{0xFF00AAFF})));
        blackTearDisplays.add(new BlackTearDisplay(CustomGlint.glinted(Items.BOW,               stripes, new int[]{0xFFFFFF00})));
        blackTearDisplays.add(new BlackTearDisplay(CustomGlint.glinted(Items.BOOK,              vanilla, new int[]{0xFF8800CC})));
        registration.addRecipes(RecipeTypes.CRAFTING, wrapCrafting(blackTearDisplays));

        List<CraftingRecipe> speedDisplays = new ArrayList<>();
        for (int n = 1; n <= 8; n++) {
            speedDisplays.add(new SpeedDisplay(wave, 0xFFFF4400, n));
        }
        registration.addRecipes(RecipeTypes.CRAFTING, wrapCrafting(speedDisplays));

        List<CraftingRecipe> scaleDisplays = new ArrayList<>();
        for (int n = 1; n <= 8; n++) {
            scaleDisplays.add(new ScaleDisplay(sparkle, 0xFF00AAFF, n));
        }
        registration.addRecipes(RecipeTypes.CRAFTING, wrapCrafting(scaleDisplays));

        List<CraftingRecipe> alphaDisplays = new ArrayList<>();
        for (int n = 1; n <= 8; n++) {
            alphaDisplays.add(new AlphaDisplay(crystal, 0xFF00FFFF, n));
        }
        registration.addRecipes(RecipeTypes.CRAFTING, wrapCrafting(alphaDisplays));

        List<CraftingRecipe> glowTrimDisplays = new ArrayList<>();
        glowTrimDisplays.add(new GlowTrimDisplay(wave,    0xFFFF0000));
        glowTrimDisplays.add(new GlowTrimDisplay(sparkle, 0xFF00AAFF));
        glowTrimDisplays.add(new GlowTrimDisplay(aurora,  0xFFFFDD00));
        registration.addRecipes(RecipeTypes.CRAFTING, wrapCrafting(glowTrimDisplays));

        // Glow Trim + dye → colored Glow Trim (one entry; the dye slot cycles all 16).
        List<CraftingRecipe> glowDyeDisplays = new ArrayList<>();
        glowDyeDisplays.add(new GlowDyeDisplay());
        registration.addRecipes(RecipeTypes.CRAFTING, wrapCrafting(glowDyeDisplays));

        // Two or more Glow Trims → one Glow Trim with merged colors (cap 8).
        List<CraftingRecipe> glowMergeDisplays = new ArrayList<>();
        for (int n = 2; n <= 8; n++) {
            glowMergeDisplays.add(new GlowMergeDisplay(Arrays.copyOfRange(mergeColors, 0, n)));
        }
        registration.addRecipes(RecipeTypes.CRAFTING, wrapCrafting(glowMergeDisplays));

        ItemStack st0 = new ItemStack(ModItems.GLINT_TRIM.get()); GlintTrimItem.setPattern(st0, wave);    GlintTrimItem.addColor(st0, 0xFFFF0000);
        ItemStack st1 = new ItemStack(ModItems.GLINT_TRIM.get()); GlintTrimItem.setPattern(st1, crystal); GlintTrimItem.addColor(st1, 0xFF00FFFF); GlintTrimItem.addColor(st1, 0xFF00AAFF);
        ItemStack st2 = new ItemStack(ModItems.GLINT_TRIM.get()); GlintTrimItem.setPattern(st2, aurora);  GlintTrimItem.addColor(st2, 0xFFFF6600); GlintTrimItem.addColor(st2, 0xFFFFDD00);
        ItemStack st3 = new ItemStack(ModItems.GLINT_TRIM.get()); GlintTrimItem.setPattern(st3, swirl);   GlintTrimItem.addColor(st3, 0xFFFF0000); GlintTrimItem.addColor(st3, 0xFFFFFF00); GlintTrimItem.addColor(st3, 0xFF00FF00); GlintTrimItem.addColor(st3, 0xFF00FFFF); GlintTrimItem.addColor(st3, 0xFF0000FF);
        ItemStack st4 = new ItemStack(ModItems.GLINT_TRIM.get()); GlintTrimItem.setPattern(st4, vanilla); GlintTrimItem.addColor(st4, 0xFFFFAA00);
        List<SmithingRecipe> smithingDisplays = new ArrayList<>();
        smithingDisplays.add(new SmithingDisplay(st0, wave,    new int[]{0xFFFF0000},                                                 Items.DIAMOND_SWORD,      true));
        smithingDisplays.add(new SmithingDisplay(st1, crystal, new int[]{0xFF00FFFF, 0xFF00AAFF},                                     Items.DIAMOND_CHESTPLATE, true));
        smithingDisplays.add(new SmithingDisplay(st2, aurora,  new int[]{0xFFFF6600, 0xFFFFDD00},                                     Items.BOW,                true));
        smithingDisplays.add(new SmithingDisplay(st3, swirl,   new int[]{0xFFFF0000, 0xFFFFFF00, 0xFF00FF00, 0xFF00FFFF, 0xFF0000FF}, Items.ELYTRA,             false));
        smithingDisplays.add(new SmithingDisplay(st4, vanilla, new int[]{0xFFFFAA00},                                                 Items.ENCHANTED_BOOK,     true));
        registration.addRecipes(RecipeTypes.SMITHING, wrapSmithing(smithingDisplays));

        // Glow Trim (template) + base + Glowstone Dust → base with a coloured glow outline.
        List<SmithingRecipe> glowSmithingDisplays = new ArrayList<>();
        glowSmithingDisplays.add(new GlowSmithingDisplay(new int[]{0xFFFF0000},             Items.DIAMOND_SWORD));
        glowSmithingDisplays.add(new GlowSmithingDisplay(new int[]{0xFF00AAFF, 0xFF00FFFF}, Items.DIAMOND_CHESTPLATE));
        glowSmithingDisplays.add(new GlowSmithingDisplay(new int[]{0xFFFFDD00},             Items.BOW));
        registration.addRecipes(RecipeTypes.SMITHING, wrapSmithing(glowSmithingDisplays));

        registration.addIngredientInfo(new ItemStack(ModItems.TRIM_POWDER.get()), VanillaTypes.ITEM_STACK,
            Component.literal("Recycled from unwanted trims: smelt a Glint or Glow Trim to get it. Craft 4 with 2 Glowstone Dust for a fresh random Glint Trim."));
        List<CraftingRecipe> trimPowderDisplays = new ArrayList<>();
        trimPowderDisplays.add(new TrimPowderDisplay());
        registration.addRecipes(RecipeTypes.CRAFTING, wrapCrafting(trimPowderDisplays));

        registration.addIngredientInfo(new ItemStack(ModItems.GLINT_GUIDE.get()), VanillaTypes.ITEM_STACK,
            Component.literal("Every player gets one the first time they join a world. Right-click to read it. Craft any Glint or Glow Trim with a Book for another."));
    }

    // JEI 19 takes RecipeHolder<T> rather than bare recipes. Our display recipes are synthetic
    // (no datapack id), so we mint unique ids here purely to satisfy RecipeHolder.
    private static int jeiDisplayCounter = 0;

    private static List<RecipeHolder<CraftingRecipe>> wrapCrafting(List<CraftingRecipe> recipes) {
        List<RecipeHolder<CraftingRecipe>> out = new ArrayList<>(recipes.size());
        for (CraftingRecipe r : recipes)
            out.add(new RecipeHolder<>(CustomGlint.res("jei_c_" + (jeiDisplayCounter++)), r));
        return out;
    }

    private static List<RecipeHolder<SmithingRecipe>> wrapSmithing(List<SmithingRecipe> recipes) {
        List<RecipeHolder<SmithingRecipe>> out = new ArrayList<>(recipes.size());
        for (SmithingRecipe r : recipes)
            out.add(new RecipeHolder<>(CustomGlint.res("jei_s_" + (jeiDisplayCounter++)), r));
        return out;
    }
}
