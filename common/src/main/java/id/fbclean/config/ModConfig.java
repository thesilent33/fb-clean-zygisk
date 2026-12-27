package id.fbclean.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Configuration model for fb-clean-zygisk.
 * Strictly scoped to ad/clutter filtering, keyword rules, and JSON auto-backup.
 */
public final class ModConfig {
    public static final int SCHEMA_VERSION = 1;
    public static final long DEFAULT_TARGET_VERSION_CODE = 708120002L;
    public static final int MAX_KEYWORDS = 200;
    public static final int MAX_KEYWORD_LENGTH = 128;

    public int schemaVersion = SCHEMA_VERSION;
    public long targetVersionCode = DEFAULT_TARGET_VERSION_CODE;

    // NewsFeed toggles
    public boolean blockSponsoredPosts = true;
    public boolean blockPromotedPosts = true;
    public boolean blockSuggestedPosts = true;
    public boolean blockAffiliateCards = true;
    public boolean blockReelsInFeed = false;
    public boolean blockStoriesInFeed = false;
    public boolean blockTopStoriesHeader = false;
    public boolean blockGroupPosts = false;
    public boolean blockPymk = false;

    // Other Surfaces toggles
    public boolean blockMarketplaceAds = true;
    public boolean blockProfileSponsored = true;
    public boolean blockSearchSponsored = true;
    public boolean blockReelsAds = true;

    public List<String> keywordFilters = new ArrayList<>();
    public boolean autoBackup = true;

    // Precomputed lowercase keywords for zero-allocation hot-path matching
    private String[] lowerKeywordFilters = new String[0];

    public static ModConfig defaults() {
        ModConfig cfg = new ModConfig();
        cfg.applyBasicPreset();
        return cfg;
    }

    public void applyBasicPreset() {
        blockSponsoredPosts = true;
        blockPromotedPosts = true;
        blockSuggestedPosts = true;
        blockAffiliateCards = true;
        blockReelsInFeed = false;
        blockStoriesInFeed = false;
        blockTopStoriesHeader = false;
        blockGroupPosts = false;
        blockPymk = false;
        blockMarketplaceAds = true;
        blockProfileSponsored = true;
        blockSearchSponsored = true;
        blockReelsAds = true;
    }

    public void applyBlockAllPreset() {
        blockSponsoredPosts = true;
        blockPromotedPosts = true;
        blockSuggestedPosts = true;
        blockAffiliateCards = true;
        blockReelsInFeed = true;
        blockStoriesInFeed = true;
        blockTopStoriesHeader = true;
        blockGroupPosts = true;
        blockPymk = true;
        blockMarketplaceAds = true;
        blockProfileSponsored = true;
        blockSearchSponsored = true;
        blockReelsAds = true;
    }

    public void setKeywordFilters(List<String> raw) {
        LinkedHashSet<String> cleaned = new LinkedHashSet<>();
        if (raw != null) {
            for (String item : raw) {
                if (item == null) continue;
                String trimmed = item.trim();
                if (trimmed.isEmpty()) continue;
                if (trimmed.length() > MAX_KEYWORD_LENGTH) {
                    trimmed = trimmed.substring(0, MAX_KEYWORD_LENGTH);
                }
                cleaned.add(trimmed);
                if (cleaned.size() >= MAX_KEYWORDS) break;
            }
        }
        this.keywordFilters = new ArrayList<>(cleaned);
        rebuildLowerKeywords();
    }

    public String[] getLowerKeywordFilters() {
        if (lowerKeywordFilters.length != keywordFilters.size()) {
            rebuildLowerKeywords();
        }
        return lowerKeywordFilters;
    }

    private void rebuildLowerKeywords() {
        int n = keywordFilters.size();
        if (n == 0) {
            lowerKeywordFilters = new String[0];
            return;
        }
        String[] arr = new String[n];
        for (int i = 0; i < n; i++) {
            String k = keywordFilters.get(i);
            arr[i] = k != null ? k.toLowerCase(Locale.ROOT) : "";
        }
        lowerKeywordFilters = arr;
    }

    public List<String> getKeywordFiltersView() {
        return Collections.unmodifiableList(keywordFilters);
    }

    public boolean hasAnyActiveRule() {
        return blockSponsoredPosts
                || blockPromotedPosts
                || blockSuggestedPosts
                || blockAffiliateCards
                || blockReelsInFeed
                || blockStoriesInFeed
                || blockTopStoriesHeader
                || blockGroupPosts
                || blockPymk
                || blockMarketplaceAds
                || blockProfileSponsored
                || blockSearchSponsored
                || blockReelsAds
                || !keywordFilters.isEmpty();
    }

    public int countEnabledAdToggles() {
        int count = 0;
        if (blockSponsoredPosts) count++;
        if (blockPromotedPosts) count++;
        if (blockSuggestedPosts) count++;
        if (blockAffiliateCards) count++;
        if (blockReelsInFeed) count++;
        if (blockStoriesInFeed) count++;
        if (blockTopStoriesHeader) count++;
        if (blockGroupPosts) count++;
        if (blockPymk) count++;
        if (blockMarketplaceAds) count++;
        if (blockProfileSponsored) count++;
        if (blockSearchSponsored) count++;
        if (blockReelsAds) count++;
        return count;
    }

    public ModConfig copy() {
        ModConfig c = new ModConfig();
        c.schemaVersion = this.schemaVersion;
        c.targetVersionCode = this.targetVersionCode;
        c.blockSponsoredPosts = this.blockSponsoredPosts;
        c.blockPromotedPosts = this.blockPromotedPosts;
        c.blockSuggestedPosts = this.blockSuggestedPosts;
        c.blockAffiliateCards = this.blockAffiliateCards;
        c.blockReelsInFeed = this.blockReelsInFeed;
        c.blockStoriesInFeed = this.blockStoriesInFeed;
        c.blockTopStoriesHeader = this.blockTopStoriesHeader;
        c.blockGroupPosts = this.blockGroupPosts;
        c.blockPymk = this.blockPymk;
        c.blockMarketplaceAds = this.blockMarketplaceAds;
        c.blockProfileSponsored = this.blockProfileSponsored;
        c.blockSearchSponsored = this.blockSearchSponsored;
        c.blockReelsAds = this.blockReelsAds;
        c.keywordFilters = new ArrayList<>(this.keywordFilters);
        c.autoBackup = this.autoBackup;
        c.rebuildLowerKeywords();
        return c;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ModConfig)) return false;
        ModConfig that = (ModConfig) o;
        return schemaVersion == that.schemaVersion
                && targetVersionCode == that.targetVersionCode
                && blockSponsoredPosts == that.blockSponsoredPosts
                && blockPromotedPosts == that.blockPromotedPosts
                && blockSuggestedPosts == that.blockSuggestedPosts
                && blockAffiliateCards == that.blockAffiliateCards
                && blockReelsInFeed == that.blockReelsInFeed
                && blockStoriesInFeed == that.blockStoriesInFeed
                && blockTopStoriesHeader == that.blockTopStoriesHeader
                && blockGroupPosts == that.blockGroupPosts
                && blockPymk == that.blockPymk
                && blockMarketplaceAds == that.blockMarketplaceAds
                && blockProfileSponsored == that.blockProfileSponsored
                && blockSearchSponsored == that.blockSearchSponsored
                && blockReelsAds == that.blockReelsAds
                && autoBackup == that.autoBackup
                && Objects.equals(keywordFilters, that.keywordFilters);
    }

    @Override
    public int hashCode() {
        return Objects.hash(
                schemaVersion, targetVersionCode,
                blockSponsoredPosts, blockPromotedPosts, blockSuggestedPosts,
                blockAffiliateCards, blockReelsInFeed, blockStoriesInFeed,
                blockTopStoriesHeader, blockGroupPosts, blockPymk,
                blockMarketplaceAds, blockProfileSponsored, blockSearchSponsored,
                blockReelsAds, keywordFilters, autoBackup
        );
    }
}
