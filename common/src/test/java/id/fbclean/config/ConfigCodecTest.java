package id.fbclean.config;

import org.junit.jupiter.api.Test;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ConfigCodecTest {

    @Test
    void roundTripPreservesAll13TogglesAndKeywords() {
        ModConfig original = ModConfig.defaults();
        original.targetVersionCode = 708120002L;
        original.blockReelsInFeed = true;
        original.blockStoriesInFeed = true;
        original.blockTopStoriesHeader = true;
        original.blockGroupPosts = true;
        original.blockPymk = true;
        original.blockReelsAds = false;
        original.autoBackup = false;
        original.setKeywordFilters(Arrays.asList("promo \"kilat\"", "slot\\gacor", "  pinjol  ", "", "pinjol"));

        String json = ConfigCodec.toJson(original);
        ModConfig restored = ConfigCodec.fromJson(json);

        assertEquals(original, restored);
        assertEquals(Arrays.asList("promo \"kilat\"", "slot\\gacor", "pinjol"), restored.keywordFilters);
        assertEquals(12, restored.countEnabledAdToggles());
    }

    @Test
    void presetsApplyExpectedCounts() {
        ModConfig cfg = ModConfig.defaults();
        cfg.applyBasicPreset();
        assertEquals(8, cfg.countEnabledAdToggles());
        assertTrue(cfg.blockSponsoredPosts);
        assertTrue(cfg.blockMarketplaceAds);
        assertFalse(cfg.blockReelsInFeed);
        assertFalse(cfg.blockPymk);

        cfg.applyBlockAllPreset();
        assertEquals(13, cfg.countEnabledAdToggles());
        assertTrue(cfg.blockReelsInFeed);
        assertTrue(cfg.blockGroupPosts);
        assertTrue(cfg.blockPymk);
    }

    @Test
    void partialJsonFallsBackToDefaultsSafely() {
        String partial = "{ \"ads\": { \"block_pymk\": true }, \"keyword_filters\": [\"crypto\"] }";
        ModConfig cfg = ConfigCodec.fromJson(partial);

        assertTrue(cfg.blockSponsoredPosts);
        assertTrue(cfg.blockPymk);
        assertFalse(cfg.blockReelsInFeed);
        assertEquals(Collections.singletonList("crypto"), cfg.keywordFilters);
        assertTrue(cfg.autoBackup);
    }

    @Test
    void rejectsMalformedAndInvalidSchemaJson() {
        assertThrows(ConfigCodec.ConfigValidationException.class, () -> ConfigCodec.fromJson(""));
        assertThrows(ConfigCodec.ConfigValidationException.class, () -> ConfigCodec.fromJson("[]"));
        assertThrows(ConfigCodec.ConfigValidationException.class, () -> ConfigCodec.fromJson("{ \"schema_version\": 99 }"));
        assertThrows(ConfigCodec.ConfigValidationException.class, () -> ConfigCodec.fromJson("{ \"ads\": { \"block_sponsored_posts\": \"yes\" } }"));
        assertThrows(ConfigCodec.ConfigValidationException.class, () -> ConfigCodec.fromJson("{ \"keyword_filters\": [123] }"));
        assertThrows(ConfigCodec.ConfigValidationException.class, () -> ConfigCodec.fromJson("{ \"ads\": {} } trailing"));
    }

    @Test
    void unicodeEscapeParsesCorrectly() {
        String json = "{ \"keyword_filters\": [\"\\u0041\\u0064s\"] }";
        ModConfig cfg = ConfigCodec.fromJson(json);
        assertEquals(List.of("Ads"), cfg.keywordFilters);
    }

    @Test
    void preservesFourByteEmojiKeywords() {
        ModConfig original = ModConfig.defaults();
        original.setKeywordFilters(Arrays.asList("🔥 promo", "🎰 slot"));
        ModConfig restored = ConfigCodec.fromJson(ConfigCodec.toJson(original));
        assertEquals(original, restored);
        assertEquals(Arrays.asList("🔥 promo", "🎰 slot"), restored.keywordFilters);
    }

    @Test
    void rejectsExcessiveJsonDepthAndOversizedInput() {
        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 32; i++) deep.append("{\"a\":");
        deep.append("1");
        for (int i = 0; i < 32; i++) deep.append("}");
        assertThrows(ConfigCodec.ConfigValidationException.class, () -> ConfigCodec.fromJson(deep.toString()));

        StringBuilder huge = new StringBuilder(ConfigCodec.MAX_JSON_LENGTH + 64);
        huge.append("{\"keyword_filters\":[\"");
        for (int i = 0; i < ConfigCodec.MAX_JSON_LENGTH + 16; i++) huge.append('a');
        huge.append("\"]}");
        assertThrows(ConfigCodec.ConfigValidationException.class, () -> ConfigCodec.fromJson(huge.toString()));
    }

    @Test
    void rejectsExcessiveKeywordCount() {
        StringBuilder sb = new StringBuilder("{\"keyword_filters\":[");
        for (int i = 0; i < ModConfig.MAX_KEYWORDS + 5; i++) {
            if (i > 0) sb.append(',');
            sb.append("\"kw").append(i).append('"');
        }
        sb.append("]}");
        assertThrows(ConfigCodec.ConfigValidationException.class, () -> ConfigCodec.fromJson(sb.toString()));
    }
}
