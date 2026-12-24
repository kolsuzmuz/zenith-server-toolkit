package com.zenith.toolkit.module;

import com.zenith.toolkit.ToolkitConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ToolkitModulesTest {

    @Test
    void testCleanNameStripsFormattingAndControlChars() {
        assertNull(ScoreboardDeathLogger.cleanName(null));
        assertNull(ScoreboardDeathLogger.cleanName("   "));
        assertNull(ScoreboardDeathLogger.cleanName("§a§l\r\n\t"));
        assertEquals("Steve", ScoreboardDeathLogger.cleanName("§a§lSteve§r"));
        assertEquals("Clan - Player", ScoreboardDeathLogger.cleanName("Clan : Player\n"));
    }

    @Test
    void testFmtDurFormatsHoursAndMinutes() {
        assertEquals("0m", ChatStatsBot.fmtDur(0));
        assertEquals("0m", ChatStatsBot.fmtDur(59));
        assertEquals("45m", ChatStatsBot.fmtDur(45 * 60));
        assertEquals("2h5m", ChatStatsBot.fmtDur(2 * 3600 + 5 * 60));
    }

    @Test
    void testKillDisplayOffsetActiveAndExpiration() {
        var entry = new ToolkitConfig.ChatStatsBotConfig.KillDisplayOffset();
        entry.player = "PlayerB";
        entry.offset = 500;
        entry.untilEpochSeconds = 2000L;

        Map<String, Integer> beforeExpiry = ChatStatsBot.activeKillOffsets(List.of(entry), 1999L);
        assertEquals(0, ChatStatsBot.applyKillOffset("playerb", 500, beforeExpiry));
        assertEquals(7, ChatStatsBot.applyKillOffset("PLAYERB", 507, beforeExpiry));
        assertEquals(0, ChatStatsBot.applyKillOffset("PlayerB", 100, beforeExpiry));
        assertEquals(900, ChatStatsBot.applyKillOffset("PlayerA", 900, beforeExpiry));
        assertNull(ChatStatsBot.applyKillOffset("PlayerB", null, beforeExpiry));

        Map<String, Integer> atExpiry = ChatStatsBot.activeKillOffsets(List.of(entry), 2000L);
        assertEquals(507, ChatStatsBot.applyKillOffset("PlayerB", 507, atExpiry));
    }

    @Test
    void testScoreFileCacheTopAppliesOffsetsAndInvalidatesOnExpiry(@TempDir Path tempDir) throws Exception {
        Path kills = tempDir.resolve("scoreboard_kills.log");
        Files.writeString(kills, String.join("\n",
            "PlayerA : 1000",
            "PlayerB : 900",
            "playerb : 500",
            "PlayerC : 400",
            "PlayerD : 300"
        ) + "\n", StandardCharsets.UTF_8);

        var cache = new ChatStatsBot.ScoreFileCache(kills);
        var entry = new ToolkitConfig.ChatStatsBotConfig.KillDisplayOffset();
        entry.player = "PlayerB";
        entry.offset = 900;
        entry.untilEpochSeconds = 5000L;

        // While offset is active, PlayerB has effective score 0 and drops out of top 3
        String maskedTop = cache.top("Top kills: ", "empty",
            ChatStatsBot.activeKillOffsets(List.of(entry), 4999L));
        assertEquals("Top kills: PlayerA (1000), PlayerC (400), PlayerD (300)", maskedTop);

        // Once expired, cache invalidates immediately even though file did not change
        String restoredTop = cache.top("Top kills: ", "empty",
            ChatStatsBot.activeKillOffsets(List.of(entry), 5000L));
        assertEquals("Top kills: PlayerA (1000), PlayerB (900), PlayerC (400)", restoredTop);

        // If PlayerB earns additional kills during offset window, they are reflected above 0 and preserved after expiry
        Files.writeString(kills, String.join("\n",
            "PlayerA : 1000",
            "PlayerB : 915",
            "PlayerC : 400",
            "PlayerD : 300"
        ) + "\n", StandardCharsets.UTF_8);

        assertEquals(15, ChatStatsBot.applyKillOffset("PlayerB", cache.lookup("PlayerB"),
            ChatStatsBot.activeKillOffsets(List.of(entry), 4999L)));
        assertEquals("Top kills: PlayerA (1000), PlayerC (400), PlayerD (300)",
            cache.top("Top kills: ", "empty", ChatStatsBot.activeKillOffsets(List.of(entry), 4999L)));
        assertEquals("Top kills: PlayerA (1000), PlayerB (915), PlayerC (400)",
            cache.top("Top kills: ", "empty", ChatStatsBot.activeKillOffsets(List.of(entry), 5000L)));
    }
}
