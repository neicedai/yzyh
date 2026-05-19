package com.yzyh.voicekb;

import android.content.Context;
import android.media.AudioManager;
import android.media.MediaPlayer;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

final class DashScopeTtsClient {
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final int MAX_TTS_CHARS = 280;
    private final OkHttpClient client = new OkHttpClient.Builder()
            .callTimeout(90, TimeUnit.SECONDS)
            .build();

    void speak(Context context, String text, AppSettings.TtsConfig config) throws IOException, InterruptedException {
        if (config == null || !config.isReady()) {
            throw new IOException("请先填写 DashScope Key。");
        }
        for (String chunk : splitText(text)) {
            byte[] audio = synthesize(chunk, config);
            startPlayback(context, audio).await();
        }
    }

    Playback startSpeaking(Context context, String text, AppSettings.TtsConfig config) throws IOException {
        if (config == null || !config.isReady()) {
            throw new IOException("请先填写 DashScope Key。");
        }
        byte[] audio = synthesize(text, config);
        return startPlayback(context, audio);
    }

    List<String> splitText(String text) {
        String normalized = text == null ? "" : text.replace("\r\n", "\n").trim();
        List<String> chunks = new ArrayList<>();
        if (normalized.isEmpty()) {
            return chunks;
        }
        int start = 0;
        while (start < normalized.length()) {
            int endLimit = Math.min(start + MAX_TTS_CHARS, normalized.length());
            int end = findSplitPoint(normalized, start, endLimit);
            if (end <= start) {
                end = endLimit;
            }
            String chunk = normalized.substring(start, end).trim();
            if (!chunk.isEmpty()) {
                chunks.add(chunk);
            }
            start = end;
            while (start < normalized.length() && Character.isWhitespace(normalized.charAt(start))) {
                start++;
            }
        }
        return chunks;
    }

    private int findSplitPoint(String text, int start, int endLimit) {
        if (endLimit >= text.length()) {
            return text.length();
        }
        int preferredMin = Math.min(start + 120, endLimit);
        for (int i = endLimit - 1; i >= preferredMin; i--) {
            if (isNaturalBreak(text.charAt(i))) {
                return i + 1;
            }
        }
        for (int i = endLimit - 1; i > start; i--) {
            if (Character.isWhitespace(text.charAt(i))) {
                return i + 1;
            }
        }
        return endLimit;
    }

    private boolean isNaturalBreak(char ch) {
        return ch == '\n'
                || ch == '。'
                || ch == '；'
                || ch == ';'
                || ch == '！'
                || ch == '？'
                || ch == '.'
                || ch == '!'
                || ch == '?';
    }

    private byte[] synthesize(String text, AppSettings.TtsConfig config) throws IOException {
        Request request = new Request.Builder()
                .url(config.endpoint)
                .addHeader("Authorization", "Bearer " + config.apiKey)
                .post(RequestBody.create(buildPayload(text, config), JSON))
                .build();
        try (Response response = client.newCall(request).execute()) {
            String contentType = response.header("content-type", "");
            byte[] body = response.body() == null ? new byte[0] : response.body().bytes();
            if (response.isSuccessful() && isLikelyAudio(contentType, body)) {
                return body;
            }
            String raw = new String(body, StandardCharsets.UTF_8);
            JSONObject data;
            try {
                data = new JSONObject(raw);
            } catch (JSONException ex) {
                throw new IOException(raw.isEmpty() ? "CosyVoice 没有返回音频。" : raw);
            }
            if (!response.isSuccessful()) {
                throw new IOException(extractError(data));
            }
            String base64 = data.optJSONObject("output") == null
                    ? ""
                    : data.optJSONObject("output").optJSONObject("audio") == null
                    ? ""
                    : data.optJSONObject("output").optJSONObject("audio").optString("data", "");
            if (base64.length() > 100) {
                return android.util.Base64.decode(base64.replaceFirst("^data:audio/\\w+;base64,", ""), android.util.Base64.DEFAULT);
            }
            String url = extractAudioUrl(data);
            if (!url.isEmpty()) {
                return fetchBytes(url);
            }
            throw new IOException("CosyVoice 没有返回可播放音频。当前使用预置音色 longxiaochun_v3 / " + config.model + "。");
        }
    }

    private String buildPayload(String text, AppSettings.TtsConfig config) {
        try {
            JSONObject input = new JSONObject();
            input.put("text", text);
            input.put("voice", config.voice);
            input.put("format", "mp3");
            input.put("sample_rate", 24000);
            input.put("speech_rate", config.speechRate);
            input.put("language_hints", new org.json.JSONArray().put("zh"));
            JSONObject root = new JSONObject();
            root.put("model", config.model);
            root.put("input", input);
            return root.toString();
        } catch (JSONException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private byte[] fetchBytes(String url) throws IOException {
        Request request = new Request.Builder().url(normalizeAudioUrl(url)).build();
        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("读取 CosyVoice 音频失败：" + response.code());
            }
            return response.body() == null ? new byte[0] : response.body().bytes();
        }
    }

    private String normalizeAudioUrl(String url) {
        if (url != null && url.startsWith("http://") && url.contains(".aliyuncs.com")) {
            return "https://" + url.substring("http://".length());
        }
        return url;
    }

    private Playback startPlayback(Context context, byte[] audio) throws IOException {
        if (audio == null || audio.length == 0) {
            throw new IOException("CosyVoice 音频为空。");
        }
        File file = File.createTempFile("cosyvoice-", ".mp3", context.getCacheDir());
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(audio);
        }
        Playback playback = new Playback(file);
        MediaPlayer player = new MediaPlayer();
        player.setOnCompletionListener(mp -> {
            playback.finish(null);
        });
        player.setOnErrorListener((mp, what, extra) -> {
            playback.finish(new IOException("MediaPlayer 播放失败：what=" + what + ", extra=" + extra));
            return true;
        });
        player.setAudioStreamType(AudioManager.STREAM_MUSIC);
        player.setDataSource(file.getAbsolutePath());
        player.prepare();
        playback.attach(player);
        player.start();
        return playback;
    }

    private boolean isLikelyAudio(String contentType, byte[] body) {
        if (contentType != null
                && (contentType.startsWith("audio/")
                || contentType.contains("octet-stream")
                || contentType.contains("mpeg"))) {
            return true;
        }
        return body != null && body.length >= 3
                && ((body[0] == 'I' && body[1] == 'D' && body[2] == '3')
                || ((body[0] & 0xFF) == 0xFF && ((body[1] & 0xE0) == 0xE0)));
    }

    private String extractAudioUrl(JSONObject data) {
        JSONObject output = data.optJSONObject("output");
        if (output != null) {
            JSONObject audio = output.optJSONObject("audio");
            if (audio != null && !audio.optString("url", "").isEmpty()) {
                return audio.optString("url");
            }
            if (!output.optString("url", "").isEmpty()) {
                return output.optString("url");
            }
        }
        JSONObject audio = data.optJSONObject("audio");
        if (audio != null && !audio.optString("url", "").isEmpty()) {
            return audio.optString("url");
        }
        return data.optString("url", "");
    }

    private String extractError(JSONObject data) {
        JSONObject error = data.optJSONObject("error");
        if (error != null) {
            return error.optString("message", error.toString());
        }
        String message = data.optString("message", "");
        return message.isEmpty() ? data.toString() : message;
    }

    static final class Playback {
        private final File file;
        private final CountDownLatch done = new CountDownLatch(1);
        private final AtomicBoolean released = new AtomicBoolean(false);
        private final AtomicReference<IOException> error = new AtomicReference<>();
        private volatile MediaPlayer player;

        Playback(File file) {
            this.file = file;
        }

        void attach(MediaPlayer player) {
            this.player = player;
        }

        boolean isPlaying() {
            MediaPlayer current = player;
            if (current == null || released.get()) {
                return false;
            }
            try {
                return current.isPlaying();
            } catch (IllegalStateException ex) {
                return false;
            }
        }

        void stop() {
            finish(null);
        }

        void await() throws IOException, InterruptedException {
            boolean finished = done.await(30, TimeUnit.MINUTES);
            if (!finished) {
                finish(new IOException("朗读等待超时。"));
            }
            if (error.get() != null) {
                throw error.get();
            }
        }

        void finish(IOException playbackError) {
            if (playbackError != null) {
                error.compareAndSet(null, playbackError);
            }
            MediaPlayer current = player;
            if (released.compareAndSet(false, true)) {
                try {
                    if (current != null) {
                        try {
                            if (current.isPlaying()) {
                                current.stop();
                            }
                        } catch (IllegalStateException ignored) {
                        }
                        current.release();
                    }
                } finally {
                    file.delete();
                    done.countDown();
                }
            }
        }
    }
}
