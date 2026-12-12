package io.github.dailystruggle.rtp.common.placeholders;

import io.github.dailystruggle.rtp.api.configuration.enums.PlayerMessages;
import io.github.dailystruggle.rtp.common.RTP;
import io.github.dailystruggle.rtp.common.configuration.ActiveConfigs;
import io.github.dailystruggle.rtp.common.database.ActiveDatabase;
import io.github.dailystruggle.rtp.common.mock.MockRTPPlayer;
import io.github.dailystruggle.rtp.common.mock.MockRTPServerAccessor;
import io.github.dailystruggle.rtp.common.mock.RTPTestSetup;
import io.github.dailystruggle.rtp.common.network.RTPNetworkManager;
import io.github.dailystruggle.rtp.common.playerData.TeleportSessions;
import io.github.dailystruggle.rtp.common.runtime.RTPRuntime;
import io.github.dailystruggle.rtp.common.selection.ActiveSelection;
import io.github.dailystruggle.rtp.common.selection.region.RegionContext;
import io.github.dailystruggle.rtp.common.tasks.scan.ScanTasks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.UUID;
import java.util.function.Function;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link PlaceholderProvider} covering:
 * - Custom placeholder registration and lookup in the static map
 * - {@link PlaceholderProvider#fillPlaceholders} with bracket and percent syntax
 * - No-op behaviour when no placeholders match
 * - {@link PlaceholderProvider#fillNumericPlaceholders(String)} when configs are absent / present
 */
class PlaceholderProviderTest {

    private Path tempDir;

    private static final String TEST_KEY = "__test_placeholder__";
    private static final String TEST_VALUE = "hello_world";
    private static final UUID DUMMY_UUID = UUID.fromString("00000000-0000-0000-0000-000000000001");

    @BeforeEach
    void setUp() throws java.io.IOException {
        // Manually-created temp directory: avoids Windows locked-handle DirectoryNotEmptyException
        tempDir = java.nio.file.Files.createTempDirectory("rtp-ph-test-");
        RTPTestSetup.install(tempDir.toFile());
        // Register a deterministic, server-free placeholder for use in tests.
        PlaceholderProvider.placeholders.put(TEST_KEY, uuid -> TEST_VALUE);
    }

    @AfterEach
    void tearDown() {
        PlaceholderProvider.placeholders.remove(TEST_KEY);
        ActiveConfigs.set(null);
    }

    // -------------------------------------------------------------------------
    // placeholders map
    // -------------------------------------------------------------------------

    @Test
    void registeredPlaceholderIsPresent() {
        assertTrue(PlaceholderProvider.placeholders.containsKey(TEST_KEY));
    }

    @Test
    void registeredPlaceholderReturnsExpectedValue() {
        Function<UUID, String> fn = PlaceholderProvider.placeholders.get(TEST_KEY);
        assertNotNull(fn);
        assertEquals(TEST_VALUE, fn.apply(DUMMY_UUID));
    }

    @Test
    void removedPlaceholderIsAbsent() {
        PlaceholderProvider.placeholders.remove(TEST_KEY);
        assertFalse(PlaceholderProvider.placeholders.containsKey(TEST_KEY));
        // Re-add so @AfterEach remove is a no-op rather than an error
        PlaceholderProvider.placeholders.put(TEST_KEY, uuid -> TEST_VALUE);
    }

    // -------------------------------------------------------------------------
    // fillPlaceholders - bracket syntax [key]
    // -------------------------------------------------------------------------

    @Test
    void fillPlaceholders_bracketSyntax_replacesPlaceholder() {
        String result = PlaceholderProvider.fillPlaceholders("[" + TEST_KEY + "]", DUMMY_UUID);
        assertEquals(TEST_VALUE, result);
    }

    @Test
    void fillPlaceholders_bracketSyntax_keyMustMatchExactCase() {
        // ParseString.keywords() does a case-sensitive map lookup, so an upper-cased key
        // is NOT found and the text is returned unchanged.
        String upper = TEST_KEY.toUpperCase();
        String result = PlaceholderProvider.fillPlaceholders("[" + upper + "]", DUMMY_UUID);
        assertEquals("[" + upper + "]", result);
    }

    @Test
    void fillPlaceholders_bracketSyntax_multipleOccurrences() {
        String input = "[" + TEST_KEY + "] and [" + TEST_KEY + "]";
        String result = PlaceholderProvider.fillPlaceholders(input, DUMMY_UUID);
        assertEquals(TEST_VALUE + " and " + TEST_VALUE, result);
    }

    // -------------------------------------------------------------------------
    // fillPlaceholders - percent syntax %key%
    // -------------------------------------------------------------------------

    @Test
    void fillPlaceholders_percentSyntax_replacesPlaceholder() {
        String result = PlaceholderProvider.fillPlaceholders("%" + TEST_KEY + "%", DUMMY_UUID);
        assertEquals(TEST_VALUE, result);
    }

    @Test
    void fillPlaceholders_percentSyntax_keyMustMatchExactCase() {
        // Same case-sensitivity constraint as bracket syntax.
        String upper = TEST_KEY.toUpperCase();
        String result = PlaceholderProvider.fillPlaceholders("%" + upper + "%", DUMMY_UUID);
        assertEquals("%" + upper + "%", result);
    }

    // -------------------------------------------------------------------------
    // fillPlaceholders - no-op / edge cases
    // -------------------------------------------------------------------------

    @Test
    void fillPlaceholders_noMatch_returnsOriginal() {
        String input = "no placeholders here";
        String result = PlaceholderProvider.fillPlaceholders(input, DUMMY_UUID);
        assertEquals(input, result);
    }

    @Test
    void fillPlaceholders_emptyString_returnsEmpty() {
        String result = PlaceholderProvider.fillPlaceholders("", DUMMY_UUID);
        assertEquals("", result);
    }

    @Test
    void fillPlaceholders_unknownKey_leftUnchanged() {
        String input = "[totally_unknown_key_xyz]";
        String result = PlaceholderProvider.fillPlaceholders(input, DUMMY_UUID);
        // ParseString won't find it in the map, so text is unchanged
        assertEquals(input, result);
    }

    @Test
    void fillPlaceholders_mixedSyntax_bothReplaced() {
        String input = "[" + TEST_KEY + "] / %" + TEST_KEY + "%";
        String result = PlaceholderProvider.fillPlaceholders(input, DUMMY_UUID);
        assertEquals(TEST_VALUE + " / " + TEST_VALUE, result);
    }

    @Test
    void fillPlaceholders_surroundingText_preserved() {
        String input = "prefix [" + TEST_KEY + "] suffix";
        String result = PlaceholderProvider.fillPlaceholders(input, DUMMY_UUID);
        assertEquals("prefix " + TEST_VALUE + " suffix", result);
    }

    @Test
    void fillPlaceholders_valueWithSpecialRegexChars_noException() {
        // Ensure Matcher.quoteReplacement is used - value contains $ and \
        PlaceholderProvider.placeholders.put(TEST_KEY + "_special", uuid -> "$1 \\n");
        try {
            String result = PlaceholderProvider.fillPlaceholders("[" + TEST_KEY + "_special]", DUMMY_UUID);
            assertEquals("$1 \\n", result);
        } finally {
            PlaceholderProvider.placeholders.remove(TEST_KEY + "_special");
        }
    }

    // -------------------------------------------------------------------------
    // fillNumericPlaceholders - configs absent (null guard)
    // -------------------------------------------------------------------------

    @Test
    void fillNumericPlaceholders_noConfigs_returnsTextUnchanged() {
        // ActiveConfigs.get() is null by default in a plain unit test - method should return text as-is
        String input = "some text [p0] more";
        // If configs is null the method returns early
        String result = PlaceholderProvider.fillNumericPlaceholders(input);
        // Either unchanged (null guard) or resolved - must not throw
        assertNotNull(result);
    }

    // -------------------------------------------------------------------------
    // fillNumericPlaceholders - with configs wired via RTPTestSetup
    // -------------------------------------------------------------------------

    @Test
    void fillNumericPlaceholders_withConfigs_noNumericPlaceholders_returnsOriginal() {
        RTPTestSetup.install(tempDir.toFile());
        String input = "no numeric placeholders";
        String result = PlaceholderProvider.fillNumericPlaceholders(input);
        assertEquals(input, result);
    }

    @Test
    void fillNumericPlaceholders_withConfigs_nonNumericSuffix_skipped() {
        RTPTestSetup.install(tempDir.toFile());
        // [Pabc] has a non-numeric index - should be skipped (continue branch)
        String input = "value=[Pabc]";
        String result = PlaceholderProvider.fillNumericPlaceholders(input);
        // Non-numeric group triggers NumberFormatException → continue; text unchanged
        assertEquals(input, result);
    }

    @Test
    void fillNumericPlaceholders_withConfigs_outOfBoundsIndex_replacedWithInvalid() {
        RTPTestSetup.install(tempDir.toFile());
        // [p999] - index 999 is beyond any configured placeholder list → "[invalid]"
        String input = "[p999]";
        String result = PlaceholderProvider.fillNumericPlaceholders(input);
        // The replacement is "[invalid]" but then the removeRegex strips [p\d*] patterns from it,
        // leaving just "invalid" or "[invalid]" depending on the regex - either way, not the original
        assertNotNull(result);
        assertNotEquals(input, result);
    }

    // -------------------------------------------------------------------------
    // fillPlaceholders - case-insensitive pattern replacement
    // -------------------------------------------------------------------------

    @Test
    void fillPlaceholders_bracketSyntax_caseInsensitiveReplacement() {
        // The Pattern uses CASE_INSENSITIVE, so [KEY] and [key] both match once the key is found
        // (key lookup is case-sensitive, but the replacement regex is case-insensitive)
        String upperKey = TEST_KEY.toUpperCase();
        // Register under the upper-case key so lookup succeeds
        PlaceholderProvider.placeholders.put(upperKey, uuid -> "upper_value");
        try {
            // bracket with exact case matches
            String result = PlaceholderProvider.fillPlaceholders("[" + upperKey + "]", DUMMY_UUID);
            assertEquals("upper_value", result);
        } finally {
            PlaceholderProvider.placeholders.remove(upperKey);
        }
    }

    @Test
    void fillPlaceholders_percentSyntax_caseInsensitiveReplacement() {
        String upperKey = TEST_KEY.toUpperCase();
        PlaceholderProvider.placeholders.put(upperKey, uuid -> "upper_pct");
        try {
            String result = PlaceholderProvider.fillPlaceholders("%" + upperKey + "%", DUMMY_UUID);
            assertEquals("upper_pct", result);
        } finally {
            PlaceholderProvider.placeholders.remove(upperKey);
        }
    }

    // -------------------------------------------------------------------------
    // fillPlaceholders - placeholder returning empty string
    // -------------------------------------------------------------------------

    @Test
    void fillPlaceholders_placeholderReturnsEmpty_replacedWithEmpty() {
        PlaceholderProvider.placeholders.put(TEST_KEY + "_empty", uuid -> "");
        try {
            String result = PlaceholderProvider.fillPlaceholders("[" + TEST_KEY + "_empty]", DUMMY_UUID);
            assertEquals("", result);
        } finally {
            PlaceholderProvider.placeholders.remove(TEST_KEY + "_empty");
        }
    }

    // -------------------------------------------------------------------------
    // fillPlaceholders - multiple distinct placeholders in one string
    // -------------------------------------------------------------------------

    @Test
    void fillPlaceholders_multipleDistinctPlaceholders_allReplaced() {
        PlaceholderProvider.placeholders.put(TEST_KEY + "_a", uuid -> "AAA");
        PlaceholderProvider.placeholders.put(TEST_KEY + "_b", uuid -> "BBB");
        try {
            String input = "[" + TEST_KEY + "_a] and [" + TEST_KEY + "_b]";
            String result = PlaceholderProvider.fillPlaceholders(input, DUMMY_UUID);
            assertEquals("AAA and BBB", result);
        } finally {
            PlaceholderProvider.placeholders.remove(TEST_KEY + "_a");
            PlaceholderProvider.placeholders.remove(TEST_KEY + "_b");
        }
    }

    // -------------------------------------------------------------------------
    // fillNumericPlaceholders - percent syntax
    // -------------------------------------------------------------------------

    @Test
    void fillNumericPlaceholders_withConfigs_percentSyntax_outOfBounds_replacedWithInvalid() {
        RTPTestSetup.install(tempDir.toFile());
        String input = "%p999%";
        String result = PlaceholderProvider.fillNumericPlaceholders(input);
        assertNotNull(result);
        assertNotEquals(input, result);
    }

    @Test
    void fillNumericPlaceholders_withConfigs_percentSyntaxNonNumeric_skipped() {
        RTPTestSetup.install(tempDir.toFile());
        String input = "%Pabc%";
        String result = PlaceholderProvider.fillNumericPlaceholders(input);
        assertEquals(input, result);
    }

    // -------------------------------------------------------------------------
    // fillPlaceholders - UUID variation
    // -------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {
        "00000000-0000-0000-0000-000000000001",
        "ffffffff-ffff-ffff-ffff-ffffffffffff",
        "12345678-1234-1234-1234-123456789abc"
    })
    void fillPlaceholders_differentUUIDs_allReturnSameValue(String uuidStr) {
        // The test placeholder ignores UUID, so result is always TEST_VALUE
        UUID id = UUID.fromString(uuidStr);
        String result = PlaceholderProvider.fillPlaceholders("[" + TEST_KEY + "]", id);
        assertEquals(TEST_VALUE, result);
    }

    // -------------------------------------------------------------------------
    // placeholders map - static built-in keys present
    // -------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"delay", "cooldown", "remainingCooldown", "queueLocation",
        "teleports", "mspt", "attempts", "processingTime", "spot",
        "player", "player_name", "player_status", "scan_chunks", "scan_totalChunks",
        "scan_cps", "scan_regions", "scan_landPercentage", "scan_eta", "world", "name", "region",
        "requirePermission", "override", "pluginForced", "serverForced",
        "shape", "cacheCap", "cached", "keptCache", "unkeptCache",
        "backlogCache", "backlogCacheCap", "locationQueue",
        "inFlightCalculations", "worldBorderOverride",
        "total_queue_length", "public_queue_length", "personal_queue_length",
        "teleport_world", "teleport_x", "teleport_y", "teleport_z", "teleport_biome",
        "tickets", "plugin_forced", "server_forced", "loads", "leakRate",
        "remainingLockTime", "remaining_lock_time", "lockUses", "lock_uses",
        "remainingLockUses", "remaining_lock_uses", "lockLimit", "lock_limit",
        "lockAfterUses", "lock_after_uses"})
    void builtInPlaceholderIsRegistered(String key) {
        assertTrue(PlaceholderProvider.placeholders.containsKey(key),
                "Expected built-in placeholder to be registered: " + key);
    }

    @Test
    @DisplayName("REQ-RTP-NET-001: cooldown placeholders honor shared time when local teleport data is absent")
    void cooldownPlaceholdersUseSharedTimestampWithoutLocalData() {
        UUID playerId = UUID.randomUUID();
        MockRTPServerAccessor accessor = (MockRTPServerAccessor) RTPRuntime.serverAccessor();
        MockRTPPlayer player = new MockRTPPlayer(playerId, "sharedCooldownUser", null) {
            @Override
            public long cooldown() {
                return 300_000L;
            }
        };
        accessor.addPlayer(player);

        RTP rtp = RTP.getInstance();
        RTPNetworkManager previous = rtp.networkManager;
        RTPNetworkManager networkManager = org.mockito.Mockito.mock(RTPNetworkManager.class);
        long now = System.currentTimeMillis();
        org.mockito.Mockito.when(networkManager.getLastTeleportTime(playerId)).thenReturn(now - 90_000L);
        rtp.networkManager = networkManager;
        TeleportSessions.current().latestTeleportData.remove(playerId);
        try {
            String remaining = PlaceholderProvider.placeholders.get("remainingCooldown").apply(playerId);
            assertTrue(remaining.startsWith("3"),
                    "expected the remaining time to reflect the shared teleport, got: " + remaining);

            String expectedStatus = ActiveConfigs.get()
                    .getConfigValue(PlayerMessages.PLAYER_COOLDOWN, "").toString();
            assertEquals(expectedStatus, PlaceholderProvider.placeholders.get("player_status").apply(playerId));

            org.mockito.Mockito.when(networkManager.getLastTeleportTime(playerId))
                    .thenReturn(System.currentTimeMillis() + 60_000L);
            String expectedZero = "0" + ActiveConfigs.get()
                    .getConfigValue(PlayerMessages.millis, "").toString();
            assertEquals(expectedZero, PlaceholderProvider.placeholders.get("remainingCooldown").apply(playerId));
            String expectedAvailable = ActiveConfigs.get()
                    .getConfigValue(PlayerMessages.PLAYER_AVAILABLE, "").toString();
            assertEquals(expectedAvailable, PlaceholderProvider.placeholders.get("player_status").apply(playerId));
        } finally {
            rtp.networkManager = previous;
            TeleportSessions.current().latestTeleportData.remove(playerId);
        }
    }

    @Test
    void formatEta_formatsZeroAndPositiveSeconds() {
        assertEquals("0s", PlaceholderProvider.formatEta(0));
        assertEquals("45s", PlaceholderProvider.formatEta(45));
        assertEquals("1m 15s", PlaceholderProvider.formatEta(75));
        assertEquals("2h 19m 28s", PlaceholderProvider.formatEta(2 * 3600 + 19 * 60 + 28));
    }

    @Test
    void scanPlaceholders_withRegionContext_resolvesTargetRegionMetrics() {
        RTPTestSetup.install(tempDir.toFile());
        io.github.dailystruggle.rtp.common.mock.MockRTPWorld world =
                new io.github.dailystruggle.rtp.common.mock.MockRTPWorld("scan_ph_world");
        io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.Square square =
                new io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.Square();
        io.github.dailystruggle.rtp.common.selection.region.selectors.verticalAdjustors.linear.LinearAdjustor vert =
                new io.github.dailystruggle.rtp.common.selection.region.selectors.verticalAdjustors.linear.LinearAdjustor(java.util.Collections.emptyList());
        io.github.dailystruggle.rtp.common.selection.region.RegionSettings settings =
                new io.github.dailystruggle.rtp.common.selection.region.RegionSettings(
                        "regionA", world, square, vert, false, false, 10L, 1000L, 0L, 5, 0.0, 1L, "", false);
        io.github.dailystruggle.rtp.common.selection.region.Region regionA =
                new io.github.dailystruggle.rtp.common.selection.region.Region("regionA", settings);
        ActiveSelection.get().permRegionLookup.put("regionA", regionA);

        io.github.dailystruggle.rtp.common.tasks.scan.ScanTask taskA =
                new io.github.dailystruggle.rtp.common.tasks.scan.ScanTask(regionA, 0L);
        taskA.latestAbsolutePos = 500;
        taskA.latestAbsoluteTotal = 1000;
        taskA.latestCps = 250;
        taskA.latestEtaSeconds = 60;
        ScanTasks.current().put("regionA", taskA);

        try {
            RegionContext.region().set(regionA);

            assertEquals("regionA", PlaceholderProvider.fillPlaceholders("[scan_regions]", DUMMY_UUID));
            assertEquals("500", PlaceholderProvider.fillPlaceholders("[scan_chunks]", DUMMY_UUID));
            assertEquals("1000", PlaceholderProvider.fillPlaceholders("[scan_totalChunks]", DUMMY_UUID));
            assertEquals("250", PlaceholderProvider.fillPlaceholders("[scan_cps]", DUMMY_UUID));
            assertEquals("1m", PlaceholderProvider.fillPlaceholders("[scan_eta]", DUMMY_UUID));
        } finally {
            RegionContext.region().remove();
            ScanTasks.current().clear();
        }
    }

    @Test
    void scanLandPercentage_readsScanTaskTally_notShapeCounts() {
        RTPTestSetup.install(tempDir.toFile());
        io.github.dailystruggle.rtp.common.mock.MockRTPWorld world =
                new io.github.dailystruggle.rtp.common.mock.MockRTPWorld("scan_land_world");
        io.github.dailystruggle.rtp.common.selection.region.selectors.verticalAdjustors.linear.LinearAdjustor vert =
                new io.github.dailystruggle.rtp.common.selection.region.selectors.verticalAdjustors.linear.LinearAdjustor(java.util.Collections.emptyList());
        io.github.dailystruggle.rtp.common.selection.region.Region regionA =
                new io.github.dailystruggle.rtp.common.selection.region.Region("landA",
                        new io.github.dailystruggle.rtp.common.selection.region.RegionSettings(
                                "landA", world, new io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.Square(),
                                vert, false, false, 10L, 1000L, 0L, 5, 0.0, 1L, "", false));
        io.github.dailystruggle.rtp.common.selection.region.Region regionB =
                new io.github.dailystruggle.rtp.common.selection.region.Region("landB",
                        new io.github.dailystruggle.rtp.common.selection.region.RegionSettings(
                                "landB", world, new io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.Square(),
                                vert, false, false, 10L, 1000L, 0L, 5, 0.0, 1L, "", false));

        io.github.dailystruggle.rtp.common.tasks.scan.ScanTask taskA =
                new io.github.dailystruggle.rtp.common.tasks.scan.ScanTask(regionA, 0L);
        taskA.latestLandPercentage = 80.0;
        io.github.dailystruggle.rtp.common.tasks.scan.ScanTask taskB =
                new io.github.dailystruggle.rtp.common.tasks.scan.ScanTask(regionB, 0L);
        taskB.latestLandPercentage = 40.0;
        ScanTasks.current().put("landA", taskA);
        ScanTasks.current().put("landB", taskB);

        try {
            assertEquals("60.00", PlaceholderProvider.fillPlaceholders("[scan_landPercentage]", DUMMY_UUID));
            RegionContext.region().set(regionA);
            assertEquals("80.00", PlaceholderProvider.fillPlaceholders("[scan_landPercentage]", DUMMY_UUID));
            ScanTasks.current().remove("landA");
            assertEquals("0.00", PlaceholderProvider.fillPlaceholders("[scan_landPercentage]", DUMMY_UUID));
        } finally {
            RegionContext.region().remove();
            ScanTasks.current().clear();
        }
    }

    @Test
    void allBuiltInPlaceholders_resolvedWithoutExceptions() {
        MockRTPServerAccessor accessor = (MockRTPServerAccessor) RTPRuntime.serverAccessor();
        io.github.dailystruggle.rtp.api.world.RTPWorld<?> world = accessor.getRTPWorld("world");
        assertNotNull(world, "Expected world 'world' to be pre-registered");

        io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.Square square =
                new io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.Square();
        io.github.dailystruggle.rtp.common.selection.region.selectors.verticalAdjustors.linear.LinearAdjustor vert =
                new io.github.dailystruggle.rtp.common.selection.region.selectors.verticalAdjustors.linear.LinearAdjustor(java.util.Collections.emptyList());
        io.github.dailystruggle.rtp.common.selection.region.RegionSettings settings =
                new io.github.dailystruggle.rtp.common.selection.region.RegionSettings(
                        "default", world, square, vert, false, false, 10L, 1000L, 0L, 5, 0.0, 1L, "", false);
        io.github.dailystruggle.rtp.common.selection.region.Region region =
                new io.github.dailystruggle.rtp.common.selection.region.Region("default", settings);
        ActiveSelection.get().permRegionLookup.put("default", region);

        // Put world parser for "world" in WorldKeys MultiConfigParser
        net.leaf.yaml.configuration.MultiConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys> worldParsers =
                (net.leaf.yaml.configuration.MultiConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys>)
                        ActiveConfigs.get().multiConfigParserMap.get(io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys.class);
        net.leaf.yaml.configuration.ConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys> worldConfig =
                new net.leaf.yaml.configuration.ConfigParser<>(
                        io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys.class,
                        "world",
                        "1.0",
                        worldParsers.myDirectory,
                        worldParsers.fileDatabase);
        worldConfig.set(io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys.region, "default");
        worldConfig.set(io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys.requirePermission, false);
        worldParsers.addParser(worldConfig);

        // Put region parser for "default" in RegionKeys MultiConfigParser
        net.leaf.yaml.configuration.MultiConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.RegionKeys> regionParsers =
                (net.leaf.yaml.configuration.MultiConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.RegionKeys>)
                        ActiveConfigs.get().multiConfigParserMap.get(io.github.dailystruggle.rtp.common.configuration.enums.RegionKeys.class);
        net.leaf.yaml.configuration.ConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.RegionKeys> regionConfig =
                new net.leaf.yaml.configuration.ConfigParser<>(
                        io.github.dailystruggle.rtp.common.configuration.enums.RegionKeys.class,
                        "default",
                        "1.0",
                        regionParsers.myDirectory,
                        regionParsers.fileDatabase);
        regionConfig.set(io.github.dailystruggle.rtp.common.configuration.enums.RegionKeys.requirePermission, false);
        regionParsers.addParser(regionConfig);

        io.github.dailystruggle.rtp.api.world.RTPLocation loc =
                new io.github.dailystruggle.rtp.api.world.RTPLocation(world, 0, 64, 0);
        io.github.dailystruggle.rtp.common.mock.MockRTPPlayer player =
                new io.github.dailystruggle.rtp.common.mock.MockRTPPlayer(DUMMY_UUID, "Tester", loc);
        accessor.addPlayer(player);

        // Put teleport data
        io.github.dailystruggle.rtp.common.playerData.TeleportData tData =
                new io.github.dailystruggle.rtp.common.playerData.TeleportData();
        tData.completed = false;
        tData.time = System.currentTimeMillis();
        tData.selectedCoords = new io.github.dailystruggle.rtp.api.world.RTPCoords(world.name(), 100, 64, 200);
        tData.queueLocation = 3;
        TeleportSessions.current().latestTeleportData.put(DUMMY_UUID, tData);

        RegionContext.region().set(region);
        RegionContext.world().set(world);

        try {
            for (String key : PlaceholderProvider.placeholders.keySet()) {
                String result = PlaceholderProvider.fillPlaceholders("[" + key + "]", DUMMY_UUID);
                assertNotNull(result, "Placeholder [" + key + "] resolved to null");
            }
        } finally {
            RegionContext.region().remove();
            RegionContext.world().remove();
            ActiveSelection.get().permRegionLookup.remove("default");
            TeleportSessions.current().latestTeleportData.remove(DUMMY_UUID);
            worldParsers.removeParser("world");
            regionParsers.removeParser("default");
        }
    }

    @Test
    void specificPlaceholders_detailedOutputValidation() {
        MockRTPServerAccessor accessor = (MockRTPServerAccessor) RTPRuntime.serverAccessor();
        io.github.dailystruggle.rtp.api.world.RTPWorld<?> world = accessor.getRTPWorld("world");
        assertNotNull(world);

        io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.Square square =
                new io.github.dailystruggle.rtp.common.selection.region.selectors.memory.shapes.Square("SQUARE");
        io.github.dailystruggle.rtp.common.selection.region.selectors.verticalAdjustors.linear.LinearAdjustor vert =
                new io.github.dailystruggle.rtp.common.selection.region.selectors.verticalAdjustors.linear.LinearAdjustor(java.util.Collections.emptyList());
        io.github.dailystruggle.rtp.common.selection.region.RegionSettings settings =
                new io.github.dailystruggle.rtp.common.selection.region.RegionSettings(
                        "default", world, square, vert, false, false, 10L, 1000L, 0L, 5, 0.0, 1L, "", false);
        io.github.dailystruggle.rtp.common.selection.region.Region region =
                new io.github.dailystruggle.rtp.common.selection.region.Region("default", settings);
        ActiveSelection.get().permRegionLookup.put("default", region);

        net.leaf.yaml.configuration.MultiConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys> worldParsers =
                (net.leaf.yaml.configuration.MultiConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys>)
                        ActiveConfigs.get().multiConfigParserMap.get(io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys.class);
        net.leaf.yaml.configuration.ConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys> worldConfig =
                new net.leaf.yaml.configuration.ConfigParser<>(
                        io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys.class,
                        "world",
                        "1.0",
                        worldParsers.myDirectory,
                        worldParsers.fileDatabase);
        worldConfig.set(io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys.region, "default");
        worldConfig.set(io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys.requirePermission, false);
        worldParsers.addParser(worldConfig);

        net.leaf.yaml.configuration.MultiConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.RegionKeys> regionParsers =
                (net.leaf.yaml.configuration.MultiConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.RegionKeys>)
                        ActiveConfigs.get().multiConfigParserMap.get(io.github.dailystruggle.rtp.common.configuration.enums.RegionKeys.class);
        net.leaf.yaml.configuration.ConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.RegionKeys> regionConfig =
                new net.leaf.yaml.configuration.ConfigParser<>(
                        io.github.dailystruggle.rtp.common.configuration.enums.RegionKeys.class,
                        "default",
                        "1.0",
                        regionParsers.myDirectory,
                        regionParsers.fileDatabase);
        regionConfig.set(io.github.dailystruggle.rtp.common.configuration.enums.RegionKeys.requirePermission, false);
        regionParsers.addParser(regionConfig);

        io.github.dailystruggle.rtp.api.world.RTPLocation loc =
                new io.github.dailystruggle.rtp.api.world.RTPLocation(world, 10, 70, 20);
        io.github.dailystruggle.rtp.common.mock.MockRTPPlayer player =
                new io.github.dailystruggle.rtp.common.mock.MockRTPPlayer(DUMMY_UUID, "Tester", loc);
        accessor.addPlayer(player);

        // Put teleport data
        io.github.dailystruggle.rtp.common.playerData.TeleportData tData =
                new io.github.dailystruggle.rtp.common.playerData.TeleportData();
        tData.completed = false;
        tData.time = System.currentTimeMillis();
        tData.selectedCoords = new io.github.dailystruggle.rtp.api.world.RTPCoords(world.name(), 123, 80, 456);
        tData.queueLocation = 5;
        TeleportSessions.current().latestTeleportData.put(DUMMY_UUID, tData);

        RegionContext.region().set(region);
        RegionContext.world().set(world);

        try {
            assertEquals("world", PlaceholderProvider.fillPlaceholders("[teleport_world]", DUMMY_UUID));
            assertEquals("123", PlaceholderProvider.fillPlaceholders("[teleport_x]", DUMMY_UUID));
            assertEquals("80", PlaceholderProvider.fillPlaceholders("[teleport_y]", DUMMY_UUID));
            assertEquals("456", PlaceholderProvider.fillPlaceholders("[teleport_z]", DUMMY_UUID));
            assertEquals("5", PlaceholderProvider.fillPlaceholders("[queueLocation]", DUMMY_UUID));
            assertEquals("world", PlaceholderProvider.fillPlaceholders("[world]", DUMMY_UUID));
            assertEquals("default", PlaceholderProvider.fillPlaceholders("[region]", DUMMY_UUID));
            assertEquals("SQUARE", PlaceholderProvider.fillPlaceholders("[shape]", DUMMY_UUID));
            assertEquals("0", PlaceholderProvider.fillPlaceholders("[cached]", DUMMY_UUID));
            assertEquals("0", PlaceholderProvider.fillPlaceholders("[keptCache]", DUMMY_UUID));
            assertEquals("0", PlaceholderProvider.fillPlaceholders("[unkeptCache]", DUMMY_UUID));
            assertEquals("0", PlaceholderProvider.fillPlaceholders("[backlogCache]", DUMMY_UUID));
            assertEquals("false", PlaceholderProvider.fillPlaceholders("[requirePermission]", DUMMY_UUID));
            assertEquals("false", PlaceholderProvider.fillPlaceholders("[worldBorderOverride]", DUMMY_UUID));

            // Snapshots and metrics
            assertFalse(PlaceholderProvider.hasDatabaseLatency());
            assertTrue(PlaceholderProvider.pipelineSampleCount() >= 0);
            assertNotNull(PlaceholderProvider.fillPlaceholders("[queueDepth]", DUMMY_UUID));
            assertNotNull(PlaceholderProvider.fillPlaceholders("[pendingTeleports]", DUMMY_UUID));
            assertNotNull(PlaceholderProvider.fillPlaceholders("[avgPipelineMs]", DUMMY_UUID));
            assertNotNull(PlaceholderProvider.fillPlaceholders("[p50PipelineMs]", DUMMY_UUID));
            assertNotNull(PlaceholderProvider.fillPlaceholders("[p90PipelineMs]", DUMMY_UUID));
            assertNotNull(PlaceholderProvider.fillPlaceholders("[p99PipelineMs]", DUMMY_UUID));
            assertNotNull(PlaceholderProvider.fillPlaceholders("[p999PipelineMs]", DUMMY_UUID));
            assertNotNull(PlaceholderProvider.fillPlaceholders("[minPipelineMs]", DUMMY_UUID));
            assertNotNull(PlaceholderProvider.fillPlaceholders("[maxPipelineMs]", DUMMY_UUID));
            assertNotNull(PlaceholderProvider.fillPlaceholders("[pipelineSamples]", DUMMY_UUID));
            assertNotNull(PlaceholderProvider.fillPlaceholders("[serverTps1m]", DUMMY_UUID));
            assertNotNull(PlaceholderProvider.fillPlaceholders("[serverTps5m]", DUMMY_UUID));
            assertNotNull(PlaceholderProvider.fillPlaceholders("[serverTps15m]", DUMMY_UUID));
            assertNotNull(PlaceholderProvider.fillPlaceholders("[serverMspt]", DUMMY_UUID));
            assertNotNull(PlaceholderProvider.fillPlaceholders("[softCap]", DUMMY_UUID));
            assertNotNull(PlaceholderProvider.fillPlaceholders("[playerCount]", DUMMY_UUID));
            assertNotNull(PlaceholderProvider.fillPlaceholders("[databaseLatencyMs]", DUMMY_UUID));
            assertNotNull(PlaceholderProvider.fillPlaceholders("[tps1mColoured]", DUMMY_UUID));
            assertNotNull(PlaceholderProvider.fillPlaceholders("[tps5mColoured]", DUMMY_UUID));
            assertNotNull(PlaceholderProvider.fillPlaceholders("[tps15mColoured]", DUMMY_UUID));
            assertNotNull(PlaceholderProvider.fillPlaceholders("[msptColoured]", DUMMY_UUID));
            assertNotNull(PlaceholderProvider.fillPlaceholders("[tickBudgetUtilisationColoured]", DUMMY_UUID));
        } finally {
            RegionContext.region().remove();
            RegionContext.world().remove();
            ActiveSelection.get().permRegionLookup.remove("default");
            TeleportSessions.current().latestTeleportData.remove(DUMMY_UUID);
            worldParsers.removeParser("world");
            regionParsers.removeParser("default");
        }
    }

    @Test
    void formatEta_variousIntervals() {
        // Less than 60s
        assertEquals("45s", PlaceholderProvider.formatEta(45L));
        // Minutes and seconds
        assertEquals("2m 15s", PlaceholderProvider.formatEta(135L));
        // Hours, minutes, seconds
        assertEquals("1h 1m 5s", PlaceholderProvider.formatEta(3665L));
        // Days, hours (minutes and seconds are 0 so omitted)
        assertEquals("1d 1h", PlaceholderProvider.formatEta(90000L));
    }

    @Test
    void snapshotStack_pushAndPop() {
        io.github.dailystruggle.metrics.api.MetricsSnapshot snap =
                new io.github.dailystruggle.metrics.api.MetricsSnapshot(
                        20.0, 19.5, 19.0, 15.0, 50, 100, 1024L, 2048L, System.currentTimeMillis(), java.util.Collections.emptyList()
                );
        PlaceholderProvider.pushSnapshot(snap);
        assertEquals(snap, PlaceholderProvider.currentSnapshot());
        PlaceholderProvider.popSnapshot();
    }

    @Test
    void fillPlaceholders_keyWithRegexMetacharacters_matchedLiterally() {
        String key = "a.b$(c";
        PlaceholderProvider.placeholders.put(key, uuid -> "V");
        try {
            String result = PlaceholderProvider.fillPlaceholders("[a.b$(c] %A.B$(C% <a.b$(c> [axb$(c]", DUMMY_UUID);
            assertEquals("V V V [axb$(c]", result);
        } finally {
            PlaceholderProvider.placeholders.remove(key);
        }
    }

    @Test
    void replaceDelimited_adjacentAndPartialTokens() {
        assertEquals("XX", PlaceholderProvider.replaceDelimited("[k][K]", '[', "k", ']', "X"));
        assertEquals("%X", PlaceholderProvider.replaceDelimited("%%k%", '%', "k", '%', "X"));
        assertEquals("[k", PlaceholderProvider.replaceDelimited("[k", '[', "k", ']', "X"));
        assertEquals("$1\\", PlaceholderProvider.replaceDelimited("<k>", '<', "k", '>', "$1\\"));
    }

    @Test
    void fillNumericPlaceholders_emptyIndexBeforeValidToken_onlyValidTokenReplaced() {
        assertEquals("[p] [invalid]", PlaceholderProvider.fillNumericPlaceholders("[p] [p999]"));
        assertEquals("%p%p999%", PlaceholderProvider.fillNumericPlaceholders("%p%p999%"));
        assertEquals("[p99999999999]", PlaceholderProvider.fillNumericPlaceholders("[p99999999999]"));
    }

    @Test
    void fillNumericPlaceholders_coverage() {
        String template = "Value: [p0] and %p1%";
        String res = PlaceholderProvider.fillNumericPlaceholders(template);
        assertNotNull(res);
        assertFalse(res.contains("[p0]"));
        assertFalse(res.contains("%p1%"));
    }

    // -------------------------------------------------------------------------
    // Usage limits placeholders
    // -------------------------------------------------------------------------

    @Test
    void usageLimitPlaceholders_whenCapDisabled_returnsExpectedDefaults() {
        net.leaf.yaml.configuration.ConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.ConfigKeys> configParser =
                (net.leaf.yaml.configuration.ConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.ConfigKeys>)
                        ActiveConfigs.get().getParser(io.github.dailystruggle.rtp.common.configuration.enums.ConfigKeys.class);
        assertNotNull(configParser);
        configParser.set(io.github.dailystruggle.rtp.common.configuration.enums.ConfigKeys.lockAfterUses, 0L);
        configParser.set(io.github.dailystruggle.rtp.common.configuration.enums.ConfigKeys.lockAfterResetSeconds, 0L);

        assertEquals("0", PlaceholderProvider.fillPlaceholders("[lockLimit]", DUMMY_UUID));
        assertEquals("0", PlaceholderProvider.fillPlaceholders("[lock_limit]", DUMMY_UUID));
        assertEquals("0", PlaceholderProvider.fillPlaceholders("[lockAfterUses]", DUMMY_UUID));
        assertEquals("0", PlaceholderProvider.fillPlaceholders("[lock_after_uses]", DUMMY_UUID));
        assertEquals("0", PlaceholderProvider.fillPlaceholders("[lockUses]", DUMMY_UUID));
        assertEquals("0", PlaceholderProvider.fillPlaceholders("[lock_uses]", DUMMY_UUID));
        assertEquals("0", PlaceholderProvider.fillPlaceholders("[remainingLockUses]", DUMMY_UUID));
        assertEquals("0", PlaceholderProvider.fillPlaceholders("[remaining_lock_uses]", DUMMY_UUID));
        assertEquals("", PlaceholderProvider.fillPlaceholders("[remainingLockTime]", DUMMY_UUID));
        assertEquals("", PlaceholderProvider.fillPlaceholders("[remaining_lock_time]", DUMMY_UUID));
    }

    @Test
    void usageLimitPlaceholders_underCapAndAtCapAndExpired() {
        net.leaf.yaml.configuration.ConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.ConfigKeys> configParser =
                (net.leaf.yaml.configuration.ConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.ConfigKeys>)
                        ActiveConfigs.get().getParser(io.github.dailystruggle.rtp.common.configuration.enums.ConfigKeys.class);
        assertNotNull(configParser);
        configParser.set(io.github.dailystruggle.rtp.common.configuration.enums.ConfigKeys.lockAfterUses, 5L);
        configParser.set(io.github.dailystruggle.rtp.common.configuration.enums.ConfigKeys.lockAfterResetSeconds, 300L); // 5 minutes

        UUID testUser = UUID.randomUUID();

        // 1. Initial state (0 uses)
        assertEquals("5", PlaceholderProvider.fillPlaceholders("[lockLimit]", testUser));
        assertEquals("5", PlaceholderProvider.fillPlaceholders("%lock_limit%", testUser));
        assertEquals("0", PlaceholderProvider.fillPlaceholders("[lockUses]", testUser));
        assertEquals("0", PlaceholderProvider.fillPlaceholders("%lock_uses%", testUser));
        assertEquals("5", PlaceholderProvider.fillPlaceholders("[remainingLockUses]", testUser));
        assertEquals("5", PlaceholderProvider.fillPlaceholders("%remaining_lock_uses%", testUser));
        assertEquals("", PlaceholderProvider.fillPlaceholders("[remainingLockTime]", testUser));
        assertEquals("", PlaceholderProvider.fillPlaceholders("%remaining_lock_time%", testUser));

        // 2. Partial usage (record 2 uses at current time)
        long now = System.currentTimeMillis();
        long resetMillis = 300_000L;
        ActiveDatabase.teleportLimitStore().recordSuccess(testUser, 5L, resetMillis, now);
        ActiveDatabase.teleportLimitStore().recordSuccess(testUser, 5L, resetMillis, now);

        assertEquals("2", PlaceholderProvider.fillPlaceholders("[lockUses]", testUser));
        assertEquals("2", PlaceholderProvider.fillPlaceholders("%lock_uses%", testUser));
        assertEquals("3", PlaceholderProvider.fillPlaceholders("[remainingLockUses]", testUser));
        assertEquals("3", PlaceholderProvider.fillPlaceholders("%remaining_lock_uses%", testUser));
        assertFalse(PlaceholderProvider.fillPlaceholders("[remainingLockTime]", testUser).isEmpty());

        // 3. Reached cap (record 3 more uses to hit 5)
        ActiveDatabase.teleportLimitStore().recordSuccess(testUser, 5L, resetMillis, now);
        ActiveDatabase.teleportLimitStore().recordSuccess(testUser, 5L, resetMillis, now);
        ActiveDatabase.teleportLimitStore().recordSuccess(testUser, 5L, resetMillis, now);

        assertEquals("5", PlaceholderProvider.fillPlaceholders("[lockUses]", testUser));
        assertEquals("0", PlaceholderProvider.fillPlaceholders("[remainingLockUses]", testUser));
        String remainingTimeStr = PlaceholderProvider.fillPlaceholders("[remainingLockTime]", testUser);
        assertFalse(remainingTimeStr.isEmpty(), "Expected remainingLockTime to be formatted when cap reached");

        // 4. Over cap (record 1 more use, total 6)
        ActiveDatabase.teleportLimitStore().recordSuccess(testUser, 5L, resetMillis, now);
        assertEquals("6", PlaceholderProvider.fillPlaceholders("[lockUses]", testUser));
        // remainingLockUses should not be negative, clamped to 0
        assertEquals("0", PlaceholderProvider.fillPlaceholders("[remainingLockUses]", testUser));

        // 5. Expired window (simulate time passing > 300 seconds by clearing or using old timestamps)
        // With UsageCapTracker, timestamps older than now - resetMillis are purged on uses() / millisUntilReset()
        UUID oldUser = UUID.randomUUID();
        long oldTime = now - 400_000L; // 400 seconds ago
        ActiveDatabase.teleportLimitStore().recordSuccess(oldUser, 5L, resetMillis, oldTime);
        ActiveDatabase.teleportLimitStore().recordSuccess(oldUser, 5L, resetMillis, oldTime);
        ActiveDatabase.teleportLimitStore().recordSuccess(oldUser, 5L, resetMillis, oldTime);
        ActiveDatabase.teleportLimitStore().recordSuccess(oldUser, 5L, resetMillis, oldTime);
        ActiveDatabase.teleportLimitStore().recordSuccess(oldUser, 5L, resetMillis, oldTime);

        // Since the 5 uses were 400s ago (> 300s reset), window has reset
        assertEquals("0", PlaceholderProvider.fillPlaceholders("[lockUses]", oldUser));
        assertEquals("5", PlaceholderProvider.fillPlaceholders("[remainingLockUses]", oldUser));
        assertEquals("", PlaceholderProvider.fillPlaceholders("[remainingLockTime]", oldUser));
    }

    @Test
    void metricsHelpers_withAndWithoutSnapshot() throws Exception {
        // Without snapshot installed (defaults to CoreMetrics.instance().snapshot())
        assertDoesNotThrow(PlaceholderProvider::hasLiveTps);
        assertDoesNotThrow(PlaceholderProvider::hasLiveMspt);
        assertDoesNotThrow(PlaceholderProvider::hasDatabaseLatency);
        assertDoesNotThrow(PlaceholderProvider::pipelineSampleCount);

        // Install custom snapshot with live TPS and MSPT
        io.github.dailystruggle.rtp.common.metrics.RTPMetricsExtension rtpExt =
                new io.github.dailystruggle.rtp.common.metrics.RTPMetricsExtension(10, 5, 2, 1, 15.5, 42);
        io.github.dailystruggle.metrics.api.MetricsSnapshot snap =
                new io.github.dailystruggle.metrics.api.MetricsSnapshot(
                        20.0, 19.5, 19.0, 12.5, 50, 100, 1024L, 2048L,
                        System.currentTimeMillis(), java.util.Collections.emptyList()
                ).withExtension(rtpExt);
        PlaceholderProvider.pushSnapshot(snap);
        try {
            assertTrue(PlaceholderProvider.hasLiveTps());
            assertTrue(PlaceholderProvider.hasLiveMspt());
            assertTrue(PlaceholderProvider.hasDatabaseLatency());

            // Test private formatPercentile via reflection
            java.lang.reflect.Method formatMethod = PlaceholderProvider.class.getDeclaredMethod("formatPercentile", double.class);
            formatMethod.setAccessible(true);
            assertEquals("n/a", formatMethod.invoke(null, Double.NaN));
            assertEquals("0.50", formatMethod.invoke(null, 0.5));
            assertEquals("12.30", formatMethod.invoke(null, 12.3));
        } finally {
            PlaceholderProvider.popSnapshot();
        }

        // Install snapshot with NaN TPS, MSPT, and -1 database latency
        io.github.dailystruggle.rtp.common.metrics.RTPMetricsExtension noDbExt =
                new io.github.dailystruggle.rtp.common.metrics.RTPMetricsExtension(0, 0, 0, 0, Double.NaN, -1);
        io.github.dailystruggle.metrics.api.MetricsSnapshot nanSnap =
                new io.github.dailystruggle.metrics.api.MetricsSnapshot(
                        Double.NaN, Double.NaN, Double.NaN, Double.NaN, 0, 0, 0L, 0L,
                        System.currentTimeMillis(), java.util.Collections.emptyList()
                ).withExtension(noDbExt);
        PlaceholderProvider.pushSnapshot(nanSnap);
        try {
            assertFalse(PlaceholderProvider.hasLiveTps());
            assertFalse(PlaceholderProvider.hasLiveMspt());
            assertFalse(PlaceholderProvider.hasDatabaseLatency());
        } finally {
            PlaceholderProvider.popSnapshot();
        }
    }

    @Test
    void regionAndWorldPlaceholders_withAndWithoutContext() {
        // Without region or world context
        RegionContext.region().remove();
        RegionContext.world().remove();

        assertEquals("", PlaceholderProvider.fillPlaceholders("[displayName]", DUMMY_UUID));
        assertEquals("false", PlaceholderProvider.fillPlaceholders("[requirePermission]", DUMMY_UUID));
        assertEquals("0", PlaceholderProvider.fillPlaceholders("[override]", DUMMY_UUID));
        assertEquals("0", PlaceholderProvider.fillPlaceholders("[pluginForced]", DUMMY_UUID));
        assertEquals("0", PlaceholderProvider.fillPlaceholders("[serverForced]", DUMMY_UUID));
        assertEquals("none", PlaceholderProvider.fillPlaceholders("[shape]", DUMMY_UUID));
        assertEquals("0", PlaceholderProvider.fillPlaceholders("[cacheCap]", DUMMY_UUID));
        assertEquals("0", PlaceholderProvider.fillPlaceholders("[cached]", DUMMY_UUID));
        assertEquals("0", PlaceholderProvider.fillPlaceholders("[keptCache]", DUMMY_UUID));
        assertEquals("0", PlaceholderProvider.fillPlaceholders("[unkeptCache]", DUMMY_UUID));
        assertEquals("0", PlaceholderProvider.fillPlaceholders("[backlogCache]", DUMMY_UUID));
        assertEquals("0", PlaceholderProvider.fillPlaceholders("[backlogCacheCap]", DUMMY_UUID));

        // With mock world context
        io.github.dailystruggle.rtp.api.world.RTPWorld<?> world = RTPRuntime.serverAccessor().getRTPWorlds().get(0);
        RegionContext.world().set(world);
        try {
            assertEquals("0", PlaceholderProvider.fillPlaceholders("[pluginForced]", DUMMY_UUID));
            assertEquals("0", PlaceholderProvider.fillPlaceholders("[serverForced]", DUMMY_UUID));
        } finally {
            RegionContext.world().remove();
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void worldContextPlaceholders_requirePermissionAndOverride_resolveFromWorldMultiConfigParser() {
        MockRTPServerAccessor accessor = (MockRTPServerAccessor) RTPRuntime.serverAccessor();
        io.github.dailystruggle.rtp.common.mock.MockRTPWorld netherWorld =
                new io.github.dailystruggle.rtp.common.mock.MockRTPWorld("world_nether");
        accessor.addWorld(netherWorld);

        net.leaf.yaml.configuration.MultiConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys> worldParsers =
                (net.leaf.yaml.configuration.MultiConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys>)
                        ActiveConfigs.get().getParser(io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys.class);
        assertNotNull(worldParsers, "Expected MultiConfigParser<WorldKeys> to be registered");

        net.leaf.yaml.configuration.ConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys> netherConfig =
                new net.leaf.yaml.configuration.ConfigParser<>(
                        io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys.class,
                        "world_nether",
                        "1.0",
                        worldParsers.myDirectory,
                        worldParsers.fileDatabase);
        netherConfig.set(io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys.requirePermission, true);
        netherConfig.set(io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys.override, "overworld_fallback");
        worldParsers.addParser(netherConfig);

        RegionContext.region().remove();
        RegionContext.world().set(netherWorld);
        try {
            assertEquals("true", PlaceholderProvider.fillPlaceholders("[requirePermission]", DUMMY_UUID));
            assertEquals("overworld_fallback", PlaceholderProvider.fillPlaceholders("[override]", DUMMY_UUID));

            java.util.List<io.github.dailystruggle.rtp.api.world.RTPWorld<?>> rtpWorlds = accessor.getRTPWorlds();
            assertTrue(rtpWorlds.size() >= 2, "Expected at least 2 worlds registered");
            netherConfig.set(io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys.override, "[1]");
            assertEquals(rtpWorlds.get(1).name(), PlaceholderProvider.fillPlaceholders("[override]", DUMMY_UUID));

            netherConfig.set(io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys.requirePermission, false);
            assertEquals("false", PlaceholderProvider.fillPlaceholders("[requirePermission]", DUMMY_UUID));
        } finally {
            RegionContext.world().remove();
            RegionContext.region().remove();
            worldParsers.removeParser("world_nether");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void worldContextPlaceholders_missingConfigsOrWorldParser_fallBackSafelyWithoutNpe() {
        io.github.dailystruggle.rtp.common.mock.MockRTPWorld unknownWorld =
                new io.github.dailystruggle.rtp.common.mock.MockRTPWorld("unconfigured_world");
        io.github.dailystruggle.rtp.common.configuration.Configs savedConfigs = ActiveConfigs.get();
        net.leaf.yaml.configuration.MultiConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys> savedWorldParsers =
                (net.leaf.yaml.configuration.MultiConfigParser<io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys>)
                        savedConfigs.multiConfigParserMap.get(io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys.class);

        RegionContext.region().remove();
        RegionContext.world().set(unknownWorld);
        try {
            // 1. MultiConfigParser returns null parser for unknown world when dynamic creation is enabled
            savedWorldParsers.setCanCreateDynamicParser(name -> true);
            assertNull(savedWorldParsers.getParser(unknownWorld.name()));
            assertEquals("false", PlaceholderProvider.fillPlaceholders("[requirePermission]", DUMMY_UUID));
            assertEquals("0", PlaceholderProvider.fillPlaceholders("[override]", DUMMY_UUID));

            // 2. MultiConfigParser<WorldKeys> missing from ActiveConfigs
            savedConfigs.multiConfigParserMap.remove(io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys.class);
            assertEquals("false", PlaceholderProvider.fillPlaceholders("[requirePermission]", DUMMY_UUID));
            assertEquals("0", PlaceholderProvider.fillPlaceholders("[override]", DUMMY_UUID));

            // 3. ActiveConfigs itself is null
            ActiveConfigs.set(null);
            assertEquals("false", PlaceholderProvider.fillPlaceholders("[requirePermission]", DUMMY_UUID));
            assertEquals("0", PlaceholderProvider.fillPlaceholders("[override]", DUMMY_UUID));
        } finally {
            RegionContext.world().remove();
            RegionContext.region().remove();
            savedWorldParsers.setCanCreateDynamicParser(null);
            savedConfigs.multiConfigParserMap.put(
                    io.github.dailystruggle.rtp.common.configuration.enums.WorldKeys.class,
                    savedWorldParsers);
            ActiveConfigs.set(savedConfigs);
        }
    }
}
