package io.github.dailystruggle.anvil;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.HashMap;
import java.util.SplittableRandom;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies {@link LcaDeltaRoaringReadIndex} and lazy {@link LcaOffHeapModeAView} integration
 * across real {@code .mca} fixtures, high-cardinality palettes, endianness, and eviction invariants.
 */
final class LcaDeltaRoaringReadIndexTest {

    private static final int SECTION_VOXELS = LcaSectionCodec.SECTION_VOXELS;

    @Test
    @DisplayName("Lazy readIndex stays null on dominant-only octants, builds on first occupied read, and evicts cleanly")
    void lazyInitAndEvictionInvariants() {
        int[] voxels = new int[SECTION_VOXELS];
        Arrays.fill(voxels, 100);
        // Populate only octant 0 (x,y,z in 0..3) and octant 63 (x,y,z in 12..15) so middle octants are dominant-only
        for (int y = 0; y < 4; y++) {
            for (int z = 0; z < 4; z++) {
                for (int x = 0; x < 4; x++) {
                    int yzx = (y << 8) | (z << 4) | x;
                    voxels[yzx] = ((x + y + z) % 3 == 0) ? 200 : 100;
                }
            }
        }
        voxels[(15 << 8) | (15 << 4) | 15] = 300;

        LcaOffHeapModeAView view = encodeToOffHeapView(voxels, ByteOrder.BIG_ENDIAN);
        assertFalse(view.hasReadIndex(), "Unread section must not allocate R5b index");
        int baseFootprint = view.estimatedFootprintBytes();

        // Query a dominant-only octant (x=8, y=8, z=8 -> octant bit is 0 in octreeMask64)
        int domYzx = (8 << 8) | (8 << 4) | 8;
        assertEquals(100, view.getStateId(domYzx));
        assertEquals(0, view.queryVoxelOrdinal(domYzx));
        assertFalse(view.hasReadIndex(), "Dominant-only octant query must not trigger R5b build");
        assertEquals(baseFootprint, view.estimatedFootprintBytes());

        // Query an occupied octant -> triggers lazy R5b build
        assertEquals(200, view.getStateId(0));
        assertTrue(view.hasReadIndex(), "Occupied-octant query must lazily build R5b index");
        assertTrue(view.estimatedFootprintBytes() > baseFootprint);

        // Verify all 4,096 voxels match
        for (int yzx = 0; yzx < SECTION_VOXELS; yzx++) {
            assertEquals(voxels[yzx], view.getStateId(yzx), "Mismatch at yzx=" + yzx);
        }

        // Evict under memory pressure and verify transparent rebuild
        view.clearReadIndex();
        assertFalse(view.hasReadIndex());
        assertEquals(baseFootprint, view.estimatedFootprintBytes());
        assertEquals(300, view.getStateId((15 << 8) | (15 << 4) | 15));
        assertTrue(view.hasReadIndex());
    }

    @Test
    @DisplayName("High palette cardinality (mCount > 16, > 32, and > 127) and uniform minority words match 100%")
    void highCardinalityOverflowAndUniformWords() {
        int[] cardinalities = {18, 48, 140};
        SplittableRandom rng = new SplittableRandom(0x5EED_CAFE_1234L);

        for (int paletteSize : cardinalities) {
            int[] voxels = new int[SECTION_VOXELS];
            Arrays.fill(voxels, 1000);

            // Make octant 1 (H3 word 1) pure minority ordinal 1, and octant 2 pure high ordinal (paletteSize - 1)
            for (int yzx = 0; yzx < SECTION_VOXELS; yzx++) {
                int oct = LcaSectionCodec.YZX_TO_OCTANT6[yzx];
                if (oct == 1) {
                    voxels[yzx] = 1001;
                } else if (oct == 2) {
                    voxels[yzx] = 1000 + (paletteSize - 1);
                } else if (oct == 3 || oct == 4 || oct == 5) {
                    // Mix all minority states across octants 3..5
                    int ord = 1 + rng.nextInt(paletteSize - 1);
                    voxels[yzx] = 1000 + ord;
                } else if ((yzx & 31) == 7) {
                    voxels[yzx] = 1000 + 1 + ((yzx >>> 5) % (paletteSize - 1));
                }
            }

            // Ensure every palette state appears at least once
            for (int ord = 1; ord < paletteSize; ord++) {
                voxels[2048 + ord] = 1000 + ord;
            }

            for (ByteOrder order : new ByteOrder[]{ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN}) {
                LcaOffHeapModeAView view = encodeToOffHeapView(voxels, order);
                int[] expectedOrd = new int[SECTION_VOXELS];
                view.materializeOrdinals(expectedOrd);

                for (int yzx = 0; yzx < SECTION_VOXELS; yzx++) {
                    assertEquals(expectedOrd[yzx], view.queryVoxelOrdinal(yzx),
                            "Ordinal mismatch for paletteSize=" + paletteSize + " order=" + order + " yzx=" + yzx);
                    assertEquals(voxels[yzx], view.getStateId(yzx),
                            "State mismatch for paletteSize=" + paletteSize + " order=" + order + " yzx=" + yzx);
                }

                // Also test direct R5b build with both aggressive skip (minRuns=1) and no-skip (MAX_VALUE)
                LcaModeABlockSection.OffHeapModeASlice slice = view.slice();
                if ((slice.blockMode() & 3) != LcaSectionCodec.BLOCK_MODE_FLAT_BITPACK) {
                    assertReadIndexWithThresholds(slice, view);
                }
            }
        }
    }

    @Test
    @DisplayName("Direct ByteBuffer endianness and all container tags (SINGLETON, BITMAP, DELTA_ARRAY, DELTA_RUN)")
    void endiannessAndContainerTagCoverage() {
        SplittableRandom rng = new SplittableRandom(0xBEEF_4242L);
        int[] voxels = new int[SECTION_VOXELS];
        Arrays.fill(voxels, 10);

        // State 11: single voxel (TAG_SINGLETON subTag 0)
        voxels[5] = 11;
        // State 12: short contiguous run (TAG_SINGLETON subTag 1)
        for (int i = 20; i < 35; i++) {
            voxels[i] = 12;
        }
        // State 13: two runs (TAG_SINGLETON subTag 3)
        for (int i = 100; i < 106; i++) {
            voxels[i] = 13;
        }
        for (int i = 120; i < 125; i++) {
            voxels[i] = 13;
        }
        // State 14: dense noisy checkerboard (triggers TAG_BITMAP)
        for (int i = 512; i < 1536; i += 2) {
            voxels[i] = 14;
        }
        // State 15: sparse isolated points (triggers TAG_DELTA_ARRAY)
        for (int i = 1600; i < 2400; i += 23) {
            voxels[i] = 15;
        }
        // State 16: many medium runs (triggers TAG_DELTA_RUN with >= 16 runs -> skip table)
        for (int i = 2500; i < 4000; i += 19) {
            for (int k = 0; k < 5 && i + k < SECTION_VOXELS; k++) {
                voxels[i + k] = 16;
            }
        }
        // State 17: random scattered runs
        for (int i = 0; i < 200; i++) {
            int pos = rng.nextInt(SECTION_VOXELS);
            if (voxels[pos] == 10) {
                voxels[pos] = 17;
            }
        }

        for (ByteOrder order : new ByteOrder[]{ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN}) {
            LcaOffHeapModeAView view = encodeToOffHeapView(voxels, order);
            for (int yzx = 0; yzx < SECTION_VOXELS; yzx++) {
                assertEquals(voxels[yzx], view.getStateId(yzx), "Mismatch at order=" + order + " yzx=" + yzx);
            }
            if ((view.slice().blockMode() & 3) != LcaSectionCodec.BLOCK_MODE_FLAT_BITPACK) {
                assertReadIndexWithThresholds(view.slice(), view);
            }
        }
    }

    @Test
    @DisplayName("100% bit-exactness across real Overworld, Nether, and End .mca -> LCA v3 Mode A fixtures")
    void realMcaFixturesBitExactParity() throws IOException {
        int totalSectionsVerified = 0;

        // 1. Bundled :anvil-api real .mca resources
        String[] bundled = {
                "/anvil/real/1_20_R1/r.0.0.mca",
                "/anvil/real/1_21_R1/r.0.0.mca",
                "/anvil/real/26_1_R1/r.0.0.mca",
                "/anvil/real/26_3_R1/r.0.0.mca"
        };
        for (String res : bundled) {
            try (InputStream in = LcaDeltaRoaringReadIndexTest.class.getResourceAsStream(res)) {
                if (in == null) {
                    continue;
                }
                Path tmp = Files.createTempFile("lca-r5b-res-", ".mca");
                try {
                    Files.write(tmp, in.readAllBytes());
                    totalSectionsVerified += verifyMcaFixture(tmp, 60);
                } finally {
                    Files.deleteIfExists(tmp);
                }
            }
        }

        // 2. Monorepo Overworld Mountain, Nether Lava, and End Void fixtures (when present)
        String[] monorepoFixtures = {
                "resource/LeafRTP/rtp-core/src/test/resources/fixtures/regions/overworld_mountain_r.0.0.mca",
                "resource/LeafRTP/rtp-core/src/test/resources/fixtures/regions/nether_lava_r.0.0.mca",
                "resource/LeafRTP/rtp-core/src/test/resources/fixtures/regions/end_void_r.0.0.mca"
        };
        for (String rel : monorepoFixtures) {
            Path p = resolveRepoPath(rel);
            if (p != null) {
                totalSectionsVerified += verifyMcaFixture(p, 80);
            }
        }

        assertTrue(totalSectionsVerified > 0, "Expected at least one real Delta-Roaring section verified");
    }

    private static Path resolveRepoPath(String relativeFromRoot) {
        Path direct = Path.of(relativeFromRoot);
        if (Files.exists(direct)) {
            return direct;
        }
        Path fromModule = Path.of("..", "..", relativeFromRoot);
        if (Files.exists(fromModule)) {
            return fromModule;
        }
        return null;
    }

    private static int verifyMcaFixture(Path mcaPath, int maxSections) throws IOException {
        byte[] mcaBytes = Files.readAllBytes(mcaPath);
        byte[] lcaV3 = LcaRegionWriter.transcodeFromMcaWithVersion(
                mcaBytes, 0, 0, 0, LcaRegionReader.LCA_FORMAT_VERSION_V3);
        Path tmpLca = Files.createTempFile("lca-r5b-fixture-", ".lca");
        Files.write(tmpLca, lcaV3);

        HashMap<String, Integer> idMap = new HashMap<>();
        Function<String, Integer> lookup =
                s -> idMap.computeIfAbsent(s, k -> k.equals("minecraft:air") ? 0 : idMap.size() + 1);

        int verified = 0;
        try (FileChannel ch = FileChannel.open(tmpLca, StandardOpenOption.READ)) {
            for (int rz = 0; rz < 32 && verified < maxSections; rz++) {
                for (int rx = 0; rx < 32 && verified < maxSections; rx++) {
                    LcaRegionReader.DirectOffHeapChunkView chunk =
                            LcaRegionReader.readDirectOffHeapChunkViewFromChannel(tmpLca, ch, rx, rz, lookup);
                    if (chunk == null) {
                        continue;
                    }
                    chunk.bind();
                    int secCount = chunk.sectionCount();
                    for (int s = 0; s < secCount && verified < maxSections; s++) {
                        LcaModeABlockSection.OffHeapModeASlice slice = chunk.trySliceOffHeapModeASection(s);
                        if (slice == null) {
                            continue;
                        }
                        if (slice.blockMode() == LcaSectionCodec.BLOCK_MODE_UNIFORM
                                || slice.blockMode() == LcaSectionCodec.BLOCK_MODE_FLAT_BITPACK
                                || slice.paletteRuntimeIds().length <= 1) {
                            continue;
                        }
                        LcaOffHeapModeAView view = new LcaOffHeapModeAView(slice);
                        int[] materializedOrd = new int[SECTION_VOXELS];
                        int[] materializedStates = new int[SECTION_VOXELS];
                        view.materializeOrdinals(materializedOrd);
                        view.materializeStateIds(materializedStates);

                        assertFalse(view.hasReadIndex(), "Materialize must not build lazy R5b index");
                        for (int yzx = 0; yzx < SECTION_VOXELS; yzx++) {
                            assertEquals(materializedOrd[yzx], view.queryVoxelOrdinal(yzx),
                                    "Fixture " + mcaPath.getFileName() + " chunk(" + rx + "," + rz + ") s=" + s + " yzx=" + yzx);
                            assertEquals(materializedStates[yzx], view.getStateId(yzx));
                        }
                        assertReadIndexWithThresholds(slice, view);
                        verified++;
                    }
                }
            }
        } finally {
            Files.deleteIfExists(tmpLca);
        }
        return verified;
    }

    private static void assertReadIndexWithThresholds(
            LcaModeABlockSection.OffHeapModeASlice slice,
            LcaOffHeapModeAView view) {
        int curveId = slice.curveId() & 3;
        long octreeMask = slice.octreeMask64();
        int activeVoxels = computeActiveVoxels(curveId, octreeMask);
        int activeWords = (activeVoxels + 63) >>> 6;

        int[] thresholds = {1, LcaDeltaRoaringReadIndex.DEFAULT_MIN_RUNS_FOR_SKIP, Integer.MAX_VALUE};
        int[] materializedOrd = new int[SECTION_VOXELS];
        view.materializeOrdinals(materializedOrd);

        for (int threshold : thresholds) {
            LcaDeltaRoaringReadIndex idx = LcaDeltaRoaringReadIndex.build(
                    slice.slabBuf(),
                    slice.payloadOffset(),
                    slice.payloadLength(),
                    slice.containerOffsets(),
                    activeWords,
                    threshold);
            assertTrue(idx.estimatedHeapBytes() > 0);
            assertEquals(activeWords, idx.activeWords());

            // Verify decodeActiveWord64 for every active word
            int[] out64 = new int[64];
            for (int w = 0; w < activeWords; w++) {
                idx.decodeActiveWord64(
                        slice.slabBuf(),
                        slice.payloadOffset(),
                        slice.payloadLength(),
                        slice.containerOffsets(),
                        w,
                        slice.paletteRuntimeIds(),
                        out64);
                int wordLo = w << 6;
                for (int b = 0; b < 64; b++) {
                    int activeIdx = wordLo + b;
                    int ord = idx.queryOrdinal(
                            slice.slabBuf(),
                            slice.payloadOffset(),
                            slice.payloadLength(),
                            slice.containerOffsets(),
                            activeIdx);
                    assertEquals(slice.paletteRuntimeIds()[ord], out64[b],
                            "decodeActiveWord64 mismatch at w=" + w + " b=" + b + " threshold=" + threshold);
                }
            }
        }
    }

    private static int computeActiveVoxels(int curveId, long octreeMask64) {
        if (octreeMask64 == -1L || octreeMask64 == 0L) {
            return SECTION_VOXELS;
        }
        if (curveId == LcaSectionCodec.CURVE_H3) {
            return Long.bitCount(octreeMask64) << 6;
        }
        if (curveId == LcaSectionCodec.CURVE_YZX || curveId == LcaSectionCodec.CURVE_Y_H2) {
            int sCount = 0;
            for (int octY = 0; octY < 4; octY++) {
                if (((octreeMask64 >>> (octY << 4)) & 0xFFFFL) != 0L) {
                    sCount++;
                }
            }
            if (sCount > 0 && sCount < 4) {
                return sCount << 10;
            }
        }
        return SECTION_VOXELS;
    }

    private static LcaOffHeapModeAView encodeToOffHeapView(int[] voxels, ByteOrder order) {
        LcaModeABlockSection encoded = LcaModeABlockSection.encodeFromRuntimeVoxels(voxels);
        byte[] payload = encoded.blockPayloadRaw();
        ByteBuffer direct = ByteBuffer.allocateDirect(payload.length + 16).order(order);
        direct.position(8);
        direct.put(payload);
        try {
            LcaModeABlockSection.OffHeapModeASlice slice = LcaModeABlockSection.validateAndSlicePayloadFromBuffer(
                    direct,
                    8,
                    8 + payload.length,
                    encoded.curveId(),
                    encoded.blockMode(),
                    encoded.octreeMask64(),
                    encoded.paletteRuntimeIds(),
                    null);
            return new LcaOffHeapModeAView(slice);
        } catch (CorruptRegionEntryException ex) {
            throw new AssertionError("Failed to slice freshly encoded Mode A payload", ex);
        }
    }
}
