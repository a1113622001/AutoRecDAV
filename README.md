<div align="center">

# AutoRecDAV

**开源、轻量的原生 Android 全天候录音与 WebDAV 归档客户端**

分段高清录音 · 手机内音混音 · 系统通话录音收口 · 二次校验自动删本地 · 24h 时间轴回放 · 可选 AI 转写与纪要

[![Release](https://img.shields.io/github/v/release/a1113622001/AutoRecDAV?style=flat-square&color=2563EB)](https://github.com/a1113622001/AutoRecDAV/releases/latest)
[![Build](https://img.shields.io/github/actions/workflow/status/a1113622001/AutoRecDAV/build-apk.yml?branch=main&style=flat-square&label=CI)](https://github.com/a1113622001/AutoRecDAV/actions)
[![License](https://img.shields.io/badge/License-MIT-059669?style=flat-square)](LICENSE)
[![Android](https://img.shields.io/badge/Android-8.0%2B%20(API%2026%E2%80%9335)-3DDC84?style=flat-square&logo=android&logoColor=white)](https://github.com/a1113622001/AutoRecDAV/releases/latest)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.0.21-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](app/build.gradle.kts)
[![Tests](https://img.shields.io/badge/Unit%20Tests-39%2F39%20passed-059669?style=flat-square)](#本地构建与测试)

[下载最新 APK](https://github.com/a1113622001/AutoRecDAV/releases/latest) · [更新日志](CHANGELOG.md) · [问题反馈](https://github.com/a1113622001/AutoRecDAV/issues)

</div>

---

## 项目简介

**AutoRecDAV** 是一款 100% 开源（MIT）、无广告、零后台依赖的原生 Kotlin Android 应用，面向需要 **长时间稳定录音、私有云自动备份、本地零堆积** 以及 **按时间轴快速回听/检索** 的个人与工程场景。

核心闭环链路：

```mermaid
flowchart LR
    A["麦克风 / 内音混音<br/>(recording/)"] --> B["定时无损封口<br/>(queue/)"]
    C["系统通话录音<br/>(SAF 持久化目录)"] --> B
    B --> D["WebDAV 流式上传<br/>(OkHttp PUT)"]
    D --> E["二次字节校验<br/>(HEAD / PROPFIND)"]
    E -->|一致| F["自动删除本地副本"]
    E -->|失败或不一致| B
    D --> G["24h NVR 时间轴回放<br/>(Media3 ExoPlayer)"]
    D -. "可选 · 默认关闭" .-> H["独立 ASR / LLM<br/>转写 · 纪要 · 检索"]
```

---

## 核心特性

### 1. 全天候稳定录音与可靠上传（零丢片）
- **双目录物理隔离**：`recording/` 写入中的切片与 `queue/` 待上传队列严格分离，绝不上传未封口文件。
- **先校验后删除**：每次 `PUT` 上传后二次执行 `HEAD`（不支持时降级 `PROPFIND Depth: 0`）严格比对远端 `Content-Length` 与本地字节数，完全一致后才自动删除本地文件；失败或不一致自动保留等待重试。
- **多档高清编码 & 自由切片**：支持 `1 / 5 / 15 / 30 / 60` 分钟定时轮转与 4 种编码档位：

  | 编码档位 | 容器 | 采样率 | 声道 | 约占空间 / 小时 | 适用场景 |
  | :--- | :---: | :---: | :---: | :---: | :--- |
  | `AAC 64kbps`（默认） | `.m4a` | 48 kHz | 单声道 | ~28.8 MB | 全天候人声、均衡推荐 |
  | `AAC 96kbps` | `.m4a` | 48 kHz | 单声道 | ~43.2 MB | 高保真会议/访谈 |
  | `AAC 128kbps` | `.m4a` | 48 kHz | 立体声 | ~57.6 MB | 环境声/立体声采集 |
  | `Opus 48kbps` | `.ogg` | 48 kHz | 单声道 | ~21.6 MB | 低流量清晰录音（Android 10+） |

- **累计时长实时统计**：首页与通知栏同步展示 **本次累计录音时长** 与 **历史累计录音时长**（持久化存储），跨切片轮转及通话暂停不重复计数，零额外后台唤醒。
- **通话状态智能避让**：通过 `AudioManager.mode` 自动识别蜂窝电话 / VoIP 通话，通话期间干净封口并静默等待挂断，避免产生大量静音碎片；挂断后立即恢复环境录音并触发通话录音补扫。
- **长时间保活优化**：支持忽略电池优化引导、开机恢复通知、`Partial WakeLock` 超 24h 自动续期、长切片自适应看门狗与通知节流、空间不足高优告警。

### 2. 手机内音混音 & 系统通话录音收口
- **内音 + 麦克风双轨混音**（Android 10+）：基于 `MediaProjection` + `AudioPlaybackCapture` + `MediaCodec AAC-LC` 软限幅混音，单次后台服务会话仅需授权一次；停止共享或不支持时自动无缝回退纯麦克风。
- **系统自带通话录音自动同步**：通过 Android SAF（`ACTION_OPEN_DOCUMENT_TREE`）一次授权、跨重启永久有效，自动扫描系统通话录音目录（如小米 `MIUI/sound_recorder/call_rec`），指纹去重入队，统一归档上传并可选删除原文件。

### 3. 监控 NVR 级 24 小时时间轴回放
- 基于 **AndroidX Media3 ExoPlayer 1.5.1** + `media3-datasource-okhttp`，带鉴权直接流式连播私有 WebDAV 音频，无需整文件下载。
- 支持 `24h / 6h / 1h / 15m` 四档缩放与双指捏合、惯性拖拽、跨切片无缝拼接、空档自动吸附跳过、`1.0x–2.0x` 倍速与日期切换。
- **三色可视化区分**：**绿色** = 云端环境录音，**紫色** = 系统通话录音，**橙色** = 本地待传切片。

### 4. 可选 AI 转写、纪要与双模检索（默认关闭）
所有 AI 能力均封装在独立模块与界面中，**总开关默认关闭**，关闭时零网络请求、零额外耗电。
- **独立双接口架构**：`ASR`（OpenAI 兼容 `/v1/audio/transcriptions`）与 `LLM`（OpenAI 兼容 `/v1/chat/completions`，兼容思考型模型）完全解耦，可自由接入任意兼容服务或本地自建接口。
- **环境 / 通话双模型路由**：
  - 环境录音（`rec_*`）：默认 `FunAudioLLM/SenseVoiceSmall`，限制中文并自动过滤纯语气词、过短片段与外语假名幻觉；
  - 通话录音（`call_*`）：默认 `XingChenAGI/XingChenASR-Diarize-V3.0`，保留短回复并解析说话人标签与秒级时间戳（留空则自动共用环境模型）。
- **实时转写进度看板**：`ProgressBar` + 逐片状态（`已转` / `转写中` / `待转` / `失败`），支持点击查看明文并跳播原声、单段优先重转及可选 `上传后自动后台转文字`（增量断点续跑）。
- **独立分类每日纪要**：分别生成 **总览**（`summary_YYYYMMDD.md`）、**通话纪要**（`summary_calls_YYYYMMDD.md`）、**24h 环境纪要**（`summary_ambient_YYYYMMDD.md`，区分真人沟通与背景外放），并可自动同步云端。
- **全部明文与双模检索**：支持按时间浏览当日全部明文、免费本地关键词秒查、AI 语义问答带时间戳引用，点击任意结果直跳 24h 时间轴对应秒数。
- **一键模型拉取**：`ASR`（环境/通话）与 `LLM` 均支持直接 `GET {base}/models` 拉取远端模型列表并智能排序点选。

### 5. 标准精简界面与安全设计
- **标准 3 栏底部导航**：
  - **录音**：状态胶囊、大号等宽实时计时、药丸形开始/停止与同步按钮、2×2 核心指标宫格（本次累计 / 历史累计 / 待传队列 / 可用空间）、时间轴回放与 AI 入口行；
  - **日志**：独立全高实时日志视图，密码 / `Authorization` / API Key 自动脱敏；
  - **设置**：标准分组卡片（WebDAV 存储、录音与上传、通话与内音、AI 服务、权限与保活），权限告警条仅在未授权时显示。
- **凭证安全**：WebDAV 密码、ASR API Key、LLM API Key 全部使用 **Android Keystore `AES-256-GCM`** 加密保存；各密码框支持「显示 / 隐藏」切换，方便核对。
- **隐私屏保护（默认开启）**：多任务管理界面默认模糊/隐藏页面内容（Android 13+ 防快照 + Android 12+ 切后台高斯模糊 + Android 8–12 `FLAG_SECURE`），可在 **「设置 → 安全与隐私」** 随时切换。
- **纯开源标准协议栈**：WebDAV 基于 **OkHttp 4.12.0**（Apache-2.0），原生支持 `MKCOL`、`PUT`、`HEAD`、`PROPFIND`、`DELETE`、中文路径与 `302` 重定向下载。

---

## 云端归档目录结构

所有文件按日期自动归档至远端目录 `<remoteBaseDir>/YYYY/MM/DD/`（默认 `/phone-rec`）：

```text
/phone-rec/
└── 2026/
    └── 12/
        └── 27/
            ├── rec_20261227_090000.m4a          # 环境 / 内音混音切片
            ├── call_20261227_100500.mp3         # 自动收口的系统通话录音
            ├── transcript_20261227.json         # [可选 AI] 带时间戳与说话人索引
            ├── summary_calls_20261227.md        # [可选 AI] 电话通话纪要
            ├── summary_ambient_20261227.md      # [可选 AI] 24h 环境录音纪要
            └── summary_20261227.md              # [可选 AI] 每日总索引
```

兼容 **Nextcloud / OwnCloud / Alist / 坚果云 / 自建 rclone WebDAV / 123 云盘 WebDAV** 等标准服务。

---

## 快速安装与上手

### 安装方式
1. 前往 [Releases](https://github.com/a1113622001/AutoRecDAV/releases/latest) 下载最新的 `AutoRecDAV-release.apk`（要求 **Android 8.0+ / API 26–35**）。
2. 直接传到手机点击安装，或开启 USB 调试后运行仓库内的 `install.bat`。仅签名兼容的版本支持保留配置与数据的覆盖升级。

> [!WARNING]
> **v1.4.2 → v1.4.3 升级须知**：v1.4.2 与 v1.4.3 发布包签名不同，不能直接覆盖升级。请勿直接卸载旧版，先确认录音已安全归档、凭证可重新配置；全新安装不受该冲突影响。
> 卸载会清除应用私有数据（包括尚未上传的录音和本地设置）。请先确认待传队列已清空、云端录音可正常回放，并确保可以重新配置 WebDAV / AI 凭证及相关权限。

> **签名说明**：v1.4.2 发布包使用 debug 签名，v1.4.3 发布包使用独立 Release 签名。自行构建或分发时请保持签名一致，并妥善保管 keystore。

### 首次使用 4 步走
1. 切换到 **「设置 → WebDAV 存储」** 填写服务器地址、用户名、密码/应用密码与归档目录，点击 **「保存」** → **「测试连接」**（一键完成建目录 → 上传探针 → 字节校验 → 删除探针）。
2. 在 **「设置 → 权限与保活」** 确认已授予麦克风/通知权限并开启 **「忽略电池优化」**。
3. （可选）如需同步系统通话录音，在 **「设置 → 通话与内音」** 点击 **「关联系统通话录音目录」**（如小米选择 `MIUI/sound_recorder/call_rec`）。
4. 回到 **「录音」** 点击 **「开始录音」** 即可全天候后台运行。

---

## 本地构建与测试

### 环境要求
- JDK `17`（推荐 Temurin 17）
- Android SDK `compileSdk 35` / `build-tools 35.0.0`
- Gradle `8.13`（AGP `8.12.0`, Kotlin `2.0.21`）

### 常用命令

```bash
# 运行全部 JVM 单元测试（当前 39/39 通过）
gradle testDebugUnitTest --no-daemon

# 构建 Debug 与 Release APK
gradle assembleDebug assembleRelease --no-daemon
```

仓库已内置 [GitHub Actions CI 工作流](.github/workflows/build-apk.yml)，每次推送到 `main` 自动执行单元测试并构建产物。

---

## 目录结构

```text
AutoRecDAV/
├── app/src/main/java/com/autorecdav/
│   ├── ai/            # 独立 ASR/LLM 客户端、自动转写队列、模型拉取、双模检索
│   ├── model/         # AppConfig / AudioProfile / AppStats / ServiceSnapshot
│   ├── playback/      # 24h 时间轴规划器、SAF 系统通话录音导入
│   ├── receiver/      # 开机 / 覆盖升级广播接收器
│   ├── service/       # RecordingService 前台服务、双轨内音混音引擎
│   ├── ui/            # MainActivity (3栏导航)、PlaybackActivity、DayTimelineView、AiAssistantActivity
│   ├── util/          # SecurePrefs (Keystore AES-GCM)、FormatUtils、AppLogger (自动脱敏)
│   └── webdav/        # OkHttp WebDAV 客户端与校验上传引擎
├── app/src/test/      # 39 项 JVM 单元测试
├── .github/workflows/ # GitHub Actions CI 构建流水线
├── CHANGELOG.md       # 完整版本演进记录
└── install.bat        # Windows ADB 一键安装脚本
```

---

## 系统限制与常见问题

- **为什么普通 App 不能直接录通话双方声音？**  
  Android 9+ 框架层禁止非 Root 第三方应用直接捕获蜂窝电话下行（`VOICE_CALL`）及大部分 VoIP 通话音频（`USAGE_VOICE_COMMUNICATION`）。正确做法是开启手机自带「自动通话录音」并使用本 App 的 SAF 目录关联实现自动收口上传。
- **为什么重启服务后内音混音需要重新确认授权？**  
  Android 14+ 强制要求每次启动新服务或重启手机后重新授权 `MediaProjection`；同一次后台服务持续运行期间仅需授权一次。
- **部分云盘 WebDAV 配置注意点**：  
  请先点击「测试连接」确认 `MKCOL / PUT / HEAD` 全通过；若某网盘根目录已绑定到子文件夹，请避免重复填写同名目录；公网访问请务必使用 **HTTPS**（或 Tailscale / WireGuard）。
- **AI 接口说明**：  
  本仓库不内置任何私人中转域名或 API Key；使用 AI 功能时请在「设置 → AI 接口与模型配置」中自行填入服务商 Base URL、API Key 并点击拉取/填写模型 ID。

---

## 合规提醒

本工具仅用于个人备忘、学习记录与合法合规用途。涉及他人对话或会议录音时，请务必遵守所在地关于录音告知与知情同意的法律法规。

## 开源协议

基于 [MIT License](LICENSE) 开源。
