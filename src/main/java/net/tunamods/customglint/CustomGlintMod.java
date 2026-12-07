package net.tunamods.customglint;

import com.mojang.serialization.Codec;
import net.minecraft.resources.FileToIdConverter;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.server.packs.resources.SimpleJsonResourceReloadListener;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.TriState;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.event.lifecycle.FMLCommonSetupEvent;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.AddServerReloadListenersEvent;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.living.LivingDropsEvent;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.event.entity.player.ItemEntityPickupEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.server.ServerLifecycleHooks;
import net.tunamods.customglint.common.CustomGlint;
import net.tunamods.customglint.common.client.CustomGlintRenderer;
import net.tunamods.customglint.module.ModConfigPaths;
import net.tunamods.customglint.module.advancement.EightByEightTrimTrigger;
import net.tunamods.customglint.module.advancement.ModTriggers;
import net.tunamods.customglint.module.block.ModBlockEntities;
import net.tunamods.customglint.module.block.ModBlocks;
import net.tunamods.customglint.module.blueprint.FoundTreasures;
import net.tunamods.customglint.module.menu.GlintTableMenu;
import net.neoforged.neoforge.event.tick.PlayerTickEvent;
import net.tunamods.customglint.module.client.GlintTableClientInit;
import net.tunamods.customglint.module.client.GlintTableModelClient;
import net.tunamods.customglint.module.client.TrimItemColors;
import net.tunamods.customglint.module.command.GlintCommand;
import net.tunamods.customglint.module.guide.GlintGuide;
import net.tunamods.customglint.module.guide.client.GlintGuideClient;
import net.tunamods.customglint.module.item.GlintBagItem;
import net.tunamods.customglint.module.item.GlintTrimItem;
import net.tunamods.customglint.module.item.ModComponents;
import net.tunamods.customglint.module.item.ModCreativeTabs;
import net.tunamods.customglint.module.item.ModItemGlints;
import net.tunamods.customglint.module.item.ModItems;
import net.tunamods.customglint.module.loot.ModLootModifiers;
import net.tunamods.customglint.module.menu.ModAttachments;
import net.tunamods.customglint.module.menu.ModMenuTypes;
import net.tunamods.customglint.module.network.GlintDesignSyncPacket;
import net.tunamods.customglint.module.network.ModNetworking;
import net.tunamods.customglint.module.recipe.ModRecipes;
import net.tunamods.customglint.module.rule.GlintRules;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Entrypoint for the standalone mod: the content layer (items, blocks, menus, recipes, loot, commands,
 * networking) that sits on top of the api jar. The api jar's own {@code @Mod} class
 * ({@code CustomGlintApiMod}) registers the glint component and the rendering pipeline; nothing here is
 * required for an embedder that bundles only the api.
 */
@Mod(CustomGlintMod.MOD_ID)
public class CustomGlintMod {
    public static final String MOD_ID = "customglint";

    private final List<String> dataPackDesigns = new ArrayList<>();

    public CustomGlintMod(IEventBus modEventBus) {
        modEventBus.addListener(this::commonSetup);

        ModBlocks.register(modEventBus);
        ModItems.register(modEventBus);
        ModBlockEntities.register(modEventBus);
        ModMenuTypes.register(modEventBus);
        ModAttachments.register(modEventBus);
        ModCreativeTabs.register(modEventBus);
        ModLootModifiers.register(modEventBus);
        ModRecipes.register(modEventBus);
        ModComponents.register(modEventBus);
        ModNetworking.register(modEventBus);
        ModTriggers.register(modEventBus);

        // The client classes are referenced only inside the dist guard, so they never load on a server.
        if (FMLEnvironment.getDist() == Dist.CLIENT) {
            TrimItemColors.register(modEventBus);
            GlintTableClientInit.register(modEventBus);
            GlintTableModelClient.register(modEventBus);
            GlintGuideClient.register(modEventBus);
            // Feed the renderer's shared GUI glint atlas the full, data-pack-inclusive design list (the api
            // jar can't see the module's design registry). A snapshot copy avoids a torn read while the
            // data-pack reload mutates PATTERNS on another thread; the renderer re-stitches on invalidation.
            CustomGlintRenderer.setGuiAtlasDesignSource(() -> {
                List<Identifier> ids = new ArrayList<>();
                for (String name : new ArrayList<>(GlintTrimItem.PATTERNS)) ids.add(CustomGlint.designFromName(name));
                return ids;
            });
        }

        NeoForge.EVENT_BUS.addListener(this::registerCommands);
        NeoForge.EVENT_BUS.addListener(this::onAddReloadListeners);
        NeoForge.EVENT_BUS.addListener(this::onPlayerJoin);
        NeoForge.EVENT_BUS.addListener(this::onItemCrafted);
        NeoForge.EVENT_BUS.addListener(this::onItemPickup);
        NeoForge.EVENT_BUS.addListener(this::onServerStarting);
        NeoForge.EVENT_BUS.addListener(this::onLivingDrops);
        NeoForge.EVENT_BUS.addListener(this::onPlayerTick);
    }

    // Before anyone joins or any loot rolls.
    private void onServerStarting(ServerStartingEvent event) {
        GlintRules.load();
    }

    // After the mob's loot table, so a LOOT rule on that table has already had its turn and is not overwritten.
    private void onLivingDrops(LivingDropsEvent event) {
        GlintRules.applyDrops(event.getEntity().getType(), event.getDrops());
    }

    private void commonSetup(FMLCommonSetupEvent event) {
        event.enqueueWork(() -> {
            // Before anything reads the config folder (blueprint scans).
            ModConfigPaths.migrateLegacy();
            ModItemGlints.register();
        });
    }

    private void onItemPickup(ItemEntityPickupEvent.Pre event) {
        Player player = event.getPlayer();
        if (player.level().isClientSide()) return;
        ItemEntity itemEntity = event.getItemEntity();
        ItemStack picked = itemEntity.getItem();
        if (picked.isEmpty() || !GlintBagItem.isAutoCollectable(picked)) return;

        int before = picked.getCount();
        ItemStack remaining = picked;
        Inventory inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize() && !remaining.isEmpty(); i++) {
            ItemStack bag = inv.getItem(i);
            if (!(bag.getItem() instanceof GlintBagItem)) continue;
            if (!GlintBagItem.isAutoCollect(bag)) continue;
            IItemHandler handler = GlintBagItem.createHandler(bag);
            remaining = ItemHandlerHelper.insertItemStacked(handler, remaining, false);
        }

        int inserted = before - remaining.getCount();
        if (inserted <= 0) return;

        // Volume and pitch as vanilla's own item pickup.
        player.take(itemEntity, inserted);
        player.level().playSound(null, player.getX(), player.getY(), player.getZ(),
                SoundEvents.ITEM_PICKUP, SoundSource.PLAYERS, 0.2f,
                ((player.getRandom().nextFloat() - player.getRandom().nextFloat()) * 0.7f + 1.0f) * 2.0f);
        if (remaining.isEmpty()) {
            itemEntity.discard();
        } else {
            itemEntity.setItem(remaining); // vanilla picks up whatever the bags couldn't hold, next tick
        }
        event.setCanPickup(TriState.FALSE);
    }

    private void onItemCrafted(PlayerEvent.ItemCraftedEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer sp)) return;
        if (event.getCrafting().getItem() instanceof GlintBagItem) {
            GlintBagItem.applyGoldenGlint(event.getCrafting());
            return;
        }
        if (!(event.getCrafting().getItem() instanceof GlintTrimItem)) return;
        ModTriggers.triggerTrimMilestones(sp, GlintTrimItem.getColors(event.getCrafting()).length,
                CustomGlint.read(event.getCrafting()));
    }

    private void onAddReloadListeners(AddServerReloadListenersEvent event) {
        event.addListener(CustomGlint.res("designs"),
                new SimpleJsonResourceReloadListener<List<String>>(Codec.STRING.listOf(), FileToIdConverter.json("customglint/designs")) {
            @Override
            protected void apply(Map<Identifier, List<String>> object, ResourceManager manager, ProfilerFiller profiler) {
                GlintTrimItem.PATTERNS.removeAll(dataPackDesigns);
                dataPackDesigns.clear();
                for (List<String> names : object.values()) {
                    for (String name : names) {
                        if (!GlintTrimItem.PATTERNS.contains(name)) {
                            GlintTrimItem.PATTERNS.add(name);
                            dataPackDesigns.add(name);
                        }
                    }
                }
                if (ServerLifecycleHooks.getCurrentServer() != null) {
                    GlintDesignSyncPacket packet = new GlintDesignSyncPacket(new ArrayList<>(dataPackDesigns));
                    PacketDistributor.sendToAllPlayers(packet);
                }
            }
        });
    }

    private void registerCommands(RegisterCommandsEvent event) {
        GlintCommand.register(event.getDispatcher());
    }

    private void onPlayerJoin(PlayerEvent.PlayerLoggedInEvent event) {
        if (!(event.getEntity() instanceof ServerPlayer player)) return;
        if (!dataPackDesigns.isEmpty()) {
            PacketDistributor.sendToPlayer(player, new GlintDesignSyncPacket(new ArrayList<>(dataPackDesigns)));
        }
        GlintRules.syncTo(player); // item rules render client-side, so every client needs the current set
        GlintGuide.giveOnFirstJoin(player);
        // The guide's treasure log and design grid can be read before any table is opened.
        FoundTreasures.syncTo(player);
        GlintTableMenu.syncStoredTo(player);
    }

    private void onPlayerTick(PlayerTickEvent.Post event) {
        if (event.getEntity() instanceof ServerPlayer player) FoundTreasures.scan(player);
    }
}
