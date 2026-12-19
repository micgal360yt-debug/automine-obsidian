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

    private static KeyBinding toggleKey, guiKey, panicKey;
    private static boolean enabled = false;
    private static int targetStacks = 9;
    private static int waitAfterHomeSec = 4;
    private static boolean autoRepair = true;
    private static int repairMinutes = 20;
    private static int repairTimerTicks = 0;
    private static String statusText = "Wyłączony";
    private static String portalStatus = "Nie wykryto";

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
        if (client.options != null) client.options.forwardKey.setPressed(false);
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
                if (client.world.getRegistryKey() == World.NETHER) { client.options.forwardKey.setPressed(false); setState(State.MINE_NETHER); return; }
                BlockPos portal = findNearestBlock(client, Blocks.NETHER_PORTAL, 16);
                if (portal != null) { lookAt(client, Vec3d.ofCenter(portal)); client.options.forwardKey.setPressed(true); }
                else if (stateTicks > 100) { client.options.forwardKey.setPressed(false); setState(State.FIND_PORTAL); }
            }
            case MINE_NETHER -> {
                statusText = "Kopanie (" + (obsCount / 64) + "/" + targetStacks + " st.)";
                if (obsCount >= targetStacks * 64) { client.options.forwardKey.setPressed(false); setState(State.SEND_HOME); return; }
                if (client.world.getRegistryKey() != World.NETHER) { client.options.forwardKey.setPressed(false); setState(State.FIND_PORTAL); return; }
                BlockPos obs = findNearestBlock(client, Blocks.OBSIDIAN, 5);
                if (obs != null) {
                    selectPickaxe(client);
                    lookAt(client, Vec3d.ofCenter(obs));
                    client.interactionManager.updateBlockBreakingProgress(obs, Direction.UP);
                    client.player.swingHand(Hand.MAIN_HAND);
                } else {
                    BlockPos far = findNearestBlock(client, Blocks.OBSIDIAN, 12);
                    if (far != null) { lookAt(client, Vec3d.ofCenter(far)); client.options.forwardKey.setPressed(true); }
                    else { client.options.forwardKey.setPressed(false); setState(State.COLLECT); }
                }
            }
            case COLLECT -> { statusText = "Zbieranie dropu"; if (stateTicks >= 30) setState(State.SEND_HOME); }
            case SEND_HOME -> { statusText = "Komenda /home"; client.options.forwardKey.setPressed(false); client.player.networkHandler.sendChatCommand("home"); setState(State.CLICK_HOME); }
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
            this.addDrawableChild(ButtonWidget.builder(Text.literal("Wyzeruj licznik"), b -> repairTimerTicks = 0).dimensions(cx + 3, top + 56, 122, 20).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal(targetStacks + " stacków"), b -> { targetStacks = (targetStacks % 36) + 1; b.setMessage(Text.literal(targetStacks + " stacków")); }).dimensions(cx + 50, top + 92, 75, 18).build());
            this.addDrawableChild(ButtonWidget.builder(Text.literal(waitAfterHomeSec + " s"), b -> { waitAfterHomeSec = (waitAfterHomeSec % 10) + 1; b.setMessage(Text.literal(waitAfterHomeSec + " s")); }).dimensions(cx + 75, top + 115, 50, 18).build());
            this.addDrawableChild(ButtonWidget.builder(Text.literal(autoRepair ? "§aTAK" : "§cNIE"), b -> { autoRepair = !autoRepair; b.setMessage(Text.literal(autoRepair ? "§aTAK" : "§cNIE")); }).dimensions(cx + 75, top + 138, 50, 18).build());
            this.addDrawableChild(ButtonWidget.builder(Text.literal(repairMinutes + " min"), b -> { repairMinutes = (repairMinutes >= 30) ? 5 : repairMinutes + 5; b.setMessage(Text.literal(repairMinutes + " min")); }).dimensions(cx + 65, top + 161, 60, 18).build());
        }

        @Override
        public void render(DrawContext ctx, int mx, int my, float delta) {
            int cx = this.width / 2, top = this.height / 2 - 115;
            ctx.fill(cx - 138, top - 6, cx + 138, top + 235, 0xCC121417);
            ctx.drawTextWithShadow(this.textRenderer, "§f§lObsBot", cx - 125, top + 10, 0xFFFFFF);
            ctx.drawTextWithShadow(this.textRenderer, enabled ? "§a● Włączony" : "§7● Wyłączony", cx + 52, top + 10, 0xFFFFFF);

            ctx.drawTextWithShadow(this.textRenderer, "§7Wyrzucanie na leje", cx - 125, top + 97, 0xCCCCCC);
            ctx.drawTextWithShadow(this.textRenderer, "§7Czekanie po /home", cx - 125, top + 120, 0xCCCCCC);
            ctx.drawTextWithShadow(this.textRenderer, "§7Naprawiaj kilof (/repairall)", cx - 125, top + 143, 0xCCCCCC);
            ctx.drawTextWithShadow(this.textRenderer, "§7Naprawiaj co", cx - 125, top + 166, 0xCCCCCC);

            boolean hasPick = false;
            if (this.client != null && this.client.player != null) {
                ItemStack s1 = this.client.player.getInventory().getStack(0);
                hasPick = s1.isOf(Items.DIAMOND_PICKAXE) || s1.isOf(Items.NETHERITE_PICKAXE);
            }
            ctx.drawTextWithShadow(this.textRenderer, hasPick ? "§aKilof w slocie 1: OK" : "§cWłóż diamentowy/netherytowy kilof do slotu 1!", cx - 125, top + 190, 0xFFFFFF);
            ctx.drawTextWithShadow(this.textRenderer, "§aPortal: §f" + portalStatus, cx - 125, top + 203, 0xFFFFFF);
            ctx.drawTextWithShadow(this.textRenderer, "§7Etap: §f" + statusText + "  §8|  §7J stop", cx - 125, top + 216, 0xAAAAAA);
            super.render(ctx, mx, my, delta);
        }
    }
}
