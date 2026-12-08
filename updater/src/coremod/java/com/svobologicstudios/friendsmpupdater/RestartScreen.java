package com.svobologicstudios.friendsmpupdater;

import com.svobologicstudios.createfriendsmp.boot.BootStatus;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Only shown when CreateFriendSMP updated itself (or Windows kept a file locked). */
public final class RestartScreen extends Screen {
    private final Screen next;

    public RestartScreen(Screen next) {
        super(Component.literal("CreateFriendSMP was updated"));
        this.next = next;
    }

    @Override
    protected void init() {
        int cx = this.width / 2;
        int y = this.height / 2 + 30;
        addRenderableWidget(Button.builder(Component.literal("Quit Minecraft"), b -> this.minecraft.stop())
                .bounds(cx - 155, y, 150, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Continue anyway"), b -> this.minecraft.setScreen(next))
                .bounds(cx + 5, y, 150, 20).build());
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        super.render(g, mouseX, mouseY, partialTick);
        int cx = this.width / 2;
        int y = this.height / 2 - 40;
        g.drawCenteredString(this.font, this.title, cx, y, 0xFFAA00);
        y += 20;
        g.drawCenteredString(this.font, Component.literal(
                "Please restart Minecraft once to finish the update."), cx, y, 0xFFFFFF);
        if (BootStatus.error != null) {
            y += 14;
            g.drawCenteredString(this.font, Component.literal("Problem: " + BootStatus.error), cx, y, 0xFF5555);
        }
    }

    @Override
    public boolean shouldCloseOnEsc() {
        return false;
    }
}
