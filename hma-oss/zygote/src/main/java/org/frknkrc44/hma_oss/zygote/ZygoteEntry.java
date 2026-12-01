package org.frknkrc44.hma_oss.zygote;

import static org.frknkrc44.hma_oss.zygote.util.Logcat.logDLegacy;
import static org.frknkrc44.hma_oss.zygote.util.Logcat.logELegacy;
import static org.frknkrc44.hma_oss.zygote.util.Logcat.logILegacy;

import com.v7878.r8.annotations.DoNotObfuscate;
import com.v7878.r8.annotations.DoNotObfuscateType;
import com.v7878.r8.annotations.DoNotShrink;
import com.v7878.r8.annotations.DoNotShrinkType;
import com.v7878.zygisk.ZygoteLoader;

import org.frknkrc44.hma_oss.common.BuildConfig;
import org.frknkrc44.hma_oss.zygote.service.SystemServerHook;

@SuppressWarnings("all")
@DoNotObfuscateType
@DoNotShrinkType
public class ZygoteEntry {
    public static final String TAG = "ZygoteEntry";

    @DoNotObfuscate
    @DoNotShrink
    public static void premain() throws Throwable {

    }

    @DoNotObfuscate
    @DoNotShrink
    public static void main() throws Throwable {
        // DEBUG level: the module now loads in every process, so an INFO line per app is noise.
        logDLegacy(TAG, String.format("Injected into %s - %s", ZygoteLoader.getPackageName(), BuildConfig.APP_VERSION_NAME));

        // ABK STRONGBOX_APPSIDE_ABK: the module now loads in every process, so the branch has to be
        // exact.  uid 1000 alone is not enough: other system-uid processes (the "android" process,
        // vendor helpers) used to enter SystemServerHook, failed to cast the "package" binder to
        // IPackageManager and died, which is what pushed LSPosed into safe mode.  Read the process
        // name from /proc/self/cmdline - at premain ActivityThread does not exist yet, so asking it
        // returned null and silently skipped the hook.
        int uid = android.os.Process.myUid();

        if (uid == 1000 && "system_server".equals(readProcessName())) {
            try {
                SystemServerHook.init();
                logILegacy(TAG, "Done");
            } catch (Throwable th) {
                logELegacy(TAG, "An exception occurred while SystemServerHook init", th);
            }
            return;
        }

        if (uid >= 10000) {
            try {
                AppSideHook.INSTANCE.init();
            } catch (Throwable th) {
                logELegacy(TAG, "An exception occurred while AppSideHook init", th);
            }
        }
    }

    /** Reads /proc/self/cmdline; safe from premain, unlike ActivityThread. */
    private static String readProcessName() {
        try (java.io.FileInputStream in = new java.io.FileInputStream("/proc/self/cmdline")) {
            byte[] buffer = new byte[256];
            int read = in.read(buffer);
            if (read <= 0) return null;
            int end = 0;
            while (end < read && buffer[end] != 0) end++;
            return new String(buffer, 0, end, "UTF-8");
        } catch (Throwable ignored) {
            return null;
        }
    }
}
