package net.sourceforge.opencamera;

import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicReference;

/** 魔镜相机「外部帧输入」取景框源 —— 让外部帧成为 Preview/UI 的一等公民。
 *
 *  <p>背景：本模式下 App 不建相机会话（Preview.onResume() 直接跳过开相机），取景画面由外部推入：
 *  ocpmirror 模块把系统相机拉到内屏 → Frida 注入的脚本 PixelCopy 抓帧 → JPEG（4 字节长度前缀）
 *  → TCP 127.0.0.1:45871 → App 解码成 RGB_565 显示。以前这段逻辑散落在 MainActivity
 *  （mcOfferFrame / mcStartMirrorServer + 一个被特殊对待的 ImageView），UI 层（快门/HUD/网格/变焦/
 *  方向校准）没法自然复用。
 *
 *  <p>本类把这条"外部帧源"收口成一个对象：
 *  <ul>
 *    <li>显示层仍是 ImageView（不伪造 CameraController），但它由本对象持有与管理；</li>
 *    <li>帧口沿用 45871 长度前缀 JPEG 协议（模块侧脚本不用改抓帧部分）；</li>
 *    <li>预览变换（MirrorPrefs.previewMirror / previewFlip，与相机预览路径同一语义）在 Bitmap 层做，
 *        见 {@link #applyPreviewTransform(Bitmap)} 的说明；</li>
 *    <li>状态查询统一（是否有帧/帧尺寸/帧计数/是否镜像/是否已连接），Preview 通过
 *        {@code mcAttachExtFrame()} 登记后对外只暴露这一套 API；</li>
 *    <li>快门：requestShot() 用「文件握手」请求模块派发系统相机快门（见下面文件约定）；
 *        结果由模块回写成 JPEG 副本 + 原始路径，App 侧应用成片变换（镜像/翻转/旋转）后另存到相册。</li>
 *  </ul>
 *
 *  <p>与模块(root)的握手文件（都在 App 自己的外部私有目录 files/ 下）：
 *  <pre>
 *   shotreq        App   → 模块(root)：拍照请求，内容 = token（单调递增字符串）
 *   lastshot.jpg   模块  → App      ：成片 JPEG 副本（App 只读自己目录，避开 scoped storage 限制）
 *   lastshot.path  模块  → App      ：第 1 行 token，第 2 行 原始照片绝对路径
 *  </pre>
 */
public class ExtFrameSource {
    private static final String TAG = "ExtFrameSource";

    /** 外部帧 TCP 端口：模块侧 pc-send 脚本里写死的 45871，不要改。 */
    public static final int PORT = 45871;

    private static final String FILE_FG = "fg";       // App 是否在前台(1/0)，供模块侧降速/停抓用
    private static final String FILE_SHOT_REQ = "shotreq";
    private static final String FILE_SHOT_JPG = "lastshot.jpg";
    private static final String FILE_SHOT_PATH = "lastshot.path";
    private static final long SHOT_POLL_MS = 400;
    private static final long SHOT_TIMEOUT_MS = 20000;
    /** 外部帧成片另存时的文件名后缀（与系统相机原片区分，避免动到厂商相册记录） */
    private static final String OUTPUT_SUFFIX = "_MCP";

    // ---- 进程级状态：服务端与取景视图都只在进程里存在一份（App 被重建时重新指向新视图） ----
    private static ExtFrameSource s_instance;
    private static volatile ImageView s_view;
    private static volatile boolean s_paused = false;
    private static volatile boolean s_server_started = false;
    private static volatile boolean s_poll_started = false;
    private static volatile boolean s_client_connected = false;
    private static volatile long s_last_frame_ms = 0;
    private static volatile int s_frame_w = 0, s_frame_h = 0;
    private static volatile int s_frame_count = 0;
    private static final AtomicReference<Bitmap> s_pending_frame = new AtomicReference<>();
    private static volatile boolean s_ui_busy = false;
    private static volatile FrameListener s_frame_listener;
    private static long s_shot_seq = 0;
    private static volatile String s_shot_token = null;
    private static volatile long s_shot_request_ms = 0;
    private static volatile boolean s_shot_pending = false;
    private static volatile String s_last_result_token = "";

    private final Context app_context;
    private final Handler ui_handler = new Handler(Looper.getMainLooper());

    /** 后续功能（HUD / 网格 / 变焦 / 缩略图 / 人脸…）可以注册它拿帧。
     *  回调里拿到的 bitmap 是「已应用预览翻转/镜像」的帧的副本，调用方用完请自行 recycle()。
     *  默认没有监听器，注册了才会有一次拷贝开销。 */
    public interface FrameListener {
        void onFrame(Bitmap frame);
    }

    public static synchronized ExtFrameSource get(MainActivity activity) {
        if (s_instance == null) {
            s_instance = new ExtFrameSource(activity);
        }
        return s_instance;
    }

    private ExtFrameSource(MainActivity activity) {
        this.app_context = activity.getApplicationContext();
    }

    // ============================ 视图挂载 / 启动 ============================

    /** 把取景视图挂到 R.id.preview 容器里（替代原来的 mcSetupMirrorView 手工塞 ImageView）。
     *  重复调用（App 重建）时会先清空容器再挂新的视图，并让服务端指向新视图。 */
    public void attach(ViewGroup parent) {
        if (parent == null) {
            McLog.w("uwMirror: no preview container");
            return;
        }
        parent.removeAllViews();
        ImageView v = new ImageView(parent.getContext());
        v.setBackgroundColor(0xFF000000);
        v.setScaleType(ImageView.ScaleType.FIT_CENTER);
        parent.addView(v, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        s_view = v;
        McLog.w("uwMirror: image view added");
    }

    /** 启动帧服务端 + 结果轮询（进程内只启动一次）。 */
    public void start() {
        if (!s_server_started) {
            s_server_started = true;
            startServer();
        }
        if (!s_poll_started) {
            s_poll_started = true;
            startPoll();
        }
        // 冷启动/重建时清掉上一轮残留的握手文件，避免把旧的成片再加工一遍（有请求在飞就不清）
        if (!s_shot_pending) {
            cleanupHandshake();
        }
    }

    /** 设置页返回 / 相机重开请求在外部帧模式下被替代（`Preview.reopenCamera()` 会调它）：
     *  服务端是进程级常驻、无需重启；视图还在就什么都不做，若已被 `detach()` 摘掉（Activity 重建途中）
     *  就用当前 Activity 的预览容器重挂一次。 */
    public void resume() {
        s_paused = false;
        writeFg(true);
        start();
        if (s_view == null) {
            try {
                MainActivity a = MainActivity.mcGetActivity();
                if (a != null) {
                    ViewGroup pv = (ViewGroup) a.findViewById(R.id.preview);
                    if (pv != null) {
                        attach(pv);
                        McLog.w("uwMirror: ext frame re-attached on resume");
                    }
                }
            } catch (Throwable t) {
                McLog.w("ext frame resume fail " + t);
            }
        }
    }

    /** App 退到后台：停止消费/渲染帧，并写 files/fg=0 让模块侧知道可以降速/停抓（两边一起省 CPU）。 */
    public void pause() {
        s_paused = true;
        writeFg(false);
        Bitmap pending = s_pending_frame.getAndSet(null);
        if (pending != null) { try { pending.recycle(); } catch (Throwable t) { } }
        McLog.w("uwMirror: ext frame paused (background)");
    }

    /** 写「App 是否前台」信号文件（App 私有目录 files/fg，内容 1/0）；模块(root) 会把它桥到 /data/local/ocp_mirror/fg。 */
    private void writeFg(boolean on) {
        try {
            File f = new File(app_context.getExternalFilesDir(null), FILE_FG);
            FileOutputStream fo = new FileOutputStream(f);
            fo.write((on ? "1" : "0").getBytes());
            fo.close();
        } catch (Throwable t) {
            McLog.w("fg write fail " + t);
        }
    }

    /** Activity 销毁时把取景视图断开（进程级服务端继续留着，等新 Activity attach 上来再指向新视图）。 */
    public void detach() {
        s_view = null;
        Bitmap pending = s_pending_frame.getAndSet(null);
        if (pending != null) {
            try {
                pending.recycle();
            } catch (Throwable t) {
            }
        }
    }

    /** 本模式是否已挂载（外部帧取景框在用）。 */
    public boolean isActive() {
        return s_view != null;
    }

    /** 外部推帧方是否已连上。 */
    public boolean isConnected() {
        return s_client_connected;
    }

    /** 是否「可拍」：已连上且最近 3 秒内有帧。 */
    public boolean isReady() {
        return s_client_connected && (System.currentTimeMillis() - s_last_frame_ms) < 3000;
    }

    public int getFrameWidth() {
        return s_frame_w;
    }

    public int getFrameHeight() {
        return s_frame_h;
    }

    public int getFrameCount() {
        return s_frame_count;
    }

    /** 取景框是否有画面（相机会话或外部帧任一在供帧）。 */
    public boolean hasFrame() {
        return s_frame_count > 0;
    }

    /** 预览是否镜像/翻转：直接就是 MirrorPrefs 的开关（与相机预览路径同一套语义）。 */
    public boolean isPreviewMirrored() {
        return MirrorPrefs.previewMirror;
    }

    public boolean isPreviewFlipped() {
        return MirrorPrefs.previewFlip;
    }

    /** 取景框宽高比（0 表示还不知道），后续网格/取景框对齐可以直接用。 */
    public float getFrameAspect() {
        if (s_frame_w <= 0 || s_frame_h <= 0) {
            return 0f;
        }
        return s_frame_w / (float) s_frame_h;
    }

    public void setFrameListener(FrameListener listener) {
        s_frame_listener = listener;
    }

    // ============================ 帧接收与显示 ============================

    private void startServer() {
        Thread th = new Thread(() -> {
            ServerSocket ss = null;
            while (true) {
                try {
                    if (ss == null) {
                        ss = new ServerSocket();
                        ss.setReuseAddress(true);
                        ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT));
                        McLog.w("uwMirror: server listening " + PORT);
                    }
                    Socket sock = ss.accept();
                    try {
                        sock.setSoTimeout(2000);
                    } catch (Throwable t) {
                    }
                    McLog.w("uwMirror: client connected");
                    s_client_connected = true;
                    DataInputStream in = new DataInputStream(sock.getInputStream());
                    int frames = 0;
                    long lastT = 0, gapSum = 0, gapMax = 0;
                    try {
                        while (true) {
                            int len = in.readInt();
                            if (len <= 0 || len > 8 * 1024 * 1024) {
                                McLog.w("uwMirror: bad len " + len);
                                break;
                            }
                            byte[] buf = new byte[len];
                            in.readFully(buf);
                            BitmapFactory.Options bo = new BitmapFactory.Options();
                            bo.inPreferredConfig = Bitmap.Config.RGB_565;
                            Bitmap bmp = BitmapFactory.decodeByteArray(buf, 0, len, bo);
                            if (bmp != null) {
                                frames++;
                                long nowT = System.currentTimeMillis();
                                if (lastT > 0) {
                                    long gap = nowT - lastT;
                                    gapSum += gap;
                                    if (gap > gapMax) gapMax = gap;
                                }
                                lastT = nowT;
                                onFrame(bmp);
                                if (frames == 1 || frames % 50 == 0) {
                                    McLog.w("uwMirror: frames=" + frames
                                            + " avgGap=" + (frames > 1 ? gapSum / (frames - 1) : 0)
                                            + "ms maxGap=" + gapMax + "ms");
                                }
                            }
                        }
                    } catch (Throwable te) {
                        McLog.w("uwMirror: client gone (" + frames + " frames) " + te);
                    }
                    s_client_connected = false;
                    try {
                        sock.close();
                    } catch (Exception e) {
                    }
                } catch (Throwable t) {
                    McLog.w("uwMirror server: " + t);
                    s_client_connected = false;
                    try {
                        if (ss != null) ss.close();
                    } catch (Exception e) {
                    }
                    ss = null;
                    try {
                        Thread.sleep(800);
                    } catch (Exception e) {
                    }
                }
            }
        }, "mcExtFrameServer");
        th.setDaemon(true);
        th.start();
    }

    /** 收到一帧：先应用预览翻转/镜像，再统计，再送去显示。 */
    private void onFrame(Bitmap bmp) {
        if (s_paused) {
            // App 不在前台：直接丢弃这一帧（不做变换、不推 UI），配合 files/fg=0 让模块侧也降速
            try { bmp.recycle(); } catch (Throwable t) { }
            return;
        }
        Bitmap oriented = applyPreviewTransform(bmp);
        s_frame_w = oriented.getWidth();
        s_frame_h = oriented.getHeight();
        s_frame_count++;
        s_last_frame_ms = System.currentTimeMillis();
        if (s_frame_count <= 2 || s_frame_count % 50 == 0) {
            McLog.w("extframe #" + s_frame_count + " " + s_frame_w + "x" + s_frame_h
                    + " mirror=" + MirrorPrefs.previewMirror + " flip=" + MirrorPrefs.previewFlip);
        }
        FrameListener listener = s_frame_listener;
        if (listener != null) {
            try {
                Bitmap copy = oriented.copy(Bitmap.Config.ARGB_8888, false);
                listener.onFrame(copy);
            } catch (Throwable t) {
                McLog.w("extframe frame listener fail " + t);
            }
        }
        offerToView(oriented);
    }

    /** 外部帧的「预览水平镜像 / 上下翻转」。
     *
     *  <p>为什么在 Bitmap 层做（而不是 ImageView 的 setImageMatrix）：
     *  <ol>
     *    <li>语义与相机预览那条路径完全一致（Preview.configureTransform() 里
     *        matrix.postScale(mirror?-1:1, flip?-1:1, centerX, centerY)）：ImageView 是 FIT_CENTER，
     *        图像本来就居中，绕图像中心镜像 == 绕视图中心镜像，视觉结果一样；</li>
     *    <li>让「朝向」成为帧数据自带的属性 —— 后续 HUD/网格/变焦/缩略图/人脸等消费者拿到的都是同一
     *        朝向的帧，不需要各自再算一次变换（这正是「把它当真正的取景框」要的东西）；</li>
     *    <li>两个开关都关时（默认）零开销，不产生任何额外分配。</li>
     *  </ol>
     *  <p>与相机路径的差别是矩阵乘序：相机路径是 scale(mirror,flip) 绕视图中心；本方法是
     *  postScale(-1,1) 再 postScale(1,-1)（等价于 scale(-1,-1)），绕图像中心 —— 结果同为
     *  「两开关都开 = 上下左右都反 = 180° 旋转」。 */
    private static Bitmap applyPreviewTransform(Bitmap bmp) {
        boolean mirror = MirrorPrefs.previewMirror;
        boolean flip = MirrorPrefs.previewFlip;
        if (bmp == null || (!mirror && !flip)) {
            return bmp;
        }
        Bitmap out = bmp;
        try {
            Matrix m = new Matrix();
            if (mirror) {
                m.postScale(-1f, 1f);
            }
            if (flip) {
                m.postScale(1f, -1f);
            }
            out = Bitmap.createBitmap(bmp, 0, 0, bmp.getWidth(), bmp.getHeight(), m, false);
        } catch (Throwable t) {
            McLog.w("extframe preview transform fail " + t);
            return bmp;
        }
        if (out != bmp) {
            try {
                bmp.recycle();
            } catch (Throwable t) {
            }
        }
        return out;
    }

    /** 丢旧帧：UI 线程没空时只保留最新一帧，避免积压造成卡顿（与原实现一致）。 */
    private void offerToView(final Bitmap bmp) {
        Bitmap old = s_pending_frame.getAndSet(bmp);
        if (old != null && old != bmp) {
            try {
                old.recycle();
            } catch (Throwable t) {
            }
        }
        if (s_ui_busy) {
            return;
        }
        s_ui_busy = true;
        ui_handler.post(() -> {
            s_ui_busy = false;
            Bitmap b = s_pending_frame.getAndSet(null);
            ImageView v = s_view;
            if (b != null && v != null) {
                v.setImageBitmap(b);
            } else if (b != null) {
                try {
                    b.recycle();
                } catch (Throwable t) {
                }
            }
        });
    }

    // ============================ 快门：请求外部拍照 ============================

    /** 请求「外部相机」拍照。
     *
     *  <p>通道选型 = 文件握手（App 写 shotreq → 模块 watch.sh(root) 桥到 /data/local/ocp_mirror/shotreq
     *  → 相机进程里已经注入着的 pc-send2.js 读到新 token 就派发快门事件）：
     *  <ul>
     *    <li>App→模块方向本来就有现成的可信通道（模块已在轮询 files/uwmode），加一个同样形式的文件最省事、
     *        不引入新的端口/反向协议；</li>
     *    <li>45871 是模块→App 单向推帧，反向要么新开端口（相机进程重启会丢），要么动现有帧协议，都不划算；</li>
     *    <li>快门的实际执行放在「已经注入在相机进程里的抓帧脚本」里（见 pc-send2.js），
     *        避免对同一相机进程做二次注入（实测会被拒），也绕开了单次注入 30 秒的限制。</li>
     *  </ul>
     *  @return true 表示已交给外部通道处理（调用方应直接 return，不要再走相机会话的拍照流程） */
    public boolean requestShot() {
        if (!isActive()) {
            return false;
        }
        if (s_shot_pending && (System.currentTimeMillis() - s_shot_request_ms) < SHOT_TIMEOUT_MS) {
            toast("上一张还在拍，请稍候");
            return true;
        }
        try {
            String token = System.currentTimeMillis() + "-" + (++s_shot_seq);
            File dir = app_context.getExternalFilesDir(null);
            if (dir == null) {
                McLog.w("extframe shot: no files dir");
                toast("拍照请求失败");
                return true;
            }
            File req = new File(dir, FILE_SHOT_REQ);
            FileOutputStream fo = new FileOutputStream(req);
            try {
                fo.write(token.getBytes("UTF-8"));
            } finally {
                fo.close();
            }
            s_shot_token = token;
            s_shot_request_ms = System.currentTimeMillis();
            s_shot_pending = true;
            McLog.w("extframe shot request token=" + token + " connected=" + s_client_connected);
            toast(isReady() ? "已请求外部相机拍照…" : "已请求拍照（外部帧未连接/无帧）");
        } catch (Throwable t) {
            McLog.w("extframe shot request fail " + t);
            toast("拍照请求失败");
        }
        return true;
    }

    private void startPoll() {
        Runnable r = new Runnable() {
            @Override
            public void run() {
                try {
                    pollResult();
                    checkShotTimeout();
                } catch (Throwable t) {
                    McLog.w("extframe poll fail " + t);
                }
                ui_handler.postDelayed(this, SHOT_POLL_MS);
            }
        };
        ui_handler.postDelayed(r, SHOT_POLL_MS);
    }

    private void checkShotTimeout() {
        if (!s_shot_pending) {
            return;
        }
        if ((System.currentTimeMillis() - s_shot_request_ms) > SHOT_TIMEOUT_MS) {
            s_shot_pending = false;
            McLog.w("extframe shot timeout token=" + s_shot_token);
            toast("外部相机未响应（超时）");
        }
    }

    /** 轮询模块回写的结果文件：lastshot.path(第1行 token/第2行 原片路径) + lastshot.jpg。 */
    private void pollResult() {
        File dir = app_context.getExternalFilesDir(null);
        if (dir == null) {
            return;
        }
        File meta = new File(dir, FILE_SHOT_PATH);
        if (!meta.exists()) {
            return;
        }
        String text = readText(meta);
        if (text == null) {
            return;
        }
        String[] lines = text.split("\n");
        String token = lines.length > 0 ? lines[0].trim() : "";
        String path = lines.length > 1 ? lines[1].trim() : "";
        if (!token.isEmpty() && token.equals(s_last_result_token)) {
            return; // 已处理过（模块可能还没清掉文件）
        }
        File jpg = new File(dir, FILE_SHOT_JPG);
        if (!jpg.exists() || jpg.length() <= 0) {
            McLog.w("extframe result: meta without jpg (token=" + token + ")");
            return;
        }
        s_last_result_token = token;
        s_shot_pending = false;
        McLog.w("extframe result token=" + token + " jpg=" + jpg.length() + " path=" + path);
        final File jpgFile = jpg;
        final String origPath = path;
        final String resultToken = token;
        Thread th = new Thread(() -> processResult(jpgFile, origPath, resultToken), "mcExtShotSave");
        th.setDaemon(true);
        th.start();
    }

    /** 成片处理：解码（按 EXIF 摆正）→ 复用 PostProcessing 的成片变换（镜像/翻转/旋转）→ 另存到相册。 */
    private void processResult(File jpg, String original_path, String token) {
        Bitmap bitmap = null;
        boolean handedOff = false;
        try {
            byte[] data = readBytes(jpg);
            if (data == null) {
                McLog.w("extframe result: read jpg fail");
                toast("外部成片读取失败");
                return;
            }
            bitmap = ImageUtils.loadBitmapWithRotation(data, false);
            if (bitmap == null) {
                McLog.w("extframe result: decode fail");
                toast("外部成片解码失败");
                return;
            }
            int w0 = bitmap.getWidth(), h0 = bitmap.getHeight();
            // 与 PostProcessing.postProcessBitmap() 的成片路径同序：镜像 → 翻转 → 旋转
            bitmap = PostProcessing.mcApplyOutputTransforms(data, bitmap);
            if (bitmap == null) {
                McLog.w("extframe result: transform fail");
                toast("外部成片处理失败");
                return;
            }
            String name = saveCopyToGallery(bitmap, original_path);
            McLog.w("extframe output saved=" + name + " " + w0 + "x" + h0 + " -> "
                    + bitmap.getWidth() + "x" + bitmap.getHeight()
                    + " (mirror=" + MirrorPrefs.outputMirror + " flip=" + MirrorPrefs.outputFlip
                    + " rot=" + MirrorPrefs.effectiveOutputRotation() + ")");
            if (name == null) {
                toast("外部成片保存失败");
                return;
            }
            // 缩略图：updateThumbnail 会接管 bitmap 所有权（会 recycle 旧的缩略图，
            // 最后一张缩略图由 GalleryIcon/DrawPreview 持有），所以这里不能再 recycle 它。
            final Bitmap thumb = bitmap;
            final String fname = name;
            MainActivity a = MainActivity.mcGetActivity();
            if (a != null) {
                handedOff = true;
                a.runOnUiThread(() -> {
                    try {
                        a.getApplicationInterface().updateThumbnail(thumb, false);
                    } catch (Throwable t) {
                        McLog.w("extframe thumbnail fail " + t);
                    }
                    toast("已保存外部成片: " + fname);
                    cleanupHandshake();
                });
            } else {
                cleanupHandshake();
            }
        } catch (Throwable t) {
            McLog.w("extframe processResult fail " + t);
            toast("外部成片处理失败");
        } finally {
            if (bitmap != null && !handedOff) {
                try {
                    bitmap.recycle();
                } catch (Throwable t) {
                }
            }
        }
    }

    /** 处理完把握手文件清掉（shotreq / lastshot.jpg / lastshot.path）。 */
    private void cleanupHandshake() {
        try {
            File dir = app_context.getExternalFilesDir(null);
            if (dir == null) {
                return;
            }
            new File(dir, FILE_SHOT_REQ).delete();
            new File(dir, FILE_SHOT_JPG).delete();
            new File(dir, FILE_SHOT_PATH).delete();
        } catch (Throwable t) {
            McLog.w("extframe cleanup fail " + t);
        }
    }

    /** 把成片「另存一份」到相册（不覆盖系统相机原片）。
     *
     *  <p>为什么另存而不是覆盖：targetSdk 36 且没有 MANAGE_EXTERNAL_STORAGE/legacy 存储，
     *  覆盖别的 App 创建的照片要走 MediaStore 的可恢复安全异常（还要用户点系统弹窗），
     *  而且覆盖会打断厂商相机的媒体库记录（它的缩略图缓存、“刚拍的照片”预览、文件长度假设），
     *  风险比多留一张原片大得多。代价就是相册里会同时出现原片和 "_MCP" 处理片（见遗留风险）。 */
    private String saveCopyToGallery(Bitmap bitmap, String original_path) {
        String[] nameAndPath = buildOutputName(original_path);
        String name = nameAndPath[0];
        String relative = nameAndPath[1];
        int quality = 90;
        try {
            MainActivity a = MainActivity.mcGetActivity();
            if (a != null) {
                quality = a.getApplicationInterface().getImageQualityPref();
            }
        } catch (Throwable t) {
            McLog.w("extframe quality pref fail " + t);
        }
        // 先按用户设置的保存目录，失败再退回 DCIM/Camera（防止用户把保存位置设成完整路径时 RELATIVE_PATH 不合法）
        String[] candidates = relative.equals("DCIM/Camera") ? new String[]{"DCIM/Camera"} : new String[]{relative, "DCIM/Camera"};
        for (String rel : candidates) {
            try {
                String saved = saveOnce(bitmap, name, rel, quality);
                if (saved != null) {
                    return saved;
                }
            } catch (Throwable t) {
                McLog.w("extframe save(rel=" + rel + ") fail " + t);
            }
        }
        return null;
    }

    private String[] buildOutputName(String original_path) {
        String base = "";
        if (original_path != null) {
            base = new File(original_path).getName();
        }
        if (base.isEmpty()) {
            base = "ExtFrame";
        }
        int dot = base.lastIndexOf('.');
        if (dot > 0) {
            base = base.substring(0, dot);
        }
        String relative = "DCIM/Camera";
        try {
            MainActivity a = MainActivity.mcGetActivity();
            if (a != null) {
                String r = a.getApplicationInterface().getStorageUtils().getSaveRelativeFolder();
                if (r != null && !r.isEmpty() && !r.contains("//")) {
                    relative = r;
                }
            }
        } catch (Throwable t) {
            McLog.w("extframe relative folder fail " + t);
        }
        return new String[]{base + OUTPUT_SUFFIX + ".jpg", relative};
    }

    private String saveOnce(Bitmap bitmap, String name, String relative, int quality) throws Exception {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            cv.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            cv.put(MediaStore.Images.Media.RELATIVE_PATH, relative);
            cv.put(MediaStore.Images.Media.IS_PENDING, 1);
            Uri folder = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
            Uri uri = app_context.getContentResolver().insert(folder, cv);
            if (uri == null) {
                return null;
            }
            OutputStream os = app_context.getContentResolver().openOutputStream(uri);
            if (os == null) {
                return null;
            }
            try {
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality, os);
            } finally {
                os.close();
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Images.Media.IS_PENDING, 0);
            app_context.getContentResolver().update(uri, done, null, null);
            McLog.w("extframe saved uri=" + uri + " rel=" + relative + " q=" + quality);
            return name;
        }
        // 旧系统（API < 29）：直接写公共目录再让媒体扫描器收录
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "Camera");
        if (!dir.exists()) {
            dir.mkdirs();
        }
        File f = new File(dir, name);
        FileOutputStream fos = new FileOutputStream(f);
        try {
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, fos);
        } finally {
            fos.close();
        }
        MediaScannerConnection.scanFile(app_context, new String[]{f.getAbsolutePath()}, null, null);
        McLog.w("extframe saved file=" + f.getAbsolutePath() + " q=" + quality);
        return name;
    }

    // ============================ 小工具 ============================

    private void toast(final String msg) {
        MainActivity a = MainActivity.mcGetActivity();
        if (a == null) {
            return;
        }
        a.runOnUiThread(() -> {
            try {
                Toast.makeText(a, msg, Toast.LENGTH_SHORT).show();
            } catch (Throwable t) {
            }
        });
    }

    private static String readText(File f) {
        BufferedReader br = null;
        try {
            br = new BufferedReader(new FileReader(f));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append('\n');
            }
            return sb.toString();
        } catch (Throwable t) {
            McLog.w("extframe readText fail " + t);
            return null;
        } finally {
            try {
                if (br != null) {
                    br.close();
                }
            } catch (Exception e) {
            }
        }
    }

    private static byte[] readBytes(File f) {
        InputStream is = null;
        try {
            is = new FileInputStream(f);
            long len = f.length();
            if (len <= 0 || len > 64 * 1024 * 1024) {
                return null;
            }
            byte[] buf = new byte[(int) len];
            int off = 0;
            while (off < buf.length) {
                int n = is.read(buf, off, buf.length - off);
                if (n <= 0) {
                    return null;
                }
                off += n;
            }
            return buf;
        } catch (Throwable t) {
            McLog.w("extframe readBytes fail " + t);
            return null;
        } finally {
            try {
                if (is != null) {
                    is.close();
                }
            } catch (Exception e) {
            }
        }
    }
}
