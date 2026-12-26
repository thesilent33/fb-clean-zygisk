package id.fbclean.config;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Atomic internal config store + permissionless Android 13+ MediaStore backup to Documents/FBClean/config.json.
 * Startup auto-restore and fallback root sync are handled by the one-shot Zygisk Companion in preAppSpecialize.
 */
public final class ConfigStore {
    private static final String TAG = "FBClean";
    private static final String INTERNAL_FILE = "fbclean_config.json";
    private static final String PUBLIC_REL_DIR = Environment.DIRECTORY_DOCUMENTS + "/FBClean/";
    private static final String PUBLIC_FILE_NAME = "config.json";

    private final Context appContext;
    private volatile ModConfig currentConfig;

    public ConfigStore(Context appContext, String restoredFromCompanionJson) {
        this.appContext = appContext.getApplicationContext();
        this.currentConfig = loadInitial(restoredFromCompanionJson);
    }

    public ModConfig getConfig() {
        return currentConfig;
    }

    public synchronized void save(ModConfig config) {
        if (config == null) return;
        ModConfig copy = config.copy();
        String json = ConfigCodec.toJson(copy);
        writeInternalAtomic(json);
        this.currentConfig = copy;
        if (copy.autoBackup) {
            exportToMediaStore(json);
        }
    }

    public synchronized String exportNow() {
        String json = ConfigCodec.toJson(currentConfig);
        writeInternalAtomic(json);
        boolean ok = exportToMediaStore(json);
        Log.i(TAG, "Exported config.json via MediaStore: " + (ok ? "OK" : "fallback-companion-next-start"));
        return json;
    }

    public synchronized ModConfig importJson(String rawJson) {
        ModConfig parsed = ConfigCodec.fromJson(rawJson);
        save(parsed);
        return parsed;
    }

    public synchronized ModConfig resetDefaults() {
        ModConfig def = ModConfig.defaults();
        save(def);
        return def;
    }

    private ModConfig loadInitial(String restoredJson) {
        File internal = new File(appContext.getFilesDir(), INTERNAL_FILE);
        if (internal.isFile() && internal.length() > 2) {
            try {
                String json = readFileUtf8(internal);
                ModConfig loaded = ConfigCodec.fromJson(json);
                Log.i(TAG, "Loaded internal config (" + loaded.countEnabledAdToggles() + "/13 toggles enabled)");
                return loaded;
            } catch (Throwable t) {
                Log.w(TAG, "Internal config unreadable, attempting restore", t);
            }
        }

        if (restoredJson != null && !restoredJson.trim().isEmpty()) {
            try {
                ModConfig restored = ConfigCodec.fromJson(restoredJson);
                writeInternalAtomic(ConfigCodec.toJson(restored));
                Log.i(TAG, "Auto-restored config from Companion backup (" + restored.countEnabledAdToggles() + "/13 toggles)");
                return restored;
            } catch (Throwable t) {
                Log.w(TAG, "Companion backup JSON invalid, falling back to defaults", t);
            }
        }

        ModConfig def = ModConfig.defaults();
        writeInternalAtomic(ConfigCodec.toJson(def));
        Log.i(TAG, "Initialized default config (Basic Block preset)");
        return def;
    }

    private void writeInternalAtomic(String json) {
        File dir = appContext.getFilesDir();
        File target = new File(dir, INTERNAL_FILE);
        File tmp = new File(dir, INTERNAL_FILE + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(json.getBytes(StandardCharsets.UTF_8));
            fos.getFD().sync();
        } catch (Throwable t) {
            Log.e(TAG, "Failed writing temp internal config", t);
            return;
        }
        if (!tmp.renameTo(target)) {
            try (FileOutputStream fos = new FileOutputStream(target)) {
                fos.write(json.getBytes(StandardCharsets.UTF_8));
            } catch (Throwable t) {
                Log.e(TAG, "Fallback write internal config failed", t);
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private boolean exportToMediaStore(String json) {
        try {
            ContentResolver cr = appContext.getContentResolver();
            Uri collection = MediaStore.Files.getContentUri("external");
            Uri existingUri = findExistingMediaStoreEntry(cr, collection);

            Uri targetUri = existingUri;
            if (targetUri == null) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, PUBLIC_FILE_NAME);
                values.put(MediaStore.MediaColumns.MIME_TYPE, "application/json");
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, PUBLIC_REL_DIR);
                targetUri = cr.insert(collection, values);
            }
            if (targetUri == null) {
                return false;
            }
            try (OutputStream os = cr.openOutputStream(targetUri, "wt")) {
                if (os == null) return false;
                os.write(json.getBytes(StandardCharsets.UTF_8));
                os.flush();
                return true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "MediaStore backup skipped (Companion will sync on next launch): " + t.getMessage());
            return false;
        }
    }

    private Uri findExistingMediaStoreEntry(ContentResolver cr, Uri collection) {
        String selection = MediaStore.MediaColumns.RELATIVE_PATH + "=? AND "
                + MediaStore.MediaColumns.DISPLAY_NAME + "=?";
        String[] args = new String[]{PUBLIC_REL_DIR, PUBLIC_FILE_NAME};
        try (Cursor c = cr.query(collection, new String[]{MediaStore.MediaColumns._ID}, selection, args, null)) {
            if (c != null && c.moveToFirst()) {
                long id = c.getLong(0);
                return Uri.withAppendedPath(collection, String.valueOf(id));
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String readFileUtf8(File f) throws Exception {
        try (FileInputStream fis = new FileInputStream(f);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toString(StandardCharsets.UTF_8.name());
        }
    }
}
