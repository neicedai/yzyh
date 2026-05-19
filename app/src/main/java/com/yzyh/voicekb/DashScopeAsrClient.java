package com.yzyh.voicekb;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;

final class DashScopeAsrClient {
    private static final int ASR_TIMEOUT_SECONDS = 12;
    private final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build();
    private volatile WebSocket activeSocket;

    String recognize(short[] samples, AppSettings.AsrConfig config) throws IOException, InterruptedException {
        if (config == null || !config.isReady()) {
            throw new IOException("请先保存阿里实时 ASR API Key。");
        }

        CountDownLatch done = new CountDownLatch(1);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        String taskId = UUID.randomUUID().toString().replace("-", "");
        ResultBox box = new ResultBox();
        Request request = new Request.Builder()
                .url(config.endpoint)
                .addHeader("Authorization", "bearer " + config.apiKey)
                .build();

        WebSocket socket = client.newWebSocket(request, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket webSocket, Response response) {
                webSocket.send(startPayload(taskId, config));
            }

            @Override
            public void onMessage(WebSocket webSocket, String text) {
                if (!cancelled.get()) {
                    handleMessage(webSocket, text, taskId, samples, box, done, cancelled);
                }
            }

            @Override
            public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                if (cancelled.get()) {
                    return;
                }
                box.error = t.getMessage() == null ? "阿里 ASR 连接失败" : t.getMessage();
                done.countDown();
            }

            @Override
            public void onClosed(WebSocket webSocket, int code, String reason) {
                done.countDown();
            }
        });
        activeSocket = socket;

        try {
            if (!done.await(ASR_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                cancelled.set(true);
                socket.close(1001, "timeout");
                socket.cancel();
                throw new IOException("阿里 ASR 超时，已重新监听");
            }
            if (box.error != null) {
                throw new IOException(box.error);
            }
            String finalText = box.finalText.toString().trim();
            return finalText.isEmpty() ? box.liveText.trim() : finalText;
        } finally {
            if (activeSocket == socket) {
                activeSocket = null;
            }
        }
    }

    void cancel() {
        WebSocket socket = activeSocket;
        if (socket != null) {
            socket.close(1001, "reset");
            socket.cancel();
        }
    }

    private void handleMessage(WebSocket webSocket, String text, String taskId, short[] samples, ResultBox box, CountDownLatch done, AtomicBoolean cancelled) {
        try {
            JSONObject message = new JSONObject(text);
            JSONObject header = message.optJSONObject("header");
            String event = header == null ? "" : header.optString("event");
            if ("task-started".equals(event)) {
                Thread sender = new Thread(() -> sendAudio(webSocket, taskId, samples, cancelled), "YZYH-asr-audio-sender");
                sender.start();
                return;
            }
            if ("result-generated".equals(event)) {
                JSONObject payload = message.optJSONObject("payload");
                JSONObject output = payload == null ? null : payload.optJSONObject("output");
                JSONObject sentence = output == null ? null : output.optJSONObject("sentence");
                if (sentence != null) {
                    String sentenceText = sentence.optString("text", "");
                    if (!sentenceText.trim().isEmpty()) {
                        box.liveText = sentenceText;
                        if (sentence.optBoolean("sentence_end")) {
                            if (box.finalText.length() > 0) {
                                box.finalText.append('\n');
                            }
                            box.finalText.append(sentenceText);
                        }
                    }
                }
                return;
            }
            if ("task-finished".equals(event)) {
                webSocket.close(1000, "done");
                done.countDown();
                return;
            }
            if ("task-failed".equals(event)) {
                box.error = header == null ? "阿里 ASR 任务失败" : header.optString("error_message", "阿里 ASR 任务失败");
                webSocket.close(1000, "failed");
                done.countDown();
            }
        } catch (JSONException ex) {
            box.error = "阿里 ASR 返回格式异常：" + ex.getMessage();
            done.countDown();
        }
    }

    private void sendAudio(WebSocket webSocket, String taskId, short[] samples, AtomicBoolean cancelled) {
        byte[] pcm = VoiceFeature.toLittleEndianPcm(samples);
        int chunk = 3200;
        for (int offset = 0; offset < pcm.length && !cancelled.get(); offset += chunk) {
            int end = Math.min(offset + chunk, pcm.length);
            webSocket.send(ByteString.of(Arrays.copyOfRange(pcm, offset, end)));
            try {
                Thread.sleep(90);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (!cancelled.get()) {
            webSocket.send(finishPayload(taskId));
        }
    }

    private String startPayload(String taskId, AppSettings.AsrConfig config) {
        try {
            JSONObject root = new JSONObject();
            JSONObject header = new JSONObject();
            header.put("action", "run-task");
            header.put("task_id", taskId);
            header.put("streaming", "duplex");

            JSONObject parameters = new JSONObject();
            parameters.put("sample_rate", config.sampleRate);
            parameters.put("format", config.format);

            JSONObject payload = new JSONObject();
            payload.put("task_group", "audio");
            payload.put("task", "asr");
            payload.put("function", "recognition");
            payload.put("model", config.model);
            payload.put("parameters", parameters);
            payload.put("input", new JSONObject());

            root.put("header", header);
            root.put("payload", payload);
            return root.toString();
        } catch (JSONException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private String finishPayload(String taskId) {
        try {
            JSONObject root = new JSONObject();
            JSONObject header = new JSONObject();
            header.put("action", "finish-task");
            header.put("task_id", taskId);
            header.put("streaming", "duplex");
            JSONObject payload = new JSONObject();
            payload.put("input", new JSONObject());
            root.put("header", header);
            root.put("payload", payload);
            return root.toString();
        } catch (JSONException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static final class ResultBox {
        final StringBuilder finalText = new StringBuilder();
        String liveText = "";
        String error;
    }
}
