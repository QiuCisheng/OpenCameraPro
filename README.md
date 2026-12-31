# OpenCameraPro

基于 [Open Camera](https://sourceforge.net/projects/opencamera/) 1.57（© 2013–2026 Mark Harman，GPL v3）的二次修改，
面向 **vivo X Flip**（内屏物理拆除、仅外屏 682×422）的定制版本。

作者：**CishengQiu**　·　许可：**GPL v3**　·　当前版本 **v0.3**（versionCode 3）

---

## 功能

- 普通相机功能沿用 Open Camera（拍照、录像、设置项全部保留；简体中文完整汉化 886/886）
- **外部帧输入通道**（设置 → OpenCameraPro → 「调试与实验性」→「（实验性）允许外部帧输入」）
  - 开启后 **本 App 不打开自己的相机**，取景画面改由**外部推入** —— 任何能按协议推帧的程序/模块都能用
  - 协议：TCP `127.0.0.1:45871` 连续流，每帧 = **4 字节大端长度 + JPEG**
  - 状态文件（App 私有目录 `files/`）：`extframe`（兼容旧名 `uwmode`），内容 `1`/`0`
  - 配套模块 **ocpmirror**（本仓库 `ocpmirror/`）把系统相机拉到内屏、用 Frida 抓帧推送 ——
    因为本机的**超广角摄像头（物理 id 2/3）是 system only**，只有系统相机能访问
- **外部快门**：外部帧模式下快门按钮仍在；点击后由外部（系统相机）完成拍摄，
  成片按「成片镜像 / 翻转 / 旋转微调」处理后另存为 `原文件名_MCP.jpg`
- **预览 / 成片镜像、翻转**，**成片旋转微调**，方向校准
- 「（实验性）兼容性 Camera Api2」：Camera2 兼容档（跳过厂商扩展查询，绕 vivo HAL 的兼容性问题）；
  原生「相机 API」列表仍是两项（`Original camera API` / `Camera2 API`）

## 目录

| 路径 | 内容 |
|---|---|
| `OpenCameraPro-v0.3-release.apk` | 可安装 APK（release 签名） |
| `src/` | App 源码（Gradle 工程：`src/app/...`，Open Camera 1.57 + 本项目全部改动） |
| `ocpmirror/` | 配套 KernelSU 模块 `ocpmirror` v1.1 源码：`module.prop`、`service.sh`、`uninstall.sh`、`bin/{watch.sh, pc-send2.js, zoom06.js}` |
| `LICENSE` | GPL v3 全文 |
| `OCPMIRROR-交接文档.md` | 工程交接文档（架构、设计取舍、实测记录、踩过的坑） |
| `README-归档说明.md` | 归档文件的版本表与校验和 |

> ⚠️ `ocpmirror/bin/frida-inject16` **不入库**（53 MB 第三方二进制）。
> 请从 Frida 的 releases 下载 `frida-inject`（v16.x，android-arm64），重命名为 `frida-inject16` 放进 `ocpmirror/bin/` 并 `chmod 755`。

## 安装

1. **APK**：`adb install OpenCameraPro-v0.3-release.apk`，或手机上点开安装
2. **模块**（需要 root / KernelSU）：
   - 把 `ocpmirror/` 整个放进 `/data/adb/modules/ocpmirror/`（补上 `frida-inject16`），
     或自行打包成模块 zip 刷入；重启后 `service.sh` 会自动拉起守护
   - 手动拉起：`setsid sh /data/adb/modules/ocpmirror/bin/watch.sh >/dev/null 2>&1 &`
3. **开启**：App → 设置 → OpenCameraPro → 「调试与实验性」→
   「（实验性）允许外部帧输入」（开关下面有「（实验性）外部帧输入 · 用法说明」可看协议与流程）

## 构建

- JDK 17 + Android SDK（compileSdk 36）；在 `src/` 下：`./gradlew :app:assembleDebug`
- ``./gradlew :app:assembleRelease`` → `app/build/outputs/apk/release/app-release-unsigned.apk`
  （用 `apksigner` 以你自己的 keystore 签名）

## 许可

GPL v3。Open Camera 由 Mark Harman 开发（© 2013–2026），本项目在其基础上二次修改，同样以 GPL v3 发布。
原「在线帮助」「隐私政策」入口已移除；许可证页（设置 → 关于 → 许可证）保留。
