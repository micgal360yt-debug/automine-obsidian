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
        FIND_PORTAL_OVERWORLD,
        ENTER_PORTAL,
        MINE_NETHER_PORTAL,
        COLLECT_DROPS,
        SEND_HOME_CMD,
        CLICK_HOME_GUI,
        DROP_OBSIDIAN
    }

    private static State currentState = State.FIND_PORTAL_OVERWORLD;
    private static int stateTicks = 0;

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.automine.toggle",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_R,
                "category.automine"
        ));

        guiKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.automine.gui",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_RIGHT_SHIFT,
                "category.automine"
        ));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player == null || client.world == null) return;

            while (toggleKey.wasPressed()) {
                enabled = !enabled;
                currentState = State.FIND_PORTAL_OVERWORLD;
                stateTicks = 0;
                releaseKeys(client);
                client.player.sendMessage(Text.literal("§6[AutoMine] §fStatus: " + (enabled ? "§aWŁĄCZONY" : "§cWYŁĄCZONY")), true);
            }

            while (guiKey.wasPressed()) {
                client.setScreen(new AutoMineConfigScreen());
            }

            if (!enabled) return;

            repairTimerTicks++;
            if (repairTimerTicks >= REPAIR_INTERVAL_TICKS) {
                repairTimerTicks = 0;
                client.player.networkHandler.sendChatCommand("repairall");
            }

            runBotLogic(client);
        });
    }

    private void runBotLogic(MinecraftClient client) {
        stateTicks++;
        int obsidianCount = countObsidian(client);

        switch (currentState) {
            case FIND_PORTAL_OVERWORLD -> {
                if (obsidianCount >= targetStacks * 64) {
                    setState(State.SEND_HOME_CMD);
                    return;
                }
                if (client.world.getRegistryKey() == World.NETHER) {
                    setState(State.MINE_NETHER_PORTAL);
                    return;
                }
                BlockPos portal = findNearestBlock(client, Blocks.NETHER_PORTAL, 16);
                if (portal != null) {
                    lookAt(client, Vec3d.ofCenter(portal));
                    client.options.forwardKey.setPressed(true);
                    setState(State.ENTER_PORTAL);
                }
            }

            case ENTER_PORTAL -> {
                if (client.world.getRegistryKey() == World.NETHER) {
                    releaseKeys(client);
                    setState(State.MINE_NETHER_PORTAL);
                    return;
                }
                BlockPos portal = findNearestBlock(client, Blocks.NETHER_PORTAL, 16);
                if (portal != null) {
                    lookAt(client, Vec3d.ofCenter(portal));
                    client.options.forwardKey.setPressed(true);
                } else if (stateTicks > 100) {
                    releaseKeys(client);
                    setState(State.FIND_PORTAL_OVERWORLD);
                }
            }

            case MINE_NETHER_PORTAL -> {
                if (obsidianCount >= targetStacks * 64) {
                    releaseKeys(client);
                    setState(State.SEND_HOME_CMD);
                    return;
                }
                if (client.world.getRegistryKey() != World.NETHER) {
                    releaseKeys(client);
                    setState(State.FIND_PORTAL_OVERWORLD);
                    return;
                }

                BlockPos obs = findNearestBlock(client, Blocks.OBSIDIAN, 5);
                if (obs != null) {
                    selectBestPickaxe(client);
                    lookAt(client, Vec3d.ofCenter(obs));
                    client.interactionManager.updateBlockBreakingProgress(obs, Direction.UP);
                    client.player.swingHand(Hand.MAIN_HAND);
                } else {
                    BlockPos farObs = findNearestBlock(client, Blocks.OBSIDIAN, 12);
                    if (farObs != null) {
                        lookAt(client, Vec3d.ofCenter(farObs));
                        client.options.forwardKey.setPressed(true);
                    } else {
                        releaseKeys(client);
                        setState(State.COLLECT_DROPS);
                    }
                }
            }

            case COLLECT_DROPS -> {
                if (stateTicks >= 30) {
                    setState(State.SEND_HOME_CMD);
                }
            }

            case SEND_HOME_CMD -> {
                releaseKeys(client);
                client.player.networkHandler.sendChatCommand("home");
                setState(State.CLICK_HOME_GUI);
            }

            case CLICK_HOME_GUI -> {
                if (client.currentScreen instanceof HandledScreen<?> screen) {
                    for (Slot slot : screen.getScreenHandler().slots) {
                        if (slot.inventory != client.player.getInventory() && slot.hasStack()) {
                            ItemStack stack = slot.getStack();
                            if (stack.isOf(Items.OBSIDIAN) || stack.getName().getString().toLowerCase().contains("home")) {
                                client.interactionManager.clickSlot(
                                        screen.getScreenHandler().syncId,
                                        slot.id,
                                        0,
                                        SlotActionType.PICKUP,
                                        client.player
                                );
                                setState(State.DROP_OBSIDIAN);
                                return;
                            }
                        }
                    }
                }
                if (stateTicks > 60 && client.currentScreen == null) {
                    setState(State.DROP_OBSIDIAN);
                }
            }

            case DROP_OBSIDIAN -> {
                if (stateTicks < 20) return;
                if (client.currentScreen != null) {
                    client.player.closeHandledScreen();
                    return;
                }
                client.player.setPitch(90.0f);
                for (int i = 0; i < 9; i++) {
                    ItemStack stack = client.player.getInventory().getStack(i);
                    if (stack.isOf(Items.OBSIDIAN)) {
                        client.player.getInventory().setSelectedSlot(i);
                        client.player.dropSelectedItem(true);
                        return;
                    }
                }
                for (int i = 9; i < 36; i++) {
                    if (client.player.getInventory().getStack(i).isOf(Items.OBSIDIAN)) {
                        client.interactionManager.clickSlot(
                                client.player.playerScreenHandler.syncId,
                                i,
                                0,
                                SlotActionType.THROW,
                                client.player
                        );
                        return;
                    }
                }
                setState(State.FIND_PORTAL_OVERWORLD);
            }
        }
    }

    private void setState(State next) {
        currentState = next;
        stateTicks = 0;
    }

    private void releaseKeys(MinecraftClient client) {
        client.options.forwardKey.setPressed(false);
    }

    private int countObsidian(MinecraftClient client) {
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack s = client.player.getInventory().getStack(i);
            if (s.isOf(Items.OBSIDIAN)) total += s.getCount();
        }
        return total;
    }

    private void selectBestPickaxe(MinecraftClient client) {
        for (int i = 0; i < 9; i++) {
            ItemStack s = client.player.getInventory().getStack(i);
            if (s.isOf(Items.NETHERITE_PICKAXE) || s.isOf(Items.DIAMOND_PICKAXE)) {
                client.player.getInventory().setSelectedSlot(i);
                return;
            }
        }
    }

    private BlockPos findNearestBlock(MinecraftClient client, Block target, int radius) {
        BlockPos playerPos = client.player.getBlockPos();
        BlockPos nearest = null;
        double minDist = Double.MAX_VALUE;
