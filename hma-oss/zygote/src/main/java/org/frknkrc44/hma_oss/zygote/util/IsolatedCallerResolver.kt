package org.frknkrc44.hma_oss.zygote.util

import android.os.Binder
import android.os.SystemClock
import icu.nullptr.hidemyapplist.common.Utils.getPackageUidCompat
import org.frknkrc44.hma_oss.zygote.service.HMAService
import org.frknkrc44.hma_oss.zygote.service.UserService
import org.frknkrc44.hma_oss.zygote.util.Logcat.logI
import org.frknkrc44.hma_oss.zygote.util.Logcat.logV
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Resolve an isolated/app-zygote caller to the app that owns it.
 *
 * The kernel must keep the real isolated uid/pid for AMS (attachApplication /
 * finishAttachApplication use mPidsSelfLocked plus startUid/startSeq).  HMA's
 * system_server hooks still need to make policy decisions for the owning app,
 * because the isolated worker may query system APIs (PackageManager, activity
 * resolution, settings, accessibility, IME, installer, ...).
 *
 * This resolver is deliberately user-space only: it reads the real proc entry of
 * the caller (cmdline package prefix, or parent app-zygote uid) and maps it to
 * the owner app uid.  It never changes what Binder.getCallingUid() returns to
 * AMS or any other service; only HMA's own policy lookups use the returned uid.
 *
 * It runs inside system_server (UserService.service is set there) and is a no-op
 * when the caller is not an isolated uid or when the owner is not in HMA's
 * per-target scope.
 */
object IsolatedCallerResolver {
    private const val TAG = "HMA-IsolatedCaller"
    private const val FIRST_ISOLATED_APP_ID = 90000
    private const val LAST_ISOLATED_APP_ID = 99999
    private const val FIRST_APP_UID = 10000
    private const val CACHE_TTL_MS = 3000L

    private data class CacheEntry(val targetUid: Int, val timestamp: Long)
    private val cache = ConcurrentHashMap<Int, CacheEntry>()
    private val lastLogAt = ConcurrentHashMap<Int, Long>()

    /**
     * Returns the owner app uid for an isolated [callingUid], or [callingUid]
     * unchanged when it cannot be resolved or the owner is not a target.
     */
    @JvmStatic
    fun resolve(callingUid: Int): Int {
        val appId = callingUid % 100000
        if (appId < FIRST_ISOLATED_APP_ID || appId > LAST_ISOLATED_APP_ID) {
            return callingUid
        }

        val service = UserService.service ?: return callingUid
        val now = SystemClock.elapsedRealtime()
        val cached = cache[callingUid]
        if (cached != null && now - cached.timestamp < CACHE_TTL_MS) {
            return cached.targetUid
        }

        // Fast path: the current Binder caller is the isolated process itself.
        var target = resolveByPid(service, callingUid, Binder.getCallingPid())
        if (target < FIRST_APP_UID) {
            // Some PM/ATMS hooks receive the calling uid as a method argument
            // after system_server cleared its own calling identity.  Find the
            // live process with that isolated uid and resolve it from /proc.
            val pid = findPidByUid(callingUid)
            if (pid > 0) {
                target = resolveByPid(service, callingUid, pid)
            }
        }

        val resolved = if (target >= FIRST_APP_UID) target else callingUid
        cache[callingUid] = CacheEntry(resolved, now)
        if (resolved != callingUid) {
            val last = lastLogAt[callingUid] ?: 0L
            if (now - last >= 30000L) {
                lastLogAt[callingUid] = now
                logI(TAG) { "isolated uid $callingUid -> owner uid $resolved" }
            }
        } else {
            logV(TAG) { "isolated uid $callingUid could not be mapped to an owner target" }
        }
        return resolved
    }

    private fun resolveByPid(service: HMAService, isolatedUid: Int, pid: Int): Int {
        if (pid <= 0) return -1
        val status = readProcStatus(pid) ?: return -1
        if (status.uid != isolatedUid) return -1

        // Standard Android isolated services use "pkg:service:..." as argv[0].
        val cmdline = readProcCmdline(pid)
        if (!cmdline.isNullOrEmpty()) {
            val packageName = cmdline.substringBefore(':')
            if (packageName.isNotEmpty()) {
                val ownerUid = getPackageUid(service, packageName, isolatedUid)
                if (ownerUid >= FIRST_APP_UID && service.config.scope[packageName] != null) {
                    return ownerUid
                }
            }
        }

        // Fallback for app-zygote children whose cmdline is not a package name
        // (or native helpers spawned by an isolated worker): walk up the parent
        // chain to the first process that resolves to an app in HMA's scope.
        if (status.ppid > 0) {
            return resolveFromParent(service, status.ppid)
        }

        return -1
    }

    private fun resolveFromParent(service: HMAService, startPid: Int): Int {
        var pid = startPid
        var depth = 0
        while (pid > 0 && depth < 4) {
            val status = readProcStatus(pid) ?: return -1
            val uid = status.uid
            if (isIsolatedUid(uid)) {
                val cmdline = readProcCmdline(pid)
                if (!cmdline.isNullOrEmpty()) {
                    val packageName = cmdline.substringBefore(':')
                    if (packageName.isNotEmpty()) {
                        val ownerUid = getPackageUid(service, packageName, uid)
                        if (ownerUid >= FIRST_APP_UID &&
                            service.config.scope[packageName] != null
                        ) {
                            return ownerUid
                        }
                    }
                }
            } else if (uid >= FIRST_APP_UID) {
                val packages = getPackagesForUid(service, uid)
                if (packages != null && packages.any { service.config.scope[it] != null }) {
                    return uid
                }
            }
            pid = status.ppid
            depth++
        }
        return -1
    }

    private fun isIsolatedUid(uid: Int): Boolean {
        val appId = uid % 100000
        return appId >= FIRST_ISOLATED_APP_ID && appId <= LAST_ISOLATED_APP_ID
    }

    private fun getPackageUid(service: HMAService, packageName: String, isolatedUid: Int): Int {
        val userId = isolatedUid / 100000
        return try {
            withLocalIdentity {
                service.pms.getPackageUidCompat(packageName, 0L, userId)
            }
        } catch (_: Throwable) {
            -1
        }
    }

    private fun getPackagesForUid(service: HMAService, uid: Int): Array<out String>? {
        return try {
            withLocalIdentity { service.pms.getPackagesForUid(uid) }
        } catch (_: Throwable) {
            null
        }
    }

    private inline fun <T> withLocalIdentity(block: () -> T): T {
        val identity = Binder.clearCallingIdentity()
        return try {
            block()
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private data class ProcStatus(val uid: Int, val ppid: Int)

    private fun readProcStatus(pid: Int): ProcStatus? {
        val text = try {
            File("/proc/$pid/status").readText()
        } catch (_: Throwable) {
            return null
        }

        var uid = -1
        var ppid = -1
        for (line in text.lineSequence()) {
            if (line.startsWith("Uid:")) {
                uid = line.removePrefix("Uid:").trim()
                    .split(Regex("\\s+"))
                    .firstOrNull()?.toIntOrNull() ?: -1
            } else if (line.startsWith("PPid:")) {
                ppid = line.removePrefix("PPid:").trim().toIntOrNull() ?: -1
            }
            if (uid >= 0 && ppid >= 0) break
        }
        if (uid < 0) return null
        return ProcStatus(uid, ppid)
    }

    private fun readProcCmdline(pid: Int): String? {
        return try {
            val bytes = File("/proc/$pid/cmdline").readBytes()
            val end = bytes.indexOf(0.toByte()).let { if (it < 0) bytes.size else it }
            String(bytes, 0, end, Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }

    private fun findPidByUid(uid: Int): Int {
        val entries = File("/proc").listFiles() ?: return -1
        for (entry in entries) {
            if (!entry.name.all { it.isDigit() }) continue
            val pid = entry.name.toIntOrNull() ?: continue
            val status = readProcStatus(pid) ?: continue
            if (status.uid == uid) return pid
        }
        return -1
    }
}
