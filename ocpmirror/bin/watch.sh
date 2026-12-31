#!/system/bin/sh
# ocpmirror watch.sh (v2) —— 守护：OCP 处于外部帧输入模式时，把系统相机拉到内屏、注入「抓帧+快门」脚本、切超广角
#
# v2 新增「外部帧快门」文件握手（三条桥接，全靠 root 权限搬文件，App/相机进程都只碰自己的目录）：
#
#   App(com.opencamerapro) --写-->  $APPDIR/shotreq            内容 = token
#   watch.sh(root)         --读-->  $APPDIR/shotreq  --桥-->  $STATE/shotreq   (chmod 644)
#   pc-send2.js(相机进程)  --读-->  $STATE/shotreq   （在相机进程里派发快门）
#   pc-send2.js(相机进程)  --写-->  $CAMDIR/ocp_lastshot.path  内容 = token<换行>成片绝对路径
#                                  （$CAMDIR = 相机 App 自己的私有目录：外部 + 内部各写一份，双保险）
#   watch.sh(root)         --读-->  $CAMDIR/ocp_lastshot.path --复制成片-->  $APPDIR/lastshot.jpg
#                                                              --写-->  $APPDIR/lastshot.path
#   App                    --读-->  $APPDIR/lastshot.jpg + lastshot.path（应用成片翻转/镜像/旋转后另存相册）
#                                  处理完自己删掉 shotreq / lastshot.jpg / lastshot.path
#
# 为什么 App/相机进程不直接互相读写：Android 11+ 下 App 读不了别人的 Android/data，
# 但 root 谁都能读，所以桥接放在这个 root 守护里（和已有的 uwmode 轮询同一套路）。
#
# 上机安装：cp watch.sh pc-send2.js /data/adb/modules/ocpmirror/bin/ && chmod 755 watch.sh
#          （pc-send2.js 只是被 frida-inject16 -s 读，不用可执行位）
#          然后 kill 掉旧 watcher，KSU 模块的 service.sh 会在下次开机重启它；
#          手动重启：setsid /data/adb/modules/ocpmirror/bin/watch.sh > /dev/null 2>&1 &

MOD=/data/adb/modules/ocpmirror
STATE=/data/local/ocp_mirror
BIN=$MOD/bin/frida-inject16
JS=$MOD/bin/pc-send2.js
ZOOMJS=$MOD/bin/zoom06.js

APPDIR=/sdcard/Android/data/com.opencamerapro/files     # OCP 私有外部目录（root 可读写；App 可读写）
MODE_FILE=$APPDIR/uwmode                                # 兼容旧模块脚本：App 同时写 extframe/uwmode

SHOTREQ=$APPDIR/shotreq                                 # App → 模块：拍照请求
SHOTREQ_B=$STATE/shotreq                                # 模块 → 相机进程：桥接后的请求
SHOTLAST=$STATE/shotlast                                # 已桥接过的 token（去重）

CAMDIR_EXT=/sdcard/Android/data/com.android.camera/files # 相机 App 外部私有目录（root 可读）
CAMDIR_INT=/data/data/com.android.camera/files           # 相机 App 内部目录（root 可读，作为兜底）
TX_EXT=$CAMDIR_EXT/ocp_lastshot.path
TX_INT=$CAMDIR_INT/ocp_lastshot.path

LASTSHOT_JPG=$APPDIR/lastshot.jpg                       # 模块 → App：成片 JPEG 副本
LASTSHOT_PATH=$APPDIR/lastshot.path                     # 模块 → App：token<换行>原片路径

LOG=$STATE/watch.log
mkdir -p $STATE

# 快门桥接和 pid 检测仍每 1 秒运行；昂贵的 dumpsys 常规只每 5 轮运行。
# pid 为空/变化时仍会立即检查，因此相机重启后的重注入不受慢速节拍影响。
CAMERA_TOP_CHECK_EVERY=5
camera_check_in=0
active_last=

log() { echo "$(date '+%F %T') $1" >> $LOG; }

# App 的拍照请求 → 相机进程可读的位置（按内容去重，不需要删文件也能保证只生效一次）
# 把「App 是否在前台」信号桥给相机进程（App 写 files/fg，root 搬一份到状态目录）
# 目的：App 退到后台时让抓帧脚本停手 —— 相机进程的 CPU 大头就在抓帧 + PixelCopy
bridge_fg() {
    SRC=$APPDIR/fg
    [ -f "$SRC" ] || return
    V=$(cat "$SRC" 2>/dev/null | tr -d ' \r\n')
    [ -z "$V" ] && return
    DST=$STATE/fg
    [ "$V" = "$(cat $DST 2>/dev/null | tr -d ' \r\n')" ] && return
    echo "$V" > $DST
    log "fg bridged =$V"
}

bridge_shot() {
    [ -f $SHOTREQ ] || return
    REQ=$(cat $SHOTREQ 2>/dev/null | tr -d ' \r\n')
    [ -z "$REQ" ] && return
    LAST=$(cat $SHOTLAST 2>/dev/null | tr -d ' \r\n')
    [ "$REQ" = "$LAST" ] && return
    echo "$REQ" > $SHOTREQ_B
    chmod 644 $SHOTREQ_B
    echo "$REQ" > $SHOTLAST
    log "shot request bridged token=$REQ"
}

# 相机进程写回的落盘路径 → 把成片 JPEG 复制到 OCP 的目录（App 读自己的目录，避开 scoped storage）
collect_shot() {
    TX=""
    if [ -f $TX_EXT ]; then TX=$(cat $TX_EXT 2>/dev/null); fi
    if [ -z "$TX" ] && [ -f $TX_INT ]; then TX=$(cat $TX_INT 2>/dev/null); fi
    [ -z "$TX" ] && return
    rm -f $TX_EXT $TX_INT
    TOK=$(echo "$TX" | sed -n 1p | tr -d ' \r\n')
    P=$(echo "$TX" | sed -n 2p | tr -d ' \r\n')
    [ -z "$P" ] && { log "shot result: empty path token=$TOK"; return; }
    [ -f "$P" ] || { log "shot result: photo missing $P"; return; }
    if cp -f "$P" $LASTSHOT_JPG; then
        chmod 644 $LASTSHOT_JPG
        { echo "$TOK"; echo "$P"; } > $LASTSHOT_PATH
        chmod 644 $LASTSHOT_PATH
        log "shot result bridged token=$TOK size=$(wc -c < $LASTSHOT_JPG) src=$P"
    else
        log "shot result: copy fail $P"
    fi
}

log "watcher started pid=$$"
# 日志轮转：启动时若单个日志超过 512KB 就清空，避免长期运行把 /data/local 写满
for LF in $STATE/watch.log $STATE/frida.log; do
    [ -f "$LF" ] || continue
    SZ=$(wc -c < "$LF" 2>/dev/null || echo 0)
    if [ "$SZ" -gt 524288 ] 2>/dev/null; then : > "$LF"; fi
done

while true; do
    OCP=$(pidof com.opencamerapro 2>/dev/null | awk '{print $1}')
    MODE=$(cat $MODE_FILE 2>/dev/null | tr -d ' \r\n')
    if [ "$MODE" != "1" ] || [ -z "$OCP" ]; then MODE=0; fi
    if [ "$MODE" != "$active_last" ]; then
        echo "$MODE" > $STATE/active
        active_last=$MODE
    fi

    if [ "$MODE" = "1" ]; then
        # 延长熄屏超时（内屏 10 分钟会睡，睡了相机就停帧）
        if [ ! -f $STATE/timeout_orig ]; then
            settings get system screen_off_timeout > $STATE/timeout_orig 2>/dev/null
            settings put system screen_off_timeout 2147483647 2>/dev/null
            log "screen_off_timeout saved+raised"
        fi
        # 0) 外部帧快门握手（每轮都跑，最迟 1 秒内响应 App 的快门）
        bridge_fg
        bridge_shot
        collect_shot
        # 1) 每轮都做低成本的 pid 检测；pid 异常/变化时立即做前台检查并走重注入。
        PID=$(pidof com.android.camera 2>/dev/null | awk '{print $1}')
        LASTPID=$(cat $STATE/injected_pid 2>/dev/null)
        if [ "$camera_check_in" -le 0 ] || [ -z "$PID" ] || [ "$PID" != "$LASTPID" ]; then
            # dumpsys 会跨 Binder 调用 system_server，不再每秒执行；稳定时调用量降低 80%。
            TOP=$(dumpsys activity activities 2>/dev/null | grep 'topResumedActivity' | grep -c 'com.android.camera')
            if [ "$TOP" = "0" ]; then
                am start --display 0 -n com.android.camera/.CameraActivity >/dev/null 2>&1
                echo 1 > $STATE/we_started
                log "start camera on display 0"
                sleep 2
                PID=$(pidof com.android.camera 2>/dev/null | awk '{print $1}')
            fi
            camera_check_in=$CAMERA_TOP_CHECK_EVERY
        fi
        # 2) 相机进程：按 pid 变化注入「抓帧+快门」脚本（仍最迟 1 秒发现新 pid）。
        if [ -n "$PID" ] && [ "$PID" != "$LASTPID" ]; then
            # 抓帧+快门脚本的 console.log 落到 $STATE/frida.log（排查用：grep '[s2]'）
            # 注意：相机刚启动就注入会被拒（agent 加载失败，甚至把进程搞崩），所以延后注入，
            # 注入后校验 frida.log 里有没有 "[s2] loaded pid=$PID"，失败就把 injected_pid 删掉，
            # 下一轮循环会当成"新 pid"再试一次（自愈重试，不必人工重装）。
            (
                sleep 12
                $BIN -p $PID -s $JS >> $STATE/frida.log 2>&1 &
                sleep 6
                if grep -q "loaded pid=$PID" $STATE/frida.log 2>/dev/null; then
                    log "inject ok pid=$PID"
                    # 注入成功后再等相机 UI 起来，程序化切到 0.6x 超广角（Frida 找变焦按钮 performClick，不用触摸坐标）
                    sleep 5
                    $BIN -p $PID -s $ZOOMJS >/dev/null 2>&1
                else
                    log "inject failed pid=$PID -> will retry"
                    rm -f $STATE/injected_pid
                fi
            ) &
            echo "$PID" > $STATE/injected_pid
            log "inject queued pid=$PID (delay 12s)"
        fi
        camera_check_in=$((camera_check_in - 1))
    else
        camera_check_in=0
        rm -f $STATE/injected_pid
        if [ -f $STATE/timeout_orig ]; then
            settings put system screen_off_timeout "$(cat $STATE/timeout_orig 2>/dev/null || echo 600000)" 2>/dev/null
            rm -f $STATE/timeout_orig
            log "screen_off_timeout restored"
        fi
        if [ -f $STATE/we_started ]; then
            log "mode off: stop camera"
            am force-stop com.android.camera >/dev/null 2>&1
            rm -f $STATE/we_started
        fi
        # 关模式时清掉握手残留，避免下次打开时 App 处理到上一轮的旧成片
        rm -f $SHOTREQ $SHOTREQ_B $SHOTLAST $LASTSHOT_JPG $LASTSHOT_PATH $TX_EXT $TX_INT 2>/dev/null
    fi
    sleep 1
done
