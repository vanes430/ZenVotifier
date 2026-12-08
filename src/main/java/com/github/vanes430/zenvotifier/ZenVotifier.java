package com.github.vanes430.zenvotifier;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.github.vanes430.zenvotifier.event.VotifierEvent;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

public class ZenVotifier extends JavaPlugin implements CommandExecutor, TabCompleter {

    private NativeHost nativeHost;

    File jarFile() {
        return getFile();
    }
    private String host;
    private int port;
    private boolean enableV1;
    private boolean enableV2;
    private boolean throttleEnabled;
    private int throttleFailures;
    private long throttleWindowSeconds;
    private long throttleDurationSeconds;
    private record ForwardTarget(String name, String ip, int port, boolean v1, String key) {
    }

    private final List<ForwardTarget> forwardTargets = new ArrayList<>();
    private boolean queueOfflineVotes;
    private double offlineDelaySeconds;
    private final Object offlineLock = new Object();
    private final Gson gson = new Gson();
    private final Map<String, String> tokens = new LinkedHashMap<>();

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();

        nativeHost = new NativeHost(this);
        boolean started = nativeHost.start(
                host, port, enableV2, enableV1, throttleEnabled, throttleFailures, throttleWindowSeconds,
                    throttleDurationSeconds, new File(getDataFolder(), "rsa"), tokens, this::onVoteJson);
        if (!started) {
            getLogger().severe("Failed to start the native vote listener; disabling ZenVotifier.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        if (getCommand("zenvotifier") != null) {
            getCommand("zenvotifier").setExecutor(this);
            getCommand("zenvotifier").setTabCompleter(this);
        }
        getServer().getPluginManager().registerEvents(new OfflineJoinListener(), this);
        getLogger().info("ZenVotifier enabled (listening on " + host + ":" + port
                + ", enableV1=" + enableV1 + ", enableV2=" + enableV2 + ").");
        if (enableV2 && tokens.get("default") == null) {
            getLogger().warning("tokens.txt has no token: V2 verification will fail until a token is added.");
        }
        if (!forwardTargets.isEmpty()) {
            List<String> names = forwardTargets.stream().map(ForwardTarget::name).toList();
            getLogger().info("Forwarding votes to " + names.size() + " server(s): " + names + ")");
        }
    }

    @Override
    public void onDisable() {
        if (nativeHost != null) {
            nativeHost.stop();
        }
    }

    private void loadSettings() {
        host = getConfig().getString("host", "0.0.0.0");
        if (host == null || host.isBlank()) {
            host = "0.0.0.0";
        }
        port = getConfig().getInt("port", 8192);
        enableV1 = getConfig().getBoolean("enableV1", true);
        enableV2 = getConfig().getBoolean("enableV2", false);
        ConfigurationSection throttle = getConfig().getConfigurationSection("connectionThrottle");
        throttleEnabled = throttle == null || throttle.getBoolean("enabled", true);
        throttleFailures = throttle == null ? 20 : Math.max(1, throttle.getInt("failures", 20));
        throttleWindowSeconds =
                throttle == null ? 120L : Math.max(1L, throttle.getLong("windowSeconds", 120L));
        throttleDurationSeconds =
                throttle == null ? 300L : Math.max(1L, throttle.getLong("throttleSeconds", 300L));
        loadForwarding();
        queueOfflineVotes = getConfig().getBoolean("queueOfflineVotes", true);
        offlineDelaySeconds = Math.max(0.0, getConfig().getDouble("offlineDelaySeconds", 2.0));

        tokens.clear();
        loadTokens();
    }

    private void loadForwarding() {
        forwardTargets.clear();
        ConfigurationSection forwarding = getConfig().getConfigurationSection("forwarding");
        if (forwarding == null) {
            return;
        }
        for (String name : forwarding.getKeys(false)) {
            ConfigurationSection section = forwarding.getConfigurationSection(name);
            if (section == null || !section.getBoolean("enabled", true)) {
                continue;
            }
            String method = section.getString("method", "");
            method = method == null ? "" : method.trim().toLowerCase(Locale.ROOT);
            boolean v1;
            if (method.equals("v1")) {
                v1 = true;
            } else if (method.equals("v2")) {
                v1 = false;
            } else {
                getLogger().warning("forwarding." + name + " method='" + method
                        + "' is invalid (use \"v1\" or \"v2\"); server skipped.");
                continue;
            }
            String key = section.getString("key", "");
            key = key == null ? "" : key.trim();
            if (key.isEmpty()) {
                getLogger().warning("forwarding." + name + " key is empty;"
                        + " put the target's token (v2) or public key contents (v1) there; server skipped.");
                continue;
            }
            String ip = section.getString("ip", "127.0.0.1");
            if (ip == null || ip.isBlank()) {
                ip = "127.0.0.1";
            }
            forwardTargets.add(new ForwardTarget(name, ip.trim(), section.getInt("port", 8192), v1, key));
        }
    }

    private void loadTokens() {
        File tokenFile = new File(getDataFolder(), "tokens.txt");
        try {
            if (!tokenFile.exists()) {
                saveResource("tokens.txt", false);
            }
            for (String rawLine : Files.readAllLines(tokenFile.toPath(), StandardCharsets.UTF_8)) {
                String line = rawLine.trim();
                if (!line.isEmpty() && !line.startsWith("#")) {
                    tokens.put("default", line);
                    break;
                }
            }
        } catch (IOException | RuntimeException ex) {
            getLogger().log(Level.WARNING, "Failed to load tokens.txt", ex);
        }
    }

    private void onVoteJson(String json) {
        JsonObject obj;
        try {
            obj = JsonParser.parseString(json).getAsJsonObject();
        } catch (Exception ex) {
            getLogger().warning("Invalid vote payload from native host: " + ex.getMessage());
            return;
        }

        Vote vote = new Vote(
                str(obj, "serviceName"),
                str(obj, "username"),
                str(obj, "address"),
                str(obj, "timeStamp"),
                str(obj, "sourceAddress"));

        long processUs = obj.has("processUs") && !obj.get("processUs").isJsonNull()
                ? obj.get("processUs").getAsLong() : 0L;
        double processMs = Math.max(0.01, processUs / 1000.0);
        getLogger().info("Vote from " + vote.getUsername() + " (" + vote.getServiceName() + ") via "
                + vote.getSourceAddress() + " verified in "
                + String.format(java.util.Locale.ROOT, "%.2f", processMs) + "ms");

        CountDownLatch latch = new CountDownLatch(1);
        Bukkit.getGlobalRegionScheduler().execute(this, () -> {
            try {
                if (!hasPlayedBefore(vote.getUsername())) {
                    getLogger().warning("Vote from " + vote.getUsername() + " (" + vote.getServiceName()
                            + ") via " + vote.getSourceAddress()
                            + " rejected: player has never joined this server");
                } else {
                    forwardVote(vote);
                    if (queueOfflineVotes && !isOnline(vote.getUsername())) {
                        queueOfflineVote(obj, vote);
                        getLogger().info("Vote for offline player " + vote.getUsername()
                                + " queued in offline-votes.json; it will be dispatched after they join.");
                    } else {
                        dispatchVote(vote);
                    }
                }
            } finally {
                latch.countDown();
            }
        });
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            getLogger().log(Level.WARNING, "Interrupted while dispatching vote from " + vote.getSourceAddress(), ex);
        }
    }

    private void dispatchVote(Vote vote) {
        // Our own event API.
        Bukkit.getPluginManager().callEvent(new VotifierEvent(vote));
        // NuVotifier-compatible events, so existing NuVotifier listener
        // plugins receive votes unchanged (model package, plus the older
        // bukkit.events package name as an alias).
        com.vexsoftware.votifier.model.Vote nvVote = new com.vexsoftware.votifier.model.Vote(
                vote.getServiceName(), vote.getUsername(), vote.getAddress(), vote.getTimeStamp());
        Bukkit.getPluginManager().callEvent(new com.vexsoftware.votifier.model.VotifierEvent(nvVote));
        Bukkit.getPluginManager().callEvent(new com.vexsoftware.votifier.bukkit.events.VotifierEvent(nvVote));
    }

    private boolean hasPlayedBefore(String username) {
        if (isOnline(username)) {
            return true;
        }
        OfflinePlayer cached = getServer().getOfflinePlayerIfCached(username);
        return cached != null && cached.hasPlayedBefore();
    }

    private boolean isOnline(String username) {
        return getServer().getOnlinePlayers().stream()
                .anyMatch(player -> player.getName().equalsIgnoreCase(username));
    }

    private void forwardVote(Vote vote) {
        if (forwardTargets.isEmpty()) {
            return;
        }
        for (ForwardTarget target : forwardTargets) {
            forwardToTarget(vote, target);
        }
    }

    private void forwardToTarget(Vote vote, ForwardTarget target) {
        boolean v1 = target.v1();
        Bukkit.getAsyncScheduler().runNow(this, task -> {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(target.ip(), target.port()), 5000);
                socket.setSoTimeout(5000);
                BufferedReader in = new BufferedReader(
                        new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                String greeting = in.readLine();
                if (greeting == null) {
                    throw new IOException("no greeting from remote server");
                }
                OutputStream out = socket.getOutputStream();
                if (v1) {
                    // Relay the core vote as a standard V1 plaintext block,
                    // encrypted with the target's RSA public key.
                    String plain = "VOTE\n" + vote.getServiceName() + "\n" + vote.getUsername() + "\n"
                            + vote.getAddress() + "\n" + vote.getTimeStamp() + "\n";
                    byte[] der = Base64.getDecoder().decode(target.key().trim());
                    PublicKey publicKey = KeyFactory.getInstance("RSA")
                            .generatePublic(new X509EncodedKeySpec(der));
                    Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
                    cipher.init(Cipher.ENCRYPT_MODE, publicKey);
                    out.write(cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8)));
                } else {
                    // Relay the core vote JSON unchanged; only the challenge
                    // and signature are redone for this connection, signed
                    // with the target's key from forwarding.<name>.
                    String[] parts = greeting.trim().split(" ");
                    String challenge = parts.length >= 3 ? parts[2] : "";
                    JsonObject inner = new JsonObject();
                    inner.addProperty("serviceName", vote.getServiceName());
                    inner.addProperty("username", vote.getUsername());
                    inner.addProperty("address", vote.getAddress());
                    inner.addProperty("timeStamp", vote.getTimeStamp());
                    inner.addProperty("challenge", challenge);
                    String payload = gson.toJson(inner);
                    Mac mac = Mac.getInstance("HmacSHA256");
                    mac.init(new SecretKeySpec(target.key().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                    String signature = Base64.getEncoder()
                            .encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
                    JsonObject outer = new JsonObject();
                    outer.addProperty("payload", payload);
                    outer.addProperty("signature", signature);
                    out.write(gson.toJson(outer).getBytes(StandardCharsets.UTF_8));
                    out.write('\n');
                }
                out.flush();
                String response = in.readLine();
                getLogger().info("Forwarded vote for " + vote.getUsername() + " to " + target.name()
                        + " (" + target.ip() + ":" + target.port() + ", " + (v1 ? "v1" : "v2")
                        + ") -> " + response);
            } catch (Exception ex) {
                getLogger().warning("Failed to forward vote for " + vote.getUsername() + " to " + target.name()
                        + " (" + target.ip() + ":" + target.port() + "): " + ex.getMessage());
            }
        });
    }

    private File offlineVotesFile() {
        return new File(getDataFolder(), "offline-votes.json");
    }

    private void queueOfflineVote(JsonObject source, Vote vote) {
        JsonObject entry = new JsonObject();
        entry.addProperty("serviceName", vote.getServiceName());
        entry.addProperty("username", vote.getUsername());
        entry.addProperty("address", vote.getAddress());
        entry.addProperty("timeStamp", vote.getTimeStamp());
        entry.addProperty("sourceAddress", vote.getSourceAddress());
        if (source.has("processUs") && !source.get("processUs").isJsonNull()) {
            entry.add("processUs", source.get("processUs"));
        }
        entry.addProperty("status", "pending");
        entry.addProperty("receivedAt", System.currentTimeMillis());
        synchronized (offlineLock) {
            List<JsonObject> entries = readOfflineVotesLocked();
            entries.add(entry);
            saveOfflineVotesLocked(entries);
        }
    }

    private List<JsonObject> readOfflineVotesLocked() {
        List<JsonObject> entries = new ArrayList<>();
        File file = offlineVotesFile();
        if (!file.exists()) {
            return entries;
        }
        try {
            String text = Files.readString(file.toPath(), StandardCharsets.UTF_8).trim();
            if (text.isEmpty()) {
                return entries;
            }
            if (JsonParser.parseString(text) instanceof JsonArray array) {
                for (JsonElement element : array) {
                    if (element.isJsonObject()) {
                        entries.add(element.getAsJsonObject());
                    }
                }
            }
        } catch (Exception ex) {
            getLogger().log(Level.WARNING, "Failed to read offline-votes.json", ex);
        }
        return entries;
    }

    private void saveOfflineVotesLocked(List<JsonObject> entries) {
        JsonArray array = new JsonArray();
        entries.forEach(array::add);
        try {
            Files.writeString(offlineVotesFile().toPath(),
                    new GsonBuilder().setPrettyPrinting().create().toJson(array), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            getLogger().log(Level.WARNING, "Failed to write offline-votes.json", ex);
        }
    }

    private static Vote voteFromEntry(JsonObject entry) {
        return new Vote(
                str(entry, "serviceName"),
                str(entry, "username"),
                str(entry, "address"),
                str(entry, "timeStamp"),
                str(entry, "sourceAddress"));
    }

    private class OfflineJoinListener implements Listener {

        @EventHandler
        public void onPlayerJoin(PlayerJoinEvent event) {
            Player player = event.getPlayer();
            List<JsonObject> queued;
            synchronized (offlineLock) {
                queued = readOfflineVotesLocked().stream()
                        .filter(entry -> str(entry, "username").equalsIgnoreCase(player.getName()))
                        .toList();
            }
            if (queued.isEmpty()) {
                return;
            }
            long delayTicks = Math.max(1L, Math.round(offlineDelaySeconds * 20.0));
            player.getScheduler().runDelayed(ZenVotifier.this, task -> {
                synchronized (offlineLock) {
                    List<JsonObject> entries = readOfflineVotesLocked();
                    entries.removeIf(entry -> str(entry, "username").equalsIgnoreCase(player.getName()));
                    saveOfflineVotesLocked(entries);
                }
                Bukkit.getGlobalRegionScheduler().execute(ZenVotifier.this, () -> {
                    for (JsonObject entry : queued) {
                        Vote queuedVote = voteFromEntry(entry);
                        getLogger().info("Dispatching queued offline vote for " + queuedVote.getUsername());
                        dispatchVote(queuedVote);
                    }
                });
            }, () -> {
                // Player left before the delay elapsed: entries stay queued.
            }, delayTicks);
        }
    }

    private static String str(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : "";
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender sender, @NotNull Command command,
                                      @NotNull String label, @NotNull String[] args) {
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            return List.of("reload", "fakevote").stream().filter(option -> option.startsWith(prefix)).toList();
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("fakevote")) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            return getServer().getOnlinePlayers().stream()
                    .map(Player::getName)
                    .filter(name -> name.toLowerCase(Locale.ROOT).startsWith(prefix))
                    .toList();
        }
        return List.of();
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command,
                             @NotNull String label, @NotNull String[] args) {
        if (args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            if (nativeHost != null) {
                nativeHost.stop();
            }
            reloadConfig();
            loadSettings();
            boolean started = nativeHost.start(
                    host, port, enableV2, enableV1, throttleEnabled, throttleFailures, throttleWindowSeconds,
                    throttleDurationSeconds, new File(getDataFolder(), "rsa"), tokens, this::onVoteJson);
            if (started) {
                sender.sendMessage("ZenVotifier reloaded.");
            } else {
                sender.sendMessage("ZenVotifier failed to restart the vote listener; check the console log.");
            }
            return true;
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("fakevote")) {
            Vote vote = new Vote(args[2], args[1], "127.0.0.1",
                    String.valueOf(System.currentTimeMillis() / 1000), "127.0.0.1");
            // Same silent-until-online rule as real votes: an offline target
            // is queued and its events only fire after the player joins.
            Bukkit.getGlobalRegionScheduler().execute(this, () -> {
                if (!hasPlayedBefore(vote.getUsername())) {
                    getLogger().warning("Fake vote for " + args[1]
                            + " rejected: player has never joined this server.");
                    sender.sendMessage("Fake vote rejected: " + args[1]
                            + " has never joined this server.");
                } else if (queueOfflineVotes && !isOnline(vote.getUsername())) {
                    queueOfflineVote(new JsonObject(), vote);
                    sender.sendMessage("Fake vote for " + args[1] + " queued silently; "
                            + "it will dispatch after they join.");
                } else {
                    dispatchVote(vote);
                    sender.sendMessage("Fake vote dispatched for " + args[1] + " via " + args[2] + ".");
                }
            });
            return true;
        }
        sender.sendMessage("Usage: /zenvotifier reload | /zenvotifier fakevote <name> <service>");
        return true;
    }
}
