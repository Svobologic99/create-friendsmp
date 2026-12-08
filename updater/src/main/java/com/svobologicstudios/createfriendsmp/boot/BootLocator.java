package com.svobologicstudios.createfriendsmp.boot;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.ModLoadingIssue;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforgespi.Environment;
import net.neoforged.neoforgespi.ILaunchContext;
import net.neoforged.neoforgespi.locating.IDiscoveryPipeline;
import net.neoforged.neoforgespi.locating.IModFileCandidateLocator;
import net.neoforged.neoforgespi.locating.IncompatibleFileReporting;
import net.neoforged.neoforgespi.locating.ModFileDiscoveryAttributes;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Runs before mods load: syncs the pack from GitHub into .createfriendsmp/mods and tells NeoForge
 * to load the mods from there, plus the in-game part of CreateFriendSMP (embedded in this jar).
 */
public class BootLocator implements IModFileCandidateLocator {
    @Override
    public void findCandidates(ILaunchContext launchContext, IDiscoveryPipeline pipeline) {
        // If two CreateFriendSMP jars are present (old + new during a self-update), only run once.
        if (System.getProperty("createfriendsmp.booted") != null) return;
        System.setProperty("createfriendsmp.booted", "true");

        Path gameDir = FMLPaths.GAMEDIR.get();
        boolean server = Environment.get().getDist() == Dist.DEDICATED_SERVER;
        PackSync sync = new PackSync(gameDir, server);
        long start = System.currentTimeMillis();
        try {
            sync.run();
        } catch (Throwable t) {
            PackSync.LOG.error("[CreateFriendSMP] Pack update failed, using the mods already downloaded", t);
            BootStatus.error = String.valueOf(t.getMessage());
        }
        PackSync.LOG.info("[CreateFriendSMP] Pack sync finished in {} ms: {}",
                System.currentTimeMillis() - start, BootStatus.summary());
        if (BootStatus.error != null) {
            pipeline.addIssue(ModLoadingIssue.warning("CreateFriendSMP could not fully update the modpack: " + BootStatus.error));
        }

        if (sync.blockedInMods()) {
            // Old jars in mods/ are still locked: loading the pack too would load mods twice.
            // They are deleted after the game closes; the next start is clean.
            BootStatus.restartNeeded = true;
            pipeline.addIssue(ModLoadingIssue.warning(
                    "CreateFriendSMP finished installing. Please close and restart Minecraft once."));
            return;
        }

        // The in-game part (server list, resource packs, "required on the server").
        try (InputStream in = BootLocator.class.getResourceAsStream("/createfriendsmp-core.embedded")) {
            if (in != null) {
                Path core = gameDir.resolve(PackSync.STORE).resolve("core").resolve("createfriendsmp-core.jar");
                Files.createDirectories(core.getParent());
                Files.copy(in, core, StandardCopyOption.REPLACE_EXISTING);
                pipeline.addPath(core, ModFileDiscoveryAttributes.DEFAULT, IncompatibleFileReporting.ERROR);
            } else {
                PackSync.LOG.error("[CreateFriendSMP] Embedded core mod missing");
            }
        } catch (Exception e) {
            PackSync.LOG.error("[CreateFriendSMP] Could not load the core mod", e);
        }

        // All pack mods.
        Path store = sync.modsStore();
        if (Files.isDirectory(store)) {
            IModFileCandidateLocator.forFolder(store.toFile(), "").findCandidates(launchContext, pipeline);
        }
    }

    @Override
    public String toString() {
        return "createfriendsmp";
    }
}
