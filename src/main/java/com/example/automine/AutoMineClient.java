package com.example.automine; // <-- ZOSTAW SWOJĄ ORYGINALNĄ NAZWĘ PAKIETU Z GÓRY PLIKU

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.item.HoeItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.util.Random;

public class AutoMineClient implements ClientModInitializer {

    private static final int REPAIR_INTERVAL_TICKS = 10 * 60 * 20; // 10 minut
    private static final int TRASH_INTERVAL_TICKS  = 30 * 60 * 20; // 30 minut
    private static final double MAX_REACH = 4.5;

    private static KeyBinding toggleKey;
    private boolean enabled = false;

    private int repairTimer = 0;
    private int trashTimer = 0;

    // Stan obsługi /kosz
    private boolean waitingForTrashGui = false;
    private int trashGuiTimeout = 0;
    private int trashActionCooldown = 0;

    private BlockPos currentTarget = null;
    private final Random random = new Random();

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.leafminer.toggle",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_K,
                "category.leafminer"
        ));

        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
    }

    private void onTick(MinecraftClient client) {
        if (client.player == null || client.world == null || client.interactionManager == null) {
            return;
        }

        // Przełączanie moda klawiszem K
        while (toggleKey.wasPressed()) {
            enabled = !enabled;
            currentTarget = null;
            waitingForTrashGui = false;
            client.player.sendMessage(
                    Text.literal("§a[LeafMiner] " + (enabled ? "Włączony" : "Wyłączony")),
                    true
            );
        }

        if (!enabled) {
            return;
        }

        // 1. /repairall co 10 minut
        repairTimer++;
        if (repairTimer >= REPAIR_INTERVAL_TICKS) {
            repairTimer = 0;
            sendCommand(client, "repairall");
        }

        // 2. /kosz co 30 minut
        trashTimer++;
        if (trashTimer >= TRASH_INTERVAL_TICKS && !waitingForTrashGui) {
            trashTimer = 0;
            waitingForTrashGui = true;
            trashGuiTimeout = 60;
            sendCommand(client, "kosz");
            return;
        }

        if (waitingForTrashGui) {
            handleTrashGui(client);
            return;
        }

        if (client.currentScreen != null) {
            return;
        }

        // 3. Wybierz motykę na pasku
        if (!selectHoe(client)) {
            return;
        }

        // 4. Znajdź najbliższy liść dębu / ciemnego dębu
        if (currentTarget == null || !isValidLeaf(client, currentTarget)) {
            currentTarget = findNearestLeaf(client);
            if (currentTarget == null) {
                return;
            }
        }

        // 5. Płynny, naturalny obrót kamery
        boolean aimed = rotateSmoothlyTowards(client, Vec3d.ofCenter(currentTarget));

        // 6. Kopanie bloku
        if (aimed) {
            Direction side = getClosestSide(client, currentTarget);
            client.interactionManager.updateBlockBreakingProgress(currentTarget, side);
            client.player.swingHand(Hand.MAIN_HAND);

            if (!isValidLeaf(client, currentTarget)) {
                currentTarget = null;
            }
        }
    }

    private void handleTrashGui(MinecraftClient client) {
        if (client.currentScreen instanceof GenericContainerScreen screen) {
            if (trashActionCooldown > 0) {
                trashActionCooldown--;
                return;
            }

            GenericContainerScreenHandler handler = screen.getScreenHandler();
            int containerSize = handler.getInventory().size();

            for (int i = containerSize; i < handler.slots.size(); i++) {
                ItemStack stack = handler.getSlot(i).getStack();
                if (!stack.isEmpty() && shouldTrashItem(stack)) {
                    client.interactionManager.clickSlot(
                            handler.syncId,
                            i,
                            0,
                            SlotActionType.QUICK_MOVE,
                            client.player
                    );
                    trashActionCooldown = 2 + random.nextInt(3);
                    return;
                }
            }

            client.player.closeHandledScreen();
            waitingForTrashGui = false;
        } else {
            trashGuiTimeout--;
            if (trashGuiTimeout <= 0) {
                waitingForTrashGui = false;
            }
        }
    }

    private boolean shouldTrashItem(ItemStack stack) {
        Item item = stack.getItem();

        // Zostawiamy motykę, liście dębu/ciemnego dębu oraz jabłka
        if (item instanceof HoeItem) {
            return false;
        }
        if (item == Items.OAK_LEAVES || item == Items.DARK_OAK_LEAVES || item == Items.APPLE) {
            return false;
        }

        // Reszta (patyki, sadzonki itp.) leci do /kosz
        return true;
    }

    private boolean selectHoe(MinecraftClient
