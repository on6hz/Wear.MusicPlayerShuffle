package com.on6hz.wearshuffleplayer;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Translucent, zero-UI entry activity.
 * - Normal launch (not charging, or already playing, or launched from Media Controls):
 *   immediately triggers a fresh shuffle play in PlaybackService and finishes.
 * - While charging (and not currently playing):
 *   1st tap scans /Music in background; 2nd tap within ~1s starts shuffle play.
 */
public final class MainActivity extends Activity {
    public static final String EXTRA_FROM_SESSION = "extra_from_session";

    private static final int REQ_PERMISSIONS = 101;
    private static final long CHARGING_DOUBLE_TAP_WINDOW_MS = 1200L;
    private static final String PREFS_UI = "ui_prefs";
    private static final String KEY_NOTIF_ASKED = "notif_asked";

    private static final ExecutorService SCAN_EXECUTOR = Executors.newSingleThreadExecutor();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private boolean handledCurrentIntent = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        overrideNoTransition();
        handledCurrentIntent = false;
        processLaunch();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        overrideNoTransition();
        handledCurrentIntent = false;
        processLaunch();
    }

    private void processLaunch() {
        if (handledCurrentIntent) {
            return;
        }
        List<String> missing = collectMissingPermissions();
        if (!missing.isEmpty()) {
            requestPermissions(missing.toArray(new String[0]), REQ_PERMISSIONS);
            return;
        }
        executeLaunchAction();
    }

    private List<String> collectMissingPermissions() {
        List<String> missing = new ArrayList<>();
        if (!hasAudioReadPermission()) {
            if (Build.VERSION.SDK_INT >= 33) {
                missing.add(Manifest.permission.READ_MEDIA_AUDIO);
            } else {
                missing.add(Manifest.permission.READ_EXTERNAL_STORAGE);
            }
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            SharedPreferences prefs = getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE);
            if (!prefs.getBoolean(KEY_NOTIF_ASKED, false)) {
                prefs.edit().putBoolean(KEY_NOTIF_ASKED, true).apply();
                missing.add(Manifest.permission.POST_NOTIFICATIONS);
            }
        }
        return missing;
    }

    private boolean hasAudioReadPermission() {
        if (Environment.isExternalStorageManager()) {
            return true;
        }
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission(Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED;
        }
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERMISSIONS) {
            return;
        }
        if (!hasAudioReadPermission()) {
            Toast.makeText(
                    getApplicationContext(),
                    "Audio permission required for /Music",
                    Toast.LENGTH_SHORT).show();
            finishNoTransition();
            return;
        }
        executeLaunchAction();
    }

    private void executeLaunchAction() {
        handledCurrentIntent = true;
        Context appContext = getApplicationContext();
        TrackLibrary.ensureChargingScanScheduled(appContext);

        Intent intent = getIntent();
        boolean fromSession = intent != null && intent.getBooleanExtra(EXTRA_FROM_SESSION, false);

        if (!fromSession && isDeviceCharging(appContext) && !PlaybackService.isPlayingNow()) {
            long now = SystemClock.elapsedRealtime();
            long prev = TrackLibrary.getAndSetChargingTapTime(
                    appContext, now, CHARGING_DOUBLE_TAP_WINDOW_MS);
            boolean isSecondTap = prev > 0L && now >= prev && (now - prev) <= CHARGING_DOUBLE_TAP_WINDOW_MS;
            if (!isSecondTap) {
                SCAN_EXECUTOR.execute(() -> {
                    List<String> tracks = TrackLibrary.scanAndSave(appContext, null);
                    int count = tracks.size();
                    MAIN_HANDLER.post(() -> Toast.makeText(
                            appContext,
                            "Scanned " + count + " tracks; tap again to play",
                            Toast.LENGTH_SHORT).show());
                });
                finishNoTransition();
                return;
            }
        } else {
            TrackLibrary.clearChargingTapTime(appContext);
        }

        Intent serviceIntent = new Intent(appContext, PlaybackService.class);
        serviceIntent.setAction(PlaybackService.ACTION_SHUFFLE_PLAY);
        appContext.startForegroundService(serviceIntent);
        finishNoTransition();
    }

    private static boolean isDeviceCharging(Context context) {
        BatteryManager bm = context.getSystemService(BatteryManager.class);
        if (bm != null && bm.isCharging()) {
            return true;
        }
        Intent batteryStatus = context.registerReceiver(
                null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (batteryStatus == null) {
            return false;
        }
        int plugged = batteryStatus.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        if (plugged != 0) {
            return true;
        }
        int status = batteryStatus.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        return status == BatteryManager.BATTERY_STATUS_CHARGING;
    }

    @SuppressWarnings("deprecation")
    private void overrideNoTransition() {
        overridePendingTransition(0, 0);
    }

    private void finishNoTransition() {
        finish();
        overrideNoTransition();
    }
}
