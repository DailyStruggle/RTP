package io.github.dailystruggle.anvil;

import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Optional native C11/SIMD accelerator SPI for `.lca` Mode A section codecs ({@code goldleaf-ADR-028}).
 *
 * <p>Keeps {@code :anvil-api} standalone with zero platform or server imports ({@code ADR-115},
 * {@code ADR-126}). Implementations are discovered via {@link ServiceLoader} and must produce
 * bit-exact output identical to the pure-Java reference paths in {@link LcaModeABlockSection}.
 * When no provider is registered or a provider returns {@link #STATUS_FALLBACK}, callers fall back
 * cleanly to pure Java.</p>
 *
 * @governedBy ADR-115, ADR-126, goldleaf-ADR-028, anvil-api-ADR-007
 * @trace REQ-RTP-S-004, REQ-RTP-S-005
 */
public interface LcaNativeCodecSpi {

    /** Native kernel succeeded and populated all output buffers. */
    int STATUS_OK = 0;

    /** Native backend is unavailable or declined; caller shall execute the pure-Java reference path. */
    int STATUS_FALLBACK = 1;

    /** Input data violated codec bounds (e.g., ordinal {@code >= palLen}); caller shall fail closed. */
    int STATUS_INVALID_INPUT = -1;

    /**
     * Returns {@code true} if this native provider is currently active and ready for calls.
     */
    boolean isAvailable();

    /**
     * Repacks Minecraft {@code SimpleBitStorage.getRaw()} {@code long[]} words directly into
     * tightly packed {@code flatBits} bytes at {@code outBuf[outOffset ..]} and writes the
     * computed CBIT T6b {@code octreeMask64} into {@code outOctreeMask64[0]}.
     *
     * @param storageRaw      source {@code SimpleBitStorage} backing array
     * @param storageBits     bits per entry in {@code storageRaw} ({@code 4..8})
     * @param flatBits        target flat bit-width ({@code 1..8})
     * @param palLen          section palette length ({@code 2..256})
     * @param yzxToOctant6    4,096-entry lookup table mapping YZX index to 3D Hilbert octant ({@code 0..63})
     * @param outBuf          destination wire frame buffer (must already be zeroed in payload range)
     * @param outOffset       byte offset in {@code outBuf} where the flat payload starts
     * @param outOctreeMask64 1-element output array receiving the computed 64-bit octree mask
     * @return {@link #STATUS_OK}, {@link #STATUS_INVALID_INPUT}, or {@link #STATUS_FALLBACK}
     */
    int encodeFlatBitpackFromSimpleBitStorage(
            long[] storageRaw,
            int storageBits,
            int flatBits,
            int palLen,
            int[] yzxToOctant6,
            byte[] outBuf,
            int outOffset,
            long[] outOctreeMask64
    );

    /**
     * Unpacks all 4,096 YZX palette ordinals from a {@code BLOCK_MODE_FLAT_BITPACK} payload into
     * {@code outYzx4096}, clamping any ordinal {@code >= palLen} to {@code 0}.
     *
     * @param flatPayload raw flat-bitpack byte payload
     * @param flatBits    bits per voxel ({@code 1..12})
     * @param palLen      section palette length
     * @param outYzx4096  destination array of length {@code >= 4096}
     * @return {@link #STATUS_OK} or {@link #STATUS_FALLBACK}
     */
    int unpackFlatOrdinals(
            byte[] flatPayload,
            int flatBits,
            int palLen,
            int[] outYzx4096
    );

    /**
     * Unpacks all 4,096 YZX palette ordinals from a {@code BLOCK_MODE_DELTA_ROARING} payload into
     * {@code outYzx4096} across all four container tags and Hilbert/scanline curves
     * ({@code goldleaf-ADR-028}). Default implementation declines to pure Java for compatibility.
     *
     * @param payload          raw delta-roaring section payload bytes
     * @param containerOffsets per-minority-ordinal byte offsets ({@code ord = i + 1})
     * @param curveId          section space-filling curve ID ({@code 0..3})
     * @param octreeMask64     64-bit octree occupancy mask
     * @param curveToYzx4096   4,096-entry LUT mapping curve index to YZX index
     * @param outYzx4096       destination array of length {@code >= 4096}
     * @return {@link #STATUS_OK} or {@link #STATUS_FALLBACK}
     */
    default int unpackDeltaRoaringOrdinals(
            byte[] payload,
            short[] containerOffsets,
            int curveId,
            long octreeMask64,
            int[] curveToYzx4096,
            int[] outYzx4096
    ) {
        return STATUS_FALLBACK;
    }

    /**
     * Returns the active {@link LcaNativeCodecSpi} provider, or {@code null} when pure Java is active.
     */
    static LcaNativeCodecSpi active() {
        LcaNativeCodecSpi override = Registry.testOverride;
        if (override != null) {
            return override.isAvailable() ? override : null;
        }
        LcaNativeCodecSpi discovered = Registry.DISCOVERED;
        return (discovered != null && discovered.isAvailable()) ? discovered : null;
    }

    /**
     * Package-private test hook for deterministic SPI dispatch and fallback unit tests.
     */
    static void setTestOverride(LcaNativeCodecSpi override) {
        Registry.testOverride = override;
    }

    final class Registry {
        private static final Logger LOGGER = Logger.getLogger(LcaNativeCodecSpi.class.getName());
        private static volatile LcaNativeCodecSpi testOverride;
        private static final LcaNativeCodecSpi DISCOVERED = discover();

        private Registry() {
        }

        private static LcaNativeCodecSpi discover() {
            try {
                ServiceLoader<LcaNativeCodecSpi> loader = ServiceLoader.load(
                        LcaNativeCodecSpi.class,
                        LcaNativeCodecSpi.class.getClassLoader()
                );
                for (LcaNativeCodecSpi candidate : loader) {
                    if (candidate != null) {
                        return candidate;
                    }
                }
            } catch (ServiceConfigurationError | LinkageError ex) {
                LOGGER.log(Level.WARNING, "Failed to load LcaNativeCodecSpi provider; falling back to pure Java", ex);
            }
            return null;
        }
    }
}
