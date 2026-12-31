'use strict';
/*
 * pc-send2.js —— 「抓帧 + 外部快门」二合一（ocpmirror 模块 v2）
 *
 * 在原 pc-send.js 基础上新增：
 *   1) 落盘回调 hook（BaseOnStoreCompletedListener.onStoreCompleted → getPath()）—— 最早安装
 *   2) 快门派发：轮询 /data/local/ocp_mirror/shotreq（App 写 files/shotreq → watch.sh(root) 桥过来），
 *      看到新 token 就按已验证链路派发：ModuleController.handleEvent(EVENT_VIEW_SHUTTER_BUTTON_CLICK)
 *   3) 回写结果：把落盘路径写到相机 App 自己的私有目录（模块 watch.sh 再搬到 OCP 的 files/ 里）
 *
 * 为什么快门要合进这个脚本（而不是第二次 frida-inject）：
 *   实测「同一相机进程二次注入会被拒」（每轮必须换新 pid），而本脚本已经长期驻留在相机进程里，
 *   所以由它自己处理拍照请求是唯一稳的做法；顺带也避开单次注入 ~30 秒的限制。
 *
 * 注入姿势（和原来一样，不改）：
 *   am force-stop com.android.camera
 *   am start --display 0 -n com.android.camera/.CameraActivity
 *   等 ~22 秒
 *   setsid <frida-inject16> -p <PID> -s pc-send2.js > 日志 2>&1 < /dev/null &
 *
 * 线程模型（重要）：所有跟相机的交互（Java.choose / canCapture / handleEvent）都跑在 Frida 的 JS 线程上，
 * 但每次 tick 都很快（不阻塞），所以抓帧发送那条 Java 线程上的回调不会被饿死 —— 取景框在拍照前后照常刷新。
 */
function L(m) { try { console.log('[s2] ' + m); } catch (e) {} }

var SHOTREQ = '/data/local/ocp_mirror/shotreq';             // 模块(root) 桥过来的拍照请求（内容 = token）
var ACTIVE_FILE = '/data/local/ocp_mirror/active';          // 模块维护：本模式是否在用（抓帧开关）
var FG_FILE = '/data/local/ocp_mirror/fg';                  // watch.sh(root) 桥过来的「App 是否前台」信号(1/0)
var TX_EXTERNAL = '/sdcard/Android/data/com.android.camera/files/ocp_lastshot.path';
var TX_INTERNAL = '/data/data/com.android.camera/files/ocp_lastshot.path';
var TICK_MS = 300;          // 轮询/状态机节拍
var READY_WAIT_MS = 8000;   // 等 canCapture()==true 的最长时间
var AFTER_WAIT_MS = 6000;   // 每次派发后等落盘
var MAX_DISPATCH = 3;       // 最多派发次数

// 抓帧性能参数：完成一帧（含发送）后至少等 90ms 再请求下一帧，硬上限约 11.1fps。
// 实际 fps = 1000 / (90 + PixelCopy + JPEG + send)，预计约 8~10fps。
var FRAME_DELAY_MS = 90;
var INACTIVE_POLL_MS = 500; // 外部帧模式关闭时只低频检查 active
var ACTIVE_CACHE_MS = 500;  // 避免每帧都打开一次 /data/local/ocp_mirror/active
var CAPTURE_WIDTH = 240;    // 原 300x483；等比例降到 240x386，像素数减少 36.1%
var CAPTURE_HEIGHT = 386;
var JPEG_QUALITY = 55;      // 协议仍为 JPEG；降低码率，不把“降质量”当作主要降 CPU 手段
var FRAME_STATS_EVERY = 30; // 每 30 次成功抓帧合并写一行统计，不增加逐帧日志

Java.perform(function () {
    L('loaded pid=' + Process.id);
    var Thread2 = Java.use('java.lang.Thread');
    var Integer = Java.use('java.lang.Integer');
    var File = Java.use('java.io.File');
    var FileWriter = Java.use('java.io.FileWriter');

    function readText(path) {
        try {
            var f = File.$new(path);
            if (!f.exists()) return null;
            var fr = Java.use('java.io.FileReader').$new(path);
            var br = Java.use('java.io.BufferedReader').$new(fr);
            var line = br.readLine();
            br.close(); fr.close();
            return line == null ? null : String(line).trim();
        } catch (e) { return null; }
    }

    function writeText(path, text) {
        try {
            var f = File.$new(path);
            if (f.getParentFile() !== null) f.getParentFile().mkdirs();
            var fw = FileWriter.$new(f, false);
            // 注意：本机 ART 上 Frida 没有解析出 FileWriter.write(String) 这个重载，
            // 直接 fw.write(text) 会抛 "argument types do not match any of: write(int) /
            // write(String,int,int) / write(char[],int,int)"，结果是文件被建成 0 字节、静默失败。
            // 因此必须用带 offset/len 的那个重载。
            var s = String(text);
            fw.write(s, 0, s.length);
            fw.flush(); fw.close();
            return true;
        } catch (e) { L('writeText fail ' + path + ' ' + e); return false; }
    }

    var activeCache = false, activeReadAt = 0;
    function activeOn() {
        var now = Date.now();
        if (activeReadAt === 0 || now - activeReadAt >= ACTIVE_CACHE_MS) {
            var v = readText(ACTIVE_FILE);
            activeCache = (v !== null && v === '1');
            activeReadAt = now;
        }
        return activeCache;
    }

    // 「App 是否在前台」：文件不存在时按"前台"处理（老流程/刚启动时不要误停抓帧）
    var fgCache = true, fgReadAt = 0;
    function fgOn() {
        var now = Date.now();
        if (fgReadAt === 0 || now - fgReadAt >= ACTIVE_CACHE_MS) {
            var v = readText(FG_FILE);
            fgCache = (v === null || v === '1');
            fgReadAt = now;
        }
        return fgCache;
    }

    // ===================== 1) 落盘回调：拿成片路径 =====================
    // 必须最早安装（下面等 SurfaceView 失败会提前 return，但快门通路要还在）
    var storePath = null;
    try {
        var CB = Java.use('com.android.camera.module.photobase.BaseOnStoreCompletedListener');
        CB.onStoreCompleted.overloads.forEach(function (ov) {
            ov.implementation = function () {
                var r = ov.apply(this, arguments);
                try {
                    var a0 = arguments.length > 0 ? arguments[0] : null;
                    if (a0 !== null) {
                        var p = a0.getPath();
                        if (p !== null && String(p).length > 0) {
                            storePath = String(p);
                            L('PHOTO_PATH=' + storePath);
                        }
                    }
                } catch (e) {}
                return r;
            };
        });
        L('hook STORE ok');
    } catch (e) { L('hook STORE fail ' + e); }

    // ===================== 2) 快门派发状态机（跑在 JS 线程的短 tick 上） =====================
    var Event = Java.use('com.android.camera.utils.event.Event');
    var ETV = Java.use('com.android.camera.utils.event.EventTypeView');

    var lastToken = readText(SHOTREQ);   // 启动时已存在的 token 视为“已处理”，避免注入瞬间误拍一张
    var shotToken = null;
    var state = 'IDLE';                  // IDLE | WAIT_READY | WAIT_STORE
    var ctrl = null, spp = null, myEvent = null;
    var attempts = 0, deadline = 0, t0 = 0;

    function el() { return t0 > 0 ? ((Date.now() - t0) / 1000).toFixed(1) + 's' : '0s'; }

    function findTargets() {
        ctrl = null; spp = null;
        try {
            Java.choose('com.android.camera.module.ModuleController', {
                onMatch: function (v) { if (ctrl === null) ctrl = v; }, onComplete: function () {}
            });
        } catch (e) { L('choose ModuleController fail ' + e); }
        try {
            Java.choose('com.android.camera.photo.module.state.StatePreviewing_Photo', {
                onMatch: function (v) { if (spp === null) spp = v; }, onComplete: function () {}
            });
        } catch (e) { L('choose StatePreviewing_Photo fail ' + e); }
    }

    function finishShot(path, why) {
        if (path !== null && path !== undefined) {
            var txt = shotToken + '\n' + path + '\n';
            var ok1 = writeText(TX_EXTERNAL, txt);
            var ok2 = writeText(TX_INTERNAL, txt);
            L('RESULT OK token=' + shotToken + ' path=' + path + ' ext=' + ok1 + ' int=' + ok2 + ' @' + el());
        } else {
            L('RESULT FAIL token=' + shotToken + ' why=' + why + ' @' + el());
        }
        state = 'IDLE';
        ctrl = null; spp = null; myEvent = null;
        attempts = 0; deadline = 0;
        storePath = null;
        shotToken = null;
    }

    function startShot(token) {
        t0 = Date.now();
        shotToken = token;
        storePath = null;
        findTargets();
        if (ctrl === null) { finishShot(null, 'no ModuleController'); return; }
        try {
            myEvent = Event.obtain(ETV.EVENT_VIEW_SHUTTER_BUTTON_CLICK.value,
                    Java.array('java.lang.Object', [Integer.valueOf(0)]));
        } catch (e) { finishShot(null, 'event obtain fail ' + e); return; }
        attempts = 0;
        deadline = Date.now() + READY_WAIT_MS;
        state = 'WAIT_READY';
        L('shot start token=' + token + ' spp=' + (spp !== null ? 'ok' : 'none'));
    }

    function dispatch() {
        attempts++;
        try {
            ctrl.handleEvent(myEvent);
            L('dispatch#' + attempts + ' handleEvent @' + el());
        } catch (e) { L('dispatch#' + attempts + ' err ' + e); }
        deadline = Date.now() + AFTER_WAIT_MS;
        state = 'WAIT_STORE';
    }

    function tickShot() {
        if (state === 'IDLE') {
            var tok = readText(SHOTREQ);
            if (tok !== null && tok === lastToken) return;      // 老请求，忽略
            if (tok !== null) { lastToken = tok; startShot(tok); }
            return;
        }
        if (state === 'WAIT_READY') {
            if (storePath !== null) { finishShot(storePath, 'ok'); return; }
            var cc = null;
            try { cc = (spp === null) ? null : spp.canCapture(); } catch (e) { cc = null; }
            if (cc === true) { L('canCapture=true @' + el()); dispatch(); return; }
            if (Date.now() > deadline) { L('warn: canCapture 未就绪，仍尝试派发'); dispatch(); }
            return;
        }
        if (state === 'WAIT_STORE') {
            if (storePath !== null) { finishShot(storePath, 'ok'); return; }
            if (Date.now() > deadline) {
                if (attempts < MAX_DISPATCH) { L('retry dispatch @' + el()); dispatch(); }
                else { finishShot(null, 'no store after ' + attempts + ' dispatches'); }
            }
        }
    }

    setInterval(function () {
        try { tickShot(); } catch (e) { L('tick fail ' + e); }
    }, TICK_MS);
    L('shot state machine started, lastToken=' + lastToken);

    // ===================== 3) 抓帧发送（原 pc-send.js 逻辑，未改动） =====================
    var sv = null;
    for (var w = 0; w < 40 && sv === null; w++) {
        Java.choose('android.view.SurfaceView', {
            onMatch: function (v) {
                try { if (v.getClass().getName().indexOf('CameraSurfaceView') >= 0) sv = v; } catch (e) {}
            },
            onComplete: function () {}
        });
        if (sv === null) Thread2.sleep(500);
    }
    if (sv === null) { L('no CameraSurfaceView after wait (抓帧关闭，快门通路仍可用)'); return; }
    L('found surfaceview');

    var Bitmap = Java.use('android.graphics.Bitmap');
    var CF = Java.use('android.graphics.Bitmap$CompressFormat');
    var PixelCopy = Java.use('android.view.PixelCopy');
    var HandlerThread = Java.use('android.os.HandlerThread');
    var ht = HandlerThread.$new('pcsend');
    ht.start();
    var handler = Java.use('android.os.Handler').$new(ht.getLooper());
    var bw = CAPTURE_WIDTH, bh = CAPTURE_HEIGHT;
    var bmp = Bitmap.createBitmap(bw, bh, Java.use('android.graphics.Bitmap$Config').ARGB_8888.value);
    var baos = Java.use('java.io.ByteArrayOutputStream').$new(); // 复用内部缓冲；writeTo 避免 toByteArray 拷贝

    var sock = null, out = null, connecting = false;
    function doConnect() {
        try {
            if (sock !== null) { try { sock.close(); } catch (e) {} }
            sock = Java.use('java.net.Socket').$new('127.0.0.1', 45871);
            sock.setTcpNoDelay(true); // 4 字节头 + JPEG 小包不等 Nagle，降低 localhost 尾延迟
            out = Java.use('java.io.DataOutputStream').$new(sock.getOutputStream());
            L('connected');
        } catch (e) { sock = null; out = null; L('connect fail ' + e); }
        connecting = false;
    }
    var connRunnable = Java.registerClass({
        name: 'com.minis.mc.ConnRunnable2',
        implements: [Java.use('java.lang.Runnable')],
        methods: { run: function () { doConnect(); } }
    }).$new();
    function connect() {
        if (connecting) return;
        connecting = true;
        try { Java.use('java.lang.Thread').$new(connRunnable).start(); } catch (e) { connecting = false; L('thread fail ' + e); }
    }

    var frames = 0, lastReqT = 0, lastSendT = 0, copyFails = 0;
    var frameInFlight = false, reqRef = null;
    var statCopies = 0, statSent = 0, statGaps = 0, statWindowT = Date.now();
    var grabSum = 0, grabMax = 0, encodeSum = 0, encodeMax = 0;
    var sendSum = 0, sendMax = 0, gapSum = 0, gapMax = 0, bytesSum = 0;

    function statAvg(sum, count) { return count > 0 ? (sum / count).toFixed(1) : 'na'; }
    function resetFrameStats(now) {
        statCopies = 0; statSent = 0; statGaps = 0; statWindowT = now;
        grabSum = 0; grabMax = 0; encodeSum = 0; encodeMax = 0;
        sendSum = 0; sendMax = 0; gapSum = 0; gapMax = 0; bytesSum = 0;
    }
    function logFrameStats(now) {
        var winFps = statCopies * 1000 / Math.max(1, now - statWindowT);
        L('stats copies=' + statCopies + ' sent=' + statSent + ' total=' + frames +
          ' grab avg=' + statAvg(grabSum, statCopies) + 'ms max=' + grabMax + 'ms' +
          ' enc avg=' + statAvg(encodeSum, statSent) + 'ms max=' + encodeMax + 'ms' +
          ' send avg=' + statAvg(sendSum, statSent) + 'ms max=' + sendMax + 'ms' +
          ' gap avg=' + statAvg(gapSum, statGaps) + 'ms max=' + (statGaps > 0 ? gapMax : 'na') + 'ms' +
          ' jpg avg=' + statAvg(bytesSum, statSent) + 'B fps=' + winFps.toFixed(1));
        resetFrameStats(now);
    }

    var listenerCls = Java.registerClass({
        name: 'com.minis.mc.SendListener2',
        implements: [Java.use('android.view.PixelCopy$OnPixelCopyFinishedListener')],
        methods: {
            onPixelCopyFinished: function (result) {
                var callbackT = Date.now();
                try {
                    if (result !== 0) {
                        copyFails++;
                        if (copyFails === 1 || copyFails % 30 === 0) L('copy fail ' + result + ' count=' + copyFails);
                        return; // finally 仍会续排，避免一次 PixelCopy 错误后永久停帧
                    }
                    var grabMs = Math.max(0, callbackT - lastReqT);
                    statCopies++;
                    grabSum += grabMs;
                    if (grabMs > grabMax) grabMax = grabMs;

                    if (out === null) connect();
                    if (out !== null) {
                        try {
                            var enc0 = Date.now();
                            baos.reset();
                            var compressed = bmp.compress(CF.JPEG.value, JPEG_QUALITY, baos);
                            var bytes = baos.size();
                            var encodeMs = Date.now() - enc0;
                            if (!compressed || bytes <= 0) throw 'JPEG encode failed';

                            var send0 = Date.now();
                            out.writeInt(bytes);       // 协议不变：big-endian int32 长度
                            baos.writeTo(out);         // 协议不变：紧随其后的 JPEG 字节
                            out.flush();
                            var doneT = Date.now();
                            var sendMs = doneT - send0;

                            frames++; statSent++;
                            encodeSum += encodeMs; if (encodeMs > encodeMax) encodeMax = encodeMs;
                            sendSum += sendMs; if (sendMs > sendMax) sendMax = sendMs;
                            bytesSum += bytes;
                            if (lastSendT > 0) {
                                var gapMs = doneT - lastSendT;
                                statGaps++; gapSum += gapMs;
                                if (gapMs > gapMax) gapMax = gapMs;
                            }
                            lastSendT = doneT;
                        } catch (e) {
                            L('send fail ' + e);
                            try { if (sock !== null) sock.close(); } catch (ignored) {}
                            sock = null; out = null;
                        }
                    }
                    if (statCopies % FRAME_STATS_EVERY === 0) logFrameStats(Date.now());
                } catch (e) {
                    L('frame callback fail ' + e);
                } finally {
                    // 唯一的正常续排点：抓帧、JPEG 编码、socket 发送全部完成后才允许下一帧。
                    frameInFlight = false;
                    scheduleNext();
                }
            }
        }
    });
    var listener = listenerCls.$new();

    var ReqRunnable = Java.registerClass({
        name: 'com.minis.mc.ReqRunnable2',
        implements: [Java.use('java.lang.Runnable')],
        methods: {
            run: function () {
                if (frameInFlight) return; // 防御重复 post：绝不允许两个 PixelCopy/send 重叠
                if (!activeOn() || !fgOn() || sv === null) {
                    // 模式关 / App 退到后台 / 没有目标视图：都不抓帧（后台停抓是省 CPU 的大头）
                    handler.postDelayed(reqRef, INACTIVE_POLL_MS);
                    return;
                }
                frameInFlight = true;
                lastReqT = Date.now();
                try {
                    PixelCopy.request(sv, bmp, listener, handler);
                } catch (e) {
                    frameInFlight = false;
                    L('req fail ' + e);
                    scheduleNext();
                }
            }
        }
    });
    reqRef = ReqRunnable.$new();
    function scheduleNext() {
        // 从上一帧完成点起计时；不再用“处理耗时 + 50ms”的无上限调度。
        handler.postDelayed(reqRef, FRAME_DELAY_MS);
    }
    handler.post(reqRef);
    L('frame scheduler started delay=' + FRAME_DELAY_MS + 'ms capture=' + bw + 'x' + bh + ' quality=' + JPEG_QUALITY);
});
