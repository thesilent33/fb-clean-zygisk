package id.fbclean.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java zero-dependency JSON codec and validator for {@link ModConfig}.
 * Avoids pulling Gson/Moshi/Kotlinx into mod.dex.
 */
public final class ConfigCodec {

    public static final int MAX_JSON_LENGTH = 256 * 1024;
    public static final int MAX_JSON_DEPTH = 16;

    private ConfigCodec() {}

    public static final class ConfigValidationException extends IllegalArgumentException {
        public ConfigValidationException(String message) {
            super(message);
        }
    }

    public static String toJson(ModConfig cfg) {
        if (cfg == null) {
            throw new ConfigValidationException("Config must not be null");
        }
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\n");
        sb.append("  \"schema_version\": ").append(cfg.schemaVersion).append(",\n");
        sb.append("  \"target_version_code\": ").append(cfg.targetVersionCode).append(",\n");
        sb.append("  \"ads\": {\n");
        sb.append("    \"block_sponsored_posts\": ").append(cfg.blockSponsoredPosts).append(",\n");
        sb.append("    \"block_promoted_posts\": ").append(cfg.blockPromotedPosts).append(",\n");
        sb.append("    \"block_suggested_posts\": ").append(cfg.blockSuggestedPosts).append(",\n");
        sb.append("    \"block_affiliate_cards\": ").append(cfg.blockAffiliateCards).append(",\n");
        sb.append("    \"block_reels_in_feed\": ").append(cfg.blockReelsInFeed).append(",\n");
        sb.append("    \"block_stories_in_feed\": ").append(cfg.blockStoriesInFeed).append(",\n");
        sb.append("    \"block_top_stories_header\": ").append(cfg.blockTopStoriesHeader).append(",\n");
        sb.append("    \"block_group_posts\": ").append(cfg.blockGroupPosts).append(",\n");
        sb.append("    \"block_pymk\": ").append(cfg.blockPymk).append(",\n");
        sb.append("    \"block_marketplace_ads\": ").append(cfg.blockMarketplaceAds).append(",\n");
        sb.append("    \"block_profile_sponsored\": ").append(cfg.blockProfileSponsored).append(",\n");
        sb.append("    \"block_search_sponsored\": ").append(cfg.blockSearchSponsored).append(",\n");
        sb.append("    \"block_reels_ads\": ").append(cfg.blockReelsAds).append("\n");
        sb.append("  },\n");
        sb.append("  \"keyword_filters\": [");
        for (int i = 0; i < cfg.keywordFilters.size(); i++) {
            if (i > 0) sb.append(", ");
            appendJsonString(sb, cfg.keywordFilters.get(i));
        }
        sb.append("],\n");
        sb.append("  \"auto_backup\": ").append(cfg.autoBackup).append("\n");
        sb.append("}\n");
        return sb.toString();
    }

    public static ModConfig fromJson(String json) {
        if (json == null || json.trim().isEmpty()) {
            throw new ConfigValidationException("JSON input is empty");
        }
        Object parsed = new SimpleJsonParser(json).parse();
        if (!(parsed instanceof Map)) {
            throw new ConfigValidationException("JSON root must be an object");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> root = (Map<String, Object>) parsed;
        ModConfig cfg = ModConfig.defaults();

        if (root.containsKey("schema_version")) {
            int ver = requireInt(root.get("schema_version"), "schema_version");
            if (ver < 1 || ver > ModConfig.SCHEMA_VERSION) {
                throw new ConfigValidationException("Unsupported schema_version: " + ver);
            }
            cfg.schemaVersion = ver;
        }
        if (root.containsKey("target_version_code")) {
            long vc = requireLong(root.get("target_version_code"), "target_version_code");
            if (vc <= 0) {
                throw new ConfigValidationException("target_version_code must be positive");
            }
            cfg.targetVersionCode = vc;
        }
        if (root.containsKey("ads")) {
            Object adsObj = root.get("ads");
            if (!(adsObj instanceof Map)) {
                throw new ConfigValidationException("'ads' must be a JSON object");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> ads = (Map<String, Object>) adsObj;
            cfg.blockSponsoredPosts = optBool(ads, "block_sponsored_posts", cfg.blockSponsoredPosts);
            cfg.blockPromotedPosts = optBool(ads, "block_promoted_posts", cfg.blockPromotedPosts);
            cfg.blockSuggestedPosts = optBool(ads, "block_suggested_posts", cfg.blockSuggestedPosts);
            cfg.blockAffiliateCards = optBool(ads, "block_affiliate_cards", cfg.blockAffiliateCards);
            cfg.blockReelsInFeed = optBool(ads, "block_reels_in_feed", cfg.blockReelsInFeed);
            cfg.blockStoriesInFeed = optBool(ads, "block_stories_in_feed", cfg.blockStoriesInFeed);
            cfg.blockTopStoriesHeader = optBool(ads, "block_top_stories_header", cfg.blockTopStoriesHeader);
            cfg.blockGroupPosts = optBool(ads, "block_group_posts", cfg.blockGroupPosts);
            cfg.blockPymk = optBool(ads, "block_pymk", cfg.blockPymk);
            cfg.blockMarketplaceAds = optBool(ads, "block_marketplace_ads", cfg.blockMarketplaceAds);
            cfg.blockProfileSponsored = optBool(ads, "block_profile_sponsored", cfg.blockProfileSponsored);
            cfg.blockSearchSponsored = optBool(ads, "block_search_sponsored", cfg.blockSearchSponsored);
            cfg.blockReelsAds = optBool(ads, "block_reels_ads", cfg.blockReelsAds);
        }
        if (root.containsKey("keyword_filters")) {
            Object kwObj = root.get("keyword_filters");
            if (!(kwObj instanceof List)) {
                throw new ConfigValidationException("'keyword_filters' must be a JSON array of strings");
            }
            List<?> rawList = (List<?>) kwObj;
            if (rawList.size() > ModConfig.MAX_KEYWORDS) {
                throw new ConfigValidationException(
                        "'keyword_filters' exceeds maximum of " + ModConfig.MAX_KEYWORDS + " entries");
            }
            List<String> keywords = new ArrayList<>(rawList.size());
            for (Object item : rawList) {
                if (!(item instanceof String)) {
                    throw new ConfigValidationException("'keyword_filters' entries must be strings");
                }
                keywords.add((String) item);
            }
            cfg.setKeywordFilters(keywords);
        }
        if (root.containsKey("auto_backup")) {
            cfg.autoBackup = requireBool(root.get("auto_backup"), "auto_backup");
        }
        return cfg;
    }

    public static void appendJsonString(StringBuilder sb, String s) {
        sb.append('"');
        if (s != null) {
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"': sb.append("\\\""); break;
                    case '\\': sb.append("\\\\"); break;
                    case '\b': sb.append("\\b"); break;
                    case '\f': sb.append("\\f"); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    default:
                        if (c < 0x20) {
                            sb.append(String.format("\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                }
            }
        }
        sb.append('"');
    }

    private static boolean optBool(Map<String, Object> map, String key, boolean defVal) {
        if (!map.containsKey(key)) return defVal;
        return requireBool(map.get(key), "ads." + key);
    }

    private static boolean requireBool(Object v, String field) {
        if (v instanceof Boolean) return (Boolean) v;
        throw new ConfigValidationException("Field '" + field + "' must be a boolean");
    }

    private static int requireInt(Object v, String field) {
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (d == Math.rint(d) && d >= Integer.MIN_VALUE && d <= Integer.MAX_VALUE) {
                return (int) d;
            }
        }
        throw new ConfigValidationException("Field '" + field + "' must be an integer");
    }

    private static long requireLong(Object v, String field) {
        if (v instanceof Number) {
            if (v instanceof Long) return (Long) v;
            double d = ((Number) v).doubleValue();
            if (d == Math.rint(d)) return (long) d;
        }
        throw new ConfigValidationException("Field '" + field + "' must be an integer");
    }

    /**
     * Minimal RFC 8259 recursive-descent JSON parser shared across config & dex cache.
     */
    public static final class SimpleJsonParser {
        private final String input;
        private int pos;
        private int depth;

        public SimpleJsonParser(String input) {
            if (input == null) {
                throw new ConfigValidationException("JSON input is null");
            }
            if (input.length() > MAX_JSON_LENGTH) {
                throw new ConfigValidationException(
                        "JSON input exceeds maximum size of " + MAX_JSON_LENGTH + " bytes");
            }
            this.input = input;
            this.pos = 0;
            this.depth = 0;
        }

        public Object parse() {
            skipWhitespace();
            Object val = parseValue();
            skipWhitespace();
            if (pos != input.length()) {
                throw new ConfigValidationException("Unexpected trailing characters at index " + pos);
            }
            return val;
        }

        private Object parseValue() {
            skipWhitespace();
            if (pos >= input.length()) {
                throw new ConfigValidationException("Unexpected end of JSON input");
            }
            char c = input.charAt(pos);
            switch (c) {
                case '{': return parseObject();
                case '[': return parseArray();
                case '"': return parseString();
                case 't': return parseLiteral("true", Boolean.TRUE);
                case 'f': return parseLiteral("false", Boolean.FALSE);
                case 'n': return parseLiteral("null", null);
                default:
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        return parseNumber();
                    }
                    throw new ConfigValidationException("Unexpected character '" + c + "' at index " + pos);
            }
        }

        private Map<String, Object> parseObject() {
            if (++depth > MAX_JSON_DEPTH) {
                throw new ConfigValidationException("JSON nesting depth exceeds limit (" + MAX_JSON_DEPTH + ")");
            }
            try {
                expect('{');
                Map<String, Object> map = new LinkedHashMap<>();
                skipWhitespace();
                if (peek('}')) {
                    pos++;
                    return map;
                }
                while (true) {
                    skipWhitespace();
                    if (!peek('"')) {
                        throw new ConfigValidationException("Expected string key at index " + pos);
                    }
                    String key = parseString();
                    skipWhitespace();
                    expect(':');
                    Object value = parseValue();
                    map.put(key, value);
                    skipWhitespace();
                    if (peek(',')) {
                        pos++;
                    } else if (peek('}')) {
                        pos++;
                        return map;
                    } else {
                        throw new ConfigValidationException("Expected ',' or '}' at index " + pos);
                    }
                }
            } finally {
                depth--;
            }
        }

        private List<Object> parseArray() {
            if (++depth > MAX_JSON_DEPTH) {
                throw new ConfigValidationException("JSON nesting depth exceeds limit (" + MAX_JSON_DEPTH + ")");
            }
            try {
                expect('[');
                List<Object> list = new ArrayList<>();
                skipWhitespace();
                if (peek(']')) {
                    pos++;
                    return list;
                }
                while (true) {
                    list.add(parseValue());
                    skipWhitespace();
                    if (peek(',')) {
                        pos++;
                    } else if (peek(']')) {
                        pos++;
                        return list;
                    } else {
                        throw new ConfigValidationException("Expected ',' or ']' at index " + pos);
                    }
                }
            } finally {
                depth--;
            }
        }

        private String parseString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < input.length()) {
                char c = input.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= input.length()) {
                        throw new ConfigValidationException("Unterminated escape sequence");
                    }
                    char esc = input.charAt(pos++);
                    switch (esc) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > input.length()) {
                                throw new ConfigValidationException("Incomplete unicode escape");
                            }
                            String hex = input.substring(pos, pos + 4);
                            pos += 4;
                            try {
                                sb.append((char) Integer.parseInt(hex, 16));
                            } catch (NumberFormatException e) {
                                throw new ConfigValidationException("Invalid unicode escape: \\u" + hex);
                            }
                            break;
                        default:
                            throw new ConfigValidationException("Invalid escape '\\" + esc + "'");
                    }
                } else if (c < 0x20) {
                    throw new ConfigValidationException("Unescaped control char in string at index " + (pos - 1));
                } else {
                    sb.append(c);
                }
            }
            throw new ConfigValidationException("Unterminated string literal");
        }

        private Number parseNumber() {
            int start = pos;
            if (peek('-')) pos++;
            if (pos >= input.length() || !Character.isDigit(input.charAt(pos))) {
                throw new ConfigValidationException("Invalid number at index " + start);
            }
            while (pos < input.length() && Character.isDigit(input.charAt(pos))) pos++;
            boolean isFloat = false;
            if (pos < input.length() && input.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                if (pos >= input.length() || !Character.isDigit(input.charAt(pos))) {
                    throw new ConfigValidationException("Invalid fractional number at index " + start);
                }
                while (pos < input.length() && Character.isDigit(input.charAt(pos))) pos++;
            }
            if (pos < input.length() && (input.charAt(pos) == 'e' || input.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < input.length() && (input.charAt(pos) == '+' || input.charAt(pos) == '-')) pos++;
                if (pos >= input.length() || !Character.isDigit(input.charAt(pos))) {
                    throw new ConfigValidationException("Invalid exponent at index " + start);
                }
                while (pos < input.length() && Character.isDigit(input.charAt(pos))) pos++;
            }
            String token = input.substring(start, pos);
            try {
                return isFloat ? Double.parseDouble(token) : Long.parseLong(token);
            } catch (NumberFormatException e) {
                throw new ConfigValidationException("Number out of range: " + token);
            }
        }

        private Object parseLiteral(String expected, Object value) {
            if (input.startsWith(expected, pos)) {
                pos += expected.length();
                return value;
            }
            throw new ConfigValidationException("Unexpected token at index " + pos);
        }

        private void skipWhitespace() {
            while (pos < input.length()) {
                char c = input.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        private boolean peek(char expected) {
            return pos < input.length() && input.charAt(pos) == expected;
        }

        private void expect(char expected) {
            if (!peek(expected)) {
                throw new ConfigValidationException("Expected '" + expected + "' at index " + pos);
            }
            pos++;
        }
    }
}
