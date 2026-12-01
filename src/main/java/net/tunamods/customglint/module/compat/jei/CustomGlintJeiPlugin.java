package net.tunamods.customglint.module.compat.jei;

import mezz.jei.api.IModPlugin;
import mezz.jei.api.JeiPlugin;
import mezz.jei.api.constants.RecipeTypes;
import mezz.jei.api.constants.VanillaTypes;
import mezz.jei.api.gui.builder.IRecipeLayoutBuilder;
import mezz.jei.api.gui.ingredient.ICraftingGridHelper;
import mezz.jei.api.ingredients.subtypes.IIngredientSubtypeInterpreter;
import mezz.jei.api.ingredients.subtypes.UidContext;
import mezz.jei.api.recipe.IFocusGroup;
import mezz.jei.api.recipe.category.extensions.vanilla.crafting.ICraftingCategoryExtension;
import mezz.jei.api.registration.IRecipeRegistration;
import mezz.jei.api.registration.ISubtypeRegistration;
import mezz.jei.api.registration.IVanillaCategoryExtensionRegistration;
import net.minecraft.core.NonNullList;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.SmithingRecipe;
import net.minecraft.world.item.crafting.SmithingTransformRecipe;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.GlowTrimItem;
import net.tunamods.customglint.module.item.ModItems;
import net.tunamods.customglint.module.menu.GlintTableMenu;
import net.tunamods.customglint.module.recipe.GlintBlackTearRecipe;
import net.tunamods.customglint.module.recipe.GlintGlowTrimRecipe;
import net.tunamods.customglint.module.recipe.GlintLayerTearRecipe;
import net.tunamods.customglint.module.recipe.GlintTearApplyRecipe;
import net.tunamods.customglint.module.recipe.GlintTrimAlphaRecipe;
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

        TearDisplay(ResourceLocation id, ResourceLocation design, int[] colors, boolean simultaneous) {
            super(id, CraftingBookCategory.MISC);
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
        public ItemStack getResultItem(RegistryAccess pRegistryAccess) {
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

        DyeDisplay(ResourceLocation id, ResourceLocation design, Item dye, int dyeColor) {
            super(id, CraftingBookCategory.MISC);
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
        public ItemStack getResultItem(RegistryAccess r) {
            ItemStack result = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(result, design);
            GlintTrimItem.addColor(result, dyeColor);
            return result;
        }
    }

    private static class MergeDisplay extends GlintTrimMergeRecipe {
        private final ResourceLocation design;
        private final int[] colors; // one color per input trim

        MergeDisplay(ResourceLocation id, ResourceLocation design, int[] colors) {
            super(id, CraftingBookCategory.MISC);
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
        public ItemStack getResultItem(RegistryAccess r) {
            ItemStack result = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(result, design);
            for (int color : colors) GlintTrimItem.addColor(result, color);
            return result;
        }
    }

    private static class DuplicateDisplay extends GlintTrimDuplicateRecipe {
        DuplicateDisplay(ResourceLocation id) { super(id, CraftingBookCategory.MISC); }
        @Override public boolean isSpecial() { return false; }
    }

    private static class BlankDuplicateDisplay extends GlintTrimBlankDuplicateRecipe {
        private final ResourceLocation design;

        BlankDuplicateDisplay(ResourceLocation id, ResourceLocation design) {
            super(id, CraftingBookCategory.MISC);
            this.design = design;
        }

        @Override public boolean isSpecial() { return false; }

        @Override
        public NonNullList<Ingredient> getIngredients() {
            ItemStack trim = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(trim, design);
            NonNullList<Ingredient> list = NonNullList.withSize(9, Ingredient.EMPTY);
            for (int i = 0; i < 9; i++) {
                if (i == 4) list.set(i, Ingredient.of(trim));
                else if (i == 7) list.set(i, Ingredient.of(Items.GLOWSTONE_DUST));
                else list.set(i, Ingredient.of(Items.DIAMOND));
            }
            return list;
        }

        @Override
        public ItemStack getResultItem(RegistryAccess r) {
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

        LayerTearDisplay(ResourceLocation id, ResourceLocation d1, int c1, ResourceLocation d2, int c2) {
            super(id, CraftingBookCategory.MISC);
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
        public ItemStack getResultItem(RegistryAccess r) {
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

        SpeedDisplay(ResourceLocation id, ResourceLocation design, int color, int count) {
            super(id, CraftingBookCategory.MISC);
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
        public ItemStack getResultItem(RegistryAccess r) {
            ItemStack result = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(result, design);
            GlintTrimItem.addColor(result, color);
            GlintTrimItem.setSpeed(result, (float) count);
            return result;
        }
    }

    private static class ScaleDisplay extends GlintTrimScaleRecipe {
        private final ResourceLocation design;
        private final int color;
        private final int count;

        ScaleDisplay(ResourceLocation id, ResourceLocation design, int color, int count) {
            super(id, CraftingBookCategory.MISC);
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
        public ItemStack getResultItem(RegistryAccess r) {
            ItemStack result = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(result, design);
            GlintTrimItem.addColor(result, color);
            GlintTrimItem.setScale(result, count * 0.5f);
            return result;
        }
    }

    private static class AlphaDisplay extends GlintTrimAlphaRecipe {
        private final ResourceLocation design;
        private final int color; // opaque base (0xFFrrggbb); the glass count sets the alpha channel
        private final int count;

        AlphaDisplay(ResourceLocation id, ResourceLocation design, int color, int count) {
            super(id, CraftingBookCategory.MISC);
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
        public ItemStack getResultItem(RegistryAccess r) {
            ItemStack result = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(result, design);
            int alpha = Math.round(count * 255f / 8f); // mirrors GlintTrimAlphaRecipe.assemble
            GlintTrimItem.setColors(result, new int[]{ (alpha << 24) | (color & 0xFFFFFF) });
            return result;
        }
    }

    private static class BlackTearDisplay extends GlintBlackTearRecipe {
        private final ItemStack glinted;

        BlackTearDisplay(ResourceLocation id, ItemStack glinted) {
            super(id, CraftingBookCategory.MISC);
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
        public ItemStack getResultItem(RegistryAccess r) {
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

        SmithingDisplay(ResourceLocation id, ItemStack trim, ResourceLocation design, int[] colors, Item base, boolean simultaneous) {
            super(id, Ingredient.of(trim), Ingredient.of(base), Ingredient.of(Items.GLOWSTONE_DUST), CustomGlint.glinted(base, design, colors, 1.0f, true, 1.0f, simultaneous));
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
        public ItemStack assemble(Container pContainer, RegistryAccess pRegistryAccess) {
            ItemStack result = new ItemStack(base);
            CustomGlint.write(result, design, colors, 1.0f, true, 1.0f, simultaneous);
            return result;
        }

        @Override
        public ItemStack getResultItem(RegistryAccess r) {
            ItemStack result = new ItemStack(base);
            CustomGlint.write(result, design, colors, 1.0f, true, 1.0f, simultaneous);
            return result;
        }
    }

    private static class GlowTrimDisplay extends GlintGlowTrimRecipe {
        private final ResourceLocation design;
        private final int color;

        GlowTrimDisplay(ResourceLocation id, ResourceLocation design, int color) {
            super(id, CraftingBookCategory.MISC);
            this.design = design; this.color = color;
        }

        @Override public boolean isSpecial() { return false; }

        @Override
        public NonNullList<Ingredient> getIngredients() {
            ItemStack trim = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(trim, design);
            GlintTrimItem.addColor(trim, color);
            // 3x3 shaped: trim in the center, glowstone all around it.
            NonNullList<Ingredient> list = NonNullList.withSize(9, Ingredient.EMPTY);
            for (int i = 0; i < 9; i++)
                list.set(i, i == 4 ? Ingredient.of(trim) : Ingredient.of(Items.GLOWSTONE_DUST));
            return list;
        }

        @Override
        public ItemStack getResultItem(RegistryAccess r) {
            ItemStack result = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(result, design);
            GlintTrimItem.addColor(result, color);
            GlintTrimItem.setGlowing(result, true);
            CustomGlint.setGlowing(result, true); // render-level flag that drives the glow outline (mirrors GlintGlowTrimRecipe)
            return result;
        }
    }

    // Display-only: the real TrimPowderRecipe is isSpecial()=true (JEI skips it, and its output is random); this
    // flips that off so JEI renders the recycle recipe. The extension below drives its slots.
    private static class TrimPowderDisplay extends TrimPowderRecipe {
        TrimPowderDisplay(ResourceLocation id) { super(id, CraftingBookCategory.MISC); }
        @Override public boolean isSpecial() { return false; }
    }

    // Custom crafting layout for the recycle recipe: 4 powder + 2 glowstone in, and the output slot cycles a
    // blank trim of every design, since the real result is random and showing one design would be misleading.
    private static class TrimPowderExtension implements ICraftingCategoryExtension {
        private final ResourceLocation id;
        private final List<List<ItemStack>> inputs = new ArrayList<>();
        private final List<ItemStack> outputs = new ArrayList<>();

        TrimPowderExtension(TrimPowderDisplay recipe) {
            this.id = recipe.getId();
            for (int i = 0; i < 4; i++) inputs.add(List.of(new ItemStack(ModItems.TRIM_POWDER.get())));
            for (int i = 0; i < 2; i++) inputs.add(List.of(new ItemStack(Items.GLOWSTONE_DUST)));
            for (String name : GlintTrimItem.PATTERNS) {
                ItemStack trim = new ItemStack(ModItems.GLINT_TRIM.get());
                GlintTrimItem.setPattern(trim, CustomGlint.designFromName(name));
                outputs.add(trim);
            }
        }

        @Override
        public void setRecipe(IRecipeLayoutBuilder builder, ICraftingGridHelper helper, IFocusGroup focuses) {
            helper.createAndSetInputs(builder, inputs, 0, 0); // 0,0 → shapeless layout
            helper.createAndSetOutputs(builder, outputs); // multiple stacks in one slot → JEI rotates them
        }

        @Override public ResourceLocation getRegistryName() { return id; }
        @Override public int getWidth() { return 0; }
        @Override public int getHeight() { return 0; }
    }

    // Lays a display recipe's ingredients out on a fixed grid (honoring EMPTY positions) so JEI renders it
    // shaped instead of packing the ingredients shapelessly. Reads the recipe's own ingredients + result.
    private static class ShapedGridExtension implements ICraftingCategoryExtension {
        private final ResourceLocation id;
        private final int width, height;
        private final List<List<ItemStack>> inputs = new ArrayList<>();
        private final List<ItemStack> outputs;

        ShapedGridExtension(CraftingRecipe recipe, int width, int height) {
            this.id = recipe.getId();
            this.width = width;
            this.height = height;
            for (Ingredient ing : recipe.getIngredients())
                inputs.add(List.of(ing.getItems()));
            outputs = List.of(recipe.getResultItem(RegistryAccess.EMPTY));
        }

        @Override
        public void setRecipe(IRecipeLayoutBuilder builder, ICraftingGridHelper helper, IFocusGroup focuses) {
            helper.createAndSetInputs(builder, inputs, width, height);
            helper.createAndSetOutputs(builder, outputs);
        }

        @Override public ResourceLocation getRegistryName() { return id; }
        @Override public int getWidth() { return width; }
        @Override public int getHeight() { return height; }
    }

    // The Glow Trim + dye display cycles all 16 dyes in the input slot; give the output slot the matching 16
    // colored Glow Trims (same order) so the result rotates in step with the dye being shown.
    private static class GlowDyeExtension implements ICraftingCategoryExtension {
        private final ResourceLocation id;
        private final List<List<ItemStack>> inputs = new ArrayList<>();
        private final List<ItemStack> outputs = new ArrayList<>();

        GlowDyeExtension(GlowDyeDisplay recipe) {
            this.id = recipe.getId();
            inputs.add(List.of(new ItemStack(ModItems.GLOW_TRIM.get()))); // blank Glow Trim (no rotation)
            List<ItemStack> dyes = new ArrayList<>();
            for (int i = 0; i < GlintTableMenu.DYE_ITEMS.length; i++) {
                dyes.add(new ItemStack(GlintTableMenu.DYE_ITEMS[i]));
                ItemStack out = new ItemStack(ModItems.GLOW_TRIM.get());
                GlowTrimItem.addColor(out, GlintTrimItem.DYE_COLORS[i]); // DYE_ITEMS[i] and DYE_COLORS[i] share the dye's id
                outputs.add(out);
            }
            inputs.add(dyes);
        }

        @Override
        public void setRecipe(IRecipeLayoutBuilder builder, ICraftingGridHelper helper, IFocusGroup focuses) {
            helper.createAndSetInputs(builder, inputs, 0, 0);
            helper.createAndSetOutputs(builder, outputs); // 16 outputs cycle in sync with the 16 input dyes
        }

        @Override public ResourceLocation getRegistryName() { return id; }
        @Override public int getWidth() { return 0; }
        @Override public int getHeight() { return 0; }
    }

    // Display-only: the real GlowTrimDyeRecipe is isSpecial()=true (JEI skips it). The parent already supplies
    // the ingredients (a blank Glow Trim + any dye) and a colored result, so flipping the flag is enough.
    private static class GlowDyeDisplay extends GlowTrimDyeRecipe {
        GlowDyeDisplay(ResourceLocation id) { super(id, CraftingBookCategory.MISC); }
        @Override public boolean isSpecial() { return false; }
    }

    // Several single-color Glow Trims → one multi-color Glow Trim (mirrors GlowTrimMergeRecipe / the glint
    // MergeDisplay). Shapeless, so no category extension: JEI packs the inputs itself.
    private static class GlowMergeDisplay extends GlowTrimMergeRecipe {
        private final int[] colors; // one color per input trim

        GlowMergeDisplay(ResourceLocation id, int[] colors) {
            super(id, CraftingBookCategory.MISC);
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
        public ItemStack getResultItem(RegistryAccess r) {
            ItemStack result = new ItemStack(ModItems.GLOW_TRIM.get());
            for (int color : colors) GlowTrimItem.addColor(result, color);
            return result;
        }
    }

    // Smithing: Glow Trim (template) + base item + Glowstone Dust → the base item carrying a colored glow
    // outline (mirrors GlowTrimSmithingRecipe; leaves any existing glint on the base untouched).
    private static class GlowSmithingDisplay extends SmithingTransformRecipe {
        private final int[] colors;
        private final Item base;
        private final ItemStack trim;

        GlowSmithingDisplay(ResourceLocation id, ItemStack trim, int[] colors, Item base) {
            super(id, Ingredient.of(trim), Ingredient.of(base), Ingredient.of(Items.GLOWSTONE_DUST), glowResult(base, colors));
            this.trim = trim; this.colors = colors; this.base = base;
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
        public ItemStack assemble(Container pContainer, RegistryAccess pRegistryAccess) {
            return glowResult(base, colors);
        }

        @Override
        public ItemStack getResultItem(RegistryAccess r) {
            return glowResult(base, colors);
        }

        private static ItemStack glowResult(Item base, int[] colors) {
            ItemStack result = new ItemStack(base);
            CustomGlint.setGlowColors(result, colors);
            CustomGlint.setGlowing(result, true);
            return result;
        }
    }

    @Override
    public ResourceLocation getPluginUid() {
        return UID;
    }

    @Override
    public void registerVanillaCategoryExtensions(IVanillaCategoryExtensionRegistration registration) {
        var crafting = registration.getCraftingCategory();
        crafting.addCategoryExtension(TrimPowderDisplay.class, TrimPowderExtension::new);
        // Show the 3x3 shaped recipes with their real layout (diamond ring / glowstone ring, trim in the middle).
        crafting.addCategoryExtension(DuplicateDisplay.class, r -> new ShapedGridExtension(r, 3, 3));
        crafting.addCategoryExtension(BlankDuplicateDisplay.class, r -> new ShapedGridExtension(r, 3, 3));
        crafting.addCategoryExtension(GlowTrimDisplay.class, r -> new ShapedGridExtension(r, 3, 3));
        crafting.addCategoryExtension(GlowDyeDisplay.class, GlowDyeExtension::new);
    }

    @Override
    public void registerItemSubtypes(ISubtypeRegistration registration) {
        // Every Glint Trim is the same Item; its design / colors / glow live in NBT. Without a subtype
        // interpreter JEI keys all trims to one subtype and collapses the whole design selection (and the
        // trim ingredient-info page below) into a single entry. Key off pattern + colors + glow rather than
        // the whole tag so a chromatic trim's random per-stack seed doesn't split identical designs.
        //
        // Only split for the INGREDIENT context (the ingredient list / bookmarks). For RECIPE lookup return
        // NONE so every trim shares one subtype: clicking any trim then surfaces all the trim-modifying
        // display recipes (speed / scale / dye / duplicate / merge / smithing), which each use a fixed sample
        // design and would otherwise only match that exact design+colors.
        registration.registerSubtypeInterpreter(ModItems.GLINT_TRIM.get(), (stack, ctx) -> {
            if (ctx == UidContext.Recipe) return IIngredientSubtypeInterpreter.NONE;
            ResourceLocation pattern = GlintTrimItem.getPattern(stack);
            if (pattern == null) return IIngredientSubtypeInterpreter.NONE;
            StringBuilder key = new StringBuilder(pattern.toString());
            for (int color : GlintTrimItem.getColors(stack)) key.append(',').append(color);
            if (GlintTrimItem.isGlowing(stack)) key.append(":glow");
            return key.toString();
        });
        registration.registerSubtypeInterpreter(ModItems.GLOW_TRIM.get(), (stack, ctx) -> {
            if (ctx == UidContext.Recipe) return IIngredientSubtypeInterpreter.NONE;
            int[] colors = GlowTrimItem.getColors(stack);
            if (colors.length == 0) return IIngredientSubtypeInterpreter.NONE;
            StringBuilder key = new StringBuilder();
            for (int color : colors) key.append(color).append(',');
            return key.toString();
        });
    }

    @Override
    public void registerRecipes(IRecipeRegistration registration) {
        registration.addIngredientInfo(new ItemStack(ModItems.GLINT_WAND.get()), VanillaTypes.ITEM_STACK,
            Component.literal("Right-click to open the Glint Editor and paint animated enchantment glints onto any item."));
        List<ItemStack> trimVariants = new ArrayList<>();
        for (String patternName : GlintTrimItem.PATTERNS) {
            ItemStack trimVariant = new ItemStack(ModItems.GLINT_TRIM.get());
            // designFromName also maps the "chromatic" sentinel, which has no PNG; building the path inline
            // here minted a dead chromatic.png and the info entry rendered untextured.
            GlintTrimItem.setPattern(trimVariant, CustomGlint.designFromName(patternName));
            trimVariants.add(trimVariant);
        }
        registration.addIngredientInfo(trimVariants, VanillaTypes.ITEM_STACK,
            Component.literal("Smithing template carrying a glint design. Craft with dyes to add colors, then apply to any item with Glowstone Dust at a smithing table."));
        registration.addIngredientInfo(ModItems.GLINT_TEAR_SIMULTANEOUS.get().getDefaultInstance(), VanillaTypes.ITEM_STACK,
            Component.literal("Craft with any glinted item to set all layers to Simultaneous mode. All colors render at once."));
        registration.addIngredientInfo(ModItems.GLINT_TEAR_SEQUENTIAL.get().getDefaultInstance(), VanillaTypes.ITEM_STACK,
            Component.literal("Craft with any glinted item to set all layers to Sequential mode. Colors cycle one at a time."));
        registration.addIngredientInfo(ModItems.GLINT_LAYER_TEAR.get().getDefaultInstance(), VanillaTypes.ITEM_STACK,
            Component.literal("Craft with two Glint Trims to merge their layer arrays into a single multi-layer trim (up to 8 layers)."));
        registration.addIngredientInfo(ModItems.GLINT_BLACK_TEAR.get().getDefaultInstance(), VanillaTypes.ITEM_STACK,
            Component.literal("Craft with any glinted item to strip all glint data from it."));
        registration.addIngredientInfo(ModItems.RAINBOW_DYE.get().getDefaultInstance(), VanillaTypes.ITEM_STACK,
            Component.literal("Use it in the Glint Table to give a color shard any custom hex color. One Rainbow Dye is consumed per custom color."));

        ResourceLocation wave    = CustomGlint.WAVE;
        ResourceLocation stripes = CustomGlint.STRIPES;
        ResourceLocation sparkle = CustomGlint.SPARKLE;
        ResourceLocation vanilla = CustomGlint.VANILLA;
        ResourceLocation crystal = CustomGlint.CRYSTAL;
        ResourceLocation swirl   = CustomGlint.SWIRL;
        ResourceLocation aurora  = CustomGlint.AURORA;

        List<CraftingRecipe> tearDisplays = new ArrayList<>();
        for (boolean sim : new boolean[]{false, true}) {
            tearDisplays.add(new TearDisplay(CustomGlint.res("jei_tear_" + (sim ? "sim" : "seq") + "_0"), wave,    new int[]{0xFFFF0000, 0xFF0000FF}, sim));
            tearDisplays.add(new TearDisplay(CustomGlint.res("jei_tear_" + (sim ? "sim" : "seq") + "_1"), stripes, new int[]{0xFF00FF00, 0xFFFFFF00}, sim));
            tearDisplays.add(new TearDisplay(CustomGlint.res("jei_tear_" + (sim ? "sim" : "seq") + "_2"), sparkle, new int[]{0xFF8800CC, 0xFFFF00FF, 0xFFFF80A0}, sim));
            tearDisplays.add(new TearDisplay(CustomGlint.res("jei_tear_" + (sim ? "sim" : "seq") + "_3"), vanilla,    new int[]{0xFFFF0000, 0xFFFF8000, 0xFFFFFF00, 0xFF00FF00}, sim));
            tearDisplays.add(new TearDisplay(CustomGlint.res("jei_tear_" + (sim ? "sim" : "seq") + "_4"), crystal, new int[]{0xFF00FFFF, 0xFF00AAFF, 0xFF0000FF, 0xFF8800CC, 0xFFFF80A0}, sim));
            tearDisplays.add(new TearDisplay(CustomGlint.res("jei_tear_" + (sim ? "sim" : "seq") + "_5"), swirl,   new int[]{0xFFFF0000, 0xFFFF8000, 0xFFFFFF00, 0xFF00FF00, 0xFF00FFFF, 0xFF0000FF, 0xFF8800CC, 0xFFFF80A0}, sim));
        }
        registration.addRecipes(RecipeTypes.CRAFTING, tearDisplays);

        List<CraftingRecipe> dyeDisplays = new ArrayList<>();
        dyeDisplays.add(new DyeDisplay(CustomGlint.res("jei_dye_0"), wave,    Items.RED_DYE,    GlintTrimItem.DYE_COLORS[14]));
        dyeDisplays.add(new DyeDisplay(CustomGlint.res("jei_dye_1"), stripes, Items.BLUE_DYE,   GlintTrimItem.DYE_COLORS[11]));
        dyeDisplays.add(new DyeDisplay(CustomGlint.res("jei_dye_2"), sparkle, Items.CYAN_DYE,   GlintTrimItem.DYE_COLORS[9]));
        dyeDisplays.add(new DyeDisplay(CustomGlint.res("jei_dye_3"), vanilla,    Items.YELLOW_DYE, GlintTrimItem.DYE_COLORS[4]));
        dyeDisplays.add(new DyeDisplay(CustomGlint.res("jei_dye_4"), crystal, Items.PURPLE_DYE, GlintTrimItem.DYE_COLORS[10]));
        dyeDisplays.add(new DyeDisplay(CustomGlint.res("jei_dye_5"), swirl,   Items.LIME_DYE,   GlintTrimItem.DYE_COLORS[5]));
        registration.addRecipes(RecipeTypes.CRAFTING, dyeDisplays);

        int[] mergeColors = { 0xFFFF0000, 0xFF0000FF, 0xFF00FFFF, 0xFFFFFF00, 0xFF8800CC, 0xFF00FF00, 0xFFFF8000, 0xFFFF80A0 };
        List<CraftingRecipe> mergeDisplays = new ArrayList<>();
        for (int n = 2; n <= 8; n++) {
            mergeDisplays.add(new MergeDisplay(
                CustomGlint.res("jei_merge_" + (n - 2)),
                wave, Arrays.copyOfRange(mergeColors, 0, n)
            ));
        }
        registration.addRecipes(RecipeTypes.CRAFTING, mergeDisplays);

        List<CraftingRecipe> duplicateDisplays = new ArrayList<>();
        duplicateDisplays.add(new DuplicateDisplay(CustomGlint.res("jei_duplicate_0")));
        duplicateDisplays.add(new BlankDuplicateDisplay(CustomGlint.res("jei_duplicate_1"), wave));
        registration.addRecipes(RecipeTypes.CRAFTING, duplicateDisplays);

        List<CraftingRecipe> layerTearDisplays = new ArrayList<>();
        layerTearDisplays.add(new LayerTearDisplay(CustomGlint.res("jei_layer_0"), wave,    0xFFFF0000, sparkle, 0xFF0000FF));
        layerTearDisplays.add(new LayerTearDisplay(CustomGlint.res("jei_layer_1"), vanilla,    0xFFFF8000, crystal, 0xFF00FFFF));
        layerTearDisplays.add(new LayerTearDisplay(CustomGlint.res("jei_layer_2"), stripes, 0xFF00FF00, swirl,   0xFF8800CC));
        registration.addRecipes(RecipeTypes.CRAFTING, layerTearDisplays);

        List<CraftingRecipe> blackTearDisplays = new ArrayList<>();
        blackTearDisplays.add(new BlackTearDisplay(CustomGlint.res("jei_black_0"), CustomGlint.glinted(Items.DIAMOND_SWORD,    wave,    new int[]{0xFFFF0000})));
        blackTearDisplays.add(new BlackTearDisplay(CustomGlint.res("jei_black_1"), CustomGlint.glinted(Items.GOLDEN_CHESTPLATE, sparkle, new int[]{0xFF00AAFF})));
        blackTearDisplays.add(new BlackTearDisplay(CustomGlint.res("jei_black_2"), CustomGlint.glinted(Items.BOW,               stripes, new int[]{0xFFFFFF00})));
        blackTearDisplays.add(new BlackTearDisplay(CustomGlint.res("jei_black_3"), CustomGlint.glinted(Items.BOOK,              vanilla,    new int[]{0xFF8800CC})));
        registration.addRecipes(RecipeTypes.CRAFTING, blackTearDisplays);

        List<CraftingRecipe> speedDisplays = new ArrayList<>();
        for (int n = 1; n <= 8; n++) {
            speedDisplays.add(new SpeedDisplay(CustomGlint.res("jei_speed_" + n), wave, 0xFFFF4400, n));
        }
        registration.addRecipes(RecipeTypes.CRAFTING, speedDisplays);

        List<CraftingRecipe> scaleDisplays = new ArrayList<>();
        for (int n = 1; n <= 8; n++) {
            scaleDisplays.add(new ScaleDisplay(CustomGlint.res("jei_scale_" + n), sparkle, 0xFF00AAFF, n));
        }
        registration.addRecipes(RecipeTypes.CRAFTING, scaleDisplays);

        List<CraftingRecipe> alphaDisplays = new ArrayList<>();
        for (int n = 1; n <= 8; n++) {
            alphaDisplays.add(new AlphaDisplay(CustomGlint.res("jei_alpha_" + n), crystal, 0xFF00FFFF, n));
        }
        registration.addRecipes(RecipeTypes.CRAFTING, alphaDisplays);

        List<CraftingRecipe> glowTrimDisplays = new ArrayList<>();
        glowTrimDisplays.add(new GlowTrimDisplay(CustomGlint.res("jei_glow_0"), wave,    0xFFFF0000));
        glowTrimDisplays.add(new GlowTrimDisplay(CustomGlint.res("jei_glow_1"), sparkle, 0xFF00AAFF));
        glowTrimDisplays.add(new GlowTrimDisplay(CustomGlint.res("jei_glow_2"), aurora,  0xFFFFDD00));
        registration.addRecipes(RecipeTypes.CRAFTING, glowTrimDisplays);

        // Glow Trim + dye → colored Glow Trim (one entry; the dye slot cycles all 16).
        registration.addRecipes(RecipeTypes.CRAFTING,
            List.of(new GlowDyeDisplay(CustomGlint.res("jei_glow_dye"))));

        // Glow Trim merge: several single-color Glow Trims → one multi-color Glow Trim (stacks like the glint merge).
        int[] glowMergeColors = { 0xFFFF0000, 0xFF0000FF, 0xFF00FFFF, 0xFFFFFF00, 0xFF8800CC, 0xFF00FF00, 0xFFFF8000, 0xFFFF80A0 };
        List<CraftingRecipe> glowMergeDisplays = new ArrayList<>();
        for (int n = 2; n <= 8; n++) {
            glowMergeDisplays.add(new GlowMergeDisplay(
                CustomGlint.res("jei_glow_merge_" + (n - 2)),
                Arrays.copyOfRange(glowMergeColors, 0, n)
            ));
        }
        registration.addRecipes(RecipeTypes.CRAFTING, glowMergeDisplays);

        ItemStack st0 = new ItemStack(ModItems.GLINT_TRIM.get()); GlintTrimItem.setPattern(st0, wave);    GlintTrimItem.addColor(st0, 0xFFFF0000);
        ItemStack st1 = new ItemStack(ModItems.GLINT_TRIM.get()); GlintTrimItem.setPattern(st1, crystal); GlintTrimItem.addColor(st1, 0xFF00FFFF); GlintTrimItem.addColor(st1, 0xFF00AAFF);
        ItemStack st2 = new ItemStack(ModItems.GLINT_TRIM.get()); GlintTrimItem.setPattern(st2, aurora);  GlintTrimItem.addColor(st2, 0xFFFF6600); GlintTrimItem.addColor(st2, 0xFFFFDD00);
        ItemStack st3 = new ItemStack(ModItems.GLINT_TRIM.get()); GlintTrimItem.setPattern(st3, swirl);   GlintTrimItem.addColor(st3, 0xFFFF0000); GlintTrimItem.addColor(st3, 0xFFFFFF00); GlintTrimItem.addColor(st3, 0xFF00FF00); GlintTrimItem.addColor(st3, 0xFF00FFFF); GlintTrimItem.addColor(st3, 0xFF0000FF);
        ItemStack st4 = new ItemStack(ModItems.GLINT_TRIM.get()); GlintTrimItem.setPattern(st4, vanilla); GlintTrimItem.addColor(st4, 0xFFFFAA00);
        List<SmithingRecipe> smithingDisplays = new ArrayList<>();
        smithingDisplays.add(new SmithingDisplay(CustomGlint.res("jei_smithing_0"), st0, wave,    new int[]{0xFFFF0000},                                                          Items.DIAMOND_SWORD,      true));
        smithingDisplays.add(new SmithingDisplay(CustomGlint.res("jei_smithing_1"), st1, crystal, new int[]{0xFF00FFFF, 0xFF00AAFF},                                              Items.DIAMOND_CHESTPLATE, true));
        smithingDisplays.add(new SmithingDisplay(CustomGlint.res("jei_smithing_2"), st2, aurora,  new int[]{0xFFFF6600, 0xFFFFDD00},                                              Items.BOW,                true));
        smithingDisplays.add(new SmithingDisplay(CustomGlint.res("jei_smithing_3"), st3, swirl,   new int[]{0xFFFF0000, 0xFFFFFF00, 0xFF00FF00, 0xFF00FFFF, 0xFF0000FF},          Items.ELYTRA,             false));
        smithingDisplays.add(new SmithingDisplay(CustomGlint.res("jei_smithing_4"), st4, vanilla, new int[]{0xFFFFAA00},                                                          Items.ENCHANTED_BOOK,     true));
        registration.addRecipes(RecipeTypes.SMITHING, smithingDisplays);

        // Glow smithing: Glow Trim + base item + Glowstone Dust → the base item with a colored outline glow.
        ItemStack gst0 = new ItemStack(ModItems.GLOW_TRIM.get()); GlowTrimItem.addColor(gst0, 0xFFFF0000);
        ItemStack gst1 = new ItemStack(ModItems.GLOW_TRIM.get()); GlowTrimItem.addColor(gst1, 0xFF00AAFF); GlowTrimItem.addColor(gst1, 0xFF00FFFF);
        ItemStack gst2 = new ItemStack(ModItems.GLOW_TRIM.get()); GlowTrimItem.addColor(gst2, 0xFFFFDD00);
        List<SmithingRecipe> glowSmithingDisplays = new ArrayList<>();
        glowSmithingDisplays.add(new GlowSmithingDisplay(CustomGlint.res("jei_glow_smithing_0"), gst0, new int[]{0xFFFF0000},             Items.DIAMOND_SWORD));
        glowSmithingDisplays.add(new GlowSmithingDisplay(CustomGlint.res("jei_glow_smithing_1"), gst1, new int[]{0xFF00AAFF, 0xFF00FFFF}, Items.DIAMOND_CHESTPLATE));
        glowSmithingDisplays.add(new GlowSmithingDisplay(CustomGlint.res("jei_glow_smithing_2"), gst2, new int[]{0xFFFFDD00},             Items.ELYTRA));
        registration.addRecipes(RecipeTypes.SMITHING, glowSmithingDisplays);

        registration.addIngredientInfo(new ItemStack(ModItems.TRIM_POWDER.get()), VanillaTypes.ITEM_STACK,
            Component.literal("Recycled from unwanted trims: smelt a Glint or Glow Trim to get it. Craft 4 with 2 Glowstone Dust for a fresh random Glint Trim."));
        registration.addRecipes(RecipeTypes.CRAFTING,
            List.of(new TrimPowderDisplay(CustomGlint.res("jei_trim_powder"))));

        registration.addIngredientInfo(new ItemStack(ModItems.GLINT_GUIDE.get()), VanillaTypes.ITEM_STACK,
            Component.literal("Every player gets one the first time they join a world. Right-click to read it. Craft any Glint or Glow Trim with a Book for another."));
    }
}
