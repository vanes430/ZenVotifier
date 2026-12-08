package com.github.vanes430.zenvotifier;

import com.google.gson.Gson;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import org.bukkit.Bukkit;

final class NativeHost {

    private static final String RELEASE_BASE_URL =
            "https://github.com/vanes430/ZenVotifier/releases/download/latest/";

    private record Platform(String key, String fileName, String assetName) {
    }

    private final ZenVotifier plugin;

    private Arena stubArena;
    private MethodHandle zenStart;
    private MethodHandle zenStop;
    private Consumer<String> onVoteJson;
    private boolean loaded;

    NativeHost(ZenVotifier plugin) {
        this.plugin = plugin;
    }

    boolean start(String host, int port, boolean enableV2, boolean enableV1,
                  boolean throttleEnabled, int throttleFailures, long throttleWindowSeconds,
                  long throttleDurationSeconds, File rsaDir,
                  Map<String, String> tokens, Consumer<String> onVoteJson) {
        this.onVoteJson = onVoteJson;
        try {
            Path libPath = extractLibrary();
            if (libPath == null) {
                return false;
            }

            Linker linker = Linker.nativeLinker();
            SymbolLookup lookup = SymbolLookup.libraryLookup(libPath, Arena.global());
            zenStart = linker.downcallHandle(
                    lookup.find("zen_start")
                            .orElseThrow(() -> new IllegalStateException("zen_start symbol missing")),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT,
                            ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            zenStop = linker.downcallHandle(
                    lookup.find("zen_stop")
                            .orElseThrow(() -> new IllegalStateException("zen_stop symbol missing")),
                    FunctionDescriptor.ofVoid());

            MethodHandle handle = MethodHandles.lookup().findVirtual(
                    NativeHost.class, "onVote", MethodType.methodType(void.class, MemorySegment.class));
            stubArena = Arena.ofShared();
            MemorySegment stub = linker.upcallStub(handle.bindTo(this),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS), stubArena);

            String tokensJson = new Gson().toJson(tokens);
            int rc;
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment hostSeg = arena.allocateFrom(host);
                MemorySegment rsaSeg = arena.allocateFrom(rsaDir.getAbsolutePath());
                MemorySegment tokensSeg = arena.allocateFrom(tokensJson);
                // FFI expects a disableV1 flag, the inverse of the enableV1 config toggle.
                rc = (int) zenStart.invokeExact(hostSeg, port, enableV2 ? 1 : 0, enableV1 ? 0 : 1,
                        throttleEnabled ? 1 : 0, throttleFailures, throttleWindowSeconds,
                        throttleDurationSeconds, rsaSeg, tokensSeg, stub);
            }
            if (rc != 0) {
                plugin.getLogger().severe("Native vote listener failed to start (code " + rc + ").");
                closeStubArena();
                return false;
            }
            loaded = true;
            return true;
        } catch (Throwable t) {
            plugin.getLogger().log(Level.SEVERE, "Failed to load/start the native vote listener", t);
            closeStubArena();
            return false;
        }
    }

    void stop() {
        if (loaded && zenStop != null) {
            try {
                zenStop.invokeExact();
            } catch (Throwable t) {
                plugin.getLogger().log(Level.WARNING, "Failed to stop the native vote listener", t);
            }
        }
        loaded = false;
        closeStubArena();
    }

    // Invoked from native connection threads via the FFM upcall stub.
    @SuppressWarnings("unused")
    private void onVote(MemorySegment jsonPtr) {
        if (jsonPtr == null || jsonPtr.address() == 0L) {
            return;
        }
        String json = jsonPtr.getString(0);
        if (onVoteJson != null) {
            onVoteJson.accept(json);
        }
    }

    private void closeStubArena() {
        if (stubArena != null) {
            try {
                stubArena.close();
            } catch (Exception ignored) {
            }
            stubArena = null;
        }
    }

    private Path extractLibrary() {
        Platform platform = detectPlatform();
        String version = plugin.getDescription().getVersion();
        File destDir = new File(plugin.getDataFolder(), "natives/" + platform.key());
        File dest = new File(destDir, platform.fileName());
        File markerFile = new File(destDir, "version.txt");

        if (dest.isFile() && dest.length() > 0 && version.equals(readMarker(markerFile))) {
            return dest.toPath();
        }

        // Embedded copy: self-injected into this jar on a previous run.
        String resourcePath = "natives/" + platform.key() + "/" + platform.fileName();
        try (InputStream in = plugin.getResource(resourcePath)) {
            if (in != null) {
                destDir.mkdirs();
                Files.copy(in, dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
                writeMarker(markerFile, version);
                plugin.getLogger().info("Extracted native library for " + platform.key()
                        + " from the plugin jar.");
                return dest.toPath();
            }
        } catch (Exception ex) {
            plugin.getLogger().log(Level.WARNING,
                    "Failed to extract the embedded native library, will download it", ex);
        }

        // Download the matching build from the latest GitHub release, then
        // inject it into this jar itself so later starts work offline.
        try {
            downloadNative(platform, dest, version, markerFile);
            injectIntoJar(platform, dest.toPath());
            return dest.toPath();
        } catch (Exception ex) {
            if (dest.isFile() && dest.length() > 0) {
                plugin.getLogger().log(Level.WARNING,
                        "Native download failed; using the existing copy for " + platform.key(), ex);
                return dest.toPath();
            }
            plugin.getLogger().log(Level.SEVERE, "Failed to obtain the native library for " + platform.key()
                    + " (os=" + System.getProperty("os.name")
                    + ", arch=" + System.getProperty("os.arch") + ")", ex);
            return null;
        }
    }

    private static Platform detectPlatform() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        String archKey;
        if (arch.contains("aarch64") || arch.contains("arm64")) {
            archKey = "aarch64";
        } else if (arch.contains("amd64") || arch.contains("x86_64") || arch.contains("x86-64")) {
            archKey = "x86_64";
        } else {
            archKey = arch.replaceAll("[^a-z0-9]", "");
        }
        String osKey;
        String libBase;
        String ext;
        // The Windows version is intentionally ignored (10, 11, Server, ...):
        // only the OS family and CPU architecture select the native build.
        if (os.startsWith("windows")) {
            osKey = "windows";
            libBase = "zenvotifier";
            ext = "dll";
        } else if (os.contains("mac") || os.contains("darwin")) {
            osKey = "macos";
            libBase = "libzenvotifier";
            ext = "dylib";
        } else {
            osKey = "linux";
            libBase = "libzenvotifier";
            ext = "so";
        }
        String key = osKey + "-" + archKey;
        return new Platform(key, libBase + "." + ext, libBase + "-" + key + "." + ext);
    }

    private String readMarker(File marker) {
        try {
            return marker.isFile() ? Files.readString(marker.toPath()).trim() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private void writeMarker(File marker, String version) {
        try {
            marker.getParentFile().mkdirs();
            Files.writeString(marker.toPath(), version + "\n");
        } catch (Exception ex) {
            plugin.getLogger().log(Level.WARNING, "Failed to write native library version marker", ex);
        }
    }

    private void downloadNative(Platform platform, File dest, String version, File marker) throws Exception {
        String url = RELEASE_BASE_URL + platform.assetName();
        plugin.getLogger().info("Downloading native library for " + platform.key() + " from " + url + " ...");
        HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(60000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "ZenVotifier/" + version);
        int code = conn.getResponseCode();
        if (code != HttpURLConnection.HTTP_OK) {
            throw new IOException("HTTP " + code + " while downloading " + url);
        }
        dest.getParentFile().mkdirs();
        Path tmp = dest.toPath().resolveSibling(platform.fileName() + ".tmp");
        try (InputStream in = conn.getInputStream()) {
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
        }
        if (!Files.isRegularFile(tmp) || Files.size(tmp) == 0) {
            throw new IOException("Downloaded native library is empty: " + url);
        }
        Files.move(tmp, dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
        writeMarker(marker, version);
        plugin.getLogger().info("Native library for " + platform.key()
                + " downloaded (" + dest.length() + " bytes).");
    }

    private void injectIntoJar(Platform platform, Path libFile) {
        File jar = plugin.jarFile();
        if (jar == null || !jar.isFile()) {
            return;
        }
        String entryName = "natives/" + platform.key() + "/" + platform.fileName();
        try (ZipFile zip = new ZipFile(jar)) {
            if (zip.getEntry(entryName) != null) {
                return; // already embedded
            }
        } catch (Exception ex) {
            return;
        }
        Bukkit.getAsyncScheduler().runNow(plugin, task -> {
            Path tmp = null;
            try {
                tmp = Files.createTempFile(plugin.getDataFolder().toPath(), "zenvotifier-", ".jar.tmp");
                try (ZipFile in = new ZipFile(jar);
                     ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(tmp))) {
                    Enumeration<? extends ZipEntry> entries = in.entries();
                    while (entries.hasMoreElements()) {
                        ZipEntry entry = entries.nextElement();
                        if (entry.getName().equals(entryName)) {
                            continue;
                        }
                        out.putNextEntry(new ZipEntry(entry.getName()));
                        try (InputStream ein = in.getInputStream(entry)) {
                            ein.transferTo(out);
                        }
                        out.closeEntry();
                    }
                    out.putNextEntry(new ZipEntry(entryName));
                    Files.copy(libFile, out);
                    out.closeEntry();
                }
                try {
                    Files.move(tmp, jar.toPath(), StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (Exception moveEx) {
                    Files.move(tmp, jar.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
                plugin.getLogger().info("Injected native library for " + platform.key()
                        + " into the plugin jar.");
            } catch (Exception ex) {
                plugin.getLogger().log(Level.WARNING,
                        "Self-injection of the native library into the jar failed (non-fatal;"
                                + " the downloaded copy in the data folder will be used)", ex);
            } finally {
                if (tmp != null) {
                    try {
                        Files.deleteIfExists(tmp);
                    } catch (Exception ignored) {
                    }
                }
            }
        });
    }
}
