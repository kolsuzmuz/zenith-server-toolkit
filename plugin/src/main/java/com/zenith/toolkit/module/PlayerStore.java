package com.zenith.toolkit.module;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Disk-backed store for {@code players.tsv} that keeps only currently online/dirty
 * players plus a small bounded LRU read cache in memory instead of loading every
 * historical player record into heap permanently.
 */
final class PlayerStore {
    static final int DEFAULT_READ_CACHE_SIZE = 256;
    private static final String HEADER_V2 = "#v2 uuid|name|first|last|msgs|joins|play|sess|oldnames";
    private static final Pattern SAFE_NAME = Pattern.compile("^[A-Za-z0-9_.]{1,32}$");

    static final class PlayerRecord {
        String uuid = "";
        String name;
        private List<String> oldNames;
        long first, last, msgs, joins, play, sess;

        // Identity currently persisted on disk; null when brand new (not yet saved).
        String diskUuid;
        String diskNameLower;
        boolean dirty;
        long modSeq;

        List<String> oldNames() {
            return oldNames == null ? Collections.emptyList() : oldNames;
        }

        boolean hasOldNameIgnoreCase(String candidate) {
            if (oldNames == null || candidate == null) return false;
            for (String n : oldNames) {
                if (n.equalsIgnoreCase(candidate)) return true;
            }
            return false;
        }

        void addOldNameIfAbsent(String oldName) {
            if (oldName == null || oldName.isEmpty()) return;
            if (oldNames == null) oldNames = new ArrayList<>(2);
            for (String n : oldNames) {
                if (n.equalsIgnoreCase(oldName)) return;
            }
            oldNames.add(oldName);
        }

        void removeOldNameIgnoreCase(String target) {
            if (oldNames == null || target == null) return;
            oldNames.removeIf(n -> n.equalsIgnoreCase(target));
            if (oldNames.isEmpty()) oldNames = null;
        }

        void markDirty() {
            this.dirty = true;
            this.modSeq++;
        }

        long livePlaytime(long now) {
            return play + (sess > 0 ? Math.max(0, now - sess) : 0);
        }

        PlayerRecord snapshotForSave() {
            PlayerRecord copy = new PlayerRecord();
            copy.uuid = this.uuid;
            copy.name = this.name;
            copy.oldNames = (this.oldNames == null || this.oldNames.isEmpty()) ? null : new ArrayList<>(this.oldNames);
            copy.first = this.first;
            copy.last = this.last;
            copy.msgs = this.msgs;
            copy.joins = this.joins;
            copy.play = this.play;
            copy.sess = this.sess;
            copy.diskUuid = this.diskUuid;
            copy.diskNameLower = this.diskNameLower;
            copy.modSeq = this.modSeq;
            return copy;
        }
    }

    private static final class SaveEntry {
        final PlayerRecord live;
        final PlayerRecord snap;

        SaveEntry(PlayerRecord live, PlayerRecord snap) {
            this.live = live;
            this.snap = snap;
        }
    }

    static final class InitStats {
        final int totalPlayers;
        final int withUuid;
        final int recoveredSessions;
        final Path source;

        InitStats(int totalPlayers, int withUuid, int recoveredSessions, Path source) {
            this.totalPlayers = totalPlayers;
            this.withUuid = withUuid;
            this.recoveredSessions = recoveredSessions;
            this.source = source;
        }
    }

    private final Path file;
    private final Path seedFile;
    private final Path tmpFile;
    private final int maxReadCacheSize;
    private final Object lock;
    private final Object saveLock = new Object();

    // Pinned records: currently online (sess > 0) OR dirty (not yet flushed to disk).
    private final Set<PlayerRecord> activeRecords = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<String, PlayerRecord> activeByUuid = new HashMap<>();
    private final Map<String, PlayerRecord> activeByName = new HashMap<>();

    // Bounded LRU cache for read-only offline player lookups.
    private final LinkedHashMap<String, PlayerRecord> readCache;

    private boolean initialized = false;
    private volatile boolean loadFailed = false;
    private long lastTick = 0;
    private boolean lastTickDirty = false;
    private boolean needsInitialMigration = false;

    PlayerStore(Path file, Path seedFile, Path tmpFile, Object sharedLock) {
        this(file, seedFile, tmpFile, sharedLock, DEFAULT_READ_CACHE_SIZE);
    }

    PlayerStore(Path file, Path seedFile, Path tmpFile, Object sharedLock, int maxReadCacheSize) {
        this.file = file;
        this.seedFile = seedFile;
        this.tmpFile = tmpFile;
        this.lock = sharedLock;
        this.maxReadCacheSize = Math.max(16, maxReadCacheSize);
        this.readCache = new LinkedHashMap<>(64, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, PlayerRecord> eldest) {
                return size() > PlayerStore.this.maxReadCacheSize;
            }
        };
    }

    private Path sourceFile() {
        if (Files.exists(file)) return file;
        if (seedFile != null && Files.exists(seedFile)) return seedFile;
        return null;
    }

    boolean isLoadFailed() {
        return loadFailed;
    }

    boolean isInitialized() {
        synchronized (lock) {
            return initialized;
        }
    }

    long getLastTick() {
        synchronized (lock) {
            return lastTick;
        }
    }

    void setLastTick(long tick) {
        synchronized (lock) {
            if (tick != this.lastTick) {
                this.lastTick = tick;
                this.lastTickDirty = true;
            }
        }
    }

    int activeCount() {
        synchronized (lock) {
            return activeRecords.size();
        }
    }

    int readCacheCount() {
        synchronized (lock) {
            return readCache.size();
        }
    }

    /**
     * Scans the backing TSV once on startup to validate readability, capture {@code #lastTick},
     * and recover any unclosed sessions ({@code sess > 0}) left by an unexpected shutdown.
     * Does not keep clean historical records in memory.
     */
    InitStats ensureInitialized(Consumer<String> logger) {
        boolean needSave = false;
        InitStats stats = null;
        synchronized (lock) {
            if (initialized) return null;
            initialized = true;
            Path src = sourceFile();
            if (src == null) return new InitStats(0, 0, 0, file);

            long tick = 0;
            int total = 0;
            int withUuid = 0;
            List<PlayerRecord> openOnDisk = new ArrayList<>();
            try (BufferedReader br = Files.newBufferedReader(src, StandardCharsets.UTF_8)) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.startsWith("#lastTick|")) {
                        try {
                            tick = Long.parseLong(line.substring(10).trim());
                        } catch (NumberFormatException ignored) {}
                        continue;
                    }
                    if (line.isEmpty() || line.startsWith("#")) continue;

                    // Fast scan without allocating PlayerRecord unless sess > 0
                    LineSummary summary = inspectLineForInit(line);
                    if (summary == null) continue;
                    total++;
                    if (summary.hasUuid) withUuid++;
                    if (summary.sess > 0) {
                        PlayerRecord rec = parseLine(line);
                        if (rec != null) openOnDisk.add(rec);
                    }
                }
            } catch (IOException e) {
                loadFailed = true;
                if (logger != null) {
                    logger.accept("ChatStatsBot: could not read " + src + " (" + e
                        + "). Saving is disabled to protect your existing data; fix the file and restart the proxy.");
                }
                return null;
            }

            this.lastTick = tick;
            if (!Files.exists(file) && src.equals(seedFile)) {
                this.needsInitialMigration = true;
            }

            for (PlayerRecord p : openOnDisk) {
                if (p.sess > 0) {
                    if (tick > p.sess) p.play += tick - p.sess;
                    p.sess = 0;
                    p.markDirty();
                    registerActive(p, false);
                    needSave = true;
                }
            }
            stats = new InitStats(total, withUuid, openOnDisk.size(), src);
        }

        if (needSave) {
            save();
        }
        if (logger != null && stats != null) {
            logger.accept("ChatStatsBot indexed " + stats.totalPlayers + " players (" + stats.source
                + "), with UUID: " + stats.withUuid
                + (stats.recoveredSessions > 0 ? ", recovered open sessions: " + stats.recoveredSessions : ""));
        }
        return stats;
    }

    private void registerActive(PlayerRecord p, boolean forceName) {
        activeRecords.add(p);
        if (!p.uuid.isEmpty()) {
            activeByUuid.put(p.uuid, p);
        }
        String key = lower(p.name);
        readCache.remove(key);
        PlayerRecord existing = activeByName.get(key);
        if (forceName || existing == null || existing.uuid.isEmpty()) {
            activeByName.put(key, p);
        }
    }

    private void cacheClean(PlayerRecord p) {
        if (p == null || p.name == null || p.name.isEmpty()) return;
        String key = lower(p.name);
        if (activeByName.containsKey(key)) return;
        readCache.put(key, p);
    }

    private PlayerRecord newActive(String uuid, String name, long now) {
        PlayerRecord p = new PlayerRecord();
        p.uuid = uuid;
        p.name = name;
        p.first = now;
        p.diskUuid = null;
        p.diskNameLower = null;
        p.markDirty();
        registerActive(p, true);
        return p;
    }

    private void renameActive(PlayerRecord p, String newName) {
        String oldKey = lower(p.name);
        if (activeByName.get(oldKey) == p) {
            activeByName.remove(oldKey);
        }
        readCache.remove(oldKey);
        p.addOldNameIfAbsent(p.name);
        p.removeOldNameIgnoreCase(newName);
        p.name = newName;
        String newKey = lower(newName);
        readCache.remove(newKey);
        activeByName.put(newKey, p);
        p.markDirty();
    }

    /**
     * Resolves a player for mutation (join/leave/chat), promoting the record into the active set.
     * Caller must hold {@code lock}.
     */
    PlayerRecord resolve(UUID id, String name, long now) {
        if (name == null || !SAFE_NAME.matcher(name).matches()) return null;
        String key = lower(name);

        if (id == null) {
            PlayerRecord active = activeByName.get(key);
            if (active != null) return active;

            PlayerRecord cached = readCache.remove(key);
            if (cached != null) {
                registerActive(cached, false);
                return cached;
            }

            PlayerRecord fromDisk = scanDiskForName(name, false);
            if (fromDisk != null) {
                if (!fromDisk.uuid.isEmpty()) {
                    PlayerRecord byU = activeByUuid.get(fromDisk.uuid);
                    if (byU != null) return byU;
                }
                registerActive(fromDisk, false);
                return fromDisk;
            }
            return newActive("", name, now);
        }

        String u = id.toString();
        PlayerRecord active = activeByUuid.get(u);
        if (active != null) {
            if (!active.name.equalsIgnoreCase(name)) {
                renameActive(active, name);
            } else if (!active.name.equals(name)) {
                active.name = name;
                active.markDirty();
            }
            return active;
        }

        // Check clean read cache for exact UUID match before hitting disk
        PlayerRecord cachedByName = readCache.get(key);
        if (cachedByName != null && u.equals(cachedByName.uuid)) {
            readCache.remove(key);
            if (!cachedByName.name.equals(name)) {
                cachedByName.name = name;
                cachedByName.markDirty();
            }
            registerActive(cachedByName, true);
            return cachedByName;
        }

        // Single disk pass searching for both exact UUID match and legacy empty-UUID name match
        DiskResolveResult disk = scanDiskForResolve(u, name);
        if (disk.uuidMatch != null) {
            PlayerRecord p = disk.uuidMatch;
            registerActive(p, true);
            if (!p.name.equalsIgnoreCase(name)) {
                renameActive(p, name);
            } else if (!p.name.equals(name)) {
                p.name = name;
                p.markDirty();
            }
            return p;
        }

        PlayerRecord activeLegacy = activeByName.get(key);
        if (activeLegacy != null && activeLegacy.uuid.isEmpty()) {
            activeLegacy.uuid = u;
            activeLegacy.name = name;
            activeByUuid.put(u, activeLegacy);
            activeLegacy.markDirty();
            return activeLegacy;
        }

        if (disk.legacyNameMatch != null) {
            PlayerRecord legacy = disk.legacyNameMatch;
            // Preserve diskUuid="" and diskNameLower so stream-merge replaces the legacy line on disk
            legacy.uuid = u;
            legacy.name = name;
            legacy.markDirty();
            registerActive(legacy, true);
            return legacy;
        }

        return newActive(u, name, now);
    }

    /**
     * Looks up a currently active player by UUID or name (used on player leave).
     * Caller must hold {@code lock}.
     */
    PlayerRecord getActiveForLeave(UUID id, String name) {
        if (id != null) {
            PlayerRecord p = activeByUuid.get(id.toString());
            if (p != null) return p;
        }
        if (name != null) {
            return activeByName.get(lower(name));
        }
        return null;
    }

    /**
     * Read-only lookup by current name or historical {@code oldNames}.
     * Caller must hold {@code lock}.
     */
    PlayerRecord find(String target) {
        if (target == null || target.isEmpty()) return null;
        String key = lower(target);

        PlayerRecord active = activeByName.get(key);
        if (active != null) return active;

        PlayerRecord cached = readCache.get(key);
        if (cached != null) return cached;

        for (PlayerRecord p : activeRecords) {
            if (p.hasOldNameIgnoreCase(target)) return p;
        }

        PlayerRecord fromDisk = scanDiskForName(target, true);
        if (fromDisk == null) return null;

        // If the disk row belongs to an active record (e.g. recently renamed), return the fresher active record
        if (!fromDisk.uuid.isEmpty()) {
            PlayerRecord live = activeByUuid.get(fromDisk.uuid);
            if (live != null) return live;
        }
        for (PlayerRecord p : activeRecords) {
            if (matchesActiveRecord(p, fromDisk.uuid, fromDisk.name)) {
                return p;
            }
        }

        cacheClean(fromDisk);
        return fromDisk;
    }

    /**
     * Closes all currently open sessions (called when the bot disconnects).
     * Caller must hold {@code lock}.
     */
    boolean closeAllOpen(long at) {
        boolean changed = false;
        for (PlayerRecord p : activeRecords) {
            if (p.sess > 0) {
                if (at > p.sess) p.play += at - p.sess;
                p.sess = 0;
                p.markDirty();
                changed = true;
            }
        }
        return changed;
    }

    /**
     * Streams the top {@code limit} players by message count or live playtime,
     * merging in-memory active records with unmodified disk rows without loading all rows into RAM.
     */
    List<Map.Entry<String, Long>> top(boolean byPlaytime, int limit, long now) {
        if (limit <= 0) return Collections.emptyList();

        List<PlayerRecord> activeSnaps = new ArrayList<>();
        Map<String, PlayerRecord> activeByCurUuid = new HashMap<>();
        Map<String, PlayerRecord> activeByDiskUuid = new HashMap<>();
        Map<String, PlayerRecord> activeByDiskEmptyName = new HashMap<>();
        Map<String, PlayerRecord> activeByCurEmptyName = new HashMap<>();

        synchronized (lock) {
            for (PlayerRecord p : activeRecords) {
                PlayerRecord snap = p.snapshotForSave();
                activeSnaps.add(snap);
                if (!snap.uuid.isEmpty()) activeByCurUuid.put(snap.uuid, snap);
                else activeByCurEmptyName.put(lower(snap.name), snap);
                if (snap.diskUuid != null && !snap.diskUuid.isEmpty()) activeByDiskUuid.put(snap.diskUuid, snap);
                if ("".equals(snap.diskUuid) && snap.diskNameLower != null) {
                    activeByDiskEmptyName.put(snap.diskNameLower, snap);
                }
            }
        }

        List<Map.Entry<String, Long>> topList = new ArrayList<>(limit + 1);
        Path src = sourceFile();
        if (src != null) {
            try (BufferedReader br = Files.newBufferedReader(src, StandardCharsets.UTF_8)) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    LineMetric metric = extractMetric(line, byPlaytime, now);
                    if (metric == null) continue;

                    // Skip disk rows superseded by an active in-memory record
                    if (!metric.uuid.isEmpty()) {
                        if (activeByCurUuid.containsKey(metric.uuid) || activeByDiskUuid.containsKey(metric.uuid)) {
                            continue;
                        }
                    } else {
                        String nl = lower(metric.name);
                        if (activeByDiskEmptyName.containsKey(nl) || activeByCurEmptyName.containsKey(nl)) {
                            continue;
                        }
                    }

                    if (metric.value > 0) {
                        offerTop(topList, metric.name, metric.value, limit);
                    }
                }
            } catch (IOException ignored) {
                // Fall back to active in-memory records
            }
        }

        for (PlayerRecord snap : activeSnaps) {
            long val = byPlaytime ? snap.livePlaytime(now) : snap.msgs;
            if (val > 0) {
                offerTop(topList, snap.name, val, limit);
            }
        }

        return topList;
    }

    private static void offerTop(List<Map.Entry<String, Long>> topList, String name, long value, int limit) {
        if (topList.size() == limit && value <= topList.get(limit - 1).getValue()) {
            return;
        }
        topList.add(Map.entry(name, value));
        topList.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        while (topList.size() > limit) {
            topList.remove(topList.size() - 1);
        }
    }

    boolean hasPendingChanges() {
        synchronized (lock) {
            if (needsInitialMigration || lastTickDirty) return true;
            for (PlayerRecord p : activeRecords) {
                if (p.dirty) return true;
            }
            return false;
        }
    }

    /**
     * Atomically stream-merges dirty records into {@code players.tsv} without holding {@code lock}
     * during file I/O, then evicts flushed offline records from the active set into the bounded LRU cache.
     */
    void save() {
        synchronized (saveLock) {
            saveLocked();
        }
    }

    private void saveLocked() {
        if (loadFailed) return;

        List<SaveEntry> dirtyEntries = new ArrayList<>();
        long snapshotTick;
        boolean doWrite;
        synchronized (lock) {
            snapshotTick = this.lastTick;
            for (PlayerRecord p : activeRecords) {
                if (p.dirty) {
                    dirtyEntries.add(new SaveEntry(p, p.snapshotForSave()));
                }
            }
            doWrite = !dirtyEntries.isEmpty() || lastTickDirty || needsInitialMigration;
        }

        if (!doWrite) return;

        Map<String, SaveEntry> byDiskUuid = new HashMap<>();
        Map<String, SaveEntry> byCurrentUuid = new HashMap<>();
        Map<String, SaveEntry> byDiskEmptyName = new HashMap<>();
        Map<String, SaveEntry> byCurrentEmptyName = new HashMap<>();

        for (SaveEntry entry : dirtyEntries) {
            PlayerRecord s = entry.snap;
            if (s.diskUuid != null && !s.diskUuid.isEmpty()) {
                byDiskUuid.put(s.diskUuid, entry);
            }
            if (!s.uuid.isEmpty()) {
                byCurrentUuid.put(s.uuid, entry);
            } else {
                byCurrentEmptyName.put(lower(s.name), entry);
            }
            if ("".equals(s.diskUuid) && s.diskNameLower != null) {
                byDiskEmptyName.put(s.diskNameLower, entry);
            }
        }

        Set<SaveEntry> written = Collections.newSetFromMap(new IdentityHashMap<>());
        Path src = sourceFile();

        try (BufferedWriter bw = Files.newBufferedWriter(tmpFile, StandardCharsets.UTF_8)) {
            bw.write(HEADER_V2);
            bw.write('\n');
            bw.write("#lastTick|");
            bw.write(Long.toString(snapshotTick));
            bw.write('\n');

            if (src != null) {
                try (BufferedReader br = Files.newBufferedReader(src, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        if (line.isEmpty() || line.startsWith("#")) continue;
                        LineIdentity id = extractIdentity(line);
                        if (id == null) continue;

                        SaveEntry match = null;
                        if (!id.uuid.isEmpty()) {
                            match = byDiskUuid.get(id.uuid);
                            if (match == null) match = byCurrentUuid.get(id.uuid);
                        } else {
                            String nl = lower(id.name);
                            match = byDiskEmptyName.get(nl);
                            if (match == null) match = byCurrentEmptyName.get(nl);
                        }

                        if (match != null) {
                            if (written.add(match)) {
                                writeRecordLine(bw, match.snap);
                            }
                        } else if (id.isV2) {
                            bw.write(line);
                            bw.write('\n');
                        } else {
                            PlayerRecord parsed = parseLine(line);
                            if (parsed != null) {
                                writeRecordLine(bw, parsed);
                            }
                        }
                    }
                }
            }

            for (SaveEntry entry : dirtyEntries) {
                if (written.add(entry)) {
                    writeRecordLine(bw, entry.snap);
                }
            }
        } catch (IOException e) {
            try { Files.deleteIfExists(tmpFile); } catch (IOException ignored) {}
            e.printStackTrace();
            return;
        }

        try {
            Files.move(tmpFile, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            try {
                Files.move(tmpFile, file, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ex) {
                ex.printStackTrace();
                return;
            }
        }

        synchronized (lock) {
            this.needsInitialMigration = false;
            if (this.lastTick == snapshotTick) {
                this.lastTickDirty = false;
            }

            for (SaveEntry entry : dirtyEntries) {
                PlayerRecord live = entry.live;
                PlayerRecord snap = entry.snap;
                live.diskUuid = snap.uuid;
                live.diskNameLower = lower(snap.name);
                if (live.modSeq == snap.modSeq) {
                    live.dirty = false;
                }
            }

            // Release clean offline records from active memory into bounded readCache
            Iterator<PlayerRecord> it = activeRecords.iterator();
            while (it.hasNext()) {
                PlayerRecord p = it.next();
                if (!p.dirty && p.sess == 0) {
                    it.remove();
                    if (!p.uuid.isEmpty() && activeByUuid.get(p.uuid) == p) {
                        activeByUuid.remove(p.uuid);
                    }
                    String key = lower(p.name);
                    if (activeByName.get(key) == p) {
                        activeByName.remove(key);
                    }
                    cacheClean(p);
                }
            }
        }
    }

    private static void writeRecordLine(BufferedWriter bw, PlayerRecord p) throws IOException {
        bw.write(p.uuid);
        bw.write('|');
        bw.write(p.name);
        bw.write('|');
        bw.write(Long.toString(p.first));
        bw.write('|');
        bw.write(Long.toString(p.last));
        bw.write('|');
        bw.write(Long.toString(p.msgs));
        bw.write('|');
        bw.write(Long.toString(p.joins));
        bw.write('|');
        bw.write(Long.toString(p.play));
        bw.write('|');
        bw.write(Long.toString(p.sess));
        bw.write('|');
        List<String> olds = p.oldNames();
        for (int i = 0; i < olds.size(); i++) {
            if (i > 0) bw.write(',');
            bw.write(olds.get(i));
        }
        bw.write('\n');
    }

    private static boolean matchesActiveRecord(PlayerRecord active, String diskUuid, String diskName) {
        if (diskUuid != null && !diskUuid.isEmpty()) {
            return diskUuid.equals(active.uuid) || diskUuid.equals(active.diskUuid);
        }
        String nl = lower(diskName);
        if ("".equals(active.diskUuid) && nl.equals(active.diskNameLower)) return true;
        return active.uuid.isEmpty() && nl.equals(lower(active.name));
    }

    private static final class DiskResolveResult {
        PlayerRecord uuidMatch;
        PlayerRecord legacyNameMatch;
    }

    private DiskResolveResult scanDiskForResolve(String uuid, String name) {
        DiskResolveResult res = new DiskResolveResult();
        Path src = sourceFile();
        if (src == null) return res;

        try (BufferedReader br = Files.newBufferedReader(src, StandardCharsets.UTF_8)) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty() || line.startsWith("#")) continue;
                LineIdentity id = extractIdentity(line);
                if (id == null) continue;

                if (!id.uuid.isEmpty()) {
                    if (id.uuid.equals(uuid)) {
                        res.uuidMatch = parseLine(line);
                        return res;
                    }
                } else if (res.legacyNameMatch == null && id.name.equalsIgnoreCase(name)) {
                    res.legacyNameMatch = parseLine(line);
                }
            }
        } catch (IOException ignored) {}
        return res;
    }

    private PlayerRecord scanDiskForName(String target, boolean searchOldNames) {
        Path src = sourceFile();
        if (src == null) return null;

        PlayerRecord bestDirect = null;
        PlayerRecord oldNameMatch = null;
        try (BufferedReader br = Files.newBufferedReader(src, StandardCharsets.UTF_8)) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty() || line.startsWith("#")) continue;
                LineIdentity id = extractIdentity(line);
                if (id == null) continue;

                if (id.name.equalsIgnoreCase(target)) {
                    PlayerRecord parsed = parseLine(line);
                    if (parsed != null) {
                        if (!parsed.uuid.isEmpty()) {
                            return parsed; // UUID-backed exact match wins immediately
                        }
                        if (bestDirect == null) {
                            bestDirect = parsed;
                        }
                    }
                } else if (searchOldNames && oldNameMatch == null && id.hasOldNames
                    && containsIgnoreCaseInTail(line, target)) {
                    PlayerRecord parsed = parseLine(line);
                    if (parsed != null && parsed.hasOldNameIgnoreCase(target)) {
                        oldNameMatch = parsed;
                    }
                }
            }
        } catch (IOException ignored) {}

        return bestDirect != null ? bestDirect : oldNameMatch;
    }

    private static boolean containsIgnoreCaseInTail(String line, String target) {
        int lastPipe = line.lastIndexOf('|');
        if (lastPipe < 0 || lastPipe + 1 >= line.length()) return false;
        int len = target.length();
        int start = lastPipe + 1;
        int end = line.length();
        // Check comma-separated tokens in oldnames without allocating arrays
        int tokenStart = start;
        for (int i = start; i <= end; i++) {
            if (i == end || line.charAt(i) == ',') {
                if (i - tokenStart == len && line.regionMatches(true, tokenStart, target, 0, len)) {
                    return true;
                }
                tokenStart = i + 1;
            }
        }
        return false;
    }

    private static final class LineSummary {
        final boolean hasUuid;
        final long sess;

        LineSummary(boolean hasUuid, long sess) {
            this.hasUuid = hasUuid;
            this.sess = sess;
        }
    }

    private static LineSummary inspectLineForInit(String line) {
        int p0 = line.indexOf('|');
        if (p0 < 0) return null;
        int p1 = line.indexOf('|', p0 + 1);
        if (p1 < 0) return null;
        int p2 = line.indexOf('|', p1 + 1);
        if (p2 < 0) return null;
        int p3 = line.indexOf('|', p2 + 1);
        if (p3 < 0) return null;
        int p4 = line.indexOf('|', p3 + 1);
        if (p4 < 0) return null;
        int p5 = line.indexOf('|', p4 + 1);
        if (p5 < 0) return null;

        int p6 = line.indexOf('|', p5 + 1);
        int p7 = (p6 >= 0) ? line.indexOf('|', p6 + 1) : -1;

        boolean isV2 = p7 >= 0;
        int nameStart = isV2 ? p0 + 1 : 0;
        int nameEnd = isV2 ? p1 : p0;
        if (nameEnd <= nameStart) return null;

        int sessStart = isV2 ? p6 + 1 : p5 + 1;
        int sessEnd = isV2 ? p7 : (p6 >= 0 ? p6 : line.length());
        long sess;
        try {
            sess = Long.parseLong(line, sessStart, sessEnd, 10);
        } catch (NumberFormatException e) {
            return null;
        }
        return new LineSummary(isV2 && p0 > 0, sess);
    }

    private static final class LineIdentity {
        final String uuid;
        final String name;
        final boolean isV2;
        final boolean hasOldNames;

        LineIdentity(String uuid, String name, boolean isV2, boolean hasOldNames) {
            this.uuid = uuid;
            this.name = name;
            this.isV2 = isV2;
            this.hasOldNames = hasOldNames;
        }
    }

    private static LineIdentity extractIdentity(String line) {
        int p0 = line.indexOf('|');
        if (p0 < 0) return null;
        int p1 = line.indexOf('|', p0 + 1);
        if (p1 < 0) return null;
        int p2 = line.indexOf('|', p1 + 1);
        if (p2 < 0) return null;
        int p3 = line.indexOf('|', p2 + 1);
        if (p3 < 0) return null;
        int p4 = line.indexOf('|', p3 + 1);
        if (p4 < 0) return null;
        int p5 = line.indexOf('|', p4 + 1);
        if (p5 < 0) return null;
        int p6 = line.indexOf('|', p5 + 1);
        int p7 = (p6 >= 0) ? line.indexOf('|', p6 + 1) : -1;

        if (p7 >= 0) {
            // v2: uuid|name|first|last|msgs|joins|play|sess|oldnames
            String name = line.substring(p0 + 1, p1);
            if (name.isEmpty()) return null;
            String uuid = p0 == 0 ? "" : line.substring(0, p0);
            boolean hasOldNames = (p7 + 1) < line.length();
            return new LineIdentity(uuid, name, true, hasOldNames);
        }
        // v1: name|first|last|msgs|joins|play|sess
        String name = line.substring(0, p0);
        if (name.isEmpty()) return null;
        return new LineIdentity("", name, false, false);
    }

    private static final class LineMetric {
        final String uuid;
        final String name;
        final long value;

        LineMetric(String uuid, String name, long value) {
            this.uuid = uuid;
            this.name = name;
            this.value = value;
        }
    }

    private static LineMetric extractMetric(String line, boolean byPlaytime, long now) {
        int p0 = line.indexOf('|');
        if (p0 < 0) return null;
        int p1 = line.indexOf('|', p0 + 1);
        if (p1 < 0) return null;
        int p2 = line.indexOf('|', p1 + 1);
        if (p2 < 0) return null;
        int p3 = line.indexOf('|', p2 + 1);
        if (p3 < 0) return null;
        int p4 = line.indexOf('|', p3 + 1);
        if (p4 < 0) return null;
        int p5 = line.indexOf('|', p4 + 1);
        if (p5 < 0) return null;
        int p6 = line.indexOf('|', p5 + 1);
        int p7 = (p6 >= 0) ? line.indexOf('|', p6 + 1) : -1;

        boolean isV2 = p7 >= 0;
        String uuid = (isV2 && p0 > 0) ? line.substring(0, p0) : "";
        String name = isV2 ? line.substring(p0 + 1, p1) : line.substring(0, p0);
        if (name.isEmpty()) return null;

        try {
            if (!byPlaytime) {
                int mStart = isV2 ? p3 + 1 : p2 + 1;
                int mEnd = isV2 ? p4 : p3;
                long msgs = Long.parseLong(line, mStart, mEnd, 10);
                return new LineMetric(uuid, name, msgs);
            } else {
                int playStart = isV2 ? p5 + 1 : p4 + 1;
                int playEnd = isV2 ? p6 : p5;
                int sessStart = isV2 ? p6 + 1 : p5 + 1;
                int sessEnd = isV2 ? p7 : (p6 >= 0 ? p6 : line.length());
                long play = Long.parseLong(line, playStart, playEnd, 10);
                long sess = Long.parseLong(line, sessStart, sessEnd, 10);
                long total = play + (sess > 0 ? Math.max(0, now - sess) : 0);
                return new LineMetric(uuid, name, total);
            }
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static PlayerRecord parseLine(String line) {
        if (line == null || line.isEmpty() || line.startsWith("#")) return null;
        String[] f = line.split("\\|", -1);
        int o;
        PlayerRecord p = new PlayerRecord();
        if (f.length >= 9) {
            p.uuid = f[0];
            o = 1;
        } else if (f.length >= 7) {
            p.uuid = "";
            o = 0;
        } else {
            return null;
        }
        try {
            p.name = f[o];
            p.first = Long.parseLong(f[o + 1]);
            p.last = Long.parseLong(f[o + 2]);
            p.msgs = Long.parseLong(f[o + 3]);
            p.joins = Long.parseLong(f[o + 4]);
            p.play = Long.parseLong(f[o + 5]);
            p.sess = Long.parseLong(f[o + 6]);
        } catch (NumberFormatException ex) {
            return null;
        }
        if (f.length >= 9 && !f[8].isEmpty()) {
            for (String n : f[8].split(",")) {
                if (!n.isEmpty()) p.addOldNameIfAbsent(n);
            }
        }
        if (p.name == null || p.name.isEmpty()) return null;
        p.diskUuid = p.uuid;
        p.diskNameLower = lower(p.name);
        return p;
    }

    private static String lower(String s) {
        return s.toLowerCase(Locale.ROOT);
    }
}
