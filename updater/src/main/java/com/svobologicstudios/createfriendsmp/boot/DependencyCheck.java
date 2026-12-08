package com.svobologicstudios.createfriendsmp.boot;

import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.toml.TomlParser;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * Looks for errors before NeoForge loads anything: reads every mod's neoforge.mods.toml
 * (including jar-in-jar mods) and finds required dependencies that are missing.
 */
final class DependencyCheck {
    private static final Set<String> BUILT_IN = Set.of("minecraft", "neoforge", "forge", "javafml", "fml");

    private DependencyCheck() {}

    private record Mod(Set<String> ids, List<String[]> required) {}

    /** For each jar in {@code toCheck}: the required mod ids it is missing. Empty map = no problems. */
    static Map<Path, List<String>> missing(List<Path> toCheck, List<Path> alsoPresent, boolean server) {
        Map<Path, Mod> mods = new LinkedHashMap<>();
        Set<String> present = new HashSet<>(BUILT_IN);
        for (Path p : toCheck) {
            Mod m = read(p, server);
            mods.put(p, m);
            present.addAll(m.ids());
        }
        for (Path p : alsoPresent) present.addAll(read(p, server).ids());

        Map<Path, List<String>> result = new LinkedHashMap<>();
        for (Map.Entry<Path, Mod> e : mods.entrySet()) {
            List<String> miss = new ArrayList<>();
            for (String[] dep : e.getValue().required()) {
                if (!present.contains(dep[1])) miss.add(dep[0] + " needs " + dep[1]);
            }
            if (!miss.isEmpty()) result.put(e.getKey(), miss);
        }
        return result;
    }

    private static Mod read(Path jar, boolean server) {
        Set<String> ids = new HashSet<>();
        List<String[]> required = new ArrayList<>();
        try (ZipFile zip = new ZipFile(jar.toFile())) {
            ZipEntry toml = zip.getEntry("META-INF/neoforge.mods.toml");
            if (toml != null) {
                try (InputStream in = zip.getInputStream(toml)) {
                    parse(in.readAllBytes(), ids, required, server);
                }
            }
            Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                ZipEntry ze = en.nextElement();
                if (ze.getName().startsWith("META-INF/jarjar/") && ze.getName().endsWith(".jar")) {
                    try (InputStream in = zip.getInputStream(ze)) {
                        readNested(in.readAllBytes(), ids, required, server, 0);
                    }
                }
            }
        } catch (Exception e) {
            PackSync.LOG.debug("[CreateFriendSMP] Could not read {}", jar, e);
        }
        return new Mod(ids, required);
    }

    private static void readNested(byte[] jar, Set<String> ids, List<String[]> required, boolean server, int depth)
            throws IOException {
        if (depth > 2) return;
        List<byte[]> deeper = new ArrayList<>();
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(jar))) {
            ZipEntry ze;
            while ((ze = zin.getNextEntry()) != null) {
                if (ze.getName().equals("META-INF/neoforge.mods.toml")) {
                    parse(zin.readAllBytes(), ids, required, server);
                } else if (ze.getName().startsWith("META-INF/jarjar/") && ze.getName().endsWith(".jar")) {
                    deeper.add(zin.readAllBytes());
                }
            }
        }
        for (byte[] d : deeper) readNested(d, ids, required, server, depth + 1);
    }

    private static void parse(byte[] bytes, Set<String> ids, List<String[]> required, boolean server) {
        UnmodifiableConfig cfg;
        try {
            cfg = new TomlParser().parse(new String(bytes, StandardCharsets.UTF_8));
        } catch (Exception e) {
            return;
        }
        List<UnmodifiableConfig> mods = cfg.getOrElse("mods", List.of());
        for (UnmodifiableConfig m : mods) {
            Object id = m.get("modId");
            if (id instanceof String s) ids.add(s);
        }
        Object depsObj = cfg.get("dependencies");
        if (!(depsObj instanceof UnmodifiableConfig deps)) return;
        for (UnmodifiableConfig.Entry entry : deps.entrySet()) {
            String owner = entry.getKey();
            Object list = entry.getValue();
            if (!(list instanceof List<?> l)) continue;
            for (Object o : l) {
                if (!(o instanceof UnmodifiableConfig d)) continue;
                Object depId = d.get("modId");
                if (!(depId instanceof String dep)) continue;
                Object type = d.get("type");
                Object mandatory = d.get("mandatory");
                boolean isRequired = type instanceof String t ? t.equalsIgnoreCase("required")
                        : Boolean.TRUE.equals(mandatory);
                if (!isRequired) continue;
                Object sideObj = d.get("side");
                String side = sideObj instanceof String sd ? sd.toUpperCase(Locale.ROOT) : "BOTH";
                if (side.equals("CLIENT") && server) continue;
                if (side.equals("SERVER") && !server) continue;
                required.add(new String[]{owner, dep});
            }
        }
    }
}
