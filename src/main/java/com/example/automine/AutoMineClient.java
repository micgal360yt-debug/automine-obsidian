package com.example.automine;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.lwjgl.glfw.GLFW;

public class AutoMineClient implements ClientModInitializer {

    private static KeyBinding toggleKey;
    private static KeyBinding guiKey;
    private static boolean enabled = false;
    private static int targetStacks = 1;
    private static int repairTimerTicks = 0;
    private static final int REPAIR_INTERVAL_TICKS = 20 * 60 * 20;

    private enum State {
        INITIAL_DROP_ON_HOPPERS,
        FIND_PORTAL_OVERWORLD,
        ENTER_PORTAL,
        MINE_NETHER_PORTAL,
        COLLECT_DROPS,
        SEND_HOME_CMD,
        CLICK_HOME_GUI,
        DROP_OBSIDIAN
    }

    private static State currentState = State.INITIAL_DROP_ON_HOPPERS;
    private static int stateTicks = 0;

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.automine.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_R, KeyBinding.Category.MISC));
        guiKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.automine.gui", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_RIGHT_SHIFT, KeyBinding.Category.MISC));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player == null || client.world == null) return;
            while (toggleKey.wasPressed()) {
                enabled = !enabled;
                currentState = State.INITIAL_DROP_ON_HOPPERS;
                stateTicks = 0;
                client.options.forwardKey.setPressed(false);
                client.player.sendMessage(Text.literal("§6[AutoMine] §fStatus: " + (enabled ? "§aWŁĄCZONY" : "§cWYŁĄCZONY")), true);
            }
            while (guiKey.wasPressed()) {
                client.setScreen(new AutoMineConfigScreen());
            }
            if (!enabled) return;
            if (++repairTimerTicks >= REPAIR_INTERVAL_TICKS) {
                repairTimerTicks = 0;
                client.player.networkHandler.sendChatCommand("repairall");
            }
            runBotLogic(client);
        });
    }

    private void runBotLogic(MinecraftClient client) {
        stateTicks++;
        int obsidianCount = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = client.player.getInventory().getStack(i);
            if (s.isOf(Items.OBSIDIAN)) obsidianCount += s.getCount();
        }

        switch (currentState) {
            case INITIAL_DROP_ON_HOPPERS -> {
                if (obsidianCount > 0 && client.world.getRegistryKey() != World.NETHER) {
                    dropObsidianStep(client);
                } else {
                    setState(State.FIND_PORTAL_OVERWORLD);
                }
            }
            case FIND_PORTAL_OVERWORLD -> {
                if (obsidianCount >= targetStacks * 64) { setState(State.SEND_HOME_CMD); return; }
                if (client.world.getRegistryKey() == World.NETHER) { setState(State.MINE_NETHER_PORTAL); return; }
                BlockPos portal = findNearestBlock(client, Blocks.NETHER_PORTAL, 16);
                if (portal != null) {
                    lookAt(client, Vec3d.ofCenter(portal));
                    client.options.forwardKey.setPressed(true);
                    setState(State.ENTER_PORTAL);
                }
            }
            case ENTER_PORTAL -> {
                if (client.world.getRegistryKey() == World.NETHER) {
                    client.options.forwardKey.setPressed(false);
                    setState(State.MINE_NETHER_PORTAL);
                    return;
                }
                BlockPos portal = findNearestBlock(client, Blocks.NETHER_PORTAL, 16);
                if (portal != null) {
                    lookAt(client, Vec3d.ofCenter(portal));
                    client.options.forwardKey.setPressed(true);
                } else if (stateTicks > 100) {
                    client.options.forwardKey.setPressed(false);
                    setState(State.FIND_PORTAL_OVERWORLD);
                }
            }
            case MINE_NETHER_PORTAL -> {
                if (obsidianCount >= targetStacks * 64) {
                    client.options.forwardKey.setPressed(false);
                    setState(State.SEND_HOME_CMD);
                    return;
                }
                if (client.world.getRegistryKey() != World.NETHER) {
                    client.options.forwardKey.setPressed(false);
                    setState(State.FIND_PORTAL_OVERWORLD);
                    return;
                }
                BlockPos obs = findNearestBlock(client, Blocks.OBSIDIAN, 5);
                if (obs != null) {
                    for (int i = 0; i < 9; i++) {
                        ItemStack s = client.player.getInventory().getStack(i);
                        if (s.isOf(Items.NETHERITE_PICKAXE) || s.isOf(Items.DIAMOND_PICKAXE)) {
                            client.player.getInventory().setSelectedSlot(i);
                            break;
                        }
                    }
                    lookAt(client, Vec3d.ofCenter(obs));
                    client.interactionManager.updateBlockBreakingProgress(obs, Direction.UP);
                    client.player.swingHand(Hand.MAIN_HAND);
                } else {
                    BlockPos farObs = findNearestBlock(client, Blocks.OBSIDIAN, 12);
                    if (farObs != null) {
                        lookAt(client, Vec3d.ofCenter(farObs));
                        client.options.forwardKey.setPressed(true);
                    } else {
                        client.options.forwardKey.setPressed(false);
                        setState(State.COLLECT_DROPS);
                    }
                }
            }
            case COLLECT_DROPS -> { if (stateTicks >= 30) setState(State.SEND_HOME_CMD); }
            case SEND_HOME_CMD -> {
                client.options.forwardKey.setPressed(false);
                client.player.networkHandler.sendChatCommand("home");
                setState(State.CLICK_HOME_GUI);
            }
            case CLICK_HOME_GUI -> {
                if (client.currentScreen instanceof HandledScreen<?> screen) {
                    for (Slot slot : screen.getScreenHandler().slots) {
                        if (slot.inventory != client.player.getInventory() && slot.hasStack()) {
                            ItemStack stack = slot.getStack();
                            if (stack.isOf(Items.OBSIDIAN) || stack.getName().getString().toLowerCase().contains("home")) {
                                client.interactionManager.clickSlot(screen.getScreenHandler().syncId, slot.id, 0, SlotActionType.PICKUP, client.player);
                                setState(State.DROP_OBSIDIAN);
                                return;
                            }
                        }
                    }
                }
                if (stateTicks > 60 && client.currentScreen == null) setState(State.DROP_OBSIDIAN);
            }
            case DROP_OBSIDIAN -> {
                if (stateTicks < 20) return;
                if (obsidianCount > 0) {
                    dropObsidianStep(client);
                } else {
                    setState(State.FIND_PORTAL_OVERWORLD);
                }
            }
        }
    }

    private void dropObsidianStep(MinecraftClient client) {
        if (client.currentScreen != null) {
            client.player.closeHandledScreen();
            return;
        }
        client.player.setPitch(90.0f);
        for (int i = 0; i < 9; i++) {
            if (client.player.getInventory().getStack(i).isOf(Items.OBSIDIAN)) {
                client.player.getInventory().setSelectedSlot(i);
                client.player.dropSelectedItem(true);
                return;
            }
        }
        for (int i = 9; i < 36; i++) {
            if (client.player.getInventory().getStack(i).isOf(Items.OBSIDIAN)) {
                client.interactionManager.clickSlot(client.player.playerScreenHandler.syncId, i, 1, SlotActionType.THROW, client.player);
                return;
            }
        }
    }

    private void setState(State next) { currentState = next; stateTicks = 0; }

    private BlockPos findNearestBlock(MinecraftClient client, Block target, int radius) {
        BlockPos p = client.player.getBlockPos();
        BlockPos nearest = null;
        double minDist = Double.MAX_VALUE;
        for (int x = -radius; x <= radius; x++) {
            for (int y = -radius; y <= radius; y++) {
                for (int z = -radius; z <= radius; z++) {
                    BlockPos pos = p.add(x, y, z);
                    if (client.world.getBlockState(pos).isOf(target)) {
                        double d = pos.getSquaredDistance(p);
                        if (d < minDist) { minDist = d; nearest = pos; }
                    }
                }
            }
        }
        return nearest;
    }

    private void lookAt(MinecraftClient client, Vec3d target) {
        Vec3d eyes = client.player.getEyePos();
        double dx = target.x - eyes.x, dy = target.y - eyes.y, dz = target.z - eyes.z;
        client.player.setYaw((float) (MathHelper.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f);
        client.player.setPitch((float) (-(MathHelper.atan2(dy, Math.sqrt(dx * dx + dz * dz)) * (180.0 / Math.PI))));
    }

    public static class AutoMineConfigScreen extends Screen {
        protected AutoMineConfigScreen() { super(Text.literal("Ustawienia AutoMine")); }
        @Override
        protected void init() {
            int cx = this.width / 2, cy = this.height / 2;
            this.addDrawableChild(ButtonWidget.builder(Text.literal("-1 Stak"), b -> { if (targetStacks > 1) targetStacks--; }).dimensions(cx - 110, cy - 10, 60, 20).build());
            this.addDrawableChild(ButtonWidget.builder(Text.literal("+1 Stak"), b -> { if (targetStacks < 36) targetStacks++; }).dimensions(cx + 50, cy - 10, 60, 20).build());
            this.addDrawableChild(ButtonWidget.builder(Text.literal("Zamknij"), b -> this.close()).dimensions(cx - 50, cy + 30, 100, 20).build());
        }
        @Override
        public void render(DrawContext context, int mouseX, int mouseY, float delta) {
            super.render(context, mouseX, mouseY, delta);
            context.drawCenteredTextWithShadow(this.textRenderer, "§6AutoMine - Konfiguracja", this.width / 2, this.height / 2 - 45, 0xFFFFFF);
            context.drawCenteredTextWithShadow(this.textRenderer, "Wyrzucaj co: §a" + targetStacks + " stak(ów)", this.width / 2, this.height / 2 - 5, 0xFFFFFF);
        }
    }
}
