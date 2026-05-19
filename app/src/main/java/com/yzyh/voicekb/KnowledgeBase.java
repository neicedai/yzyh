package com.yzyh.voicekb;

import android.content.Context;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

final class KnowledgeBase {
    private final List<Entry> entries = new ArrayList<>();

    KnowledgeBase(Context context) {
        load(context);
    }

    int size() {
        return entries.size();
    }

    SearchResult findBest(String query) {
        String normalizedQuery = normalize(query);
        Set<String> queryParts = queryParts(normalizedQuery);
        SearchResult best = null;

        for (Entry entry : entries) {
            String normalizedSection = normalize(entry.matchText);
            int score = score(normalizedQuery, queryParts, normalizedSection);
            if (score > 0 && entry.group) {
                score += 12;
            }
            if (score > 0 && (best == null || score > best.score || shouldReplaceTie(entry, best))) {
                best = new SearchResult(entry.text, score, entry.group);
            }
        }
        return best;
    }

    private void load(Context context) {
        List<String> lines = new ArrayList<>();
        try (InputStream stream = context.getAssets().open("knowledge.txt");
             BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) {
                    lines.add(trimmed);
                }
            }
        } catch (IOException ex) {
            entries.add(new Entry("知识库读取失败：" + ex.getMessage(), "知识库读取失败", false));
            return;
        }

        for (int i = 0; i < lines.size(); i++) {
            String current = lines.get(i);
            if (isMajorHeading(current)) {
                StringBuilder section = new StringBuilder(current);
                for (int j = i + 1; j < lines.size() && !isMajorHeading(lines.get(j)); j++) {
                    section.append("\n").append(lines.get(j));
                }
                entries.add(new Entry(section.toString(), current, true));
            } else {
                entries.add(new Entry(current, current, false));
            }
        }
    }

    private boolean isMajorHeading(String line) {
        if (line.startsWith("《") || line.startsWith("*")) {
            return true;
        }
        return line.matches("^[一二三四五六七八九十]+[，、：:].*")
                || line.matches("^二十[一二三四五六七八九十]?[，、：:].*");
    }

    private int score(String query, Set<String> parts, String text) {
        int score = 0;
        if (query.length() >= 2 && text.contains(query)) {
            score += 300 + query.length() * 8;
        }
        int longest = longestCommonSubstringLength(query, text);
        if (longest >= 4) {
            score += longest * longest * 5;
        } else if (query.length() >= 4) {
            return 0;
        }
        if (query.length() >= 6 && text.contains(query.substring(0, 6))) {
            score += 90;
        }
        if (query.length() >= 8 && text.contains(query.substring(0, 8))) {
            score += 140;
        }
        for (String part : parts) {
            if (text.contains(part)) {
                score += part.length() * part.length();
            }
        }
        score -= Math.min(80, text.length() / 10);
        return score;
    }

    private int longestCommonSubstringLength(String a, String b) {
        int best = 0;
        for (int i = 0; i < a.length(); i++) {
            for (int j = i + 1; j <= a.length(); j++) {
                int len = j - i;
                if (len <= best) {
                    continue;
                }
                if (b.contains(a.substring(i, j))) {
                    best = len;
                }
            }
        }
        return best;
    }

    private boolean shouldReplaceTie(Entry candidate, SearchResult best) {
        if (candidate.group != best.group) {
            return candidate.group;
        }
        return candidate.text.length() < best.text.length();
    }

    private Set<String> queryParts(String query) {
        Set<String> parts = new HashSet<>();
        String cleaned = query
                .replace("请问", "")
                .replace("什么是", "")
                .replace("是什么", "")
                .replace("内容", "")
                .replace("规定", "")
                .replace("一下", "")
                .replace("的", "")
                .replace("了", "");

        if (cleaned.length() >= 2) {
            parts.add(cleaned);
        }
        for (int len = Math.min(8, cleaned.length()); len >= 4; len--) {
            for (int i = 0; i + len <= cleaned.length(); i++) {
                parts.add(cleaned.substring(i, i + len));
            }
        }
        return parts;
    }

    private String normalize(String value) {
        return value == null
                ? ""
                : value.toLowerCase(Locale.CHINA)
                .replace("0", "零")
                .replace("1", "一")
                .replace("2", "二")
                .replace("3", "三")
                .replace("4", "四")
                .replace("5", "五")
                .replace("6", "六")
                .replace("7", "七")
                .replace("8", "八")
                .replace("9", "九")
                .replaceAll("[\\s\\p{Punct}，。、“”‘’：；！？（）《》【】]", "");
    }

    static final class SearchResult {
        final String text;
        final int score;
        final boolean group;

        SearchResult(String text, int score, boolean group) {
            this.text = text;
            this.score = score;
            this.group = group;
        }
    }

    private static final class Entry {
        final String text;
        final String matchText;
        final boolean group;

        Entry(String text, String matchText, boolean group) {
            this.text = text;
            this.matchText = matchText;
            this.group = group;
        }
    }
}
