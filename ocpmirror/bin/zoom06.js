'use strict';
/*
 * zoom06.js —— 把 vivo 相机变焦档切到 0.6×（超广角）
 * 找到变焦档位按钮视图（ZoomCircleButton），按从左到右排序取第 0 个，主线程 performClick。
 * 注意：frida-inject -e 永久化后定时器不一定可靠，这里用同步重试 + handler.post 立即执行。
 */
function L(m) { try { console.log('[z06] ' + m); } catch (e) {} }
Java.perform(function () {
    L('loaded pid=' + Process.id);
    var Thread = Java.use('java.lang.Thread');
    var handler = Java.use('android.os.Handler').$new(Java.use('android.os.Looper').getMainLooper());
    var done = false;

    for (var t = 0; t < 40 && !done; t++) {
        try {
            var btns = [];
            Java.choose('com.android.camera.ui.commonui.zoomui.widget.circlegroup.ZoomCircleButton', {
                onMatch: function (v) {
                    try { if (v.getVisibility() === 0 && v.getWidth() > 0) btns.push(v); } catch (e) {}
                },
                onComplete: function () {}
            });
            if (btns.length >= 2) {
                btns.sort(function (a, b) { return a.getLeft() - b.getLeft(); });
                var target = btns[0];
                L('click 0.6x btn left=' + target.getLeft() + ' btns=' + btns.length);
                var R = Java.registerClass({
                    name: 'com.minis.mc.Zoom06Click' + Date.now(),
                    implements: [Java.use('java.lang.Runnable')],
                    methods: {
                        run: function () {
                            try { L('performClick -> ' + target.performClick()); } catch (e) { L('click err ' + e); }
                        }
                    }
                });
                handler.post(R.$new());
                Thread.sleep(400);
                done = true;
                try {
                    var fw = Java.use('java.io.FileWriter').$new('/data/local/ocp_mirror/zoom06.done', false);
                    fw.write('1\n'); fw.close();
                } catch (e) {}
                break;
            }
        } catch (e) { L('attempt err ' + e); }
        Thread.sleep(500);
    }
    L(done ? 'zoomed' : 'gave up');
});
