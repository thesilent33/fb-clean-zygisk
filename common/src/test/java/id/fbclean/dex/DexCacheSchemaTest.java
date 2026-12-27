package id.fbclean.dex;

import org.junit.jupiter.api.Test;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;

class DexCacheSchemaTest {

    @Test
    void roundTripSerializesResolvedDescriptors() {
        DexCacheSchema cache = new DexCacheSchema();
        cache.versionCode = 708120002L;
        cache.scannedDexCount = 28;
        cache.scanTimeMs = 1450L;
        cache.classes.put("marketplace_relay", Collections.singletonList("LX/Abc;"));
        cache.methods.put("feed_sponsored", Arrays.asList("LX/Def;->a()Z", "LX/Ghi;->b()Ljava/lang/String;"));

        DexCacheSchema restored = DexCacheSchema.fromJson(cache.toJson());
        assertEquals(708120002L, restored.versionCode);
        assertEquals(28, restored.scannedDexCount);
        assertEquals(1450L, restored.scanTimeMs);
        assertEquals(Collections.singletonList("LX/Abc;"), restored.classes.get("marketplace_relay"));
        assertEquals(3, restored.totalDiscoveredTargets());
        assertEquals(DexCacheSchema.CACHE_SCHEMA_VERSION, restored.cacheSchemaVersion);
    }

    @Test
    void parsesDexClassAndMethodDescriptors() {
        assertEquals("X.01bC", DexCacheSchema.descriptorToClassName("LX/01bC;"));
        assertEquals("com.facebook.graphql.model.GraphQLStory",
                DexCacheSchema.descriptorToClassName("Lcom/facebook/graphql/model/GraphQLStory;"));

        String[] parsed = DexCacheSchema.parseMethodDescriptor(
                "LX/01bC;->A0K(Lcom/facebook/graphql/model/GraphQLFeedUnitEdge;)Z");
        assertNotNull(parsed);
        assertEquals("X.01bC", parsed[0]);
        assertEquals("A0K", parsed[1]);
        assertEquals("(Lcom/facebook/graphql/model/GraphQLFeedUnitEdge;)Z", parsed[2]);
        assertNull(DexCacheSchema.parseMethodDescriptor("malformed"));
    }
}
