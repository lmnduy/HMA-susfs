package org.frknkrc44.hma_oss.zygote;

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
        logILegacy(TAG, String.format("Injected into %s - %s", ZygoteLoader.getPackageName(), BuildConfig.APP_VERSION_NAME));

        // ABK STRONGBOX_APPSIDE_ABK: system_server keeps the full hook set; the detector packages
        // get exactly one app-side hook (ServiceManager.listServices), because that call is
        // process-local and can never be filtered from system_server.
        //
        // Everything else is left untouched on purpose.  While this was ALL_PACKAGES, uid 1000
        // processes other than system_server (com.android.phone, bluetooth, ...) also reached
        // SystemServerHook.init(), failed to cast the "package" binder to IPackageManager and died
        // with a FATAL EXCEPTION, which is what pushed LSPosed into safe mode.
        int uid = android.os.Process.myUid();
        String processName = null;
        try {
            processName = android.app.ActivityThread.currentProcessName();
        } catch (Throwable ignored) {
        }

        if (uid == 1000 && "system_server".equals(processName)) {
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
