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
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.lwjgl.glfw.GLFW;

public class AutoMineClient implements ClientModInitializer {

    private static KeyBinding toggleKey, guiKey, panicKey;
    private static boolean enabled = false;
    private static int targetStacks = 9;
    private static int waitAfterHomeSec = 4;
    private static boolean autoRepair = true;
    private static int repairMinutes = 20;
    private static int repairTimerTicks = 0;
    private static String statusText = "Wyłączony";
    private static String portalStatus = "Nie wykryto";
    private static BlockPos currentTarget = null;
    private static int miningTicks = 0;

    private enum State { INITIAL_DROP, FIND_PORTAL, ENTER_PORTAL, MINE_NETHER, COLLECT, SEND_HOME, CLICK_HOME, DROP_HOPPERS }
    private static State currentState = State.INITIAL_DROP;
    private static int stateTicks = 0;

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding("key.automine.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_R, KeyBinding.Category.MISC));
        guiKey = KeyBindingHelper.registerKeyBinding(new KeyBinding("key.automine.gui", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_RIGHT_SHIFT, KeyBinding.Category.MISC));
        panicKey = KeyBindingHelper.registerKeyBinding(new KeyBinding("key.automine.panic", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_J, KeyBinding.Category.MISC));

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.player == null || client.world == null) return;
            while (toggleKey.wasPressed()) setEnabled(client, !enabled);
            while (panicKey.wasPressed()) setEnabled(client, false);
            while (guiKey.wasPressed()) client.setScreen(new ObsBotScreen());
            if (!enabled) return;
            if (autoRepair && ++repairTimerTicks >= repairMinutes * 60 * 20) {
                repairTimerTicks = 0;
                client.player.networkHandler.sendChatCommand("repairall");
            }
            runBotLogic(client);
        });
    }

    private static void setEnabled(MinecraftClient client, boolean state) {
        enabled = state;
        currentState = State.INITIAL_DROP;
        stateTicks = 0;
        currentTarget = null;
        miningTicks = 0;
        if (client.options != null) {
            client.options.forwardKey.setPressed(false);
            client.options.attackKey.setPressed(false);
        }
        statusText = enabled ? "Szukanie portalu" : "Wyłączony";
        if (client.player != null) client.player.sendMessage(Text.literal("§6[ObsBot] §fStatus: " + (enabled ? "§aWłączony" : "§cWyłączony")), true);
    }
    private void runBotLogic(MinecraftClient client) {
        stateTicks++;
        int obsCount = countObsidian(client);
        switch (currentState) {
            case INITIAL_DROP -> {
                statusText = "Wyrzucanie na leje";
                if (obsCount > 0 && client.world.getRegistryKey() != World.NETHER) dropObsidianStep(client);
                else setState(State.FIND_PORTAL);
            }
            case FIND_PORTAL -> {
                statusText = "Wchodzenie do portalu";
                if (obsCount >= targetStacks * 64) { setState(State.SEND_HOME); return; }
                if (client.world.getRegistryKey() == World.NETHER) { setState(State.MINE_NETHER); return; }
                BlockPos portal = findNearestBlock(client, Blocks.NETHER_PORTAL, 16);
                if (portal != null) {
                    portalStatus = portal.getX() + ", " + portal.getY() + ", " + portal.getZ();
                    lookAt(client, Vec3d.ofCenter(portal));
                    client.options.forwardKey.setPressed(true);
                    setState(State.ENTER_PORTAL);
                }
            }
            case ENTER_PORTAL -> {
                if (client.world.getRegistryKey() == World.NETHER) {
                    client.options.forwardKey.setPressed(false);
                    currentTarget = null;
                    setState(State.MINE_NETHER);
                    return;
                }
                BlockPos portal = findNearestBlock(client, Blocks.NETHER_PORTAL, 16);
                if (portal != null) { lookAt(client, Vec3d.ofCenter(portal)); client.options.forwardKey.setPressed(true); }
                else if (stateTicks > 100) { client.options.forwardKey.setPressed(false); setState(State.FIND_PORTAL); }
            }
            case MINE_NETHER -> {
                statusText = "Kopanie (" + (obsCount / 64) + "/" + targetStacks + " st.)";
                if (obsCount >= targetStacks * 64) { stopMining(client); setState(State.SEND_HOME); return; }
                if (client.world.getRegistryKey() != World.NETHER) { stopMining(client); setState(State.FIND_PORTAL); return; }

                // Czeka 10 ticków (0.5s) po załadowaniu Netheru na zaktualizowanie bloków portalu
                if (stateTicks < 10) return;

                if (currentTarget == null || !client.world.getBlockState(currentTarget).isOf(Blocks.OBSIDIAN) || miningTicks > 120) {
                    currentTarget = findBestObsidian(client, 6);
                    miningTicks = 0;
                    if (client.interactionManager != null) client.interactionManager.cancelBlockBreaking();
                }

                if (currentTarget != null) {
                    double distSq = Vec3d.ofCenter(currentTarget).squaredDistanceTo(client.player.getEyePos());
                    if (distSq > 20.25) { // > 4.5 kratki: podejdź bliżej
                        client.options.attackKey.setPressed(false);
                        lookAt(client, Vec3d.ofCenter(currentTarget));
                        client.options.forwardKey.setPressed(true);
                    } else {
                        client.options.forwardKey.setPressed(false);
                        selectPickaxe(client);
                        lookAt(client, Vec3d.ofCenter(currentTarget));
                        Direction side = Direction.UP;
                        if (client.crosshairTarget instanceof BlockHitResult bhr && bhr.getType() == HitResult.Type.BLOCK) side = bhr.getSide();
                        client.options.attackKey.setPressed(true);
                        client.interactionManager.updateBlockBreakingProgress(currentTarget, side);
                        client.player.swingHand(Hand.MAIN_HAND);
                        miningTicks++;
                    }
                } else {
                    BlockPos far = findNearestBlock(client, Blocks.OBSIDIAN, 14);
                    if (far != null) {
                        client.options.attackKey.setPressed(false);
                        lookAt(client, Vec3d.ofCenter(far));
                        client.options.forwardKey.setPressed(true);
                    } else {
                        stopMining(client);
                        setState(State.COLLECT);
                    }
                }
            }
            case COLLECT -> { statusText = "Zbieranie dropu"; if (stateTicks >= 35) setState(State.SEND_HOME); }
            case SEND_HOME -> { statusText = "Komenda /home"; stopMining(client); client.player.networkHandler.sendChatCommand("home"); setState(State.CLICK_HOME); }
            case CLICK_HOME -> {
                if (client.currentScreen instanceof HandledScreen<?> screen) {
                    for (Slot slot : screen.getScreenHandler().slots) {
                        if (slot.inventory != client.player.getInventory() && slot.hasStack()) {
                            ItemStack st = slot.getStack();
                            if (st.isOf(Items.OBSIDIAN) || st.getName().getString().toLowerCase().contains("home")) {
                                client.interactionManager.clickSlot(screen.getScreenHandler().syncId, slot.id, 0, SlotActionType.PICKUP, client.player);
                                setState(State.DROP_HOPPERS);
                                return;
                            }
                        }
                    }
                }
                if (stateTicks > 60 && client.currentScreen == null) setState(State.DROP_HOPPERS);
            }
            case DROP_HOPPERS -> {
                statusText = "Wyrzucanie (" + waitAfterHomeSec + "s)";
                if (stateTicks < waitAfterHomeSec * 20) return;
                if (obsCount > 0) dropObsidianStep(client);
                else setState(State.FIND_PORTAL);
            }
        }
    }

    private void stopMining(MinecraftClient client) {
        client.options.forwardKey.setPressed(false);
        client.options.attackKey.setPressed(false);
        currentTarget = null;
        miningTicks = 0;
    }

    private void dropObsidianStep(MinecraftClient client) {
        if (client.currentScreen != null) { client.player.closeHandledScreen(); return; }
        client.player.setPitch(90.0f);
        for (int i = 0; i < 9; i++) {
            if (client.player.getInventory().getStack(i).isOf(Items.OBSIDIAN)) { client.player.getInventory().setSelectedSlot(i); client.player.dropSelectedItem(true); return; }
        }
        for (int i = 9; i < 36; i++) {
            if (client.player.getInventory().getStack(i).isOf(Items.OBSIDIAN)) { client.interactionManager.clickSlot(client.player.playerScreenHandler.syncId, i, 1, SlotActionType.THROW, client.player); return; }
        }
    }

    private static int countObsidian(MinecraftClient client) {
        int c = 0;
        for (int i = 0; i < 36; i++) { ItemStack s = client.player.getInventory().getStack(i); if (s.isOf(Items.OBSIDIAN)) c += s.getCount(); }
        return c;
    }

    private void selectPickaxe(MinecraftClient client) {
        for (int i = 0; i < 9; i++) { ItemStack s = client.player.getInventory().getStack(i); if (s.isOf(Items.NETHERITE_PICKAXE) || s.isOf(Items.DIAMOND_PICKAXE)) { client.player.getInventory().setSelectedSlot(i); return; } }
    }

    private static BlockPos findBestObsidian(MinecraftClient client, int r) {
        Vec3d eyes = client.player.getEyePos();
        BlockPos p = client.player.getBlockPos(), best = null;
        double min = Double.MAX_VALUE;
        for (int x = -r; x <= r; x++) for (int y = -r; y <= r; y++) for (int z = -r; z <= r; z++) {
            BlockPos pos = p.add(x, y, z);
            if (client.world.getBlockState(pos).isOf(Blocks.OBSIDIAN)) {
                double d = Vec3d.ofCenter(pos).squaredDistanceTo(eyes);
                if (d < min) { min = d; best = pos; }
            }
        }
        return best;
    }

    private static BlockPos findNearestBlock(MinecraftClient client, Block target, int r) {
        BlockPos p = client.player.getBlockPos(), best = null;
        double min = Double.MAX_VALUE;
        for (int x = -r; x <= r; x++) for (int y = -r; y <= r; y++) for (int z = -r; z <= r; z++) {
            BlockPos pos = p.add(x, y, z);
            if (client.world.getBlockState(pos).isOf(target)) { double d = pos.getSquaredDistance(p); if (d < min) { min = d; best = pos; } }
        }
        return best;
    }

    private void lookAt(MinecraftClient client, Vec3d t) {
        Vec3d e = client.player.getEyePos();
        double dx = t.x - e.x, dy = t.y - e.y, dz = t.z - e.z;
        client.player.setYaw((float) (MathHelper.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f);
        client.player.setPitch((float) (-(MathHelper.atan2(dy, Math.sqrt(dx * dx + dz * dz)) * (180.0 / Math.PI))));
    }

    private void setState(State s) { currentState = s; stateTicks = 0; }

    public static class ObsBotScreen extends Screen {
        protected ObsBotScreen() { super(Text.literal("ObsBot")); }

        @Override
        protected void init() {
            int cx = this.width / 2, top = this.height / 2 - 115;
            this.addDrawableChild(ButtonWidget.builder(Text.literal(enabled ? "§c§lStop" : "§a§lStart"), b -> { setEnabled(this.client, !enabled); this.clearAndInit(); }).dimensions(cx - 125, top + 32, 250, 20).build());
            this.addDrawableChild(ButtonWidget.builder(Text.literal("Wykryj portal"), b -> {
                if (this.client != null && this.client.player != null) {
                    BlockPos p = findNearestBlock(this.client, Blocks.NETHER_PORTAL, 16);
                    portalStatus = (p != null) ? "OK (" + p.getX() + "," + p.getZ() + ")" : "Brak w pobliżu";
                }
            }).dimensions(cx - 125, top + 56, 122, 20).build());
