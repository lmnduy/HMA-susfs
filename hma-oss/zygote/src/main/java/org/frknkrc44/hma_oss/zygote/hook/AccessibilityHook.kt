package org.frknkrc44.hma_oss.zygote.hook

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.pm.ParceledListSlice
import android.os.Build
import android.os.IBinder
import android.os.IInterface
import icu.nullptr.hidemyapplist.common.Utils.getCallingUser
import icu.nullptr.hidemyapplist.common.Utils.getPackageName
import icu.nullptr.hidemyapplist.common.settings_presets.AccessibilityPreset
import org.frknkrc44.hma_oss.zygote.util.Logcat.logD
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.dumpArgs
import org.frknkrc44.hma_oss.zygote.util.ServiceUtils
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.returnType
import org.frknkrc44.hma_oss.zygote.util.ZygoteConstants.ACCESSIBILITY_SERVICE_CLASS

class AccessibilityHook : IFrameworkHook {
    override val TAG = "AccessibilityHook"

    private val globalUserIds = arrayOf(-2, -3)
    private val allowedUserIds get() = arrayOf(getCallingUser()) + globalUserIds

    private val userClients = mutableMapOf<Int, MutableSet<IBinder>>()
    private val globalClients = mutableSetOf<IBinder>()

    override fun load() {
        hooker.apply {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                hookAfter(
                    ACCESSIBILITY_SERVICE_CLASS,
                    "getInstalledAccessibilityServiceList",
                ) { methodName, _, hookData ->
                    val callingApps = ServiceUtils.getCallingApps(pms)
                    if (callingApps.isEmpty()) return@hookAfter

                    @Suppress("UNCHECKED_CAST")
                    val returnedList = hookData.result as? List<AccessibilityServiceInfo> ?: return@hookAfter

                    val caller = callingApps.firstOrNull { callerIsSpoofed(it) } ?: return@hookAfter

                    val newList = returnedList.filterNot { accInfo ->
                        service.shouldHide(caller, accInfo.resolveInfo.getPackageName(), getCallingUser())
                    }

                    val count = returnedList.size - newList.size
                    if (count > 0) {
                        logD(TAG) { "@$methodName returning filtered list for ${callingApps.contentToString()}" }
                        hookData.result = newList
                    }
                }
            } else {
                // Android 12+ returns ParceledListSlice here, and AOSP does not filter the
                // installed-service list for the calling app.  Leaving it untouched makes
                // "no accessibility services" disagree with the hidden Settings values and
                // lets detectors recover the hidden service packages.  Return a fresh empty
                // slice, not an exception or the original slice: a missing/empty result is
                // the normal state for an app that has no accessibility services.
                hookAfter(
                    ACCESSIBILITY_SERVICE_CLASS,
                    "getInstalledAccessibilityServiceList",
                ) { methodName, frame, hookData ->
                    val callingApps = ServiceUtils.getCallingApps(pms)
                    if (callingApps.isEmpty()) return@hookAfter

                    val caller = callingApps.firstOrNull { callerIsSpoofed(it) } ?: return@hookAfter

                    val returnedList = java.util.ArrayList<AccessibilityServiceInfo>()
                    hookData.result = if ("Parcel" in frame.returnType.simpleName) {
                        ParceledListSlice(returnedList)
                    } else {
                        returnedList
                    }
                    logD(TAG) {
                        "@$methodName returning empty installed list for ${callingApps.contentToString()} ($caller)"
                    }
                }
            }

            hookAfter(
                ACCESSIBILITY_SERVICE_CLASS,
                "getEnabledAccessibilityServiceList",
            ) { methodName, frame, hookData ->
                val callingApps = ServiceUtils.getCallingApps(pms)
                if (callingApps.isEmpty()) return@hookAfter

                val caller = callingApps.firstOrNull { callerIsSpoofed(it) }
                if (caller != null) {
                    logD(TAG) { "@$methodName returning empty list for ${callingApps.contentToString()}" }

                    val returnedList = java.util.ArrayList<AccessibilityServiceInfo>()
                    hookData.result = if ("Parcel" in frame.returnType.simpleName) {
                        ParceledListSlice(returnedList)
                    } else {
                        returnedList
                    }
                }
            }

            @Suppress("FoldInitializerAndIfToElvis")
            hookBefore(
                ACCESSIBILITY_SERVICE_CLASS,
                "addClient",
            ) { _, frame, hookData ->
                val args = frame.dumpArgs()
                val callback = args[1]
                if (callback == null) return@hookBefore

                val userId = args[2] as Int
                if (userId !in allowedUserIds) return@hookBefore

                val caller = ServiceUtils.getCallingApps(pms).firstOrNull { callerIsSpoofed(it) }
                if (caller != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        (callback as? IInterface)?.asBinder()?.let {
                            getClients(userId).add(it)

                            try {
                                it.linkToDeath({ getClients(userId).remove(it) }, 0)
                            } catch (_: Throwable) {}
                        }
                    }

                    hookData.result = 0L
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                @Suppress("FoldInitializerAndIfToElvis")
                hookAfter(
                    ACCESSIBILITY_SERVICE_CLASS,
                    "removeClient",
                    handleAfterThrows = true,
                ) { _, frame, hookData ->
                    val args = frame.dumpArgs()
                    val callback = args[1]
                    if (callback == null) return@hookAfter

                    val userId = args[2] as Int
                    if (userId !in allowedUserIds) return@hookAfter

                    val caller = ServiceUtils.getCallingApps(pms).firstOrNull { caller ->
                        callerIsSpoofed(caller) && (callback as? IInterface)?.asBinder()?.let {
                            getClients(userId).remove(it)
                        } ?: false
                    }
                    if (caller != null) {
                        hookData.throwable = null
                        hookData.result = true
                    }
                }
            }
        }
    }

    private fun getClients(userId: Int): MutableSet<IBinder> {
        return if (userId in globalUserIds) {
            globalClients
        } else {
            userClients.computeIfAbsent(userId) { mutableSetOf() }
        }
    }

    private fun callerIsSpoofed(caller: String) =
        service.getEnabledSettingsPresets(caller).contains(AccessibilityPreset.NAME)
}
