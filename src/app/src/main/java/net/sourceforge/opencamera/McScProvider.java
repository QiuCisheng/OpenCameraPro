package net.sourceforge.opencamera;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

/** 魔镜相机：把取景 SurfaceControl 通过 Binder(Bundle) 交给相机进程。
 *  安全闸门：manifest 里本 Provider 是 exported=true，运行时无法真正禁用，
 *  所以每个对外方法都检查「（实验性）Provider 高级调试」开关（MirrorPrefs.KEY_ADV_PROVIDER，默认关闭），
 *  关闭时一律拒绝并写 McLog。 */
public class McScProvider extends ContentProvider {
    public static volatile android.view.SurfaceControl sc;
    public static volatile int w, h;

    /** 闸门：直接读 SharedPreferences（不依赖 MainActivity 是否已启动），
     *  静态字段仅作兜底，保证 App 进程被 Provider 冷启动时也能正确判断。 */
    private boolean advAllowed(String method) {
        boolean on;
        try {
            android.content.Context c = getContext();
            if (c != null) {
                on = android.preference.PreferenceManager.getDefaultSharedPreferences(c)
                        .getBoolean(MirrorPrefs.KEY_ADV_PROVIDER, false);
            } else {
                on = MirrorPrefs.advProviderDebug;
            }
        } catch (Throwable t) {
            on = MirrorPrefs.advProviderDebug;
        }
        if (!on) {
            McLog.w("SC provider denied: " + method);
        }
        return on;
    }

    @Override public boolean onCreate() { return true; }

    @Override
    public Cursor query(Uri u, String[] p, String s, String[] a, String o) {
        if (!advAllowed("query")) return null;
        return null;
    }

    @Override
    public String getType(Uri u) {
        if (!advAllowed("getType")) return null;
        return null;
    }

    @Override
    public Uri insert(Uri u, ContentValues v) {
        if (!advAllowed("insert")) return null;
        return null;
    }

    @Override
    public int delete(Uri u, String s, String[] a) {
        if (!advAllowed("delete")) return 0;
        return 0;
    }

    @Override
    public int update(Uri u, ContentValues v, String s, String[] a) {
        if (!advAllowed("update")) return 0;
        return 0;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Bundle b = new Bundle();
        if (!advAllowed("call:" + method)) {
            // 关闭时返回空 Bundle，并标明是被闸门拒绝的，避免调用方 NPE
            b.putBoolean("disabled", true);
            return b;
        }
        if ("get".equals(method)) {
            b.putParcelable("sc", sc);
            b.putInt("w", w);
            b.putInt("h", h);
        }
        return b;
    }
}
