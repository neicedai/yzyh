package com.yzyh.voicekb;

import android.Manifest;
import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.media.VolumeProvider;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.view.KeyEvent;

import java.io.IOException;
import java.util.List;

public class VoiceAssistantService extends Service {
    static final String ACTION_START = "com.yzyh.voicekb.START";
    static final String ACTION_STOP = "com.yzyh.voicekb.STOP";
    static final String ACTION_STATUS = "com.yzyh.voicekb.STATUS";
    static final String EXTRA_STATUS = "status";
    static final String EXTRA_RESULT = "result";

    private static final int NOTIFICATION_ID = 7;
    private static final String CHANNEL_ID = "voice_assistant";

    private volatile boolean running;
    private Thread workerThread;
    private KnowledgeBase knowledgeBase;
    private final DashScopeAsrClient asrClient = new DashScopeAsrClient();
    private final DashScopeTtsClient ttsClient = new DashScopeTtsClient();
    private AudioManager audioManager;
    private ToneGenerator toneGenerator;
    private MediaSession mediaSession;
    private ComponentName mediaButtonReceiver;
    private volatile DashScopeTtsClient.Playback currentPlayback;
    private volatile boolean mediaButtonInterrupted;
    private volatile boolean userRequestedStop;
    private volatile boolean resetRequested;
    private PowerManager.WakeLock wakeLock;
    private BroadcastReceiver screenReceiver;

    @Override
    public void onCreate() {
        super.onCreate();
        knowledgeBase = new KnowledgeBase(this);
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        try {
            toneGenerator = new ToneGenerator(AudioManager.STREAM_MUSIC, 75);
        } catch (RuntimeException ex) {
            toneGenerator = null;
        }
        mediaButtonReceiver = new ComponentName(this, MediaButtonReceiver.class);
        try {
            if (audioManager != null) {
                audioManager.registerMediaButtonEventReceiver(mediaButtonReceiver);
            }
        } catch (RuntimeException ignored) {
        }
        try {
            initMediaSession();
        } catch (RuntimeException ex) {
            mediaSession = null;
        }
        registerScreenReceiver();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (Intent.ACTION_MEDIA_BUTTON.equals(action)) {
            handleMediaButton(intent);
            return START_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            userRequestedStop = true;
            stopAssistant();
            return START_NOT_STICKY;
        }
        userRequestedStop = false;
        try {
            startForeground(NOTIFICATION_ID, buildNotification("后台服务正在启动"));
            publishStatus("后台服务正在启动");
            startAssistant();
            return START_REDELIVER_INTENT;
        } catch (RuntimeException ex) {
            String message = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            sendState("后台启动失败：" + message, "后台启动失败：" + message);
            stopSelf();
            return START_NOT_STICKY;
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        cleanupAssistant(false);
        if (!userRequestedStop) {
            scheduleRestart();
        }
        try {
            if (audioManager != null && mediaButtonReceiver != null) {
                audioManager.unregisterMediaButtonEventReceiver(mediaButtonReceiver);
            }
        } catch (RuntimeException ignored) {
        }
        if (mediaSession != null) {
            mediaSession.release();
            mediaSession = null;
        }
        unregisterScreenReceiver();
        if (toneGenerator != null) {
            toneGenerator.release();
            toneGenerator = null;
        }
        super.onDestroy();
    }

    private void startAssistant() {
        if (running) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stopSelf();
            publishStatus("后台启动失败：没有录音权限");
            return;
        }
        running = true;
        acquireWakeLock();
        workerThread = new Thread(this::listenLoop, "YZYH-voice-listener");
        workerThread.start();
    }

    private void restartAssistantLoop() {
        if (!running) {
            startAssistant();
            return;
        }
        Thread oldWorker = workerThread;
        if (oldWorker != null) {
            oldWorker.interrupt();
        }
        workerThread = new Thread(this::listenLoop, "YZYH-voice-listener-reset");
        workerThread.start();
    }

    private void stopAssistant() {
        cleanupAssistant(true);
    }

    private void cleanupAssistant(boolean stopService) {
        running = false;
        if (workerThread != null) {
            workerThread.interrupt();
            workerThread = null;
        }
        stopBluetoothSco();
        releaseWakeLock();
        DashScopeTtsClient.Playback playback = currentPlayback;
        if (playback != null) {
            playback.stop();
            currentPlayback = null;
        }
        stopForeground(true);
        if (stopService) {
            stopSelf();
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        if (!userRequestedStop) {
            publishStatus("任务已移到后台，服务继续监听");
            scheduleRestart();
        }
        super.onTaskRemoved(rootIntent);
    }

    private void listenLoop() {
        startBluetoothSco();
        publishStatus("后台过滤已开启，正在准备蓝牙耳机麦克风");
        String currentAnswer = "";
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                AppSettings.AsrConfig asr = AppSettings.loadAsrConfig(this);
                AppSettings.TtsConfig tts = AppSettings.loadTtsConfig(this);
                float[][] ownerProfiles = AppSettings.loadVoiceProfiles(this);
                if (!asr.isReady()) {
                    publishStatus("请先保存 ASR Key");
                    sleepQuietly(6000);
                    continue;
                }
                if (!tts.isReady()) {
                    publishStatus("请先保存 DashScope API Key，TTS 使用预置音色");
                    sleepQuietly(6000);
                    continue;
                }
                if (ownerProfiles.length == 0) {
                    publishStatus("请先录入你的声音");
                    sleepQuietly(6000);
                    continue;
                }

                publishStatus("正在识别：监听本人关键词");
                beep(1);
                short[] samples = VoiceFeature.recordPcmSeconds(4);
                float[] current = VoiceFeature.extract(samples);
                if (!VoiceFeature.matchesOwner(ownerProfiles, current)) {
                    continue;
                }

                beep(2);
                publishStatus("正在识别：阿里 ASR 转文字");
                String query;
                try {
                    query = asrClient.recognize(samples, asr);
                } catch (IOException ex) {
                    String message = ex.getMessage() == null ? "阿里 ASR 识别失败" : ex.getMessage();
                    publishStatus(message + "，马上重新监听");
                    sleepQuietly(600);
                    continue;
                }
                if (resetRequested || Thread.currentThread().isInterrupted()) {
                    continue;
                }
                QueryAnswer answer = buildAnswer(query);
                publishResult(answer.displayText);
                currentAnswer = answer.speakText;
                if (!currentAnswer.isEmpty()) {
                    speakAnswer(currentAnswer, answer.repeat);
                    currentAnswer = "";
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } catch (Exception ex) {
                publishStatus(ex.getMessage() == null ? "后台识别失败" : ex.getMessage());
                sleepQuietly(3500);
            }
        }
    }

    private void speakAnswer(String answer, boolean repeat) throws Exception {
        while (running && !Thread.currentThread().isInterrupted()) {
            stopBluetoothSco();
            List<String> chunks = ttsClient.splitText(answer);
            if (chunks.isEmpty()) {
                return;
            }
            publishStatus(chunks.size() > 1
                    ? "正在用 CosyVoice 分段朗读，麦克风已关闭"
                    : "正在用 CosyVoice 朗读，麦克风已关闭");
            beep(3);
            try {
                AppSettings.TtsConfig tts = AppSettings.loadTtsConfig(this);
                mediaButtonInterrupted = false;
                updateMediaSessionState(PlaybackState.STATE_PLAYING);
                for (int i = 0; i < chunks.size() && running && !Thread.currentThread().isInterrupted(); i++) {
                    if (chunks.size() > 1) {
                        publishStatus("正在朗读第 " + (i + 1) + "/" + chunks.size() + " 段，麦克风已关闭");
                    }
                    DashScopeTtsClient.Playback playback = ttsClient.startSpeaking(this, chunks.get(i), tts);
                    currentPlayback = playback;
                    try {
                        playback.await();
                    } catch (Exception ex) {
                        String message = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                        String error = "朗读第 " + (i + 1) + "/" + chunks.size() + " 段失败：" + message;
                        publishResult(error + "\n\n" + chunks.get(i));
                        throw ex;
                    }
                    currentPlayback = null;
                    if (mediaButtonInterrupted) {
                        break;
                    }
                }
            } finally {
                currentPlayback = null;
                startBluetoothSco();
                updateMediaSessionState(PlaybackState.STATE_PAUSED);
                if (mediaButtonInterrupted) {
                    mediaButtonInterrupted = false;
                    publishStatus("朗读已暂停，麦克风已打开，正在监听关键词");
                    return;
                }
                if (!repeat) {
                    publishStatus("朗读完成，麦克风已打开，正在监听关键词");
                    return;
                }
            }
        }
    }

    private QueryAnswer buildAnswer(String query) {
        String trimmed = query == null ? "" : query.trim();
        if (trimmed.isEmpty()) {
            return new QueryAnswer("没有听到关键词。", "", false);
        }
        KnowledgeBase.SearchResult found = knowledgeBase.findBest(trimmed);
        if (found == null) {
            String text = "关键词：" + trimmed + "\n\n没有找到相关内容。";
            return new QueryAnswer(text, "没有找到" + trimmed + "相关内容。", false);
        }
        String text = "关键词：" + trimmed + "\n\n" + found.text;
        return new QueryAnswer(text, found.text, true);
    }

    private void startBluetoothSco() {
        if (audioManager == null) {
            return;
        }
        try {
            audioManager.setMode(AudioManager.MODE_IN_COMMUNICATION);
            if (!audioManager.isBluetoothScoOn()) {
                audioManager.startBluetoothSco();
                audioManager.setBluetoothScoOn(true);
            }
        } catch (SecurityException ignored) {
        }
    }

    private void initMediaSession() {
        mediaSession = new MediaSession(this, "YZYH-voice-listener");
        mediaSession.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
        Intent mediaButtonIntent = new Intent(Intent.ACTION_MEDIA_BUTTON);
        mediaButtonIntent.setComponent(mediaButtonReceiver);
        PendingIntent mediaButtonPendingIntent = PendingIntent.getBroadcast(
                this,
                3,
                mediaButtonIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
        );
        mediaSession.setMediaButtonReceiver(mediaButtonPendingIntent);
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                requestResetToListening("耳机播放键：已重置，麦克风监听中");
            }

            @Override
            public void onPause() {
                requestResetToListening("耳机播放键：已重置，麦克风监听中");
            }

            @Override
            public boolean onMediaButtonEvent(Intent mediaButtonIntent) {
                KeyEvent event = mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                if (event != null && event.getAction() == KeyEvent.ACTION_UP) {
                    int keyCode = event.getKeyCode();
                    if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                            || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY
                            || keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE
                            || keyCode == KeyEvent.KEYCODE_HEADSETHOOK) {
                        requestResetToListening("耳机播放键：已重置，麦克风监听中");
                        return true;
                    }
                }
                return super.onMediaButtonEvent(mediaButtonIntent);
            }
        });
        mediaSession.setPlaybackToRemote(new VolumeProvider(
                VolumeProvider.VOLUME_CONTROL_RELATIVE,
                100,
                50
        ) {
            @Override
            public void onAdjustVolume(int direction) {
                requestResetToListening("音量键：已重置，麦克风监听中");
            }

            @Override
            public void onSetVolumeTo(int volume) {
                requestResetToListening("音量键：已重置，麦克风监听中");
            }
        });
        updateMediaSessionState(PlaybackState.STATE_PAUSED);
        mediaSession.setActive(true);
    }

    private void handleMediaButton(Intent intent) {
        KeyEvent event = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
        if (event == null || event.getAction() != KeyEvent.ACTION_UP) {
            return;
        }
        int keyCode = event.getKeyCode();
        if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY
                || keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE
                || keyCode == KeyEvent.KEYCODE_HEADSETHOOK) {
            requestResetToListening("耳机播放键：已重置，麦克风监听中");
        }
    }

    private void updateMediaSessionState(int state) {
        if (mediaSession == null) {
            return;
        }
        mediaSession.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY
                        | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE
                        | PlaybackState.ACTION_STOP)
                .setState(state, 0, 1.0f)
                .build());
    }

    private void stopCurrentPlayback(String status) {
        DashScopeTtsClient.Playback playback = currentPlayback;
        if (playback != null) {
            mediaButtonInterrupted = true;
            playback.stop();
        } else {
            startBluetoothSco();
        }
        publishStatus(status);
    }

    private void registerScreenReceiver() {
        if (screenReceiver != null) {
            return;
        }
        screenReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                    requestResetToListening("电源键：已重置，麦克风监听中");
                }
            }
        };
        registerReceiver(screenReceiver, new IntentFilter(Intent.ACTION_SCREEN_OFF));
    }

    private void unregisterScreenReceiver() {
        if (screenReceiver == null) {
            return;
        }
        try {
            unregisterReceiver(screenReceiver);
        } catch (RuntimeException ignored) {
        }
        screenReceiver = null;
    }

    private void requestResetToListening(String status) {
        new Thread(() -> resetToListening(status), "YZYH-reset-listener").start();
    }

    private void resetToListening(String status) {
        resetRequested = true;
        mediaButtonInterrupted = true;
        asrClient.cancel();
        DashScopeTtsClient.Playback playback = currentPlayback;
        if (playback != null) {
            playback.stop();
            currentPlayback = null;
        }
        startBluetoothSco();
        updateMediaSessionState(PlaybackState.STATE_PAUSED);
        publishStatus(status);
        longBeep();
        resetRequested = false;
        restartAssistantLoop();
    }

    private void stopBluetoothSco() {
        if (audioManager == null) {
            return;
        }
        try {
            audioManager.setBluetoothScoOn(false);
            audioManager.stopBluetoothSco();
            audioManager.setMode(AudioManager.MODE_NORMAL);
        } catch (RuntimeException ignored) {
        }
    }

    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private void beep(int count) {
        ToneGenerator generator = toneGenerator;
        if (generator == null) {
            return;
        }
        for (int i = 0; i < count; i++) {
            try {
                generator.startTone(ToneGenerator.TONE_PROP_BEEP, 110);
            } catch (RuntimeException ignored) {
                return;
            }
            sleepQuietly(i + 1 < count ? 170 : 120);
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
        }
    }

    private void longBeep() {
        ToneGenerator generator = toneGenerator;
        if (generator == null) {
            return;
        }
        PowerManager.WakeLock resetWakeLock = acquireShortWakeLock("YZYH:ResetBeep", 2500);
        try {
            generator.startTone(ToneGenerator.TONE_PROP_BEEP, 650);
        } catch (RuntimeException ignored) {
            releaseWakeLock(resetWakeLock);
            return;
        }
        sleepQuietly(720);
        releaseWakeLock(resetWakeLock);
    }

    private void acquireWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            return;
        }
        PowerManager manager = (PowerManager) getSystemService(POWER_SERVICE);
        if (manager == null) {
            return;
        }
        wakeLock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "YZYH:VoiceListener");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire(6 * 60 * 60 * 1000L);
    }

    private PowerManager.WakeLock acquireShortWakeLock(String tag, long timeoutMillis) {
        PowerManager manager = (PowerManager) getSystemService(POWER_SERVICE);
        if (manager == null) {
            return null;
        }
        PowerManager.WakeLock lock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag);
        lock.setReferenceCounted(false);
        lock.acquire(timeoutMillis);
        return lock;
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        wakeLock = null;
    }

    private void releaseWakeLock(PowerManager.WakeLock lock) {
        if (lock != null && lock.isHeld()) {
            lock.release();
        }
    }

    private void scheduleRestart() {
        Intent restartIntent = new Intent(this, ServiceRestartReceiver.class);
        PendingIntent pendingIntent = PendingIntent.getBroadcast(
                this,
                4,
                restartIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
        );
        AlarmManager alarmManager = (AlarmManager) getSystemService(ALARM_SERVICE);
        if (alarmManager == null) {
            return;
        }
        long triggerAt = System.currentTimeMillis() + 1200;
        if (Build.VERSION.SDK_INT >= 23) {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent);
        } else {
            alarmManager.set(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent);
        }
    }

    private void updateNotification(String text) {
        NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID, buildNotification(text));
        }
    }

    private void publishStatus(String text) {
        updateNotification(text);
        sendState(text, null);
    }

    private void publishResult(String text) {
        sendState("查询结果已更新", text);
    }

    private void sendState(String status, String result) {
        Intent intent = new Intent(ACTION_STATUS);
        intent.setPackage(getPackageName());
        intent.putExtra(EXTRA_STATUS, status);
        if (result != null) {
            intent.putExtra(EXTRA_RESULT, result);
        }
        sendBroadcast(intent);
    }

    private static final class QueryAnswer {
        final String displayText;
        final String speakText;
        final boolean repeat;

        QueryAnswer(String displayText, String speakText, boolean repeat) {
            this.displayText = displayText;
            this.speakText = speakText;
            this.repeat = repeat;
        }
    }

    private Notification buildNotification(String text) {
        createChannel();
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent openPendingIntent = PendingIntent.getActivity(
                this,
                1,
                openIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
        );

        Intent stopIntent = new Intent(this, VoiceAssistantService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPendingIntent = PendingIntent.getService(
                this,
                2,
                stopIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
        );

        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return builder
                .setSmallIcon(R.drawable.ic_stat_yzyh)
                .setContentTitle("YZYH 耳机关键词过滤")
                .setContentText(text)
                .setContentIntent(openPendingIntent)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setPriority(Notification.PRIORITY_HIGH)
                .setOnlyAlertOnce(true)
                .addAction(R.drawable.ic_launcher, "停止", stopPendingIntent)
                .build();
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) {
            return;
        }
        NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null || manager.getNotificationChannel(CHANNEL_ID) != null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "YZYH 耳机关键词过滤",
                NotificationManager.IMPORTANCE_DEFAULT
        );
        channel.setDescription("后台过滤旁人声音，只把本人声音送去识别关键词");
        manager.createNotificationChannel(channel);
    }
}
