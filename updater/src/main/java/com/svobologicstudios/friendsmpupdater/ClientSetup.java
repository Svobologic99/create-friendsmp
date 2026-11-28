package com.svobologicstudios.friendsmpupdater;

import net.minecraft.client.gui.screens.TitleScreen;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.common.NeoForge;

import java.nio.file.Path;

import static com.svobologicstudios.friendsmpupdater.FriendSmpUpdater.LOG;

/** Client only: modpack sync, restart screen, server list and resource packs. */
final class ClientSetup {
    private static PackSync.Result result;
    private static boolean screenShown;

    private ClientSetup() {}

    static void init(ModContainer container) {
        Path ownJar = null;
        try {
            ownJar = container.getModInfo().getOwningFile().getFile().getFilePath();
        } catch (Throwable t) {
            LOG.warn("[FriendSMP Updater] Could not find own jar", t);
        }

        long start = System.currentTimeMillis();
        try {
            result = new PackSync(FMLPaths.GAMEDIR.get(), FMLPaths.CONFIGDIR.get(), ownJar).run();
        } catch (Throwable t) {
            LOG.error("[FriendSMP Updater] Update failed", t);
            result = new PackSync.Result();
            result.error = String.valueOf(t.getMessage());
        }
        LOG.info("[FriendSMP Updater] Finished in {} ms: {}", System.currentTimeMillis() - start, result.summary());

        NeoForge.EVENT_BUS.addListener(ClientSetup::onScreenOpening);
    }

    private static void onScreenOpening(ScreenEvent.Opening event) {
        if (screenShown || result == null) return;
        if (event.getNewScreen() instanceof TitleScreen title) {
            screenShown = true;
            try {
                ClientExtras.addServer();
            } catch (Throwable t) {
                LOG.warn("[FriendSMP Updater] Could not add the server to the server list", t);
            }
            if (result.needsRestart()) {
                event.setNewScreen(new RestartScreen(result, title));
            } else {
                try {
                    ClientExtras.enableResourcePacks(result.resourcePacks);
                } catch (Throwable t) {
                    LOG.warn("[FriendSMP Updater] Could not enable resource packs", t);
                }
            }
        }
    }
}
