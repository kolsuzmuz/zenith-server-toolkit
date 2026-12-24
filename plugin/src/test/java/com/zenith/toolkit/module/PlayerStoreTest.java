package com.zenith.toolkit.module;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlayerStoreTest {

    @TempDir
    Path tempDir;

    private PlayerStore newStore(Object lock, int cacheSize) {
        return new PlayerStore(
            tempDir.resolve("players.tsv"),
            tempDir.resolve("players_seed.tsv"),
            tempDir.resolve("players.tsv.tmp"),
            lock,
            cacheSize
        );
    }

    @Test
    void testStartupDoesNotHoldHistoricalPlayersInMemoryAndRecoversOpenSessions() throws IOException {
        Path file = tempDir.resolve("players.tsv");
        StringBuilder sb = new StringBuilder();
        sb.append("#v2 uuid|name|first|last|msgs|joins|play|sess|oldnames\n");
        sb.append("#lastTick|2000\n");
        for (int i = 0; i < 500; i++) {
            sb.append("|Player").append(i).append("|1000|1500|").append(i).append("|1|100|0|\n");
        }
        // One unclosed session left from an abrupt crash (sess=1900, lastTick=2000 -> +100s)
        String crashUuid = UUID.randomUUID().toString();
        sb.append(crashUuid).append("|CrashPlayer|1000|1900|5|2|50|1900|\n");
        Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);

        Object lock = new Object();
        PlayerStore store = newStore(lock, 32);
        PlayerStore.InitStats stats = store.ensureInitialized(null);

        assertNotNull(stats);
        assertEquals(501, stats.totalPlayers);
        assertEquals(1, stats.withUuid);
        assertEquals(1, stats.recoveredSessions);
        // After crash recovery flush, active set is empty and cache stays bounded
        assertEquals(0, store.activeCount());
        assertTrue(store.readCacheCount() <= 32);

        synchronized (lock) {
            PlayerStore.PlayerRecord recovered = store.find("CrashPlayer");
            assertNotNull(recovered);
            assertEquals(150, recovered.play);
            assertEquals(0, recovered.sess);

            // Query 100 different offline players and verify LRU cache stays strictly capped at 32
            for (int i = 0; i < 100; i++) {
                PlayerStore.PlayerRecord p = store.find("Player" + i);
                assertNotNull(p);
                assertEquals(i, p.msgs);
            }
        }
        assertEquals(0, store.activeCount());
        assertEquals(32, store.readCacheCount());
    }

    @Test
    void testLegacyUuidUpgradeAndRenameReplaceExistingDiskRowWithoutDuplicates() throws IOException {
        Path file = tempDir.resolve("players.tsv");
        Files.writeString(file,
            "#v2 uuid|name|first|last|msgs|joins|play|sess|oldnames\n"
                + "#lastTick|1000\n"
                + "|Steve|100|500|10|2|300|0|\n"
                + "|OtherGuy|100|500|1|1|10|0|\n",
            StandardCharsets.UTF_8);

        Object lock = new Object();
        PlayerStore store = newStore(lock, 32);
        store.ensureInitialized(null);

        UUID steveUuid = UUID.fromString("11111111-2222-3333-4444-555555555555");
        synchronized (lock) {
            PlayerStore.PlayerRecord p = store.resolve(steveUuid, "Steve", 2000);
            assertNotNull(p);
            assertEquals(steveUuid.toString(), p.uuid);
            assertEquals(10, p.msgs);
            p.msgs++;
            p.joins++;
            p.sess = 2000;
            p.markDirty();
        }
        store.save();

        // Reload in a fresh store and verify no duplicate Steve line
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        long dataLines = lines.stream().filter(l -> !l.startsWith("#") && !l.isBlank()).count();
        assertEquals(2, dataLines);

        // Now Steve renames to SuperSteve while online, then leaves
        synchronized (lock) {
            PlayerStore.PlayerRecord renamed = store.resolve(steveUuid, "SuperSteve", 2050);
            assertNotNull(renamed);
            assertEquals("SuperSteve", renamed.name);
            assertTrue(renamed.hasOldNameIgnoreCase("Steve"));
            renamed.play += 50;
            renamed.sess = 0;
            renamed.last = 2050;
            renamed.markDirty();
        }
        store.save();

        // Offline saved record is evicted from active set
        assertEquals(0, store.activeCount());

        // Fresh store can look up by both new name and old name, still only 2 data rows
        List<String> linesAfterRename = Files.readAllLines(file, StandardCharsets.UTF_8);
        long dataLinesAfterRename = linesAfterRename.stream().filter(l -> !l.startsWith("#") && !l.isBlank()).count();
        assertEquals(2, dataLinesAfterRename);

        Object lock2 = new Object();
        PlayerStore reloaded = newStore(lock2, 32);
        reloaded.ensureInitialized(null);
        synchronized (lock2) {
            PlayerStore.PlayerRecord byNew = reloaded.find("supersteve");
            assertNotNull(byNew);
            assertEquals(steveUuid.toString(), byNew.uuid);
            assertEquals(11, byNew.msgs);
            assertEquals(350, byNew.play);

            PlayerStore.PlayerRecord byOld = reloaded.find("steve");
            assertNotNull(byOld);
            assertEquals("SuperSteve", byOld.name);
        }
    }

    @Test
    void testTopMergesActiveAndDiskRecordsWithoutDoubleCounting() throws IOException {
        Path file = tempDir.resolve("players.tsv");
        UUID aliceUuid = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
        Files.writeString(file,
            "#v2 uuid|name|first|last|msgs|joins|play|sess|oldnames\n"
                + "#lastTick|1000\n"
                + aliceUuid + "|Alice|100|900|50|5|1000|0|\n"
                + "|Bob|100|900|80|5|2000|0|\n"
                + "|Charlie|100|900|40|5|500|0|\n"
                + "|Dave|100|900|10|1|100|0|\n",
            StandardCharsets.UTF_8);

        Object lock = new Object();
        PlayerStore store = newStore(lock, 32);
        store.ensureInitialized(null);

        // Alice comes online and overtakes Bob in both messages and live playtime (not yet saved to disk)
        synchronized (lock) {
            PlayerStore.PlayerRecord alice = store.resolve(aliceUuid, "Alice", 1000);
            alice.msgs = 95;
            alice.sess = 1000;
            alice.markDirty();
        }

        // At now=2500, Alice live playtime = 1000 + 1500 = 2500 > Bob (2000)
        List<Map.Entry<String, Long>> topMsgs = store.top(false, 3, 2500);
        assertEquals(3, topMsgs.size());
        assertEquals("Alice", topMsgs.get(0).getKey());
        assertEquals(95L, topMsgs.get(0).getValue());
        assertEquals("Bob", topMsgs.get(1).getKey());
        assertEquals(80L, topMsgs.get(1).getValue());
        assertEquals("Charlie", topMsgs.get(2).getKey());
        assertEquals(40L, topMsgs.get(2).getValue());

        List<Map.Entry<String, Long>> topPlay = store.top(true, 3, 2500);
        assertEquals(3, topPlay.size());
        assertEquals("Alice", topPlay.get(0).getKey());
        assertEquals(2500L, topPlay.get(0).getValue());
        assertEquals("Bob", topPlay.get(1).getKey());
        assertEquals(2000L, topPlay.get(1).getValue());
        assertEquals("Charlie", topPlay.get(2).getKey());
        assertEquals(500L, topPlay.get(2).getValue());
    }

    @Test
    void testSeedV1MigrationAndTurkishLocaleSafety() throws IOException {
        Path seed = tempDir.resolve("players_seed.tsv");
        Files.writeString(seed,
            "#lastTick|0\n"
                + "IPlayer|100|200|12|3|400|0\n",
            StandardCharsets.UTF_8);

        Locale prev = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            Object lock = new Object();
            PlayerStore store = newStore(lock, 32);
            store.ensureInitialized(null);

            synchronized (lock) {
                PlayerStore.PlayerRecord p = store.find("iplayer");
                assertNotNull(p);
                assertEquals("IPlayer", p.name);
                assertEquals(12, p.msgs);

                PlayerStore.PlayerRecord resolved = store.resolve(null, "IPlayer", 300);
                resolved.msgs++;
                resolved.markDirty();
            }
            store.save();

            Path file = tempDir.resolve("players.tsv");
            assertTrue(Files.exists(file));
            String content = Files.readString(file, StandardCharsets.UTF_8);
            assertTrue(content.contains("|IPlayer|100|200|13|3|400|0|"));
        } finally {
            Locale.setDefault(prev);
        }
    }

    @Test
    void testUuidRecordTakesPrecedenceOverLegacyDuplicateName() throws IOException {
        Path file = tempDir.resolve("players.tsv");
        UUID u = UUID.fromString("12345678-1234-1234-1234-1234567890ab");
        Files.writeString(file,
            "#v2 uuid|name|first|last|msgs|joins|play|sess|oldnames\n"
                + "#lastTick|1000\n"
                + "|DupName|100|200|1|1|10|0|\n"
                + u + "|DupName|100|900|99|5|500|0|\n",
            StandardCharsets.UTF_8);

        Object lock = new Object();
        PlayerStore store = newStore(lock, 32);
        store.ensureInitialized(null);
        synchronized (lock) {
            PlayerStore.PlayerRecord p = store.find("dupname");
            assertNotNull(p);
            assertEquals(u.toString(), p.uuid);
            assertEquals(99, p.msgs);
        }
    }

    @Test
    void testCloseAllOpenAndSaveSkipsNoOpWrites() throws IOException {
        Path file = tempDir.resolve("players.tsv");
        Files.writeString(file,
            "#v2 uuid|name|first|last|msgs|joins|play|sess|oldnames\n"
                + "#lastTick|1000\n"
                + "|Solo|100|200|1|1|10|0|\n",
            StandardCharsets.UTF_8);
        long initialMtime = Files.getLastModifiedTime(file).toMillis();

        Object lock = new Object();
        PlayerStore store = newStore(lock, 32);
        store.ensureInitialized(null);
        assertFalse(store.hasPendingChanges());
        store.save();
        assertEquals(initialMtime, Files.getLastModifiedTime(file).toMillis());

        UUID u = UUID.randomUUID();
        synchronized (lock) {
            PlayerStore.PlayerRecord p = store.resolve(u, "OnlineGuy", 2000);
            p.sess = 2000;
            p.markDirty();
            assertTrue(store.closeAllOpen(2120));
            assertEquals(120, p.play);
            assertEquals(0, p.sess);
        }
        store.save();
        assertEquals(0, store.activeCount());
    }

    @Test
    void testScoreFileCacheStreamingLookupAndTopRefresh() throws IOException {
        Path scoreFile = tempDir.resolve("scoreboard_deaths.log");
        Files.writeString(scoreFile,
            "Alice : 5\n"
                + "Bob : 12\n"
                + "alice : 9\n"
                + "Charlie : 3\n"
                + "Dave : 20\n",
            StandardCharsets.UTF_8);

        ChatStatsBot.ScoreFileCache cache = new ChatStatsBot.ScoreFileCache(scoreFile);
        assertEquals(9, cache.lookup("ALICE"));
        assertEquals(20, cache.lookup("dave"));
        assertNull(cache.lookup("Nobody"));
        assertEquals("Top deaths: Dave (20), Bob (12), Alice (9)",
            cache.top("Top deaths: ", "No death data available."));

        // Update file and verify top invalidates on size/mtime change
        Files.writeString(scoreFile,
            "Alice : 50\n"
                + "Bob : 12\n"
                + "Charlie : 3\n"
                + "Dave : 20\n"
                + "Eve : 1\n",
            StandardCharsets.UTF_8);
        assertEquals("Top deaths: Alice (50), Dave (20), Bob (12)",
            cache.top("Top deaths: ", "No death data available."));
    }
}
