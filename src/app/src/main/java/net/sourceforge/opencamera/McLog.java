package net.sourceforge.opencamera;

import android.os.Environment;
import java.io.File;
import java.io.FileWriter;

/** 魔镜相机：把关键事件写到 /sdcard/OpenCamera/mc.log，便于排查黑屏。 */
public class McLog {
    private static final String TAG = "McLog";
    private static android.content.Context ctx;
    public static void init(android.content.Context c) { ctx = c.getApplicationContext(); }
    public static void w(String s) {
        if (!MirrorPrefs.mcLogEnabled) return;
        try {
            File dir = ctx != null ? ctx.getExternalFilesDir(null) : new File(Environment.getExternalStorageDirectory(), "OpenCamera");
            if (dir == null) return;
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, "mc.log");
            FileWriter fw = new FileWriter(f, true);
            fw.write(System.currentTimeMillis() + "  " + s + "\n");
            fw.close();
        } catch (Exception e) {
            android.util.Log.e(TAG, "write failed", e);
        }
    }
}
