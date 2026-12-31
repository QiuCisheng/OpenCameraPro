# OpenCameraPro + ocpmirror 项目交接文档

> 生成时间：2026-12-17　设备：vivo X Flip（V2256A，Android 15 / OriginOS，仅外屏 682×422）
> 交接状态（2026-12-17 09:45 更新）：**已完成交接核验与归档收尾**，见第十二节。
> 读这份文档的顺序建议：一（现状）→ 二（为什么这样绕）→ 三（架构图）→ 八（遗留任务）→ 十二（验收记录）。

---

## 一、项目目标与现状

**目标**：在只有外屏可用的 X Flip 上做一个可自由定制的相机 App，能拍到 vivo 锁在系统相机里的**超广角**。

**现状**：
- ✅ OpenCameraPro v0.2 已装（`com.opencamerapro`），基础功能可用（Camera2 兼容模式、翻转镜像、RAW、变焦、网格、默认摄像头、调试设施）
- ✅ **超广角镜像取景已打通**：外屏 OCP 取景框能实时显示系统相机的超广角画面（~26fps），并自动把系统相机切到 0.6×
- ❌ **未实现：uwMirror 模式下的拍照 / 录像**（用户当前最关心）——方案已论证，见第八节 §1
- ⚠️ 遗留：预览帧率**不稳定**——平均 37~47ms/帧（≈21~27fps），但 `maxGap` 从 239ms 一路涨到 **394ms**
  （≈0.4 秒的卡顿），并且出现过 socket `EOFException` 断连后自动重连（见第七节实测证据）
- ⚠️ 遗留：系统相机进程在推帧时 CPU 占用偏高（实测 64%~91%，瓶颈是 PixelCopy 本身，见第七节）
- ⚠️ 遗留：偶发「内屏相机被切后台 → 画面静止」，守护脚本会重拉但不总是及时

---

## 二、为什么绕这么大弯（核心事实，别重复踩）

vivo 把超广角（物理摄像头 `2`/`3`）标记为 **system only device**，只有系统相机包能访问。以下全部**实测失败**：

| 尝试 | 结果 |
|---|---|
| App 直接 `openCamera("2"/"3")` | ❌ `CameraAccessException: system only device` |
| `OutputConfiguration.setPhysicalCameraId("2")` | ❌ 同上（CameraCtrl/Koshi 项目亦然） |
| `CONTROL_ZOOM_RATIO = 0.6` | ❌ 画面像素级无变化（实测差异 1.32，噪声级） |
| 厂商私有 tag（SAT session id / autozoomswitch） | ❌ framework 拒绝写入 |
| **uid=0 的 app_process 进程开相机** | ❌ 同样被拒（权限按包校验，不是按 UID） |
| priv-app 模块（`/system/priv-app` + SYSTEM_CAMERA） | ❌ **KSU 是 late-load 模式，开机后不执行模块挂载**（官方文档明确：late-load 下 initrc 注入与 preinit 均不可用） |
| `SurfaceControl.mirrorSurface` 跨屏镜像到外屏 | ❌ SurfaceFlinger 判 `nothing to draw`（镜像只能在同 display 内） |
| Frida hook 系统相机的 Java Camera2 层 | ❌ 一次都没触发（它的预览不走 Java Camera2，是 native 管线） |
| `input tap` 固定坐标切变焦 | ⚠️ 能用但用户**明令禁止**（禁止任何点击模拟） |

**唯一可行路径**：Frida 注入系统相机进程 → 用它的身份和能力 → **PixelCopy 抓它自己的预览 SurfaceView** → 送到外屏 OCP 显示。

---

## 三、运行架构

```
┌──────────── 内屏 display 0（无物理面板）────────────┐
│  com.android.camera（vivo 系统相机，有 SYSTEM_CAMERA）│
│    ├─ CameraSurfaceView（1080×1744，预览层）          │
│    └─ Frida 注入：pc-send.js                          │
│         ├─ PixelCopy 抓 CameraSurfaceView             │
│         ├─ 缩放到 360×580（可调）→ JPEG q60 → ~14KB    │
│         └─ TCP 127.0.0.1:45871（4字节长度前缀 + JPEG） │
│    └─ Frida 注入：zoom06.js（切 0.6× 超广角）          │
└──────────────────────┬───────────────────────────────┘
                       │ loopback TCP
┌──────────────────────┴───────────────────────────────┐
│  外屏 display 1（682×422）                            │
│  OpenCameraPro（com.opencamerapro）                    │
│    ├─ uwMirror 模式：停用自己的相机，全屏 ImageView     │
│    ├─ ServerSocket 45871（进程级单例，soTimeout 2s）   │
│    ├─ 解码 RGB_565 → AtomicReference 只留最新帧        │
│    └─ 写状态文件 .../files/uwmode（1=开 / 0=关）        │
└──────────────────────┬───────────────────────────────┘
                       │ 轮询 uwmode（1 秒）
┌──────────────────────┴───────────────────────────────┐
│  KSU 模块 /data/adb/modules/ocpmirror                  │
│  bin/watch.sh 常驻守护：                                │
│    uwmode=1 且 OCP 存活 →                              │
│      ① am start --display 0 系统相机（若不在前台）      │
│      ② 注入 pc-send.js（按 pid 变化，只注入一次）       │
│      ③ 5 秒后注入 zoom06.js（自动切 0.6×）             │
│      ④ 临时调大 screen_off_timeout（防内屏休眠停帧）    │
│    uwmode=0 → 停注入 / 关内屏相机 / 恢复 timeout        │
└───────────────────────────────────────────────────────┘
```

---

## 四、源码与构建

### 4.1 源码位置（沙箱内）
```
/root/oc/                      OpenCameraPro 源码（上游 Open Camera 1.57 + 本项目改动）
/root/mcroot/                  root 进程试验代码（Api.java / Main.java / OpenTest.java）
/root/dl/buildoc.sh            一键构建脚本（buildoc：assembleDebug + 日志到 /root/dl/oc.log）
/root/sdk/                     Android SDK（platforms: android-34/36，build-tools: 34/35/36）
/root/gradle-8.13/             Gradle 8.13
```

### 4.2 构建环境的关键 hack（重装时必看）
aarch64 上没有官方 aapt2 → 用 **Termux 的 aapt2 + bionic 运行库**：
1. 从 Termux 仓库取 `aapt2_16.0.0.4-4_aarch64.deb` 及其依赖（abseil-cpp、libprotobuf、fmt、libc++、libexpat、libpng、libzopfli、zlib）
2. 解包到 `/root/tx2/data/data/com.termux/files/usr/`
3. bionic 基础库（linker64、libc、libdl、libm、liblog、libc++）从设备 `/system` 拷到沙箱 `/system/lib64`、`/system/bin`
4. `gradle.properties` 加：`android.aapt2FromMavenOverride=/data/data/com.termux/files/usr/bin/aapt2`
5. 构建时清掉 `HTTP_PROXY/HTTPS_PROXY`（sdkmanager 会因代理串解析失败）

**构建命令**：`sh /root/dl/buildoc.sh` → 产物 `app/build/outputs/apk/debug/app-debug.apk`
**注意**：gradle 有时莫名卡住不启动 → 重新跑一次即可（或先 `pkill -f GradleDaemon`）。

### 4.3 打包归档（设备侧）
完整清单与校验见各目录下的 `README.md`（`/sdcard/ocpmirror/README.md`、`/sdcard/OpenCameraPro/README.md`）。当前有效包：

```
/sdcard/OpenCameraPro/OpenCameraPro-v0.2.apk          md5 75966beaf818a9710ac0034e88e9aec8
/sdcard/OpenCameraPro/ocp-src-v0.2-handover.tar.gz    md5 e38671d4c7ab32a0861a9c2e7fef7e90
/sdcard/ocpmirror/ocpmirror-v1.0-fix.zip              md5 c9b483c4e1828c31792b5106ab67b821
```
历史版本放各目录的 `历史版本/`：
```
/sdcard/ocpmirror/历史版本/ocpmirror-v1.0.zip         md5 5cb527a7b23b13ba9e29411e51295482
/sdcard/OpenCameraPro/ocp-src-v0.2.tar.gz             md5 93a64349e1fa2545f3f73890a9639cfa
/sdcard/OpenCameraPro/ocp-src-v0.1.tar.gz             md5 81b9a2c25552ad79577a95875e756600
/sdcard/OpenCameraPro/OpenCameraPro-v0.1.apk          md5 789b536e6c2902426a1c9cf5fc7997fe
/sdcard/OpenCameraPro/OpenCameraPro-priv-v1.zip       md5 7b1038f915bf0a914d70c520d1195ce3（priv-app 死路线的遗留，仅作证据）
```
> **v1.0-fix 的由来**：原 `ocpmirror-v1.0.zip` 打包时用的还是旧版 `bin/pc-send.js`
>（`84177f72…`，5084B），而设备上实际运行的是优化后的版本（`5dabb1b0…`，5085B）。
> 2026-12-17 已按设备现状重新打包为 `ocpmirror-v1.0-fix.zip`，包内 `pc-send.js` 与设备**逐字节一致**；
> `module.prop` 仍为 `version=v1.0 / versionCode=100`（设备装的本来就是这套内容，故不升版）。

---

## 五、OpenCameraPro 改动清单（相对上游 Open Camera 1.57）

新增文件：
- `MirrorPrefs.java` —— 静态配置缓存（开关、旋转角、启动摄像头、各实验开关）
- `McLog.java` —— 事件日志（写入 `Android/data/com.opencamerapro/files/mc.log`）
- `McShellReceiver.java` —— `am broadcast` 调试通道（可开关）
- `McScProvider.java` —— ContentProvider（曾用于跨进程传 SurfaceControl，现主要用于调试）

改动要点：
1. **界面缩放**：`MainActivity.attachBaseContext()` 覆盖 `densityDpi = 200`，整体等比缩小（适配 682×422）
2. **设置分组**：新增 **OpenCameraPro** 组（排在原生「杂项」上方），含三个子页
   - 预览与成片：预览水平镜像/上下翻转、成片水平镜像/上下翻转、成片旋转微调、方向校准（设/清）
   - 相机控制：**默认摄像头**（自动枚举列表）、API2 禁用超广角（变焦下限夹到 1.0×）
   - 调试与实验性：调试模式(写日志)、预览 HUD、强制预览分辨率、摄像头能力表、
     SAT 实验开关、强制重开相机、shell 调试通道、多摄按钮开关、**超广角镜像取景(uwMirror)**
3. **Camera2 支持**（关键）：
   - `PreferenceKeys.CameraAPIPreferenceDefault` → `preference_camera_api_camera2_compat`
   - API 选项新增「Camera2API(兼容性)」
   - `CameraController2.block_vendor_extensions`：兼容模式下强制 `true`
     （跳过 `getCameraExtensionCharacteristics()` —— 该调用在 vivo HAL 上抛异常，导致 Camera2 打不开）
   - `setZoom()`：启用「禁用超广角」时把变焦夹到 `zoom_value_1x` 索引
4. **默认摄像头强制**：`MyApplicationInterface.getCameraIdPref()` + `Preview.openCameraCore()`
   强制用 `MirrorPrefs.startupCamera`，并调 `setCameraIdPref()` 标记「用户已设置」，
   防止 `MainActivity` 启动后 `switchToCamera(false)` 切回 0 号（0 号只出 1 帧就停 = 黑屏）
5. **翻转/镜像**：`Preview.configureTransform()` 追加矩阵；`PostProcessing` 新增 `flipImage()` / `rotateImage()`
6. **成片方向**：`MirrorPrefs.BASE_OUTPUT_ROTATION` 当前 **0**；加方向校准偏移
7. **uwMirror 取景模式**：停用自己的相机 → 全屏 ImageView → 起 45871 服务端 →
   写 `files/uwmode`；支持 shell 命令 `uwmirror 1/0`

### shell 调试通道（好用，务必保留）
```bash
B=com.opencamerapro/net.sourceforge.opencamera.McShellReceiver
am broadcast -n $B --es k status              # 导出状态到 files/mc_status.txt
am broadcast -n $B --es k cams                # 枚举摄像头可访问性
am broadcast -n $B --es k shoot               # 拍照
am broadcast -n $B --es k reopen              # 重开相机
am broadcast -n $B --es k zoom --es v 0.6     # 变焦
am broadcast -n $B --es k uwmirror --es v 1   # 开/关超广角镜像取景
am broadcast -n $B --es k rotate --es v 90    # 成片旋转微调
am broadcast -n $B --es k hud --es v 1        # 预览 HUD
```
日志：`/sdcard/Android/data/com.opencamerapro/files/mc.log`

---

## 六、ocpmirror 模块（KSU）

### 6.1 目录
```
/data/adb/modules/ocpmirror/
├── module.prop            id=ocpmirror  version=v1.0  versionCode=100
├── service.sh             setsid sh $MOD/bin/watch.sh &
├── uninstall.sh
└── bin/
    ├── frida-inject16     从 cammirror 模块拷贝（53MB）
    ├── watch.sh           守护脚本
    ├── pc-send.js         PixelCopy 抓帧 + JPEG + TCP 推流
    └── zoom06.js          自动切 0.6× 超广角
状态目录：/data/local/ocp_mirror/（watch.log / active / injected_pid）
```

### 6.2 手工启停（调试用）
```bash
MOD=/data/adb/modules/ocpmirror
# 停
for p in $(ps -A -o PID,ARGS | grep 'ocpmirror/bin/watch.sh' | grep -v grep | awk '{print $1}'); do kill -9 $p; done
# 起
setsid sh $MOD/bin/watch.sh >/dev/null 2>&1 &
# 单次手动注入
PID=$(pidof com.android.camera | awk '{print $1}')
/data/local/cammirror/bin/frida-inject16 -p $PID -s $MOD/bin/pc-send.js
```
> **重要**：注入时**不要加 `-e`（eternalize）**。长任务脚本用 `-e` 会失败或定时器不可靠（实测反复踩坑）。

### 6.3 重新打包模块 zip（2026-12-17 实测流程，可直接照抄）
沙箱读不到 `/sdcard`，走 `/var/minis/shared`（= 宿主 `/data/user/0/com.openminis.app/files/minis-global/shared`）中转：
```bash
# ① 设备侧：模块目录复制进共享目录（Shizuku 有 root）
android-shizuku-cli exec 'S=/data/user/0/com.openminis.app/files/minis-global/shared; \
  rm -rf $S/ocpmirror_pkg; mkdir -p $S/ocpmirror_pkg; \
  cp -a /data/adb/modules/ocpmirror/. $S/ocpmirror_pkg/; chmod -R a+rX $S/ocpmirror_pkg'

# ② 沙箱侧：打包（zip 保留可执行位）
cd /var/minis/shared/ocpmirror_pkg && zip -qr ../ocpmirror-v1.0-fix.zip .

# ③ 设备侧：归档 + 设权限（/sdcard 上要 u0_a0:media_rw 660）
android-shizuku-cli exec 'S=/data/user/0/com.openminis.app/files/minis-global/shared; D=/sdcard/ocpmirror; \
  cp -f $S/ocpmirror-v1.0-fix.zip $D/; chown 10000:1023 $D/ocpmirror-v1.0-fix.zip; chmod 660 $D/ocpmirror-v1.0-fix.zip; \
  md5sum $D/ocpmirror-v1.0-fix.zip'
```
**打包后必须校验**：`busybox unzip -p <zip> bin/pc-send.js | md5sum` 要等于设备上
`md5sum /data/adb/modules/ocpmirror/bin/pc-send.js`（v1.0-fix 两者都是 `5dabb1b092a46473089bde51664d9a52`）。

### 6.4 卸载 / 回滚
```bash
rm -rf /data/adb/modules/ocpmirror           # 模块
pm uninstall com.opencamerapro               # App
# screen_off_timeout 若被留在 2147483647，恢复：
settings put system screen_off_timeout 600000
```
模块**不写系统分区**，仅脚本 + 注入，删目录即完全恢复。

---

## 七、性能问题（当前未解决）

实测（`/proc/<pid>/stat` 采样 3~4 秒）：

| 场景 | 系统相机进程 CPU |
|---|---|
| 不推帧（仅预览 + 0.6×） | **14%** |
| 注入 pc-send.js（360×580 JPEG q60） | **64%** |
| 只做 PixelCopy、不压缩不发（copy-only） | **91%** |
| 刚重启相机时 | 180%~313%（启动突发） |

结论：**瓶颈是 `PixelCopy` 本身**（GPU→CPU 回读 + 格式转换），不是 JPEG 压缩（压缩仅 5~11ms/帧）。
OCP 侧帧到达间隔：优化前 `avgGap=167ms / maxGap=1424ms`（≈6fps，肉眼卡顿）→ 优化后 `avgGap≈37~50ms`（≈20~26fps）。

已做的优化：
- 抓帧尺寸 540×872 → 360×580（可再降到 300×483）
- OCP 端 `RGB_565` 解码 + `AtomicReference` 只渲染最新帧（丢帧不排队）
- socket `soTimeout(2000)` 防服务端卡死；`setReuseAddress`；ServerSocket 进程级单例
- pc-send 改为「回调里立即请求下一帧」的流水线

可能还能压：
- 进一步降分辨率（320×516）
- 改传 RGB565 原始字节，跳过 JPEG 编解码两边开销
- 用 `PixelCopy.request(SurfaceView, Rect, Bitmap, ...)` 只拷画面中心区域
- 降低请求频率上限（当前 50ms 间隔 ≈ 20fps）

#### 7.1 「帧率不稳定」的实测证据（2026-12-16，mc.log 原文节选）

```
uwMirror: frames=1   avgGap=0ms  maxGap=0ms
uwMirror: client gone (8 frames) java.net.SocketTimeoutException: Read timed out   ← 断连
uwMirror: client connected
uwMirror: client gone (43 frames) java.io.EOFException                            ← 又断一次
uwMirror: client connected
uwMirror: frames=50  avgGap=47ms maxGap=239ms
uwMirror: frames=200 avgGap=42ms maxGap=338ms
uwMirror: frames=700 avgGap=37ms maxGap=394ms     ← 平均值看着还行，最坏 0.4 秒
uwMirror: frames=850 avgGap=38ms maxGap=394ms
```

读法：`avgGap` 37~47ms 只说明「平均 21~27fps」，**`maxGap` 才是体感卡顿的来源**（239→394ms 的尖峰）。
`maxGap` 是**会话内累计最大值**、只增不减，所以它随时间单调抬升属于正常现象，但 394ms 的尖峰确实存在。
另外两次 `client gone`（`SocketTimeoutException` / `EOFException`）说明推流链路本身也会断，
OCP 侧重连后从 `frames=1` 重新计数——**交接后如果要追卡顿，先把这两种现象分开定位**：
① 单次间隔尖峰（PixelCopy 偶发慢帧 / 系统相机掉帧）② 链路断连（socket 超时或相机进程重启）。

**建议的排查顺序**（还没做）：
1. 在 `pc-send.js` 里记录每帧耗时到独立文件，区分「抓帧慢」还是「发送/接收慢」
2. 在 OCP 侧把 `maxGap` 改成滑动窗口（如最近 100 帧的最大值），避免历史尖峰掩盖当前状态
3. 链路断连：确认 `soTimeout(2000)` 是否过短（相机启动/切模式时会停顿 >2s）

---

## 八、遗留任务（按优先级）

### 1) uwMirror 模式下拍照 / 录像（用户当前最关心）
> **现状：完全没有实现。** uwMirror 模式下 OCP 自己不开相机会话，所以它的拍照按钮拍不出东西，
> 系统相机的画面目前**只用于取景**。下面的三条路线都还没写代码，属于「已论证、待开工」。

在 `uwMirror` 模式下 OCP 自己没有相机会话，画面来自系统相机。三条路线：

- **方案 A（推荐）**：Frida 在系统相机进程内**调用它的拍摄入口**（拍照 = 触发快门 listener / capture 接口；录像 = 先切录像模式再开始/停止）
  - 画质与原生一致（多帧合成、HDR 等）
  - 风险：需要逆向 vivo 相机的拍摄类；切模式可能重置变焦（需补发 zoom06）；相机更新后类名可能失效
- **方案 B**：OCP 从推流里抓帧
  - 拍照：让相机进程用最大分辨率（1080×1744）做一次 PixelCopy 传回（≈截图级画质，无合成）
  - 录像：720p JPEG 流 → OCP 端 MediaCodec 编 MP4（帧率≤26fps，画质一般，工作量大）
- **方案 C（混合，推荐落地顺序）**：拍照+录像用 A，取景继续用现有流

**已确认不可行**：另一个 root 进程自己 `openCamera()` 拍摄
（实测 uid=0 → `SecurityException: Unable to find app for caller`；且相机设备独占，非特权客户端拿不到，超广角仍 system only）

### 2) 系统相机 CPU 占用与帧率
见第七节。

### 3) 稳定性
- 内屏相机偶尔被切到后台（`topResumedActivity` 变成 launcher）→ 画面静止。守护已会重拉，但检测/恢复不够及时
- 退出 OCP 后 `screen_off_timeout` 应恢复原值（守护已实现，需回归测试）

### 4) UI 收尾
- 取景画面当前是**镜像**的（需要时在 OCP 端加矩阵翻回）
- 外屏 682×422 上的控件最终布局还没定稿（用户明确说布局未定，要高自定义）

---

## 九、调试速查

```bash
# 看守护在干什么
tail -20 /data/local/ocp_mirror/watch.log

# 看 OCP 侧帧率（avgGap / maxGap）
grep 'uwMirror: frames=' /sdcard/Android/data/com.opencamerapro/files/mc.log | tail -5

# 看谁在内屏前台
dumpsys activity activities | grep topResumedActivity | head -3

# 内屏抓图（display 0 的 id）
screencap -p -d 4630947227182689922 /data/local/tmp/in.png
# 外屏抓图
screencap -p -d 4630946993847360387 /data/local/tmp/out.png
# 注意：display id 会变，用 dumpsys SurfaceFlinger --display-id 查

# 变焦按钮探查（找 ZoomCircleButton 可见实例，按 left 排序）
frida-inject16 -p $(pidof com.android.camera|awk '{print $1}') -s /data/local/tmp/zd.js

# 测抓帧极限
frida-inject16 -p $(pidof com.android.camera|awk '{print $1}') -s /data/local/tmp/pcb.js
```

推理对象（vivo 相机，用于逆向）：
- 变焦按钮：`com.android.camera.ui.commonui.zoomui.widget.circlegroup.ZoomCircleButton`
- 变焦模型：`com.android.camera.ui.commonui.zoomui.base.BaseZoomModelImpl`（`updateZoom` / `dataSubmit`）
- 设置管理：`com.android.camera.setting.SettingManager`（`changeSetting` 仅 1 个重载，未拦截到变焦操作）
- 预览 View：`com.android.camera.ui.previewui.CameraSurfaceView`
- APK：`/system/app/VivoCamera/VivoCamera.apk`（199MB，6 个 dex）

---

## 十、约定与禁忌（务必遵守）

1. **禁止用 `input tap` / 坐标点击**（用户明令）—— 一律「找到真实 View 再 `performClick()`」
2. **禁止篡改系统分区**；模块只放 `/data/adb/modules/`
3. **禁止注入危险系统进程**（不碰 system_server / SurfaceFlinger 等）
4. root 视为常驻（late-load，**重启后需重新提权**）
5. **测试启动应用的操作交给用户**（用户要求：不要自己拉起 App 做界面测试）；
   但命令行级的验证（`am broadcast` 调 shell 通道、抓图、读日志）可以直接做
6. 拉起其它 App 做验证后，**必须把 Minis 拉回前台**（否则 Minis 被系统杀后台）
7. 每轮改动后：编译 → 安装 → 用 shell 通道或抓图验证 → 再归档（附 md5）

---

## 十一、下一步建议（接手第一小时）

1. 确认环境：`pidof com.android.camera`、`tail /data/local/ocp_mirror/watch.log`、
   `grep 'uwMirror: frames=' /sdcard/Android/data/com.opencamerapro/files/mc.log | tail -3`
2. 打开 OCP 的「超广角镜像取景」开关，确认自动流程能起来（约 10 秒出画面）
3. 复现性能数据（第七节），决定是否先解决卡顿（改传 RGB565 或降分辨率）
4. 开始做**方案 A 的拍照**：先探明 vivo 相机的快门/拍摄入口类与方法

---

## 十二、交接验收记录（2026-12-17 09:39–09:50）

### 12.1 逐条核验（对照本文档）

| 文档说法 | 实测 | 结论 |
|---|---|---|
| OpenCameraPro v0.2 已装 | `versionName=0.2 / versionCode=2`，lastUpdate 2026-12-16 09:15 | ✅ |
| APK md5 `75966bea…` | 一致 | ✅ |
| 模块结构 `bin/` + `module.prop/service.sh/uninstall.sh` | 与文档一致（8 个条目） | ✅ |
| 退出 OCP 后 `screen_off_timeout` 恢复 | 当前 = `600000`（正常值） | ✅ 回归通过 |
| 帧率 ~26fps（avgGap 37~50ms） | 最后记录 `frames=850 avgGap=38ms maxGap=394ms` | ✅ |
| 模块 zip 需重新打包 | 旧包内 `pc-send.js`=`84177f72…`，设备上=`5dabb1b0…` | ⚠️ 已修，见 12.4 |
| 源码归档 = 当前源码 | 抽查 `MainActivity.java` / `MirrorPrefs.java` / `preview/Preview.java` / `PostProcessing.java`，md5 与 `/root/oc` **全部一致**；4 个新增类（MirrorPrefs/McLog/McShellReceiver/McScProvider）都在包内 | ✅ |

### 12.2 设备当前残留状态（接手前先知道，都不影响使用）

```
pidof com.opencamerapro        → 空（OCP 当前未运行）
.../files/uwmode               → 1   （12-16 09:15 写入的残留值，OCP 已退出但文件没清）
/data/local/ocp_mirror/active  → 0   （watch.sh 判定：OCP 不在 → 模式关）
watch.sh 守护                  → 存活（pid 8229），空转
com.android.camera             → 存活（pid 9228）
screen_off_timeout             → 600000（正常）
```

`uwmode` 残留 `1` 时，**只要重新打开 OCP 就会按「超广角镜像模式」起流程**；不想要就写 `0`。
本次交接**没有**去改它（属于设备运行状态，按约定不擅自改动）。

### 12.3 接手第一小时（第十一节的落地版，可直接粘贴）

```bash
# 1) 环境自检（只读）
pidof com.android.camera; tail -5 /data/local/ocp_mirror/watch.log
grep 'uwMirror: frames=' /sdcard/Android/data/com.opencamerapro/files/mc.log | tail -3
settings get system screen_off_timeout                 # 期望 600000
md5sum /data/adb/modules/ocpmirror/bin/pc-send.js      # 期望 5dabb1b092a46473089bde51664d9a52

# 2) 功能验证：打开 OCP → 设置 → 调试与实验性 → 超广角镜像取景（App 操作交给用户）
#    约 10 秒内出画面；watch.log 会新增 "start camera on display 0" 与 "inject sender pid="

# 3) 退出 OCP 后复查：watch.log 出现 "screen_off_timeout restored" 与 "mode off: stop camera"
```

### 12.4 本次交接做了 / 没做什么

**做了**
1. 重新打包 `ocpmirror-v1.0-fix.zip`（md5 `c9b483c4e1828c31792b5106ab67b821`），包内 `pc-send.js` 与设备逐字节一致
2. 旧包 `ocpmirror-v1.0.zip` 移入 `/sdcard/ocpmirror/历史版本/`
3. 两个归档目录补 `README.md`（版本表 + 逐文件 md5 + 安装/卸载方法）
4. 更新本文档：归档 md5 表、打包流程（6.3）、本节验收记录

**没做（有意为之）**
- **没有 commit 源码**：`/root/oc` 的 HEAD 仍停在上游 `Update for release.`，本项目 11 个文件的改动全部留在工作区，
  `git diff` 就是「相对上游的全部改动清单」——提交反而抹掉这份最直观的 diff，交接者更难看清改动范围
- **没有动设备状态**：没写 `uwmode`、没重启守护、没刷模块、没启停任何 App
- **没有碰系统分区**（模块只在 `/data/adb/modules/`）

### 12.5 环境快照（沙箱重建时照这个恢复）

```
/root/oc                 OpenCameraPro 源码（等于 handover tar 内容；tar 不含 .git，710 个条目）
/root/dl/buildoc.sh      构建脚本；/root/sdk（android-34/36，build-tools 34/35/36）
/root/gradle-8.13/       Gradle 8.13
/root/dl/oc.log          最近一次构建日志（2026-12-16 09:15）
/root/mcroot/            root 进程试验代码（Api.java / Main.java / OpenTest.java）
文档副本：/root/ocp/OCPMIRROR-交接文档.md、/var/minis/shared/ocpmirror/
```

### 12.6 后续更新：v0.2-fix 装机（2026-12-17 10:36）

把此前**只能靠命令行/广播控制**的几项做成了设置界面开关：

1. **OpenCameraPro →「设备兼容性选项」→「vivo X Flip」**（本次新增的两层子页）
   - 「**超广角取景**」= `preference_uw_mirror` —— uwMirror 取景的**总开关**（此前完全没有 UI 项，只能 `am broadcast … --es k uwmirror --es v 1`）。勾选后立即写 `files/uwmode`=1，并自动重开 App 生效。
   - 「**兼容性 Camera Api2**」= 勾选开关（`persistent=false`，值仍写回 `preference_camera_api`）：勾 = `Camera2API(兼容性)`，不勾 = 普通 Camera2。原生「在线」类别的「相机 API」列表项已隐藏，由它接管。
   - （命名按用户要求：`Camera Api2` 这种大小写、`vivo X Flip`）
2. **「调试与实验性」→「启用 shell 调试通道」正下方**：新增「**（实验性）Provider 高级调试**」= `preference_adv_provider`，默认**关**。
   - 作用：给 exported 的 `McScProvider`（authority `com.opencamerapro.sc`）加闸门，关闭时外部调用一律被拒。
   - ⚠️ **与 ocpmirror 模块完全无关**（模块链路 = `uwmode` 文件 + 45871 端口 + Frida 注入），默认关着不影响模块；真正决定模块能否工作的是上面的「超广角取景」。

**产物与归档**

| 项 | md5 | 说明 |
|---|---|---|
| `OpenCameraPro-v0.2-fix.apk`（6,715,588 B） | `b6b15233933f8201623c037774b94601` | 已装机（12-17 10:36），versionCode 仍为 2 |
| `ocp-src-v0.2-fix.tar.gz`（2,693,518 B，734 条目） | `acea32c75bdd8944c490e966be1590a3` | 源码快照，抽查 5 文件与工作区逐字节一致 |
| 旧 `OpenCameraPro-v0.2.apk` / 旧交接快照 | `75966bea…` / `e38671d4…` | 已移入 `历史版本/`，可回滚 |

**顺带修掉的既有缺陷**：`pro_screen_preview/capture/debug` 这类**不带 `android:fragment`** 的 PreferenceScreen，在老 `PreferenceFragment` 下点击本来进不去子页；本次新增 `onPreferenceTreeClick` 覆盖（只拦截 `pro_screen_*` 且 `getFragment()==null` 的点击），顺带让原有三个 OpenCameraPro 子页首次真正可达。

**未做**：源码仍未 commit（工作区 diff 即"相对上游的改动清单"）；拍照功能仍未实现（方案见 `dev/photo-plan.md`，用户要求暂缓）。
