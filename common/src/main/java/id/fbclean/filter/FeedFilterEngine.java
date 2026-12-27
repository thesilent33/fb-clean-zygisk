package id.fbclean.filter;

import id.fbclean.config.ModConfig;
import java.util.List;
import java.util.Locale;

/**
 * Pure decision engine classifying Facebook GraphQL / feed units against {@link ModConfig}.
 * Uses zero-allocation case-insensitive substring checks on hot paths.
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
        if (cfg == null || s == null || !cfg.hasAnyActiveRule()) return BlockReason.NONE;

        String type = s.typeName;
        String cat = s.category;

        boolean isSponsored = s.sponsored
                || containsIgnoreCase(cat, "SPONSORED")
                || containsIgnoreCase(type, "SPONSORED")
                || containsIgnoreCase(type, "FBMULTIADSFEEDUNIT")
                || containsIgnoreCase(type, "SEARCH_ADS")
                || containsIgnoreCase(type, "SHOPPABLE_ADS");
        boolean isPromoted = s.promoted
                || containsIgnoreCase(cat, "PROMOT")
                || containsIgnoreCase(type, "PROMOTED")
                || containsIgnoreCase(type, "BOOSTEDLISTING")
                || containsIgnoreCase(type, "QUICKPROMOTION");

        switch (s.surface) {
            case MARKETPLACE:
                if (cfg.blockMarketplaceAds && (isSponsored || isPromoted || containsIgnoreCase(type, "MARKETPLACE_AD"))) {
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
                if (cfg.blockAffiliateCards && isAffiliateUnit(s, type)) return BlockReason.AFFILIATE_CARD;
                if (cfg.blockSuggestedPosts && isSuggestedUnit(s, type, cat)) return BlockReason.SUGGESTED_POST;
                if (cfg.blockPymk && isPymkUnit(s, type)) return BlockReason.PYMK;
                if (s.topStoriesHeader) {
                    if (cfg.blockTopStoriesHeader) return BlockReason.TOP_STORIES_HEADER;
                } else if (cfg.blockStoriesInFeed && isStoriesUnit(s, type, cat)) {
                    return BlockReason.STORIES_IN_FEED;
                }
                if (cfg.blockReelsInFeed && isReelsUnit(s, type, cat)) return BlockReason.REELS_IN_FEED;
                if (cfg.blockGroupPosts && s.groupPost) return BlockReason.GROUP_POST;
                break;
        }

        if (matchesKeyword(cfg, s.visibleText) != null) {
            return BlockReason.KEYWORD_MATCH;
        }
        return BlockReason.NONE;
    }

    private static boolean isSuggestedUnit(UnitSignals s, String type, String cat) {
        return s.suggested
                || containsIgnoreCase(cat, "ENGAGEMENT")
                || containsIgnoreCase(cat, "SUGGESTED")
                || containsIgnoreCase(cat, "FRIENDLY_FEED_MID_CARD")
                || containsIgnoreCase(cat, "INJECTED_STORY")
                || containsIgnoreCase(cat, "SHOWCASE")
                || containsIgnoreCase(type, "SUGGESTED")
                || containsIgnoreCase(type, "SHOWCASE_GROUP_DIGEST");
    }

    private static boolean isAffiliateUnit(UnitSignals s, String type) {
        return s.affiliate
                || containsIgnoreCase(type, "AFFILIATE")
                || containsIgnoreCase(type, "SHOPPING_PRODUCT")
                || containsIgnoreCase(type, "COMMERCE_PRODUCT");
    }

    private static boolean isPymkUnit(UnitSignals s, String type) {
        return s.pymk
                || containsIgnoreCase(type, "PEOPLEYOUMAYKNOW")
                || containsIgnoreCase(type, "PYMK")
                || containsIgnoreCase(type, "FRIENDSYOUMAYKNOW")
                || containsIgnoreCase(type, "FRIENDREQUESTSFEEDUNIT")
                || containsIgnoreCase(type, "PYMGF")
                || containsIgnoreCase(type, "PAGESYOUMAYLIKE")
                || containsIgnoreCase(type, "PYML");
    }

    private static boolean isReelsUnit(UnitSignals s, String type, String cat) {
        return s.reelsUnit
                || containsIgnoreCase(cat, "FB_SHORTS")
                || containsIgnoreCase(cat, "REELS")
                || containsIgnoreCase(type, "FBSHORTS")
                || containsIgnoreCase(type, "REELS")
                || containsIgnoreCase(type, "FANHUBREELS")
                || containsIgnoreCase(type, "RIFU")
                || containsIgnoreCase(type, "SHORTFORMVIDEO");
    }

    public static boolean isStoriesTypeOrCategory(String type, String cat) {
        return containsIgnoreCase(cat, "FB_STORIES")
                || containsIgnoreCase(cat, "STORIES_TRAY")
                || containsIgnoreCase(type, "STORIESTRAY")
                || containsIgnoreCase(type, "STORIESONECOLUMN")
                || containsIgnoreCase(type, "STORIESSINGLEBUCKET")
                || containsIgnoreCase(type, "FEEDSTORIES");
    }

    private static boolean isStoriesUnit(UnitSignals s, String type, String cat) {
        return s.storiesUnit || isStoriesTypeOrCategory(type, cat);
    }

    public static String matchesKeyword(ModConfig cfg, String visibleText) {
        if (cfg == null || visibleText == null || visibleText.isEmpty()) {
            return null;
        }
        String[] lowerKws = cfg.getLowerKeywordFilters();
        if (lowerKws.length == 0) return null;
        String lowerText = visibleText.toLowerCase(Locale.ROOT);
        for (int i = 0; i < lowerKws.length; i++) {
            String kw = lowerKws[i];
            if (!kw.isEmpty() && lowerText.contains(kw)) {
                return cfg.keywordFilters.get(i);
            }
        }
        return null;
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

    public static boolean containsIgnoreCase(String haystack, String needle) {
        if (haystack == null || needle == null) return false;
        int nLen = needle.length();
        if (nLen == 0) return true;
        int max = haystack.length() - nLen;
        if (max < 0) return false;
        for (int i = 0; i <= max; i++) {
            if (haystack.regionMatches(true, i, needle, 0, nLen)) {
                return true;
            }
        }
        return false;
    }
}
