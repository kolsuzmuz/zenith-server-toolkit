package com.zenith.toolkit.module;

import com.github.rfresh2.EventConsumer;
import com.zenith.Globals;
import com.zenith.event.chat.PublicChatEvent;
import com.zenith.event.chat.SystemChatEvent;
import com.zenith.event.client.ClientBotTick;
import com.zenith.module.api.Module;
import com.zenith.toolkit.ToolkitConfig;
import com.zenith.toolkit.ToolkitPlugin;
import com.zenith.util.ComponentSerializer;
import org.geysermc.mcprotocollib.protocol.data.game.PlayerListEntry;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatPacket;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Pattern;

import static com.github.rfresh2.EventConsumer.of;

public class ChatStatsBot extends Module {
    private static final Path FILE = Path.of("players.tsv");
    private static final Path SEED_FILE = Path.of("players_seed.tsv");
    private static final Path TMP_FILE = Path.of("players.tsv.tmp");
    private static final Path ENABLE_FILE = Path.of("chatbot_reply.enabled");
    private static final Path DEATHS = Path.of("scoreboard_deaths.log");
    private static final Path KILLS = Path.of("scoreboard_kills.log");
    private static final Pattern TARGET = Pattern.compile("^[A-Za-z0-9_.]{1,32}$");
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final long GLOBAL_COOLDOWN_MS = 3000;
    private static final long USER_COOLDOWN_MS = 8000;
    private static final long SETTLE_SEC = 10;
    private static final long SAVE_EVERY_SEC = 60;
    private static final Set<String> COMMANDS = Set.of(
        "seed", "help", "commands", "top", "joindate", "jd", "lastseen", "ls", "playtime", "pt",
        "message", "messages", "msg", "deaths", "kills", "info", "inf", "i", "stats");

    private static final ScoreFileCache DEATHS_CACHE = new ScoreFileCache(DEATHS);
    private static final ScoreFileCache KILLS_CACHE = new ScoreFileCache(KILLS);

    /**
     * Streaming disk-backed reader for {@code scoreboard_deaths.log} / {@code scoreboard_kills.log}.
     * Avoids holding tens of thousands of scoreboard entries in heap permanently; only the
     * formatted top-3 string is cached per file modification timestamp and size.
     */
    static final class ScoreFileCache {
        private final Path path;
        private long topLastModifiedMs = -1L;
        private long topLastSize = -1L;
        private String cachedTopLabel = null;
        private String cachedTopOffsetsKey = null;
        private String cachedTopResult = null;

        ScoreFileCache(Path path) {
            this.path = path;
        }

        synchronized Integer lookup(String target) {
            if (target == null || target.isEmpty() || !Files.exists(path)) return null;
            Integer best = null;
            try (BufferedReader br = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                String line;
                while ((line = br.readLine()) != null) {
                    int sep = line.lastIndexOf(" : ");
                    if (sep == -1) continue;
                    String name = line.substring(0, sep).trim();
                    if (!name.equalsIgnoreCase(target)) continue;
                    try {
                        int v = Integer.parseInt(line.substring(sep + 3).trim());
                        if (best == null || v > best) best = v;
                    } catch (NumberFormatException ignored) {}
                }
            } catch (IOException ignored) {}
            return best;
        }

        synchronized String top(String label, String empty) {
            return top(label, empty, Map.of());
        }

        synchronized String top(String label, String empty, Map<String, Integer> displayOffsets) {
            String offsetsKey = formatOffsetsCacheKey(displayOffsets);
            try {
                if (!Files.exists(path)) {
                    topLastModifiedMs = -1L;
                    topLastSize = -1L;
                    cachedTopLabel = null;
                    cachedTopOffsetsKey = null;
                    cachedTopResult = null;
                    return empty;
                }
                long mod = Files.getLastModifiedTime(path).toMillis();
                long size = Files.size(path);
                if (mod == topLastModifiedMs && size == topLastSize
                        && label.equals(cachedTopLabel)
                        && offsetsKey.equals(cachedTopOffsetsKey)
                        && cachedTopResult != null) {
                    return cachedTopResult;
                }

                // Merge duplicates locally so only the formatted top-3 string is retained after GC
                Map<String, Integer> parsed = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                try (BufferedReader br = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        int sep = line.lastIndexOf(" : ");
                        if (sep == -1) continue;
                        String name = line.substring(0, sep).trim();
                        if (name.isEmpty()) continue;
                        try {
                            int v = Integer.parseInt(line.substring(sep + 3).trim());
                            if (v > 0) parsed.merge(name, v, Math::max);
                        } catch (NumberFormatException ignored) {}
                    }
                }

                List<Map.Entry<String, Integer>> top3 = new ArrayList<>(4);
                for (var e : parsed.entrySet()) {
                    int val = applyKillOffset(e.getKey(), e.getValue(), displayOffsets);
                    if (val <= 0) continue;
                    if (top3.size() == 3 && val <= top3.get(2).getValue()) continue;
                    top3.add(Map.entry(e.getKey(), val));
                    top3.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
                    if (top3.size() > 3) top3.remove(3);
                }

                String result;
                if (top3.isEmpty()) {
                    result = empty;
                } else {
                    StringBuilder sb = new StringBuilder(label);
                    for (int i = 0; i < top3.size(); i++) {
                        if (i > 0) sb.append(", ");
                        sb.append(top3.get(i).getKey()).append(" (").append(top3.get(i).getValue()).append(")");
                    }
                    result = sb.toString();
                }

                topLastModifiedMs = mod;
                topLastSize = size;
                cachedTopLabel = label;
                cachedTopOffsetsKey = offsetsKey;
                cachedTopResult = result;
                return result;
            } catch (IOException e) {
                return cachedTopResult != null ? cachedTopResult : empty;
            }
        }

        private static String formatOffsetsCacheKey(Map<String, Integer> displayOffsets) {
            if (displayOffsets == null || displayOffsets.isEmpty()) return "";
            TreeMap<String, Integer> sorted = new TreeMap<>();
            for (var e : displayOffsets.entrySet()) {
                if (e.getKey() != null && e.getValue() != null && e.getValue() > 0) {
                    sorted.merge(e.getKey().toLowerCase(Locale.ROOT), e.getValue(), Math::max);
                }
            }
            if (sorted.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (var e : sorted.entrySet()) {
                if (sb.length() > 0) sb.append(',');
                sb.append(e.getKey()).append('=').append(e.getValue());
            }
            return sb.toString();
        }
    }

    static Map<String, Integer> activeKillOffsets(
            List<ToolkitConfig.ChatStatsBotConfig.KillDisplayOffset> entries,
            long nowEpochSec) {
        if (entries == null || entries.isEmpty()) return Map.of();
        Map<String, Integer> active = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (var entry : entries) {
            if (entry == null || entry.player == null) continue;
            String name = entry.player.trim();
            if (name.isEmpty() || entry.offset <= 0) continue;
            if (entry.untilEpochSeconds > 0L && nowEpochSec >= entry.untilEpochSeconds) continue;
            active.merge(name, entry.offset, Math::max);
        }
        return active.isEmpty() ? Map.of() : active;
    }

    private static Map<String, Integer> activeKillOffsets(long nowEpochSec) {
        if (ToolkitPlugin.CONFIG == null || ToolkitPlugin.CONFIG.chatStatsBot == null) {
            return Map.of();
        }
        return activeKillOffsets(ToolkitPlugin.CONFIG.chatStatsBot.killDisplayOffsets, nowEpochSec);
    }

    static Integer applyKillOffset(String target, Integer rawKills, Map<String, Integer> offsets) {
        if (rawKills == null) return null;
        if (offsets == null || offsets.isEmpty() || target == null) return rawKills;
        Integer off = offsets.get(target);
        if (off == null || off <= 0) return rawKills;
        return Math.max(0, rawKills - off);
    }

    enum DmReason {
        GLOBAL,
        PER_USER,
        ANTI_SPAM
    }

    private final Object lock = new Object();
    private final PlayerStore store = new PlayerStore(FILE, SEED_FILE, TMP_FILE, lock);
    private final Map<UUID, String> known = new HashMap<>();
    private final Deque<String> recentReplies = new ArrayDeque<>();
    private final Map<String, Long> userLast = new HashMap<>();
    private final AntiSpamDmHandler antiSpam = new AntiSpamDmHandler();
    private final RateLimitDmThrottle rateLimitThrottle = new RateLimitDmThrottle();
    private long lastReplyMs = 0;
    // Tracked separately because a blocked public reply just updated lastReplyMs milliseconds earlier.
    private long lastDmMs = 0;
    private boolean wasEmpty = true;
    private long snapshotUntil = 0;
    private long lastSave = 0;
    private volatile boolean started = false;

    @Override
    public boolean enabledSetting() {
        return ToolkitPlugin.CONFIG == null || ToolkitPlugin.CONFIG.chatStatsBot.enabled;
    }

    @Override
    public List<EventConsumer<?>> registerEvents() {
        return List.of(
            of(ClientBotTick.class, this::onTick),
            of(PublicChatEvent.class, this::onChat),
            of(SystemChatEvent.class, this::onSystemChat)
        );
    }

    private void onTick(ClientBotTick event) {
        if (started) return;
        started = true;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            if (!store.isInitialized() || store.isLoadFailed()) return;
            store.save();
        }, "ZenithToolkit-ChatStatsSave"));
        info("ChatStatsBot scheduler started");
        Globals.EXECUTOR.scheduleWithFixedDelay(this::poll, 0, 1, TimeUnit.SECONDS);
    }

    private void ensureLoaded() {
        store.ensureInitialized(this::info);
    }

    private void poll() {
        if (!enabledSetting()) return;
        try {
            ensureLoaded();
            long now = System.currentTimeMillis() / 1000;

            Map<UUID, String> cur = new HashMap<>();
            for (PlayerListEntry e : Globals.CACHE.getTabListCache().getEntries()) {
                if (e.getProfileId() == null || e.getName() == null) continue;
                cur.put(e.getProfileId(), e.getName());
            }

            boolean doSave = false;
            synchronized (lock) {
                if (cur.isEmpty()) {
                    if (!wasEmpty) {
                        long closeAt = store.getLastTick() > 0 ? store.getLastTick() : now;
                        if (store.closeAllOpen(closeAt)) {
                            doSave = true;
                        }
                        known.clear();
                        if (store.hasPendingChanges()) doSave = true;
                    }
                    wasEmpty = true;
                } else {
                    if (wasEmpty) {
                        known.clear();
                        wasEmpty = false;
                        snapshotUntil = now + SETTLE_SEC;
                    }
                    boolean snapshot = now < snapshotUntil;

                    for (var c : cur.entrySet()) {
                        if (known.containsKey(c.getKey())) continue;
                        PlayerStore.PlayerRecord p = store.resolve(c.getKey(), c.getValue(), now);
                        if (p == null) continue;
                        p.last = now;
                        if (snapshot) {
                            if (p.sess == 0) p.sess = now;
                        } else {
                            p.joins++;
                            p.sess = now;
                        }
                        p.markDirty();
                    }
                    for (var k : known.entrySet()) {
                        if (cur.containsKey(k.getKey())) continue;
                        PlayerStore.PlayerRecord p = store.getActiveForLeave(k.getKey(), k.getValue());
                        if (p == null) p = store.resolve(k.getKey(), k.getValue(), now);
                        if (p == null) continue;
                        if (p.sess > 0) {
                            p.play += Math.max(0, now - p.sess);
                            p.sess = 0;
                        }
                        p.last = now;
                        p.markDirty();
                    }
                    known.clear();
                    known.putAll(cur);
                    store.setLastTick(now);

                    if (now - lastSave >= SAVE_EVERY_SEC && store.hasPendingChanges()) {
                        lastSave = now;
                        doSave = true;
                    }
                }
            }
            if (doSave) store.save();
        } catch (Throwable t) {
            try { info("ChatStatsBot poll ERROR: " + t); } catch (Throwable ignored) {}
            t.printStackTrace();
        }
    }

    private void onChat(PublicChatEvent e) {
        try {
            ensureLoaded();
            PlayerListEntry s = e.sender();
            if (s == null || s.getName() == null || e.message() == null) return;
            String name = s.getName();
            String msg = e.message();
            String prefix = "<" + name + "> ";
            if (msg.startsWith(prefix)) msg = msg.substring(prefix.length());
            msg = msg.trim();
            if (msg.isEmpty()) return;

            long now = System.currentTimeMillis() / 1000;
            synchronized (lock) {
                if (recentReplies.contains(msg)) return;
                PlayerStore.PlayerRecord p = store.resolve(s.getProfileId(), name, now);
                if (p != null) {
                    p.msgs++;
                    p.last = now;
                    p.markDirty();
                }
            }
            if (msg.startsWith("!")) handleCommand(name, msg);
        } catch (Throwable t) {
            try { info("ChatStatsBot chat ERROR: " + t); } catch (Throwable ignored) {}
            t.printStackTrace();
        }
    }

    private RateLimitDmThrottle.BlockReason acquirePublicCooldownOrReason(String sender) {
        long nowMs = System.currentTimeMillis();
        String key = sender.toLowerCase(Locale.ROOT);
        synchronized (lock) {
            if (nowMs - lastReplyMs < GLOBAL_COOLDOWN_MS) return RateLimitDmThrottle.BlockReason.GLOBAL;
            Long last = userLast.get(key);
            if (last != null && nowMs - last < USER_COOLDOWN_MS) return RateLimitDmThrottle.BlockReason.PER_USER;
            lastReplyMs = nowMs;
            if (userLast.size() > 1000) {
                userLast.entrySet().removeIf(e -> nowMs - e.getValue() >= USER_COOLDOWN_MS);
                if (userLast.size() > 1000) {
                    String oldestKey = null;
                    long oldestTime = Long.MAX_VALUE;
                    for (var entry : userLast.entrySet()) {
                        if (entry.getValue() < oldestTime) {
                            oldestTime = entry.getValue();
                            oldestKey = entry.getKey();
                        }
                    }
                    if (oldestKey != null) userLast.remove(oldestKey);
                }
            }
            userLast.put(key, nowMs);
            return null;
        }
    }

    static boolean isRateLimitDmEligible(ToolkitConfig.ChatStatsBotConfig.RateLimitDm cfg,
                                         RateLimitDmThrottle.BlockReason reason) {
        return cfg != null && RateLimitDmThrottle.shouldRouteToDm(
            cfg.enabled, cfg.onGlobalLimit, cfg.onPerUserLimit, reason);
    }

    private void handleCommand(String sender, String text) {
        String[] parts = text.substring(1).trim().split("\\s+");
        if (parts.length == 0 || parts[0].isEmpty()) return;
        String cmd = parts[0].toLowerCase(Locale.ROOT);
        if (!COMMANDS.contains(cmd)) return;
        String reply = buildReply(cmd, parts, sender);
        if (reply == null) return;

        RateLimitDmThrottle.BlockReason blocked = acquirePublicCooldownOrReason(sender);
        if (blocked == null) {
            sendReply(sender, reply);
            return;
        }

        if (!isRateLimitDmEligible(rateLimitConfig(), blocked)) {
            return;
        }
        DmReason reason = blocked == RateLimitDmThrottle.BlockReason.GLOBAL ? DmReason.GLOBAL : DmReason.PER_USER;
        trySendDm(sender, reply, reason);
    }

    private String buildReply(String cmd, String[] parts, String sender) {
        if (cmd.equals("seed")) {
            String seed = (ToolkitPlugin.CONFIG != null) ? ToolkitPlugin.CONFIG.chatStatsBot.worldSeed : "0";
            if (seed == null || seed.isBlank() || seed.equals("0")) return null;
            return "World seed: " + seed;
        }
        if (cmd.equals("help") || cmd.equals("commands")) {
            return "Commands: !joindate/!jd, !lastseen/!ls, !info/!inf/!i, !deaths, !kills, "
                + "!playtime/!pt, !message/!messages/!msg, !top kills/deaths/messages/playtime, !seed";
        }
        if (cmd.equals("top")) return top(parts.length > 1 ? parts[1].toLowerCase(Locale.ROOT) : "");

        String target = parts.length > 1 ? parts[1] : sender;
        if (!TARGET.matcher(target).matches()) return null;
        long now = System.currentTimeMillis() / 1000;

        switch (cmd) {
            case "joindate": case "jd":
                return withPlayer(target, p -> p.first == 0 ? "No record found."
                    : target + " first seen: " + fmtTs(p.first));
            case "lastseen": case "ls":
                return withPlayer(target, p -> p.sess > 0 ? target + " is online now"
                    : target + " last seen: " + fmtTs(p.last));
            case "playtime": case "pt":
                return withPlayer(target, p -> target + ": playtime " + fmtDur(play(p, now)));
            case "message": case "messages": case "msg":
                return withPlayer(target, p -> target + ": " + p.msgs + " messages");
            case "deaths": {
                Integer d = DEATHS_CACHE.lookup(target);
                return d == null ? "No death record found." : target + ": " + d + " deaths";
            }
            case "kills": {
                Integer k = applyKillOffset(target, KILLS_CACHE.lookup(target), activeKillOffsets(now));
                return k == null ? "No kill record found." : target + ": " + k + " kills";
            }
            case "info": case "inf": case "i": case "stats": {
                Integer d = DEATHS_CACHE.lookup(target);
                Integer k = applyKillOffset(target, KILLS_CACHE.lookup(target), activeKillOffsets(now));
                String dp = d != null ? ", deaths " + d : "";
                String kp = k != null ? ", kills " + k : "";
                return withPlayer(target, p -> target + ": " + p.msgs + " messages, joined " + p.joins
                    + "x, playtime " + fmtDur(play(p, now)) + dp + kp + ", first seen " + fmtTs(p.first)
                    + ", last seen " + (p.sess > 0 ? "online now" : fmtTs(p.last)));
            }
            default:
                return null;
        }
    }

    private String withPlayer(String target, Function<PlayerStore.PlayerRecord, String> f) {
        synchronized (lock) {
            PlayerStore.PlayerRecord p = store.find(target);
            if (p == null) return "No record found.";
            return f.apply(p);
        }
    }

    private String top(String sub) {
        long now = System.currentTimeMillis() / 1000;
        if (sub.equals("kills")) {
            return KILLS_CACHE.top("Top kills: ", "No kill data available.", activeKillOffsets(now));
        }
        if (sub.equals("deaths")) return DEATHS_CACHE.top("Top deaths: ", "No death data available.");
        if (sub.equals("messages") || sub.equals("msg")) {
            List<Map.Entry<String, Long>> list = store.top(false, 3, now);
            if (list.isEmpty()) return "No message data available.";
            StringBuilder sb = new StringBuilder("Top messages: ");
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(list.get(i).getKey()).append(" (").append(list.get(i).getValue()).append(")");
            }
            return sb.toString();
        }
        if (sub.equals("playtime") || sub.equals("pt")) {
            List<Map.Entry<String, Long>> list = store.top(true, 3, now);
            if (list.isEmpty()) return "No playtime data available.";
            StringBuilder sb = new StringBuilder("Top playtime: ");
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(list.get(i).getKey()).append(" (").append(fmtDur(list.get(i).getValue())).append(")");
            }
            return sb.toString();
        }
        return "Usage: !top kills / deaths / messages / playtime";
    }

    private static String sanitizeReplyBody(String reply) {
        if (reply == null) return "";
        String out = reply.replaceAll("\\p{Cntrl}", "");
        if (out.length() > 200) out = out.substring(0, 200);
        return out;
    }

    private void recordLoopSuppression(String out) {
        synchronized (lock) {
            recentReplies.addLast(out);
            while (recentReplies.size() > 20) recentReplies.removeFirst();
        }
    }

    private void sendReply(String sender, String reply) {
        String out = sanitizeReplyBody(reply);
        if (out.isEmpty() || out.startsWith("/") || out.startsWith("!")) return;

        recordLoopSuppression(out);

        if (!Files.exists(ENABLE_FILE)) {
            info("[DRY-RUN] Reply for " + sender + ": " + out);
            return;
        }
        var antiSpamCfg = antiSpamConfig();
        if (antiSpamCfg != null && antiSpamCfg.enabled) {
            antiSpam.registerSent(sender, out, System.currentTimeMillis());
        }
        sendClientPacketAsync(new ServerboundChatPacket(out));
    }

    private static ToolkitConfig.ChatStatsBotConfig.AntiSpamDm antiSpamConfig() {
        if (ToolkitPlugin.CONFIG == null || ToolkitPlugin.CONFIG.chatStatsBot == null) {
            return null;
        }
        return ToolkitPlugin.CONFIG.chatStatsBot.antiSpamDm;
    }

    private static ToolkitConfig.ChatStatsBotConfig.RateLimitDm rateLimitConfig() {
        if (ToolkitPlugin.CONFIG == null || ToolkitPlugin.CONFIG.chatStatsBot == null) {
            return null;
        }
        return ToolkitPlugin.CONFIG.chatStatsBot.rateLimitDm;
    }

    private static String botUsername() {
        if (Globals.CACHE != null && Globals.CACHE.getProfileCache() != null) {
            var profile = Globals.CACHE.getProfileCache().getProfile();
            if (profile != null && profile.getName() != null && !profile.getName().isBlank()) {
                return profile.getName();
            }
        }
        if (Globals.CONFIG != null && Globals.CONFIG.authentication != null) {
            return Globals.CONFIG.authentication.username;
        }
        return null;
    }

    private boolean tryAcquireAntiSpamDmRateLimits(long nowMs, int maxPerMinute) {
        synchronized (lock) {
            if (nowMs - lastDmMs < GLOBAL_COOLDOWN_MS) return false;
            if (!antiSpam.allowDm(nowMs, maxPerMinute)) return false;
            lastDmMs = nowMs;
            if (nowMs > lastReplyMs) lastReplyMs = nowMs;
            return true;
        }
    }

    static String resolveRateLimitTemplate(ToolkitConfig.ChatStatsBotConfig.RateLimitDm rl,
                                             ToolkitConfig.ChatStatsBotConfig.AntiSpamDm antiSpamCfg) {
        if (rl != null && rl.dmCommandTemplate != null && !rl.dmCommandTemplate.isBlank()) {
            return rl.dmCommandTemplate;
        }
        return antiSpamCfg != null ? antiSpamCfg.dmCommandTemplate : null;
    }

    private boolean trySendDm(String player, String message, DmReason reason) {
        String cleanOut = sanitizeReplyBody(message);
        if (cleanOut.isEmpty() || cleanOut.startsWith("/") || cleanOut.startsWith("!")) return false;

        if (!AntiSpamDmHandler.isValidPlayerName(player)) {
            if (reason == DmReason.ANTI_SPAM) {
                warn("Anti-spam DM skipped for invalid player name: {}", player);
            } else {
                debug("Rate-limit DM skipped for invalid player name: {}", player);
            }
            return false;
        }

        String botName = botUsername();
        if (botName != null && !botName.isBlank() && player.equalsIgnoreCase(botName)) {
            return false;
        }

        var antiSpamCfg = antiSpamConfig();
        var rl = rateLimitConfig();
        String template;
        if (reason == DmReason.ANTI_SPAM) {
            if (antiSpamCfg == null) return false;
            template = antiSpamCfg.dmCommandTemplate;
        } else {
            if (rl == null) return false;
            template = resolveRateLimitTemplate(rl, antiSpamCfg);
        }

        String cmd = AntiSpamDmHandler.buildCommand(template, player, cleanOut, 200);
        if (cmd.isEmpty()) return false;

        long nowMs = System.currentTimeMillis();
        if (reason == DmReason.ANTI_SPAM) {
            if (!tryAcquireAntiSpamDmRateLimits(nowMs, antiSpamCfg.maxDmPerMinute)) {
                info("Anti-spam DM rate-limited for {}", player);
                return false;
            }
        } else {
            if (!rateLimitThrottle.tryAcquire(player, nowMs, rl.perPlayerDmCooldownMs, rl.maxDmPerMinute, rl.maxDmPerMinutePerPlayer)) {
                debug("Rate-limit DM throttled for {} (reason={})", player, reason);
                return false;
            }
        }
        return dispatchDm(player, cmd, cleanOut, reason);
    }

    private boolean dispatchDm(String player, String cmd, String cleanOut, DmReason reason) {
        if (reason != DmReason.ANTI_SPAM) {
            recordLoopSuppression(cleanOut);
        }
        if (!Files.exists(ENABLE_FILE)) {
            String label = reason == DmReason.ANTI_SPAM ? "Anti-spam" : "Rate-limit";
            info("[DRY-RUN] " + label + " DM for " + player + ": " + cmd);
            return true;
        }
        if (reason != DmReason.ANTI_SPAM) {
            info("Rate-limit DM -> {} (reason={})", player, reason);
        }
        // Do not update lastReplyMs or register pending anti-spam entries for DMs to avoid blocking public chat or looping.
        sendClientPacketAsync(new ServerboundChatPacket(cmd));
        return true;
    }

    private void onSystemChat(SystemChatEvent event) {
        if (!enabledSetting()) return;
        var cfg = antiSpamConfig();
        if (cfg == null || !cfg.enabled || event == null) return;

        try {
            String plainText = null;
            if (event.component() != null) {
                plainText = ComponentSerializer.serializePlain(event.component());
            }
            if (plainText == null || plainText.isEmpty()) {
                plainText = event.message();
            }
            if (!AntiSpamDmHandler.isWarning(plainText, cfg.warningText, cfg.fallbackKeyword)) {
                return;
            }

            long nowMs = System.currentTimeMillis();
            AntiSpamDmHandler.PendingReply pending = antiSpam.claimLatest(nowMs, cfg.detectionWindowMs);
            if (pending == null) return;
            trySendDm(pending.playerName, pending.message, DmReason.ANTI_SPAM);
        } catch (Throwable t) {
            try { info("ChatStatsBot system chat ERROR: " + t); } catch (Throwable ignored) {}
            t.printStackTrace();
        }
    }

    private static long play(PlayerStore.PlayerRecord p, long now) {
        return p.livePlaytime(now);
    }

    private static String fmtTs(long epoch) {
        if (epoch <= 0) return "unknown";
        if (ToolkitPlugin.CONFIG == null || ToolkitPlugin.CONFIG.chatStatsBot.useSystemTimezone) {
            return Instant.ofEpochSecond(epoch).atZone(java.time.ZoneId.systemDefault()).format(TS_FMT);
        }
        int offset = Math.max(-18, Math.min(18, ToolkitPlugin.CONFIG.chatStatsBot.utcOffsetHours));
        return Instant.ofEpochSecond(epoch).atOffset(ZoneOffset.ofHours(offset)).format(TS_FMT);
    }

    static String fmtDur(long sec) {
        long h = sec / 3600;
        long m = (sec % 3600) / 60;
        return h > 0 ? h + "h" + m + "m" : m + "m";
    }
}
