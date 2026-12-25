# AutoRecDAV

100% 开源（MIT）、轻量的原生 Android 应用：**全天候高清分段录音 + 手机内音混音 + 系统通话录音自动收口 → WebDAV 流式上传 → 二次字节校验 → 自动删除本地 → 24 小时监控级时间轴回放**。

## 核心特性

- **双目录隔离 + 先校验后删除（零丢片）**
  - `recording/` 与 `queue/` 物理隔离，绝不上传正在写入的切片；
  - 每次上传后二次执行 `HEAD`（不支持时降级 `PROPFIND Depth: 0`）严格校验远端字节数等于本地字节数，一致后才自动删除本地文件；
  - 断网/失败/字节不一致时自动保留本地等待重试，低于剩余空间阈值时发送高优通知告警。
- **纯开源标准协议栈**
  - WebDAV 客户端基于 **OkHttp 4.12.0**（Apache-2.0），原生支持 `MKCOL`、`PUT`、`HEAD`、`PROPFIND`、`DELETE` 及中文路径；
  - 内置「闭环测试连接」一键实测 **建目录 → 上传探针 → 字节校验 → 删除探针**。
- **监控 NVR 级 24 小时时间轴回放**
  - 基于 **AndroidX Media3 ExoPlayer 1.5.1** + `media3-datasource-okhttp`，带鉴权直接流式连播私有 WebDAV 音频；
  - 支持 `24h / 6h / 1h / 15m` 档位与双指捏合缩放、惯性拖动、跨切片无缝拼接、空档自动吸附跳过、`1.0x~2.0x` 倍速与日期切换；
  - 三色区分：**■ 绿块 = 云端环境录音**、**■ 紫块 = 系统通话录音**、**■ 橙块 = 本地待传切片**。
- **内音混音 & 系统通话录音收口**
  - **手机内音 + 麦克风双轨混音**（Android 10+，`MediaProjection` + `AudioPlaybackCapture` + `MediaCodec AAC-LC`）：同一次服务会话仅需授权一次；停止共享或设备拒绝时自动无缝回退纯麦克风。
  - **系统自带通话录音收口**（SAF `ACTION_OPEN_DOCUMENT_TREE`）：单次目录授权跨重启永久有效，自动扫描系统通话录音目录（如小米 `MIUI/sound_recorder/call_rec`），去重入队并统一上传与汇入 24h 时间轴。
- **安全与隐私**
  - WebDAV 密码通过 Android Keystore `AES-256-GCM` 加密保存；
  - 运行日志自动脱敏密码与 `Authorization` 头。

## 安装方式

1. 前往本仓库 **Releases** 页面下载最新 `AutoRecDAV-release.apk`（Android 8.0+ / `minSdk 26`, `targetSdk 35`）。
2. 直接传到手机点击安装，或连接 USB 调试后双击运行 `install.bat`。

> **Release 签名说明**：开源直装包默认使用标准 debug 签名方便即装即用；如需正式分发，可在本地 Gradle 配置中注入自定义 keystore。

## 本地构建与测试

```bash
# 运行全部 JVM 单元测试
gradle testDebugUnitTest

# 构建 Debug / Release APK
gradle assembleDebug assembleRelease
```

## 系统限制说明

- Android 9+ 框架层禁止非 Root 第三方 App 直接抓取蜂窝电话下行声道（`VOICE_CALL`）及大部分 VoIP 通话音频（`USAGE_VOICE_COMMUNICATION`）。请开启手机系统自带「自动通话录音」并使用本 App 的 SAF 目录关联功能完成全自动云端同步。
- Android 14+ 要求每次重新启动服务或重启手机后重新确认 `MediaProjection` 内音授权；同一次后台服务运行期间仅需授权一次。
- 公网访问 WebDAV 请务必使用 **HTTPS**（或 Tailscale / WireGuard）。

## 合规提醒

本工具仅用于个人备忘、学习记录与合法合规用途。涉及他人对话或会议录音时，请务必遵守所在地关于录音告知与知情同意的法律法规。

## 开源协议

[MIT License](LICENSE)
