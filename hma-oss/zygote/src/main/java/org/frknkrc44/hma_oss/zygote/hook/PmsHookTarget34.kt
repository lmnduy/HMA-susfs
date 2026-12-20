package org.frknkrc44.hma_oss.zygote.hook

import android.os.Binder
import android.os.Build
import androidx.annotation.RequiresApi
import org.frknkrc44.hma_oss.zygote.util.Logcat.logI
import org.frknkrc44.hma_oss.zygote.util.ServiceUtils.getCallingApps
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.getArgument
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.getArgumentType
import org.frknkrc44.hma_oss.zygote.util.ZygoteConstants.PACKAGE_MANAGER_SERVICE_CLASS

@RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
class PmsHookTarget34 : PmsHookTarget33() {
    override val TAG = "PmsHookTarget34"

    private companion object {
        // ABK UID_PERMISSION_HOOK_ABK: IPackageManagerBase is the binder-facing implementation on
        // Android 14+; PackageManagerService itself no longer overrides checkUidPermission there.
        val UID_PERMISSION_CLASSES = listOf(
            "com.android.server.pm.IPackageManagerBase",
            PACKAGE_MANAGER_SERVICE_CLASS,
        )
    }

    @Suppress("UNCHECKED_CAST")
    override fun load() {
        super.load()

        // ABK UID_PERMISSION_HOOK_ABK: getPackagesForUid(uid) is already filtered for a hidden
        // package, but the per-uid permission answers are not, so a fresh package query and a
        // permission query disagree about the same uid.  Downgrade the permission answer for the
        // same caller the package answer is hidden from; the uid -> packages -> shouldHide() chain
        // is cached per (callerUid, targetUid) in HMAServiceDataHolder.
        //
        // Android 14+ moved the binder-facing implementation out of PackageManagerService (which
        // now extends Object) into IPackageManagerBase, so hook that class as well; the PMS entry
        // keeps older layouts working and simply logs "Invalid hook removed" when absent.
        hooker.apply {
            // Binder transaction code 189: hide the launch-intent sender for a hidden package.
            // The public PackageManager.getLaunchIntentSenderForPackage() goes through
            // PackageManagerService$IPackageManagerImpl; the package-list hooks do not cover it.
            // Otherwise a hidden package has no PackageInfo but still yields an IntentSender,
            // which is exactly the cross-API contradiction used by the detector.
            hookBefore(
                "com.android.server.pm.PackageManagerService\$IPackageManagerImpl",
                "getLaunchIntentSenderForPackage",
            ) { methodName, frame, returnValue ->
                logI(TAG) {
                    "@getLaunchIntentSenderForPackage entered: uid=${Binder.getCallingUid()} " +
                        "target=${frame.getArgument(1)}"
                }
                applyPackageHiding(
                    methodName,
                    returnValue,
                    { Binder.getCallingUid() },
                    { frame.getArgument(1) as? String },
                    ::getCallingApps,
                    null,
                )
            }

            for (clazz in UID_PERMISSION_CLASSES) {
                hookAfter(
                    clazz,
                    "checkUidPermission",
                    2,
                ) { methodName, frame, returnValue ->
                    if (frame.getArgumentType(1) != String::class.java) return@hookAfter
                    if (frame.getArgumentType(2) != Int::class.java) return@hookAfter
                    applyUidPermissionHiding(methodName, returnValue) {
                        frame.getArgument(2) as? Int
                    }
                }
            }

            // ABK STRONGBOX_APPSIDE_ABK: hide the StrongBox feature from the same targets.
            hookAfter(
                "com.android.server.pm.IPackageManagerBase",
                "hasSystemFeature",
                2,
            ) { methodName, frame, returnValue ->
                if (frame.getArgumentType(1) != String::class.java) return@hookAfter
                applyStrongBoxFeatureHiding(methodName, returnValue) {
                    frame.getArgument(1) as? String
                }
            }
        }

        hooker.apply {
            // AOSP exploit - https://github.com/aosp-mirror/platform_frameworks_base/commit/5bc482bd99ea18fe0b4064d486b29d5ae2d65139
            // Only 14 QPR2+ has this method
            // UPDATE: Samsung adds getArchivedPackage instead of getArchivedPackageInternal
            val altNames = findAltMethod(
                listOf(PACKAGE_MANAGER_SERVICE_CLASS),
                listOf("getArchivedPackageInternal", "getArchivedPackage"),
            ) ?: return@apply

            hookAfter(
                altNames.declaringClass.name,
                altNames.name,
            ) { methodName, frame, returnValue ->
                applyPackageHiding(
                    methodName,
                    returnValue,
                    { Binder.getCallingUid() },
                    { frame.getArgument(1) as? String },
                    ::getCallingApps,
                    null,
                )
            }
        }
    }
}
