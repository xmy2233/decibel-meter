# 分贝仪 · DecibelMeter

适配 **REDMI K90 Max / 澎湃OS 4.0.6.0（Android 17）** 的原生 Android 声级计（分贝仪）。
支持 IEC 61672-1 A 计权、Z 线性、Fast/Slow、Peak/Leq、同步录音、手机自身声音分离（软件 AEC）、波形回放与批量导出。

> 纯 Java + 原生控件，无第三方依赖；minSdk 26 / targetSdk 33 / compileSdk 35。

## 功能

- **测量**：A 计权 / Z 线性（按实际采样率运行时生成 biquad 系数）、Fast 125 ms / Slow 1 s、Peak 保持、Leq、MAX / MIN / AVG、过载提示
- **校准**：94 dB @ 1 kHz 一键校准 + ±1 dB 微调；设置页可查看偏移与 dBFS
- **默认同步录音**：点「开始测量」即录制 16-bit mono PCM WAV（48 kHz 优先，回退 44.1 kHz / 16 kHz）；每 ~2 s 回填文件头，进程被杀后的半成品下次扫描自动修复（补头 + 补时间戳）
- **时间戳**（供离线分析，不影响播放）：文件名毫秒时间戳 + RIFF `LIST/INFO`（`ICRD`/`ISFT`）+ 尾部 `tstm` 锚点 chunk；优先使用 `AudioRecord.getTimestamp()` 硬件帧时钟（毫秒级），不支持时回退写入时刻锚点
- **手机自身声音分离**：通过 `MediaProjection` 捕获手机播放音频作参考，NLMS 自适应滤波抵消扬声器回声；分贝读数与录音均使用抵消后的信号
- **录音管理**：波形播放器（进度、跳转、暂停）、多选批量删除、一键导出全部到公共 `Music/DecibelMeter/`（Android 10+ 走 MediaStore，无需存储权限）
- **稳定性**：`FOREGROUND_SERVICE_TYPE_MICROPHONE` 前台服务、音频源自动降级（`VOICE_COMMUNICATION` → `UNPROCESSED` → `VOICE_RECOGNITION` → `MIC`）、全零输入检测、内置音频诊断

## 下载与安装

- 成品 APK 见 [Releases](../../releases)。
- 同签名版本可直接覆盖安装；若从 v1.0.0 升级需先卸载。
- 首次点「开始测量」会请求系统**屏幕共享**授权（软件 AEC 用），请选择 **「共享整个屏幕」** 再点下一步。
- 建议在澎湃OS 应用信息里把省电策略设为「无限制」，避免后台录音被系统中断。

## 使用提示

- 默认偏移按 MEMS 麦克风典型灵敏度估算，未校准的读数只能当参考；需要可信数值请用 94 dB @ 1 kHz 声校准器在校准页做一次校准。
- 手机麦克风不是计量级设备，不能替代声级计出具正式检测报告。
- K90 Max 的主动风冷风扇噪声可能串入麦克风，测环境噪声时避开出风口。
- 软件 AEC 只能捕获系统允许录音的媒体音频（MEDIA / GAME / UNKNOWN）；若拒绝屏幕共享授权则回退到通话链路 AEC。

## 录音文件与时间戳格式

保存目录：`/sdcard/Android/data/com.redmi.decibelmeter/files/Recordings/`
文件名：`dB_yyyyMMdd_HHmmss_SSS.wav`（毫秒时间戳，跨段自动加后缀）。

WAV 结构（16-bit mono PCM）：

```
RIFF/WAVE
├─ fmt    PCM, 16-bit, mono
├─ data   PCM 采样，固定从字节 44 开始
├─ LIST/INFO   ICRD = 录制本地时间 "yyyy-MM-dd HH:mm:ss"，ISFT = DecibelMeter
└─ tstm   墙钟锚点表（自定义 chunk）
```

`tstm` 布局（little-endian）：

```
4   "tstm"
4   chunkSize = 12 + 16 * entryCount
4   version = 1
4   sampleRate (Hz)
4   entryCount
16*N entries: { uint64 frameIndex (从 data 起算的 PCM 帧), uint64 unixMs }
```

- 每约 0.5 s 记录一条锚点；任意采样点可用相邻锚点线性插值得到绝对时间。
- 优先使用 `AudioRecord.getTimestamp(TIMEBASE_MONOTONIC)` 的硬件帧时钟换算墙钟（约 100 ms 轮询、按 0.5 s 落锚）；设备不支持时退回「写入块完成时刻」锚点，精度约几十毫秒。
- `tstm` 位于 `data` 之后，`data` 自带长度，标准播放器与 DAW 会跳过未知 chunk，**播放不受影响**。
- 分片或音频源切换会新建文件，新文件从 frame 0 重新起锚。
- 崩溃保护：录音中每 ~2 s 回填 `RIFF`/`data` 长度；进程被杀后的文件会在下次打开录音列表时自动修复（修正长度 + 追加 `LIST/INFO` 与按文件名起始时刻推算的 `tstm` 锚点），最多丢失最后不到 2 s 的精确长度信息。

解析工具：`tools/wav_timestamps.py`

```bash
python tools/wav_timestamps.py dB_xxx.wav              # 摘要 + 锚点
python tools/wav_timestamps.py dB_xxx.wav --at 1.5     # 1.5 s 处的墙钟时间
python tools/wav_timestamps.py dB_xxx.wav --csv out.csv
```

## 构建

需要：JDK 17+、Android SDK（platform `android-35`、build-tools `35.0.0`）。

### 离线工具链（本仓库主要方式）

```bash
# 先设置环境变量
export DECIBEL_KS_PASSWORD=<keystore 密码>
export ANDROID_HOME=<Android SDK 路径>
export JAVA_HOME=<JDK 路径>

python tools/build_apk.py
```

也可用 PowerShell：`tools/build_local.ps1 -VersionCode 10 -VersionName 1.1.4 -FinalName decibel.apk`（签名的 keystore 需放在 `keystore/decibel.jks`，**仓库不包含**）。

流程：`aapt2 compile → aapt2 link → javac → d8 → classes.dex 注入 → zipalign → apksigner v2 → verify`。

### Gradle

仓库保留 `settings.gradle` / `build.gradle` / `app/build.gradle`，联网环境可用 `gradle assembleRelease`，签名参数通过 `-PRELEASE_STORE_FILE=...` 等传入。

## 校验工具

- `tools/VerifyAWeighting.java`：三种采样率下 A 计权频响与 94 dB 校准点误差校验
- `tools/VerifyTimestampChunk.java`：`tstm` chunk 字节布局校验
- `tools/VerifyWavRepair.java`：WAV 崩溃修复校验（补头、补 `LIST/INFO`、补 `tstm`、幂等性）
- `tools/generate_a_weighting.py`：A 计权滤波器系数推导
- `tools/wav_timestamps.py`：录音时间戳解析

GitHub Actions（`.github/workflows/checks.yml`）在每次 push/PR 时自动运行以上校验。

## 项目结构

```
app/src/main/java/com/redmi/decibelmeter/
  AudioMeterEngine.java  采集、A/Z 计权、统计、音频源降级、软件 AEC 接入
  AWeighting.java        运行时 A 计权双二阶滤波器
  EchoCanceller.java     MediaProjection 播放捕获 + NLMS 回声抵消
  WavRecorder.java       WAV 录音 + LIST/INFO + tstm 时间戳
  MeterService.java      前台服务与通知
  MainActivity.java      主界面、设置、录音列表、导出
  MeterView.java         仪表盘与历史曲线
  WaveformView.java      波形渲染
  PlayerDialog.java      录音回放
  Prefs.java             偏好设置
  RecordingFileProvider.java  FileProvider
app/src/main/res/        布局、主题、图标、色板
tools/                   构建脚本与校验工具
```

## 许可

[个人自用许可（禁止商用）](LICENSE) © 2026 xmy2233

仅限个人学习、研究、自用等**非商业用途**免费使用、复制与修改；未经版权所有者书面授权，**禁止任何商业或盈利性使用**（包括出售、付费/广告分发、集成进商业产品、客户项目交付等）。再分发须保留许可与版权声明。如需商用请联系 [@xmy2233](https://github.com/xmy2233) 获取授权。
