package id.fbclean.dex;

import android.app.Application;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.util.Log;

import id.fbclean.NativeBridge;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 3-source DEX discovery (base.apk + ClassLoader reflection + recursive dataDir dextricks scan)
 * backed by statically linked C++ DexKit and per-versionCode JSON caching.
 */
public final class DexTargetResolver {
    private static final String TAG = "FBClean";
    private static final String CACHE_PREFIX = "fbclean_dexcache_";

    private final Application app;
    private volatile DexCacheSchema cachedResult;
    private volatile String versionName = "unknown";
    private volatile long versionCode = 0L;

    public DexTargetResolver(Application app) {
        this.app = app;
        resolveAppVersion();
    }

    public String getVersionName() {
        return versionName;
    }

    public long getVersionCode() {
        return versionCode;
    }

    public DexCacheSchema getLatestCache() {
        return cachedResult;
    }

    public synchronized DexCacheSchema resolveOrLoadCache(boolean forceRescan) {
        File cacheFile = getCacheFile();
        if (!forceRescan && cacheFile.isFile() && cacheFile.length() > 10) {
            try {
                DexCacheSchema loaded = DexCacheSchema.fromJson(readUtf8(cacheFile));
                if (loaded.cacheSchemaVersion == DexCacheSchema.CACHE_SCHEMA_VERSION
                        && loaded.versionCode == versionCode
                        && loaded.scannedDexCount > 1) {
                    cachedResult = loaded;
                    Log.i(TAG, "Loaded DexKit cache for v" + versionCode
                            + " (dexCount=" + loaded.scannedDexCount
                            + ", targets=" + loaded.totalDiscoveredTargets() + ")");
                    return loaded;
                }
            } catch (Throwable t) {
                Log.w(TAG, "Invalid DexKit cache file, will rescan", t);
            }
        }

        long t0 = System.currentTimeMillis();
        List<String> dexPaths = discoverAllDexSources();
        Log.i(TAG, "Discovered " + dexPaths.size() + " candidate APK/DEX paths for v" + versionCode);
        for (String p : dexPaths) {
            Log.d(TAG, "  DEX source: " + p);
        }

        // Targeted diagnostic & hook discovery signatures for Facebook 590.1.0.55.111
        Map<String, String[]> classQueries = new LinkedHashMap<>();
        classQueries.put("marketplace_relay", new String[]{"RelayFBNetwork_Marketplace"});
        classQueries.put("feed_unit_edge", new String[]{"GraphQLFeedUnitEdge"});
        classQueries.put("pymk_unit", new String[]{"PeopleYouMayKnow"});
        classQueries.put("sponsored_data", new String[]{"SponsoredData"});
        classQueries.put("reels_shorts_ad", new String[]{"fb_shorts_ad"});
        classQueries.put("reels_sponsored_unit", new String[]{"FbShorts", "SponsoredData"});
        classQueries.put("stories_tray_unit", new String[]{"StoriesTrayFeedUnit"});
        classQueries.put("affiliate_unit", new String[]{"affiliate_"});
        classQueries.put("tab_bar_layout", new String[]{"TabBarContainerLayout"});

        Map<String, String[]> methodQueries = new LinkedHashMap<>();
        methodQueries.put("feed_category_check", new String[]{"SPONSORED", "ENGAGEMENT"});
        methodQueries.put("feed_sponsored_check", new String[]{"SponsoredData"});
        methodQueries.put("feed_is_sponsored", new String[]{"isSponsored"});
        methodQueries.put("marketplace_ad_req", new String[]{"RelayFBNetwork_Marketplace"});
        methodQueries.put("search_sponsored", new String[]{"search_sponsored"});
        methodQueries.put("profile_sponsored", new String[]{"profile_sponsored"});
        methodQueries.put("reels_sponsored", new String[]{"sponsored_reels"});
        methodQueries.put("pymk_feed_unit", new String[]{"PeopleYouMayKnowFeedUnit"});
        methodQueries.put("suggested_feed_unit", new String[]{"SUGGESTED_FOR_YOU"});

        String[] cKeys = classQueries.keySet().toArray(new String[0]);
        String[][] cVals = classQueries.values().toArray(new String[0][]);
        String[] mKeys = methodQueries.keySet().toArray(new String[0]);
        String[][] mVals = methodQueries.values().toArray(new String[0][]);

        String rawJson = NativeBridge.nativeScanDexPaths(
                dexPaths.toArray(new String[0]), cKeys, cVals, mKeys, mVals);
        long elapsed = System.currentTimeMillis() - t0;

        DexCacheSchema result = new DexCacheSchema();
        result.versionCode = versionCode;
        result.scanTimeMs = elapsed;
        if (rawJson != null && !rawJson.isEmpty()) {
            try {
                DexCacheSchema parsed = DexCacheSchema.fromJson(rawJson);
                result.scannedDexCount = parsed.scannedDexCount;
                result.classes = parsed.classes;
                result.methods = parsed.methods;
            } catch (Throwable t) {
                Log.e(TAG, "Failed parsing native DexKit result JSON", t);
            }
        }

        cachedResult = result;
        saveCache(cacheFile, result);
        logScanSummary(result);
        return result;
    }

    public synchronized void clearCache() {
        File f = getCacheFile();
        if (f.exists()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
        cachedResult = null;
        Log.i(TAG, "Cleared DexKit cache for v" + versionCode);
    }

    private File getCacheFile() {
        return new File(app.getFilesDir(), CACHE_PREFIX + versionCode + ".json");
    }

    private void resolveAppVersion() {
        try {
            PackageInfo pi = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
            versionName = pi.versionName != null ? pi.versionName : "unknown";
            versionCode = pi.getLongVersionCode();
        } catch (Throwable t) {
            Log.w(TAG, "Could not query PackageInfo", t);
        }
    }

    /**
     * Collects DEX/APK paths from:
     * 1) ApplicationInfo sourceDir / splitSourceDirs
     * 2) Active ClassLoader reflection (including Facebook's custom MultiDexClassLoader)
     * 3) Recursive dataDir scan for unpacked dextricks/Superpack .dex & .zip/.jar files
     */
    private List<String> discoverAllDexSources() {
        Set<String> paths = new LinkedHashSet<>();

        // Source 1: base.apk + split APKs
        ApplicationInfo ai = app.getApplicationInfo();
        if (ai != null) {
            if (ai.sourceDir != null) paths.add(ai.sourceDir);
            if (ai.splitSourceDirs != null) {
                for (String split : ai.splitSourceDirs) {
                    if (split != null && isDexOrZipFile(new File(split))) {
                        paths.add(split);
                    }
                }
            }
        }

        // Source 2: Reflect over ClassLoader chain
        collectPathsFromClassLoader(app.getClassLoader(), paths);

        // Source 3: Priority dex/ directory + recursive dataDir scan for dextricks / Superpack zips
        File dataDir = app.getDataDir();
        if (dataDir != null && dataDir.isDirectory()) {
            File dexDir = new File(dataDir, "dex");
            if (dexDir.isDirectory()) {
                scanDirForDexFiles(dexDir, paths, 0);
            }
            scanDirForDexFiles(dataDir, paths, 0);
        }

        return new ArrayList<>(paths);
    }

    private void collectPathsFromClassLoader(ClassLoader cl, Set<String> out) {
        ClassLoader curr = cl;
        int depth = 0;
        while (curr != null && depth < 6) {
            inspectObjectForDexPaths(curr, out, 0);
            curr = curr.getParent();
            depth++;
        }
    }

    private void inspectObjectForDexPaths(Object obj, Set<String> out, int depth) {
        if (obj == null || depth > 2) return;
        Class<?> cls = obj.getClass();
        while (cls != null && cls != Object.class) {
            for (Field f : cls.getDeclaredFields()) {
                try {
                    String name = f.getName();
                    if (!name.contains("dex") && !name.contains("Dex")
                            && !name.contains("pathList") && !name.contains("Path")
                            && !name.contains("File")) {
                        continue;
                    }
                    f.setAccessible(true);
                    Object val = f.get(obj);
                    if (val == null) continue;
                    if (val instanceof File) {
                        File file = (File) val;
                        if (isDexOrZipFile(file)) out.add(file.getAbsolutePath());
                    } else if (val instanceof String) {
                        String s = (String) val;
                        if (s.startsWith("/") && isDexOrZipFile(new File(s))) out.add(s);
                    } else if (val.getClass().isArray()) {
                        int len = Array.getLength(val);
                        for (int i = 0; i < len && i < 256; i++) {
                            Object elem = Array.get(val, i);
                            if (elem instanceof File) {
                                File file = (File) elem;
                                if (isDexOrZipFile(file)) out.add(file.getAbsolutePath());
                            } else if (elem != null && depth < 2) {
                                inspectObjectForDexPaths(elem, out, depth + 1);
                            }
                        }
                    } else if (depth < 2 && !val.getClass().getName().startsWith("java.lang.")) {
                        inspectObjectForDexPaths(val, out, depth + 1);
                    }
                } catch (Throwable ignored) {
                }
            }
            cls = cls.getSuperclass();
        }
    }

    private void scanDirForDexFiles(File dir, Set<String> out, int depth) {
        if (depth > 4 || dir == null || !dir.isDirectory()) return;
        String dirName = dir.getName();
        // Skip irrelevant large media/cache folders to keep startup fast
        if (dirName.equals("databases") || dirName.equals("shared_prefs")
                || dirName.equals("lib") || dirName.equals("cache")) {
            return;
        }
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) {
                scanDirForDexFiles(child, out, depth + 1);
            } else if (child.isFile() && child.length() >= 112 && child.length() < 512_000_000L) {
                String n = child.getName();
                // Fast filename filter + strict magic byte check
                if (n.endsWith(".dex") || n.endsWith(".jar") || n.endsWith(".apk")
                        || n.endsWith(".zip") || n.contains("dex")) {
                    if (isDexOrZipFile(child)) {
                        out.add(child.getAbsolutePath());
                    }
                }
            }
        }
    }

    private static boolean isDexOrZipFile(File f) {
        if (f == null || !f.isFile() || !f.canRead() || f.length() < 32) return false;
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] hdr = new byte[4];
            if (fis.read(hdr) != 4) return false;
            boolean isDex = hdr[0] == 'd' && hdr[1] == 'e' && hdr[2] == 'x' && hdr[3] == '\n';
            boolean isZip = hdr[0] == 'P' && hdr[1] == 'K' && hdr[2] == 0x03 && hdr[3] == 0x04;
            return isDex || isZip;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void saveCache(File file, DexCacheSchema cache) {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(cache.toJson().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            Log.w(TAG, "Failed saving DexKit cache", t);
        }
    }

    private void logScanSummary(DexCacheSchema r) {
        Log.i(TAG, "DexKit scan complete in " + r.scanTimeMs + "ms: dexCount="
                + r.scannedDexCount + ", totalTargets=" + r.totalDiscoveredTargets());
        for (Map.Entry<String, List<String>> e : r.classes.entrySet()) {
            Log.i(TAG, "  [Class] " + e.getKey() + " -> " + e.getValue().size()
                    + " matches " + preview(e.getValue()));
        }
        for (Map.Entry<String, List<String>> e : r.methods.entrySet()) {
            Log.i(TAG, "  [Method] " + e.getKey() + " -> " + e.getValue().size()
                    + " matches " + preview(e.getValue()));
        }
    }

    private static String preview(List<String> list) {
        if (list == null || list.isEmpty()) return "[]";
        int limit = Math.min(3, list.size());
        return list.subList(0, limit).toString();
    }

    private static String readUtf8(File f) throws Exception {
        try (FileInputStream fis = new FileInputStream(f);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toString(StandardCharsets.UTF_8.name());
        }
    }
}
