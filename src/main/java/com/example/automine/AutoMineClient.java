package com.example.automine;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public class AutoMineClient implements ClientModInitializer {
    private static final int OFFHAND_SLOT = 45;
    private static final int HUNGER_THRESHOLD = 14;
    private static final ItemStack OBSIDIAN_ICON = new ItemStack(Items.OBSIDIAN);

    private enum Stage {
        IDLE("Bezczynny"),
        SEALING_LAVA("Murowanie lawy przy portalu"),
        MINING_PORTAL("Kopanie portalu"),
        COLLECTING_OBSIDIAN("Zbieranie obsydianu"),
        GOING_HOME("Wracanie /home"),
        DEPOSITING_CHEST("Wkładanie obsydianu do skrzyni (64)");

        final String label;
        Stage(String label) { this.label = label; }
    }

    private static KeyBinding toggleKey;
    private static KeyBinding guiKey;

    private static boolean enabled = false;
    private static boolean autoEat = true;
    private static boolean sealLavaNearPortal = true;
    private static boolean autoDepositAt64 = true;
    private static String homeCommand = "/home";
    private static int depositThreshold = 64;
    private static int stageTimeoutTicks = 140;

    private static Stage stage = Stage.IDLE;
    private static int round = 1;
    private static int collectedObsidian = 0;
    private static long startTimeMs = 0L;
    private static int stageTicks = 0;
    private static int actionCooldown = 0;
    private static int swapCooldown = 0;
    private static boolean eating = false;
    private static int previousSlot = -1;
    private static boolean homeSentInNether = false;
    private static BlockPos pendingScaffoldPos = null;
    private static BlockPos targetChestPos = null;

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.automine.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_G, KeyBinding.Category.MISC
        ));
        guiKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.automine.gui", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_RIGHT_SHIFT, KeyBinding.Category.MISC
        ));

        HudRenderCallback.EVENT.register((ctx, tickCounter) -> renderHud(ctx));
        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
    }

    private static void setEnabled(MinecraftClient client, boolean state) {
        enabled = state;
        if (enabled) {
            if (startTimeMs == 0L) startTimeMs = System.currentTimeMillis();
            stage = Stage.SEALING_LAVA;
            stageTicks = 0;
            homeSentInNether = false;
        } else {
            stopMovement(client);
            stopEating(client);
            stage = Stage.IDLE;
            stageTicks = 0;
            pendingScaffoldPos = null;
            targetChestPos = null;
        }
    }

    private static void keepSteakInOffhand(MinecraftClient client) {
        if (swapCooldown > 0 || client.interactionManager == null || client.player == null || client.currentScreen != null) return;
        ItemStack offhand = client.player.getOffHandStack();
        if (offhand.isOf(Items.COOKED_BEEF) && offhand.getCount() >= offhand.getMaxCount()) return;

        int sourceSlot = findInventorySteakSlot(client.player);
        if (sourceSlot == -1 || sourceSlot == OFFHAND_SLOT) return;

        int syncId = client.player.playerScreenHandler.syncId;
        client.interactionManager.clickSlot(syncId, sourceSlot, 0, SlotActionType.PICKUP, client.player);
        client.interactionManager.clickSlot(syncId, OFFHAND_SLOT, 0, SlotActionType.PICKUP, client.player);

        if (!client.player.currentScreenHandler.getCursorStack().isEmpty()) {
            client.interactionManager.clickSlot(syncId, sourceSlot, 0, SlotActionType.PICKUP, client.player);
        }
        swapCooldown = 6;
    }

    private static void tickAutoEat(MinecraftClient client) {
        if (!enabled || !autoEat || client.player == null || client.world == null) {
            stopEating(client);
            return;
        }
        if (swapCooldown > 0) swapCooldown--;
        keepSteakInOffhand(client);

        int foodLevel = client.player.getHungerManager().getFoodLevel();
        if (!eating) {
            if (foodLevel > HUNGER_THRESHOLD) return;
            if (!client.player.getOffHandStack().isOf(Items.COOKED_BEEF)) {
                int slot = findHotbarSteak(client.player.getInventory());
                if (slot == -1) return;
                previousSlot = client.player.getInventory().getSelectedSlot();
                client.player.getInventory().setSelectedSlot(slot);
            }
            eating = true;
        }

        boolean hasSteak = client.player.getOffHandStack().isOf(Items.COOKED_BEEF)
                || client.player.getMainHandStack().isOf(Items.COOKED_BEEF);
        if (!hasSteak || client.player.getHungerManager().getFoodLevel() >= 20) {
            stopEating(client);
            return;
        }
        client.options.useKey.setPressed(true);
    }

    private static void stopEating(MinecraftClient client) {
        if (client != null && client.options != null) client.options.useKey.setPressed(false);
        if (eating && client != null && client.player != null && previousSlot >= 0 && previousSlot < 9) {
            client.player.getInventory().setSelectedSlot(previousSlot);
        }
        eating = false;
        previousSlot = -1;
    }

    private static int findInventorySteakSlot(PlayerEntity player) {
        for (int i = 9; i <= 44; i++) {
            if (player.playerScreenHandler.getSlot(i).getStack().isOf(Items.COOKED_BEEF)) return i;
        }
        return -1;
    }

    private static int findHotbarSteak(PlayerInventory inv) {
        for (int i = 0; i < 9; i++) {
            if (inv.getStack(i).isOf(Items.COOKED_BEEF)) return i;
        }
        return -1;
    }

    private static void scaffoldUnderFeet(MinecraftClient client) {
        if (actionCooldown > 0) return;
        BlockPos below = client.player.getBlockPos().down();
        if (pendingScaffoldPos != null) {
            BlockState placed = client.world.getBlockState(pendingScaffoldPos);
            if (!placed.isAir() && !placed.isLiquid()) {
                pendingScaffoldPos = null;
                return;
            }
        }
        int blockSlot = findScaffoldBlockSlot(client);
        if (blockSlot == -1) return;
        client.player.getInventory().setSelectedSlot(blockSlot);
        client.player.jump();
        if (placeBlockAt(client, below)) {
            pendingScaffoldPos = below;
            actionCooldown = 4;
        }
    }

    private static boolean placeBlockAt(MinecraftClient client, BlockPos targetPos) {
        if (client.interactionManager == null || client.player == null || client.world == null) return false;
        if (!client.world.getBlockState(targetPos).isReplaceable()) return false;
        int blockSlot = findScaffoldBlockSlot(client);
        if (blockSlot == -1) return false;
        client.player.getInventory().setSelectedSlot(blockSlot);

        for (Direction dir : Direction.values()) {
            BlockPos neighbor = targetPos.offset(dir);
            BlockState neighborState = client.world.getBlockState(neighbor);
            if (!neighborState.isAir() && !neighborState.isLiquid()) {
                Direction placeFace = dir.getOpposite();
                Vec3d hitVec = Vec3d.ofCenter(neighbor).add(Vec3d.of(placeFace.getVector()).multiply(0.5));
                lookAt(client, hitVec);
                BlockHitResult hit = new BlockHitResult(hitVec, placeFace, neighbor, false);
                ActionResult res = client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND, hit);
                if (res.isAccepted()) {
                    client.player.swingHand(Hand.MAIN_HAND);
                    return true;
                }
            }
        }
        return false;
    }

    private void onTick(MinecraftClient client) {
        while (toggleKey.wasPressed()) {
            setEnabled(client, !enabled);
        }
        while (guiKey.wasPressed() && client.currentScreen == null) {
            client.setScreen(new ObsBotScreen(client.currentScreen));
        }

        if (client.player == null || client.world == null) return;

        tickAutoEat(client);
        if (!enabled) return;

        if (eating) {
            stopMovement(client);
            return;
        }

        if (actionCooldown > 0) actionCooldown--;
        stageTicks++;

        if (stageTicks > stageTimeoutTicks) {
            recoverFromStuck(client);
            return;
        }

        int invObsidian = countObsidianInInventory(client);
        if (autoDepositAt64 && invObsidian >= depositThreshold && stage != Stage.DEPOSITING_CHEST) {
            BlockPos chest = findNearestBlock(client.world, client.player.getBlockPos(), 10, Blocks.CHEST);
            if (chest != null) {
                targetChestPos = chest;
                setStage(Stage.DEPOSITING_CHEST);
                return;
            }
        }

        switch (stage) {
            case SEALING_LAVA -> tickSealLava(client);
            case MINING_PORTAL -> tickMinePortal(client);
            case COLLECTING_OBSIDIAN -> tickCollectObsidian(client);
            case GOING_HOME -> tickGoingHome(client);
            case DEPOSITING_CHEST -> tickDepositChest(client);
            case IDLE -> { }
        }
    }

    private void tickSealLava(MinecraftClient client) {
        if (!sealLavaNearPortal) {
            setStage(Stage.MINING_PORTAL);
            return;
        }
        List<BlockPos> lavaSpots = findLavaNearPortal(client.world, client.player.getBlockPos(), 5);
        if (lavaSpots.isEmpty()) {
            setStage(Stage.MINING_PORTAL);
            return;
        }
        for (BlockPos spot : lavaSpots) {
            if (placeBlockAt(client, spot)) {
                actionCooldown = 3;
                return;
            }
        }
        setStage(Stage.MINING_PORTAL);
    }

    private void tickMinePortal(MinecraftClient client) {
        boolean isNether = client.world.getRegistryKey() == World.NETHER;
        BlockPos portalObsidian = findNearestBlock(client.world, client.player.getBlockPos(), 5, Blocks.OBSIDIAN);

        if (portalObsidian == null) {
            if (isNether && !homeSentInNether) {
                setStage(Stage.GOING_HOME);
                return;
            }
            setStage(Stage.COLLECTING_OBSIDIAN);
            return;
        }

        if (portalObsidian.getY() > client.player.getBlockPos().getY() + 1) {
            scaffoldUnderFeet(client);
        }

        selectBestPickaxe(client);
        lookAt(client, Vec3d.ofCenter(portalObsidian));
        client.options.attackKey.setPressed(true);
    }

    private void tickCollectObsidian(MinecraftClient client) {
        client.options.attackKey.setPressed(false);

        List<ItemEntity> drops = client.world.getEntitiesByClass(
                ItemEntity.class,
                new Box(client.player.getBlockPos()).expand(8.0),
                item -> item.getStack().isOf(Items.OBSIDIAN) && item.isAlive()
        );

        if (drops.isEmpty()) {
            if (client.world.getRegistryKey() == World.NETHER && !homeSentInNether) {
                setStage(Stage.GOING_HOME);
            } else {
                round++;
                setStage(Stage.SEALING_LAVA);
            }
            return;
        }

        drops.sort(Comparator.comparingDouble(e -> e.squaredDistanceTo(client.player)));
        ItemEntity target = drops.get(0);
        lookAt(client, target.getEntityPos().add(0, 0.25, 0));

        double distSq = client.player.squaredDistanceTo(target);
        if (distSq > 1.5) {
            client.options.forwardKey.setPressed(true);
            if (target.getY() - client.player.getY() > 0.75) {
                scaffoldUnderFeet(client);
            }
        } else {
            client.options.forwardKey.setPressed(false);
        }
    }

    private void tickGoingHome(MinecraftClient client) {
        stopMovement(client);
        if (!homeSentInNether && client.player.networkHandler != null) {
            String cmd = homeCommand == null || homeCommand.isBlank() ? "/home" : homeCommand.trim();
            if (!cmd.startsWith("/")) cmd = "/" + cmd;
            client.player.networkHandler.sendChatCommand(cmd.substring(1));
            homeSent
