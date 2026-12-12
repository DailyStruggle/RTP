package io.github.dailystruggle.rtp.common.playerData;

import static org.junit.jupiter.api.Assertions.*;

import io.github.dailystruggle.rtp.api.world.RTPCoords;
import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileBinStoreTest {

  @Test
  @DisplayName("FileBinStore roundtrips offline player record to disk and back")
  void testSaveAndLoad(@TempDir File tempDir) {
    long binWidth = 60_000L;
    long retention = 120_000L;
    FileBinStore store = new FileBinStore(tempDir, binWidth, retention);

    UUID uuid = UUID.randomUUID();
    long now = System.currentTimeMillis();

    TeleportData data = new TeleportData();
    data.sender = new PureDataRTPCommandSender(uuid, "TestPlayer", 60_000L, 5000L, Collections.emptySet());
    data.time = now;
    data.cost = 100.0;
    data.attempts = 3;
    data.completed = true;
    data.targetRegionName = "default";
    data.originalCoords = new RTPCoords("world", 10, 64, 10);
    data.selectedCoords = new RTPCoords("world", 500, 72, -300);

    store.save(data);

    TeleportData loaded = store.load(uuid);
    assertNotNull(loaded);
    assertEquals(uuid, loaded.sender.uuid());
    assertEquals("TestPlayer", loaded.sender.name());
    assertEquals(now, loaded.time);
    assertEquals(100.0, loaded.cost);
    assertEquals(3, loaded.attempts);
    assertTrue(loaded.completed);
    assertEquals("default", loaded.targetRegionName);
    assertNotNull(loaded.originalCoords);
    assertEquals(10, loaded.originalCoords.x());
    assertNotNull(loaded.selectedCoords);
    assertEquals(500, loaded.selectedCoords.x());
  }

  @Test
  @DisplayName("FileBinStore purges expired bin files from disk")
  void testPurgeExpiredBins(@TempDir File tempDir) throws IOException {
    long binWidth = 1000L;
    long retention = 3000L;
    FileBinStore store = new FileBinStore(tempDir, binWidth, retention);

    // Create old bin file: bin_1.dat (timestamp 1000)
    TeleportData oldData = new TeleportData();
    UUID oldUuid = UUID.randomUUID();
    oldData.sender = new PureDataRTPCommandSender(oldUuid, "OldPlayer", 1000L, 0L, Collections.emptySet());
    oldData.time = 1000L;
    store.save(oldData);

    // Create recent bin file: bin_5.dat (timestamp 5000)
    TeleportData recentData = new TeleportData();
    UUID recentUuid = UUID.randomUUID();
    recentData.sender = new PureDataRTPCommandSender(recentUuid, "RecentPlayer", 1000L, 0L, Collections.emptySet());
    recentData.time = 5000L;
    store.save(recentData);

    File oldFile = new File(tempDir, "bin_1.dat");
    File recentFile = new File(tempDir, "bin_5.dat");
    assertTrue(oldFile.exists());
    assertTrue(recentFile.exists());

    // Purge at time 6000. Cutoff is (6000 - 3000) / 1000 = bin 3.
    // bin_1.dat must be deleted, bin_5.dat must remain.
    int deleted = store.purgeExpired(6000L);
    assertEquals(1, deleted);
    assertFalse(oldFile.exists());
    assertTrue(recentFile.exists());
  }

  @Test
  @DisplayName("FileBinStore exposes staged pending saves until flushed and preserves newer staged records")
  void testPendingSaveStagingAndIdentityEviction(@TempDir File tempDir) {
    FileBinStore store = new FileBinStore(tempDir, 60_000L, 120_000L);
    UUID uuid = UUID.randomUUID();
    long now = System.currentTimeMillis();

    TeleportData older = new TeleportData();
    older.sender = new PureDataRTPCommandSender(uuid, "Player", 60_000L, 0L, Collections.emptySet());
    older.time = now - 5_000L;
    older.targetRegionName = "default";
    older.completed = true;

    TeleportData newer = new TeleportData();
    newer.sender = new PureDataRTPCommandSender(uuid, "Player", 60_000L, 0L, Collections.emptySet());
    newer.time = now;
    newer.targetRegionName = "nether";
    newer.completed = true;

    store.stagePendingSave(older);
    assertSame(older, store.getPendingSave(uuid));
    assertSame(older, store.load(uuid));

    // Staging a newer record supersedes the older one; staging older again must not regress it.
    store.stagePendingSave(newer);
    store.stagePendingSave(older);
    assertSame(newer, store.getPendingSave(uuid));

    // Flushing older must not remove newer from pendingSaves (identity removal).
    store.save(older);
    assertSame(newer, store.getPendingSave(uuid));

    // Flushing newer clears pendingSaves and persists to disk.
    store.save(newer);
    assertNull(store.getPendingSave(uuid));
    TeleportData loaded = store.load(uuid);
    assertNotNull(loaded);
    assertEquals(now, loaded.time);
    assertEquals("nether", loaded.targetRegionName);
  }

  @Test
  @DisplayName("FileBinStore clearPendingSave releases staged record by identity only")
  void testClearPendingSave(@TempDir File tempDir) {
    FileBinStore store = new FileBinStore(tempDir, 60_000L, 120_000L);
    UUID uuid = UUID.randomUUID();
    long now = System.currentTimeMillis();

    TeleportData first = new TeleportData();
    first.sender = new PureDataRTPCommandSender(uuid, "Player", 60_000L, 0L, Collections.emptySet());
    first.time = now;

    TeleportData second = new TeleportData();
    second.sender = new PureDataRTPCommandSender(uuid, "Player", 60_000L, 0L, Collections.emptySet());
    second.time = now + 100L;

    store.stagePendingSave(first);
    store.stagePendingSave(second);
    store.clearPendingSave(first);
    assertSame(second, store.getPendingSave(uuid));

    store.clearPendingSave(second);
    assertNull(store.getPendingSave(uuid));
  }

  @Test
  @DisplayName("FileBinStore load returns highest-timestamp record even when saves append out of order")
  void testOutOfOrderSaveInSameBinKeepsNewestTimestamp(@TempDir File tempDir) {
    long binWidth = 60_000L;
    long retention = 120_000L;
    FileBinStore store = new FileBinStore(tempDir, binWidth, retention);

    UUID uuid = UUID.randomUUID();
    long binStart = (System.currentTimeMillis() / binWidth) * binWidth;
    long olderTime = binStart + 1_000L;
    long newerTime = binStart + 2_000L;

    TeleportData newer = new TeleportData();
    newer.sender = new PureDataRTPCommandSender(uuid, "Player", 60_000L, 0L, Collections.emptySet());
    newer.time = newerTime;
    newer.targetRegionName = "new_region";
    newer.completed = true;

    TeleportData older = new TeleportData();
    older.sender = new PureDataRTPCommandSender(uuid, "Player", 60_000L, 0L, Collections.emptySet());
    older.time = olderTime;
    older.targetRegionName = "old_region";
    older.completed = true;

    // Write newer first, then older into the exact same bin file.
    store.save(newer);
    store.save(older);

    TeleportData loaded = store.load(uuid);
    assertNotNull(loaded);
    assertEquals(newerTime, loaded.time);
    assertEquals("new_region", loaded.targetRegionName);
  }
}
