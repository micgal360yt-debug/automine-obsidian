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
import net.minecraft.registry.RegistryKey;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.lwjgl.glfw.GLFW;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public class AutoMineClient implements ClientModInitializer {
    private static final int OFFHAND_SLOT = 45;
    private static final int HUNGER_THRESHOLD = 14;
    private static final float LOGOUT_HEALTH_THRESHOLD = 4.0f; // 2 serca
    private static final ItemStack OBSIDIAN_ICON = new ItemStack(Items.OBSIDIAN);

    private enum Stage {
        IDLE("Bezczynny"),
        SCANNING_OVERWORLD("Szukam portalu / skrzyni / /home"),
        ENTERING_PORTAL("Wchodzę do portalu"),
        SEALING_LAVA("Muruję lawę"),
        MINING_PORTAL("Kopię portal w Netherze"),
        COLLECTING_OBSIDIAN("Zbieram obsydian"),
        GOING_HOME("Wracam /home"),
        DEPOSITING_CHEST("Odkładam do skrzyni (64)");

        final String label;
        Stage(String label) { this.label = label; }
    }

    private static KeyBinding toggleKey;
    private static KeyBinding guiKey;

    private static boolean enabled = false;
    private static boolean autoEat = true;
    private static boolean sealLavaNearPortal = true;
    private static int lavaSealRadius = 1; // 1 lub 2 bloki
    private static boolean protectObsidianFromLava = true;
    private static boolean smartScaffold = true;
    private static boolean autoCollectDrops = true;
    private static boolean useHomeAfterPortal = true;
    private static boolean autoDepositAt64 = true;
    private static boolean autoLogoutLowHp = true;
    private static boolean hudVisible = true;
    private static String homeCommand = "/home";
    private static int depositThreshold = 64;
    private static int stageTimeoutTicks = 200;

    private static Stage stage = Stage.IDLE;
    private static int round = 1;
    private static int collectedObsidian = 0;
    private static long startTimeMs = 0L;
    private static int stageTicks = 0;
    private static int actionCooldown = 0;
    private static int swapCooldown = 0;
    private static int jumpHoldTicks = 0;
    private static boolean eating = false;
    private static int previousSlot = -1;
    private static boolean homeSentInNether = false;
    private static RegistryKey<World> lastWorldKey = null;
    private static Vec3d lastPlayerPos = null;
    private static BlockPos pendingScaffoldPos = null;
    private static BlockPos targetChestPos = null;
    private static BlockPos targetPortalPos = null;
    private static BlockPos suggestedHomePos = null;

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.automine.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_G, KeyBinding.Category.MISC
        ));
        guiKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.automine.gui", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_RIGHT_SHIFT, KeyBinding.Category.MISC
        ));

        HudRenderCallback.EVENT.register((ctx, tickCounter) -> {
            if (hudVisible) renderHud(ctx);
        });
        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
    }

    private static void setEnabled(MinecraftClient client, boolean state) {
        enabled = state;
        if (enabled) {
            if (startTimeMs == 0L) startTimeMs = System.currentTimeMillis();
            if (client.world != null && client.player != null) {
                lastWorldKey = client.world.getRegistryKey();
                lastPlayerPos = client.player.getEntityPos();
            }
            if (client.world != null && client.world.getRegistryKey() == World.NETHER) {
                stage = sealLavaNearPortal ? Stage.SEALING_LAVA : Stage.MINING_PORTAL;
            } else {
                stage = Stage.SCANNING_OVERWORLD;
            }
            stageTicks = 0;
            homeSentInNether = false;
            jumpHoldTicks = 0;
        } else {
            stopMovement(client);
            stopEating(client);
            stage = Stage.IDLE;
            stageTicks = 0;
            pendingScaffoldPos = null;
            jumpHoldTicks = 0;
        }
    }

    private static void handleWorldOrTeleportChange(MinecraftClient client) {
        if (client.player == null || client.world == null) return;
        RegistryKey<World> currentWorld = client.world.getRegistryKey();
        Vec3d currentPos = client.player.getEntityPos();

        boolean worldChanged = lastWorldKey != null && !lastWorldKey.equals(currentWorld);
        boolean teleported = lastPlayerPos != null && lastPlayerPos.squaredDistanceTo(currentPos) > 12.0;

        lastWorldKey = currentWorld;
        lastPlayerPos = currentPos;

        if ((worldChanged || teleported) && enabled) {
            stopMovement(client);
            pendingScaffoldPos = null;
            stageTicks = 0;
            actionCooldown = 2;
            client.player.setVelocity(0.0, client.player.getVelocity().y, 0.0);

            if (currentWorld == World.NETHER) {
                stage = sealLavaNearPortal ? Stage.SEALING_LAVA : Stage.MINING_PORTAL;
            } else {
                homeSentInNether = false;
                stage = Stage.SCANNING_OVERWORLD;
            }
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
            if (eating) stopEating(client);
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
        if (eating && client != null && client.options != null) {
            client.options.useKey.setPressed(false);
        }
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

    private static void updateJumpHold(MinecraftClient client) {
        if (client == null || client.options == null) return;
        if (jumpHoldTicks > 0) {
            client.options.jumpKey.setPressed(true);
            jumpHoldTicks--;
        } else {
            client.options.jumpKey.setPressed(false);
        }
    }

    private static void triggerJump(MinecraftClient client) {
        if (client == null || client.player == null || client.options == null) return;
        if (client.player.isOnGround() || client.player.isTouchingWater() || client.player.isInLava()) {
            jumpHoldTicks = 3;
            client.options.jumpKey.setPressed(true);
            client.player.jump();
        }
    }

    private static void scaffoldUnderFeet(MinecraftClient client) {
        if (!smartScaffold || actionCooldown > 0 || client.player == null || client.world == null) return;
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

        triggerJump(client);
        if (placeBlockAt(client, below)) {
            pendingScaffoldPos = below;
            actionCooldown = 1;
        }
    }

    private static boolean placeBlockAt(MinecraftClient client, BlockPos targetPos) {
        if (client.interactionManager == null || client.player == null || client.world == null) return false;
        BlockState currentState = client.world.getBlockState(targetPos);
        if (!currentState.isReplaceable() && !currentState.isLiquid()) return false;

        int blockSlot = findScaffoldBlockSlot(client);
        if (blockSlot == -1) return false;
        client.player.getInventory().setSelectedSlot(blockSlot);

        Direction[] order = {Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.UP};
        for (Direction dir : order) {
            BlockPos neighbor = targetPos.offset(dir);
            BlockState neighborState = client.world.getBlockState(neighbor);
            if (!neighborState.isAir() && !neighborState.isLiquid() && !neighborState.isReplaceable()) {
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

        updateJumpHold(client);
        handleWorldOrTeleportChange(client);

        if (autoLogoutLowHp && client.player.getHealth() <= LOGOUT_HEALTH_THRESHOLD) {
            if (client.player.networkHandler != null && client.player.networkHandler.getConnection() != null) {
                stopMovement(client);
                enabled = false;
                client.player.networkHandler.getConnection().disconnect(
                        Text.literal("ObsBot: Auto-wylogowanie (<= 2 serca)")
                );
                return;
            }
        }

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
            BlockPos chest = findNearestBlock(client.world, client.player.getBlockPos(), 16, Blocks.CHEST);
            if (chest != null) {
                targetChestPos = chest;
                setStage(Stage.DEPOSITING_CHEST);
                return;
            }
        }

        boolean isNether = client.world.getRegistryKey() == World.NETHER;
        if (isNether && (stage == Stage.SCANNING_OVERWORLD || stage == Stage.ENTERING_PORTAL)) {
            setStage(sealLavaNearPortal ? Stage.SEALING_LAVA : Stage.MINING_PORTAL);
        }

        switch (stage) {
            case SCANNING_OVERWORLD -> tickScanOverworld(client);
            case ENTERING_PORTAL -> tickEnterPortal(client);
            case SEALING_LAVA -> tickSealLava(client);
            case MINING_PORTAL -> tickMinePortal(client);
            case COLLECTING_OBSIDIAN -> tickCollectObsidian(client);
            case GOING_HOME -> tickGoingHome(client);
            case DEPOSITING_CHEST -> tickDepositChest(client);
            case IDLE -> { }
        }
    }

    private void tickScanOverworld(MinecraftClient client) {
        stopMovement(client);
        BlockPos playerPos = client.player.getBlockPos();

        targetPortalPos = findNearestBlock(client.world, playerPos, 18, Blocks.NETHER_PORTAL);
        targetChestPos = findNearestBlock(client.world, playerPos, 18, Blocks.CHEST);

        if (targetChestPos != null) {
            suggestedHomePos = targetChestPos.add(0, 0, 1);
        } else if (targetPortalPos != null) {
            suggestedHomePos = targetPortalPos.add(2, 0, 0);
        } else {
            suggestedHomePos = playerPos;
        }

        if (targetPortalPos != null) {
            lookAt(client, Vec3d.ofCenter(targetPortalPos));
            setStage(Stage.ENTERING_PORTAL);
        }
    }

    private void tickEnterPortal(MinecraftClient client) {
        if (targetPortalPos == null || !client.world.getBlockState(targetPortalPos).isOf(Blocks.NETHER_PORTAL)) {
            targetPortalPos = findNearestBlock(client.world, client.player.getBlockPos(), 18, Blocks.NETHER_PORTAL);
            if (targetPortalPos == null) {
                stopMovement(client);
                setStage(Stage.SCANNING_OVERWORLD);
                return;
            }
        }
        Vec3d portalCenter = Vec3d.ofCenter(targetPortalPos);
        lookAt(client, portalCenter);
        double distSq = client.player.squaredDistanceTo(portalCenter);
        if (distSq > 1.0) {
            client.options.forwardKey.setPressed(true);
            if (targetPortalPos.getY() > client.player.getBlockPos().getY()) {
                scaffoldUnderFeet(client);
            }
        } else {
            client.options.forwardKey.setPressed(false);
        }
    }

    private void tickSealLava(MinecraftClient client) {
        if (!sealLavaNearPortal) {
            setStage(Stage.MINING_PORTAL);
            return;
        }
        List<BlockPos> lavaSpots = findLavaWithinRadius(client.world, client.player.getBlockPos(), lavaSealRadius);
        if (lavaSpots.isEmpty()) {
            setStage(Stage.MINING_PORTAL);
            return;
        }
        for (BlockPos spot : lavaSpots) {
            lookAt(client, Vec3d.ofCenter(spot));
            if (placeBlockAt(client, spot)) {
                actionCooldown = 1;
                return;
            }
        }
        setStage(Stage.MINING_PORTAL);
    }

    private void tickMinePortal(MinecraftClient client) {
        boolean isNether = client.world.getRegistryKey() == World.NETHER;
        if (!isNether) {
            client.options.attackKey.setPressed(false);
            setStage(Stage.SCANNING_OVERWORLD);
            return;
        }

        if (sealLavaNearPortal) {
            List<BlockPos> nearbyLava = findLavaWithinRadius(client.world, client.player.getBlockPos(), lavaSealRadius);
            if (!nearbyLava.isEmpty()) {
                client.options.attackKey.setPressed(false);
                for (BlockPos spot : nearbyLava) {
                    lookAt(client, Vec3d.ofCenter(spot));
                    if (placeBlockAt(client, spot)) {
                        actionCooldown = 1;
                        return;
                    }
                }
            }
        }

        BlockPos portalObsidian = findPortalObsidianTarget(client.world, client.player.getBlockPos(), 6, protectObsidianFromLava);
        if (portalObsidian == null) {
            client.options.attackKey.setPressed(false);
            setStage(autoCollectDrops ? Stage.COLLECTING_OBSIDIAN : (useHomeAfterPortal ? Stage.GOING_HOME : Stage.SCANNING_OVERWORLD));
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

        if (!autoCollectDrops) {
            finishNetherCycle(client);
            return;
        }

        List<ItemEntity> drops = client.world.getEntitiesByClass(
                ItemEntity.class,
                new Box(client.player.getBlockPos()).expand(9.0),
                item -> item.getStack().isOf(Items.OBSIDIAN)
                        && item.isAlive()
                        && (!protectObsidianFromLava || !isItemNearLava(client.world, item.getBlockPos()))
        );

        if (drops.isEmpty()) {
            finishNetherCycle(client);
            return;
        }

        drops.sort(Comparator.comparingDouble(e -> e.squaredDistanceTo(client.player)));
        ItemEntity target = drops.get(0);
        lookAt(client, target.getEntityPos().add(0, 0.25, 0));

        double distSq = client.player.squaredDistanceTo(target);
        if (distSq > 1.4) {
            client.options.forwardKey.setPressed(true);
            if (target.getY() - client.player.getY() > 0.65) {
                scaffoldUnderFeet(client);
            }
        } else {
            client.options.forwardKey.setPressed(false);
        }
    }

    private void finishNetherCycle(MinecraftClient client) {
        stopMovement(client);
        if (client.world.getRegistryKey() == World.NETHER && useHomeAfterPortal && !homeSentInNether) {
            setStage(Stage.GOING_HOME);
        } else {
            round++;
            setStage(Stage.SCANNING_OVERWORLD);
        }
    }

    private void tickGoingHome(MinecraftClient client) {
        stopMovement(client);
        if (!useHomeAfterPortal) {
            round++;
            setStage(Stage.SCANNING_OVERWORLD);
            return;
        }
        if (!homeSentInNether && client.player.networkHandler != null) {
            String cmd = homeCommand == null || homeCommand.isBlank() ? "/home" : homeCommand.trim();
            if (!cmd.startsWith("/")) cmd = "/" + cmd;
            client.player.networkHandler.sendChatCommand(cmd.substring(1));
            homeSentInNether = true;
            actionCooldown = 40;
        }
        if (stageTicks > 80) {
            homeSentInNether = false;
            round++;
            setStage(Stage.SCANNING_OVERWORLD);
        }
    }

    private void tickDepositChest(MinecraftClient client) {
        if (targetChestPos == null || !client.world.getBlockState(targetChestPos).isOf(Blocks.CHEST)) {
            targetChestPos = findNearestBlock(client.world, client.player.getBlockPos(), 16, Blocks.CHEST);
            if (targetChestPos == null) {
                stopMovement(client);
                setStage(Stage.SCANNING_OVERWORLD);
                return;
            }
        }

        Vec3d chestCenter = Vec3d.ofCenter(targetChestPos);
        lookAt(client, chestCenter);
        double distSq = client.player.squaredDistanceTo(chestCenter);
        if (distSq > 9.5) {
            client.options.forwardKey.setPressed(true);
            return;
        }

        client.options.forwardKey.setPressed(false);

        if (!(client.player.currentScreenHandler instanceof GenericContainerScreenHandler handler)) {
            if (actionCooldown == 0 && client.interactionManager != null) {
                Vec3d topHit = new Vec3d(chestCenter.x, targetChestPos.getY() + 0.9, chestCenter.z);
                lookAt(client, topHit);
                BlockHitResult hit = new BlockHitResult(topHit, Direction.UP, targetChestPos, false);
                ActionResult res = client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND, hit);
                if (res.isAccepted()) {
                    client.player.swingHand(Hand.MAIN_HAND);
                }
                actionCooldown = 8;
            }
            return;
        }

        int chestSlots = handler.getRows() * 9;
        int totalSlots = handler.slots.size();
        for (int i = chestSlots; i < totalSlots; i++) {
            ItemStack stack = handler.getSlot(i).getStack();
            if (stack.isOf(Items.OBSIDIAN) && client.interactionManager != null) {
                collectedObsidian += stack.getCount();
                client.interactionManager.clickSlot(handler.syncId, i, 0, SlotActionType.QUICK_MOVE, client.player);
                actionCooldown = 4;
                break;
            }
        }

        if (countObsidianInInventory(client) < depositThreshold) {
            client.player.closeHandledScreen();
            setStage(Stage.SCANNING_OVERWORLD);
        }
    }

    private void recoverFromStuck(MinecraftClient client) {
        stopMovement(client);
        pendingScaffoldPos = null;
        stageTicks = 0;

        if (client.world.getRegistryKey() == World.NETHER) {
            scaffoldUnderFeet(client);
            if (useHomeAfterPortal && !homeSentInNether) {
                setStage(Stage.GOING_HOME);
            } else {
                setStage(Stage.MINING_PORTAL);
            }
        } else {
            setStage(Stage.SCANNING_OVERWORLD);
        }
    }

    private void setStage(Stage next) {
        stage = next;
        stageTicks = 0;
    }

    private static void stopMovement(MinecraftClient client) {
        if (client == null || client.options == null) return;
        client.options.forwardKey.setPressed(false);
        client.options.backKey.setPressed(false);
        client.options.leftKey.setPressed(false);
        client.options.rightKey.setPressed(false);
        client.options.jumpKey.setPressed(false);
        client.options.attackKey.setPressed(false);
        jumpHoldTicks = 0;
    }

    private static void lookAt(MinecraftClient client, Vec3d target) {
        if (client.player == null) return;
        Vec3d eyes = client.player.getEyePos();
        double dx = target.x - eyes.x;
        double dy = target.y - eyes.y;
        double dz = target.z - eyes.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float targetYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float targetPitch = MathHelper.clamp((float) (-Math.toDegrees(Math.atan2(dy, horiz))), -90.0f, 90.0f);

        client.player.setYaw(targetYaw);
        client.player.setPitch(targetPitch);
        client.player.setHeadYaw(targetYaw);
        client.player.setBodyYaw(targetYaw);
    }

    private static int findScaffoldBlockSlot(MinecraftClient client) {
        if (isSafeScaffold(client.player.getInventory().getStack(1))) return 1;
        for (int i = 0; i < 9; i++) {
            if (isSafeScaffold(client.player.getInventory().getStack(i))) return i;
        }
        return -1;
    }

    private static boolean isSafeScaffold(ItemStack stack) {
        return stack != null && !stack.isEmpty()
                && stack.getItem() instanceof BlockItem
                && !stack.isOf(Items.OBSIDIAN)
                && !stack.isOf(Items.CHEST);
    }

    private static void selectBestPickaxe(MinecraftClient client) {
        for (int i = 0; i < 9; i++) {
            ItemStack s = client.player.getInventory().getStack(i);
            if (s.isOf(Items.NETHERITE_PICKAXE) || s.isOf(Items.DIAMOND_PICKAXE)) {
                client.player.getInventory().setSelectedSlot(i);
                return;
            }
        }
    }

    private static int countObsidianInInventory(MinecraftClient client) {
        int count = 0;
        for (int i = 0; i < client.player.getInventory().size(); i++) {
            ItemStack s = client.player.getInventory().getStack(i);
            if (s.isOf(Items.OBSIDIAN)) count += s.getCount();
        }
        return count;
    }

    private static List<BlockPos> findLavaWithinRadius(World world, BlockPos center, int radius) {
        int r = Math.max(1, Math.min(2, radius));
        List<BlockPos> result = new ArrayList<>();
        for (BlockPos pos : BlockPos.iterate(center.add(-r, -1, -r), center.add(r, 2, r))) {
            if (world.getBlockState(pos).isOf(Blocks.LAVA)) {
                result.add(pos.toImmutable());
            }
        }
        result.sort(Comparator.comparingDouble(p -> p.getSquaredDistance(center)));
        return result;
    }

    private static boolean isAdjacentToLava(World world, BlockPos pos) {
        for (Direction d : Direction.values()) {
            if (world.getBlockState(pos.offset(d)).isOf(Blocks.LAVA)) {
                return true;
            }
        }
        return world.getBlockState(pos.down()).isOf(Blocks.LAVA);
    }

    private static boolean isItemNearLava(World world, BlockPos pos) {
        if (world.getBlockState(pos).isOf(Blocks.LAVA)) return true;
        return isAdjacentToLava(world, pos);
    }

    private static BlockPos findPortalObsidianTarget(World world, BlockPos center, int radius, boolean safeOnly) {
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.iterate(center.add(-radius, -3, -radius), center.add(radius, 3, radius))) {
            if (world.getBlockState(pos).isOf(Blocks.OBSIDIAN)) {
                if (safeOnly && isAdjacentToLava(world, pos)) continue;
                double d = pos.getSquaredDistance(center);
                if (d < bestDist) {
                    bestDist = d;
                    best = pos.toImmutable();
                }
            }
        }
        return best;
    }

    private static BlockPos findNearestBlock(World world, BlockPos center, int radius, Block target) {
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.iterate(center.add(-radius, -3, -radius), center.add(radius, 3, radius))) {
            if (world.getBlockState(pos).isOf(target)) {
                double d = pos.getSquaredDistance(center);
                if (d < bestDist) {
                    bestDist = d;
                    best = pos.toImmutable();
                }
            }
        }
        return best;
    }

    private static String fmtPos(BlockPos pos) {
        return pos == null ? "brak" : pos.getX() + ", " + pos.getY() + ", " + pos.getZ();
    }

    private static long getElapsedSeconds() {
        if (startTimeMs == 0L) return 0L;
        return Math.max(0L, (System.currentTimeMillis() - startTimeMs) / 1000L);
    }

    private static long getRatePerHour() {
        long sec = getElapsedSeconds();
        if (sec == 0L || collectedObsidian == 0) return 0L;
        return (collectedObsidian * 3600L) / sec;
    }

    private static void renderHud(DrawContext ctx) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null || client.player == null) return;

        int x = 8, y = 8, w = 240, h = 118;
        ctx.fill(x, y, x + w, y + h, 0xCC101018);
        ctx.fill(x, y, x + w, y + 1, 0xFF7B3FE4);
        ctx.drawItem(OBSIDIAN_ICON, x + 6, y + 5);
        String statusText = enabled ? "§aObsBot PRO: AKTYWNY" : "§cObsBot PRO: STOP";
        ctx.drawTextWithShadow(client.textRenderer, statusText, x + 26, y + 9, 0xFFFFFF);

        long mins = getElapsedSeconds() / 60;
        long secs = getElapsedSeconds() % 60;
        String timeStr = String.format("%02d:%02d", mins, secs);

        ctx.drawTextWithShadow(client.textRenderer, "Etap: §f" + stage.label, x + 6, y + 24, 0xD0D0D0);
        ctx.drawTextWithShadow(client.textRenderer, "Runda: §f" + round + "  §7Obs: §d" + collectedObsidian + " (" + getRatePerHour() + "/h)", x + 6, y + 36, 0xD0D0D0);
        ctx.drawTextWithShadow(client.textRenderer, "Czas: §f" + timeStr + "  §7HP log: " + (autoLogoutLowHp ? "§a<=2♡" : "§cOFF"), x + 6, y + 48, 0xD0D0D0);
        ctx.drawTextWithShadow(client.textRenderer, "Ustaw /home tutaj: §e" + fmtPos(suggestedHomePos), x + 6, y + 62, 0xD0D0D0);
        ctx.drawTextWithShadow(client.textRenderer, "Portal: §b" + fmtPos(targetPortalPos), x + 6, y + 74, 0xD0D0D0);
        ctx.drawTextWithShadow(client.textRenderer, "Skrzynia: §6" + fmtPos(targetChestPos), x + 6, y + 86, 0xD0D0D0);
        ctx.drawTextWithShadow(client.textRenderer, "AutoEat: " + (autoEat ? "§aON" : "§cOFF") + "  §7Lawa: " + (sealLavaNearPortal ? "§a" + lavaSealRadius + "b" : "§cOFF") + "  §7Podbud: " + (smartScaffold ? "§aON" : "§cOFF"), x + 6, y + 98, 0xD0D0D0);
        ctx.drawTextWithShadow(client.textRenderer, "Anty-lawa drop: " + (protectObsidianFromLava ? "§aON" : "§cOFF") + "  §7/home: " + (useHomeAfterPortal ? "§aON" : "§cOFF"), x + 6, y + 108, 0xD0D0D0);
    }

    public static class ObsBotScreen extends Screen {
        private final Screen parent;
        private TextFieldWidget homeField;

        public ObsBotScreen(Screen parent) {
            super(Text.literal("ObsBot PRO 1.21.11"));
            this.parent = parent;
        }

        @Override
        protected void init() {
            int cx = this.width / 2;
            int leftX = cx - 168;
            int colW = 162;
            int rightX = cx + 6;
            int top = this.height / 2 - 122;

            homeField = new TextFieldWidget(this.textRenderer, leftX, top + 24, colW * 2 + 12, 20, Text.literal("/home"));
            homeField.setText(homeCommand);
            homeField.setChangedListener(val -> homeCommand = val);
            this.addDrawableChild(homeField);

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Bot: " + (enabled ? "§aAKTYWNY" : "§cSTOP")),
                    btn -> {
                        setEnabled(this.client, !enabled);
                        btn.setMessage(Text.literal("Bot: " + (enabled ? "§aAKTYWNY" : "§cSTOP")));
                    }
            ).dimensions(leftX, top + 52, colW, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Podbudowa: " + (smartScaffold ? "§aON" : "§cOFF")),
                    btn -> {
                        smartScaffold = !smartScaffold;
                        btn.setMessage(Text.literal("Podbudowa: " + (smartScaffold ? "§aON" : "§cOFF")));
                    }
            ).dimensions(leftX, top + 76, colW, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Lawa: " + (sealLavaNearPortal ? "§a" + lavaSealRadius + " blok(i)" : "§cOFF")),
                    btn -> {
                        if (!sealLavaNearPortal) {
                            sealLavaNearPortal = true;
                            lavaSealRadius = 1;
                        } else if (lavaSealRadius == 1) {
                            lavaSealRadius = 2;
                        } else {
                            sealLavaNearPortal = false;
                        }
                        btn.setMessage(Text.literal("Lawa: " + (sealLavaNearPortal ? "§a" + lavaSealRadius + " blok(i)" : "§cOFF")));
                    }
            ).dimensions(leftX, top + 100, colW, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Ochrona dropu: " + (protectObsidianFromLava ? "§aON" : "§cOFF")),
                    btn -> {
                        protectObsidianFromLava = !protectObsidianFromLava;
                        btn.setMessage(Text.literal("Ochrona dropu: " + (protectObsidianFromLava ? "§aON" : "§cOFF")));
                    }
            ).dimensions(leftX, top + 124, colW, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Zbieranie dropu: " + (autoCollectDrops ? "§aON" : "§cOFF")),
                    btn -> {
                        autoCollectDrops = !autoCollectDrops;
                        btn.setMessage(Text.literal("Zbieranie dropu: " + (autoCollectDrops ? "§aON" : "§cOFF")));
                    }
            ).dimensions(rightX, top + 52, colW, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Skrzynia (64): " + (autoDepositAt64 ? "§aON" : "§cOFF")),
                    btn -> {
                        autoDepositAt64 = !autoDepositAt64;
                        btn.setMessage(Text.literal("Skrzynia (64): " + (autoDepositAt64 ? "§aON" : "§cOFF")));
                    }
            ).dimensions(rightX, top + 76, colW, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Powrót /home: " + (useHomeAfterPortal ? "§aON" : "§cOFF")),
                    btn -> {
                        useHomeAfterPortal = !useHomeAfterPortal;
                        btn.setMessage(Text.literal("Powrót /home: " + (useHomeAfterPortal ? "§aON" : "§cOFF")));
                    }
            ).dimensions(rightX, top + 100, colW, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Wyloguj <=2♡: " + (autoLogoutLowHp ? "§aON" : "§cOFF")),
                    btn -> {
                        autoLogoutLowHp = !autoLogoutLowHp;
                        btn.setMessage(Text.literal("Wyloguj <=2♡: " + (autoLogoutLowHp ? "§aON" : "§cOFF")));
                    }
            ).dimensions(rightX, top + 124, colW, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Auto-Eat: " + (autoEat ? "§aON" : "§cOFF")),
                    btn -> {
                        autoEat = !autoEat;
                        btn.setMessage(Text.literal("Auto-Eat: " + (autoEat ? "§aON" : "§cOFF")));
                    }
            ).dimensions(leftX, top + 148, colW, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("HUD: " + (hudVisible ? "§aWIDOCZNY" : "§cUKRYTY")),
                    btn -> {
                        hudVisible = !hudVisible;
                        btn.setMessage(Text.literal("HUD: " + (hudVisible ? "§aWIDOCZNY" : "§cUKRYTY")));
                    }
            ).dimensions(rightX, top + 148, colW, 20).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Zamknij panel"), btn -> this.close())
                    .dimensions(leftX, top + 194, colW * 2 + 12, 20).build());
        }

        @Override
        public void render(DrawContext ctx, int mouseX, int mouseY, float delta) {
            int cx = this.width / 2;
            int leftX = cx - 168;
            int top = this.height / 2 - 122;

            ctx.fill(leftX - 10, top - 16, leftX + 346, top + 224, 0xCC12121A);
            ctx.fill(leftX - 10, top - 16, leftX + 346, top - 14, 0xFF7B3FE4);
            super.render(ctx, mouseX, mouseY, delta);

            ctx.drawItem(OBSIDIAN_ICON, leftX, top - 9);
            ctx.drawTextWithShadow(this.textRenderer, this.title, leftX + 22, top - 4, 0xFFFFFF);
            ctx.drawTextWithShadow(this.textRenderer, "Komenda /home:", leftX, top + 13, 0xCCCCCC);
            ctx.drawTextWithShadow(this.textRenderer, "Sugerowane /home: §e" + fmtPos(suggestedHomePos) + "  §7|  Obs: §d" + collectedObsidian, leftX, top + 176, 0xCCCCCC);
        }

        @Override
        public void close() {
            if (this.client != null) {
                this.client.setScreen(parent);
            }
        }
    }
}
