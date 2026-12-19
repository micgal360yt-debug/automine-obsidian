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
    private static boolean autoDepositAt64 = true;
    private static boolean autoLogoutLowHp = true;
    private static String homeCommand = "/home";
    private static int depositThreshold = 64;
    private static int stageTimeoutTicks = 160;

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

        HudRenderCallback.EVENT.register((ctx, tickCounter) -> renderHud(ctx));
        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
    }

    private static void setEnabled(MinecraftClient client, boolean state) {
        enabled = state;
        if (enabled) {
            if (startTimeMs == 0L) startTimeMs = System.currentTimeMillis();
            if (client.world != null && client.world.getRegistryKey() == World.NETHER) {
                stage = Stage.SEALING_LAVA;
            } else {
                stage = Stage.SCANNING_OVERWORLD;
            }
            stageTicks = 0;
            homeSentInNether = false;
        } else {
            stopMovement(client);
            stopEating(client);
            stage = Stage.IDLE;
            stageTicks = 0;
            pendingScaffoldPos = null;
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

    private static void scaffoldUnderFeet(MinecraftClient client) {
        if (actionCooldown > 0 || client.player == null || client.world == null) return;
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
        if (client.player.isOnGround()) {
            client.player.jump();
        }
        if (placeBlockAt(client, below)) {
            pendingScaffoldPos = below;
            actionCooldown = 3;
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
            BlockPos chest = findNearestBlock(client.world, client.player.getBlockPos(), 14, Blocks.CHEST);
            if (chest != null) {
                targetChestPos = chest;
                setStage(Stage.DEPOSITING_CHEST);
                return;
            }
        }

        boolean isNether = client.world.getRegistryKey() == World.NETHER;
        if (isNether && (stage == Stage.SCANNING_OVERWORLD || stage == Stage.ENTERING_PORTAL)) {
            setStage(Stage.SEALING_LAVA);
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

        targetPortalPos = findNearestBlock(client.world, playerPos, 16, Blocks.NETHER_PORTAL);
        targetChestPos = findNearestBlock(client.world, playerPos, 16, Blocks.CHEST);

        if (targetChestPos != null) {
            suggestedHomePos = targetChestPos.add(0, 0, 1);
        } else if (targetPortalPos != null) {
            suggestedHomePos = targetPortalPos.add(2, 0, 0);
        } else {
            suggestedHomePos = playerPos;
        }

        if (targetPortalPos != null) {
            setStage(Stage.ENTERING_PORTAL);
        }
    }

    private void tickEnterPortal(MinecraftClient client) {
        if (targetPortalPos == null || !client.world.getBlockState(targetPortalPos).isOf(Blocks.NETHER_PORTAL)) {
            targetPortalPos = findNearestBlock(client.world, client.player.getBlockPos(), 16, Blocks.NETHER_PORTAL);
            if (targetPortalPos == null) {
                setStage(Stage.SCANNING_OVERWORLD);
                return;
            }
        }
        lookAt(client, Vec3d.ofCenter(targetPortalPos));
        double distSq = client.player.squaredDistanceTo(Vec3d.ofCenter(targetPortalPos));
        if (distSq > 1.2) {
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
            if (placeBlockAt(client, spot)) {
                actionCooldown = 2;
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

        // Najpierw zamuruj lawę w ustawionym dystansie (1 lub 2 bloki), żeby obsydian nie wpadł do lawy
        if (sealLavaNearPortal) {
            List<BlockPos> nearbyLava = findLavaWithinRadius(client.world, client.player.getBlockPos(), lavaSealRadius);
            if (!nearbyLava.isEmpty()) {
                client.options.attackKey.setPressed(false);
                for (BlockPos spot : nearbyLava) {
                    if (placeBlockAt(client, spot)) {
                        actionCooldown = 2;
                        return;
                    }
                }
            }
        }

        BlockPos portalObsidian = findSafePortalObsidian(client.world, client.player.getBlockPos(), 5);
        if (portalObsidian == null) {
            client.options.attackKey.setPressed(false);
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
                item -> item.getStack().isOf(Items.OBSIDIAN)
                        && item.isAlive()
                        && !isItemNearLava(client.world, item.getBlockPos())
        );

        if (drops.isEmpty()) {
            if (client.world.getRegistryKey() == World.NETHER && !homeSentInNether) {
                setStage(Stage.GOING_HOME);
            } else {
                round++;
                setStage(Stage.SCANNING_OVERWORLD);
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
            targetChestPos = findNearestBlock(client.world, client.player.getBlockPos(), 14, Blocks.CHEST);
            if (targetChestPos == null) {
                setStage(Stage.SCANNING_OVERWORLD);
                return;
            }
        }

        double distSq = client.player.squaredDistanceTo(Vec3d.ofCenter(targetChestPos));
        if (distSq > 12.0) {
            lookAt(client, Vec3d.ofCenter(targetChestPos));
            client.options.forwardKey.setPressed(true);
            return;
        }

        client.options.forwardKey.setPressed(false);

        if (!(client.player.currentScreenHandler instanceof GenericContainerScreenHandler handler)) {
            if (actionCooldown == 0 && client.interactionManager != null) {
                lookAt(client, Vec3d.ofCenter(targetChestPos));
                BlockHitResult hit = new BlockHitResult(Vec3d.ofCenter(targetChestPos), Direction.UP, targetChestPos, false);
                client.interactionManager.interactBlock(client.player, Hand.MAIN_HAND, hit);
                actionCooldown = 10;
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
            if (!homeSentInNether) {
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
    }

    private static void lookAt(MinecraftClient client, Vec3d target) {
        if (client.player == null) return;
        Vec3d eyes = client.player.getEyePos();
        double dx = target.x - eyes.x;
        double dy = target.y - eyes.y;
        double dz = target.z - eyes.z;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float pitch = (float) (-Math.toDegrees(Math.atan2(dy, horiz)));
        client.player.setYaw(yaw);
        client.player.setPitch(pitch);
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

    private static BlockPos findSafePortalObsidian(World world, BlockPos center, int radius) {
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (BlockPos pos : BlockPos.iterate(center.add(-radius, -3, -radius), center.add(radius, 3, radius))) {
            if (world.getBlockState(pos).isOf(Blocks.OBSIDIAN) && !isAdjacentToLava(world, pos)) {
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

        int x = 8, y = 8, w = 232, h = 112;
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
        ctx.drawTextWithShadow(client.textRenderer, "AutoEat: " + (autoEat ? "§aON" : "§cOFF") + "  §7Lawa: " + (sealLavaNearPortal ? "§a" + lavaSealRadius + "b" : "§cOFF"), x + 6, y + 98, 0xD0D0D0);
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
            int top = this.height / 2 - 110;

            homeField = new TextFieldWidget(this.textRenderer, cx - 130, top + 28, 260, 20, Text.literal("/home"));
            homeField.setText(homeCommand);
            homeField.setChangedListener(val -> homeCommand = val);
            this.addDrawableChild(homeField);

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Start / Stop bota: " + (enabled ? "§aWŁĄCZONY" : "§cWYŁĄCZONY")),
                    btn -> {
                        setEnabled(this.client, !enabled);
                        btn.setMessage(Text.literal("Start / Stop bota: " + (enabled ? "§aWŁĄCZONY" : "§cWYŁĄCZONY")));
                    }
            ).dimensions(cx - 130, top + 56, 260, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Auto-Eat (nie blokuje ręcznego): " + (autoEat ? "§aON" : "§cOFF")),
                    btn -> {
                        autoEat = !autoEat;
                        btn.setMessage(Text.literal("Auto-Eat (nie blokuje ręcznego): " + (autoEat ? "§aON" : "§cOFF")));
                    }
            ).dimensions(cx - 130, top + 80, 260, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Muruj lawę: " + (sealLavaNearPortal ? "§a" + lavaSealRadius + " blok(i)" : "§cOFF")),
                    btn -> {
                        if (!sealLavaNearPortal) {
                            sealLavaNearPortal = true;
                            lavaSealRadius = 1;
                        } else if (lavaSealRadius == 1) {
                            lavaSealRadius = 2;
                        } else {
                            sealLavaNearPortal = false;
                        }
                        btn.setMessage(Text.literal("Muruj lawę: " + (sealLavaNearPortal ? "§a" + lavaSealRadius + " blok(i)" : "§cOFF")));
                    }
            ).dimensions(cx - 130, top + 104, 260, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Odkładaj do skrzyni przy 64: " + (autoDepositAt64 ? "§aON" : "§cOFF")),
                    btn -> {
                        autoDepositAt64 = !autoDepositAt64;
                        btn.setMessage(Text.literal("Odkładaj do skrzyni przy 64: " + (autoDepositAt64 ? "§aON" : "§cOFF")));
                    }
            ).dimensions(cx - 130, top + 128, 260, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Wyloguj poniżej 2 serc: " + (autoLogoutLowHp ? "§aON" : "§cOFF")),
                    btn -> {
                        autoLogoutLowHp = !autoLogoutLowHp;
                        btn.setMessage(Text.literal("Wyloguj poniżej 2 serc: " + (autoLogoutLowHp ? "§aON" : "§cOFF")));
                    }
            ).dimensions(cx - 130, top + 152, 260, 20).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Zamknij"), btn -> this.close())
                    .dimensions(cx - 130, top + 188, 260, 20).build());
        }

        @Override
        public void render(DrawContext ctx, int mouseX, int mouseY, float delta) {
            int cx = this.width / 2;
            int top = this.height / 2 - 110;
            ctx.fill(cx - 145, top - 16, cx + 145, top + 220, 0xCC12121A);
            ctx.fill(cx - 145, top - 16, cx + 145, top - 14, 0xFF7B3FE4);
            super.render(ctx, mouseX, mouseY, delta);
            ctx.drawItem(OBSIDIAN_ICON, cx - 130, top - 8);
            ctx.drawCenteredTextWithShadow(this.textRenderer, this.title, cx, top - 4, 0xFFFFFF);
            ctx.drawTextWithShadow(this.textRenderer, "Komenda /home:", cx - 130, top + 16, 0xCCCCCC);
            ctx.drawTextWithShadow(this.textRenderer, "Miejsce /home: §e" + fmtPos(suggestedHomePos), cx - 130, top + 174, 0xCCCCCC);
        }

        @Override
        public void close() {
            if (this.client != null) {
                this.client.setScreen(parent);
            }
        }
    }
}
