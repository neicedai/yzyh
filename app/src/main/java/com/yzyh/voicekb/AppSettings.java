package com.yzyh.voicekb;

import android.content.Context;
import android.content.SharedPreferences;

final class AppSettings {
    static final String PREFS_NAME = "voice_knowledge_settings";
    static final String KEY_VOICE_PROFILE = "voice_profile";
    static final String KEY_VOICE_PROFILES = "voice_profiles";
    static final String KEY_ASR_API_KEY = "asr_api_key";
    static final String KEY_ASR_ENDPOINT = "asr_endpoint";
    static final String KEY_ASR_MODEL = "asr_model";
    static final String KEY_ASR_SAMPLE_RATE = "asr_sample_rate";
    static final String KEY_ASR_FORMAT = "asr_format";
    static final String KEY_TTS_ENDPOINT = "tts_endpoint";
    static final String KEY_TTS_MODEL = "tts_model";
    static final String KEY_TTS_VOICE = "tts_voice";
    static final String KEY_TTS_SPEECH_RATE = "tts_speech_rate";

    static final String DEFAULT_ASR_ENDPOINT = "wss://dashscope.aliyuncs.com/api-ws/v1/inference/";
    static final String DEFAULT_ASR_MODEL = "fun-asr-realtime-2025-11-07";
    static final int DEFAULT_ASR_SAMPLE_RATE = 16000;
    static final String DEFAULT_ASR_FORMAT = "pcm";
    static final String DEFAULT_TTS_ENDPOINT = "https://dashscope.aliyuncs.com/api/v1/services/audio/tts/SpeechSynthesizer";
    static final String DEFAULT_TTS_MODEL = "cosyvoice-v3-flash";
    static final String DEFAULT_TTS_VOICE = "longxiaochun_v3";
    static final float DEFAULT_TTS_SPEECH_RATE = 0.85f;

    private AppSettings() {
    }

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    static AsrConfig loadAsrConfig(Context context) {
        SharedPreferences prefs = prefs(context);
        return new AsrConfig(
                prefs.getString(KEY_ASR_ENDPOINT, DEFAULT_ASR_ENDPOINT),
                prefs.getString(KEY_ASR_MODEL, DEFAULT_ASR_MODEL),
                prefs.getString(KEY_ASR_API_KEY, ""),
                prefs.getInt(KEY_ASR_SAMPLE_RATE, DEFAULT_ASR_SAMPLE_RATE),
                prefs.getString(KEY_ASR_FORMAT, DEFAULT_ASR_FORMAT)
        );
    }

    static void saveAsrApiKey(Context context, String apiKey) {
        prefs(context).edit().putString(KEY_ASR_API_KEY, apiKey == null ? "" : apiKey.trim()).apply();
    }

    static TtsConfig loadTtsConfig(Context context) {
        SharedPreferences prefs = prefs(context);
        String voice = prefs.getString(KEY_TTS_VOICE, DEFAULT_TTS_VOICE);
        if (voice == null || voice.trim().isEmpty()) {
            voice = DEFAULT_TTS_VOICE;
        }
        return new TtsConfig(
                prefs.getString(KEY_TTS_ENDPOINT, DEFAULT_TTS_ENDPOINT),
                prefs.getString(KEY_TTS_MODEL, DEFAULT_TTS_MODEL),
                prefs.getString(KEY_ASR_API_KEY, ""),
                voice,
                clampSpeechRate(prefs.getFloat(KEY_TTS_SPEECH_RATE, DEFAULT_TTS_SPEECH_RATE))
        );
    }

    static void saveTtsVoice(Context context, String voice) {
        prefs(context).edit().putString(KEY_TTS_VOICE, voice == null ? "" : voice.trim()).apply();
    }

    static void saveTtsSpeechRate(Context context, float speechRate) {
        prefs(context).edit().putFloat(KEY_TTS_SPEECH_RATE, clampSpeechRate(speechRate)).apply();
    }

    static float clampSpeechRate(float speechRate) {
        if (speechRate < 0.5f) {
            return 0.5f;
        }
        if (speechRate > 2.0f) {
            return 2.0f;
        }
        return speechRate;
    }

    static void saveVoiceProfile(Context context, float[] feature) {
        prefs(context).edit().putString(KEY_VOICE_PROFILE, VoiceFeature.encode(feature)).apply();
    }

    static void saveVoiceProfiles(Context context, java.util.List<float[]> profiles) {
        prefs(context).edit()
                .putString(KEY_VOICE_PROFILES, VoiceFeature.encodeProfiles(profiles))
                .putString(KEY_VOICE_PROFILE, profiles == null || profiles.isEmpty() ? "" : VoiceFeature.encode(profiles.get(0)))
                .apply();
    }

    static float[] loadVoiceProfile(Context context) {
        return VoiceFeature.decode(prefs(context).getString(KEY_VOICE_PROFILE, null));
    }

    static float[][] loadVoiceProfiles(Context context) {
        SharedPreferences prefs = prefs(context);
        float[][] profiles = VoiceFeature.decodeProfiles(prefs.getString(KEY_VOICE_PROFILES, null));
        if (profiles.length > 0) {
            return profiles;
        }
        float[] legacy = loadVoiceProfile(context);
        if (legacy == null) {
            return new float[0][];
        }
        return new float[][]{legacy};
    }

    static void clearVoiceProfile(Context context) {
        prefs(context).edit().remove(KEY_VOICE_PROFILE).remove(KEY_VOICE_PROFILES).apply();
    }

    static boolean hasAsrApiKey(Context context) {
        String key = loadAsrConfig(context).apiKey;
        return key != null && !key.trim().isEmpty();
    }

    static final class AsrConfig {
        final String endpoint;
        final String model;
        final String apiKey;
        final int sampleRate;
        final String format;

        AsrConfig(String endpoint, String model, String apiKey, int sampleRate, String format) {
            this.endpoint = endpoint;
            this.model = model;
            this.apiKey = apiKey;
            this.sampleRate = sampleRate;
            this.format = format;
        }

        boolean isReady() {
            return endpoint != null && !endpoint.trim().isEmpty()
                    && model != null && !model.trim().isEmpty()
                    && apiKey != null && !apiKey.trim().isEmpty();
        }
    }

    static final class TtsConfig {
        final String endpoint;
        final String model;
        final String apiKey;
        final String voice;
        final float speechRate;

        TtsConfig(String endpoint, String model, String apiKey, String voice, float speechRate) {
            this.endpoint = endpoint;
            this.model = model;
            this.apiKey = apiKey;
            this.voice = voice;
            this.speechRate = speechRate;
        }

        boolean isReady() {
            return endpoint != null && !endpoint.trim().isEmpty()
                    && model != null && !model.trim().isEmpty()
                    && apiKey != null && !apiKey.trim().isEmpty()
                    && voice != null && !voice.trim().isEmpty();
        }
    }

}
