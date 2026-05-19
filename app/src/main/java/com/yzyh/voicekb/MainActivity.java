package com.yzyh.voicekb;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {
    private static final int REQUEST_PERMISSIONS = 2001;

    private KnowledgeBase knowledgeBase;
    private final DashScopeAsrClient asrClient = new DashScopeAsrClient();
    private final DashScopeTtsClient ttsClient = new DashScopeTtsClient();
    private EditText dashscopeKeyInput;
    private EditText queryInput;
    private SeekBar speechRateSeekBar;
    private TextView speechRateLabel;
    private TextView statusView;
    private TextView resultView;
    private Runnable pendingPermissionAction;
    private boolean keyVisible;
    private final BroadcastReceiver serviceStatusReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!VoiceAssistantService.ACTION_STATUS.equals(intent.getAction())) {
                return;
            }
            String status = intent.getStringExtra(VoiceAssistantService.EXTRA_STATUS);
            if (status == null || status.trim().isEmpty()) {
                return;
            }
            updateStatus(status);
            String result = intent.getStringExtra(VoiceAssistantService.EXTRA_RESULT);
            if (result != null && !result.trim().isEmpty()) {
                resultView.setText(result);
                return;
            }
            if (status.contains("失败") || status.startsWith("请先")) {
                resultView.setText(status);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (android.os.Build.VERSION.SDK_INT >= 21) {
            getWindow().setStatusBarColor(Color.parseColor("#0D76E8"));
        }
        knowledgeBase = new KnowledgeBase(this);
        setContentView(buildUi());
        updateReadyStatus();
    }

    @Override
    protected void onStart() {
        super.onStart();
        IntentFilter filter = new IntentFilter(VoiceAssistantService.ACTION_STATUS);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(serviceStatusReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(serviceStatusReceiver, filter);
        }
    }

    @Override
    protected void onStop() {
        unregisterReceiver(serviceStatusReceiver);
        super.onStop();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_PERMISSIONS) {
            return;
        }
        for (int result : grantResults) {
            if (result != PackageManager.PERMISSION_GRANTED) {
                pendingPermissionAction = null;
                toast("缺少权限，不能后台监听或录音。");
                return;
            }
        }
        Runnable action = pendingPermissionAction;
        pendingPermissionAction = null;
        if (action != null) {
            action.run();
        }
    }

    private View buildUi() {
        FrameLayout screen = new FrameLayout(this);
        screen.setBackgroundColor(Color.parseColor("#F4F8FD"));

        ScrollView page = new ScrollView(this);
        page.setFillViewport(true);
        page.setBackgroundColor(Color.parseColor("#F4F8FD"));
        screen.addView(page, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(0, dp(38), 0, dp(20));
        page.addView(root, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        root.addView(buildHeader());

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(18), dp(24), dp(18), 0);
        root.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));

        TextView subtitle = text("别人的声音会被过滤；只有像你的声音，\n才送阿里 ASR 当关键词查询。", 18, Color.parseColor("#4E5969"), false);
        subtitle.setLineSpacing(dp(4), 1.0f);
        content.addView(subtitle);

        AppSettings.AsrConfig asr = AppSettings.loadAsrConfig(this);
        dashscopeKeyInput = buildKeyInput(asr.apiKey);
        content.addView(dashscopeKeyInput.getRootView());
        content.addView(buildSpeechRateControl());

        LinearLayout grid1 = buttonGridRow();
        grid1.addView(actionCard("钥", "保存Key", "#2E86DE", v -> saveConfig()), gridParams(0));
        grid1.addView(actionCard("麦", "录入我的声音", "#0BB8B8", v -> ensurePermissions(this::enrollOwnerVoice)), gridParams(1));
        grid1.addView(actionCard("纹", "清除声纹", "#6377E8", v -> {
            AppSettings.clearVoiceProfile(this);
            updateReadyStatus();
            resultView.setText("");
            toast("已清除本机声纹。");
        }), gridParams(2));
        content.addView(grid1);

        LinearLayout grid2 = buttonGridRow();
        grid2.addView(actionCard("播", "开启后台", "#11BFC4", v -> ensurePermissions(this::startAssistantService)), gridParams(0));
        grid2.addView(actionCard("停", "停止后台", "#2F7FE8", v -> stopAssistantService()), gridParams(1));
        grid2.addView(actionCard("听", "开始识别", "#1976D2", v -> ensurePermissions(this::startAssistantService)), gridParams(2));
        content.addView(grid2);

        queryInput = buildManualInput();
        content.addView(queryInput.getRootView());

        TextView search = gradientCommand("过滤后查找");
        search.setOnClickListener(v -> ensurePermissions(() -> verifyThenAnswer(queryInput.getText().toString())));
        LinearLayout.LayoutParams searchParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(64)
        );
        searchParams.setMargins(0, dp(14), 0, dp(18));
        content.addView(search, searchParams);

        statusView = text("", 16, Color.parseColor("#4E5969"), false);
        statusView.setGravity(Gravity.CENTER_VERTICAL);
        statusView.setPadding(dp(18), 0, dp(18), 0);
        statusView.setBackground(roundRect("#ECF3FA", 18));
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(54)
        );
        content.addView(statusView, statusParams);

        content.addView(buildResultCard());
        return screen;
    }

    private View buildHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(28), dp(26), dp(28), dp(28));
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{Color.parseColor("#1169E8"), Color.parseColor("#1DADEB")}
        );
        bg.setCornerRadii(new float[]{0, 0, 0, 0, 0, 0, dp(34), dp(34)});
        header.setBackground(bg);

        TextView title = text("YZYH 耳机关键词过滤", 30, Color.WHITE, true);
        title.setSingleLine(false);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        TextView shield = text("盾", 22, Color.WHITE, true);
        shield.setGravity(Gravity.CENTER);
        shield.setBackground(roundStroke("#33FFFFFF", "#80FFFFFF", 16, 1));
        header.addView(shield, new LinearLayout.LayoutParams(dp(58), dp(58)));
        return header;
    }

    private EditText buildKeyInput(String value) {
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.HORIZONTAL);
        shell.setGravity(Gravity.CENTER_VERTICAL);
        shell.setPadding(dp(14), 0, dp(14), 0);
        shell.setBackground(roundRect("#FFFFFF", 22));
        shell.setElevation(dp(4));

        TextView icon = text("钥", 23, Color.parseColor("#2375D8"), true);
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(roundRect("#EDF5FF", 18));
        shell.addView(icon, new LinearLayout.LayoutParams(dp(58), dp(58)));

        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(value == null ? "" : value);
        input.setTextSize(18);
        input.setTextColor(Color.parseColor("#1D2129"));
        input.setHint("DashScope ASR API Key");
        input.setHintTextColor(Color.parseColor("#9AA4B2"));
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setBackgroundColor(Color.TRANSPARENT);
        LinearLayout.LayoutParams inputParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        inputParams.setMargins(dp(14), 0, dp(10), 0);
        shell.addView(input, inputParams);

        TextView eye = text("显", 18, Color.parseColor("#687385"), true);
        eye.setGravity(Gravity.CENTER);
        eye.setOnClickListener(v -> {
            keyVisible = !keyVisible;
            input.setInputType(keyVisible
                    ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    : InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
            input.setSelection(input.getText().length());
            eye.setText(keyVisible ? "隐" : "显");
        });
        shell.addView(eye, new LinearLayout.LayoutParams(dp(42), dp(58)));

        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(78)
        );
        params.setMargins(0, dp(28), 0, dp(14));
        shell.setLayoutParams(params);
        return input;
    }

    private EditText buildPlainInput(String hint, String value, boolean password) {
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.HORIZONTAL);
        shell.setGravity(Gravity.CENTER_VERTICAL);
        shell.setPadding(dp(18), 0, dp(18), 0);
        shell.setBackground(roundRect("#FFFFFF", 18));
        shell.setElevation(dp(3));

        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setText(value == null ? "" : value);
        input.setTextSize(16);
        input.setTextColor(Color.parseColor("#1D2129"));
        input.setHint(hint);
        input.setHintTextColor(Color.parseColor("#9AA4B2"));
        input.setInputType(password
                ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD
                : InputType.TYPE_CLASS_TEXT);
        input.setBackgroundColor(Color.TRANSPARENT);
        shell.addView(input, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1));

        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(54)
        );
        params.setMargins(0, dp(10), 0, 0);
        shell.setLayoutParams(params);
        return input;
    }

    private View buildSpeechRateControl() {
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setPadding(dp(18), dp(12), dp(18), dp(12));
        shell.setBackground(roundRect("#FFFFFF", 18));

        speechRateLabel = text("", 16, Color.parseColor("#4E5969"), true);
        shell.addView(speechRateLabel);

        speechRateSeekBar = new SeekBar(this);
        speechRateSeekBar.setMax(150);
        float rate = AppSettings.loadTtsConfig(this).speechRate;
        speechRateSeekBar.setProgress(Math.round((rate - 0.5f) * 100));
        speechRateSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                updateSpeechRateLabel(currentSpeechRate());
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                AppSettings.saveTtsSpeechRate(MainActivity.this, currentSpeechRate());
                updateReadyStatus();
            }
        });
        shell.addView(speechRateSeekBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        updateSpeechRateLabel(rate);

        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        params.setMargins(0, dp(12), 0, 0);
        shell.setLayoutParams(params);
        return shell;
    }

    private float currentSpeechRate() {
        if (speechRateSeekBar == null) {
            return AppSettings.DEFAULT_TTS_SPEECH_RATE;
        }
        return AppSettings.clampSpeechRate(0.5f + speechRateSeekBar.getProgress() / 100f);
    }

    private void updateSpeechRateLabel(float rate) {
        if (speechRateLabel != null) {
            speechRateLabel.setText("朗读速度：" + String.format(Locale.CHINA, "%.2fx", rate));
        }
    }

    private EditText buildManualInput() {
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.HORIZONTAL);
        shell.setGravity(Gravity.CENTER_VERTICAL);
        shell.setPadding(dp(18), 0, dp(18), 0);
        shell.setBackground(roundRect("#FFFFFF", 18));
        shell.setElevation(dp(3));

        TextView pen = text("笔", 24, Color.parseColor("#64819F"), true);
        pen.setGravity(Gravity.CENTER);
        shell.addView(pen, new LinearLayout.LayoutParams(dp(42), dp(58)));

        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setTextSize(18);
        input.setHint("手动关键词");
        input.setHintTextColor(Color.parseColor("#9AA4B2"));
        input.setTextColor(Color.parseColor("#1D2129"));
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setBackgroundColor(Color.TRANSPARENT);
        shell.addView(input, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(70)
        );
        params.setMargins(0, dp(18), 0, 0);
        shell.setLayoutParams(params);
        return input;
    }

    private View actionCard(String iconText, String label, String iconColor, View.OnClickListener listener) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER);
        card.setPadding(dp(8), dp(14), dp(8), dp(12));
        card.setBackground(roundRect("#FFFFFF", 18));
        card.setElevation(dp(4));
        card.setOnClickListener(listener);

        TextView icon = text(iconText, 18, Color.parseColor(iconColor), true);
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(roundRect(alphaColor(iconColor, 0.16f), 22));
        card.addView(icon, new LinearLayout.LayoutParams(dp(42), dp(42)));

        TextView text = text(label, 17, Color.parseColor("#1D2129"), true);
        text.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams textParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        textParams.setMargins(0, dp(10), 0, 0);
        card.addView(text, textParams);
        return card;
    }

    private LinearLayout buttonGridRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(128)
        );
        params.setMargins(0, dp(14), 0, 0);
        row.setLayoutParams(params);
        return row;
    }

    private LinearLayout.LayoutParams gridParams(int index) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1);
        params.setMargins(index == 0 ? 0 : dp(6), 0, index == 2 ? 0 : dp(6), 0);
        return params;
    }

    private TextView gradientCommand(String label) {
        TextView button = text("⌕   " + label, 22, Color.WHITE, true);
        button.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{Color.parseColor("#3979F4"), Color.parseColor("#08BBC5")}
        );
        bg.setCornerRadius(dp(18));
        button.setBackground(bg);
        button.setElevation(dp(5));
        return button;
    }

    private View buildResultCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(22), dp(20), dp(22), dp(22));
        card.setBackground(roundRect("#FFFFFF", 22));
        card.setElevation(dp(4));

        TextView heading = text("查询结果", 19, Color.parseColor("#0F63CE"), true);
        card.addView(heading);

        resultView = text("查找到的内容会显示在这里，并通过耳机朗读。", 18, Color.parseColor("#1D2129"), false);
        resultView.setLineSpacing(dp(7), 1.05f);
        LinearLayout.LayoutParams resultParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        resultParams.setMargins(0, dp(16), 0, 0);
        card.addView(resultView, resultParams);

        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        params.setMargins(0, dp(22), 0, 0);
        card.setLayoutParams(params);
        return card;
    }

    private void ensurePermissions(Runnable action) {
        List<String> permissions = new ArrayList<>();
        if (android.os.Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.RECORD_AUDIO);
        }
        if (android.os.Build.VERSION.SDK_INT >= 31
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!permissions.isEmpty()) {
            pendingPermissionAction = action;
            requestPermissions(permissions.toArray(new String[0]), REQUEST_PERMISSIONS);
            return;
        }
        action.run();
    }

    private void saveConfig() {
        AppSettings.saveAsrApiKey(this, dashscopeKeyInput.getText().toString());
        AppSettings.saveTtsSpeechRate(this, currentSpeechRate());
        updateReadyStatus();
        toast("ASR Key 和朗读速度已保存。");
    }

    private void enrollOwnerVoice() {
        saveConfig();
        runAsync("准备录入 3 组声音。请戴同一副蓝牙耳机，用平时说关键词的方式说话。", () -> {
            List<float[]> profiles = new ArrayList<>();
            for (int i = 1; i <= 3; i++) {
                int index = i;
                runOnUiThread(() -> resultView.setText("第 " + index + " 组录音：请自然说关键词或短句 4 秒。"));
                Thread.sleep(900);
                short[] samples = VoiceFeature.recordPcmSeconds(4);
                float[] feature = VoiceFeature.extract(samples);
                if (feature == null) {
                    throw new IOException("第 " + i + " 组声音太小或太短，请安静一点、靠近麦克风后重新录入。");
                }
                profiles.add(feature);
            }
            AppSettings.saveVoiceProfiles(this, profiles);
            return "你的声音已录入 3 组本机模板。后台会用系统本机声纹过滤旁边人的声音。";
        });
    }

    private void recognizeOnce() {
        saveConfig();
        if (!validateReady()) {
            return;
        }
        runAsync("正在识别：请直接说关键词；如果不像你的声音，本次会被丢弃。", () -> {
            short[] samples = VoiceFeature.recordPcmSeconds(4);
            float[][] profiles = AppSettings.loadVoiceProfiles(this);
            float[] feature = VoiceFeature.extract(samples);
            double similarity = VoiceFeature.maxSimilarity(profiles, feature);
            if (!VoiceFeature.matchesOwner(profiles, feature)) {
                return "声音不像本人，已丢弃。相似度 " + formatPercent(similarity);
            }
            runOnUiThread(() -> resultView.setText("正在识别关键词..."));
            String query = asrClient.recognize(samples, AppSettings.loadAsrConfig(this));
            return answerText(query, similarity);
        });
    }

    private void verifyThenAnswer(String query) {
        saveConfig();
        if (!validateReady()) {
            return;
        }
        runAsync("正在识别：请说 3 秒本人声音；通过后查询手动关键词。", () -> {
            short[] samples = VoiceFeature.recordPcmSeconds(3);
            float[][] profiles = AppSettings.loadVoiceProfiles(this);
            float[] feature = VoiceFeature.extract(samples);
            double similarity = VoiceFeature.maxSimilarity(profiles, feature);
            if (!VoiceFeature.matchesOwner(profiles, feature)) {
                return "声音不像本人，查询已拦截。相似度 " + formatPercent(similarity);
            }
            return answerText(query, similarity);
        });
    }

    private String answerText(String query, double similarity) throws Exception {
        String trimmed = query == null ? "" : query.trim();
        if (trimmed.isEmpty()) {
            return "没有听到关键词。相似度 " + formatPercent(similarity);
        }
        KnowledgeBase.SearchResult found = knowledgeBase.findBest(trimmed);
        if (found == null) {
            String answer = "关键词：" + trimmed + "\n相似度：" + formatPercent(similarity) + "\n\n没有找到相关内容。";
            runOnUiThread(() -> resultView.setText(answer));
            try {
                ttsClient.speak(this, "没有找到" + trimmed + "相关内容。", AppSettings.loadTtsConfig(this));
            } catch (Exception ex) {
                String message = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                return answer + "\n\n朗读出错：" + message;
            }
            return answer;
        }
        String answer = "关键词：" + trimmed + "\n相似度：" + formatPercent(similarity) + "\n\n" + found.text;
        runOnUiThread(() -> resultView.setText(answer));
        try {
            ttsClient.speak(this, found.text, AppSettings.loadTtsConfig(this));
        } catch (Exception ex) {
            String message = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            return answer + "\n\n朗读出错：" + message;
        }
        return answer;
    }

    private void startAssistantService() {
        saveConfig();
        if (!validateReady()) {
            return;
        }
        Intent intent = new Intent(this, VoiceAssistantService.class);
        intent.setAction(VoiceAssistantService.ACTION_START);
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                startForegroundService(intent);
            } else {
                startService(intent);
            }
        } catch (RuntimeException ex) {
            String message = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            updateStatus("后台启动失败：" + message);
            resultView.setText("后台启动失败：" + message);
            return;
        }
        updateStatus("后台服务正在启动，请看通知栏状态。");
        resultView.setText("后台服务正在启动。\n请保持本页面打开几秒，看到通知栏显示“正在识别：监听本人关键词”后再锁屏或切后台。");
        requestIgnoreBatteryOptimizations();
    }

    private void requestIgnoreBatteryOptimizations() {
        if (android.os.Build.VERSION.SDK_INT < 23) {
            return;
        }
        PowerManager manager = (PowerManager) getSystemService(POWER_SERVICE);
        if (manager == null || manager.isIgnoringBatteryOptimizations(getPackageName())) {
            return;
        }
        try {
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (RuntimeException ignored) {
        }
    }

    private void stopAssistantService() {
        Intent intent = new Intent(this, VoiceAssistantService.class);
        intent.setAction(VoiceAssistantService.ACTION_STOP);
        startService(intent);
        updateStatus("已请求停止后台监听。");
    }

    private boolean validateReady() {
        if (!AppSettings.hasAsrApiKey(this)) {
            updateStatus("请先保存 DashScope ASR API Key。");
            return false;
        }
        if (AppSettings.loadVoiceProfiles(this).length == 0) {
            updateStatus("请先录入你的声音。");
            return false;
        }
        if (!AppSettings.loadTtsConfig(this).isReady()) {
            updateStatus("请先保存 DashScope ASR API Key。");
            return false;
        }
        return true;
    }

    private void runAsync(String status, Worker worker) {
        updateStatus(status);
        resultView.setText(status);
        new Thread(() -> {
            String result;
            try {
                result = worker.run();
            } catch (Exception ex) {
                result = ex.getMessage() == null ? "操作失败。" : ex.getMessage();
            }
            String finalResult = result;
            runOnUiThread(() -> {
                resultView.setText(finalResult);
                updateReadyStatus();
            });
        }).start();
    }

    private void updateReadyStatus() {
        String asr = AppSettings.hasAsrApiKey(this) ? "ASR Key 已保存" : "未保存 ASR Key";
        String tts = "CosyVoice 龙小淳；语速 " + String.format(Locale.CHINA, "%.2fx", AppSettings.loadTtsConfig(this).speechRate);
        int profileCount = AppSettings.loadVoiceProfiles(this).length;
        String voice = profileCount > 0 ? "本人声音模板" + profileCount + "组" : "未录入本人声音";
        updateStatus("已载入 " + knowledgeBase.size() + " 条知识；" + asr + "；" + tts + "；" + voice + "。");
    }

    private String formatPercent(double value) {
        return String.format(Locale.CHINA, "%.0f%%", value * 100);
    }

    private void updateStatus(String value) {
        if (statusView != null) {
            statusView.setText("i   " + value);
        }
    }

    private TextView text(String value, int sp, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(sp);
        view.setTextColor(color);
        if (bold) {
            view.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return view;
    }

    private GradientDrawable roundRect(String color, int radiusDp) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(Color.parseColor(color));
        drawable.setCornerRadius(dp(radiusDp));
        return drawable;
    }

    private GradientDrawable roundStroke(String color, String strokeColor, int radiusDp, int strokeDp) {
        GradientDrawable drawable = roundRect(color, radiusDp);
        drawable.setStroke(dp(strokeDp), Color.parseColor(strokeColor));
        return drawable;
    }

    private String alphaColor(String hex, float alpha) {
        int color = Color.parseColor(hex);
        int a = Math.round(255 * alpha);
        return String.format(Locale.US, "#%02X%06X", a, color & 0xFFFFFF);
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private interface Worker {
        String run() throws Exception;
    }
}
