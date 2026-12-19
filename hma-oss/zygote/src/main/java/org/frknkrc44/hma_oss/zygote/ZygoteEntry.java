package org.frknkrc44.hma_oss.zygote;

import static org.frknkrc44.hma_oss.zygote.util.Logcat.logELegacy;
import static org.frknkrc44.hma_oss.zygote.util.Logcat.logILegacy;

import com.v7878.r8.annotations.DoNotObfuscate;
import com.v7878.r8.annotations.DoNotObfuscateType;
import com.v7878.r8.annotations.DoNotShrink;
import com.v7878.r8.annotations.DoNotShrinkType;
import com.v7878.zygisk.ZygoteLoader;

import org.frknkrc44.hma_oss.common.BuildConfig;
import org.frknkrc44.hma_oss.zygote.hook.RkpProvisioningInfoHook;
import org.frknkrc44.hma_oss.zygote.service.SystemServerHook;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

@SuppressWarnings("all")
@DoNotObfuscateType
@DoNotShrinkType
public class ZygoteEntry {
    public static final String TAG = "ZygoteEntry";

    /**
     * ABK RKP_VB_STATE_ABK: the Zygisk module is now injected into every app process
     * (ZygoteLoader ".all") so the system Conscrypt API hook also applies to apps other
     * than the detectors.  HMA's own app-side hooks stay limited to the packages that
     * previously formed the explicit injection scope; this is that same list.
     */
    private static final Set<String> APP_SIDE_PACKAGES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "com.eltavine.duckdetector",
                    "com.chunqiunativecheck",
                    "com.maple.detect"
            ))
    );

    @DoNotObfuscate
    @DoNotShrink
    public static void premain() throws Throwable {

    }

    @DoNotObfuscate
    @DoNotShrink
    public static void main() throws Throwable {
        int uid = android.os.Process.myUid();
        String packageName = ZygoteLoader.getPackageName();
        boolean appSidePackage = packageName != null && APP_SIDE_PACKAGES.contains(packageName);

        // With ".all" the module is loaded into every app process.  Avoid one log line per app:
        // only system_server and the packages that get HMA's existing app-side hooks keep it.
        if (uid == 1000 || appSidePackage) {
            logILegacy(TAG, String.format("Injected into %s - %s", packageName, BuildConfig.APP_VERSION_NAME));
        }

        // ABK STRONGBOX_APPSIDE_ABK: the injection scope is system_server plus all app
        // processes (for the RKP vb_state API hook); uid 1000 is system_server by construction.
        // Do NOT probe ActivityThread.currentProcessName(): the entry runs from premain, before
        // ActivityThread exists, and the null it returns silently skipped SystemServerHook
        // (HMA then showed the module as inactive).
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
            if (appSidePackage) {
                try {
                    AppSideHook.INSTANCE.init();
                } catch (Throwable th) {
                    logELegacy(TAG, "An exception occurred while AppSideHook init", th);
                }
            }

            try {
                RkpProvisioningInfoHook.INSTANCE.install();
            } catch (Throwable th) {
                logELegacy(TAG, "An exception occurred while RkpProvisioningInfoHook init", th);
            }
        }
    }
}
