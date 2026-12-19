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
    private static int stageTimeoutTicks = 220;

    private static Stage stage = Stage.IDLE;
    private static int round = 1;
    private static int collectedObsidian = 0;
    private static long startTimeMs = 0L;
    private static int stageTicks = 0;
    private static int actionCooldown = 0;
    private static int swapCooldown = 0;
    private static int jumpHoldTicks = 0;
    private static int jumpCooldown = 0;
    private static boolean eating = false;
    private static int previousSlot = -1;
    private static boolean homeSentInNether = false;
    private static RegistryKey<World> lastWorldKey = null;
    private static Vec3d lastPlayerPos = null;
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
            jumpCooldown = 0;
        } else {
            stopMovement(client);
            stopEating(client);
            stage = Stage.IDLE;
            stageTicks = 0;
            jumpHoldTicks = 0;
            jumpCooldown = 0;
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
