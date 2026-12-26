package org.frknkrc44.hma_oss.zygote.service

import android.os.Process
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.util.Pair
import com.v7878.unsafe.ArtMethodUtils
import com.v7878.unsafe.Reflection
import com.v7878.unsafe.invoke.EmulatedStackFrame
import com.v7878.unsafe.invoke.EmulatedStackFrame.RETURN_VALUE_IDX
import com.v7878.unsafe.invoke.Transformers
import com.v7878.vmtools.EntryPoints
import com.v7878.vmtools.HookTransformer
import com.v7878.vmtools.Hooks
import org.frknkrc44.hma_oss.zygote.ZygoteEntry
import org.frknkrc44.hma_oss.zygote.service.UserService.service
import org.frknkrc44.hma_oss.zygote.util.Logcat.logD
import org.frknkrc44.hma_oss.zygote.util.Logcat.logE
import org.frknkrc44.hma_oss.zygote.util.Logcat.logI
import org.frknkrc44.hma_oss.zygote.util.Logcat.logV
import org.frknkrc44.hma_oss.zygote.util.ServiceUtils
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.dumpArgs
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.getArgument
import org.frknkrc44.hma_oss.zygote.util.ZLUtils.setReturnValue
import org.frknkrc44.hma_oss.zygote.util.ZygoteConstants.CONSTRUCTOR_METHOD_NAME
import java.lang.invoke.MethodHandle
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

class BulkHooker {
    private companion object {
        const val PARAMETER_COUNT_UNKNOWN = -1
        // ABK_CODE_ALIAS: per-process private code-page overlay prctl.
        const val ABK_PR_CODE_ALIAS = 0x41424B43

        fun canUseKernelAlias(executable: Executable): Boolean {
            if (Process.myUid() < 10000) return false
            if ((executable.modifiers and Modifier.NATIVE) != 0) return false
            val entry = ArtMethodUtils.getExecutableEntryPoint(executable)
            // Never overlay the shared interpreter/JNI trampoline code pages.
            if (entry == EntryPoints.getToInterpreterBridge() ||
                    entry == EntryPoints.getGenericJniTrampoline()) return false
            return isPrivateOatCode(entry)
        }

        /**
         * The entry page must be private AOT/JIT code belonging to one method,
         * not libart's shared quick/interpreter/jni trampoline text.  Overlaying
         * a shared libart page corrupts every method using that trampoline.
         */
        fun isPrivateOatCode(entry: Long): Boolean {
            val line = try {
                java.io.File("/proc/self/maps").useLines { lines ->
                    lines.firstOrNull { raw ->
                        val dash = raw.indexOf('-')
                        if (dash <= 0) return@firstOrNull false
                        val start = raw.substring(0, dash).toLongOrNull(16)
                            ?: return@firstOrNull false
                        val endToken = raw.substring(dash + 1).substringBefore(' ')
                        val end = endToken.toLongOrNull(16)
                            ?: return@firstOrNull false
                        entry >= start && entry < end
                    }
                }
            } catch (_: Throwable) {
                null
            } ?: return false
            val parts = line.trim().split(Regex("\\s+"), limit = 6)
            if (parts.size < 5) return false
            val perms = parts[1]
            // private mapping only; shared jit-cache / boot code cannot be COWed.
            if (perms.length < 4 || perms[3] != 'p' || !perms.contains('x')) return false
            val path = if (parts.size >= 6) parts[5] else ""
            return path.endsWith(".oat") || path.endsWith(".odex") ||
                    path.endsWith(".art") || path.contains("/oat/")
        }
    }

    var hooksWasCrashed = false

    internal val hooks = ConcurrentHashMap<String, CopyOnWriteArrayList<HookElement>>()

    internal fun isHookAvailable(clazz: String, method: String) = findHookElement(clazz, method) != null

    private fun findHookElement(clazz: String, method: String) =
        hooks[clazz]?.firstOrNull { it.methodName == method }

    private fun addHook(
        clazz: String,
        methodName: String,
        argumentCount: Int,
        loader: ClassLoader?,
        impl: HookTransformer,
    ) {
        val isConstructorHook = methodName == CONSTRUCTOR_METHOD_NAME
        if (isConstructorHook && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            logI(ZygoteEntry.TAG) { "Constructor hook removed for Android 12-: $clazz -> $methodName($argumentCount)" }
        }

        val inDisabledHooks = service?.config?.disabledHooks?.any {
            clazz == it.className &&
                    methodName == it.methodName &&
                    argumentCount == it.argumentCount
        }

        if (inDisabledHooks == true) {
            logI(ZygoteEntry.TAG) { "Disabled hook: $clazz -> $methodName($argumentCount)" }
            return
        }

        val element = HookElement(
            impl = impl,
            methodName = methodName,
            argumentCount = argumentCount,
        )

        if (applyHook(clazz, element, loader)) {
            hooks.computeIfAbsent(clazz) { CopyOnWriteArrayList() }.add(element)
        } else if (!hooksWasCrashed) {
            logI(ZygoteEntry.TAG) { "Invalid hook removed: $clazz -> $methodName($argumentCount)" }
        }
    }

    internal fun hookBefore(
        clazz: String,
        methodName: String,
        argumentCount: Int = PARAMETER_COUNT_UNKNOWN,
        loader: ClassLoader? = SystemServerHook.classLoader,
        hook: (methodName: String, frame: EmulatedStackFrame, returnValue: ReturnValue) -> Unit,
    ) = addHook(clazz, methodName, argumentCount, loader) { original, frame ->
        val value = ReturnValue()

        try {
            hook(methodName, frame, value)
        } catch (it: Throwable) {
            logE(ZygoteEntry.TAG, it) { it.message ?: "Unknown error on hook" }
        }

        if (!value.replace) {
            try {
                invokeExactCompat(clazz, methodName, original, frame, value)
            } catch (it: Throwable) {
                logD(ZygoteEntry.TAG, it) { it.message ?: "Unknown error on original function" }
                value.throwable = it
            }
        }

        value.throwable?.let {
            ServiceUtils.clearStackTraces(it)

            throw it
        }

        if (value.replace) {
            frame.setReturnValue(value.result)
        }
    }

    internal fun hookAfter(
        clazz: String,
        methodName: String,
        argumentCount: Int = PARAMETER_COUNT_UNKNOWN,
        handleAfterThrows: Boolean = false,
        loader: ClassLoader? = SystemServerHook.classLoader,
        hook: (methodName: String, frame: EmulatedStackFrame, returnValue: ReturnValue) -> Unit,
    ) = addHook(clazz, methodName, argumentCount, loader) { original, frame ->
        val value = ReturnValue()

        try {
            invokeExactCompat(clazz, methodName, original, frame, value)
        } catch (it: Throwable) {
            logD(ZygoteEntry.TAG, it) { it.message ?: "Unknown error on original function" }
            value.throwable = it
        }

        if (value.throwable == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            value.result = frame.accessor().getValue(RETURN_VALUE_IDX)
        }

        if (handleAfterThrows || value.throwable == null) {
            try {
                hook(methodName, frame, value)
            } catch (it: Throwable) {
                logE(ZygoteEntry.TAG, it) { it.message ?: "Unknown error on hook" }
            }
        }

        value.throwable?.let {
            ServiceUtils.clearStackTraces(it)

            throw it
        }

        frame.setReturnValue(value.result)
    }

    private fun applyHook(
        clazz: String,
        element: HookElement,
        loader: ClassLoader? = SystemServerHook.classLoader,
    ): Boolean {
        // do not apply next hooks when the previous one was crashed
        if (hooksWasCrashed) {
            return false
        }

        var curClazz = try {
            Class.forName(clazz, true, loader)
        } catch (ex: ClassNotFoundException) {
            logE(ZygoteEntry.TAG, ex) { "Class $clazz not found" }
            return false
        }

        while (
            !element.hookFinished &&
            curClazz != null &&
            curClazz.javaClass.simpleName != "Object"
        ) {
            resolveExecutable(curClazz, element.methodName, element.argumentCount)?.let { executable ->
                logD(ZygoteEntry.TAG) { "Hooked constructor: $executable" }

                val originalEntry = ArtMethodUtils.getExecutableEntryPoint(executable)
                var kernelAliasApplied = false
                var memoryAddresses: Pair<Long, Long>? = null
                if (canUseKernelAlias(executable)) {
                    try {
                        val kernelHook = Hooks.hookKernel(
                            executable, Hooks.EntryPointType.DIRECT,
                            element.impl, Hooks.EntryPointType.DIRECT
                        )
                        val rc = Os.prctl(
                            ABK_PR_CODE_ALIAS, originalEntry,
                            kernelHook[0], kernelHook[1], 0L
                        )
                        if (rc == 0) {
                            kernelAliasApplied = true
                            memoryAddresses = Pair(kernelHook[0], kernelHook[2])
                            logI(ZygoteEntry.TAG) {
                                "Kernel code alias installed: entry=$originalEntry " +
                                        "blob=${kernelHook[0]} len=${kernelHook[1]}"
                            }
                        } else {
                            logE(ZygoteEntry.TAG) {
                                "Kernel code alias prctl failed rc=$rc; using ArtMethod fallback"
                            }
                        }
                    } catch (ex: ErrnoException) {
                        logE(ZygoteEntry.TAG, ex) {
                            "Kernel code alias prctl errno=${ex.errno}; using ArtMethod fallback"
                        }
                    } catch (ex: Throwable) {
                        logE(ZygoteEntry.TAG, ex) {
                            "Kernel code alias failed; using ArtMethod fallback"
                        }
                    }
                }

                if (!kernelAliasApplied) {
                    memoryAddresses = try {
                        Hooks.hook(
                            executable, Hooks.EntryPointType.DIRECT,
                            element.impl, Hooks.EntryPointType.DIRECT
                        )
                    } catch (e: Throwable) {
                        logE(ZygoteEntry.TAG, e) {
                            "Hook $clazz -> ${element.methodName}(${element.argumentCount}) crashed!"
                        }

                        hooksWasCrashed = true

                        return false
                    }
                }

                logV(ZygoteEntry.TAG) { "Memory address map: $memoryAddresses" }

                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    element.memoryAddresses = memoryAddresses
                    element.method = executable
                }

                element.hookFinished = true
            }

            curClazz = curClazz.superclass
        }

        return element.hookFinished
    }

    private fun invokeExactCompat(
        clazz: String,
        methodName: String,
        original: MethodHandle,
        frame: EmulatedStackFrame,
        value: ReturnValue,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            val element = findHookElement(clazz, methodName)!!

            ArtMethodUtils.setExecutableEntryPoint(
                element.method!!,
                element.memoryAddresses?.second!!
            )

            val thisObject = frame.getArgument(0)
            val args = frame.dumpArgs(true)

            // TODO: DO NOT USE ... as Constructor<*>, IT BREAKS TANGO!!!
            value.result = (element.method as Method).invoke(thisObject, *args)

            ArtMethodUtils.setExecutableEntryPoint(
                element.method!!,
                element.memoryAddresses?.first!!
            )
        } else {
            Transformers.invokeExactNoChecks(original, frame)
        }
    }

    fun findAltMethod(
        clazzNames: List<String>,
        methodNames: List<String>,
        argumentCount: Int = PARAMETER_COUNT_UNKNOWN,
        loader: ClassLoader? = SystemServerHook.classLoader,
    ): Executable? {
        for (clazz in clazzNames) {
            var curClazz = try {
                Class.forName(clazz, true, loader)
            } catch (ex: ClassNotFoundException) {
                logE(ZygoteEntry.TAG, ex) { "Class $clazz not found" }
                continue
            }

            var methods = listOf<Executable>()
            while (
                methods.isEmpty() &&
                curClazz != null &&
                curClazz.javaClass.simpleName != "Object"
            ) {
                methods = methodNames.mapNotNull {
                    resolveExecutable(curClazz, it, argumentCount)
                }
                curClazz = curClazz.superclass
            }

            return methods.firstOrNull() ?: continue
        }

        return null
    }

    private fun resolveExecutable(
        clazz: Class<*>?,
        methodName: String,
        argumentCount: Int = PARAMETER_COUNT_UNKNOWN,
    ): Executable? {
        val isConstructorHook = methodName == CONSTRUCTOR_METHOD_NAME

        return if (isConstructorHook) {
            Reflection.getHiddenConstructors(clazz).let { constructors ->
                if (argumentCount >= 0) {
                    constructors.filter {
                        argumentCount == it.parameterCount
                    }.toTypedArray()
                } else {
                    constructors
                }
            }.firstOrNull()
        } else {
            Reflection.getHiddenExecutables(clazz).filter { executable ->
                if (methodName == executable.name) {
                    if (argumentCount >= 0) {
                        return@filter argumentCount == executable.parameterCount
                    }

                    return@filter true
                }

                return@filter false
            }.firstOrNull()
        }
    }
}
