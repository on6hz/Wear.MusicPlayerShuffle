package com.on6hz.wearshuffleplayer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaDescription;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.Rating;
import android.media.browse.MediaBrowser;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.service.media.MediaBrowserService;
import android.view.KeyEvent;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Headless local audio shuffle service designed for zero-lag Wear OS Media Controls
 * compatibility and reliable process/reboot resurrection via MediaButtonReceiver
 * and MediaBrowserService EXTRA_RECENT.
 */
public final class PlaybackService extends MediaBrowserService {
    public static final String ACTION_SHUFFLE_PLAY = "com.on6hz.wearshuffleplayer.action.SHUFFLE_PLAY";
    public static final String ACTION_MEDIA_KEY = "com.on6hz.wearshuffleplayer.action.MEDIA_KEY";
    public static final String ACTION_NOTIF_PREV = "com.on6hz.wearshuffleplayer.action.NOTIF_PREV";
    public static final String ACTION_NOTIF_PLAY_PAUSE = "com.on6hz.wearshuffleplayer.action.NOTIF_PLAY_PAUSE";
    public static final String ACTION_NOTIF_NEXT = "com.on6hz.wearshuffleplayer.action.NOTIF_NEXT";
    public static final String ACTION_ENSURE_FOREGROUND = "com.on6hz.wearshuffleplayer.action.ENSURE_FOREGROUND";
    public static final String ACTION_CUSTOM_SHUFFLE = "com.on6hz.wearshuffleplayer.action.CUSTOM_SHUFFLE";
    public static final String EXTRA_KEY_CODE = "extra_key_code";

    private static final String CHANNEL_ID = "playback_channel";
    private static final int NOTIFICATION_ID = 1;
    private static final String ROOT_BROWSE = "root_browse";
    private static final String ROOT_RECENT = "root_recent";
    private static final String MEDIA_ID_SHUFFLE_ALL = "action:shuffle_all";
    private static final String MEDIA_ID_DIR_PREFIX = "dir:";

    private static final long IDLE_STOP_DELAY_MS = 4L * 60L * 1000L;
    private static final long PREV_RESTART_THRESHOLD_MS = 3000L;
    private static final long SEEK_STEP_MS = 10000L;
    private static final int MAX_HISTORY_SIZE = 100;
    private static final int UPCOMING_QUEUE_LIMIT = 15;
    private static final int MAX_CONSECUTIVE_ERRORS = 5;

    private static final long SUPPORTED_PLAYBACK_ACTIONS =
            PlaybackState.ACTION_PLAY
                    | PlaybackState.ACTION_PAUSE
                    | PlaybackState.ACTION_PLAY_PAUSE
                    | PlaybackState.ACTION_SKIP_TO_NEXT
                    | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                    | PlaybackState.ACTION_SKIP_TO_QUEUE_ITEM
                    | PlaybackState.ACTION_FAST_FORWARD
                    | PlaybackState.ACTION_REWIND
                    | PlaybackState.ACTION_SEEK_TO
                    | PlaybackState.ACTION_SET_PLAYBACK_SPEED
                    | PlaybackState.ACTION_SET_RATING
                    | PlaybackState.ACTION_STOP;

    private static final class QueueEntry {
        final long queueId;
        final String path;

        QueueEntry(long queueId, String path) {
            this.queueId = queueId;
            this.path = path;
        }
    }

    private static volatile boolean serviceAlive = false;
    private static volatile boolean playingNow = false;

    public static boolean isServiceAlive() {
        return serviceAlive;
    }

    public static boolean isPlayingNow() {
        return playingNow;
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final Random random = new Random();

    private final List<String> allTracks = new ArrayList<>();
    private final List<String> shufflePool = new ArrayList<>();
    private final List<QueueEntry> history = new ArrayList<>();
    private final List<QueueEntry> upcomingQueue = new ArrayList<>();
    private final Set<String> likedKeys = new HashSet<>();
    private boolean likedLoaded = false;
    private int historyIndex = -1;
    private long nextQueueId = 1L;
    private long currentQueueId = MediaSession.QueueItem.UNKNOWN_ID;

    private MediaSession mediaSession;
    private MediaPlayer mediaPlayer;
    private AudioManager audioManager;
    private AudioAttributes audioAttributes;
    private AudioFocusRequest audioFocusRequest;
    private NotificationManager notificationManager;

    private PendingIntent sessionActivityIntent;
    private PendingIntent prevPendingIntent;
    private PendingIntent playPausePendingIntent;
    private PendingIntent nextPendingIntent;

    private boolean isForeground = false;
    private boolean hasAudioFocus = false;
    private boolean resumeOnFocusGain = false;
    private boolean playerPrepared = false;
    private boolean isPreparing = false;
    private boolean noisyReceiverRegistered = false;
    private boolean libraryLoaded = false;

    private String currentPath = "";
    private TrackLibrary.TrackMeta currentMeta = new TrackLibrary.TrackMeta("", "Shuffle", "");
    private long currentDurationMs = 0L;
    private long pendingSeekMs = 0L;
    private float currentPlaybackSpeed = 1.0f;
    private int consecutiveErrors = 0;

    private final Runnable idleStopRunnable = new Runnable() {
        @Override
        public void run() {
            if (!playingNow && !isPreparing) {
                persistCurrentPosition();
                stopPlaybackAndExit();
            }
        }
    };

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                mainHandler.post(() -> pausePlayback(false));
            }
        }
    };

    private final AudioManager.OnAudioFocusChangeListener focusChangeListener = focusChange -> {
        switch (focusChange) {
            case AudioManager.AUDIOFOCUS_GAIN:
                hasAudioFocus = true;
                if (mediaPlayer != null) {
                    mediaPlayer.setVolume(1.0f, 1.0f);
                }
                if (resumeOnFocusGain) {
                    resumeOnFocusGain = false;
                    resumeOrStartPlayback();
                }
                break;
            case AudioManager.AUDIOFOCUS_LOSS:
                hasAudioFocus = false;
                resumeOnFocusGain = false;
                pausePlayback(true);
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                hasAudioFocus = false;
                resumeOnFocusGain = playingNow || isPreparing;
                pausePlayback(false);
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                if (mediaPlayer != null && playingNow) {
                    mediaPlayer.setVolume(0.25f, 0.25f);
                }
                break;
            default:
                break;
        }
    };

    private final MediaSession.Callback sessionCallback = new MediaSession.Callback() {
        @Override
        public void onPlay() {
            cancelIdleStop();
            promoteBoundServiceToStarted();
            resumeOrStartPlayback();
        }

        @Override
        public void onPause() {
            pausePlayback(false);
        }

        @Override
        public void onStop() {
            persistCurrentPosition();
            stopPlaybackAndExit();
        }

        @Override
        public void onSkipToNext() {
            cancelIdleStop();
            promoteBoundServiceToStarted();
            skipToNextInternal(true);
        }

        @Override
        public void onSkipToPrevious() {
            cancelIdleStop();
            promoteBoundServiceToStarted();
            skipToPreviousInternal();
        }

        @Override
        public void onSeekTo(long pos) {
            seekToInternal(pos);
        }

        @Override
        public void onFastForward() {
            seekByDelta(SEEK_STEP_MS);
        }

        @Override
        public void onRewind() {
            seekByDelta(-SEEK_STEP_MS);
        }

        @Override
        public void onSetPlaybackSpeed(float speed) {
            setPlaybackSpeedInternal(speed);
        }

        @Override
        public void onSkipToQueueItem(long id) {
            cancelIdleStop();
            promoteBoundServiceToStarted();
            skipToQueueItemInternal(id);
        }

        @Override
        public void onPlayFromMediaId(String mediaId, Bundle extras) {
            if (mediaId == null || mediaId.isEmpty()) {
                return;
            }
            cancelIdleStop();
            promoteBoundServiceToStarted();
            consecutiveErrors = 0;
            if (MEDIA_ID_SHUFFLE_ALL.equals(mediaId)) {
                handleShufflePlayAction();
                return;
            }
            if (!new File(mediaId).isFile()) {
                return;
            }
            ensureLibraryLoadedSyncIfNeeded();
            appendToHistoryAndPlay(new QueueEntry(nextQueueId++, mediaId), 0L);
        }

        @Override
        public void onSetRating(Rating rating) {
            if (rating == null || currentPath.isEmpty()) {
                return;
            }
            boolean liked = rating.isRated() && rating.hasHeart();
            setTrackLiked(currentPath, liked);
        }

        @Override
        public void onCustomAction(String action, Bundle extras) {
            if (ACTION_CUSTOM_SHUFFLE.equals(action)) {
                cancelIdleStop();
                promoteBoundServiceToStarted();
                handleShufflePlayAction();
            }
        }

        @Override
        public boolean onMediaButtonEvent(Intent mediaButtonIntent) {
            if (mediaButtonIntent != null) {
                KeyEvent event = mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent.class);
                if (event != null && event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                    int keyCode = event.getKeyCode();
                    if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || keyCode == KeyEvent.KEYCODE_HEADSETHOOK) {
                        if (playingNow || isPreparing) {
                            onPause();
                        } else {
                            onPlay();
                        }
                        return true;
                    }
                }
            }
            return super.onMediaButtonEvent(mediaButtonIntent);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        serviceAlive = true;
        playingNow = false;

        notificationManager = getSystemService(NotificationManager.class);
        audioManager = getSystemService(AudioManager.class);
        ensureNotificationChannel();

        audioAttributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();

        audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(audioAttributes)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(focusChangeListener, mainHandler)
                .build();

        sessionActivityIntent = buildMediaControlsIntent();

        prevPendingIntent = buildServiceActionIntent(11, ACTION_NOTIF_PREV);
        playPausePendingIntent = buildServiceActionIntent(12, ACTION_NOTIF_PLAY_PAUSE);
        nextPendingIntent = buildServiceActionIntent(13, ACTION_NOTIF_NEXT);

        mediaSession = new MediaSession(this, "WearShufflePlayer");
        mediaSession.setFlags(
                MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        mediaSession.setPlaybackToLocal(audioAttributes);
        mediaSession.setRatingType(Rating.RATING_HEART);
        // Leave mediaSession.setSessionActivity(null) like YouTube Music so Wear OS Media Controls
        // owns the watch-face bottom ongoing music icon and never re-launches MainActivity.
        mediaSession.setMediaButtonBroadcastReceiver(new ComponentName(this, MediaButtonReceiver.class));
        mediaSession.setCallback(sessionCallback, mainHandler);
        setSessionToken(mediaSession.getSessionToken());

        ensureLikedLoaded();

        initMediaPlayer();

        String lastPath = TrackLibrary.getLastPath(this);
        if (!lastPath.isEmpty()) {
            currentPath = lastPath;
            currentMeta = TrackLibrary.parseMetadata(lastPath);
        }
    }

    private PendingIntent buildMediaControlsIntent() {
        Intent umoIntent = new Intent("com.google.android.wearable.action.MEDIA_CONTROLS")
                .setPackage("com.google.android.wearable.media.sessions")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (umoIntent.resolveActivity(getPackageManager()) != null) {
            return PendingIntent.getActivity(
                    this,
                    10,
                    umoIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        }
        return null;
    }

    private PendingIntent buildServiceActionIntent(int requestCode, String action) {
        Intent intent = new Intent(this, PlaybackService.class);
        intent.setAction(action);
        return PendingIntent.getService(
                this,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void initMediaPlayer() {
        mediaPlayer = new MediaPlayer();
        mediaPlayer.setAudioAttributes(audioAttributes);
        mediaPlayer.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
        mediaPlayer.setOnPreparedListener(mp -> {
            if (!serviceAlive || !isPreparing) {
                return;
            }
            isPreparing = false;
            playerPrepared = true;
            consecutiveErrors = 0;

            currentDurationMs = Math.max(0L, mp.getDuration());
            long actualPos;
            if (pendingSeekMs > 0L && (currentDurationMs <= 0L || pendingSeekMs < currentDurationMs - 1000L)) {
                mp.seekTo((int) pendingSeekMs);
                actualPos = pendingSeekMs;
            } else {
                actualPos = Math.max(0L, mp.getCurrentPosition());
            }
            pendingSeekMs = 0L;

            applyPlaybackSpeedIfPlaying(mp);
            mp.start();
            playingNow = true;
            cancelIdleStop();
            registerNoisyReceiver();

            mediaSession.setActive(true);
            updateSessionMetadata(currentMeta, currentDurationMs);
            publishSessionQueue();
            updatePlaybackState(PlaybackState.STATE_PLAYING, actualPos, currentPlaybackSpeed);
            promoteOrUpdateForeground();
        });
        mediaPlayer.setOnCompletionListener(mp -> {
            if (!serviceAlive) {
                return;
            }
            skipToNextInternal(false);
        });
        mediaPlayer.setOnErrorListener((mp, what, extra) -> {
            isPreparing = false;
            playerPrepared = false;
            playingNow = false;
            consecutiveErrors++;
            if (consecutiveErrors < MAX_CONSECUTIVE_ERRORS && !allTracks.isEmpty()) {
                removeBrokenTrack(currentPath);
                skipToNextInternal(false);
            } else {
                updatePlaybackState(PlaybackState.STATE_PAUSED, 0L, 0.0f);
                promoteOrUpdateForeground();
                scheduleIdleStop();
            }
            return true;
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;

        // Satisfy Android 12+ foreground service start requirement synchronously whenever started.
        if (!isForeground) {
            promoteOrUpdateForeground();
        }

        if (action == null || ACTION_ENSURE_FOREGROUND.equals(action)) {
            return START_NOT_STICKY;
        }

        cancelIdleStop();

        switch (action) {
            case ACTION_SHUFFLE_PLAY:
                handleShufflePlayAction();
                break;
            case ACTION_MEDIA_KEY: {
                int keyCode = intent.getIntExtra(EXTRA_KEY_CODE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
                handleMediaKeyAction(keyCode);
                break;
            }
            case ACTION_NOTIF_PLAY_PAUSE:
                if (playingNow || isPreparing) {
                    pausePlayback(false);
                } else {
                    resumeOrStartPlayback();
                }
                break;
            case ACTION_NOTIF_NEXT:
                skipToNextInternal(true);
                break;
            case ACTION_NOTIF_PREV:
                skipToPreviousInternal();
                break;
            default:
                break;
        }

        return START_NOT_STICKY;
    }

    private void handleShufflePlayAction() {
        ensureLibraryLoadedSyncIfNeeded();
        if (allTracks.isEmpty()) {
            // Very first run or empty cache: scan synchronously on worker and start playing.
            ioExecutor.execute(() -> {
                List<String> scanned = TrackLibrary.scanAndSave(getApplicationContext(), null);
                mainHandler.post(() -> {
                    if (!serviceAlive) {
                        return;
                    }
                    applyLibraryList(scanned);
                    if (allTracks.isEmpty()) {
                        stopPlaybackAndExit();
                    } else {
                        startFreshShuffleTrack();
                    }
                });
            });
            return;
        }

        startFreshShuffleTrack();

        // Keep track cache fresh in background (~10-40ms) without blocking playback start.
        ioExecutor.execute(() -> {
            List<String> scanned = TrackLibrary.scanAndSave(getApplicationContext(), null);
            mainHandler.post(() -> {
                if (serviceAlive) {
                    applyLibraryList(scanned);
                }
            });
        });
    }

    private void handleMediaKeyAction(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK:
                if (playingNow || isPreparing) {
                    pausePlayback(false);
                } else {
                    resumeOrStartPlayback();
                }
                break;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                resumeOrStartPlayback();
                break;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_STOP:
                if (playingNow || isPreparing) {
                    pausePlayback(false);
                } else {
                    stopPlaybackAndExit();
                }
                break;
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                skipToNextInternal(true);
                break;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                skipToPreviousInternal();
                break;
            default:
                break;
        }
    }

    private void ensureLibraryLoadedSyncIfNeeded() {
        if (libraryLoaded) {
            return;
        }
        libraryLoaded = true;
        List<String> cached = TrackLibrary.loadCachedTracks(this);
        applyLibraryList(cached);
    }

    private void applyLibraryList(List<String> freshTracks) {
        Set<String> freshSet = new HashSet<>(freshTracks);
        Set<String> oldSet = new HashSet<>(allTracks);

        allTracks.clear();
        allTracks.addAll(freshTracks);

        if (shufflePool.isEmpty()) {
            refillShufflePool(currentPath);
            return;
        }

        shufflePool.removeIf(path -> !freshSet.contains(path));
        upcomingQueue.removeIf(entry -> !freshSet.contains(entry.path));
        for (String path : freshTracks) {
            if (!oldSet.contains(path) && !path.equals(currentPath)) {
                int insertAt = shufflePool.isEmpty() ? 0 : random.nextInt(shufflePool.size() + 1);
                shufflePool.add(insertAt, path);
            }
        }
        if (serviceAlive && (playingNow || isPreparing)) {
            publishSessionQueue();
        }
    }

    private void refillShufflePool(String avoidFirstPath) {
        shufflePool.clear();
        shufflePool.addAll(allTracks);
        Collections.shuffle(shufflePool, random);
        if (shufflePool.size() > 1 && avoidFirstPath != null && avoidFirstPath.equals(shufflePool.get(0))) {
            int swapIdx = 1 + random.nextInt(shufflePool.size() - 1);
            Collections.swap(shufflePool, 0, swapIdx);
        }
    }

    private String popNextShuffledPath(String avoidPath) {
        if (allTracks.isEmpty()) {
            return null;
        }
        while (true) {
            if (shufflePool.isEmpty()) {
                refillShufflePool(avoidPath);
            }
            if (shufflePool.isEmpty()) {
                return null;
            }
            String next = shufflePool.remove(0);
            if (new File(next).isFile()) {
                return next;
            }
            allTracks.remove(next);
            if (allTracks.isEmpty()) {
                return null;
            }
        }
    }

    private void ensureUpcomingQueueFilled() {
        int targetSize = allTracks.size() <= 1
                ? 0
                : Math.min(UPCOMING_QUEUE_LIMIT, allTracks.size() - 1);
        while (upcomingQueue.size() < targetSize && !allTracks.isEmpty()) {
            String tailPath = upcomingQueue.isEmpty()
                    ? currentPath
                    : upcomingQueue.get(upcomingQueue.size() - 1).path;
            String next = popNextShuffledPath(tailPath);
            if (next == null) {
                break;
            }
            upcomingQueue.add(new QueueEntry(nextQueueId++, next));
        }
    }

    private void appendToHistoryAndPlay(QueueEntry entry, long startPosMs) {
        if (historyIndex >= 0 && historyIndex + 1 < history.size()) {
            history.subList(historyIndex + 1, history.size()).clear();
        }
        history.add(entry);
        if (history.size() > MAX_HISTORY_SIZE) {
            history.remove(0);
        }
        historyIndex = history.size() - 1;
        currentQueueId = entry.queueId;
        playPath(entry.path, startPosMs);
    }

    private void startFreshShuffleTrack() {
        upcomingQueue.clear();
        refillShufflePool(currentPath);
        ensureUpcomingQueueFilled();
        QueueEntry nextEntry = popNextUpcomingEntry();
        if (nextEntry != null) {
            appendToHistoryAndPlay(nextEntry, 0L);
        } else {
            stopPlaybackAndExit();
        }
    }

    private QueueEntry popNextUpcomingEntry() {
        ensureUpcomingQueueFilled();
        while (!upcomingQueue.isEmpty()) {
            QueueEntry entry = upcomingQueue.remove(0);
            if (new File(entry.path).isFile()) {
                ensureUpcomingQueueFilled();
                return entry;
            }
            allTracks.remove(entry.path);
        }
        String fallback = popNextShuffledPath(currentPath);
        return fallback != null ? new QueueEntry(nextQueueId++, fallback) : null;
    }

    private void resumeOrStartPlayback() {
        cancelIdleStop();
        if (playerPrepared && !playingNow && !isPreparing && mediaPlayer != null) {
            if (!requestAudioFocus()) {
                scheduleIdleStop();
                return;
            }
            mediaPlayer.setVolume(1.0f, 1.0f);
            applyPlaybackSpeedIfPlaying(mediaPlayer);
            mediaPlayer.start();
            playingNow = true;
            registerNoisyReceiver();
            mediaSession.setActive(true);
            publishSessionQueue();
            updatePlaybackState(PlaybackState.STATE_PLAYING, getCurrentPositionSafe(), currentPlaybackSpeed);
            promoteOrUpdateForeground();
            return;
        }

        if (playingNow || isPreparing) {
            return;
        }

        ensureLibraryLoadedSyncIfNeeded();
        String lastPath = TrackLibrary.getLastPath(this);
        if (!lastPath.isEmpty() && new File(lastPath).isFile()) {
            long lastPos = TrackLibrary.getLastPositionMs(this);
            QueueEntry entry;
            if (history.isEmpty()) {
                entry = new QueueEntry(nextQueueId++, lastPath);
                history.add(entry);
                historyIndex = 0;
            } else {
                entry = history.get(Math.max(0, historyIndex));
            }
            currentQueueId = entry.queueId;
            playPath(lastPath, lastPos);
            return;
        }

        if (!allTracks.isEmpty()) {
            startFreshShuffleTrack();
            return;
        }

        // Fallback: no cache and no valid last_path; scan /Music once before giving up.
        ioExecutor.execute(() -> {
            List<String> scanned = TrackLibrary.scanAndSave(getApplicationContext(), null);
            mainHandler.post(() -> {
                if (!serviceAlive) {
                    return;
                }
                applyLibraryList(scanned);
                if (allTracks.isEmpty()) {
                    stopPlaybackAndExit();
                } else {
                    startFreshShuffleTrack();
                }
            });
        });
    }

    private void skipToNextInternal(boolean resetErrorCount) {
        if (resetErrorCount) {
            consecutiveErrors = 0;
        }
        ensureLibraryLoadedSyncIfNeeded();
        while (historyIndex >= 0 && historyIndex + 1 < history.size()) {
            QueueEntry nextInHistory = history.get(historyIndex + 1);
            if (new File(nextInHistory.path).isFile()) {
                historyIndex++;
                currentQueueId = nextInHistory.queueId;
                playPath(nextInHistory.path, 0L);
                return;
            }
            history.remove(historyIndex + 1);
        }

        QueueEntry nextEntry = popNextUpcomingEntry();
        if (nextEntry != null) {
            appendToHistoryAndPlay(nextEntry, 0L);
        } else if (allTracks.isEmpty()) {
            ioExecutor.execute(() -> {
                List<String> scanned = TrackLibrary.scanAndSave(getApplicationContext(), null);
                mainHandler.post(() -> {
                    if (!serviceAlive) {
                        return;
                    }
                    applyLibraryList(scanned);
                    if (allTracks.isEmpty()) {
                        stopPlaybackAndExit();
                    } else {
                        startFreshShuffleTrack();
                    }
                });
            });
        }
    }

    private void skipToQueueItemInternal(long targetId) {
        consecutiveErrors = 0;
        if (targetId == currentQueueId && !currentPath.isEmpty()) {
            if (playingNow) {
                seekToInternal(0L);
            } else {
                resumeOrStartPlayback();
            }
            return;
        }

        for (int i = historyIndex + 1; i < history.size(); i++) {
            QueueEntry entry = history.get(i);
            if (entry.queueId == targetId && new File(entry.path).isFile()) {
                historyIndex = i;
                currentQueueId = entry.queueId;
                playPath(entry.path, 0L);
                return;
            }
        }

        for (int i = 0; i < upcomingQueue.size(); i++) {
            if (upcomingQueue.get(i).queueId == targetId) {
                QueueEntry selected = upcomingQueue.get(i);
                upcomingQueue.subList(0, i + 1).clear();
                if (new File(selected.path).isFile()) {
                    ensureUpcomingQueueFilled();
                    appendToHistoryAndPlay(selected, 0L);
                    return;
                }
                allTracks.remove(selected.path);
                skipToNextInternal(true);
                return;
            }
        }
    }

    private void skipToPreviousInternal() {
        consecutiveErrors = 0;
        if (playerPrepared && getCurrentPositionSafe() > PREV_RESTART_THRESHOLD_MS) {
            seekToInternal(0L);
            return;
        }
        while (historyIndex > 0) {
            historyIndex--;
            QueueEntry prevEntry = history.get(historyIndex);
            if (new File(prevEntry.path).isFile()) {
                currentQueueId = prevEntry.queueId;
                playPath(prevEntry.path, 0L);
                return;
            }
            history.remove(historyIndex);
        }
        if (!currentPath.isEmpty() && new File(currentPath).isFile()) {
            seekToInternal(0L);
        } else {
            skipToNextInternal(true);
        }
    }

    private void playPath(String path, long resumePositionMs) {
        if (!requestAudioFocus()) {
            scheduleIdleStop();
            return;
        }

        cancelIdleStop();
        currentPath = path;
        currentMeta = TrackLibrary.parseMetadata(path);
        currentDurationMs = 0L;
        pendingSeekMs = Math.max(0L, resumePositionMs);
        playerPrepared = false;
        isPreparing = true;
        playingNow = false;

        TrackLibrary.saveLastPlayback(this, path, pendingSeekMs);

        try {
            mediaPlayer.reset();
            mediaPlayer.setAudioAttributes(audioAttributes);
            mediaPlayer.setVolume(1.0f, 1.0f);
            mediaPlayer.setDataSource(path);
            mediaPlayer.prepareAsync();
        } catch (IOException | IllegalStateException e) {
            isPreparing = false;
            playerPrepared = false;
            consecutiveErrors++;
            if (consecutiveErrors < MAX_CONSECUTIVE_ERRORS && !allTracks.isEmpty()) {
                removeBrokenTrack(path);
                skipToNextInternal(false);
            } else {
                stopPlaybackAndExit();
            }
        }
    }

    private void removeBrokenTrack(String path) {
        if (path == null || path.isEmpty()) {
            return;
        }
        allTracks.remove(path);
        shufflePool.remove(path);
        upcomingQueue.removeIf(entry -> path.equals(entry.path));
    }

    private void pausePlayback(boolean abandonFocus) {
        isPreparing = false;
        if (mediaPlayer != null && playerPrepared && mediaPlayer.isPlaying()) {
            mediaPlayer.pause();
        }
        playingNow = false;
        unregisterNoisyReceiver();
        if (abandonFocus) {
            abandonAudioFocus();
        }

        long pos = getCurrentPositionSafe();
        persistCurrentPosition();
        updatePlaybackState(PlaybackState.STATE_PAUSED, pos, 0.0f);
        promoteOrUpdateForeground();
        scheduleIdleStop();
    }

    private void seekByDelta(long deltaMs) {
        long target = getCurrentPositionSafe() + deltaMs;
        if (target < 0L) {
            target = 0L;
        }
        seekToInternal(target);
    }

    private void setPlaybackSpeedInternal(float speed) {
        if (Float.isNaN(speed) || speed <= 0f) {
            return;
        }
        float clamped = Math.max(0.25f, Math.min(3.0f, speed));
        currentPlaybackSpeed = clamped;
        if (playerPrepared && playingNow && mediaPlayer != null) {
            applyPlaybackSpeedIfPlaying(mediaPlayer);
            updatePlaybackState(PlaybackState.STATE_PLAYING, getCurrentPositionSafe(), currentPlaybackSpeed);
        }
    }

    private void applyPlaybackSpeedIfPlaying(MediaPlayer mp) {
        if (mp == null || currentPlaybackSpeed == 1.0f) {
            return;
        }
        try {
            mp.setPlaybackParams(mp.getPlaybackParams().setSpeed(currentPlaybackSpeed));
        } catch (IllegalStateException | IllegalArgumentException ignored) {
        }
    }

    private void seekToInternal(long posMs) {
        long target = Math.max(0L, posMs);
        if (currentDurationMs > 0L) {
            target = Math.min(target, currentDurationMs);
        }
        if (playerPrepared && mediaPlayer != null) {
            mediaPlayer.seekTo((int) target);
            TrackLibrary.saveLastPlayback(this, currentPath, target);
            updatePlaybackState(
                    playingNow ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                    target,
                    playingNow ? currentPlaybackSpeed : 0.0f);
        } else if (isPreparing) {
            pendingSeekMs = target;
        }
    }

    private long getCurrentPositionSafe() {
        if (playerPrepared && mediaPlayer != null) {
            try {
                return Math.max(0L, mediaPlayer.getCurrentPosition());
            } catch (IllegalStateException ignored) {
            }
        }
        return pendingSeekMs;
    }

    private void persistCurrentPosition() {
        if (!currentPath.isEmpty()) {
            TrackLibrary.saveLastPlayback(this, currentPath, getCurrentPositionSafe());
        }
    }

    private boolean requestAudioFocus() {
        if (hasAudioFocus) {
            return true;
        }
        if (audioManager == null) {
            return true;
        }
        int result = audioManager.requestAudioFocus(audioFocusRequest);
        hasAudioFocus = (result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
        return hasAudioFocus;
    }

    private void abandonAudioFocus() {
        if (hasAudioFocus && audioManager != null) {
            audioManager.abandonAudioFocusRequest(audioFocusRequest);
        }
        hasAudioFocus = false;
    }

    private void registerNoisyReceiver() {
        if (!noisyReceiverRegistered) {
            registerReceiver(
                    noisyReceiver,
                    new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                    Context.RECEIVER_NOT_EXPORTED);
            noisyReceiverRegistered = true;
        }
    }

    private void unregisterNoisyReceiver() {
        if (noisyReceiverRegistered) {
            try {
                unregisterReceiver(noisyReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            noisyReceiverRegistered = false;
        }
    }

    private void promoteBoundServiceToStarted() {
        if (!isForeground) {
            Intent intent = new Intent(this, PlaybackService.class);
            intent.setAction(ACTION_ENSURE_FOREGROUND);
            startForegroundService(intent);
            promoteOrUpdateForeground();
        }
    }

    private void ensureNotificationChannel() {
        if (notificationManager == null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "Playback",
                NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        channel.setSound(null, null);
        channel.enableVibration(false);
        notificationManager.createNotificationChannel(channel);
    }

    private void ensureLikedLoaded() {
        if (likedLoaded) {
            return;
        }
        likedLoaded = true;
        likedKeys.clear();
        likedKeys.addAll(TrackLibrary.loadLikedTracks());
    }

    private boolean isTrackLiked(String path) {
        ensureLikedLoaded();
        if (path == null || path.isEmpty()) {
            return false;
        }
        return likedKeys.contains(TrackLibrary.toMusicRelativeKey(path)) || likedKeys.contains(path);
    }

    private void setTrackLiked(String path, boolean liked) {
        ensureLikedLoaded();
        String relKey = TrackLibrary.toMusicRelativeKey(path);
        if (liked) {
            likedKeys.add(relKey);
        } else {
            likedKeys.remove(relKey);
            likedKeys.remove(path);
        }
        updateSessionMetadata(currentMeta, currentDurationMs);
        Set<String> snapshot = new HashSet<>(likedKeys);
        ioExecutor.execute(() -> {
            boolean saved = TrackLibrary.saveLikedTracks(snapshot);
            if (!saved) {
                mainHandler.post(() -> Toast.makeText(
                        getApplicationContext(),
                        "All files access required to write RATING.txt",
                        Toast.LENGTH_SHORT).show());
            }
        });
    }

    private void updateSessionMetadata(TrackLibrary.TrackMeta meta, long durationMs) {
        MediaMetadata.Builder builder = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, meta.path)
                .putString(MediaMetadata.METADATA_KEY_TITLE, meta.title)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, Math.max(0L, durationMs))
                .putRating(MediaMetadata.METADATA_KEY_USER_RATING,
                        Rating.newHeartRating(isTrackLiked(meta.path)));
        if (!meta.artist.isEmpty()) {
            builder.putString(MediaMetadata.METADATA_KEY_ARTIST, meta.artist);
        }
        mediaSession.setMetadata(builder.build());
    }

    private MediaDescription buildMediaDescription(String path) {
        TrackLibrary.TrackMeta meta = TrackLibrary.parseMetadata(path);
        MediaDescription.Builder desc = new MediaDescription.Builder()
                .setMediaId(path)
                .setTitle(meta.title);
        if (!meta.artist.isEmpty()) {
            desc.setSubtitle(meta.artist);
        }
        return desc.build();
    }

    private List<QueueEntry> getActiveAndUpcomingEntries() {
        List<QueueEntry> entries = new ArrayList<>();
        if (!currentPath.isEmpty()) {
            if (currentQueueId == MediaSession.QueueItem.UNKNOWN_ID) {
                currentQueueId = nextQueueId++;
            }
            entries.add(new QueueEntry(currentQueueId, currentPath));
        }
        for (int i = historyIndex + 1; i < history.size() && entries.size() < UPCOMING_QUEUE_LIMIT + 1; i++) {
            entries.add(history.get(i));
        }
        ensureUpcomingQueueFilled();
        for (int i = 0; i < upcomingQueue.size() && entries.size() < UPCOMING_QUEUE_LIMIT + 1; i++) {
            entries.add(upcomingQueue.get(i));
        }
        return entries;
    }

    private void publishSessionQueue() {
        if (mediaSession == null) {
            return;
        }
        List<QueueEntry> entries = getActiveAndUpcomingEntries();
        List<MediaSession.QueueItem> queueItems = new ArrayList<>(entries.size());
        for (QueueEntry entry : entries) {
            queueItems.add(new MediaSession.QueueItem(buildMediaDescription(entry.path), entry.queueId));
        }
        mediaSession.setQueueTitle("Up Next");
        mediaSession.setQueue(queueItems);
    }

    private void updatePlaybackState(int state, long positionMs, float speed) {
        PlaybackState.CustomAction shuffleAction = new PlaybackState.CustomAction.Builder(
                ACTION_CUSTOM_SHUFFLE,
                "Shuffle",
                R.drawable.ic_shuffle).build();

        PlaybackState.Builder builder = new PlaybackState.Builder()
                .setActions(SUPPORTED_PLAYBACK_ACTIONS)
                .setActiveQueueItemId(currentQueueId)
                .addCustomAction(shuffleAction)
                .setState(state, Math.max(0L, positionMs), speed, SystemClock.elapsedRealtime());
        mediaSession.setPlaybackState(builder.build());
    }

    private Notification buildMediaNotification() {
        Notification.Action prevAction = new Notification.Action.Builder(
                android.R.drawable.ic_media_previous,
                "Previous",
                prevPendingIntent).build();

        Notification.Action playPauseAction = new Notification.Action.Builder(
                playingNow ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                playingNow ? "Pause" : "Play",
                playPausePendingIntent).build();

        Notification.Action nextAction = new Notification.Action.Builder(
                android.R.drawable.ic_media_next,
                "Next",
                nextPendingIntent).build();

        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_music)
                .setContentTitle(currentMeta.title)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setOnlyAlertOnce(true)
                .setOngoing(playingNow)
                .addAction(prevAction)
                .addAction(playPauseAction)
                .addAction(nextAction)
                .setStyle(new Notification.MediaStyle()
                        .setMediaSession(mediaSession.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2));

        if (sessionActivityIntent != null) {
            builder.setContentIntent(sessionActivityIntent);
        }

        if (!currentMeta.artist.isEmpty()) {
            builder.setContentText(currentMeta.artist);
        }

        return builder.build();
    }

    private void promoteOrUpdateForeground() {
        Notification notification = buildMediaNotification();
        if (!isForeground) {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
            isForeground = true;
        } else if (notificationManager != null) {
            notificationManager.notify(NOTIFICATION_ID, notification);
        }
    }

    private void scheduleIdleStop() {
        cancelIdleStop();
        mainHandler.postDelayed(idleStopRunnable, IDLE_STOP_DELAY_MS);
    }

    private void cancelIdleStop() {
        mainHandler.removeCallbacks(idleStopRunnable);
    }

    private void stopPlaybackAndExit() {
        cancelIdleStop();
        playingNow = false;
        isPreparing = false;
        playerPrepared = false;
        unregisterNoisyReceiver();
        abandonAudioFocus();
        if (mediaPlayer != null) {
            try {
                if (mediaPlayer.isPlaying()) {
                    mediaPlayer.stop();
                }
            } catch (IllegalStateException ignored) {
            }
        }
        if (mediaSession != null) {
            mediaSession.setActive(false);
        }
        if (isForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            isForeground = false;
        }
        stopSelf();
    }

    @Override
    public BrowserRoot onGetRoot(String clientPackageName, int clientUid, Bundle rootHints) {
        if (rootHints != null && rootHints.getBoolean(BrowserRoot.EXTRA_RECENT, false)) {
            String lastPath = TrackLibrary.getLastPath(this);
            if (!lastPath.isEmpty() && new File(lastPath).isFile()) {
                return new BrowserRoot(ROOT_RECENT, null);
            }
        }
        return new BrowserRoot(ROOT_BROWSE, null);
    }

    @Override
    public void onLoadChildren(String parentId, Result<List<MediaBrowser.MediaItem>> result) {
        List<MediaBrowser.MediaItem> items = new ArrayList<>();
        if (ROOT_RECENT.equals(parentId)) {
            String lastPath = TrackLibrary.getLastPath(this);
            if (!lastPath.isEmpty() && new File(lastPath).isFile()) {
                items.add(new MediaBrowser.MediaItem(
                        buildMediaDescription(lastPath),
                        MediaBrowser.MediaItem.FLAG_PLAYABLE));
            }
        } else if (ROOT_BROWSE.equals(parentId)) {
            items.add(new MediaBrowser.MediaItem(
                    new MediaDescription.Builder()
                            .setMediaId(MEDIA_ID_SHUFFLE_ALL)
                            .setTitle("Shuffle")
                            .setSubtitle("All tracks in /Music")
                            .build(),
                    MediaBrowser.MediaItem.FLAG_PLAYABLE));
            addDirectoryChildren(TrackLibrary.resolveMusicDir(), items);
        } else if (parentId != null && parentId.startsWith(MEDIA_ID_DIR_PREFIX)) {
            File dir = new File(parentId.substring(MEDIA_ID_DIR_PREFIX.length()));
            addDirectoryChildren(dir, items);
        }
        result.sendResult(items);
    }

    private void addDirectoryChildren(File dir, List<MediaBrowser.MediaItem> out) {
        if (dir == null || !dir.isDirectory()) {
            return;
        }
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        Arrays.sort(children, Comparator
                .comparing((File f) -> !f.isDirectory())
                .thenComparing(f -> f.getName().toLowerCase(Locale.ROOT)));
        for (File child : children) {
            String name = child.getName();
            if (name.startsWith(".")) {
                continue;
            }
            if (child.isDirectory()) {
                out.add(new MediaBrowser.MediaItem(
                        new MediaDescription.Builder()
                                .setMediaId(MEDIA_ID_DIR_PREFIX + child.getAbsolutePath())
                                .setTitle(name)
                                .build(),
                        MediaBrowser.MediaItem.FLAG_BROWSABLE));
            } else if (child.isFile() && TrackLibrary.isSupportedAudioFile(name)) {
                out.add(new MediaBrowser.MediaItem(
                        buildMediaDescription(child.getAbsolutePath()),
                        MediaBrowser.MediaItem.FLAG_PLAYABLE));
            }
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (!playingNow && !isPreparing) {
            persistCurrentPosition();
            stopPlaybackAndExit();
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        serviceAlive = false;
        playingNow = false;
        cancelIdleStop();
        persistCurrentPosition();
        unregisterNoisyReceiver();
        abandonAudioFocus();

        if (mediaPlayer != null) {
            try {
                mediaPlayer.release();
            } catch (Exception ignored) {
            }
            mediaPlayer = null;
        }
        if (mediaSession != null) {
            // Keep setMediaButtonBroadcastReceiver intact in system_server for resurrection.
            mediaSession.setActive(false);
            mediaSession.release();
            mediaSession = null;
        }
        ioExecutor.shutdownNow();
        super.onDestroy();
    }
}
