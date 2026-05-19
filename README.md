# YZYH 知识朗读 APK

这是一个 Android 小应用：把 `app/src/main/assets/knowledge.txt` 作为知识库，后台通过耳机麦克风监听自然语音，先过滤是不是本人的声音，再用阿里 DashScope 实时 ASR 识别关键词，匹配知识库内容后调用阿里 CosyVoice 朗读。

## 使用顺序

1. 第一次打开 App，填写并保存 DashScope API Key。
2. 戴上实际要用的蓝牙耳机，点“录入我的声音”，按提示录 3 组声音；每组用平时说关键词的方式说 4 秒。
3. 点“开启后台”，App 会以前台服务形式在后台运行。
4. 后台会持续录短音频片段，先用多模板声纹判断这段声音像不像你。
5. 不像你的声音会直接丢弃，不会送去关键词搜索。
6. 像你的声音才会送阿里 DashScope 实时 ASR，匹配知识库内容后调用 CosyVoice 朗读。
7. 查到内容后会持续朗读该内容；如果你又开始说新的关键词，会停止旧内容并重新查询。

## TTS 配置

当前 TTS 不需要你填写角色 ID 或复刻音色 ID。

阿里官方文档里 `cosyvoice-v3.5-flash` 没有系统预置音色，需要复刻/定制音色 ID；所以这里改用支持官方预置音色的 `cosyvoice-v3-flash`，默认音色是 `longxiaochun_v3`（龙小淳）。代码内部仍然会传 `voice` 参数，但这个值是官方预置音色，不是你要手工填的角色 ID。

```text
endpoint: https://dashscope.aliyuncs.com/api/v1/services/audio/tts/SpeechSynthesizer
model: cosyvoice-v3-flash
voice: longxiaochun_v3
format: mp3
sample_rate: 24000
```

## ASR 配置

当前阿里实时 ASR 参数来自“滑稽戏”项目设置：

```text
endpoint: wss://dashscope.aliyuncs.com/api-ws/v1/inference/
model: fun-asr-realtime-2025-11-07
sample_rate: 16000
format: pcm
```

## 声音过滤说明

这里的“声纹”不是开门仪式，而是环境过滤：主要目的是避免旁边人或耳麦漏进来的声音触发关键词查询。

当前本机过滤比上一版更细：录入 3 组模板，提取 Mel 频带统计、音高、过零率、频谱重心、rolloff、能量等特征；验证时取多模板最高相似度。换耳机、换环境后建议重新录入。

阿里官方 `SpeakerVerification` 挑战数字更适合登录门禁，但不适合这个耳机场景，因为它会要求每次先说 8 位数字。当前后台自然关键词过滤使用本机声纹特征；语音转文字使用阿里 DashScope WebSocket，不调用 Google/系统语音识别。

## 重新打包

```powershell
.\gradlew.bat assembleDebug
```

生成文件：

```text
app\build\outputs\apk\debug\app-debug.apk
```

当前会复制一份到：

```text
YZYH-knowledge-debug.apk
```

## 安装到手机

手机打开 USB 调试后连接电脑，再执行：

```powershell
C:\Users\NEO\AppData\Local\Android\Sdk\platform-tools\adb.exe install -r YZYH-knowledge-debug.apk
```
