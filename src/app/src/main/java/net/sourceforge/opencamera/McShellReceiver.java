package net.sourceforge.opencamera;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;

/**
 * 魔镜相机：shell 调试通道
 * 用法（adb / root shell）：
 *   am broadcast -n com.minis.opencam/.McShellReceiver --es k preview --es v 1280x960
 * 支持的 k：
 *   camera(0/1) preview(auto/640x480/1280x960/1920x1080) hud(0/1) log(0/1) sat(0/1)
 *   rotate(整数) mirror(0/1) flip(0/1) omirror(0/1) oflip(0/1)
 *   uwmirror(0/1) = 外部帧输入通道（通用：本机相机停用，预览由外部推入）
 *   reopen(重开相机) shoot(拍照) status(导出状态到文件)
 */
public class McShellReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String k = intent.getStringExtra("k");
        String v = intent.getStringExtra("v");
        if (k == null) { McLog.w("SHELL empty cmd"); return; }
        // 开关关闭时拒绝执行（"shell" 命令本身例外，用来远程重新打开）
        if (!MirrorPrefs.shellEnabled && !"shell".equals(k)) {
            android.util.Log.w("McShell", "shell channel disabled, ignore k=" + k);
            return;
        }
        SharedPreferences sp = PreferenceManager.getDefaultSharedPreferences(context);
        SharedPreferences.Editor ed = sp.edit();
        boolean refresh = true;
        try {
            switch (k) {
                case "camera": ed.putString(MirrorPrefs.KEY_STARTUP_CAMERA, v); break;
                case "preview": ed.putString(MirrorPrefs.KEY_FORCE_PREVIEW, v); break;
                case "hud": ed.putBoolean(MirrorPrefs.KEY_HUD, "1".equals(v) || "on".equals(v)); break;
                case "log": ed.putBoolean(MirrorPrefs.KEY_MCLOG, "1".equals(v) || "on".equals(v)); break;
                case "sat": ed.putBoolean(MirrorPrefs.KEY_SAT, "1".equals(v) || "on".equals(v)); break;
                case "shell": ed.putBoolean(MirrorPrefs.KEY_SHELL, "1".equals(v) || "on".equals(v)); break;
                case "rotate": ed.putString(MirrorPrefs.KEY_OUTPUT_ROTATION_ADJUST, v); break;
                case "mirror": ed.putBoolean(MirrorPrefs.KEY_PREVIEW_MIRROR, "1".equals(v)); break;
                case "flip": ed.putBoolean(MirrorPrefs.KEY_PREVIEW_FLIP, "1".equals(v)); break;
                case "omirror": ed.putBoolean(MirrorPrefs.KEY_OUTPUT_MIRROR, "1".equals(v)); break;
                case "oflip": ed.putBoolean(MirrorPrefs.KEY_OUTPUT_FLIP, "1".equals(v)); break;
                case "zoom":
                    refresh = false;
                    MainActivity.mcShellZoom(Float.parseFloat(v));
                    break;
                case "uwmirror": {
                    // 命令名保持 uwmirror（向后兼容），实际写新的通用键 preference_ext_frame_input
                    final boolean on = "1".equals(v) || "on".equals(v);
                    ed.putBoolean(MirrorPrefs.KEY_EXT_FRAME, on);
                    ed.remove(MirrorPrefs.KEY_UW_MIRROR); // 迁移：旧键 preference_uw_mirror 不再使用
                    ed.commit();
                    MainActivity.mcWriteUwMode(context, on);
                    break;
                }
                case "cams":
                    refresh = false;
                    MainActivity.mcShellCams();
                    break;
                case "reopen":
                    refresh = false;
                    MainActivity.mcShellReopen();
                    break;
                case "shoot":
                    refresh = false;
                    MainActivity.mcShellCapture();
                    break;
                case "status":
                    refresh = false;
                    MainActivity.mcShellStatus();
                    break;
                default:
                    McLog.w("SHELL unknown k=" + k);
                    refresh = false;
            }
            if (refresh) ed.apply();
            MirrorPrefs.load(sp);
            McLog.w("SHELL k=" + k + " v=" + v + " ok");
        } catch (Exception e) {
            McLog.w("SHELL failed k=" + k + " : " + e);
        }
    }
}
