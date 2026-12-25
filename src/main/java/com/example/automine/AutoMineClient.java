package com.example.automine;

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
                KeyBinding.Category.MISC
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

    private boolean selectHoe(MinecraftClient client) {
        if (client.player.getMainHandStack().getItem() instanceof HoeItem) {
            return true;
        }
        for (int i = 0; i < 9; i++) {
            if (client.player.getInventory().getStack(i).getItem() instanceof HoeItem) {
                client.player.getInventory().setSelectedSlot(i);
                return true;
            }
        }
        return false;
    }

    private boolean isValidLeaf(MinecraftClient client, BlockPos pos) {
        if (client.player.getEyePos().distanceTo(Vec3d.ofCenter(pos)) > MAX_REACH) {
            return false;
        }
        Block block = client.world.getBlockState(pos).getBlock();
        return block == Blocks.OAK_LEAVES || block == Blocks.DARK_OAK_LEAVES;
    }

    private BlockPos findNearestLeaf(MinecraftClient client) {
        BlockPos playerPos = client.player.getBlockPos();
        Vec3d eyePos = client.player.getEyePos();
        BlockPos bestPos = null;
        double bestDist = Double.MAX_VALUE;
        int r = (int) Math.ceil(MAX_REACH);

        for (int x = -r; x <= r; x++) {
            for (int y = -r; y <= r; y++) {
                for (int z = -r; z <= r; z++) {
                    BlockPos pos = playerPos.add(x, y, z);
                    Block block = client.world.getBlockState(pos).getBlock();
                    if (block == Blocks.OAK_LEAVES || block == Blocks.DARK_OAK_LEAVES) {
                        double dist = eyePos.distanceTo(Vec3d.ofCenter(pos));
                        if (dist <= MAX_REACH && dist < bestDist) {
                            bestDist = dist;
                            bestPos = pos;
                        }
                    }
                }
            }
        }
        return bestPos;
    }

    private boolean rotateSmoothlyTowards(MinecraftClient client, Vec3d target) {
        Vec3d eyePos = client.player.getEyePos();
        double dx = target.x - eyePos.x;
        double dy = target.y - eyePos.y;
        double dz = target.z - eyePos.z;
        double distXZ = Math.sqrt(dx * dx + dz * dz);

        float targetYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float targetPitch = (float) -Math.toDegrees(Math.atan2(dy, distXZ));

        targetYaw += (random.nextFloat() - 0.5f) * 1.2f;
        targetPitch += (random.nextFloat() - 0.5f) * 1.2f;

        float currentYaw = client.player.getYaw();
        float currentPitch = client.player.getPitch();

        float diffYaw = MathHelper.wrapDegrees(targetYaw - currentYaw);
        float diffPitch = targetPitch - currentPitch;

        float maxStep = 12.0f + random.nextFloat() * 6.0f;
        float stepYaw = MathHelper.clamp(diffYaw, -maxStep, maxStep);
        float stepPitch = MathHelper.clamp(diffPitch, -maxStep, maxStep);

        client.player.setYaw(currentYaw + stepYaw);
        client.player.setPitch(MathHelper.clamp(currentPitch + stepPitch, -90.0f, 90.0f));

        return Math.abs(diffYaw) < 10.0f && Math.abs(diffPitch) < 10.0f;
    }

    private Direction getClosestSide(MinecraftClient client, BlockPos pos) {
        Vec3d eye = client.player.getEyePos();
        Vec3d center = Vec3d.ofCenter(pos);
        Vec3d diff = eye.subtract(center);
        return Direction.getFacing(diff.x, diff.y, diff.z);
    }

    private void sendCommand(MinecraftClient client, String command) {
        if (client.player.networkHandler != null) {
            client.player.networkHandler.sendChatCommand(command);
        }
    }
}
