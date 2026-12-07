package net.tunamods.customglint.module.compat.jei;

import mezz.jei.api.IModPlugin;
import mezz.jei.api.JeiPlugin;
import mezz.jei.api.constants.RecipeTypes;
import mezz.jei.api.constants.VanillaTypes;
import mezz.jei.api.gui.builder.IIngredientAcceptor;
import mezz.jei.api.ingredients.subtypes.UidContext;
import mezz.jei.api.recipe.category.extensions.vanilla.smithing.ISmithingCategoryExtension;
import mezz.jei.api.recipe.vanilla.IJeiShapedRecipeBuilder;
import mezz.jei.api.recipe.vanilla.IVanillaRecipeFactory;
import mezz.jei.api.registration.IRecipeRegistration;
import mezz.jei.api.registration.ISubtypeRegistration;
import mezz.jei.api.registration.IVanillaCategoryExtensionRegistration;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.ShapelessRecipe;
import net.minecraft.world.item.crafting.SmithingRecipe;
import net.minecraft.world.item.crafting.SmithingTransformRecipe;
import net.minecraft.world.item.crafting.display.RecipeDisplay;
import net.minecraft.world.item.crafting.display.ShapelessCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplay;
import net.minecraft.world.level.ItemLike;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.GlowTrimItem;
import net.tunamods.customglint.module.item.ModItems;
import net.tunamods.customglint.module.menu.GlintTableMenu;
import net.tunamods.customglint.module.recipe.GlintLayerTearRecipe;
import net.tunamods.customglint.module.recipe.GlintMobTearRecipe;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * JEI integration: ingredient-info pages plus hand-built example recipes that preview the glint
 * crafts (tear, dye, merge, layer, black tear, speed, scale, glow trim) and the smithing application.
 *
 * <p>The real custom-serializer recipes don't carry component-aware previews (their ingredients are
 * item-only and would show blank trims), so these synthetic displays exist purely to show players a
 * concrete colored example of each craft. On 26.1 the old {@code getIngredients()}/{@code getResultItem()}
 * override path is gone; previews now ride the {@link SlotDisplay} system. Each slot is fed an
 * {@link ItemStackTemplate} built from a fully glinted stack, so the trim colors and the finished glint
 * render in the slot. Crafting examples use JEI's {@link IVanillaRecipeFactory#createShapedRecipeBuilder}
 * (per-slot {@link SlotDisplay} overrides); smithing examples build a {@link SmithingTransformRecipe}
 * whose result template carries the glint.
 */
@JeiPlugin
public class CustomGlintJeiPlugin implements IModPlugin {

    private static final Identifier UID = CustomGlint.res("jei_plugin");

    private static final int[] MERGE_PALETTE =
            { 0xFFFF0000, 0xFF0000FF, 0xFF00FFFF, 0xFFFFFF00, 0xFF8800CC, 0xFF00FF00, 0xFFFF8000, 0xFFFF80A0 };

    @Override
    public Identifier getPluginUid() {
        return UID;
    }

    @Override
    public void registerItemSubtypes(ISubtypeRegistration registration) {
        // Every Glint Trim is the same Item; its design/colors/glow live in NBT. Without a subtype interpreter
        // JEI keys all trims to one subtype and collapses the whole design selection (and the trim ingredient-
        // info page below) into a single entry. Key off pattern + colors + glow rather than the whole component
        // so a chromatic trim's random per-stack seed doesn't split identical designs.
        //
        // Only split for the INGREDIENT context (the ingredient list / bookmarks). For RECIPE lookup return NONE
        // so every trim shares one subtype; clicking any trim then surfaces all the trim-modifying display
        // recipes (tear / dye / merge / duplicate / speed / scale / opacity / glow / smithing), which each use a
        // fixed sample design and would otherwise only match that exact design+colors.
        // getSubtypeData returns null for "no subtype", the sentinel that collapses trims to one entry.
        registration.registerSubtypeInterpreter(ModItems.GLINT_TRIM.get(), (stack, ctx) -> {
            if (ctx == UidContext.Recipe) return null;
            Identifier pattern = GlintTrimItem.getPattern(stack);
            if (pattern == null) return null;
            StringBuilder key = new StringBuilder(pattern.toString());
            for (int color : GlintTrimItem.getColors(stack)) key.append(',').append(color);
            if (GlintTrimItem.isGlowing(stack)) key.append(":glow");
            return key.toString();
        });
        registration.registerSubtypeInterpreter(ModItems.GLOW_TRIM.get(), (stack, ctx) -> {
            if (ctx == UidContext.Recipe) return null;
            int[] colors = GlowTrimItem.getColors(stack);
            if (colors.length == 0) return null;
            StringBuilder key = new StringBuilder();
            for (int color : colors) key.append(color).append(',');
            return key.toString();
        });
    }

    @Override
    public void registerVanillaCategoryExtensions(IVanillaCategoryExtensionRegistration registration) {
        // JEI's smithing category fills its slots from the recipe's item-only Ingredients, so the template
        // slot would show an undesigned trim. This extension feeds the actual colored trim and glinted result.
        registration.getSmithingCategory().addExtension(GlintSmithingDisplay.class, new GlintSmithingExtension());
    }

    @Override
    public void registerRecipes(IRecipeRegistration registration) {
        registration.addIngredientInfo(new ItemStack(ModItems.GLINT_WAND.get()), VanillaTypes.ITEM_STACK,
            Component.translatable("jei.customglint.info.glint_wand"));
        registration.addIngredientInfo(new ItemStack(ModItems.GLINT_TABLE_ITEM.get()), VanillaTypes.ITEM_STACK,
            Component.translatable("jei.customglint.info.glint_table"));

        List<ItemStack> trimVariants = new ArrayList<>();
        for (String patternName : GlintTrimItem.PATTERNS) {
            ItemStack trimVariant = new ItemStack(ModItems.GLINT_TRIM.get());
            GlintTrimItem.setPattern(trimVariant, CustomGlint.designFromName(patternName));
            trimVariants.add(trimVariant);
        }
        registration.addIngredientInfo(trimVariants, VanillaTypes.ITEM_STACK,
            Component.translatable("jei.customglint.info.glint_trim"));
        registration.addIngredientInfo(ModItems.GLINT_TEAR_SIMULTANEOUS.get().getDefaultInstance(), VanillaTypes.ITEM_STACK,
            Component.translatable("jei.customglint.info.glint_tear_simultaneous"));
        registration.addIngredientInfo(ModItems.GLINT_TEAR_SEQUENTIAL.get().getDefaultInstance(), VanillaTypes.ITEM_STACK,
            Component.translatable("jei.customglint.info.glint_tear_sequential"));
        registration.addIngredientInfo(ModItems.GLINT_LAYER_TEAR.get().getDefaultInstance(), VanillaTypes.ITEM_STACK,
            Component.translatable("jei.customglint.info.glint_layer_tear"));
        registration.addIngredientInfo(ModItems.GLINT_BLACK_TEAR.get().getDefaultInstance(), VanillaTypes.ITEM_STACK,
            Component.translatable("jei.customglint.info.glint_black_tear"));
        registration.addIngredientInfo(ModItems.GLINT_MOB_TEAR.get().getDefaultInstance(), VanillaTypes.ITEM_STACK,
            Component.translatable("jei.customglint.info.glint_mob_tear"));
        registration.addIngredientInfo(ModItems.RAINBOW_DYE.get().getDefaultInstance(), VanillaTypes.ITEM_STACK,
            Component.translatable("jei.customglint.info.rainbow_dye"));
        registration.addIngredientInfo(ModItems.GLINT_BAG.get().getDefaultInstance(), VanillaTypes.ITEM_STACK,
            Component.translatable("jei.customglint.info.glint_bag"));
        registration.addIngredientInfo(new ItemStack(ModItems.TRIM_POWDER.get()), VanillaTypes.ITEM_STACK,
            Component.translatable("jei.customglint.info.trim_powder"));
        registration.addIngredientInfo(new ItemStack(ModItems.GLINT_GUIDE.get()), VanillaTypes.ITEM_STACK,
            Component.translatable("jei.customglint.info.glint_guide"));

        IVanillaRecipeFactory factory = registration.getVanillaRecipeFactory();
        List<RecipeHolder<CraftingRecipe>> crafting = new ArrayList<>();
        List<RecipeHolder<SmithingRecipe>> smithing = new ArrayList<>();

        // One pair (simultaneous and sequential) per design.
        Identifier[] tearDesigns = { CustomGlint.WAVE, CustomGlint.STRIPES, CustomGlint.SPARKLE, CustomGlint.VANILLA, CustomGlint.CRYSTAL, CustomGlint.SWIRL };
        int[][] tearColors = {
            {0xFFFF0000, 0xFF0000FF},
            {0xFF00FF00, 0xFFFFFF00},
            {0xFF8800CC, 0xFFFF00FF, 0xFFFF80A0},
            {0xFFFF0000, 0xFFFF8000, 0xFFFFFF00, 0xFF00FF00},
            {0xFF00FFFF, 0xFF00AAFF, 0xFF0000FF, 0xFF8800CC, 0xFFFF80A0},
            {0xFFFF0000, 0xFFFF8000, 0xFFFFFF00, 0xFF00FF00, 0xFF00FFFF, 0xFF0000FF, 0xFF8800CC, 0xFFFF80A0},
        };
        for (int i = 0; i < tearDesigns.length; i++) {
            addTear(crafting, factory, "jei_tear_sim_" + i, true,  tearDesigns[i], tearColors[i]);
            addTear(crafting, factory, "jei_tear_seq_" + i, false, tearDesigns[i], tearColors[i]);
        }

        addDye(crafting, factory, "jei_dye_0", CustomGlint.WAVE,    Items.RED_DYE,    GlintTrimItem.DYE_COLORS[14]);
        addDye(crafting, factory, "jei_dye_1", CustomGlint.STRIPES, Items.BLUE_DYE,   GlintTrimItem.DYE_COLORS[11]);
        addDye(crafting, factory, "jei_dye_2", CustomGlint.SPARKLE, Items.CYAN_DYE,   GlintTrimItem.DYE_COLORS[9]);
        addDye(crafting, factory, "jei_dye_3", CustomGlint.VANILLA, Items.YELLOW_DYE, GlintTrimItem.DYE_COLORS[4]);
        addDye(crafting, factory, "jei_dye_4", CustomGlint.CRYSTAL, Items.PURPLE_DYE, GlintTrimItem.DYE_COLORS[10]);
        addDye(crafting, factory, "jei_dye_5", CustomGlint.SWIRL,   Items.LIME_DYE,   GlintTrimItem.DYE_COLORS[5]);

        for (int n = 2; n <= 8; n++) {
            addMerge(crafting, factory, "jei_merge_" + (n - 2), CustomGlint.WAVE, Arrays.copyOf(MERGE_PALETTE, n));
        }

        addDuplicate(crafting, factory, "jei_duplicate_0", trim(CustomGlint.WAVE, new int[]{0xFFFF0000}));
        addDuplicate(crafting, factory, "jei_duplicate_1", trim(CustomGlint.WAVE, new int[0]));

        addLayer(crafting, factory, "jei_layer_0", CustomGlint.WAVE,    0xFFFF0000, CustomGlint.SPARKLE, 0xFF0000FF);
        addLayer(crafting, factory, "jei_layer_1", CustomGlint.VANILLA, 0xFFFF8000, CustomGlint.CRYSTAL, 0xFF00FFFF);
        addLayer(crafting, factory, "jei_layer_2", CustomGlint.STRIPES, 0xFF00FF00, CustomGlint.SWIRL,   0xFF8800CC);

        addBlackTear(crafting, factory, "jei_black_0", Items.DIAMOND_SWORD,      CustomGlint.WAVE,    0xFFFF0000);
        addBlackTear(crafting, factory, "jei_black_1", Items.GOLDEN_CHESTPLATE,  CustomGlint.SPARKLE, 0xFF00AAFF);
        addBlackTear(crafting, factory, "jei_black_2", Items.BOW,                CustomGlint.STRIPES, 0xFFFFFF00);
        addBlackTear(crafting, factory, "jei_black_3", Items.BOOK,               CustomGlint.VANILLA, 0xFF8800CC);
        addMobTear(crafting, factory, "jei_mob_tear_0", trim(CustomGlint.WAVE, new int[]{0xFFFF0000, 0xFF0000FF}));
        addMobTear(crafting, factory, "jei_mob_tear_1", CustomGlint.glinted(Items.DIAMOND_SWORD, CustomGlint.STARS, new int[]{0xFFFFAA00}));

        for (int n = 1; n <= 8; n++) {
            addAmount(crafting, factory, "jei_speed_" + n, CustomGlint.WAVE, 0xFFFF4400, Items.REDSTONE, n, true);
        }

        for (int n = 1; n <= 8; n++) {
            addAmount(crafting, factory, "jei_scale_" + n, CustomGlint.SPARKLE, 0xFF00AAFF, Items.SLIME_BALL, n, false);
        }

        for (int n = 1; n <= 8; n++) {
            addAlpha(crafting, factory, "jei_alpha_" + n, CustomGlint.CRYSTAL, 0xFF00FFFF, n);
        }

        addGlow(crafting, factory, "jei_glow_0", CustomGlint.WAVE,    0xFFFF0000);
        addGlow(crafting, factory, "jei_glow_1", CustomGlint.SPARKLE, 0xFF00AAFF);
        addGlow(crafting, factory, "jei_glow_2", CustomGlint.AURORA,  0xFFFFDD00);

        addGlowDyeCycling(crafting, "jei_glow_dye");

        for (int n = 2; n <= 8; n++) {
            addGlowMerge(crafting, factory, "jei_glow_merge_" + (n - 2), Arrays.copyOf(MERGE_PALETTE, n));
        }

        // The output is rolled at craft time, so a blank sample trim stands in for it. The item's info page says
        // it is random.
        addPowderCraft(crafting, factory, "jei_trim_powder");

        // A new Glint Guide: any Glint or Glow Trim with a Book. The recipe is special, so this example is how JEI
        // lists it.
        craftShapeless(crafting, factory, "jei_glint_guide", new ItemStack(ModItems.GLINT_GUIDE.get()),
                trim(CustomGlint.WAVE, new int[0]), new ItemStack(Items.BOOK));

        registration.addRecipes(RecipeTypes.CRAFTING, crafting);

        addSmithing(smithing, "jei_smithing_0", CustomGlint.WAVE,    new int[]{0xFFFF0000},                                                 Items.DIAMOND_SWORD,      true);
        addSmithing(smithing, "jei_smithing_1", CustomGlint.CRYSTAL, new int[]{0xFF00FFFF, 0xFF00AAFF},                                     Items.DIAMOND_CHESTPLATE, true);
        addSmithing(smithing, "jei_smithing_2", CustomGlint.AURORA,  new int[]{0xFFFF6600, 0xFFFFDD00},                                     Items.BOW,                true);
        addSmithing(smithing, "jei_smithing_3", CustomGlint.SWIRL,   new int[]{0xFFFF0000, 0xFFFFFF00, 0xFF00FF00, 0xFF00FFFF, 0xFF0000FF}, Items.ELYTRA,             false);
        addSmithing(smithing, "jei_smithing_4", CustomGlint.VANILLA, new int[]{0xFFFFAA00},                                                 Items.ENCHANTED_BOOK,     true);

        addGlowSmithing(smithing, "jei_glow_smithing_0", new int[]{0xFFFF0000},             Items.DIAMOND_SWORD);
        addGlowSmithing(smithing, "jei_glow_smithing_1", new int[]{0xFF00AAFF, 0xFF00FFFF}, Items.DIAMOND_CHESTPLATE);
        addGlowSmithing(smithing, "jei_glow_smithing_2", new int[]{0xFFFFDD00},             Items.ELYTRA);

        registration.addRecipes(RecipeTypes.SMITHING, smithing);
    }

    private void addTear(List<RecipeHolder<CraftingRecipe>> out, IVanillaRecipeFactory f, String id,
                         boolean simultaneous, Identifier design, int[] colors) {
        // The input trim is in the other mode, the output in the tear's.
        ItemStack tear = (simultaneous ? ModItems.GLINT_TEAR_SIMULTANEOUS : ModItems.GLINT_TEAR_SEQUENTIAL).get().getDefaultInstance();
        craftShapeless(out, f, id, trimMode(design, colors, simultaneous), tear, trimMode(design, colors, !simultaneous));
    }

    private void addDye(List<RecipeHolder<CraftingRecipe>> out, IVanillaRecipeFactory f, String id,
                        Identifier design, Item dye, int color) {
        craftShapeless(out, f, id, trim(design, new int[]{color}), trim(design, new int[0]), new ItemStack(dye));
    }

    private void addMerge(List<RecipeHolder<CraftingRecipe>> out, IVanillaRecipeFactory f, String id,
                          Identifier design, int[] colors) {
        ItemStack[] inputs = new ItemStack[colors.length];
        for (int i = 0; i < colors.length; i++) inputs[i] = trim(design, new int[]{colors[i]});
        craftShapeless(out, f, id, trim(design, colors), inputs);
    }

    // As GlintTrimDuplicateRecipe and GlintTrimBlankDuplicateRecipe lay it out: the trim in the center, glowstone
    // dust below it, diamonds elsewhere.
    private void addDuplicate(List<RecipeHolder<CraftingRecipe>> out, IVanillaRecipeFactory f, String id, ItemStack trim) {
        ItemStack result = trim.copy();
        result.setCount(2);
        ItemStack d = new ItemStack(Items.DIAMOND);
        ItemStack g = new ItemStack(Items.GLOWSTONE_DUST);
        craft(out, f, id, result, d, d, d, d, trim, d, d, g, d);
    }

    private void addLayer(List<RecipeHolder<CraftingRecipe>> out, IVanillaRecipeFactory f, String id,
                          Identifier d1, int c1, Identifier d2, int c2) {
        // Mirrors GlintLayerTearRecipe.assemble: copy the first trim (keeping its config/colors/tooltip) and
        // overwrite its glint Data with both trims' layers combined. Building a bare trim instead leaves an
        // empty TrimConfig, which renders static and tooltips as "no color or data".
        ItemStack trim1 = trim(d1, new int[]{c1});
        ItemStack trim2 = trim(d2, new int[]{c2});
        ItemStack result = GlintLayerTearRecipe.combine(trim1, trim2);
        craftShapeless(out, f, id, result, ModItems.GLINT_LAYER_TEAR.get().getDefaultInstance(), trim1, trim2);
    }

    private void addBlackTear(List<RecipeHolder<CraftingRecipe>> out, IVanillaRecipeFactory f, String id,
                              Item base, Identifier design, int color) {
        ItemStack glinted = CustomGlint.glinted(base, design, new int[]{color});
        craftShapeless(out, f, id, new ItemStack(base), ModItems.GLINT_BLACK_TEAR.get().getDefaultInstance(), glinted);
    }

    private void addMobTear(List<RecipeHolder<CraftingRecipe>> out, IVanillaRecipeFactory f, String id, ItemStack source) {
        craftShapeless(out, f, id, GlintMobTearRecipe.loaded(source), ModItems.GLINT_MOB_TEAR.get().getDefaultInstance(), source);
    }

    private void addAmount(List<RecipeHolder<CraftingRecipe>> out, IVanillaRecipeFactory f, String id,
                           Identifier design, int color, Item reagent, int count, boolean speed) {
        ItemStack result = trim(design, new int[]{color});
        if (speed) GlintTrimItem.setSpeed(result, CustomGlint.stepsAbove(count));
        else GlintTrimItem.setScale(result, CustomGlint.stepsAbove(count));
        ItemStack[] inputs = new ItemStack[count + 1];
        inputs[0] = trim(design, new int[]{color});
        for (int i = 0; i < count; i++) inputs[i + 1] = new ItemStack(reagent);
        craftShapeless(out, f, id, result, inputs);
    }

    private void addGlow(List<RecipeHolder<CraftingRecipe>> out, IVanillaRecipeFactory f, String id,
                         Identifier design, int color) {
        // Mirrors GlintGlowTrimRecipe: a colored trim in the center surrounded by 8 Glowstone Dust (shaped).
        ItemStack result = trim(design, new int[]{color});
        GlintTrimItem.setGlowing(result, true);
        CustomGlint.setGlowing(result, true);
        ItemStack t = trim(design, new int[]{color});
        ItemStack g = new ItemStack(Items.GLOWSTONE_DUST);
        craft(out, f, id, result, g, g, g, g, t, g, g, g, g);
    }

    private void addAlpha(List<RecipeHolder<CraftingRecipe>> out, IVanillaRecipeFactory f, String id,
                          Identifier design, int color, int count) {
        ItemStack result = new ItemStack(ModItems.GLINT_TRIM.get());
        GlintTrimItem.setPattern(result, design);
        int alpha = CustomGlint.opacityAlpha(count);
        GlintTrimItem.setColors(result, new int[]{ (alpha << 24) | (color & 0xFFFFFF) });
        ItemStack[] inputs = new ItemStack[count + 1];
        inputs[0] = trim(design, new int[]{color});
        for (int i = 0; i < count; i++) inputs[i + 1] = new ItemStack(Items.GLASS);
        craftShapeless(out, f, id, result, inputs);
    }

    private void addSmithing(List<RecipeHolder<SmithingRecipe>> out, String id,
                             Identifier design, int[] colors, Item base, boolean simultaneous) {
        ItemStack trim = trim(design, colors);
        ItemStack result = new ItemStack(base);
        CustomGlint.write(result, design, colors, 1.0f, true, 1.0f, simultaneous);
        out.add(new RecipeHolder<SmithingRecipe>(key(id), new GlintSmithingDisplay(trim, ModItems.GLINT_TRIM.get(), base, result)));
    }

    private static ItemStack glowTrim(int[] colors) {
        ItemStack s = new ItemStack(ModItems.GLOW_TRIM.get());
        if (colors.length > 0) GlowTrimItem.setColors(s, colors);
        return s;
    }

    // One entry whose dye slot and result slot are Composites of all 16 dyes and colors in the same order, so JEI
    // cycles them in lockstep: dye N shows the Glow Trim in color N.
    private void addGlowDyeCycling(List<RecipeHolder<CraftingRecipe>> out, String id) {
        Item[] dyes = GlintTableMenu.DYE_ITEMS;
        List<SlotDisplay> dyeDisplays = new ArrayList<>();
        List<SlotDisplay> resultDisplays = new ArrayList<>();
        for (int i = 0; i < dyes.length; i++) {
            dyeDisplays.add(display(new ItemStack(dyes[i])));
            resultDisplays.add(display(glowTrim(new int[]{GlintTrimItem.DYE_COLORS[i]})));
        }
        shapeless(out, id, glowTrim(new int[]{GlintTrimItem.DYE_COLORS[0]}),
                List.of(Ingredient.of(ModItems.GLOW_TRIM.get()), Ingredient.of((ItemLike[]) dyes)),
                List.of(display(glowTrim(new int[0])), new SlotDisplay.Composite(dyeDisplays)),
                new SlotDisplay.Composite(resultDisplays));
    }

    private void addGlowMerge(List<RecipeHolder<CraftingRecipe>> out, IVanillaRecipeFactory f, String id,
                              int[] colors) {
        ItemStack[] inputs = new ItemStack[colors.length];
        for (int i = 0; i < colors.length; i++) inputs[i] = glowTrim(new int[]{colors[i]});
        craftShapeless(out, f, id, glowTrim(colors), inputs);
    }

    private void addPowderCraft(List<RecipeHolder<CraftingRecipe>> out, IVanillaRecipeFactory f, String id) {
        ItemStack powder = new ItemStack(ModItems.TRIM_POWDER.get());
        ItemStack glow = new ItemStack(Items.GLOWSTONE_DUST);
        craftShapeless(out, f, id, trim(CustomGlint.WAVE, new int[0]), powder, powder, powder, powder, glow, glow);
    }

    private void addGlowSmithing(List<RecipeHolder<SmithingRecipe>> out, String id, int[] colors, Item base) {
        ItemStack template = glowTrim(colors);
        ItemStack result = new ItemStack(base);
        CustomGlint.setGlowColors(result, colors);
        CustomGlint.setGlowing(result, true);
        out.add(new RecipeHolder<SmithingRecipe>(key(id), new GlintSmithingDisplay(template, ModItems.GLOW_TRIM.get(), base, result)));
    }

    /**
     * Smithing display carrying the colored trim and glinted result for the {@link GlintSmithingExtension}
     * to render. It is a real {@link SmithingTransformRecipe} so JEI routes it through the smithing category;
     * the extension overrides the slots, since the category otherwise fills them from item-only Ingredients.
     */
    private static final class GlintSmithingDisplay extends SmithingTransformRecipe {
        private final ItemStack trimStack;
        private final Item baseItem;
        private final ItemStack resultStack;

        GlintSmithingDisplay(ItemStack trimStack, Item templateItem, Item baseItem, ItemStack resultStack) {
            super(new Recipe.CommonInfo(true),
                Optional.of(Ingredient.of(templateItem)),
                Ingredient.of(baseItem),
                Optional.of(Ingredient.of(Items.GLOWSTONE_DUST)),
                ItemStackTemplate.fromNonEmptyStack(resultStack));
            this.trimStack = trimStack;
            this.baseItem = baseItem;
            this.resultStack = resultStack;
        }
    }

    private static final class GlintSmithingExtension implements ISmithingCategoryExtension<GlintSmithingDisplay> {
        @Override
        public <T extends IIngredientAcceptor<T>> void setTemplate(GlintSmithingDisplay recipe, T acceptor) {
            acceptor.add(recipe.trimStack);
        }

        @Override
        public <T extends IIngredientAcceptor<T>> void setBase(GlintSmithingDisplay recipe, T acceptor) {
            acceptor.add(new ItemStack(recipe.baseItem));
        }

        @Override
        public <T extends IIngredientAcceptor<T>> void setAddition(GlintSmithingDisplay recipe, T acceptor) {
            acceptor.add(new ItemStack(Items.GLOWSTONE_DUST));
        }

        @Override
        public <T extends IIngredientAcceptor<T>> void setOutput(GlintSmithingDisplay recipe, T acceptor) {
            acceptor.add(recipe.resultStack);
        }
    }

    // Pattern before colors, so the preview glint is rewritten with them.
    private static ItemStack trim(Identifier design, int[] colors) {
        ItemStack s = new ItemStack(ModItems.GLINT_TRIM.get());
        GlintTrimItem.setPattern(s, design);
        if (colors.length > 0) GlintTrimItem.setColors(s, colors);
        return s;
    }

    // The trim setters never set simultaneous, so the layers are rewritten with it, as GlintTearApplyRecipe does.
    private static ItemStack trimMode(Identifier design, int[] colors, boolean simultaneous) {
        ItemStack s = trim(design, colors);
        CustomGlint.Data data = CustomGlint.read(s);
        if (data != null) {
            CustomGlint.Layer[] src = data.layers();
            CustomGlint.Layer[] out = new CustomGlint.Layer[src.length];
            for (int i = 0; i < src.length; i++) out[i] = src[i].withSimultaneous(simultaneous);
            CustomGlint.write(s, out);
        }
        return s;
    }

    // Carries the stack's components, so its glint shows in the JEI slot.
    private static SlotDisplay display(ItemStack stack) {
        return new SlotDisplay.ItemStackSlotDisplay(ItemStackTemplate.fromNonEmptyStack(stack));
    }

    private static ResourceKey<Recipe<?>> key(String id) {
        return ResourceKey.create(Registries.RECIPE, CustomGlint.res(id));
    }

    // Shaped, row by row in a 3-wide grid, with a pattern key per input.
    private void craft(List<RecipeHolder<CraftingRecipe>> out, IVanillaRecipeFactory f, String id,
                       ItemStack result, ItemStack... inputs) {
        IJeiShapedRecipeBuilder builder = f.createShapedRecipeBuilder(CraftingBookCategory.MISC, display(result));
        int cols = Math.min(3, inputs.length);
        int rows = (inputs.length + cols - 1) / cols;
        int idx = 0;
        for (int r = 0; r < rows; r++) {
            StringBuilder row = new StringBuilder();
            for (int c = 0; c < cols; c++) {
                if (idx < inputs.length) {
                    char ch = (char) ('A' + idx);
                    builder.define(ch, Ingredient.of(inputs[idx].getItem()), display(inputs[idx]));
                    row.append(ch);
                    idx++;
                } else {
                    row.append(' ');
                }
            }
            builder.pattern(row.toString());
        }
        out.add(new RecipeHolder<CraftingRecipe>(key(id), builder.build()));
    }

    // JEI's factory has no shapeless builder, so f goes unused. It stays in the signature so the example builders
    // call this and craft the same way.
    private void craftShapeless(List<RecipeHolder<CraftingRecipe>> out, IVanillaRecipeFactory f, String id,
                               ItemStack result, ItemStack... inputs) {
        List<Ingredient> ingredients = new ArrayList<>();
        List<SlotDisplay> inputDisplays = new ArrayList<>();
        for (ItemStack in : inputs) {
            ingredients.add(Ingredient.of(in.getItem()));
            inputDisplays.add(display(in));
        }
        shapeless(out, id, result, ingredients, inputDisplays, display(result));
    }

    // JEI's crafting category reads CraftingRecipe.display() and branches on ShapelessCraftingRecipeDisplay, so a
    // ShapelessRecipe whose display() carries the colored SlotDisplays shows as a shapeless craft with its glints.
    private static void shapeless(List<RecipeHolder<CraftingRecipe>> out, String id, ItemStack result,
                                  List<Ingredient> ingredients, List<SlotDisplay> inputDisplays, SlotDisplay resultDisplay) {
        CraftingRecipe recipe = new ShapelessRecipe(
                new Recipe.CommonInfo(true),
                new CraftingRecipe.CraftingBookInfo(CraftingBookCategory.MISC, ""),
                ItemStackTemplate.fromNonEmptyStack(result),
                ingredients) {
            @Override
            public List<RecipeDisplay> display() {
                return List.<RecipeDisplay>of(new ShapelessCraftingRecipeDisplay(
                        inputDisplays, resultDisplay, new SlotDisplay.ItemSlotDisplay(Items.CRAFTING_TABLE)));
            }
        };
        out.add(new RecipeHolder<CraftingRecipe>(key(id), recipe));
    }
}
