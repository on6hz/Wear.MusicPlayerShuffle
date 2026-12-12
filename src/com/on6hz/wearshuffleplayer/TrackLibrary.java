package com.on6hz.wearshuffleplayer;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Fast filesystem scanner, filename metadata parser ("Artist - Title"),
 * and lightweight persistence for track cache and playback resumption state.
 */
public final class TrackLibrary {
    public static final int SCAN_JOB_ID = 1001;
    private static final long SCAN_INTERVAL_MS = 15L * 60L * 1000L;

    private static final String PREFS_NAME = "player_prefs";
    private static final String KEY_LAST_PATH = "last_path";
    private static final String KEY_LAST_POS_MS = "last_pos_ms";
    private static final String KEY_LAST_CHARGING_TAP_MS = "last_charging_tap_ms";

    private static final String CACHE_FILE = "tracks.txt";
    private static final String RATING_FILE_NAME = "RATING.txt";
    private static final Object CACHE_LOCK = new Object();
    private static final Object RATING_LOCK = new Object();

    private static final Set<String> SUPPORTED_EXTENSIONS = createSupportedExtensions();

    private TrackLibrary() {
    }

    public static final class TrackMeta {
        public final String path;
        public final String title;
        public final String artist;

        public TrackMeta(String path, String title, String artist) {
            this.path = path;
            this.title = title;
            this.artist = artist;
        }
    }

    private static Set<String> createSupportedExtensions() {
        Set<String> exts = new HashSet<>();
        exts.add("mp3");
        exts.add("m4a");
        exts.add("aac");
        exts.add("flac");
        exts.add("ogg");
        exts.add("opus");
        exts.add("wav");
        exts.add("3gp");
        exts.add("amr");
        exts.add("mka");
        return Collections.unmodifiableSet(exts);
    }

    public static TrackMeta parseMetadata(String path) {
        if (path == null || path.isEmpty()) {
            return new TrackMeta("", "Shuffle", "");
        }
        int slashIdx = path.lastIndexOf('/');
        String fileName = slashIdx >= 0 ? path.substring(slashIdx + 1) : path;
        int dotIdx = fileName.lastIndexOf('.');
        String baseName = dotIdx > 0 ? fileName.substring(0, dotIdx) : fileName;

        int sepIdx = baseName.indexOf(" - ");
        if (sepIdx > 0) {
            String artist = baseName.substring(0, sepIdx).trim();
            String title = baseName.substring(sepIdx + 3).trim();
            if (!title.isEmpty()) {
                return new TrackMeta(path, title, artist);
            }
        }
        return new TrackMeta(path, baseName.trim().isEmpty() ? fileName : baseName.trim(), "");
    }

    public static File resolveMusicDir() {
        File musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC);
        if (musicDir != null && musicDir.isDirectory()) {
            return musicDir;
        }
        File fallback = new File("/storage/emulated/0/Music");
        if (fallback.isDirectory()) {
            return fallback;
        }
        return new File("/sdcard/Music");
    }

    /**
     * Scans /Music recursively without opening any audio file or parsing ID3 tags.
     * Supports optional cancellation for charging-only background jobs.
     */
    public static List<String> scanAndSave(Context context, AtomicBoolean cancelled) {
        List<String> collected = new ArrayList<>();
        File root = resolveMusicDir();
        if (root.isDirectory()) {
            Set<String> visitedDirs = new HashSet<>();
            collectRecursive(root, visitedDirs, collected, cancelled);
        }
        if (cancelled != null && cancelled.get()) {
            return loadCachedTracks(context);
        }
        Collections.sort(collected);
        saveCachedTracks(context, collected);
        return collected;
    }

    private static void collectRecursive(
            File dir,
            Set<String> visitedDirs,
            List<String> out,
            AtomicBoolean cancelled) {
        if (cancelled != null && cancelled.get()) {
            return;
        }
        String canonical;
        try {
            canonical = dir.getCanonicalPath();
        } catch (IOException e) {
            canonical = dir.getAbsolutePath();
        }
        if (!visitedDirs.add(canonical)) {
            return;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (cancelled != null && cancelled.get()) {
                return;
            }
            String name = child.getName();
            if (name.startsWith(".")) {
                continue;
            }
            if (child.isDirectory()) {
                collectRecursive(child, visitedDirs, out, cancelled);
            } else if (child.isFile() && isSupportedAudioFile(name)) {
                out.add(child.getAbsolutePath());
            }
        }
    }

    public static boolean isSupportedAudioFile(String name) {
        if (name == null) {
            return false;
        }
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot >= name.length() - 1) {
            return false;
        }
        String ext = name.substring(dot + 1).toLowerCase(Locale.ROOT);
        return SUPPORTED_EXTENSIONS.contains(ext);
    }

    public static String toMusicRelativeKey(String path) {
        if (path == null || path.isEmpty()) {
            return "";
        }
        String rootPath = resolveMusicDir().getAbsolutePath();
        if (!rootPath.endsWith("/")) {
            rootPath = rootPath + "/";
        }
        if (path.startsWith(rootPath)) {
            return path.substring(rootPath.length());
        }
        String marker = "/Music/";
        int idx = path.indexOf(marker);
        if (idx >= 0) {
            return path.substring(idx + marker.length());
        }
        return path;
    }

    public static Set<String> loadLikedTracks() {
        synchronized (RATING_LOCK) {
            Set<String> liked = new HashSet<>();
            File file = new File(resolveMusicDir(), RATING_FILE_NAME);
            if (!file.isFile()) {
                return liked;
            }
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (!trimmed.isEmpty()) {
                        liked.add(trimmed);
                    }
                }
            } catch (IOException | SecurityException ignored) {
            }
            return liked;
        }
    }

    public static boolean saveLikedTracks(Set<String> likedKeys) {
        synchronized (RATING_LOCK) {
            File musicDir = resolveMusicDir();
            if (!musicDir.isDirectory()) {
                return false;
            }
            List<String> sorted = new ArrayList<>(likedKeys);
            Collections.sort(sorted);
            File target = new File(musicDir, RATING_FILE_NAME);
            File temp = new File(musicDir, "." + RATING_FILE_NAME + ".tmp");
            try (BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(new FileOutputStream(temp), StandardCharsets.UTF_8))) {
                for (String key : sorted) {
                    writer.write(key);
                    writer.newLine();
                }
                writer.flush();
            } catch (IOException | SecurityException e) {
                temp.delete();
                return false;
            }
            if (!temp.renameTo(target)) {
                target.delete();
                if (!temp.renameTo(target)) {
                    temp.delete();
                    return false;
                }
            }
            return true;
        }
    }

    public static List<String> loadCachedTracks(Context context) {
        synchronized (CACHE_LOCK) {
            File file = new File(context.getFilesDir(), CACHE_FILE);
            if (!file.isFile()) {
                return new ArrayList<>();
            }
            List<String> tracks = new ArrayList<>();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!line.isEmpty()) {
                        tracks.add(line);
                    }
                }
            } catch (IOException ignored) {
            }
            return tracks;
        }
    }

    public static void saveCachedTracks(Context context, List<String> tracks) {
        synchronized (CACHE_LOCK) {
            File dir = context.getFilesDir();
            File target = new File(dir, CACHE_FILE);
            File temp = new File(dir, CACHE_FILE + ".tmp");
            try (BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(new FileOutputStream(temp), StandardCharsets.UTF_8))) {
                for (String path : tracks) {
                    writer.write(path);
                    writer.newLine();
                }
                writer.flush();
            } catch (IOException e) {
                // Best effort; remove stale partial file if write failed
                temp.delete();
                return;
            }
            if (!temp.renameTo(target)) {
                target.delete();
                temp.renameTo(target);
            }
        }
    }

    public static void saveLastPlayback(Context context, String path, long positionMs) {
        if (path == null || path.isEmpty()) {
            return;
        }
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit()
                .putString(KEY_LAST_PATH, path)
                .putLong(KEY_LAST_POS_MS, Math.max(0L, positionMs))
                .apply();
    }

    public static String getLastPath(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        return prefs.getString(KEY_LAST_PATH, "");
    }

    public static long getLastPositionMs(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        return Math.max(0L, prefs.getLong(KEY_LAST_POS_MS, 0L));
    }

    public static long getAndSetChargingTapTime(Context context, long nowElapsedMs, long doubleTapWindowMs) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        long prev = prefs.getLong(KEY_LAST_CHARGING_TAP_MS, 0L);
        boolean isSecondTap = prev > 0L && nowElapsedMs >= prev && (nowElapsedMs - prev) <= doubleTapWindowMs;
        prefs.edit()
                .putLong(KEY_LAST_CHARGING_TAP_MS, isSecondTap ? 0L : nowElapsedMs)
                .apply();
        return prev;
    }

    public static void clearChargingTapTime(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit().putLong(KEY_LAST_CHARGING_TAP_MS, 0L).apply();
    }

    public static void ensureChargingScanScheduled(Context context) {
        JobScheduler scheduler = context.getSystemService(JobScheduler.class);
        if (scheduler == null) {
            return;
        }
        if (scheduler.getPendingJob(SCAN_JOB_ID) != null) {
            return;
        }
        JobInfo job = new JobInfo.Builder(
                SCAN_JOB_ID,
                new ComponentName(context, MusicScanJobService.class))
                .setRequiresCharging(true)
                .setPeriodic(SCAN_INTERVAL_MS)
                .setPersisted(true)
                .build();
        scheduler.schedule(job);
    }
}
