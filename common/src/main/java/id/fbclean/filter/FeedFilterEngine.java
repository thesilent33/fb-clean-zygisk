package id.fbclean.filter;

import id.fbclean.config.ModConfig;
import java.util.List;
import java.util.Locale;

/**
 * Pure decision engine classifying Facebook GraphQL / feed units against {@link ModConfig}.
 */
public final class FeedFilterEngine {

    private FeedFilterEngine() {}

    public enum Surface {
        NEWS_FEED,
        MARKETPLACE,
        PROFILE,
        SEARCH,
        REELS_VIEWER
    }

    public enum BlockReason {
        NONE,
        SPONSORED_POST,
        PROMOTED_POST,
        SUGGESTED_POST,
        AFFILIATE_CARD,
        REELS_IN_FEED,
        STORIES_IN_FEED,
        TOP_STORIES_HEADER,
        GROUP_POST,
        PYMK,
        MARKETPLACE_AD,
        PROFILE_SPONSORED,
        SEARCH_SPONSORED,
        REELS_AD,
        KEYWORD_MATCH;

        public boolean isBlocked() {
            return this != NONE;
        }
    }

    public static final class UnitSignals {
        public final Surface surface;
        public final String typeName;
        public final String category;
        public final boolean sponsored;
        public final boolean promoted;
        public final boolean suggested;
        public final boolean affiliate;
        public final boolean reelsUnit;
        public final boolean storiesUnit;
        public final boolean topStoriesHeader;
        public final boolean groupPost;
        public final boolean pymk;
        public final String visibleText;

        private UnitSignals(Builder b) {
            this.surface = b.surface;
            this.typeName = b.typeName;
            this.category = b.category;
            this.sponsored = b.sponsored;
            this.promoted = b.promoted;
            this.suggested = b.suggested;
            this.affiliate = b.affiliate;
            this.reelsUnit = b.reelsUnit;
            this.storiesUnit = b.storiesUnit;
            this.topStoriesHeader = b.topStoriesHeader;
            this.groupPost = b.groupPost;
            this.pymk = b.pymk;
            this.visibleText = b.visibleText;
        }

        public static Builder builder(Surface surface) {
            return new Builder(surface);
        }

        public static final class Builder {
            private final Surface surface;
            private String typeName = "";
            private String category = "";
            private boolean sponsored;
            private boolean promoted;
            private boolean suggested;
            private boolean affiliate;
            private boolean reelsUnit;
            private boolean storiesUnit;
            private boolean topStoriesHeader;
            private boolean groupPost;
            private boolean pymk;
            private String visibleText = "";

            private Builder(Surface surface) {
                this.surface = surface == null ? Surface.NEWS_FEED : surface;
            }

            public Builder typeName(String v) { this.typeName = v == null ? "" : v; return this; }
            public Builder category(String v) { this.category = v == null ? "" : v; return this; }
            public Builder sponsored(boolean v) { this.sponsored = v; return this; }
            public Builder promoted(boolean v) { this.promoted = v; return this; }
            public Builder suggested(boolean v) { this.suggested = v; return this; }
            public Builder affiliate(boolean v) { this.affiliate = v; return this; }
            public Builder reelsUnit(boolean v) { this.reelsUnit = v; return this; }
            public Builder storiesUnit(boolean v) { this.storiesUnit = v; return this; }
            public Builder topStoriesHeader(boolean v) { this.topStoriesHeader = v; return this; }
            public Builder groupPost(boolean v) { this.groupPost = v; return this; }
            public Builder pymk(boolean v) { this.pymk = v; return this; }
            public Builder visibleText(String v) { this.visibleText = v == null ? "" : v; return this; }

            public UnitSignals build() {
                return new UnitSignals(this);
            }
        }
    }

    public static BlockReason evaluate(ModConfig cfg, UnitSignals s) {
        if (cfg == null || s == null) return BlockReason.NONE;

        String upperType = s.typeName.toUpperCase(Locale.ROOT);
        String upperCat = s.category.toUpperCase(Locale.ROOT);

        boolean isSponsored = s.sponsored
                || upperCat.contains("SPONSORED")
                || upperType.contains("SPONSORED")
                || upperType.contains("FBMULTIADSFEEDUNIT")
                || upperType.contains("SEARCH_ADS")
                || upperType.contains("SHOPPABLE_ADS");
        boolean isPromoted = s.promoted
                || upperCat.contains("PROMOT")
                || upperType.contains("PROMOTED")
                || upperType.contains("BOOSTEDLISTING")
                || upperType.contains("QUICKPROMOTION");
        boolean isSuggested = s.suggested
                || upperCat.contains("ENGAGEMENT")
                || upperCat.contains("SUGGESTED")
                || upperCat.contains("FRIENDLY_FEED_MID_CARD")
                || upperCat.contains("INJECTED_STORY")
                || upperCat.contains("SHOWCASE")
                || upperType.contains("SUGGESTED")
                || upperType.contains("SHOWCASE_GROUP_DIGEST");
        boolean isAffiliate = s.affiliate
                || upperType.contains("AFFILIATE")
                || upperType.contains("SHOPPING_PRODUCT")
                || upperType.contains("COMMERCE_PRODUCT");
        boolean isPymk = s.pymk
                || upperType.contains("PEOPLEYOUMAYKNOW")
                || upperType.contains("PYMK")
                || upperType.contains("FRIENDSYOUMAYKNOW")
                || upperType.contains("FRIENDREQUESTSFEEDUNIT")
                || upperType.contains("PYMGF")
                || upperType.contains("PAGESYOUMAYLIKE")
                || upperType.contains("PYML");
        boolean isReels = s.reelsUnit
                || upperCat.contains("FB_SHORTS")
                || upperCat.contains("REELS")
                || upperType.contains("FBSHORTS")
                || upperType.contains("REELS")
                || upperType.contains("FANHUBREELS")
                || upperType.contains("RIFU")
                || upperType.contains("SHORTFORMVIDEO");
        boolean isStories = s.storiesUnit
                || upperCat.contains("FB_STORIES")
                || upperCat.contains("STORIES_TRAY")
                || upperType.contains("STORIESTRAY")
                || upperType.contains("STORIESONECOLUMN")
                || upperType.contains("STORIESSINGLEBUCKET")
                || upperType.contains("FEEDSTORIES");

        switch (s.surface) {
            case MARKETPLACE:
                if (cfg.blockMarketplaceAds && (isSponsored || isPromoted || upperType.contains("MARKETPLACE_AD"))) {
                    return BlockReason.MARKETPLACE_AD;
                }
                break;
            case PROFILE:
                if (cfg.blockProfileSponsored && (isSponsored || isPromoted)) {
                    return BlockReason.PROFILE_SPONSORED;
                }
                break;
            case SEARCH:
                if (cfg.blockSearchSponsored && (isSponsored || isPromoted)) {
                    return BlockReason.SEARCH_SPONSORED;
                }
                break;
            case REELS_VIEWER:
                if (cfg.blockReelsAds && (isSponsored || isPromoted)) {
                    return BlockReason.REELS_AD;
                }
                break;
            case NEWS_FEED:
            default:
                if (cfg.blockSponsoredPosts && isSponsored) return BlockReason.SPONSORED_POST;
                if (cfg.blockPromotedPosts && isPromoted) return BlockReason.PROMOTED_POST;
                if (cfg.blockAffiliateCards && isAffiliate) return BlockReason.AFFILIATE_CARD;
                if (cfg.blockSuggestedPosts && isSuggested) return BlockReason.SUGGESTED_POST;
                if (cfg.blockPymk && isPymk) return BlockReason.PYMK;
                if (cfg.blockTopStoriesHeader && s.topStoriesHeader) return BlockReason.TOP_STORIES_HEADER;
                if (cfg.blockReelsInFeed && isReels) return BlockReason.REELS_IN_FEED;
                if (cfg.blockStoriesInFeed && isStories) return BlockReason.STORIES_IN_FEED;
                if (cfg.blockGroupPosts && s.groupPost) return BlockReason.GROUP_POST;
                break;
        }

        if (matchesKeyword(cfg.keywordFilters, s.visibleText) != null) {
            return BlockReason.KEYWORD_MATCH;
        }
        return BlockReason.NONE;
    }

    public static String matchesKeyword(List<String> keywords, String visibleText) {
        if (keywords == null || keywords.isEmpty() || visibleText == null || visibleText.isEmpty()) {
            return null;
        }
        String lowerText = visibleText.toLowerCase(Locale.ROOT);
        for (String kw : keywords) {
            if (kw == null) continue;
            String trimmed = kw.trim();
            if (trimmed.isEmpty()) continue;
            if (lowerText.contains(trimmed.toLowerCase(Locale.ROOT))) {
                return trimmed;
            }
        }
        return null;
    }
}
