package com.svobologicstudios.friendsmpupdater;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.ServerList;
import net.minecraft.server.packs.repository.PackRepository;
import net.neoforged.fml.loading.FMLPaths;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Properties;
import java.util.Set;

/** Server list entry and resource pack switching, done once the title screen opens. */
final class ClientExtras {
    static final String DEFAULT_SERVER_NAME = "Create FriendSMP";
    static final String DEFAULT_SERVER_IP = "116.202.49.157:50181";
    static final String DEFAULT_TEST_NAME = "FriendSMP – Test Server";
    static final String DEFAULT_TEST_IP = "5.9.123.120:50064";

    private ClientExtras() {}

    private static Path dataDir() {
        return FMLPaths.CONFIGDIR.get().resolve("friendsmp-updater");
    }

    private static Properties config() {
        Properties p = new Properties();
        Path file = dataDir().resolve("config.properties");
        if (Files.exists(file)) {
            try (InputStream in = Files.newInputStream(file)) {
                p.load(in);
            } catch (IOException ignored) {
            }
        }
        return p;
    }

    /**
     * Adds the pack's servers to the multiplayer list. The list comes from the pack on GitHub
     * (config/friendsmp-updater/servers.txt, one "Name|address" per line), so servers can change
     * without a new jar. Servers the player added themselves are never touched; a server we added
     * earlier that is no longer in the list is removed.
     */
    static void addServer() throws IOException {
        Properties cfg = config();
        if (!Boolean.parseBoolean(cfg.getProperty("add-server", "true"))) return;

        Map<String, String> wanted = new LinkedHashMap<>();
        Path listFile = dataDir().resolve("servers.txt");
        if (Files.exists(listFile)) {
            for (String line : Files.readAllLines(listFile, StandardCharsets.UTF_8)) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int bar = line.indexOf('|');
                if (bar <= 0) continue;
                wanted.put(line.substring(0, bar).trim(), line.substring(bar + 1).trim());
            }
        }
        if (wanted.isEmpty()) {
            wanted.put(DEFAULT_SERVER_NAME, DEFAULT_SERVER_IP);
            wanted.put(DEFAULT_TEST_NAME, DEFAULT_TEST_IP);
        }

        Path addedFile = dataDir().resolve("servers-added.txt");
        Set<String> addedBefore = new LinkedHashSet<>();
        if (Files.exists(addedFile)) addedBefore.addAll(Files.readAllLines(addedFile, StandardCharsets.UTF_8));
        addedBefore.add(DEFAULT_SERVER_NAME); // 1.x and 2.0 added this one

        ServerList list = new ServerList(Minecraft.getInstance());
        list.load();
        boolean changed = false;

        // Remove servers we added earlier that are no longer in the pack.
        for (int i = list.size() - 1; i >= 0; i--) {
            ServerData d = list.get(i);
            if (addedBefore.contains(d.name) && !wanted.containsKey(d.name)) {
                list.remove(d);
                changed = true;
                FriendSmpUpdater.LOG.info("[CreateFriendSMP] Removed old server {} from the list", d.name);
            }
        }

        for (Map.Entry<String, String> e : wanted.entrySet()) {
            String name = e.getKey();
            String ip = e.getValue();
            ServerData found = null;
            for (int i = 0; i < list.size(); i++) {
                ServerData d = list.get(i);
                if (d.name.equals(name) || d.ip.equalsIgnoreCase(ip)) {
                    found = d;
                    break;
                }
            }
            if (found == null) {
                list.add(new ServerData(name, ip, ServerData.Type.OTHER), false);
                changed = true;
                FriendSmpUpdater.LOG.info("[CreateFriendSMP] Added {} ({}) to the server list", name, ip);
            } else if (found.name.equals(name) && !found.ip.equalsIgnoreCase(ip)) {
                found.ip = ip; // our entry, new address
                changed = true;
                FriendSmpUpdater.LOG.info("[CreateFriendSMP] Updated {} to {}", name, ip);
            }
        }
        if (changed) list.save();
        Files.createDirectories(addedFile.getParent());
        Files.write(addedFile, wanted.keySet(), StandardCharsets.UTF_8);
    }

    /**
     * Turns on pack resource packs the first time they appear. A pack the player turns off later
     * stays off, because we remember which ones we already turned on.
     */
    static void enableResourcePacks(List<String> files) throws IOException {
        if (files == null || files.isEmpty()) return;
        if (!Boolean.parseBoolean(config().getProperty("enable-resource-packs", "true"))) return;

        Path doneFile = dataDir().resolve("enabled-resourcepacks.txt");
        Set<String> done = new LinkedHashSet<>();
        if (Files.exists(doneFile)) done.addAll(Files.readAllLines(doneFile, StandardCharsets.UTF_8));

        Minecraft mc = Minecraft.getInstance();
        PackRepository repo = mc.getResourcePackRepository();
        repo.reload();
        List<String> selected = new ArrayList<>(repo.getSelectedIds());
        boolean changed = false;
        for (String file : files) {
            if (done.contains(file)) continue;
            String id = "file/" + file;
            if (!repo.getAvailableIds().contains(id)) continue;
            if (!selected.contains(id)) {
                selected.add(id); // end of the list = highest priority
                changed = true;
            }
            done.add(file);
        }
        Files.createDirectories(doneFile.getParent());
        Files.write(doneFile, done, StandardCharsets.UTF_8);
        if (changed) {
            repo.setSelected(selected);
            mc.options.updateResourcePacks(repo);
            FriendSmpUpdater.LOG.info("[FriendSMP Updater] Enabled resource packs: {}", selected);
        }
    }
}
