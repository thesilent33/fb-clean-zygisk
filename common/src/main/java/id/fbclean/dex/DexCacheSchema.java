package id.fbclean.dex;

import id.fbclean.config.ConfigCodec;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Serializable cache of DexKit-resolved class and method descriptors per Facebook versionCode.
 */
public final class DexCacheSchema {
    public static final int CACHE_SCHEMA_VERSION = 1;

    public int cacheSchemaVersion = CACHE_SCHEMA_VERSION;
    public long versionCode;
    public int scannedDexCount;
    public long scanTimeMs;
    public Map<String, List<String>> classes = new LinkedHashMap<>();
    public Map<String, List<String>> methods = new LinkedHashMap<>();

    public String toJson() {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("{\n");
        sb.append("  \"cache_schema_version\": ").append(cacheSchemaVersion).append(",\n");
        sb.append("  \"version_code\": ").append(versionCode).append(",\n");
        sb.append("  \"scanned_dex_count\": ").append(scannedDexCount).append(",\n");
        sb.append("  \"scan_time_ms\": ").append(scanTimeMs).append(",\n");
        sb.append("  \"classes\": ");
        appendStringListMap(sb, classes);
        sb.append(",\n");
        sb.append("  \"methods\": ");
        appendStringListMap(sb, methods);
        sb.append("\n}\n");
        return sb.toString();
    }

    public static DexCacheSchema fromJson(String json) {
        Object parsed = new ConfigCodec.SimpleJsonParser(json).parse();
        if (!(parsed instanceof Map)) {
            throw new ConfigCodec.ConfigValidationException("Dex cache root must be an object");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> root = (Map<String, Object>) parsed;
        DexCacheSchema out = new DexCacheSchema();
        if (root.get("cache_schema_version") instanceof Number) {
            out.cacheSchemaVersion = ((Number) root.get("cache_schema_version")).intValue();
        }
        if (root.get("version_code") instanceof Number) {
            out.versionCode = ((Number) root.get("version_code")).longValue();
        }
        if (root.get("scanned_dex_count") instanceof Number) {
            out.scannedDexCount = ((Number) root.get("scanned_dex_count")).intValue();
        }
        if (root.get("scan_time_ms") instanceof Number) {
            out.scanTimeMs = ((Number) root.get("scan_time_ms")).longValue();
        }
        out.classes = readStringListMap(root.get("classes"));
        out.methods = readStringListMap(root.get("methods"));
        return out;
    }

    public int totalDiscoveredTargets() {
        int total = 0;
        for (List<String> v : classes.values()) total += v.size();
        for (List<String> v : methods.values()) total += v.size();
        return total;
    }

    private static void appendStringListMap(StringBuilder sb, Map<String, List<String>> map) {
        sb.append("{");
        boolean firstEntry = true;
        for (Map.Entry<String, List<String>> e : map.entrySet()) {
            if (!firstEntry) sb.append(",");
            firstEntry = false;
            sb.append("\n    ");
            ConfigCodec.appendJsonString(sb, e.getKey());
            sb.append(": [");
            List<String> vals = e.getValue();
            if (vals != null) {
                for (int i = 0; i < vals.size(); i++) {
                    if (i > 0) sb.append(", ");
                    ConfigCodec.appendJsonString(sb, vals.get(i));
                }
            }
            sb.append("]");
        }
        if (!map.isEmpty()) sb.append("\n  ");
        sb.append("}");
    }

    private static Map<String, List<String>> readStringListMap(Object obj) {
        Map<String, List<String>> res = new LinkedHashMap<>();
        if (!(obj instanceof Map)) return res;
        @SuppressWarnings("unchecked")
        Map<String, Object> raw = (Map<String, Object>) obj;
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            List<String> list = new ArrayList<>();
            if (e.getValue() instanceof List) {
                for (Object item : (List<?>) e.getValue()) {
                    if (item instanceof String) list.add((String) item);
                }
            }
            res.put(e.getKey(), list);
        }
        return res;
    }
}
