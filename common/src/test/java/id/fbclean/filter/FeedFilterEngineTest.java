package id.fbclean.filter;

import id.fbclean.config.ModConfig;
import id.fbclean.filter.FeedFilterEngine.BlockReason;
import id.fbclean.filter.FeedFilterEngine.Surface;
import id.fbclean.filter.FeedFilterEngine.UnitSignals;
import org.junit.jupiter.api.Test;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class FeedFilterEngineTest {

    @Test
    void blocksSponsoredAndPromotedInNewsFeedWhenEnabled() {
        ModConfig cfg = ModConfig.defaults();
        UnitSignals sponsored = UnitSignals.builder(Surface.NEWS_FEED)
                .category("SPONSORED")
                .build();
        UnitSignals promoted = UnitSignals.builder(Surface.NEWS_FEED)
                .promoted(true)
                .build();

        assertEquals(BlockReason.SPONSORED_POST, FeedFilterEngine.evaluate(cfg, sponsored));
        assertEquals(BlockReason.PROMOTED_POST, FeedFilterEngine.evaluate(cfg, promoted));

        cfg.blockSponsoredPosts = false;
        assertEquals(BlockReason.NONE, FeedFilterEngine.evaluate(cfg, sponsored));
    }

    @Test
    void respectsOptionalFeedClutterToggles() {
        ModConfig cfg = ModConfig.defaults();
        UnitSignals reels = UnitSignals.builder(Surface.NEWS_FEED).typeName("FbShortsFeedUnit").build();
        UnitSignals stories = UnitSignals.builder(Surface.NEWS_FEED).typeName("StoriesTrayFeedUnit").build();
        UnitSignals pymk = UnitSignals.builder(Surface.NEWS_FEED).typeName("PeopleYouMayKnowFeedUnit").build();
        UnitSignals group = UnitSignals.builder(Surface.NEWS_FEED).groupPost(true).build();
        UnitSignals topHeader = UnitSignals.builder(Surface.NEWS_FEED).topStoriesHeader(true).build();

        assertEquals(BlockReason.NONE, FeedFilterEngine.evaluate(cfg, reels));
        assertEquals(BlockReason.NONE, FeedFilterEngine.evaluate(cfg, stories));
        assertEquals(BlockReason.NONE, FeedFilterEngine.evaluate(cfg, pymk));
        assertEquals(BlockReason.NONE, FeedFilterEngine.evaluate(cfg, group));
        assertEquals(BlockReason.NONE, FeedFilterEngine.evaluate(cfg, topHeader));

        cfg.applyBlockAllPreset();
        assertEquals(BlockReason.REELS_IN_FEED, FeedFilterEngine.evaluate(cfg, reels));
        assertEquals(BlockReason.STORIES_IN_FEED, FeedFilterEngine.evaluate(cfg, stories));
        assertEquals(BlockReason.PYMK, FeedFilterEngine.evaluate(cfg, pymk));
        assertEquals(BlockReason.GROUP_POST, FeedFilterEngine.evaluate(cfg, group));
        assertEquals(BlockReason.TOP_STORIES_HEADER, FeedFilterEngine.evaluate(cfg, topHeader));
    }

    @Test
    void evaluatesOtherSurfacesIndependently() {
        ModConfig cfg = ModConfig.defaults();
        assertEquals(BlockReason.MARKETPLACE_AD, FeedFilterEngine.evaluate(
                cfg, UnitSignals.builder(Surface.MARKETPLACE).sponsored(true).build()));
        assertEquals(BlockReason.PROFILE_SPONSORED, FeedFilterEngine.evaluate(
                cfg, UnitSignals.builder(Surface.PROFILE).sponsored(true).build()));
        assertEquals(BlockReason.SEARCH_SPONSORED, FeedFilterEngine.evaluate(
                cfg, UnitSignals.builder(Surface.SEARCH).promoted(true).build()));
        assertEquals(BlockReason.REELS_AD, FeedFilterEngine.evaluate(
                cfg, UnitSignals.builder(Surface.REELS_VIEWER).sponsored(true).build()));

        cfg.blockReelsAds = false;
        assertEquals(BlockReason.NONE, FeedFilterEngine.evaluate(
                cfg, UnitSignals.builder(Surface.REELS_VIEWER).sponsored(true).build()));
    }

    @Test
    void keywordMatchingIsCaseInsensitive() {
        ModConfig cfg = ModConfig.defaults();
        cfg.setKeywordFilters(Arrays.asList("Pinjol", "Judi Online"));

        UnitSignals organic = UnitSignals.builder(Surface.NEWS_FEED)
                .visibleText("Promo PINJOL cepat cair tanpa syarat!")
                .build();
        UnitSignals clean = UnitSignals.builder(Surface.NEWS_FEED)
                .visibleText("Foto liburan keluarga di pantai.")
                .build();

        assertEquals(BlockReason.KEYWORD_MATCH, FeedFilterEngine.evaluate(cfg, organic));
        assertEquals(BlockReason.NONE, FeedFilterEngine.evaluate(cfg, clean));
    }

    @Test
    void classifiesFacebook590GraphQLFeedStoryCategories() {
        ModConfig cfg = ModConfig.defaults();
        assertEquals(BlockReason.PROMOTED_POST, FeedFilterEngine.evaluate(
                cfg, UnitSignals.builder(Surface.NEWS_FEED).category("PROMOTION").build()));
        assertEquals(BlockReason.PROMOTED_POST, FeedFilterEngine.evaluate(
                cfg, UnitSignals.builder(Surface.NEWS_FEED).category("HIGH_VALUE_PROMOTION").build()));
        assertEquals(BlockReason.SUGGESTED_POST, FeedFilterEngine.evaluate(
                cfg, UnitSignals.builder(Surface.NEWS_FEED).category("INJECTED_STORY").build()));
        assertEquals(BlockReason.NONE, FeedFilterEngine.evaluate(
                cfg, UnitSignals.builder(Surface.NEWS_FEED).category("FB_SHORTS").build()));

        cfg.blockReelsInFeed = true;
        cfg.blockStoriesInFeed = true;
        assertEquals(BlockReason.REELS_IN_FEED, FeedFilterEngine.evaluate(
                cfg, UnitSignals.builder(Surface.NEWS_FEED).category("FB_SHORTS").build()));
        assertEquals(BlockReason.STORIES_IN_FEED, FeedFilterEngine.evaluate(
                cfg, UnitSignals.builder(Surface.NEWS_FEED).category("FB_STORIES").build()));
    }

    @Test
    void topStoriesHeaderIsIndependentOfInlineStoriesInFeed() {
        ModConfig cfg = ModConfig.defaults();
        cfg.blockStoriesInFeed = true;
        cfg.blockTopStoriesHeader = false;

        UnitSignals topTray = UnitSignals.builder(Surface.NEWS_FEED)
                .typeName("StoriesTrayFeedUnit")
                .topStoriesHeader(true)
                .build();
        UnitSignals inlineStory = UnitSignals.builder(Surface.NEWS_FEED)
                .typeName("StoriesTrayFeedUnit")
                .topStoriesHeader(false)
                .build();

        assertEquals(BlockReason.NONE, FeedFilterEngine.evaluate(cfg, topTray));
        assertEquals(BlockReason.STORIES_IN_FEED, FeedFilterEngine.evaluate(cfg, inlineStory));

        cfg.blockStoriesInFeed = false;
        cfg.blockTopStoriesHeader = true;
        assertEquals(BlockReason.TOP_STORIES_HEADER, FeedFilterEngine.evaluate(cfg, topTray));
        assertEquals(BlockReason.NONE, FeedFilterEngine.evaluate(cfg, inlineStory));
    }

    @Test
    void allTogglesOffFastPathsCleanly() {
        ModConfig cfg = new ModConfig();
        cfg.blockSponsoredPosts = false;
        cfg.blockPromotedPosts = false;
        cfg.blockSuggestedPosts = false;
        cfg.blockAffiliateCards = false;
        cfg.blockMarketplaceAds = false;
        cfg.blockProfileSponsored = false;
        cfg.blockSearchSponsored = false;
        cfg.blockReelsAds = false;
        assertFalse(cfg.hasAnyActiveRule());
        assertEquals(BlockReason.NONE, FeedFilterEngine.evaluate(
                cfg, UnitSignals.builder(Surface.NEWS_FEED).sponsored(true).build()));
    }
}
