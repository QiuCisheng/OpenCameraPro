package net.sourceforge.opencamera;

import net.sourceforge.opencamera.ui.FolderChooserDialog;
import net.sourceforge.opencamera.ui.MyEditTextPreference;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DialogFragment;
import android.app.Fragment;
import android.app.FragmentManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.DialogInterface;
//import android.content.Intent;
import android.content.SharedPreferences;
import android.content.SharedPreferences.OnSharedPreferenceChangeListener;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager.NameNotFoundException;
import android.content.res.TypedArray;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Point;
//import android.net.Uri;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.preference.EditTextPreference;
import android.preference.CheckBoxPreference;
import android.preference.ListPreference;
import android.preference.PreferenceCategory;
import android.preference.PreferenceScreen;
import android.preference.Preference;
import android.preference.Preference.OnPreferenceChangeListener;
import android.preference.Preference.OnPreferenceClickListener;
import android.preference.PreferenceFragment;
import android.preference.PreferenceGroup;
import android.preference.PreferenceManager;
import android.preference.TwoStatePreference;
import android.text.Html;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.method.LinkMovementMethod;
import android.util.Log;
import android.view.Display;
import android.view.LayoutInflater;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowMetrics;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

/** Fragment to handle the Settings UI. Note that originally this was a
 *  PreferenceActivity rather than a PreferenceFragment which required all
 *  communication to be via the bundle (since this replaced the MainActivity,
 *  meaning we couldn't access data from that class. This no longer applies due
 *  to now using a PreferenceFragment, but I've still kept with transferring
 *  information via the bundle (for the most part, at least).
 *  Also note that passing via a bundle may be necessary to avoid accessing the
 *  preview, which can be null - see note about video resolutions below.
 *  Also see https://stackoverflow.com/questions/14093438/after-the-rotate-oncreate-fragment-is-called-before-oncreate-fragmentactivi .
 *  If the application is destroyed when in background when the user is viewing
 *  the settings, then the application and its fragments will be recreated -
 *  so reading from the bundle means the state is restored, where as trying
 *  to read camera settings won't be possible as the camera won't yet be
 *  reopened.
 */
public class MyPreferenceFragment extends PreferenceFragment implements OnSharedPreferenceChangeListener {
    private static final String TAG = "MyPreferenceFragment";

    private boolean edge_to_edge_mode = false;
    /** 魔镜相机：本 fragment 因「打开子页」而被 replace 掉时置位 —— 这种情况不是用户离开设置，
     *  不能让 onDestroy() 里的 isRemoving() 分支去调用 MainActivity.settingsClosing()。 */
    private boolean mc_replaced_for_subscreen = false;
    /** 外部帧连接提示的开启轮次；每次开关变化递增，保证一轮最多提示一次。 */
    private static int mc_ext_frame_hint_generation = 0;

    private int cameraId;

    /* Any AlertDialogs we create should be added to dialogs, and removed when dismissed. Any dialogs still
     * opened when onDestroy() is called are closed.
     * Normally this shouldn't be needed - the settings is usually only closed by the user pressing Back,
     * which can only be done once any opened dialogs are also closed. But this is required if we want to
     * programmatically close the settings - this is done in MainActivity.onNewIntent(), so that if Open Camera
     * is launched from the homescreen again when the settings was opened, we close the settings.
     * UPDATE: At the time of writing, we don't set android:launchMode="singleTask", so onNewIntent() is not called,
     * so this code isn't necessary - but there shouldn't be harm to leave it here for future use.
     */
    private final HashSet<AlertDialog> dialogs = new HashSet<>();

    @Override
    public void onCreate(Bundle savedInstanceState) {
        if( MyDebug.LOG )
            Log.d(TAG, "onCreate");
        super.onCreate(savedInstanceState);
        addPreferencesFromResource(R.xml.preferences);

        // 魔镜相机：把自定义项注入 XML 里定义好的 OpenCameraPro 子页面
        {
            final SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(getActivity());
            PreferenceScreen screen1 = (PreferenceScreen) findPreference("pro_screen_preview");
            PreferenceScreen screen2 = (PreferenceScreen) findPreference("pro_screen_capture");
            PreferenceScreen screen3 = (PreferenceScreen) findPreference("pro_screen_debug");

            // 魔镜相机：「相机 API」= 一个真实值 + 两层控制。
            // 真实值始终是 PreferenceKeys.CameraAPIPreferenceKey（preference_camera_api），有 3 种可能：
            //   preference_camera_api_old / preference_camera_api_camera2 / preference_camera_api_camera2_compat。
            //
            // ① 外层：原生「在线」类别（preference_category_online）里的这一项 —— 留在原位、不搬走，
            //    列表只显示两项 Original camera API / Camera2 API；真实值是 camera2_compat（兼容模式）时，
            //    外层也按「Camera2 API」显示（把它当 Camera2 的一种模式看）。
            //    所以**不能**直接用真实 key 当它的 setValue：真实值 3 种、候选 2 个，值不在候选里时
            //    ListPreference 会显示不出来（getEntry() 返回 null、findIndexOfValue() = -1），用户一动还会把
            //    兼容模式冲成普通 camera2。做法 = 换用独立 UI key（MirrorPrefs.KEY_CAMERA_API_UI，persistent=false），
            //    显示值由真实值映射推导，用户选择时再按「内层勾选态」把结果写回真实 key。
            // ② 内层：OpenCameraPro →「调试与实验性」里的「（实验性）兼容性 Camera Api2」勾选开关，
            //    它是对 Camera2 API 的修饰：勾 = camera2_compat，不勾 = camera2；外层选 Original camera API 时它无效（置灰）。
            // 两块 UI 的 checked / value / enabled 都由 mcSyncCameraApiUi(真实值) 推导；真实值变化会重开 App，
            // 重开后天然重新推导，未重开的路径也由 listener 里那次 sync 补齐。
            final CheckBoxPreference mcApi2CompatCheck = new CheckBoxPreference(getActivity());
            {
                final Preference nativeApi = findPreference("preference_camera_api");
                if (nativeApi instanceof ListPreference) {
                    final ListPreference apiList = (ListPreference) nativeApi;
                    // 外层留在 preference_category_online 原位；只把 key 换成 UI key，并且不写盘
                    apiList.setKey(MirrorPrefs.KEY_CAMERA_API_UI);
                    apiList.setPersistent(false); // 真实值只由下面的 change listener 手写 PreferenceKeys.CameraAPIPreferenceKey
                    // supports_camera2 与本方法 onResume 里那段读的是同一个 bundle 字段（args 缺失时不隐藏该项，避免丢项）
                    final Bundle mcApiArgs = getArguments();
                    final boolean mc_supports_camera2 = mcApiArgs == null || mcApiArgs.getBoolean("supports_camera2");
                    if (!mc_supports_camera2) {
                        // 设备不支持 Camera2：按上游语义直接移除该项（只有一种 API 可选时没有显示价值）
                        useOnlyOldApi(apiList);
                    }
                    else {
                        final List<CharSequence> mcApiValues = new ArrayList<>();
                        final List<CharSequence> mcApiEntries = new ArrayList<>();
                        // Camera1（原版 Camera API）所有设备都支持，必须能选到
                        mcApiValues.add(MirrorPrefs.VALUE_API_OLD);
                        mcApiEntries.add(getActivity().getResources().getString(R.string.preference_camera_api_old));
                        // 兼容模式（camera2_compat）不在这里出现 —— 它由「调试与实验性」页里的对应开关表达，
                        // 在外层与普通 camera2 一样都显示成 Camera2 API
                        mcApiValues.add(MirrorPrefs.VALUE_API_CAMERA2);
                        mcApiEntries.add(getActivity().getResources().getString(R.string.preference_camera_api_camera2));
                        apiList.setEntries(mcApiEntries.toArray(new CharSequence[0]));
                        apiList.setEntryValues(mcApiValues.toArray(new CharSequence[0]));
                        final String mcCurApi = sp.getString(PreferenceKeys.CameraAPIPreferenceKey, PreferenceKeys.CameraAPIPreferenceDefault);
                        // 显示值由真实值推导：old → old；camera2 / camera2_compat → camera2
                        apiList.setValue(MirrorPrefs.outerUiValueFromReal(mcCurApi));
                        apiList.setOnPreferenceChangeListener(new OnPreferenceChangeListener() {
                            @Override
                            public boolean onPreferenceChange(Preference pref, Object newValue) {
                                // newValue 是这个 ListPreference 的 UI 值（old / camera2）：
                                //   选 Original camera API → 真实值 old（内层置灰、不参与）
                                //   选 Camera2 API → 按内层「兼容性」勾选态决定写 camera2 还是 camera2_compat
                                final String ui = newValue == null ? null : newValue.toString();
                                final String real = MirrorPrefs.realValueFromOuterUi(ui, mcApi2CompatCheck.isChecked());
                                mcApplyCameraApiChange(real, MyPreferenceFragment.this.getActivity());
                                mcSyncCameraApiUi(mcApi2CompatCheck, PreferenceManager.getDefaultSharedPreferences(MyPreferenceFragment.this.getActivity()));
                                return true;
                            }
                        });
                        McLog.w("camera api outer list kept in preference_category_online, real=" + mcCurApi
                                + " ui=" + apiList.getValue());
                    }
                }
                else {
                    McLog.w("native preference_camera_api missing or not a ListPreference");
                }
            }

            if (screen1 != null) {
                addCheck(screen1, sp, MirrorPrefs.KEY_PREVIEW_MIRROR, "预览：水平镜像");
                addCheck(screen1, sp, MirrorPrefs.KEY_PREVIEW_FLIP, "预览：上下翻转");
                addCheck(screen1, sp, MirrorPrefs.KEY_OUTPUT_MIRROR, "成片：水平镜像");
                addCheck(screen1, sp, MirrorPrefs.KEY_OUTPUT_FLIP, "成片：上下翻转");

                EditTextPreference rot = new EditTextPreference(getActivity());
                rot.setKey(MirrorPrefs.KEY_OUTPUT_ROTATION_ADJUST);
                rot.setTitle("成片：旋转微调（度，可为负）");
                rot.setDialogTitle("旋转微调");
                rot.setDefaultValue("0");
                rot.setSummary("0 = 已按本机基准（顺时针 90°）校正；可填 +15 / -30 细调");
                screen1.addPreference(rot);

                Preference calib = new Preference(getActivity());
                calib.setTitle("以当前方向校准成片");
                calib.setSummary("把手机摆到正常姿势后点一下；之后成片方向始终与预览一致，并随手机旋转");
                calib.setOnPreferenceClickListener(pf -> {
                    int r = getActivity().getWindowManager().getDefaultDisplay().getRotation();
                    sp.edit().putString(MirrorPrefs.KEY_CALIB_ROT, String.valueOf(r))
                             .putBoolean(MirrorPrefs.KEY_CALIB_ON, true).apply();
                    MirrorPrefs.calibDisplayRotation = r;
                    MirrorPrefs.calibEnabled = true;
                    android.widget.Toast.makeText(getActivity(), "已校准：当前方向 = 正方向", android.widget.Toast.LENGTH_SHORT).show();
                    return true;
                });
                screen1.addPreference(calib);

                Preference calibOff = new Preference(getActivity());
                calibOff.setTitle("清除方向校准");
                calibOff.setSummary("恢复为不随设备旋转的固定方向");
                calibOff.setOnPreferenceClickListener(pf -> {
                    sp.edit().putBoolean(MirrorPrefs.KEY_CALIB_ON, false).apply();
                    MirrorPrefs.calibEnabled = false;
                    android.widget.Toast.makeText(getActivity(), "已清除校准", android.widget.Toast.LENGTH_SHORT).show();
                    return true;
                });
                screen1.addPreference(calibOff);
            }

            if (screen2 != null) {
                ListPreference cam = new ListPreference(getActivity());
                cam.setKey(MirrorPrefs.KEY_STARTUP_CAMERA);
                cam.setTitle("默认摄像头");
                java.util.List<CharSequence> ents = new java.util.ArrayList<>();
                java.util.List<CharSequence> vals = new java.util.ArrayList<>();
                try {
                    android.hardware.camera2.CameraManager cm = (android.hardware.camera2.CameraManager)
                            getActivity().getSystemService(android.content.Context.CAMERA_SERVICE);
                    java.util.List<String> ids = new java.util.ArrayList<>(java.util.Arrays.asList(cm.getCameraIdList()));
                    java.util.Collections.sort(ids);
                    for (String id : ids) {
                        android.hardware.camera2.CameraCharacteristics ch = cm.getCameraCharacteristics(id);
                        Integer facing = ch.get(android.hardware.camera2.CameraCharacteristics.LENS_FACING);
                        android.util.Range<Float> zr = ch.get(android.hardware.camera2.CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
                        StringBuilder d = new StringBuilder();
                        d.append("ID ").append(id).append(" · ");
                        d.append(facing != null && facing == android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK ? "后摄"
                                : facing != null && facing == android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT ? "前摄" : "外接");
                        if (zr != null) d.append(" · 变焦 ").append(zr.getLower()).append("–").append(zr.getUpper());
                        android.hardware.camera2.params.StreamConfigurationMap map =
                                ch.get(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                        if (map != null) {
                            android.util.Size[] jpg = map.getOutputSizes(android.graphics.ImageFormat.JPEG);
                            if (jpg != null && jpg.length > 0) d.append(" · ").append(jpg[0].getWidth()).append("×").append(jpg[0].getHeight());
                        }
                        ents.add(d.toString());
                        vals.add(id);
                    }
                } catch (Exception e) {
                    ents.clear(); vals.clear();
                    ents.add("ID 0"); vals.add("0");
                    ents.add("ID 1"); vals.add("1");
                }
                cam.setEntries(ents.toArray(new CharSequence[0]));
                cam.setEntryValues(vals.toArray(new CharSequence[0]));
                cam.setDefaultValue(vals.isEmpty() ? "0" : vals.get(vals.size() > 1 ? 1 : 0).toString());
                screen2.addPreference(cam);

                CheckBoxPreference noUw = new CheckBoxPreference(getActivity());
                noUw.setKey(MirrorPrefs.KEY_NO_ULTRAWIDE);
                noUw.setTitle("API2：禁用超广角镜头");
                noUw.setSummary("变焦下限锁定 1.0×，避免切到 1× 以下的超广角档位");
                noUw.setChecked(sp.getBoolean(MirrorPrefs.KEY_NO_ULTRAWIDE, false));
                screen2.addPreference(noUw);
            }

            if (screen3 != null) {
                CheckBoxPreference mclog = new CheckBoxPreference(getActivity());
                mclog.setKey(MirrorPrefs.KEY_MCLOG);
                mclog.setTitle("调试模式");
                mclog.setSummary("开启后把相机事件写到 Android/data/com.minis.opencam/files/mc.log");
                mclog.setChecked(sp.getBoolean(MirrorPrefs.KEY_MCLOG, true));
                screen3.addPreference(mclog);

                CheckBoxPreference hud = new CheckBoxPreference(getActivity());
                hud.setKey(MirrorPrefs.KEY_HUD);
                hud.setTitle("预览诊断 HUD");
                hud.setSummary("在预览角上显示 cameraId / 预览尺寸 / 帧率 / 会话状态");
                hud.setChecked(sp.getBoolean(MirrorPrefs.KEY_HUD, false));
                screen3.addPreference(hud);

                ListPreference fp = new ListPreference(getActivity());
                fp.setKey(MirrorPrefs.KEY_FORCE_PREVIEW);
                fp.setTitle("强制预览分辨率");
                fp.setEntries(new CharSequence[]{"自动", "640×480", "1280×960", "1920×1080"});
                fp.setEntryValues(new CharSequence[]{"auto", "640x480", "1280x960", "1920x1080"});
                fp.setDefaultValue("auto");
                fp.setSummary("%s");
                screen3.addPreference(fp);

                CheckBoxPreference shell = new CheckBoxPreference(getActivity());
                shell.setKey(MirrorPrefs.KEY_SHELL);
                shell.setTitle("启用 shell 调试通道");
                shell.setSummary("允许用 am broadcast 改参数/重开相机/拍照；关掉后 shell 命令一律被忽略");
                shell.setChecked(sp.getBoolean(MirrorPrefs.KEY_SHELL, true));
                screen3.addPreference(shell);

                Preference caps = new Preference(getActivity());
                caps.setTitle("摄像头能力表");
                caps.setSummary("列出所有 cameraId 的朝向/变焦/尺寸能力");
                caps.setOnPreferenceClickListener(pf -> { showCameraCaps(); return true; });
                screen3.addPreference(caps);

                // 通用外部帧输入通道：任何遵循约定协议的程序/模块都可推帧，不绑定特定模块。
                CheckBoxPreference extFrame = new CheckBoxPreference(getActivity());
                extFrame.setKey(MirrorPrefs.KEY_EXT_FRAME);
                extFrame.setTitle("（实验性）允许外部帧输入");
                extFrame.setChecked(isExtFrameOn(sp));
                extFrame.setSummary("本 App 在此模式下不开启自己的相机，取景画面改由外部推送；"
                        + "任何能按约定协议推帧的程序/模块都可以用。关闭即恢复本机相机");
                extFrame.setOnPreferenceChangeListener(new OnPreferenceChangeListener() {
                    @Override
                    public boolean onPreferenceChange(Preference pref, Object newValue) {
                        final boolean on = newValue instanceof Boolean && (Boolean) newValue;
                        final boolean changed = on != isExtFrameOn(sp);
                        sp.edit().putBoolean(MirrorPrefs.KEY_EXT_FRAME, on)
                                 .remove(MirrorPrefs.KEY_UW_MIRROR) // 迁移：旧的 preference_uw_mirror 不再使用
                                 .apply();
                        MirrorPrefs.uwMirror = on;
                        try {
                            MainActivity.mcWriteUwMode(getActivity(), on);
                        } catch (Throwable t) {
                            McLog.w("extframe uwmode fail " + t);
                        }
                        McLog.w("UI extframe=" + on);
                        if (changed) {
                            // 每次开启只安排一次连接检查；关闭会使尚未执行的旧检查失效。
                            mcScheduleExtFrameConnectionHint(on);
                            // 内部镜像取景层只在 MainActivity.onCreate 建立，复用上游的 restartOpenCamera 让它立即生效
                            try {
                                MainActivity.restartOpenCameraDelayed(getActivity());
                            } catch (Throwable t) {
                                McLog.w("extframe restart fail " + t);
                            }
                        }
                        return true;
                    }
                });
                screen3.addPreference(extFrame);

                Preference extFrameHelp = new Preference(getActivity());
                extFrameHelp.setTitle("（实验性）外部帧输入 · 用法说明");
                extFrameHelp.setSummary("通用推帧协议、状态文件、拍照流程与黑屏排查");
                extFrameHelp.setOnPreferenceClickListener(pf -> {
                    showExtFrameHelp();
                    return true;
                });
                screen3.addPreference(extFrameHelp);

                // 魔镜相机：内层「兼容性 Camera Api2」勾选开关 —— 对 Camera2 API 的修饰（勾 = camera2_compat）。
                // 勾选态/是否可点（置灰）/summary 全部由 mcSyncCameraApiUi(...) 按真实值推导，见本方法末尾那次调用。
                mcApi2CompatCheck.setKey(MirrorPrefs.KEY_API2_COMPAT_CHECK);
                mcApi2CompatCheck.setPersistent(false); // 勾选态是真实值的投影，本身不写盘
                mcApi2CompatCheck.setTitle("（实验性）兼容性 Camera Api2");
                mcApi2CompatCheck.setOnPreferenceChangeListener(new OnPreferenceChangeListener() {
                    @Override
                    public boolean onPreferenceChange(Preference pref, Object newValue) {
                        // newValue 就是勾选后的新状态（TwoStatePreference.onClick 先 callChangeListener 再 setChecked）
                        final boolean compat = newValue instanceof Boolean && (Boolean) newValue;
                        mcApplyCameraApiChange(MirrorPrefs.apiValueForCompat(compat), MyPreferenceFragment.this.getActivity());
                        mcSyncCameraApiUi(mcApi2CompatCheck, PreferenceManager.getDefaultSharedPreferences(MyPreferenceFragment.this.getActivity()));
                        return true;
                    }
                });
                screen3.addPreference(mcApi2CompatCheck);

                // 「（实验性）Provider 高级调试」：给 exported 的 McScProvider 加闸门，默认关闭 = 拒绝外部调用
                CheckBoxPreference advProvider = new CheckBoxPreference(getActivity());
                advProvider.setKey(MirrorPrefs.KEY_ADV_PROVIDER);
                advProvider.setTitle("（实验性）Provider 高级调试");
                advProvider.setSummary("放行外部 App 通过 com.opencamerapro.sc 读取取景 SurfaceControl；关闭时一律拒绝（立即生效，无需重开 App）");
                advProvider.setChecked(sp.getBoolean(MirrorPrefs.KEY_ADV_PROVIDER, false));
                advProvider.setOnPreferenceChangeListener(new OnPreferenceChangeListener() {
                    @Override
                    public boolean onPreferenceChange(Preference pref, Object newValue) {
                        final boolean on = newValue instanceof Boolean && (Boolean) newValue;
                        MirrorPrefs.advProviderDebug = on;
                        McLog.w("UI adv provider=" + on);
                        return true;
                    }
                });
                screen3.addPreference(advProvider);

                CheckBoxPreference mc = new CheckBoxPreference(getActivity());
                mc.setKey(MirrorPrefs.KEY_MULTICAM);
                mc.setTitle("（实验性）显示「切换子摄像头」按钮");
                mc.setSummary("本机物理镜头 2/3 为 system only，打开后点它可能黑屏");
                mc.setChecked(sp.getBoolean(MirrorPrefs.KEY_MULTICAM, false));
                screen3.addPreference(mc);

                CheckBoxPreference sat = new CheckBoxPreference(getActivity());
                sat.setKey(MirrorPrefs.KEY_SAT);
                sat.setTitle("（实验性）强制私有 tag（SAT）");
                sat.setSummary("尝试写入 vivo SAT 私有 tag，用于测试超广角；可能无效");
                sat.setChecked(sp.getBoolean(MirrorPrefs.KEY_SAT, false));
                screen3.addPreference(sat);

                Preference rebuild = new Preference(getActivity());
                rebuild.setTitle("（实验性）强制重开相机");
                rebuild.setSummary("点一下立即 close/open 当前摄像头");
                rebuild.setOnPreferenceClickListener(pf -> {
                    MainActivity.mcShellReopen();
                    android.widget.Toast.makeText(getActivity(), "已触发重开", android.widget.Toast.LENGTH_SHORT).show();
                    return true;
                });
                screen3.addPreference(rebuild);
            }

            // 魔镜相机：两块「相机 API」UI 的状态在这里统一按真实值推导一次 ——
            // 外层列表的显示值（old / camera2）、内层「兼容性 Camera Api2」的 checked（真实值是不是 compat）
            // 与 enabled（外层是不是 Original camera API，是则置灰）。每次改值都会重开 App，重开后就是这套推导在生效。
            mcSyncCameraApiUi(mcApi2CompatCheck, sp);
        }

        // 魔镜相机：若本 fragment 是被用来打开某个 OpenCameraPro 子页（见 onPreferenceTreeClick），
        // 则把根屏幕切到那个子页 —— 必须在上面注入完成后再切，子页才包含注入的条目
        {
            final Bundle mc_args = getArguments();
            final String mc_screen_key = mc_args != null ? mc_args.getString("mc_screen_key") : null;
            if (mc_screen_key != null) {
                PreferenceScreen mc_sub = (PreferenceScreen) findPreference(mc_screen_key);
                if (mc_sub != null) {
                    setPreferenceScreen(mc_sub);
                    McLog.w("open subscreen " + mc_screen_key);
                    // 子页 Fragment 的唯一任务就是把根屏幕切到子页：上游下面那一大段「按 bundle 参数裁剪设置树」的
                    // 代码在本作用域里 findPreference(...) 会返回 null（例如 preference_category_camera_controls /
                    // preference_category_online），曾导致 PreferenceGroup.removePreference 的 NPE，所以这里必须直接返回。
                    // 但仍补上子页显示所需的最小状态（edge-to-edge 与 cameraId，见本方法末尾与 onViewCreated）。
                    try {
                        final Bundle mc_bundle = getArguments();
                        if (mc_bundle != null) {
                            this.edge_to_edge_mode = mc_bundle.getBoolean("edge_to_edge_mode");
                            this.cameraId = mc_bundle.getInt("cameraId");
                        }
                    } catch (Throwable t) {
                        McLog.w("subscreen minimal init fail " + t);
                    }
                    return;
                }
                else {
                    // 理论上不会发生（子页 key 来自 XML）；真发生了就按普通设置树继续，至少不崩
                    McLog.w("subscreen not found " + mc_screen_key);
                }
            }
        }

        final Bundle bundle = getArguments();
        this.edge_to_edge_mode = bundle.getBoolean("edge_to_edge_mode");
        this.cameraId = bundle.getInt("cameraId");
        if( MyDebug.LOG )
            Log.d(TAG, "cameraId: " + cameraId);
        final int nCameras = bundle.getInt("nCameras");
        if( MyDebug.LOG )
            Log.d(TAG, "nCameras: " + nCameras);

        final boolean camera_open = bundle.getBoolean("camera_open");
        if( MyDebug.LOG )
            Log.d(TAG, "camera_open: " + camera_open);

        final String camera_api = bundle.getString("camera_api");

        final String photo_mode_string = bundle.getString("photo_mode_string");

        final boolean using_android_l = bundle.getBoolean("using_android_l");
        if( MyDebug.LOG )
            Log.d(TAG, "using_android_l: " + using_android_l);

        final int camera_orientation = bundle.getInt("camera_orientation");
        if( MyDebug.LOG )
            Log.d(TAG, "camera_orientation: " + camera_orientation);

        final float min_zoom_factor = bundle.getFloat("min_zoom_factor");
        final float max_zoom_factor = bundle.getFloat("max_zoom_factor");

        final SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this.getActivity());

        final boolean supports_auto_stabilise = bundle.getBoolean("supports_auto_stabilise");
        if( MyDebug.LOG )
            Log.d(TAG, "supports_auto_stabilise: " + supports_auto_stabilise);

		/*if( !supports_auto_stabilise ) {
			Preference pref = findPreference("preference_auto_stabilise");
			PreferenceGroup pg = (PreferenceGroup)this.findPreference("preference_category_camera_effects");
        	pg.removePreference(pref);
		}*/

        //readFromBundle(bundle, "color_effects", Preview.getColorEffectPreferenceKey(), Camera.Parameters.EFFECT_NONE, "preference_category_camera_effects");
        //readFromBundle(bundle, "scene_modes", Preview.getSceneModePreferenceKey(), Camera.Parameters.SCENE_MODE_AUTO, "preference_category_camera_effects");
        //readFromBundle(bundle, "white_balances", Preview.getWhiteBalancePreferenceKey(), Camera.Parameters.WHITE_BALANCE_AUTO, "preference_category_camera_effects");
        //readFromBundle(bundle, "isos", Preview.getISOPreferenceKey(), "auto", "preference_category_camera_effects");
        //readFromBundle(bundle, "exposures", "preference_exposure", "0", "preference_category_camera_effects");

        final boolean supports_face_detection = bundle.getBoolean("supports_face_detection");
        if( MyDebug.LOG )
            Log.d(TAG, "supports_face_detection: " + supports_face_detection);

        if( !supports_face_detection  && ( camera_open || sharedPreferences.getBoolean(PreferenceKeys.FaceDetectionPreferenceKey, false) == false ) ) {
            // if camera not open, we'll think this setting isn't supported - but should only remove
            // this preference if it's set to the default (otherwise if user sets to a non-default
            // value that causes camera to not open, user won't be able to put it back to the
            // default!)
            Preference pref = findPreference(PreferenceKeys.FaceDetectionPreferenceKey);
            PreferenceGroup pg = (PreferenceGroup)this.findPreference("preference_category_camera_controls");
            // 防御：某些作用域（例如子页 Fragment）里 findPreference 可能返回 null
            if( pg != null && pref != null )
                pg.removePreference(pref);
        }

        final int preview_width = bundle.getInt("preview_width");
        final int preview_height = bundle.getInt("preview_height");
        final int [] preview_widths = bundle.getIntArray("preview_widths");
        final int [] preview_heights = bundle.getIntArray("preview_heights");
        final int [] video_widths = bundle.getIntArray("video_widths");
        final int [] video_heights = bundle.getIntArray("video_heights");

        final int resolution_width = bundle.getInt("resolution_width");
        final int resolution_height = bundle.getInt("resolution_height");
        final int [] widths = bundle.getIntArray("resolution_widths");
        final int [] heights = bundle.getIntArray("resolution_heights");
        final boolean [] supports_burst = bundle.getBooleanArray("resolution_supports_burst");

        final boolean supports_raw = bundle.getBoolean("supports_raw");
        if( MyDebug.LOG )
            Log.d(TAG, "supports_raw: " + supports_raw);

        final boolean supports_hdr = bundle.getBoolean("supports_hdr");
        if( MyDebug.LOG )
            Log.d(TAG, "supports_hdr: " + supports_hdr);

        final boolean supports_panorama = bundle.getBoolean("supports_panorama");
        if( MyDebug.LOG )
            Log.d(TAG, "supports_panorama: " + supports_panorama);

        final boolean has_gyro_sensors = bundle.getBoolean("has_gyro_sensors");
        if( MyDebug.LOG )
            Log.d(TAG, "has_gyro_sensors: " + has_gyro_sensors);

        final boolean supports_expo_bracketing = bundle.getBoolean("supports_expo_bracketing");
        if( MyDebug.LOG )
            Log.d(TAG, "supports_expo_bracketing: " + supports_expo_bracketing);

        final boolean supports_exposure_compensation = bundle.getBoolean("supports_exposure_compensation");
        final int exposure_compensation_min = bundle.getInt("exposure_compensation_min");
        final int exposure_compensation_max = bundle.getInt("exposure_compensation_max");
        if( MyDebug.LOG ) {
            Log.d(TAG, "supports_exposure_compensation: " + supports_exposure_compensation);
            Log.d(TAG, "exposure_compensation_min: " + exposure_compensation_min);
            Log.d(TAG, "exposure_compensation_max: " + exposure_compensation_max);
        }

        final boolean supports_iso_range = bundle.getBoolean("supports_iso_range");
        final int iso_range_min = bundle.getInt("iso_range_min");
        final int iso_range_max = bundle.getInt("iso_range_max");
        if( MyDebug.LOG ) {
            Log.d(TAG, "supports_iso_range: " + supports_iso_range);
            Log.d(TAG, "iso_range_min: " + iso_range_min);
            Log.d(TAG, "iso_range_max: " + iso_range_max);
        }

        final boolean supports_exposure_time = bundle.getBoolean("supports_exposure_time");
        final long exposure_time_min = bundle.getLong("exposure_time_min");
        final long exposure_time_max = bundle.getLong("exposure_time_max");
        if( MyDebug.LOG ) {
            Log.d(TAG, "supports_exposure_time: " + supports_exposure_time);
            Log.d(TAG, "exposure_time_min: " + exposure_time_min);
            Log.d(TAG, "exposure_time_max: " + exposure_time_max);
        }

        final boolean supports_white_balance_temperature = bundle.getBoolean("supports_white_balance_temperature");
        final int white_balance_temperature_min = bundle.getInt("white_balance_temperature_min");
        final int white_balance_temperature_max = bundle.getInt("white_balance_temperature_max");
        if( MyDebug.LOG ) {
            Log.d(TAG, "supports_white_balance_temperature: " + supports_white_balance_temperature);
            Log.d(TAG, "white_balance_temperature_min: " + white_balance_temperature_min);
            Log.d(TAG, "white_balance_temperature_max: " + white_balance_temperature_max);
        }

        final boolean is_multi_cam = bundle.getBoolean("is_multi_cam");
        if( MyDebug.LOG )
            Log.d(TAG, "is_multi_cam: " + is_multi_cam);

        final String [] video_quality = bundle.getStringArray("video_quality");

        final String current_video_quality = bundle.getString("current_video_quality");
        final int video_frame_width = bundle.getInt("video_frame_width");
        final int video_frame_height = bundle.getInt("video_frame_height");
        final int video_bit_rate = bundle.getInt("video_bit_rate");
        final int video_frame_rate = bundle.getInt("video_frame_rate");
        final double video_capture_rate = bundle.getDouble("video_capture_rate");
        final boolean video_high_speed = bundle.getBoolean("video_high_speed");
        final float video_capture_rate_factor = bundle.getFloat("video_capture_rate_factor");

        final boolean supports_optical_stabilization = bundle.getBoolean("supports_optical_stabilization");
        final boolean optical_stabilization_enabled = bundle.getBoolean("optical_stabilization_enabled");

        final boolean supports_video_stabilization = bundle.getBoolean("supports_video_stabilization");
        if( MyDebug.LOG )
            Log.d(TAG, "supports_video_stabilization: " + supports_video_stabilization);

        final boolean video_stabilization_enabled = bundle.getBoolean("video_stabilization_enabled");

        final boolean can_disable_shutter_sound = bundle.getBoolean("can_disable_shutter_sound");
        if( MyDebug.LOG )
            Log.d(TAG, "can_disable_shutter_sound: " + can_disable_shutter_sound);

        final int tonemap_max_curve_points = bundle.getInt("tonemap_max_curve_points");
        final boolean supports_tonemap_curve = bundle.getBoolean("supports_tonemap_curve");
        if( MyDebug.LOG ) {
            Log.d(TAG, "tonemap_max_curve_points: " + tonemap_max_curve_points);
            Log.d(TAG, "supports_tonemap_curve: " + supports_tonemap_curve);
        }

        final float camera_view_angle_x = bundle.getFloat("camera_view_angle_x");
        final float camera_view_angle_y = bundle.getFloat("camera_view_angle_y");
        if( MyDebug.LOG ) {
            Log.d(TAG, "camera_view_angle_x: " + camera_view_angle_x);
            Log.d(TAG, "camera_view_angle_y: " + camera_view_angle_y);
        }

        {
            final boolean supports_camera2 = bundle.getBoolean("supports_camera2");
            if( MyDebug.LOG )
                Log.d(TAG, "supports_camera2: " + supports_camera2);

            // 魔镜相机：「相机 API」外层列表已经完全由 onCreate 的注入块接管：
            //   留在原生「在线」类别（preference_category_online）原位、换用 UI key preference_camera_api_ui、
            //   候选只有 Original camera API / Camera2 API，真实值 preference_camera_api 由它的 change listener 手写。
            // 所以这里**绝不能**再对真实 key 调 readFromBundle()：那段会用「三选一」（含 camera2_compat）的候选去 setEntries，
            // 并在真实值 = camera2_compat（不在候选里）时 setValue 一个非法值 —— 列表会显示不出来（getEntry()=null），
            // 用户一动还会把兼容模式冲成普通 camera2。「外层两项列表 + 子页勾选开关」的新结构见 onCreate 注入块。
            if( MyDebug.LOG )
                Log.d(TAG, "camera api handled by injected two-layer UI (ui key=" + MirrorPrefs.KEY_CAMERA_API_UI + "), skip readFromBundle");
        }
        /*final boolean supports_camera2 = bundle.getBoolean("supports_camera2");
        if( MyDebug.LOG )
            Log.d(TAG, "supports_camera2: " + supports_camera2);
        if( supports_camera2 ) {
            final Preference pref = findPreference("preference_use_camera2");
            pref.setOnPreferenceClickListener(new OnPreferenceClickListener() {
                @Override
                public boolean onPreferenceClick(Preference arg0) {
                    if( pref.getKey().equals("preference_use_camera2") ) {
                        if( MyDebug.LOG )
                            Log.d(TAG, "user clicked camera2 API - need to restart");
                        MainActivity main_activity = (MainActivity)MyPreferenceFragment.this.getActivity();
                        main_activity.restartOpenCamera();
                        return false;
                    }
                    return false;
                }
            });
        }
        else {
            Preference pref = findPreference("preference_use_camera2");
            PreferenceGroup pg = (PreferenceGroup)this.findPreference("preference_category_online");
            pg.removePreference(pref);
        }*/

        // 魔镜相机：「在线帮助」「隐私政策」入口已从 XML 移除，对应的点击监听一并删除。
        // （MainActivity.launchOnlineHelp() 与 clickedPrivacyPolicy() 保留，避免其它调用点编译失败。）

        {
            final Preference pref = findPreference("preference_about");
            pref.setOnPreferenceClickListener(new OnPreferenceClickListener() {
                @Override
                public boolean onPreferenceClick(Preference arg0) {
                    if( pref.getKey().equals("preference_about") ) {
                        if( MyDebug.LOG )
                            Log.d(TAG, "user clicked about");
                        AlertDialog.Builder alertDialog = new AlertDialog.Builder(MyPreferenceFragment.this.getActivity());
                        alertDialog.setTitle(R.string.preference_about);
                        final StringBuilder about_string = new StringBuilder();
                        String version = "UNKNOWN_VERSION";
                        int version_code = -1;
                        try {
                            PackageInfo pInfo = MyPreferenceFragment.this.getActivity().getPackageManager().getPackageInfo(MyPreferenceFragment.this.getActivity().getPackageName(), 0);
                            version = pInfo.versionName;
                            version_code = pInfo.versionCode;
                        }
                        catch(NameNotFoundException e) {
                            MyDebug.logStackTrace(TAG, "NameNotFoundException exception trying to get version number", e);
                        }
                        about_string.append("OpenCameraPro v");
                        about_string.append(version);
                        about_string.append("\nCode: ");
                        about_string.append(version_code);
                        about_string.append("\n\n作者：CishengQiu（OpenCameraPro）");
                        about_string.append("\n基于 Open Camera © 2013–2026 Mark Harman（GPL v3）二次修改");
                        about_string.append("\nPackage: ");
                        about_string.append(MyPreferenceFragment.this.getActivity().getPackageName());
                        about_string.append("\nAndroid API version: ");
                        about_string.append(Build.VERSION.SDK_INT);
                        about_string.append("\nDevice manufacturer: ");
                        about_string.append(Build.MANUFACTURER);
                        about_string.append("\nDevice model: ");
                        about_string.append(Build.MODEL);
                        if( Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R ) {
                            // use non-deprecated equivalent of Display.getSize()
                            WindowMetrics window_metrics = MyPreferenceFragment.this.getActivity().getWindowManager().getCurrentWindowMetrics();
                            final WindowInsets windowInsets = window_metrics.getWindowInsets();
                            Insets insets = windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars() | WindowInsets.Type.displayCutout());
                            int insetsWidth = insets.right + insets.left;
                            int insetsHeight = insets.top + insets.bottom;
                            final Rect bounds = window_metrics.getBounds();
                            int display_x = bounds.width() - insetsWidth;
                            int display_y = bounds.height() - insetsHeight;
                            about_string.append("\nDisplay size: ");
                            about_string.append(display_x);
                            about_string.append("x");
                            about_string.append(display_y);
                        }
                        else {
                            Point display_size = new Point();
                            Display display = MyPreferenceFragment.this.getActivity().getWindowManager().getDefaultDisplay();
                            display.getSize(display_size);
                            about_string.append("\nDisplay size: ");
                            about_string.append(display_size.x);
                            about_string.append("x");
                            about_string.append(display_size.y);
                        }
                        about_string.append("\nCurrent camera ID: ");
                        about_string.append(cameraId);
                        about_string.append("\nNo. of cameras: ");
                        about_string.append(nCameras);
                        about_string.append("\nMulti-camera?: ");
                        about_string.append(is_multi_cam);
                        about_string.append("\nCamera API: ");
                        about_string.append(camera_api);
                        about_string.append("\nCamera orientation: ");
                        about_string.append(camera_orientation);
                        about_string.append("\nPhoto mode: ");
                        about_string.append(photo_mode_string==null ? "UNKNOWN" : photo_mode_string);
                        {
                            String last_video_error = sharedPreferences.getString("last_video_error", "");
                            if( !last_video_error.isEmpty() ) {
                                about_string.append("\nLast video error: ");
                                about_string.append(last_video_error);
                            }
                        }
                        about_string.append("\nMin zoom factor: ");
                        about_string.append(min_zoom_factor);
                        about_string.append("\nMax zoom factor: ");
                        about_string.append(max_zoom_factor);
                        if( preview_widths != null && preview_heights != null ) {
                            about_string.append("\nPreview resolutions: ");
                            for(int i=0;i<preview_widths.length;i++) {
                                if( i > 0 ) {
                                    about_string.append(", ");
                                }
                                about_string.append(preview_widths[i]);
                                about_string.append("x");
                                about_string.append(preview_heights[i]);
                            }
                        }
                        about_string.append("\nPreview resolution: ");
                        about_string.append(preview_width);
                        about_string.append("x");
                        about_string.append(preview_height);
                        if( widths != null && heights != null ) {
                            about_string.append("\nPhoto resolutions: ");
                            for(int i=0;i<widths.length;i++) {
                                if( i > 0 ) {
                                    about_string.append(", ");
                                }
                                about_string.append(widths[i]);
                                about_string.append("x");
                                about_string.append(heights[i]);
                                if( supports_burst != null && !supports_burst[i] ) {
                                    about_string.append("[no burst]");
                                }
                            }
                        }
                        about_string.append("\nPhoto resolution: ");
                        about_string.append(resolution_width);
                        about_string.append("x");
                        about_string.append(resolution_height);
                        if( video_quality != null ) {
                            about_string.append("\nVideo qualities: ");
                            for(int i=0;i<video_quality.length;i++) {
                                if( i > 0 ) {
                                    about_string.append(", ");
                                }
                                about_string.append(video_quality[i]);
                            }
                        }
                        if( video_widths != null && video_heights != null ) {
                            about_string.append("\nVideo resolutions: ");
                            for(int i=0;i<video_widths.length;i++) {
                                if( i > 0 ) {
                                    about_string.append(", ");
                                }
                                about_string.append(video_widths[i]);
                                about_string.append("x");
                                about_string.append(video_heights[i]);
                            }
                        }
                        about_string.append("\nVideo quality: ");
                        about_string.append(current_video_quality);
                        about_string.append("\nVideo frame width: ");
                        about_string.append(video_frame_width);
                        about_string.append("\nVideo frame height: ");
                        about_string.append(video_frame_height);
                        about_string.append("\nVideo bit rate: ");
                        about_string.append(video_bit_rate);
                        about_string.append("\nVideo frame rate: ");
                        about_string.append(video_frame_rate);
                        about_string.append("\nVideo capture rate: ");
                        about_string.append(video_capture_rate);
                        about_string.append("\nVideo high speed: ");
                        about_string.append(video_high_speed);
                        about_string.append("\nVideo capture rate factor: ");
                        about_string.append(video_capture_rate_factor);
                        about_string.append("\nAuto-level?: ");
                        about_string.append(getString(supports_auto_stabilise ? R.string.about_available : R.string.about_not_available));
                        about_string.append("\nAuto-level enabled?: ");
                        about_string.append(sharedPreferences.getBoolean(PreferenceKeys.AutoStabilisePreferenceKey, false));
                        about_string.append("\nFace detection?: ");
                        about_string.append(getString(supports_face_detection ? R.string.about_available : R.string.about_not_available));
                        about_string.append("\nRAW?: ");
                        about_string.append(getString(supports_raw ? R.string.about_available : R.string.about_not_available));
                        about_string.append("\nHDR?: ");
                        about_string.append(getString(supports_hdr ? R.string.about_available : R.string.about_not_available));
                        about_string.append("\nPanorama?: ");
                        about_string.append(getString(supports_panorama ? R.string.about_available : R.string.about_not_available));
                        about_string.append("\nGyro sensors?: ");
                        about_string.append(getString(has_gyro_sensors ? R.string.about_available : R.string.about_not_available));
                        about_string.append("\nExpo?: ");
                        about_string.append(getString(supports_expo_bracketing ? R.string.about_available : R.string.about_not_available));
                        about_string.append("\nExpo compensation?: ");
                        about_string.append(getString(supports_exposure_compensation ? R.string.about_available : R.string.about_not_available));
                        if( supports_exposure_compensation ) {
                            about_string.append("\nExposure compensation range: ");
                            about_string.append(exposure_compensation_min);
                            about_string.append(" to ");
                            about_string.append(exposure_compensation_max);
                        }
                        about_string.append("\nManual ISO?: ");
                        about_string.append(getString(supports_iso_range ? R.string.about_available : R.string.about_not_available));
                        if( supports_iso_range ) {
                            about_string.append("\nISO range: ");
                            about_string.append(iso_range_min);
                            about_string.append(" to ");
                            about_string.append(iso_range_max);
                        }
                        about_string.append("\nManual exposure?: ");
                        about_string.append(getString(supports_exposure_time ? R.string.about_available : R.string.about_not_available));
                        if( supports_exposure_time ) {
                            about_string.append("\nExposure range: ");
                            about_string.append(exposure_time_min);
                            about_string.append(" to ");
                            about_string.append(exposure_time_max);
                        }
                        about_string.append("\nManual WB?: ");
                        about_string.append(getString(supports_white_balance_temperature ? R.string.about_available : R.string.about_not_available));
                        if( supports_white_balance_temperature ) {
                            about_string.append("\nWB temperature: ");
                            about_string.append(white_balance_temperature_min);
                            about_string.append(" to ");
                            about_string.append(white_balance_temperature_max);
                        }
                        about_string.append("\nOptical stabilization?: ");
                        about_string.append(getString(supports_optical_stabilization ? R.string.about_available : R.string.about_not_available));
                        about_string.append("\nOptical stabilization enabled?: ");
                        about_string.append(optical_stabilization_enabled);
                        about_string.append("\nVideo stabilization?: ");
                        about_string.append(getString(supports_video_stabilization ? R.string.about_available : R.string.about_not_available));
                        about_string.append("\nVideo stabilization enabled?: ");
                        about_string.append(video_stabilization_enabled);
                        about_string.append("\nTonemap curve?: ");
                        about_string.append(getString(supports_tonemap_curve ? R.string.about_available : R.string.about_not_available));
                        about_string.append("\nTonemap max curve points: ");
                        about_string.append(tonemap_max_curve_points);
                        about_string.append("\nCan disable shutter sound?: ");
                        about_string.append(getString(can_disable_shutter_sound ? R.string.about_available : R.string.about_not_available));

                        about_string.append("\nCamera view angle: ").append(camera_view_angle_x).append(" , ").append(camera_view_angle_y);

                        about_string.append("\nFlash modes: ");
                        String [] flash_values = bundle.getStringArray("flash_values");
                        if( flash_values != null && flash_values.length > 0 ) {
                            for(int i=0;i<flash_values.length;i++) {
                                if( i > 0 ) {
                                    about_string.append(", ");
                                }
                                about_string.append(flash_values[i]);
                            }
                        }
                        else {
                            about_string.append("None");
                        }
                        about_string.append("\nFocus modes: ");
                        String [] focus_values = bundle.getStringArray("focus_values");
                        if( focus_values != null && focus_values.length > 0 ) {
                            for(int i=0;i<focus_values.length;i++) {
                                if( i > 0 ) {
                                    about_string.append(", ");
                                }
                                about_string.append(focus_values[i]);
                            }
                        }
                        else {
                            about_string.append("None");
                        }
                        about_string.append("\nColor effects: ");
                        String [] color_effects_values = bundle.getStringArray("color_effects");
                        if( color_effects_values != null && color_effects_values.length > 0 ) {
                            for(int i=0;i<color_effects_values.length;i++) {
                                if( i > 0 ) {
                                    about_string.append(", ");
                                }
                                about_string.append(color_effects_values[i]);
                            }
                        }
                        else {
                            about_string.append("None");
                        }
                        about_string.append("\nScene modes: ");
                        String [] scene_modes_values = bundle.getStringArray("scene_modes");
                        if( scene_modes_values != null && scene_modes_values.length > 0 ) {
                            for(int i=0;i<scene_modes_values.length;i++) {
                                if( i > 0 ) {
                                    about_string.append(", ");
                                }
                                about_string.append(scene_modes_values[i]);
                            }
                        }
                        else {
                            about_string.append("None");
                        }
                        about_string.append("\nWhite balances: ");
                        String [] white_balances_values = bundle.getStringArray("white_balances");
                        if( white_balances_values != null && white_balances_values.length > 0 ) {
                            for(int i=0;i<white_balances_values.length;i++) {
                                if( i > 0 ) {
                                    about_string.append(", ");
                                }
                                about_string.append(white_balances_values[i]);
                            }
                        }
                        else {
                            about_string.append("None");
                        }
                        if( !using_android_l ) {
                            about_string.append("\nISOs: ");
                            String[] isos = bundle.getStringArray("isos");
                            if (isos != null && isos.length > 0) {
                                for (int i = 0; i < isos.length; i++) {
                                    if (i > 0) {
                                        about_string.append(", ");
                                    }
                                    about_string.append(isos[i]);
                                }
                            } else {
                                about_string.append("None");
                            }
                            String iso_key = bundle.getString("iso_key");
                            if (iso_key != null) {
                                about_string.append("\nISO key: ");
                                about_string.append(iso_key);
                            }
                        }

                        int magnetic_accuracy = bundle.getInt("magnetic_accuracy");
                        about_string.append("\nMagnetic accuracy?: ");
                        about_string.append(magnetic_accuracy);

                        about_string.append("\nUsing SAF?: ");
                        about_string.append(sharedPreferences.getBoolean(PreferenceKeys.UsingSAFPreferenceKey, false));
                        String save_location = sharedPreferences.getString(PreferenceKeys.SaveLocationPreferenceKey, "OpenCamera");
                        about_string.append("\nSave Location: ");
                        about_string.append(save_location);
                        String save_location_saf = sharedPreferences.getString(PreferenceKeys.SaveLocationSAFPreferenceKey, "");
                        about_string.append("\nSave Location SAF: ");
                        about_string.append(save_location_saf);

                        about_string.append("\nParameters: ");
                        String parameters_string = bundle.getString("parameters_string");
                        if( parameters_string != null ) {
                            about_string.append(parameters_string);
                        }
                        else {
                            about_string.append("None");
                        }

                        SpannableString span = new SpannableString(about_string);

                        // clickable text is only supported if we call setMovementMethod on the TextView - which means we need to create
                        // our own for the AlertDialog!
                        @SuppressLint("InflateParams") // we add the view to the alert dialog in addTextViewForAlertDialog()
                        final View dialog_view = LayoutInflater.from(getActivity()).inflate(R.layout.alertdialog_textview, null);
                        final TextView textView = dialog_view.findViewById(R.id.text_view);

                        textView.setText(span);
                        textView.setMovementMethod(LinkMovementMethod.getInstance());
                        textView.setTextAppearance(getActivity(), android.R.style.TextAppearance_Medium);
                        addTextViewForAlertDialog(alertDialog, textView);
                        //alertDialog.setMessage(about_string);

                        alertDialog.setPositiveButton(android.R.string.ok, null);
                        alertDialog.setNegativeButton(R.string.about_copy_to_clipboard, new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface dialog, int id) {
                                if( MyDebug.LOG )
                                    Log.d(TAG, "user clicked copy to clipboard");
                                ClipboardManager clipboard = (ClipboardManager) getActivity().getSystemService(Activity.CLIPBOARD_SERVICE);
                                ClipData clip = ClipData.newPlainText("OpenCamera About", about_string);
                                clipboard.setPrimaryClip(clip);
                            }
                        });
                        final AlertDialog alert = alertDialog.create();
                        // AlertDialog.Builder.setOnDismissListener() requires API level 17, so do it this way instead
                        alert.setOnDismissListener(new DialogInterface.OnDismissListener() {
                            @Override
                            public void onDismiss(DialogInterface arg0) {
                                if( MyDebug.LOG )
                                    Log.d(TAG, "about dialog dismissed");
                                dialogs.remove(alert);
                            }
                        });
                        alert.show();
                        dialogs.add(alert);
                        return false;
                    }
                    return false;
                }
            });
        }

        setupDependencies();

        if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA ) {
            // handle on back behaviour - workaround for not yet using AndroidX Fragments
            preferenceFragmentOnBackPressedCallback = new PreferenceFragmentOnBackPressedCallback(true);
            MainActivity main_activity = (MainActivity)MyPreferenceFragment.this.getActivity();
            main_activity.getOnBackPressedDispatcher().addCallback(main_activity, preferenceFragmentOnBackPressedCallback);
        }
    }

    private PreferenceFragmentOnBackPressedCallback preferenceFragmentOnBackPressedCallback;

    private class PreferenceFragmentOnBackPressedCallback extends OnBackPressedCallback {
        public PreferenceFragmentOnBackPressedCallback(boolean enabled) {
            super(enabled);
        }

        @Override
        public void handleOnBackPressed() {
            getFragmentManager().popBackStack();
        }
    }

    @Override
    public void onViewCreated(View view, Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        if( edge_to_edge_mode ) {
            handleEdgeToEdge(view);
        }
    }

    static void handleEdgeToEdge(View view) {
        ViewCompat.setOnApplyWindowInsetsListener(view, (v, windowInsets) -> {
            //androidx.core.graphics.Insets insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            // don't need to avoid WindowInsetsCompat.Type.displayCutout(), as we already do this for the entire activity (see MainActivity's setOnApplyWindowInsetsListener)
            androidx.core.graphics.Insets insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(insets.left, insets.top, insets.right, insets.bottom);
            return WindowInsetsCompat.CONSUMED;
        });
        view.requestApplyInsets();
    }

    /** Adds a TextView to an AlertDialog builder, placing it inside a scrollview and adding appropriate padding.
     */
    private void addTextViewForAlertDialog(AlertDialog.Builder alertDialog, TextView textView) {
        final float scale = getActivity().getResources().getDisplayMetrics().density;
        ScrollView scrollView = new ScrollView(getActivity());
        scrollView.addView(textView);
        // padding values from /sdk/platforms/android-18/data/res/layout/alert_dialog.xml
        textView.setPadding((int)(5*scale+0.5f), (int)(5*scale+0.5f), (int)(5*scale+0.5f), (int)(5*scale+0.5f));
        scrollView.setPadding((int)(14*scale+0.5f), (int)(2*scale+0.5f), (int)(10*scale+0.5f), (int)(12*scale+0.5f));
        alertDialog.setView(scrollView);
    }

    /** Programmatically set up dependencies for preference types (e.g., ListPreference) that don't
     *  support this in xml (such as SwitchPreference and CheckBoxPreference), or where this depends
     *  on the device (e.g., Android version).
     */
    private void setupDependencies() {
    }

    /* The user clicked the privacy policy preference.
     */
    public void clickedPrivacyPolicy() {
        if( MyDebug.LOG )
            Log.d(TAG, "clickedPrivacyPolicy()");
        /*MainActivity main_activity = (MainActivity)MyPreferenceFragment.this.getActivity();
        main_activity.launchOnlinePrivacyPolicy();*/

        AlertDialog.Builder alertDialog = new AlertDialog.Builder(MyPreferenceFragment.this.getActivity());
        alertDialog.setTitle(R.string.preference_privacy_policy);

        //SpannableString span = new SpannableString(getActivity().getResources().getString(R.string.preference_privacy_policy_text));
        //Linkify.addLinks(span, Linkify.WEB_URLS | Linkify.EMAIL_ADDRESSES);
        String privacy_policy_text = getActivity().getResources().getString(R.string.preference_privacy_policy_text);
        Spanned span = Html.fromHtml(privacy_policy_text);
        // clickable text is only supported if we call setMovementMethod on the TextView - which means we need to create
        // our own for the AlertDialog!
        @SuppressLint("InflateParams") // we add the view to the alert dialog in addTextViewForAlertDialog()
        final View dialog_view = LayoutInflater.from(getActivity()).inflate(R.layout.alertdialog_textview, null);
        final TextView textView = dialog_view.findViewById(R.id.text_view);
        textView.setText(span);
        textView.setMovementMethod(LinkMovementMethod.getInstance());
        textView.setTextAppearance(getActivity(), android.R.style.TextAppearance_Medium);
        addTextViewForAlertDialog(alertDialog, textView);
        //alertDialog.setMessage(R.string.preference_privacy_policy_text);

        alertDialog.setPositiveButton(android.R.string.ok, null);
        alertDialog.setNegativeButton(R.string.preference_privacy_policy_online, new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface dialog, int which) {
                if( MyDebug.LOG )
                    Log.d(TAG, "online privacy policy");
                MainActivity main_activity = (MainActivity)MyPreferenceFragment.this.getActivity();
                main_activity.launchOnlinePrivacyPolicy();
            }
        });
        final AlertDialog alert = alertDialog.create();
        // AlertDialog.Builder.setOnDismissListener() requires API level 17, so do it this way instead
        alert.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface arg0) {
                if( MyDebug.LOG )
                    Log.d(TAG, "reset dialog dismissed");
                dialogs.remove(alert);
            }
        });
        alert.show();
        dialogs.add(alert);
    }

    /** Removes an entry and value pair from a ListPreference, if it exists.
     * @param pref The ListPreference to remove the supplied entry/value.
     * @param filter_value The value to remove from the list.
     */
    static void filterArrayEntry(ListPreference pref, String filter_value) {
        {
            CharSequence [] orig_entries = pref.getEntries();
            CharSequence [] orig_values = pref.getEntryValues();
            List<CharSequence> new_entries = new ArrayList<>();
            List<CharSequence> new_values = new ArrayList<>();
            for(int i=0;i<orig_entries.length;i++) {
                CharSequence value = orig_values[i];
                if( !value.equals(filter_value) ) {
                    new_entries.add(orig_entries[i]);
                    new_values.add(value);
                }
            }
            CharSequence [] new_entries_arr = new CharSequence[new_entries.size()];
            new_entries.toArray(new_entries_arr);
            CharSequence [] new_values_arr = new CharSequence[new_values.size()];
            new_values.toArray(new_values_arr);
            pref.setEntries(new_entries_arr);
            pref.setEntryValues(new_values_arr);
        }
    }

    public static class SaveFolderChooserDialog extends FolderChooserDialog {
        @Override
        public void onDismiss(DialogInterface dialog) {
            if( MyDebug.LOG )
                Log.d(TAG, "FolderChooserDialog dismissed");
            // n.b., fragments have to be static (as they might be inserted into a new Activity - see http://stackoverflow.com/questions/15571010/fragment-inner-class-should-be-static),
            // so we access the MainActivity via the fragment's getActivity().
            MainActivity main_activity = (MainActivity)this.getActivity();
            if( main_activity != null ) { // main_activity may be null if this is being closed via MainActivity.onNewIntent()
                String new_save_location = this.getChosenFolder();
                main_activity.getSaveLocationHandler().updateSaveFolder(new_save_location);
            }
            super.onDismiss(dialog);
        }
    }

    /** 魔镜相机：把「相机 API」两层 UI（外层列表的 UI 值 / 内层「兼容性 Camera Api2」勾选态）
     *  统一按真实值 PreferenceKeys.CameraAPIPreferenceKey 推导一次：
     *    - 外层 ListPreference 的显示值：old → old；camera2 或 camera2_compat → camera2
     *      （用 UI key preference_camera_api_ui 承载，persistent=false，绝不动真实 key）；
     *    - 内层勾选开关：checked = 真实值是不是 camera2_compat；
     *    - 内层勾选开关的可点性：外层为 Original camera API 时置灰（setEnabled(false)），并在 summary 里说明；
     *      外层为 Camera2 API（含兼容模式）时恢复可点。
     *  这条路径在每次注入设置树时都会跑；真实值变化后 App 会重开，重开后就是它重新推导。 */
    private void mcSyncCameraApiUi(final CheckBoxPreference compatCheck, final SharedPreferences sp) {
        if( sp == null )
            return;
        final String real = sp.getString(PreferenceKeys.CameraAPIPreferenceKey, PreferenceKeys.CameraAPIPreferenceDefault);
        final boolean is_old = MirrorPrefs.VALUE_API_OLD.equals(real);
        final boolean compat = MirrorPrefs.isCompatApi(real);
        // 外层列表：本身不写盘，只是把真实值投影成两项之一
        final Preference apiPref = findPreference(MirrorPrefs.KEY_CAMERA_API_UI);
        if( apiPref instanceof ListPreference ) {
            final ListPreference apiList = (ListPreference) apiPref;
            if( apiList.getEntries() != null && apiList.getEntryValues() != null && apiList.findIndexOfValue(MirrorPrefs.outerUiValueFromReal(real)) >= 0 ) {
                apiList.setValue(MirrorPrefs.outerUiValueFromReal(real));
            }
        }
        // 内层勾选开关
        if( compatCheck != null ) {
            compatCheck.setChecked(compat);
            compatCheck.setEnabled(!is_old);
            compatCheck.setSummary(is_old
                    ? "当前使用 Original camera API，此项无效；外层「相机 API」选 Camera2 API 后生效"
                    : (compat
                        ? "已开启：跳过厂商相机扩展查询，用于绕开 vivo HAL 私有扩展导致的失败"
                        : "已关闭：使用标准 Camera2 API（含厂商扩展查询）"));
        }
        McLog.w("camera api ui sync: real=" + real + " outer=" + MirrorPrefs.outerUiValueFromReal(real)
                + " checked=" + compat + " enabled=" + !is_old);
    }

    /** 魔镜相机：设备不支持 Camera2 API 时，把「相机 API」列表项从原生「在线」类别里移除
     *  （沿用上游语义：只有一种 API 可选时不再显示这一项）。 */
    private void useOnlyOldApi(final ListPreference apiList) {
        final PreferenceGroup pg = (PreferenceGroup) findPreference("preference_category_online");
        if( pg != null ) {
            pg.removePreference(apiList);
            McLog.w("remove camera api list (no camera2 support)");
        }
        else {
            McLog.w("preference_category_online not found, keep camera api list");
        }
    }

    /** 魔镜相机：把「相机 API」的最终选择结果真正应用下去（两层 UI 都走这里）。
     *  行为与原「兼容性 Camera Api2」勾选开关完全一致：写 PreferenceKeys.CameraAPIPreferenceKey
     *  → 同步内存值 MirrorPrefs.cameraApi（CameraController2 用它判断是否跳过厂商扩展）
     *  → 只有值确实变化时才调用 MainActivity.restartOpenCameraDelayed()（延后重开 App 让新 API 生效）。
     *  注意：在 OnPreferenceChangeListener 里时 ListPreference 自身的值还没更新
     *  （框架先 callChangeListener()、返回 true 后才 setValue()），所以新值必须用 newValue 参数传进来。 */
    private static void mcApplyCameraApiChange(final Object newValue, final android.app.Activity activity) {
        if( newValue == null || activity == null ) {
            McLog.w("camera api change: null newValue/activity");
            return;
        }
        final String val = newValue.toString();
        final SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(activity);
        final String old = sp.getString(PreferenceKeys.CameraAPIPreferenceKey, PreferenceKeys.CameraAPIPreferenceDefault);
        sp.edit().putString(PreferenceKeys.CameraAPIPreferenceKey, val).apply();
        MirrorPrefs.cameraApi = val;
        McLog.w("UI camera_api=" + val + " (old=" + old + ")");
        if( !val.equals(old) ) {
            try {
                MainActivity.restartOpenCameraDelayed(activity);
            }
            catch(Throwable t) {
                McLog.w("camera api restart fail " + t);
            }
        }
    }

    private void readFromBundle(String [] values, String [] entries, String preference_key, String default_value, String preference_category_key) {
        readFromBundle(this, values, entries, preference_key, default_value, preference_category_key);
    }

    static void readFromBundle(PreferenceFragment preference_fragment, String [] values, String [] entries, String preference_key, String default_value, String preference_category_key) {
        if( MyDebug.LOG ) {
            Log.d(TAG, "readFromBundle");
        }
        if( values != null && values.length > 0 ) {
            if( MyDebug.LOG ) {
                Log.d(TAG, "values:");
                for(String value : values) {
                    Log.d(TAG, value);
                }
            }
            ListPreference lp = (ListPreference)preference_fragment.findPreference(preference_key);
            lp.setEntries(entries);
            lp.setEntryValues(values);
            SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(preference_fragment.getActivity());
            String value = sharedPreferences.getString(preference_key, default_value);
            if( MyDebug.LOG )
                Log.d(TAG, "    value: " + Arrays.toString(values));
            lp.setValue(value);
        }
        else {
            if( MyDebug.LOG )
                Log.d(TAG, "remove preference " + preference_key + " from category " + preference_category_key);
            Preference pref = preference_fragment.findPreference(preference_key);
            PreferenceGroup pg = (PreferenceGroup)preference_fragment.findPreference(preference_category_key);
            // 防御：key 对应的项或类别不存在时（例如子页作用域）不要解引用 null
            if( pg != null && pref != null )
                pg.removePreference(pref);
        }
    }

    static void setBackground(Fragment fragment) {
        // prevent fragment being transparent
        // note, setting color here only seems to affect the "main" preference fragment screen, and not sub-screens
        // note, on Galaxy Nexus Android 4.3 this sets to black rather than the dark grey that the background theme should be (and what the sub-screens use); works okay on Nexus 7 Android 5
        // we used to use a light theme for the PreferenceFragment, but mixing themes in same activity seems to cause problems (e.g., for EditTextPreference colors)
        try (TypedArray array = fragment.getActivity().getTheme().obtainStyledAttributes(new int[]{
                android.R.attr.colorBackground
        })) {
            int backgroundColor = array.getColor(0, Color.BLACK);
            /*if( MyDebug.LOG ) {
                int r = (backgroundColor >> 16) & 0xFF;
                int g = (backgroundColor >> 8) & 0xFF;
                int b = (backgroundColor >> 0) & 0xFF;
                Log.d(TAG, "backgroundColor: " + r + " , " + g + " , " + b);
            }*/
            fragment.getView().setBackgroundColor(backgroundColor);
        }
    }

    /* 魔镜相机：OpenCameraPro 下的 pro_screen_* 子页在 XML 里是普通 PreferenceScreen（没有 android:fragment），
     * 老的 android.preference 框架只会处理带 android:fragment 的项，不会自动进入这种子页，
     * 所以这里手动开一个新的 MyPreferenceFragment，并把它的根屏幕设为被点击的子页（等价于上游 PreferenceSubXXX 的做法）。 */
    /** 魔镜相机：标记本 fragment 即将被子页 replace 掉（由子页导航调用，见 MainActivity.onPreferenceStartFragment）。 */
    void mcSetReplacedForSubscreen() {
        this.mc_replaced_for_subscreen = true;
    }

    @Override
    public boolean onPreferenceTreeClick(PreferenceScreen preferenceScreen, Preference preference) {
        if (preference instanceof PreferenceScreen && preference.getFragment() == null
                && preference.getKey() != null && preference.getKey().startsWith("pro_screen_")) {
            try {
                MyPreferenceFragment fragment = new MyPreferenceFragment();
                Bundle args = getArguments() != null ? new Bundle(getArguments()) : new Bundle();
                args.putString("mc_screen_key", preference.getKey());
                fragment.setArguments(args);
                fragment.setTargetFragment(this, 0);
                // 魔镜相机：必须是 replace()，不能是 add()：add() 会保留本 fragment（连同它的 ListView）在
                // android.R.id.content 里，新子页只是叠在上面；本机上覆盖不完全，看上去「点了没反应 / 打不开」。
                // （上游 MainActivity.onPreferenceStartFragment 同样改成 replace，两处保持一致。）
                mcSetReplacedForSubscreen();
                getFragmentManager().beginTransaction()
                        .replace(android.R.id.content, fragment, "PREFERENCE_FRAGMENT_" + preference.getKey())
                        .addToBackStack(null).commitAllowingStateLoss();
                McLog.w("open pro subscreen " + preference.getKey());
                return true;
            } catch (Throwable t) {
                McLog.w("open pro subscreen fail " + t);
            }
        }
        return super.onPreferenceTreeClick(preferenceScreen, preference);
    }

    @Override
    public void onResume() {
        super.onResume();

        // 魔镜相机：本 fragment 从子页返回、被重新加回时，清掉「因导航被移除」标记，恢复正常退出设置的行为
        this.mc_replaced_for_subscreen = false;

        setBackground(this);

        SharedPreferences sharedPreferences = PreferenceManager.getDefaultSharedPreferences(this.getActivity());
        sharedPreferences.registerOnSharedPreferenceChangeListener(this);
    }

    @Override
    public void onPause() {
        super.onPause();
    }

    @Override
    public void onDestroy() {
        if( MyDebug.LOG )
            Log.d(TAG, "onDestroy");
        super.onDestroy();

        if( preferenceFragmentOnBackPressedCallback != null ) {
            this.preferenceFragmentOnBackPressedCallback.setEnabled(false);
            this.preferenceFragmentOnBackPressedCallback.remove();
            this.preferenceFragmentOnBackPressedCallback = null;
        }

        if( MyDebug.LOG )
            Log.d(TAG, "isRemoving?: " + isRemoving());

        if( isRemoving() ) {
            // if isRemoving()==true, then it means the fragment is being removed and we are returning to the activity
            // if isRemoving()==false, then it may be that the activity is being destroyed
            // 魔镜相机：子页导航改用 replace() 后，打开子页会真的把本 fragment 移除（不再是叠加），
            // 这种移除不代表「用户离开设置」——否则会立刻 setWindowFlagsForCamera()/showPreview(true)，
            // 把刚打开的子页搅乱。两种情况要排除：
            //  a) 本 fragment 自己就是子页（带 mc_screen_key）：它的移除永远不代表设置关闭；
            //  b) 本 fragment 是父设置页、且刚刚被子页导航 replace 掉（mcSetReplacedForSubscreen() 打标）。
            final Bundle mc_destroy_args = getArguments();
            final boolean mc_is_subscreen = mc_destroy_args != null && mc_destroy_args.getString("mc_screen_key") != null;
            if( mc_is_subscreen || mc_replaced_for_subscreen ) {
                if( MyDebug.LOG )
                    Log.d(TAG, "isRemoving, but subscreen navigation - don't settingsClosing()");
            }
            else {
                ((MainActivity)getActivity()).settingsClosing();
            }
        }

        dismissDialogs(getFragmentManager(), dialogs);
    }

    static void dismissDialogs(FragmentManager fragment_manager, HashSet<AlertDialog> dialogs) {
        // dismiss open dialogs - see comment for dialogs for why we do this
        for(AlertDialog dialog : dialogs) {
            if( MyDebug.LOG )
                Log.d(TAG, "dismiss dialog: " + dialog);
            dialog.dismiss();
        }
        // similarly dimiss any dialog fragments still opened
        Fragment folder_fragment = fragment_manager.findFragmentByTag("FOLDER_FRAGMENT");
        if( folder_fragment != null ) {
            DialogFragment dialogFragment = (DialogFragment)folder_fragment;
            if( MyDebug.LOG )
                Log.d(TAG, "dismiss dialogFragment: " + dialogFragment);
            dialogFragment.dismissAllowingStateLoss();
        }
    }

    /* So that manual changes to the checkbox/switch preferences, while the preferences are showing, show up;
     * in particular, needed for preference_using_saf, when the user cancels the SAF dialog (see
     * MainActivity.onActivityResult).
     * Also programmatically sets summary (see setSummary).
     */
    public void onSharedPreferenceChanged(SharedPreferences prefs, String key) {
        if( MyDebug.LOG )
            Log.d(TAG, "onSharedPreferenceChanged: " + key);

        if( key == null ) {
            // On Android 11+, when targetting Android 11+, this method is called with key==null
            // if preferences are cleared. Unclear if this happens here in practice, but return
            // just in case.
            return;
        }

        Preference pref = findPreference(key);
        handleOnSharedPreferenceChanged(prefs, key, pref);
    }

    static void handleOnSharedPreferenceChanged(SharedPreferences prefs, String key, Preference pref) {
        if( MyDebug.LOG )
            Log.d(TAG, "handleOnSharedPreferenceChanged: " + key);

        if( pref == null ) {
            // this can happen if the shared preference that changed is for a sub-screen i.e. a different fragment
            if( MyDebug.LOG )
                Log.d(TAG, "handleOnSharedPreferenceChanged: preference doesn't belong to this fragment");
            return;
        }

        if( pref instanceof TwoStatePreference ) {
            TwoStatePreference twoStatePref = (TwoStatePreference)pref;
            twoStatePref.setChecked(prefs.getBoolean(key, true));
        }
        else if( pref instanceof  ListPreference ) {
            ListPreference listPref = (ListPreference)pref;
            listPref.setValue(prefs.getString(key, ""));
        }
        setSummary(pref);
    }

    /** Programmatically sets summaries as required.
     *  Remember to call setSummary() from the constructor for any keys we set, to initialise the
     *  summary.
     */
    static void setSummary(Preference pref) {
        if( pref instanceof EditTextPreference ) {
            /* We have a runtime check for using EditTextPreference - we don't want these due to importance of
             * supporting the Google Play emoji policy (see comment in MyEditTextPreference.java) - and this
             * helps guard against the risk of accidentally adding more EditTextPreferences in future.
             * Once we've switched to using Android X Preference library, and hence safe to use EditTextPreference
             * again, this code can be removed.
             */
            throw new RuntimeException("detected an EditTextPreference: " + pref.getKey() + " pref: " + pref);
        }

        if( pref.getKey().equals("preference_save_location") ) {
            // can't use %s (as only supported for ListPreference), so handle this directly
            MainActivity main_activity = (MainActivity)pref.getContext();
            String folder_name;
            if( main_activity.getStorageUtils().isUsingSAF() ) {
                folder_name = main_activity.getStorageUtils().getSaveLocationSAF();
            }
            else {
                folder_name = main_activity.getStorageUtils().getSaveLocation();
            }
            folder_name = main_activity.getSaveLocationHandler().getHumanReadableSaveFolder(folder_name);
            String summary = main_activity.getResources().getString(R.string.preference_save_location_summary);
            if( !folder_name.isEmpty() ) {
                summary += "\n" + folder_name;
            }
            pref.setSummary(summary);
        }
        else if( pref instanceof EditTextPreference || pref instanceof MyEditTextPreference ) {
            // %s only supported for ListPreference
            // we also display the usual summary if no preference value is set
            if( pref.getKey().equals("preference_exif_artist") ||
                    pref.getKey().equals("preference_exif_copyright") ||
                    pref.getKey().equals("preference_save_photo_prefix") ||
                    pref.getKey().equals("preference_save_video_prefix") ||
                    pref.getKey().equals("preference_textstamp")
            ) {
                String default_value = "";
                if( pref.getKey().equals("preference_save_photo_prefix") )
                    default_value = "IMG_";
                else if( pref.getKey().equals("preference_save_video_prefix") )
                    default_value = "VID_";

                String current_value;
                if( pref instanceof EditTextPreference ) {
                    EditTextPreference editTextPref = (EditTextPreference)pref;
                    current_value = editTextPref.getText();
                }
                else {
                    MyEditTextPreference editTextPref = (MyEditTextPreference)pref;
                    current_value = editTextPref.getText();
                }

                if( current_value.equals(default_value) ) {
                    switch (pref.getKey()) {
                        case "preference_exif_artist":
                            pref.setSummary(R.string.preference_exif_artist_summary);
                            break;
                        case "preference_exif_copyright":
                            pref.setSummary(R.string.preference_exif_copyright_summary);
                            break;
                        case "preference_save_photo_prefix":
                            pref.setSummary(R.string.preference_save_photo_prefix_summary);
                            break;
                        case "preference_save_video_prefix":
                            pref.setSummary(R.string.preference_save_video_prefix_summary);
                            break;
                        case "preference_textstamp":
                            pref.setSummary(R.string.preference_textstamp_summary);
                            break;
                    }
                }
                else {
                    // non-default value, so display the current value
                    pref.setSummary(current_value);
                }
            }
        }
    }
    /** 外部帧输入通道开关：新 key 优先，未设置时回落到旧的 preference_uw_mirror（迁移读） */
    private static boolean isExtFrameOn(SharedPreferences sp) {
        return sp.getBoolean(MirrorPrefs.KEY_EXT_FRAME, sp.getBoolean(MirrorPrefs.KEY_UW_MIRROR, false));
    }

    /** 开启外部帧输入后检查一次连接；自动重开 Activity 不会取消这个应用级主线程任务。 */
    private void mcScheduleExtFrameConnectionHint(final boolean enabled) {
        final int generation = ++mc_ext_frame_hint_generation;
        if( !enabled )
            return;
        final Activity activity = getActivity();
        if( activity == null )
            return;
        final android.content.Context appContext = activity.getApplicationContext();
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                // 关闭后又开启时，只允许最新一轮的任务执行；每轮最多弹一次 Toast。
                if( generation != mc_ext_frame_hint_generation || !MirrorPrefs.isExtFrameMode(appContext) )
                    return;
                boolean connected = false;
                try {
                    MainActivity mainActivity = MainActivity.mcGetActivity();
                    connected = mainActivity != null && ExtFrameSource.get(mainActivity).isConnected();
                } catch (Throwable t) {
                    McLog.w("extframe connection check fail " + t);
                }
                if( !connected ) {
                    android.widget.Toast.makeText(appContext,
                            "外部帧未连接：还没有收到任何帧，请确认推帧程序/模块已启动",
                            android.widget.Toast.LENGTH_LONG).show();
                }
            }
        }, 5000);
    }

    /** 通用外部帧输入协议与使用说明；不依赖任何特定推帧模块。 */
    private void showExtFrameHelp() {
        final String message =
                "这是什么\n"
                + "• 一个通用的外部帧输入通道：本机相机停用，取景画面由外部写入。任何自己编写/构建的模块或其它程序都可以使用。\n\n"
                + "协议\n"
                + "• 通过 TCP 127.0.0.1:45871 连续推流。\n"
                + "• 每帧 = 4 字节大端长度（JPEG 字节数）+ JPEG 字节；随后紧接下一帧。\n\n"
                + "模式状态怎么知道\n"
                + "• 本模式会写 App 私有目录 files/extframe，以及兼容旧名的 files/uwmode；内容为 1（开启）或 0（关闭）。外部可据此判断是否该推帧。\n\n"
                + "怎么用\n"
                + "1. 打开开关，App 会自动重开并写状态文件。\n"
                + "2. 让你的外部程序/模块开始推帧；App 收到第一帧就会显示画面。\n"
                + "3. 关闭开关即恢复本机相机。\n\n"
                + "本模式下拍照\n"
                + "• 快门按钮仍在；点击后由外部/系统相机完成拍摄（约 1–2 秒）。\n"
                + "• 成片会按「成片镜像/翻转/旋转」处理后，另存为 原文件名_MCP.jpg。\n\n"
                + "一直黑屏 / 提示未连接\n"
                + "• 说明还没有外部源在推帧。请检查你的推帧程序/模块是否正在运行，以及协议与端口是否正确。\n"
                + "• 可先关闭开关，回到本机相机。";
        final AlertDialog dialog = new AlertDialog.Builder(getActivity())
                .setTitle("外部帧输入 · 用法说明")
                .setMessage(message)
                .setPositiveButton("知道了", null)
                .create();
        dialog.setOnDismissListener(d -> dialogs.remove(dialog));
        dialog.show();
        dialogs.add(dialog);
    }

    private void addCheck(PreferenceScreen screen, SharedPreferences sp, String key, String title) {
        CheckBoxPreference cb = new CheckBoxPreference(getActivity());
        cb.setKey(key);
        cb.setTitle(title);
        cb.setChecked(sp.getBoolean(key, false));
        screen.addPreference(cb);
    }


    private void showCameraCaps() {
        StringBuilder sb = new StringBuilder();
        try {
            android.hardware.camera2.CameraManager cm = (android.hardware.camera2.CameraManager)
                    getActivity().getSystemService(android.content.Context.CAMERA_SERVICE);
            for (String id : cm.getCameraIdList()) {
                android.hardware.camera2.CameraCharacteristics ch = cm.getCameraCharacteristics(id);
                Integer facing = ch.get(android.hardware.camera2.CameraCharacteristics.LENS_FACING);
                sb.append("ID ").append(id).append("  ")
                  .append(facing != null && facing == 1 ? "后摄" : "前摄/其他").append("\n");
                android.util.Range<Float> zr = ch.get(android.hardware.camera2.CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
                if (zr != null) sb.append("  变焦 ").append(zr.getLower()).append("-").append(zr.getUpper()).append("\n");
                android.hardware.camera2.params.StreamConfigurationMap map =
                        ch.get(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (map != null) {
                    android.util.Size[] pv = map.getOutputSizes(android.graphics.SurfaceTexture.class);
                    if (pv != null && pv.length > 0) sb.append("  预览最大 ").append(pv[0].getWidth()).append("x").append(pv[0].getHeight()).append("\n");
                    android.util.Size[] jpg = map.getOutputSizes(android.graphics.ImageFormat.JPEG);
                    if (jpg != null && jpg.length > 0) sb.append("  拍照最大 ").append(jpg[0].getWidth()).append("x").append(jpg[0].getHeight()).append("\n");
                    try {
                        android.util.Size[] raw = map.getOutputSizes(android.graphics.ImageFormat.RAW_SENSOR);
                        sb.append("  RAW: ").append(raw != null && raw.length > 0 ? "支持" : "不支持").append("\n");
                    } catch (Exception e) { sb.append("  RAW: 不支持\n"); }
                }
                sb.append("\n");
            }
        } catch (Exception e) {
            sb.append("读取失败: ").append(e);
        }
        new android.app.AlertDialog.Builder(getActivity())
                .setTitle("摄像头能力表")
                .setMessage(sb.toString())
                .setPositiveButton("确定", null)
                .show();
    }
}
