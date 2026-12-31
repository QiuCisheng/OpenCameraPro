package net.sourceforge.opencamera;

import android.content.Context;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;

/** 魔镜相机：预览/成片的翻转与镜像开关（静态镜像，便于各层直接读取）。 */
public class MirrorPrefs {
    public static final String KEY_PREVIEW_MIRROR = "preference_mirror_preview";
    public static final String KEY_PREVIEW_FLIP = "preference_flip_preview";
    public static final String KEY_OUTPUT_MIRROR = "preference_mirror_output";
    public static final String KEY_OUTPUT_FLIP = "preference_flip_output";
    /** 设备基准补偿：这台机器成片需要顺时针 90° 才和预览一致，作为新的 0° */
    public static final int BASE_OUTPUT_ROTATION = 0;
    public static final String KEY_OUTPUT_ROTATION_ADJUST = "preference_output_rotation_adjust";
    public static final String KEY_STARTUP_CAMERA = "preference_startup_camera";
    public static final String KEY_MCLOG = "preference_mclog";
    public static final String KEY_HUD = "preference_debug_hud";
    public static final String KEY_FORCE_PREVIEW = "preference_force_preview";
    public static final String KEY_SAT = "preference_experimental_sat";
    public static final String KEY_SHELL = "preference_shell_channel";
    public static final String KEY_MULTICAM = "preference_multicam_button";
    public static final String KEY_CALIB_ROT = "preference_calib_display_rot";
    public static final String KEY_CALIB_ON = "preference_calib_enabled";
    public static final String KEY_NO_ULTRAWIDE = "preference_api2_no_ultrawide";
    public static final String KEY_UW_MIRROR = "preference_uw_mirror";
    /** 外部帧输入通道（通用）：本机相机停用，预览由外部推入。KEY_UW_MIRROR 仅保留用于迁移读 */
    public static final String KEY_EXT_FRAME = "preference_ext_frame_input";
    /** UI 上「兼容性 Camera Api2」开关自己的键（persistent=false，不写盘）；真正的值写在 PreferenceKeys.CameraAPIPreferenceKey 里 */
    public static final String KEY_API2_COMPAT_CHECK = "preference_camera_api_compat_check";
    /** 外层「相机 API」列表的 UI 键（persistent=false，不写盘）：只显示 Original camera API / Camera2 API 两项，
     *  真实值仍是 PreferenceKeys.CameraAPIPreferenceKey。
     *  之所以不直接用真实 key 当这个 ListPreference 的 key：真实值有 3 种可能（old / camera2 / camera2_compat），
     *  候选只有 2 个，值不在候选里时 ListPreference 会显示不出来、用户一动就把「兼容模式」冲成普通 camera2。 */
    public static final String KEY_CAMERA_API_UI = "preference_camera_api_ui";
    /** 实验性：Provider 高级调试闸门（McScProvider，默认关闭） */
    public static final String KEY_ADV_PROVIDER = "preference_adv_provider";
    public static final String VALUE_API_CAMERA2_COMPAT = "preference_camera_api_camera2_compat";
    /** 「兼容性 Camera Api2」关闭时使用的普通 Camera2 API 值（与上游字符串一致） */
    public static final String VALUE_API_CAMERA2 = "preference_camera_api_camera2";
    /** 原版 Camera1 API 值（与上游字符串一致） */
    public static final String VALUE_API_OLD = "preference_camera_api_old";

    public static volatile boolean previewMirror = false;
    public static volatile boolean previewFlip = false;
    public static volatile boolean outputMirror = false;
    public static volatile boolean outputFlip = false;
    /** 用户自定义微调（度，可负），最终旋转 = BASE_OUTPUT_ROTATION + adjust */
    public static volatile int outputRotationAdjust = 0;
    /** 实际应用的顺时针旋转角度（已归一化到 0..359） */
    public static volatile int outputRotation = BASE_OUTPUT_ROTATION;
    /** 启动时使用的摄像头 ID（默认 1，与 OpenCamera 原生默认 0 相反） */
    public static volatile int startupCamera = 1;
    /** 启动时只强制一次，之后用户手动切换正常生效 */
    public static volatile boolean startupForced = false;
    /** 用户是否手动切过摄像头（切过后不再套用默认摄像头） */
    public static volatile boolean manualCameraSwitch = false;
    /** 调试日志总开关（写入 mc.log） */
    public static volatile boolean mcLogEnabled = false;
    /** 预览诊断 HUD */
    public static volatile boolean hudEnabled = false;
    /** 强制预览分辨率："" = 自动，否则 "1280x960" */
    public static volatile String forcePreview = "";
    /** 实验性：尝试写 vivo SAT 私有 tag */
    public static volatile boolean experimentalSat = false;
    /** shell 调试通道（am broadcast）总开关 */
    public static volatile boolean shellEnabled = false;    /** 是否显示「切换子摄像头」按钮（默认关，物理镜头多为此机不可用） */
    public static volatile boolean multicamButton = false;
    /** 当前选择的相机 API 偏好值 */
    public static volatile String cameraApi = VALUE_API_CAMERA2_COMPAT;
    /** 校准：按下按钮时的设备旋转（0..3），以及是否启用校准 */
    public static volatile int calibDisplayRotation = -1;
    public static volatile boolean calibEnabled = false;
    /** API2 下禁用超广角（变焦不低于 1.0×，并隐藏多摄切换按钮） */
    public static volatile boolean noUltrawide = false;
    /** 外部帧输入通道（旧名：超广角镜像取景）：本 App 不开相机，把取景框交给外部推帧 */
    public static volatile boolean uwMirror = false;
    /** 实验性：Provider 高级调试（McScProvider 闸门，默认关闭 = 拒绝外部调用） */
    public static volatile boolean advProviderDebug = false;
    /** 拍摄瞬间的设备旋转，由 MainActivity 写入 */
    public static volatile int currentDisplayRotation = 0;

    public static void load(SharedPreferences sp) {
        if (sp == null) return;
        previewMirror = sp.getBoolean(KEY_PREVIEW_MIRROR, false);
        previewFlip = sp.getBoolean(KEY_PREVIEW_FLIP, false);
        outputMirror = sp.getBoolean(KEY_OUTPUT_MIRROR, false);
        outputFlip = sp.getBoolean(KEY_OUTPUT_FLIP, false);
        try {
            outputRotationAdjust = Integer.parseInt(sp.getString(KEY_OUTPUT_ROTATION_ADJUST, "0"));
        } catch (Exception e) {
            outputRotationAdjust = 0;
        }
        outputRotation = ((BASE_OUTPUT_ROTATION + outputRotationAdjust) % 360 + 360) % 360;
        mcLogEnabled = sp.getBoolean(KEY_MCLOG, false);
        hudEnabled = sp.getBoolean(KEY_HUD, false);
        forcePreview = sp.getString(KEY_FORCE_PREVIEW, "auto");
        experimentalSat = sp.getBoolean(KEY_SAT, false);
        shellEnabled = sp.getBoolean(KEY_SHELL, false);
        multicamButton = sp.getBoolean(KEY_MULTICAM, false);
        cameraApi = sp.getString("preference_camera_api", VALUE_API_CAMERA2_COMPAT);
        calibEnabled = sp.getBoolean(KEY_CALIB_ON, false);
        noUltrawide = sp.getBoolean(KEY_NO_ULTRAWIDE, false);
        uwMirror = sp.getBoolean(KEY_EXT_FRAME, sp.getBoolean(KEY_UW_MIRROR, false));
        advProviderDebug = sp.getBoolean(KEY_ADV_PROVIDER, false);
        try { calibDisplayRotation = Integer.parseInt(sp.getString(KEY_CALIB_ROT, "-1")); }
        catch (Exception e) { calibDisplayRotation = -1; }
        try {
            startupCamera = Integer.parseInt(sp.getString(KEY_STARTUP_CAMERA, "1"));
        } catch (Exception e) {
            startupCamera = 1;
        }
    }

    /** 从 SharedPreferences 实时确认外部帧模式，并同步静态缓存。
     *  所有可能打开本机相机的兜底路径都必须用它判定，不能只信进程级静态字段。 */
    public static boolean isExtFrameMode(Context context) {
        if (context == null) return uwMirror;
        try {
            SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(context.getApplicationContext());
            uwMirror = sp.getBoolean(KEY_EXT_FRAME, sp.getBoolean(KEY_UW_MIRROR, false));
        } catch (Throwable ignored) {
            // 读取失败时保留最近一次已成功加载的值，避免模式抖动。
        }
        return uwMirror;
    }

    /** 成片最终旋转：基准 + 微调 + 校准后的设备旋转差 */
    public static int effectiveOutputRotation() {
        int rot = outputRotation;
        if (calibEnabled && calibDisplayRotation >= 0) {
            int delta = (((currentDisplayRotation - calibDisplayRotation) % 4) + 4) % 4 * 90;
            rot = ((rot + delta) % 360 + 360) % 360;
        }
        return rot;
    }

    /** 是否为「Camera2 API（兼容性）」模式：跳过厂商相机扩展查询 */
    public static boolean camera2Compat() {
        return VALUE_API_CAMERA2_COMPAT.equals(cameraApi);
    }

    /** 把「兼容性 Camera Api2」开关状态写成 PreferenceKeys.CameraAPIPreferenceKey 需要的字符串值 */
    public static String apiValueForCompat(boolean compat) {
        return compat ? VALUE_API_CAMERA2_COMPAT : VALUE_API_CAMERA2;
    }

    /** 判断 PreferenceKeys.CameraAPIPreferenceKey 当前值是否等价于「兼容性 Camera Api2」开启 */
    public static boolean isCompatApi(String value) {
        return VALUE_API_CAMERA2_COMPAT.equals(value);
    }

    /** 真实值 → 外层「相机 API」列表要显示的 UI 值：
     *  old → old；camera2 / camera2_compat → camera2（兼容模式在外层就当成 Camera2 API 的一种模式显示）。
     *  null / 未知值按默认值（compat）处理 = camera2。 */
    public static String outerUiValueFromReal(String real) {
        return VALUE_API_OLD.equals(real) ? VALUE_API_OLD : VALUE_API_CAMERA2;
    }

    /** 外层列表的 UI 值 + 内层「兼容性 Camera Api2」勾选态 → 要写入 PreferenceKeys.CameraAPIPreferenceKey 的真实值。
     *  只有外层选 Camera2 API 时内层才起作用；选 Original camera API 时内层无效（置灰），真实值恒为 old。 */
    public static String realValueFromOuterUi(String uiValue, boolean compatChecked) {
        if (VALUE_API_CAMERA2.equals(uiValue)) {
            return apiValueForCompat(compatChecked);
        }
        return VALUE_API_OLD;
    }
}
