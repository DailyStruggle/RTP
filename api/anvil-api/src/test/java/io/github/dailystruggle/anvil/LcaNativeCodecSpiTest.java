package io.github.dailystruggle.anvil;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Unit tests for {@link LcaNativeCodecSpi} dispatch, invalid-input fail-closed behavior,
 * and automatic pure-Java fallback ({@code goldleaf-ADR-028}, {@code S-004}).
 */
class LcaNativeCodecSpiTest {

    @AfterEach
    void tearDown() {
        LcaNativeCodecSpi.setTestOverride(null);
    }

    @Test
    void testFallbackWhenProviderDeclinesMatchesPureJava() {
        int[] palette = {0, 1, 2, 3, 4};
        long[] storageRaw = buildSampleSimpleBitStorage(4, palette.length);

        LcaNativeCodecSpi.setTestOverride(null);
        byte[] baseline = LcaModeABlockSection.encodeFlatBitpackFromSimpleBitStorage(palette, 4, storageRaw);
        assertNotNull(baseline);

        AtomicInteger encodeCalls = new AtomicInteger();
        AtomicInteger unpackCalls = new AtomicInteger();
        LcaNativeCodecSpi.setTestOverride(new LcaNativeCodecSpi() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public int encodeFlatBitpackFromSimpleBitStorage(
                    long[] raw, int storageBits, int flatBits, int palLen,
                    int[] yzxToOctant6, byte[] outBuf, int outOffset, long[] outOctreeMask64) {
                encodeCalls.incrementAndGet();
                // Simulate dirty partial write before declining; caller must clear before Java fallback.
                outBuf[outOffset] = (byte) 0xFF;
                return STATUS_FALLBACK;
            }

            @Override
            public int unpackFlatOrdinals(byte[] flatPayload, int flatBits, int palLen, int[] outYzx4096) {
                unpackCalls.incrementAndGet();
                return STATUS_FALLBACK;
            }
        });

        byte[] encoded = LcaModeABlockSection.encodeFlatBitpackFromSimpleBitStorage(palette, 4, storageRaw);
        assertEquals(1, encodeCalls.get());
        assertArrayEquals(baseline, encoded);

        int[] palMap = {0, 1, 2, 3, 4};
        LcaModeABlockSection section = LcaModeABlockSection.tryExtractFromChunkFrame(
                encoded, 0, encoded.length, palMap);
        assertNotNull(section);

        int[] unpacked = new int[4096];
        section.materializeOrdinals(unpacked);
        assertEquals(1, unpackCalls.get());

        LcaNativeCodecSpi.setTestOverride(null);
        int[] baselineUnpacked = new int[4096];
        section.materializeOrdinals(baselineUnpacked);
        assertArrayEquals(baselineUnpacked, unpacked);
    }

    @Test
    void testInvalidInputFromProviderFailsClosedToNull() {
        int[] palette = {0, 1, 2, 3};
        long[] storageRaw = buildSampleSimpleBitStorage(4, palette.length);

        LcaNativeCodecSpi.setTestOverride(new LcaNativeCodecSpi() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public int encodeFlatBitpackFromSimpleBitStorage(
                    long[] raw, int storageBits, int flatBits, int palLen,
                    int[] yzxToOctant6, byte[] outBuf, int outOffset, long[] outOctreeMask64) {
                return STATUS_INVALID_INPUT;
            }

            @Override
            public int unpackFlatOrdinals(byte[] flatPayload, int flatBits, int palLen, int[] outYzx4096) {
                return STATUS_FALLBACK;
            }
        });

        assertNull(LcaModeABlockSection.encodeFlatBitpackFromSimpleBitStorage(palette, 4, storageRaw));
    }

    @Test
    void testProviderSuccessShortCircuitsJavaPath() {
        int[] palette = {0, 1, 2, 3};
        long[] storageRaw = buildSampleSimpleBitStorage(4, palette.length);

        byte[] baseline = LcaModeABlockSection.encodeFlatBitpackFromSimpleBitStorage(palette, 4, storageRaw);
        assertNotNull(baseline);
        int[] palMap = {0, 1, 2, 3};
        LcaModeABlockSection section = LcaModeABlockSection.tryExtractFromChunkFrame(
                baseline, 0, baseline.length, palMap);
        assertNotNull(section);

        AtomicInteger unpackCalls = new AtomicInteger();
        LcaNativeCodecSpi.setTestOverride(new LcaNativeCodecSpi() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public int encodeFlatBitpackFromSimpleBitStorage(
                    long[] raw, int storageBits, int flatBits, int palLen,
                    int[] yzxToOctant6, byte[] outBuf, int outOffset, long[] outOctreeMask64) {
                return STATUS_FALLBACK;
            }

            @Override
            public int unpackFlatOrdinals(byte[] flatPayload, int flatBits, int palLen, int[] outYzx4096) {
                unpackCalls.incrementAndGet();
                Arrays.fill(outYzx4096, 0, 4096, 2);
                return STATUS_OK;
            }
        });

        int[] unpacked = new int[4096];
        section.materializeOrdinals(unpacked);
        assertEquals(1, unpackCalls.get());
        assertEquals(2, unpacked[0]);
        assertEquals(2, unpacked[4095]);
    }

    @Test
    void testDeltaRoaringDispatchAndFallback() {
        int[] sparse = new int[4096];
        Arrays.fill(sparse, 10);
        sparse[5] = 20;
        for (int i = 100; i < 140; i++) {
            sparse[i] = 30;
        }
        for (int i = 0; i < 40; i++) {
            sparse[1024 + i * 7] = 50;
        }
        LcaModeABlockSection section = LcaModeABlockSection.encodeFromRuntimeVoxels(sparse);
        assertNotNull(section);

        LcaNativeCodecSpi.setTestOverride(null);
        int[] baseline = new int[4096];
        section.materializeOrdinals(baseline);

        AtomicInteger deltaCalls = new AtomicInteger();
        LcaNativeCodecSpi.setTestOverride(new LcaNativeCodecSpi() {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public int encodeFlatBitpackFromSimpleBitStorage(
                    long[] raw, int storageBits, int flatBits, int palLen,
                    int[] yzxToOctant6, byte[] outBuf, int outOffset, long[] outOctreeMask64) {
                return STATUS_FALLBACK;
            }

            @Override
            public int unpackFlatOrdinals(byte[] flatPayload, int flatBits, int palLen, int[] outYzx4096) {
                return STATUS_FALLBACK;
            }

            @Override
            public int unpackDeltaRoaringOrdinals(
                    byte[] payload, short[] containerOffsets, int curveId, long octreeMask64,
                    int[] curveToYzx4096, int[] outYzx4096) {
                deltaCalls.incrementAndGet();
                outYzx4096[0] = 99;
                return STATUS_FALLBACK;
            }
        });

        int[] fallbackOut = new int[4096];
        section.materializeOrdinals(fallbackOut);
        assertEquals(1, deltaCalls.get());
        assertArrayEquals(baseline, fallbackOut);
    }

    private static long[] buildSampleSimpleBitStorage(int storageBits, int palLen) {
        int entriesPerLong = 64 / storageBits;
        int longs = (4096 + entriesPerLong - 1) / entriesPerLong;
        long[] raw = new long[longs];
        for (int i = 0; i < 4096; i++) {
            int val = (i * 7 + 3) % palLen;
            int w = i / entriesPerLong;
            int shift = (i % entriesPerLong) * storageBits;
            raw[w] |= ((long) val) << shift;
        }
        return raw;
    }
}
