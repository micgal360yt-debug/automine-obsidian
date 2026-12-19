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
            homeSentInNether = true;
            actionCooldown = 40;
        }
        if (stageTicks > 100) {
            homeSentInNether = false;
            round++;
            setStage(Stage.SEALING_LAVA);
        }
    }

    private void tickDepositChest(MinecraftClient client) {
        if (targetChestPos == null || !client.world.getBlockState(targetChestPos).isOf(Blocks.CHEST)) {
            targetChestPos = findNearestBlock(client.world, client.player.getBlockPos(), 10, Blocks.CHEST);
            if (targetChestPos == null) {
                setStage(Stage.MINING_PORTAL);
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
            targetChestPos = null;
            setStage(Stage.MINING_PORTAL);
        }
    }

    private void recoverFromStuck(MinecraftClient client) {
        stopMovement(client);
        pendingScaffoldPos = null;
        targetChestPos = null;
        stageTicks = 0;

        if (stage == Stage.COLLECTING_OBSIDIAN || stage == Stage.MINING_PORTAL) {
            if (client.world.getRegistryKey() == World.NETHER && !homeSentInNether) {
                setStage(Stage.GOING_HOME);
            } else {
                round++;
                setStage(Stage.SEALING_LAVA);
            }
        } else {
            setStage(Stage.MINING_PORTAL);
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

    private static List<BlockPos> findLavaNearPortal(World world, BlockPos center, int radius) {
        List<BlockPos> result = new ArrayList<>();
        for (BlockPos pos : BlockPos.iterate(center.add(-radius, -2, -radius), center.add(radius, 3, radius))) {
            if (world.getBlockState(pos).isOf(Blocks.LAVA)) {
                for (Direction d : Direction.values()) {
                    BlockPos wallPos = pos.offset(d);
                    if (world.getBlockState(wallPos).isReplaceable()) {
                        result.add(wallPos.toImmutable());
                        break;
                    }
                }
            }
        }
        result.sort(Comparator.comparingDouble(p -> p.getSquaredDistance(center)));
        return result;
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

        int x = 8, y = 8, w = 198, h = 84;
        ctx.fill(x, y, x + w, y + h, 0x99101014);
        ctx.drawItem(OBSIDIAN_ICON, x + 5, y + 4);
        String statusText = enabled ? "§aObsBot: WŁĄCZONY" : "§cObsBot: WYŁĄCZONY";
        ctx.drawTextWithShadow(client.textRenderer, statusText, x + 25, y + 8, 0xFFFFFF);

        long mins = getElapsedSeconds() / 60;
        long secs = getElapsedSeconds() % 60;
        String timeStr = String.format("%02d:%02d", mins, secs);

        ctx.drawTextWithShadow(client.textRenderer, "Etap: §f" + stage.label, x + 6, y + 22, 0xD0D0D0);
        ctx.drawTextWithShadow(client.textRenderer, "Runda: §f" + round + "   §7Obsydian: §d" + collectedObsidian, x + 6, y + 34, 0xD0D0D0);
        ctx.drawTextWithShadow(client.textRenderer, "Czas: §f" + timeStr + "   §7Tempo: §f" + getRatePerHour() + " / godz.", x + 6, y + 46, 0xD0D0D0);
        ctx.drawTextWithShadow(client.textRenderer, "Home: §e" + homeCommand + "   §7Skrzynia: §f" + depositThreshold, x + 6, y + 58, 0xD0D0D0);
        ctx.drawTextWithShadow(client.textRenderer, "AutoEat: " + (autoEat ? "§aON" : "§cOFF") + "   §7Lawa: " + (sealLavaNearPortal ? "§aON" : "§cOFF"), x + 6, y + 70, 0xD0D0D0);
    }

    public static class ObsBotScreen extends Screen {
        private final Screen parent;
        private TextFieldWidget homeField;

        public ObsBotScreen(Screen parent) {
            super(Text.literal("ObsBot 1.21.11"));
            this.parent = parent;
        }

        @Override
        protected void init() {
            int cx = this.width / 2;
            int top = this.height / 2 - 75;

            homeField = new TextFieldWidget(this.textRenderer, cx - 100, top + 20, 200, 20, Text.literal("/home"));
            homeField.setText(homeCommand);
            homeField.setChangedListener(val -> homeCommand = val);
            this.addDrawableChild(homeField);

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Bot: " + (enabled ? "WŁĄCZONY" : "WYŁĄCZONY")),
                    btn -> {
                        setEnabled(this.client, !enabled);
                        btn.setMessage(Text.literal("Bot: " + (enabled ? "WŁĄCZONY" : "WYŁĄCZONY")));
                    }
            ).dimensions(cx - 100, top + 48, 200, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Auto-Eat (steki): " + (autoEat ? "ON" : "OFF")),
                    btn -> {
                        autoEat = !autoEat;
                        btn.setMessage(Text.literal("Auto-Eat (steki): " + (autoEat ? "ON" : "OFF")));
                    }
            ).dimensions(cx - 100, top + 72, 200, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Muruj lawę przy portalu: " + (sealLavaNearPortal ? "ON" : "OFF")),
                    btn -> {
                        sealLavaNearPortal = !sealLavaNearPortal;
                        btn.setMessage(Text.literal("Muruj lawę przy portalu: " + (sealLavaNearPortal ? "ON" : "OFF")));
                    }
            ).dimensions(cx - 100, top + 96, 200, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Skrzynia przy 64 obsydianu: " + (autoDepositAt64 ? "ON" : "OFF")),
                    btn -> {
                        autoDepositAt64 = !autoDepositAt64;
                        btn.setMessage(Text.literal("Skrzynia przy 64 obsydianu: " + (autoDepositAt64 ? "ON" : "OFF")));
                    }
            ).dimensions(cx - 100, top + 120, 200, 20).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Zamknij"), btn -> this.close())
                    .dimensions(cx - 100, top + 148, 200, 20).build());
        }

        @Override
        public void render(DrawContext ctx, int mouseX, int mouseY, float delta) {
            super.render(ctx, mouseX, mouseY, delta);
            int cx = this.width / 2;
            int top = this.height / 2 - 75;
            ctx.drawItem(OBSIDIAN_ICON, cx - 122, top - 2);
            ctx.drawCenteredTextWithShadow(this.textRenderer, this.title, cx, top + 2, 0xFFFFFF);
            ctx.drawTextWithShadow(this.textRenderer, "Komenda /home:", cx - 100, top + 10, 0xCCCCCC);
        }

        @Override
        public void close() {
            if (this.client != null) {
                this.client.setScreen(parent);
            }
        }
    }
}
