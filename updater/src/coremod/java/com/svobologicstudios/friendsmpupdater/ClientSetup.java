package com.svobologicstudios.friendsmpupdater;

import com.svobologicstudios.createfriendsmp.boot.BootStatus;
import net.minecraft.client.gui.screens.TitleScreen;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.common.NeoForge;

import static com.svobologicstudios.friendsmpupdater.FriendSmpUpdater.LOG;

/** Client only: restart notice, server list and resource packs. The pack itself is synced before loading. */
final class ClientSetup {
    private static boolean screenShown;

    private ClientSetup() {}

    static void init() {
        LOG.info("[CreateFriendSMP] {}", BootStatus.summary());
        NeoForge.EVENT_BUS.addListener(ClientSetup::onScreenOpening);
    }

    private static void onScreenOpening(ScreenEvent.Opening event) {
        if (screenShown) return;
        if (event.getNewScreen() instanceof TitleScreen title) {
            screenShown = true;
            try {
                ClientExtras.addServer();
            } catch (Throwable t) {
                LOG.warn("[CreateFriendSMP] Could not add the server to the server list", t);
            }
            try {
                ClientExtras.enableResourcePacks(BootStatus.resourcePacks);
            } catch (Throwable t) {
                LOG.warn("[CreateFriendSMP] Could not enable resource packs", t);
            }
            if (BootStatus.restartNeeded) {
                event.setNewScreen(new RestartScreen(title));
            }
        }
    }
}
