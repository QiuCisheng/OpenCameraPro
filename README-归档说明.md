# OpenCameraPro 归档说明

> App：`com.opencamerapro`（Open Camera 1.57 分支 + 本项目改动）
> 配套模块：`ocpmirror`（归档在 `/sdcard/ocpmirror/`）
> 完整交接文档：本目录 `OCPMIRROR-交接文档.md`
> 本表更新：2026-12-17 15:56

## 1. 当前有效（v0.3 发布版）

| 文件 | 大小 | md5 | 说明 |
|---|---|---|---|
| `OpenCameraPro-v0.3-release.apk` | 5,359,369 B | `a7f1197956eb1f173376a5171b320e8f` | **已装机 · 发布版（release 签名）** versionName 0.3 / versionCode 3，装于 2026-12-17 15:55:34 |
| `ocp-release.keystore` | 2,722 B | — | **发布签名密钥**（别名 `ocp`，store/key 密码见本地备份（未公开），RSA 2048，30 年）。⚠️ 丢了就无法给已装用户升级，务必备份 |
| `ocp-src-v0.3.tar.gz` | 7,158,586 B | `3640ad0af11a8041a9f02496d4ca4a04` | v0.3 源码快照（不含 `.git` / `app/build` / keystore） |

**签名信息**：cert DN `CN=OpenCameraPro, OU=CishengQiu, O=CishengQiu, L=CN, ST=CN, C=CN`
SHA-256 `deb18d78b348afb4a5bd0f89f42ec74bbc3426c1997e95efcae0425a2c89f7a0`

**装机注意**：release 签名与之前的 debug 签名不同 → 装前需 `pm uninstall com.opencamerapro`（会丢 SharedPreferences；本次已备份 `/data/local/tmp/ocp-backup/ocp-data.tgz` 并还原，还原后要 `chown 10295:10295` + `chcon -R` 成 `u:object_r:app_data_file:s0:c39,c257,c512,c768`）。

## 2. v0.3 相对 v0.2 的变更摘要

- 撤掉「设备兼容性选项」及内部「vivo X Flip」两层子页
- 「允许外部帧输入」「兼容性 Camera Api2」搬进「调试与实验性」；该页重排 12 项：常规调试 5 项在上，实验性 7 项在下，标题统一「（实验性）…」
- 「（实验性）外部帧输入 · 用法说明」弹窗 + 通用通道 summary + 开启后 5 秒未连接 Toast
- 汉化补齐：values-zh-rCN 823 → 886 条（全齐）
- 删除「在线帮助」「隐私政策」两个入口；「关于」加作者署名（CishengQiu / Mark Harman）
- 移除上游 What's New 更新弹窗
- 发布前清理：`mcLogEnabled` 默认关、`shellEnabled` 默认关、删 `shell_probe.txt` 探针
- release 构建（debuggable=false；`minifyEnabled false`）

## 3. 历史版本（`历史版本/`）

| 文件 | 说明 |
|---|---|
| `OpenCameraPro-v0.3-fix-01.apk` | 0.3 加作者署名版（debug 构建，11.0 MB/8.1 MB 级） |
| `OpenCameraPro-v0.3.apk` | 0.3 初版（debug 构建） |
| `OpenCameraPro-v0.2-fix-02…07.apk` | 0.2 系列各轮修（设置项/子页导航/API 列表/外部帧快门/周期优化…） |
| `OpenCameraPro-v0.2-fix.apk` / `v0.2.apk` / `v0.1.apk` | 更早 |
| `OpenCameraPro-priv-v1.zip` | priv-app 方案遗留（已弃用） |
| `ocp-src-v0.2-fix.tar.gz` / `v0.2-handover` / `v0.2` / `v0.1` | 旧源码快照 |

## 4. 装机命令（沙箱侧）

```sh
# ① 推到设备
cp OpenCameraPro-v0.3-release.apk /var/minis/shared/ocpmirror/dev/
android-shizuku-cli exec 'cp /data/user/0/com.openminis.app/files/minis-global/shared/ocpmirror/dev/OpenCameraPro-v0.3-release.apk /data/local/tmp/ocp.apk; pm install -r /data/local/tmp/ocp.apk'
# ② 若签名不同（debug→release），先 pm uninstall com.opencamerapro 再 pm install
```

## 5. 构建命令

```sh
# debug
sh /root/dl/buildoc.sh
# release（脚本写死了 assembleDebug，需手动跑）
cd /root/oc && JAVA_HOME=/usr/lib/jvm/java-17-openjdk GRADLE_USER_HOME=/root/.gradle \
  /root/gradle-8.13/bin/gradle :app:assembleRelease --no-daemon
# 签名
/root/sdk/build-tools/36.0.0/apksigner sign --ks /root/oc/ocp-release.keystore --ks-key-alias ocp \
  --ks-pass pass:<密码> --key-pass pass:<密码> --out OpenCameraPro-v0.3-release.apk \
  app/build/outputs/apk/release/app-release-unsigned.apk
```

## 6. GitHub 上传内容（2026-12-17 16:06 整理）

`/sdcard/OpenCameraPro/` 下为 GitHub 准备好的：

| 路径 | 说明 |
|---|---|
| `src/` | App 源码树（Gradle 工程，10 MB；已清 `.gradle/`、`.idea/`、`local.properties`、误放进来的 APK 残留） |
| `ocpmirror/` | 模块源码（module.prop / service.sh / uninstall.sh / bin/{watch.sh, pc-send2.js, zoom06.js}，55 KB；**不含** 53MB `frida-inject16`，README 里写了获取方式） |
| `LICENSE` | GPL v3 |
| `README.md` | GitHub 项目级 README（功能/目录/安装/构建/许可） |
| `README-归档说明.md` | 本文件 |

**不要上传**：`历史版本/`、`ocp-src-*.tar.gz`（旧快照）、keystore —— keystore 已挪出到 **`/sdcard/ocp-keys/ocp-release.keystore`**（密码未公开）。
