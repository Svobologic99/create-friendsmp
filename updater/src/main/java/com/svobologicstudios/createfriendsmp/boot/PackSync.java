package com.svobologicstudios.createfriendsmp.boot;

import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.electronwill.nightconfig.toml.TomlParser;
import net.neoforged.fml.loading.progress.ProgressMeter;
import net.neoforged.fml.loading.progress.StartupNotificationManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Makes the game folder match the packwiz pack on GitHub. Runs before any mod is loaded.
 * Pack mods are stored in .createfriendsmp/mods (not in mods/); only the CreateFriendSMP jar itself
 * lives in mods/. Worlds, settings, configs etc. are never touched.
 */
public final class PackSync {
    public static final String DEFAULT_PACK_URL =
            "https://raw.githubusercontent.com/Svobologic99/create-friendsmp/main/pack.toml";
    public static final String STORE = ".createfriendsmp";
    private static final String[] UPDATER_PREFIXES = {"createfriendsmp-", "friendsmp-updater"};
    private static final String USER_AGENT =
            "SvobologicStudios/CreateFriendSMP (github.com/Svobologic99/create-friendsmp)";
    static final Logger LOG = LoggerFactory.getLogger("CreateFriendSMP");

    private record Target(String store, URI url, String algo, String hash, boolean preserve) {}

    private static final class Rec {
        String algo, hash;
        long size, mtime;
    }

    private final Path gameDir;
    private final boolean server;
    private final Path dataDir;
    private final Path cacheDir;
    private final Path tmpDir;
    private final Path pendingFile;
    private final HttpClient http;
    private final List<String> errors = Collections.synchronizedList(new ArrayList<>());
    private final Set<String> managed = ConcurrentHashMap.newKeySet();
    private final Map<String, Rec> hashes = new ConcurrentHashMap<>();
    private boolean cleanDone;
    /** File names of pack jars that must sit in mods/ itself (they contain early services, e.g. Sodium). */
    private final Set<String> earlyNames = ConcurrentHashMap.newKeySet();
    /** True if an early jar was added/changed in mods/ this start: it only loads after a restart. */
    private volatile boolean earlyChanged;

    /** File names of pack mods marked client-only (Sodium, Iris...). */
    private final Set<String> clientOnly = ConcurrentHashMap.newKeySet();

    public boolean isClientOnly(String fileName) {
        return clientOnly.contains(fileName);
    }

    public boolean earlyChanged() {
        return earlyChanged;
    }
    /** True if a jar in mods/ could not be removed yet (Windows lock); then the pack is not loaded this launch. */
    private volatile boolean blockedInMods;

    public boolean blockedInMods() {
        return blockedInMods;
    }

    public PackSync(Path gameDir, boolean server) {
        this.gameDir = gameDir.toAbsolutePath().normalize();
        this.server = server;
        this.dataDir = this.gameDir.resolve(STORE);
        this.cacheDir = dataDir.resolve("cache");
        this.tmpDir = dataDir.resolve("tmp");
        this.pendingFile = dataDir.resolve("pending.txt");
        this.http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(15))
                .build();
    }

    public Path modsStore() {
        return dataDir.resolve("mods");
    }

    public void run() throws Exception {
        Files.createDirectories(cacheDir);
        Files.createDirectories(tmpDir);
        Files.createDirectories(modsStore());
        Properties cfg = loadConfig();
        if (!Boolean.parseBoolean(cfg.getProperty("enabled", "true"))) {
            LOG.info("[CreateFriendSMP] Updating is disabled in the config");
            return;
        }
        loadState();
        List<String> pending = PendingOps.runAll(PendingOps.read(pendingFile));

        Progress progress = Progress.start("CreateFriendSMP: checking modpack", 2);
        try {
            URI packUri = new URI(cfg.getProperty("pack-url", DEFAULT_PACK_URL).trim());
            UnmodifiableConfig pack = parse(new String(getBytes(packUri), StandardCharsets.UTF_8));
            progress.step();

            String indexPath = pack.get("index.file");
            URI indexUri = packUri.resolve(encodePath(indexPath));
            byte[] indexBytes = getBytes(indexUri);
            if (!checkHash(indexBytes, pack.getOrElse("index.hash-format", "sha256"), pack.get("index.hash"))) {
                throw new IOException("index.toml hash mismatch");
            }
            UnmodifiableConfig index = parse(new String(indexBytes, StandardCharsets.UTF_8));
            String defaultFmt = index.getOrElse("hash-format", "sha256");
            List<UnmodifiableConfig> files = index.getOrElse("files", List.of());
            String indexDir = indexPath.contains("/") ? indexPath.substring(0, indexPath.lastIndexOf('/') + 1) : "";
            progress.step();

            Map<String, Target> targets = new ConcurrentHashMap<>();
            Set<String> packProjects = ConcurrentHashMap.newKeySet();
            ExecutorService pool = Executors.newFixedThreadPool(8);
            try {
                Progress meta = Progress.start("CreateFriendSMP: reading mod list", files.size());
                List<Future<?>> jobs = new ArrayList<>();
                for (UnmodifiableConfig f : files) {
                    jobs.add(pool.submit(() -> {
                        try {
                            readEntry(f, indexUri, indexDir, defaultFmt, targets, packProjects);
                        } catch (Exception e) {
                            errors.add(f.get("file") + ": " + e.getMessage());
                        }
                        meta.step();
                    }));
                }
                waitAll(jobs);
                meta.done();
                if (!errors.isEmpty()) {
                    throw new IOException("Could not read the mod list, e.g. " + errors.get(0));
                }

                Progress check = Progress.start("CreateFriendSMP: checking files", targets.size());
                List<Target> toGet = Collections.synchronizedList(new ArrayList<>());
                jobs.clear();
                for (Target t : targets.values()) {
                    jobs.add(pool.submit(() -> {
                        try {
                            Path local = resolveSafe(t.store());
                            if (!Files.exists(local)) {
                                toGet.add(t);
                            } else if (t.preserve()) {
                                // keep the player's version
                            } else if (matches(t.store(), local, t.algo(), t.hash())) {
                                managed.add(t.store());
                            } else {
                                toGet.add(t);
                            }
                        } catch (Exception e) {
                            errors.add(t.store() + ": " + e.getMessage());
                        }
                        check.step();
                    }));
                }
                waitAll(jobs);
                check.done();

                if (!toGet.isEmpty()) {
                    Progress dl = Progress.start("CreateFriendSMP: downloading " + toGet.size() + " files", toGet.size());
                    jobs.clear();
                    for (Target t : toGet) {
                        jobs.add(pool.submit(() -> {
                            try {
                                install(t, pending);
                            } catch (Exception e) {
                                errors.add(t.store() + ": " + e.getMessage());
                                LOG.warn("[CreateFriendSMP] Download failed for {}", t.store(), e);
                            }
                            dl.step();
                        }));
                    }
                    waitAll(jobs);
                    dl.done();
                }

                placeEarlyJars(targets);
                if (errors.isEmpty()) {
                    removeOld(targets, packProjects, pending);
                }
            } finally {
                pool.shutdownNow();
            }
        } finally {
            progress.done();
            for (String rel : managed) {
                if (rel.startsWith("resourcepacks/") && rel.indexOf('/', 14) < 0 && Files.exists(gameDir.resolve(rel))) {
                    BootStatus.resourcePacks.add(rel.substring(14));
                }
            }
            saveState();
            PendingOps.write(pendingFile, pending);
            if (!pending.isEmpty()) {
                BootStatus.restartNeeded = true;
                scheduleHelper();
            }
            cleanTmp();
            if (!errors.isEmpty()) {
                BootStatus.error = errors.size() + " file(s) failed, e.g. " + errors.get(0);
            }
        }
    }

    // ------------------------------------------------------------------ pack reading

    /** Pack mods go to .createfriendsmp/mods; the CreateFriendSMP jar itself stays in mods/. */
    private String storeFor(String rel) {
        if (rel.startsWith("mods/") && !isUpdaterName(rel.substring(5)) && !earlyNames.contains(rel.substring(5))) {
            return STORE + "/" + rel;
        }
        return rel;
    }

    private void readEntry(UnmodifiableConfig f, URI indexUri, String indexDir, String defaultFmt,
                           Map<String, Target> targets, Set<String> packProjects) throws Exception {
        String file = f.get("file");
        String rel = indexDir + file;
        String fmt = f.getOrElse("hash-format", defaultFmt);
        String hash = f.get("hash");
        boolean metafile = f.getOrElse("metafile", false);
        boolean preserve = f.getOrElse("preserve", false);
        URI fileUri = indexUri.resolve(encodePath(file));

        if (!metafile) {
            String store = storeFor(rel);
            targets.put(store, new Target(store, fileUri, fmt, hash, preserve));
            return;
        }
        byte[] bytes = cachedMetafile(fileUri, fmt, hash);
        UnmodifiableConfig meta = parse(new String(bytes, StandardCharsets.UTF_8));
        String side = meta.getOrElse("side", "both");
        String modrinthId = meta.get("update.modrinth.mod-id");
        if (modrinthId != null) packProjects.add(modrinthId);
        // The server never gets client-only mods (Sodium, Iris...). Players get everything.
        if (server && side.equalsIgnoreCase("client")) return;

        String filename = meta.get("filename");
        if (filename != null && side.equalsIgnoreCase("client")) clientOnly.add(filename);
        String url = meta.get("download.url");
        if (filename == null || url == null) throw new IOException("metafile has no filename/url");
        String dir = rel.contains("/") ? rel.substring(0, rel.lastIndexOf('/') + 1) : "";
        String store = storeFor(dir + filename);
        targets.put(store, new Target(store, URI.create(url.replace(" ", "%20")),
                meta.getOrElse("download.hash-format", "sha1"), meta.get("download.hash"), preserve));
    }

    private byte[] cachedMetafile(URI uri, String fmt, String hash) throws Exception {
        Path cached = cacheDir.resolve(fmt + "-" + hash + ".toml");
        if (Files.exists(cached)) {
            byte[] b = Files.readAllBytes(cached);
            if (checkHash(b, fmt, hash)) return b;
        }
        byte[] b = getBytes(uri);
        if (!checkHash(b, fmt, hash)) throw new IOException("hash mismatch");
        Files.write(cached, b);
        return b;
    }

    private static UnmodifiableConfig parse(String toml) {
        return new TomlParser().parse(toml);
    }

    // ------------------------------------------------------------------ installing / removing

    private void install(Target t, List<String> pending) throws Exception {
        Path local = resolveSafe(t.store());
        Path tmp = tmpDir.resolve(UUID.randomUUID() + ".part");
        download(t.url(), tmp, t.algo(), t.hash());
        Files.createDirectories(local.getParent());
        boolean existed = Files.exists(local);
        // On Windows the running CreateFriendSMP jar is locked and can only be deleted after the game
        // closes. Putting the new jar next to it now would leave two copies in mods/ for one start
        // ("not a valid mod file" warning), so the new one is moved in after the game closes instead.
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        boolean selfUpdate = t.store().startsWith("mods/") && isUpdaterName(t.store().substring(5));
        try {
            if (windows && selfUpdate && findOwnJar() != null) throw new IOException("defer self-update");
            Files.move(tmp, local, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException locked) {
            Path staged = dataDir.resolve("staged").resolve(UUID.randomUUID() + ".part");
            Files.createDirectories(staged.getParent());
            Files.move(tmp, staged, StandardCopyOption.REPLACE_EXISTING);
            synchronized (pending) {
                pending.add("MOVE\t" + staged + "\t" + local);
            }
        }
        managed.add(t.store());
        hashes.remove(t.store());
        if (!t.store().startsWith(STORE + "/") && t.store().startsWith("mods/")) {
            BootStatus.restartNeeded = true; // our own jar or an early jar changed: loads next start
            if (!isUpdaterName(t.store().substring(5))) earlyChanged = true;
        }
        synchronized (BootStatus.class) {
            if (existed) BootStatus.updated++;
            else BootStatus.added++;
        }
        LOG.info("[CreateFriendSMP] {} {}", existed ? "Updated" : "Added", t.store());
    }

    /**
     * Jars with early services (ModLauncher / FML services, like Sodium's) are only picked up by NeoForge
     * from the mods/ folder itself, so they are moved there.
     */
    private void placeEarlyJars(Map<String, Target> targets) {
        for (String key : new ArrayList<>(targets.keySet())) {
            if (!key.startsWith(STORE + "/mods/")) continue;
            Path p = gameDir.resolve(key);
            if (!Files.exists(p) || !isEarlyJar(p)) continue;
            String name = p.getFileName().toString();
            String newKey = "mods/" + name;
            Path dst = gameDir.resolve(newKey);
            Target t = targets.remove(key);
            targets.put(newKey, new Target(newKey, t.url(), t.algo(), t.hash(), t.preserve()));
            earlyNames.add(name);
            try {
                if (Files.exists(dst)) {
                    Files.delete(p);
                } else {
                    Files.move(p, dst);
                    earlyChanged = true;
                    BootStatus.restartNeeded = true;
                }
                managed.remove(key);
                managed.add(newKey);
                hashes.remove(key);
                LOG.info("[CreateFriendSMP] {} loads early, moved it to mods/", name);
            } catch (IOException e) {
                errors.add(name + ": could not move to mods/: " + e.getMessage());
            }
        }
    }

    /** True if the jar registers services that NeoForge only reads from jars directly in mods/. */
    static boolean isEarlyJar(Path p) {
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(p.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                String n = entries.nextElement().getName();
                if (n.startsWith("META-INF/services/cpw.mods.") || n.startsWith("META-INF/services/net.neoforged.")) {
                    return true;
                }
            }
        } catch (IOException ignored) {
        }
        return false;
    }

    private void removeOld(Map<String, Target> targets, Set<String> packProjects, List<String> pending) {
        // 1) Files we installed earlier that are no longer in the pack.
        for (String rel : new ArrayList<>(managed)) {
            if (targets.containsKey(rel)) continue;
            managed.remove(rel);
            hashes.remove(rel);
            try {
                remove(resolveSafe(rel), pending);
            } catch (IOException e) {
                errors.add(rel + ": " + e.getMessage());
            }
        }

        // 2) Anything in .createfriendsmp/mods that is not in the pack.
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(modsStore(), "*.jar")) {
            for (Path p : ds) {
                if (!targets.containsKey(STORE + "/mods/" + p.getFileName())) remove(p, pending);
            }
        } catch (IOException e) {
            errors.add("store: " + e.getMessage());
        }

        // 3) The normal mods/ folder.
        Path modsDir = gameDir.resolve("mods");
        if (!Files.isDirectory(modsDir)) return;
        boolean packHasUpdater = targets.keySet().stream()
                .anyMatch(r -> r.startsWith("mods/") && isUpdaterName(r.substring(5)));
        Map<String, Path> unknown = new LinkedHashMap<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(modsDir, "*.jar")) {
            for (Path p : ds) {
                String name = p.getFileName().toString();
                String rel = "mods/" + name;
                if (targets.containsKey(rel)) continue;
                if (isUpdaterName(name)) {
                    // An older or renamed copy of CreateFriendSMP.
                    if (packHasUpdater) remove(p, pending);
                    continue;
                }
                if (!server && !cleanDone) {
                    // One-time clean install on a player's game: only CreateFriendSMP stays in mods/.
                    LOG.info("[CreateFriendSMP] Clean install: removing mods/{}", name);
                    remove(p, pending);
                    continue;
                }
                try {
                    String sha1 = hashFile(rel, p, "sha1");
                    boolean packFile = targets.values().stream()
                            .anyMatch(t -> "sha1".equalsIgnoreCase(t.algo()) && sha1.equalsIgnoreCase(t.hash()));
                    if (packFile) remove(p, pending);
                    else unknown.put(sha1, p);
                } catch (IOException ignored) {
                }
            }
            if (!server && !blockedInMods) cleanDone = true;
        } catch (IOException e) {
            errors.add("mods folder: " + e.getMessage());
            return;
        }
        if (unknown.isEmpty() || packProjects.isEmpty()) return;

        // Remove other copies of pack mods (same Modrinth project) so nothing is loaded twice.
        try {
            StringBuilder body = new StringBuilder("{\"algorithm\":\"sha1\",\"hashes\":[");
            int i = 0;
            for (String h : unknown.keySet()) body.append(i++ == 0 ? "" : ",").append('"').append(h).append('"');
            body.append("]}");
            HttpRequest req = HttpRequest.newBuilder(URI.create("https://api.modrinth.com/v2/version_files"))
                    .header("User-Agent", USER_AGENT)
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(30))
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) return;
            Matcher m = Pattern.compile("\"([0-9a-f]{40})\"\\s*:\\s*\\{.*?\"project_id\"\\s*:\\s*\"([^\"]+)\"", Pattern.DOTALL)
                    .matcher(resp.body());
            while (m.find()) {
                Path p = unknown.get(m.group(1));
                if (p != null && packProjects.contains(m.group(2))) {
                    LOG.info("[CreateFriendSMP] mods/{} is another copy of a pack mod, removing", p.getFileName());
                    remove(p, pending);
                }
            }
        } catch (Exception e) {
            LOG.warn("[CreateFriendSMP] Modrinth lookup failed", e);
        }
    }

    private void remove(Path p, List<String> pending) {
        if (!Files.exists(p)) return;
        try {
            Files.delete(p);
        } catch (IOException locked) {
            synchronized (pending) {
                pending.add("DELETE\t" + p.toAbsolutePath());
            }
            if (p.toAbsolutePath().getParent().equals(gameDir.resolve("mods")) && isRealMod(p)) blockedInMods = true;
        }
        synchronized (BootStatus.class) {
            BootStatus.removed++;
        }
        LOG.info("[CreateFriendSMP] Removed {}", p);
    }

    /** Runs PendingOps in a separate Java process once the game has closed (Windows file locks). */
    private void scheduleHelper() {
        Path ownJar = findOwnJar();
        if (ownJar == null) return;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try {
                Path copy = Files.createTempFile("createfriendsmp-helper", ".jar");
                Files.copy(ownJar, copy, StandardCopyOption.REPLACE_EXISTING);
                boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
                Path java = Path.of(System.getProperty("java.home"), "bin", windows ? "javaw.exe" : "java");
                ProcessBuilder pb = new ProcessBuilder(java.toString(), "-cp", copy.toString(),
                        PendingOps.class.getName(), Long.toString(ProcessHandle.current().pid()), pendingFile.toString());
                pb.redirectErrorStream(true);
                pb.redirectOutput(dataDir.resolve("helper.log").toFile());
                pb.start();
            } catch (Throwable ignored) {
            }
        }, "CreateFriendSMP helper"));
    }

    /** Any CreateFriendSMP jar in mods/ contains the helper, so any of them will do. */
    private Path findOwnJar() {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(gameDir.resolve("mods"), "*.jar")) {
            for (Path p : ds) if (isUpdaterName(p.getFileName().toString())) return p;
        } catch (IOException ignored) {
        }
        return null;
    }

    /** True if the jar is a normal mod. New CreateFriendSMP jars are not (their mod part is embedded). */
    private static boolean isRealMod(Path p) {
        if (!isUpdaterName(p.getFileName().toString())) return true;
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(p.toFile())) {
            return zip.getEntry("META-INF/neoforge.mods.toml") != null;
        } catch (IOException e) {
            return true;
        }
    }

        static boolean isUpdaterName(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        for (String prefix : UPDATER_PREFIXES) if (n.startsWith(prefix)) return true;
        return false;
    }

    // ------------------------------------------------------------------ hashing / http

    private boolean matches(String rel, Path local, String algo, String hash) throws IOException {
        return hash != null && hash.equalsIgnoreCase(hashFile(rel, local, algo));
    }

    private String hashFile(String rel, Path p, String algo) throws IOException {
        long size = Files.size(p);
        long mtime = Files.getLastModifiedTime(p).toMillis();
        Rec r = hashes.get(rel);
        if (r != null && r.size == size && r.mtime == mtime && algo.equalsIgnoreCase(r.algo)) return r.hash;
        MessageDigest md = digest(algo);
        if (md == null) throw new IOException("unsupported hash " + algo);
        try (InputStream in = Files.newInputStream(p)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        r = new Rec();
        r.algo = algo;
        r.hash = HexFormat.of().formatHex(md.digest());
        r.size = size;
        r.mtime = mtime;
        hashes.put(rel, r);
        return r.hash;
    }

    private static MessageDigest digest(String algo) {
        String name = switch (algo.toLowerCase(Locale.ROOT)) {
            case "sha1" -> "SHA-1";
            case "sha256" -> "SHA-256";
            case "sha512" -> "SHA-512";
            case "md5" -> "MD5";
            default -> null;
        };
        try {
            return name == null ? null : MessageDigest.getInstance(name);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean checkHash(byte[] data, String algo, String hash) {
        MessageDigest md = digest(algo);
        if (md == null) return true;
        return hash != null && hash.equalsIgnoreCase(HexFormat.of().formatHex(md.digest(data)));
    }

    private byte[] getBytes(URI uri) throws Exception {
        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                HttpRequest req = HttpRequest.newBuilder(uri).header("User-Agent", USER_AGENT)
                        .header("Cache-Control", "no-cache")
                        .timeout(Duration.ofSeconds(30)).GET().build();
                HttpResponse<byte[]> resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
                if (resp.statusCode() == 200) return resp.body();
                last = new IOException("HTTP " + resp.statusCode() + " for " + uri);
            } catch (IOException e) {
                last = e;
            }
            Thread.sleep(1000L * (attempt + 1));
        }
        throw last;
    }

    private void download(URI uri, Path out, String algo, String hash) throws Exception {
        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                HttpRequest req = HttpRequest.newBuilder(uri).header("User-Agent", USER_AGENT)
                        .timeout(Duration.ofMinutes(10)).GET().build();
                HttpResponse<InputStream> resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
                if (resp.statusCode() != 200) {
                    resp.body().close();
                    throw new IOException("HTTP " + resp.statusCode() + " for " + uri);
                }
                MessageDigest md = digest(algo);
                try (InputStream in = resp.body(); OutputStream os = Files.newOutputStream(out)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        os.write(buf, 0, n);
                        if (md != null) md.update(buf, 0, n);
                    }
                }
                if (md != null && (hash == null || !hash.equalsIgnoreCase(HexFormat.of().formatHex(md.digest())))) {
                    throw new IOException("hash mismatch for " + uri);
                }
                return;
            } catch (IOException e) {
                last = e;
                Files.deleteIfExists(out);
            }
            Thread.sleep(1000L * (attempt + 1));
        }
        throw last;
    }

    // ------------------------------------------------------------------ helpers

    private Path resolveSafe(String rel) throws IOException {
        Path p = gameDir.resolve(rel).normalize();
        if (!p.startsWith(gameDir) || p.equals(gameDir)) throw new IOException("unsafe path " + rel);
        return p;
    }

    private static String encodePath(String path) throws URISyntaxException {
        return new URI(null, null, path, null).toASCIIString();
    }

    private static void waitAll(List<Future<?>> jobs) throws Exception {
        for (Future<?> f : jobs) f.get();
    }

    private Properties loadConfig() throws IOException {
        Path file = gameDir.resolve("config").resolve("friendsmp-updater").resolve("config.properties");
        Properties p = new Properties();
        if (Files.exists(file)) {
            try (InputStream in = Files.newInputStream(file)) {
                p.load(in);
            }
        } else {
            p.setProperty("enabled", "true");
            p.setProperty("pack-url", DEFAULT_PACK_URL);
            Files.createDirectories(file.getParent());
            try (OutputStream os = Files.newOutputStream(file)) {
                p.store(os, "CreateFriendSMP");
            }
        }
        return p;
    }

    /** state.txt lines: "C" (clean install done), "M<TAB>path", "H<TAB>path<TAB>algo<TAB>hash<TAB>size<TAB>mtime". */
    private void loadState() {
        Path f = dataDir.resolve("state.txt");
        if (!Files.exists(f)) return;
        try {
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                String[] p = line.split("\t");
                if (p[0].equals("C")) cleanDone = true;
                else if (p[0].equals("E") && p.length == 2) earlyNames.add(p[1]);
                else if (p[0].equals("M") && p.length == 2) managed.add(p[1]);
                else if (p[0].equals("H") && p.length == 6) {
                    Rec r = new Rec();
                    r.algo = p[2];
                    r.hash = p[3];
                    r.size = Long.parseLong(p[4]);
                    r.mtime = Long.parseLong(p[5]);
                    hashes.put(p[1], r);
                }
            }
        } catch (Exception e) {
            LOG.warn("[CreateFriendSMP] Could not read state.txt", e);
        }
    }

    private void saveState() {
        List<String> out = new ArrayList<>();
        if (cleanDone) out.add("C");
        for (String e : earlyNames) out.add("E\t" + e);
        for (String m : managed) out.add("M\t" + m);
        for (Map.Entry<String, Rec> e : new HashMap<>(hashes).entrySet()) {
            Rec r = e.getValue();
            out.add("H\t" + e.getKey() + "\t" + r.algo + "\t" + r.hash + "\t" + r.size + "\t" + r.mtime);
        }
        try {
            Files.write(dataDir.resolve("state.txt"), out, StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOG.warn("[CreateFriendSMP] Could not save state.txt", e);
        }
    }

    private void cleanTmp() {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(tmpDir)) {
            for (Path p : ds) Files.deleteIfExists(p);
        } catch (IOException ignored) {
        }
    }

    /** Progress bar on the NeoForge loading screen; does nothing if unavailable. */
    static final class Progress {
        private final ProgressMeter meter;

        private Progress(ProgressMeter meter) {
            this.meter = meter;
        }

        static Progress start(String label, int max) {
            ProgressMeter m = null;
            try {
                m = StartupNotificationManager.addProgressBar(label, Math.max(1, max));
            } catch (Throwable ignored) {
            }
            return new Progress(m);
        }

        void step() {
            try {
                if (meter != null) meter.increment();
            } catch (Throwable ignored) {
            }
        }

        void done() {
            try {
                if (meter != null) meter.complete();
            } catch (Throwable ignored) {
            }
        }
    }
}
