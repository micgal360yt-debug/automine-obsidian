        for (int x = -radius; x <= radius; x++) {
            for (int y = -radius; y <= radius; y++) {
                for (int z = -radius; z <= radius; z++) {
                    BlockPos pos = playerPos.add(x, y, z);
                    if (client.world.getBlockState(pos).isOf(target)) {
                        double d = pos.getSquaredDistance(playerPos);
                        if (d < minDist) {
                            minDist = d;
                            nearest = pos;
                        }
                    }
                }
            }
        }
        return nearest;
    }

    private void lookAt(MinecraftClient client, Vec3d target) {
        Vec3d eyes = client.player.getEyePos();
        double dx = target.x - eyes.x;
        double dy = target.y - eyes.y;
        double dz = target.z - eyes.z;
        double distXZ = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (MathHelper.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0f;
        float pitch = (float) (-(MathHelper.atan2(dy, distXZ) * (180.0 / Math.PI)));
        client.player.setYaw(yaw);
        client.player.setPitch(pitch);
    }

    public static class AutoMineConfigScreen extends Screen {
        protected AutoMineConfigScreen() {
            super(Text.literal("Ustawienia AutoMine"));
        }

        @Override
        protected void init() {
            int centerX = this.width / 2;
            int centerY = this.height / 2;

            this.addDrawableChild(ButtonWidget.builder(Text.literal("-1 Stak"), btn -> {
                if (targetStacks > 1) targetStacks--;
            }).dimensions(centerX - 110, centerY - 10, 60, 20).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("+1 Stak"), btn -> {
                if (targetStacks < 36) targetStacks++;
            }).dimensions(centerX + 50, centerY - 10, 60, 20).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Zamknij"), btn -> this.close())
                    .dimensions(centerX - 50, centerY + 30, 100, 20).build());
        }

        @Override
        public void render(DrawContext context, int mouseX, int mouseY, float delta) {
            super.render(context, mouseX, mouseY, delta);
            context.drawCenteredTextWithShadow(this.textRenderer, "§6AutoMine - Konfiguracja", this.width / 2, this.height / 2 - 45, 0xFFFFFF);
            context.drawCenteredTextWithShadow(this.textRenderer, "Wyrzucaj co: §a" + targetStacks + " stak(ów)", this.width / 2, this.height / 2 - 5, 0xFFFFFF);
        }
    }
}
