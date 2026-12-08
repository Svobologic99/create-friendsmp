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

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Runs before mods load: syncs the pack from GitHub into .createfriendsmp/mods, checks it for
 * errors, and tells NeoForge to load the mods from there plus the in-game part of CreateFriendSMP.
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
            pipeline.addIssue(ModLoadingIssue.warning("CreateFriendSMP could not fully update the modpack: " + clean(BootStatus.error)));
        }

        if (sync.blockedInMods()) {
            // Old jars in mods/ are still locked: loading the pack too would load mods twice.
            BootStatus.restartNeeded = true;
            pipeline.addIssue(ModLoadingIssue.warning(
                    "CreateFriendSMP finished installing. Please close and restart Minecraft once."));
            return;
        }

        // The in-game part (server list, resource packs, required on the server).
        Path core = null;
        try (InputStream in = BootLocator.class.getResourceAsStream("/createfriendsmp-core.embedded")) {
            if (in != null) {
                core = gameDir.resolve(PackSync.STORE).resolve("core").resolve("createfriendsmp-core.jar");
                Files.createDirectories(core.getParent());
                Files.copy(in, core, StandardCopyOption.REPLACE_EXISTING);
                pipeline.addPath(core, ModFileDiscoveryAttributes.DEFAULT, IncompatibleFileReporting.ERROR);
            } else {
                PackSync.LOG.error("[CreateFriendSMP] Embedded core mod missing");
            }
        } catch (Exception e) {
            PackSync.LOG.error("[CreateFriendSMP] Could not load the core mod", e);
        }

        if (sync.earlyChanged()) {
            // Mods like Sodium were just put into mods/; NeoForge only sees them after a restart.
            // Loading the rest now would fail (e.g. Sodium Extra without Sodium), so wait for the restart.
            BootStatus.restartNeeded = true;
            pipeline.addIssue(ModLoadingIssue.warning(
                    "CreateFriendSMP installed mods that must load early, like Sodium. Please close and restart Minecraft once."));
            return;
        }

        // Look for errors before loading: required mods that are missing.
        List<Path> storeJars = jars(sync.modsStore(), false);
        List<Path> modsJars = jars(gameDir.resolve("mods"), true);
        List<Path> toCheck = new ArrayList<>(storeJars);
        toCheck.addAll(modsJars);
        Map<Path, List<String>> missing = DependencyCheck.missing(toCheck, core != null ? List.of(core) : List.of(), server);

        List<String> problems = new ArrayList<>();
        for (Path jar : storeJars) {
            List<String> miss = missing.get(jar);
            if (miss != null) {
                problems.addAll(miss);
                if (!server && sync.isClientOnly(jar.getFileName().toString())) {
                    // Client-only extras (graphics etc.) can be left out safely, so the game still starts.
                    PackSync.LOG.warn("[CreateFriendSMP] Not loading {} this time: {}", jar.getFileName(), miss);
                    problems.add("left out " + jar.getFileName() + " so the game can start");
                    continue;
                }
            }
            pipeline.addPath(jar, ModFileDiscoveryAttributes.DEFAULT, IncompatibleFileReporting.WARN_ON_KNOWN_INCOMPATIBILITY);
        }
        for (Path jar : modsJars) {
            List<String> miss = missing.get(jar);
            if (miss != null) problems.addAll(miss);
        }

        Path problemsFile = gameDir.resolve(PackSync.STORE).resolve("problems.txt");
        try {
            if (problems.isEmpty()) {
                Files.deleteIfExists(problemsFile);
            } else {
                Files.write(problemsFile, problems, StandardCharsets.UTF_8);
                PackSync.LOG.warn("[CreateFriendSMP] Problems found: {}", problems);
                BootStatus.error = "missing mods: " + String.join(", ", problems);
                pipeline.addIssue(ModLoadingIssue.warning("CreateFriendSMP found problems: " + clean(String.join(", ", problems))
                        + ". The modpack fixes this on GitHub automatically; restart later if the game does not start."));
            }
        } catch (IOException ignored) {
        }
    }

    private static List<Path> jars(Path dir, boolean skipUpdater) {
        List<Path> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) return out;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.jar")) {
            for (Path p : ds) {
                if (skipUpdater && PackSync.isUpdaterName(p.getFileName().toString())) continue;
                out.add(p);
            }
        } catch (IOException ignored) {
        }
        return out;
    }

    /** Issue texts go through MessageFormat: no quotes or braces. */
    private static String clean(String s) {
        return s.replace("'", "").replace("{", "(").replace("}", ")");
    }

    @Override
    public String toString() {
        return "createfriendsmp";
    }
}
