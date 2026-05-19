package com.yzyh.voicekb;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class VoiceFeature {
    static final int SAMPLE_RATE = 16000;
    static final int MFCC_COUNT = 16;
    static final int MEL_BAND_COUNT = 24;
    static final int FEATURE_COUNT = MFCC_COUNT * 2 + 10;
    static final double MATCH_THRESHOLD = 0.91;
    private static final double SECONDARY_MATCH_THRESHOLD = 0.86;
    private static final double AVERAGE_MATCH_THRESHOLD = 0.84;

    private VoiceFeature() {
    }

    static short[] recordPcmSeconds(int seconds) {
        int minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
        );
        if (minBuffer <= 0) {
            throw new RuntimeException("设备不支持 16k 单声道录音");
        }

        int totalSamples = SAMPLE_RATE * seconds;
        int bufferSize = Math.max(minBuffer, SAMPLE_RATE);
        short[] samples = new short[totalSamples];
        short[] buffer = new short[bufferSize / 2];
        AudioRecord recorder = new AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
        );
        if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
            recorder.release();
            throw new RuntimeException("录音器初始化失败");
        }

        int offset = 0;
        try {
            recorder.startRecording();
            while (offset < totalSamples) {
                int read = recorder.read(buffer, 0, Math.min(buffer.length, totalSamples - offset));
                if (read > 0) {
                    System.arraycopy(buffer, 0, samples, offset, read);
                    offset += read;
                }
            }
        } finally {
            try {
                recorder.stop();
            } catch (IllegalStateException ignored) {
            }
            recorder.release();
        }
        return samples;
    }

    static byte[] toLittleEndianPcm(short[] samples) {
        byte[] bytes = new byte[samples.length * 2];
        for (int i = 0; i < samples.length; i++) {
            bytes[i * 2] = (byte) (samples[i] & 0xff);
            bytes[i * 2 + 1] = (byte) ((samples[i] >> 8) & 0xff);
        }
        return bytes;
    }

    static float[] extract(short[] samples) {
        int frameSize = 512;
        int hop = 256;
        double[][] mel = melBands();
        List<double[]> frameFeatures = new ArrayList<>();

        for (int start = 0; start + frameSize <= samples.length; start += hop) {
            double rms = frameRms(samples, start, frameSize);
            if (rms < 450) {
                continue;
            }

            double[] logs = new double[MEL_BAND_COUNT];
            double totalEnergy = 0;
            for (int i = 0; i < MEL_BAND_COUNT; i++) {
                double energy = 0.5 * goertzel(samples, start, frameSize, mel[i][0])
                        + goertzel(samples, start, frameSize, mel[i][1])
                        + 0.5 * goertzel(samples, start, frameSize, mel[i][2]);
                logs[i] = Math.log(Math.max(energy, 1.0));
                totalEnergy += energy;
            }

            double[] coeffs = dct(logs, MFCC_COUNT);
            double[] frame = new double[MFCC_COUNT + 5];
            System.arraycopy(coeffs, 0, frame, 0, MFCC_COUNT);
            frame[MFCC_COUNT] = estimatePitch(samples, start, frameSize) / 350.0;
            frame[MFCC_COUNT + 1] = zeroCrossingRate(samples, start, frameSize);
            frame[MFCC_COUNT + 2] = spectralCentroid(logs, mel) / 4000.0;
            frame[MFCC_COUNT + 3] = spectralRolloff(logs, mel) / 6000.0;
            frame[MFCC_COUNT + 4] = Math.log(rms + 1.0) / 10.0 + Math.log(totalEnergy + 1.0) / 40.0;
            frameFeatures.add(frame);
        }

        if (frameFeatures.size() < 12) {
            return null;
        }

        int baseCount = MFCC_COUNT + 5;
        double[] mean = new double[baseCount];
        for (double[] frame : frameFeatures) {
            for (int i = 0; i < baseCount; i++) {
                mean[i] += frame[i];
            }
        }
        for (int i = 0; i < baseCount; i++) {
            mean[i] /= frameFeatures.size();
        }

        double[] std = new double[baseCount];
        for (double[] frame : frameFeatures) {
            for (int i = 0; i < baseCount; i++) {
                double diff = frame[i] - mean[i];
                std[i] += diff * diff;
            }
        }
        for (int i = 0; i < baseCount; i++) {
            std[i] = Math.sqrt(std[i] / frameFeatures.size());
        }

        float[] feature = new float[FEATURE_COUNT];
        int out = 0;
        for (int i = 0; i < MFCC_COUNT; i++) {
            feature[out++] = (float) (mean[i] / 12.0);
        }
        for (int i = 0; i < MFCC_COUNT; i++) {
            feature[out++] = (float) (std[i] / 8.0);
        }
        for (int i = MFCC_COUNT; i < baseCount; i++) {
            feature[out++] = (float) mean[i];
            feature[out++] = (float) std[i];
        }
        return l2Normalize(feature);
    }

    static double similarity(float[] a, float[] b) {
        if (a == null || b == null) {
            return 0;
        }
        double dot = 0;
        double normA = 0;
        double normB = 0;
        for (int i = 0; i < Math.min(a.length, b.length); i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        if (normA == 0 || normB == 0) {
            return 0;
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    static double maxSimilarity(float[][] profiles, float[] candidate) {
        if (profiles == null || candidate == null) {
            return 0;
        }
        double best = 0;
        for (float[] profile : profiles) {
            best = Math.max(best, similarity(profile, candidate));
        }
        return best;
    }

    static boolean matchesOwner(float[][] profiles, float[] candidate) {
        if (profiles == null || profiles.length == 0 || candidate == null) {
            return false;
        }
        double best = 0;
        double second = 0;
        double sum = 0;
        int count = 0;
        for (float[] profile : profiles) {
            double score = similarity(profile, candidate);
            if (score > best) {
                second = best;
                best = score;
            } else if (score > second) {
                second = score;
            }
            sum += score;
            count++;
        }
        double average = count == 0 ? 0 : sum / count;
        if (profiles.length == 1) {
            return best >= MATCH_THRESHOLD;
        }
        return best >= MATCH_THRESHOLD
                && (second >= SECONDARY_MATCH_THRESHOLD || average >= AVERAGE_MATCH_THRESHOLD);
    }

    static String encode(float[] feature) {
        if (feature == null) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < feature.length; i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append(String.format(Locale.US, "%.8f", feature[i]));
        }
        return builder.toString();
    }

    static String encodeProfiles(List<float[]> profiles) {
        StringBuilder builder = new StringBuilder();
        for (float[] profile : profiles) {
            if (profile == null) {
                continue;
            }
            if (builder.length() > 0) {
                builder.append(';');
            }
            builder.append(encode(profile));
        }
        return builder.toString();
    }

    static float[] decode(String encoded) {
        if (encoded == null || encoded.trim().isEmpty()) {
            return null;
        }
        String[] parts = encoded.split(",");
        if (parts.length != FEATURE_COUNT && parts.length != 14) {
            return null;
        }
        float[] feature = new float[parts.length];
        try {
            for (int i = 0; i < parts.length; i++) {
                feature[i] = Float.parseFloat(parts[i]);
            }
            return feature;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    static float[][] decodeProfiles(String encoded) {
        if (encoded == null || encoded.trim().isEmpty()) {
            return new float[0][];
        }
        String[] rows = encoded.split(";");
        List<float[]> profiles = new ArrayList<>();
        for (String row : rows) {
            float[] profile = decode(row);
            if (profile != null) {
                profiles.add(profile);
            }
        }
        return profiles.toArray(new float[0][]);
    }

    private static float[] l2Normalize(float[] feature) {
        double norm = 0;
        for (float value : feature) {
            norm += value * value;
        }
        norm = Math.sqrt(norm);
        if (norm == 0) {
            return null;
        }
        for (int i = 0; i < feature.length; i++) {
            feature[i] /= norm;
        }
        return feature;
    }

    private static double[][] melBands() {
        double lowMel = hzToMel(80);
        double highMel = hzToMel(7600);
        double[][] bands = new double[MEL_BAND_COUNT][3];
        for (int i = 0; i < MEL_BAND_COUNT; i++) {
            double left = melToHz(lowMel + (highMel - lowMel) * i / (MEL_BAND_COUNT + 1));
            double center = melToHz(lowMel + (highMel - lowMel) * (i + 1) / (MEL_BAND_COUNT + 1));
            double right = melToHz(lowMel + (highMel - lowMel) * (i + 2) / (MEL_BAND_COUNT + 1));
            bands[i][0] = left;
            bands[i][1] = center;
            bands[i][2] = right;
        }
        return bands;
    }

    private static double hzToMel(double hz) {
        return 2595.0 * Math.log10(1.0 + hz / 700.0);
    }

    private static double melToHz(double mel) {
        return 700.0 * (Math.pow(10.0, mel / 2595.0) - 1.0);
    }

    private static double[] dct(double[] values, int count) {
        double[] out = new double[count];
        int n = values.length;
        for (int k = 0; k < count; k++) {
            double sum = 0;
            for (int i = 0; i < n; i++) {
                sum += values[i] * Math.cos(Math.PI * k * (i + 0.5) / n);
            }
            out[k] = sum;
        }
        return out;
    }

    private static double frameRms(short[] samples, int start, int length) {
        double sum = 0;
        for (int i = 0; i < length; i++) {
            double value = samples[start + i];
            sum += value * value;
        }
        return Math.sqrt(sum / length);
    }

    private static double goertzel(short[] samples, int start, int length, double targetFrequency) {
        double k = 0.5 + ((double) length * targetFrequency / SAMPLE_RATE);
        double omega = 2.0 * Math.PI * k / length;
        double coeff = 2.0 * Math.cos(omega);
        double q0 = 0;
        double q1 = 0;
        double q2 = 0;

        for (int i = 0; i < length; i++) {
            double window = 0.54 - 0.46 * Math.cos(2.0 * Math.PI * i / (length - 1));
            q0 = coeff * q1 - q2 + samples[start + i] * window;
            q2 = q1;
            q1 = q0;
        }
        return q1 * q1 + q2 * q2 - coeff * q1 * q2;
    }

    private static double estimatePitch(short[] samples, int start, int length) {
        int minLag = SAMPLE_RATE / 350;
        int maxLag = SAMPLE_RATE / 70;
        double bestCorr = 0;
        int bestLag = 0;

        for (int lag = minLag; lag <= maxLag; lag++) {
            double corr = 0;
            for (int i = 0; i + lag < length; i++) {
                corr += samples[start + i] * samples[start + i + lag];
            }
            if (corr > bestCorr) {
                bestCorr = corr;
                bestLag = lag;
            }
        }
        if (bestLag == 0) {
            return 0;
        }
        return (double) SAMPLE_RATE / bestLag;
    }

    private static double zeroCrossingRate(short[] samples, int start, int length) {
        int crossings = 0;
        for (int i = 1; i < length; i++) {
            short a = samples[start + i - 1];
            short b = samples[start + i];
            if ((a < 0 && b >= 0) || (a >= 0 && b < 0)) {
                crossings++;
            }
        }
        return (double) crossings / length;
    }

    private static double spectralCentroid(double[] logs, double[][] mel) {
        double weighted = 0;
        double total = 0;
        for (int i = 0; i < logs.length; i++) {
            double energy = Math.exp(logs[i]);
            weighted += energy * mel[i][1];
            total += energy;
        }
        return total == 0 ? 0 : weighted / total;
    }

    private static double spectralRolloff(double[] logs, double[][] mel) {
        double total = 0;
        for (double log : logs) {
            total += Math.exp(log);
        }
        double threshold = total * 0.85;
        double cumulative = 0;
        for (int i = 0; i < logs.length; i++) {
            cumulative += Math.exp(logs[i]);
            if (cumulative >= threshold) {
                return mel[i][1];
            }
        }
        return mel[logs.length - 1][1];
    }
}
