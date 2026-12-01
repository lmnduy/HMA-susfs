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

        // ABK STRONGBOX_APPSIDE_ABK: the module is injected into system_server and the detector
        // packages only, so uid 1000 identifies system_server here.  Do NOT try to read the process
        // name: at premain the child still carries the parent's argv, so /proc/self/cmdline says
        // "zygote64" and the check silently skipped SystemServerHook (the manager then showed
        // "module inactive").
        int uid = android.os.Process.myUid();

        if (uid == 1000) {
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
}
