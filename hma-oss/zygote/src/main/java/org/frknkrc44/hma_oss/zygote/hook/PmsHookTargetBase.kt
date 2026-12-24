package org.frknkrc44.hma_oss.zygote.hook

import android.content.pm.IPackageManager
import android.content.pm.PackageManager
import android.os.Binder
import icu.nullptr.hidemyapplist.common.Constants
import icu.nullptr.hidemyapplist.common.Utils
import icu.nullptr.hidemyapplist.common.Utils.getUserFromCallingUid
import org.frknkrc44.hma_oss.zygote.service.ReturnValue
import org.frknkrc44.hma_oss.zygote.util.IsolatedCallerResolver
import org.frknkrc44.hma_oss.zygote.util.Logcat.logD
import org.frknkrc44.hma_oss.zygote.util.Logcat.logI
import org.frknkrc44.hma_oss.zygote.util.Logcat.logV
import org.frknkrc44.hma_oss.zygote.util.ServiceUtils.getCallingApps
import java.util.concurrent.atomic.AtomicReference

abstract class PmsHookTargetBase : IFrameworkHook {

    internal companion object {
        // ABK STRONGBOX_APPSIDE_ABK: the feature Duck Detector reads through PackageManager.
        const val STRONGBOX_FEATURE = "android.hardware.strongbox_keystore"
    }

    @PublishedApi
    internal val lastFilteredApp: AtomicReference<String?> = AtomicReference(null)

    inline fun applyPackageHiding(
        methodName: String,
        returnValue: ReturnValue,
        findCallingUid: () -> Int?,
        findTargetApp: () -> String?,
        findCallingApps: (IPackageManager, Int) -> Array<String>?,
        valueForHiding: Any?,
    ) {
        if (returnValue.throwable != null) return

        val callingUid = findCallingUid()?.let { IsolatedCallerResolver.resolve(it) }
        if (callingUid == null || callingUid == Constants.UID_SYSTEM) return

        val targetApp = findTargetApp() ?: return
        logV(TAG) { "@$methodName incoming query: $callingUid => $targetApp" }
        if (dataHolder.shouldHideFromUid(callingUid, targetApp) == true) {
            returnValue.result = valueForHiding
            service.increasePMFilterCount(callingUid)
            logD(TAG) { "@$methodName caller cache: $callingUid, target: $targetApp" }
            return
        }
        val callingUserId = getUserFromCallingUid(callingUid)
        val callingApps = findCallingApps(pms, callingUid)
        val caller = callingApps?.firstOrNull { service.shouldHide(it, targetApp, callingUserId) }
        if (caller != null) {
            logD(TAG) { "@$methodName caller: $callingUid $caller, target: $targetApp" }
            returnValue.result = valueForHiding
            val last = lastFilteredApp.getAndSet(caller)
            if (last != caller) logI(TAG) { "@$methodName: query from $caller" }
            dataHolder.putShouldHideUidCache(callingUid, caller, targetApp)
            service.increasePMFilterCount(caller)
        }
    }

    /**
     * ABK UID_PERMISSION_HOOK_ABK: hide the *permission* surface of a hidden uid as well.
     *
     * IPackageManager.getPackagesForUid(uid) already returns nothing for a package hidden from the
     * caller, but checkUidPermission()/checkPermission() still report the permissions granted to
     * that uid.  A detector that compares the two (per-uid permission state vs. a fresh package
     * association query) therefore sees "granted permissions, but no package owns this uid".
     *
     * Both methods only receive a uid, so the uid -> packages -> shouldHide() chain is resolved
     * here, once per (callerUid, targetUid) pair, and cached in HMAServiceDataHolder.
     */
    inline fun applyUidPermissionHiding(
        methodName: String,
        returnValue: ReturnValue,
        findTargetUid: () -> Int?,
    ) {
        if (returnValue.throwable != null) return
        // Only a granted answer can be downgraded; a denied one already agrees with hiding.
        if (returnValue.result != PackageManager.PERMISSION_GRANTED) return

        val callingUid = IsolatedCallerResolver.resolve(Binder.getCallingUid())
        if (callingUid == Constants.UID_SYSTEM) return

        val targetUid = findTargetUid() ?: return
        if (targetUid < 0 || callingUid == targetUid) return
        if (!shouldHideUidFromCaller(callingUid, targetUid)) return

        returnValue.result = PackageManager.PERMISSION_DENIED
        service.increasePMFilterCount(callingUid)
        logI(TAG) { "@$methodName hide uid $targetUid permissions from $callingUid" }
    }

    fun shouldHideUidFromCaller(callingUid: Int, targetUid: Int): Boolean {
        dataHolder.shouldHideUidPermission(callingUid, targetUid)?.let { return it }

        var hide = false
        val callerApps = getCallingApps(pms, callingUid)
        if (callerApps.isNotEmpty()) {
            val callingUserId = getUserFromCallingUid(callingUid)
            // binderLocalScope clears the calling identity, so HMA's own PMS hooks skip this
            // lookup and the unfiltered package list of the target uid comes back.
            val targetApps = Utils.binderLocalScope {
                pms.getPackagesForUid(targetUid)
            }.orEmpty()
            outer@ for (targetApp in targetApps) {
                if (dataHolder.shouldHideFromUid(callingUid, targetApp) == true) {
                    hide = true
                    break
                }
                for (caller in callerApps) {
                    if (service.shouldHide(caller, targetApp, callingUserId)) {
                        dataHolder.putShouldHideUidCache(callingUid, caller, targetApp)
                        hide = true
                        break@outer
                    }
                }
            }
        }

        dataHolder.putHideUidPermission(callingUid, targetUid, hide)
        return hide
    }

    /**
     * ABK STRONGBOX_APPSIDE_ABK: make a target app see the device as "no StrongBox".
     *
     * Duck Detector cross-checks PackageManager's feature against VINTF, the ServiceManager table
     * and Keystore2.  The service table is filtered app-side and Keystore2 already answers
     * HARDWARE_TYPE_UNAVAILABLE for scooped packages, so the feature is the remaining declaration.
     * Only callers that HMA hides packages from are affected; every other app keeps the real
     * answer.
     *
     * ABK STRONGBOX_DECLARATION_ABK: once [StrongBoxDeclarationHook] has removed the entry from the
     * system feature map the answer is already false for everyone, so this method only has to put
     * the exemption back: an app the user asked to keep StrongBox for must still see it.
     */
    fun applyStrongBoxFeatureHiding(
        methodName: String,
        returnValue: ReturnValue,
        featureName: () -> String?,
    ) {
        if (returnValue.throwable != null) return
        if (featureName() != STRONGBOX_FEATURE) return
        // ABK STRONGBOX_CONFIG_ABK: the user switch in Settings drives the whole disguise.
        if (!config.hideStrongBox) return

        val callingUid = IsolatedCallerResolver.resolve(Binder.getCallingUid())
        if (callingUid == Constants.UID_SYSTEM) return
        if (!callerIsTarget(callingUid)) return

        // ABK STRONGBOX_CONFIG_ABK: the per-app escape hatch wins over the global switch.
        if (callerIsStrongBoxExempt(callingUid)) {
            if (returnValue.result != true && StrongBoxDeclarationHook.wasRemovedFromSystemMap()) {
                returnValue.result = true
                logI(TAG) { "@$methodName kept $STRONGBOX_FEATURE for exempt caller $callingUid" }
            }
            return
        }

        if (returnValue.result != true) return

        returnValue.result = false
        logI(TAG) { "@$methodName hid $STRONGBOX_FEATURE from $callingUid" }
    }

    /** True when any package of [callingUid] is in HMA's scope (i.e. it is a hidden-from target). */
    fun callerIsTarget(callingUid: Int): Boolean =
        getCallingApps(pms, callingUid).any { config.scope[it] != null }

    /** ABK STRONGBOX_CONFIG_ABK: true when the caller asked to keep the real StrongBox. */
    fun callerIsStrongBoxExempt(callingUid: Int): Boolean =
        config.strongBoxExempt.isNotEmpty() &&
            getCallingApps(pms, callingUid).any { it in config.strongBoxExempt }
}
