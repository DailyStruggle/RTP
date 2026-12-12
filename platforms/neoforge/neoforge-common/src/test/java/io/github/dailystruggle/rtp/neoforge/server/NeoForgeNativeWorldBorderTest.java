package io.github.dailystruggle.rtp.neoforge.server;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("NeoForgeServerAccessor native WorldBorder cache lifecycle and factory delegation")
class NeoForgeNativeWorldBorderTest {

  @Test
  void unloadedWorldLookupInvalidationAndUnbindAreSafeNoOps() {
    NeoForgeServerAccessor accessor = new NeoForgeServerAccessor();
    assertNull(accessor.getWorldBorder(null));
    assertNull(accessor.getWorldBorder("minecraft:overworld"));
    assertNull(accessor.getWorldBorder("overworld"));
    assertNull(accessor.getShape("minecraft:overworld"));

    assertDoesNotThrow(() -> accessor.invalidateWorldCache(null));
    assertDoesNotThrow(() -> accessor.invalidateWorldCache("minecraft:overworld"));
    assertDoesNotThrow(accessor::unbindServer);
  }

  @Test
  void compiledBytecodeDelegatesToSharedWorldBorderFactoriesAndIdentityCache() throws Exception {
    String resource = NeoForgeServerAccessor.class.getName().replace('.', '/') + ".class";
    URL url = NeoForgeServerAccessor.class.getClassLoader().getResource(resource);
    if (url != null && "file".equals(url.getProtocol())) {
      String classBytes =
          new String(Files.readAllBytes(Paths.get(url.toURI())), StandardCharsets.ISO_8859_1);
      assertTrue(
          classBytes.contains("fromBlockBounds"),
          "NeoForgeServerAccessor must delegate native border creation to WorldBorder.fromBlockBounds");
      assertTrue(
          classBytes.contains("createNativeSquareShape"),
          "NeoForgeServerAccessor must delegate native shape creation to WorldBorder.createNativeSquareShape");
      assertTrue(
          classBytes.contains("CachedNativeBorder"),
          "NeoForgeServerAccessor must cache identity-checked CachedNativeBorder entries");
      assertTrue(
          classBytes.contains("invalidateWorldCache"),
          "NeoForgeServerAccessor must implement invalidateWorldCache");
    }
  }
}
