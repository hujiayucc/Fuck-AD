package com.hujiayucc.hook.hooker.util

import com.hujiayucc.hook.author.access.ModuleAccess
import android.app.Application
import android.util.Log
import com.hujiayucc.hook.ModuleMain.Companion.module
import com.hujiayucc.hook.annotation.Run
import com.hujiayucc.hook.annotation.RunJiaGu
import com.hujiayucc.hook.data.SdkHookerConfig
import com.hujiayucc.hook.hooker.sdk.SdkHookerRegistry
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

@Suppress("UNCHECKED_CAST")
abstract class Hooker {
    companion object {
        private val completedHookerKeys = ConcurrentHashMap.newKeySet<String>()
    }

    private val hookHandles = HookHandleRegistry()
    private val hookInstaller = HookInstaller(
        ownerClassName = { this@Hooker.javaClass.name },
        ownerName = { appName },
        fallbackClassLoader = { classLoader },
        handles = hookHandles
    )

    protected var appName: String = javaClass.simpleName
    protected var action: String = "Hook"
    protected var classLoader: ClassLoader? = null
    protected open val jiaGuMarkerClasses: List<String> = emptyList()
    protected open val jiaGuRetryDelays: List<Long> = listOf(100L, 300L, 800L, 1500L)
    protected open val jiaGuEnableLoadClassProbe: Boolean = true

    abstract fun XposedModuleInterface.PackageReadyParam.onPackageReady()
    fun call(param: XposedModuleInterface.PackageReadyParam) {
        classLoader = param.classLoader
        val isJiaGu = readHookMetadata()

        if (isJiaGu) {
            param.runJiaGuHook()
            return
        }

        param.runHookOnce()
    }

    internal fun callWithClassLoader(
        param: XposedModuleInterface.PackageReadyParam,
        loader: ClassLoader?
    ) {
        classLoader = loader ?: param.classLoader
        readHookMetadata()
        // callWithClassLoader 用于动态 SDK/DEX 增量接入，允许同一 Loader 再扫描一次。
        param.runHook()
    }

    private fun readHookMetadata(): Boolean {
        var isJiaGu = false
        this.javaClass.annotations.forEach { annotation ->
            when (annotation) {
                is Run -> {
                    appName = annotation.appName
                    action = annotation.action
                }

                is RunJiaGu -> {
                    appName = annotation.appName
                    action = annotation.action
                    isJiaGu = true
                }
            }
        }
        return isJiaGu
    }

    private fun XposedModuleInterface.PackageReadyParam.runJiaGuHook() {
        JiaGuHookCoordinator(
            owner = this@Hooker,
            appName = { appName },
            currentClassLoader = { this@Hooker.classLoader },
            updateClassLoader = { this@Hooker.classLoader = it },
            markerClasses = { jiaGuMarkerClasses },
            retryDelays = { jiaGuRetryDelays },
            enableLoadClassProbe = { jiaGuEnableLoadClassProbe }
        ).run(this)
    }

    internal fun runHookFromCoordinator(
        param: XposedModuleInterface.PackageReadyParam,
        loader: ClassLoader? = null
    ) {
        // 动态 DEX 可能继续进入同一 Loader；刷新时显式恢复触发回调的 Loader，避免被主 PathClassLoader 覆盖。
        classLoader = loader ?: classLoader
        with(param) { runHook() }
    }

    fun XposedModuleInterface.PackageReadyParam.runHookOnce() {
        val installKey = hookerInstallKey()
        if (!completedHookerKeys.add(installKey)) {
            logHookDebug("Skip completed hooker: $appName")
            return
        }
        runHook()
    }

    fun XposedModuleInterface.PackageReadyParam.runHook() {
        runCatching {
            onPackageReady()
        }.onSuccess {
            runCatching { module.log(Log.INFO, "Fuck AD", "$appName => $action") }
            logHookHandleSummary()
        }.onFailure { error ->
            completedHookerKeys.remove(hookerInstallKey())
            logHookError("Failed to run ${this@Hooker.javaClass.name} for $appName => $action", error)
        }
    }

    private fun hookerInstallKey(): String {
        val loader = classLoader
        val loaderId = loader?.let { System.identityHashCode(it).toString() } ?: "boot"
        return "${this@Hooker.javaClass.name}|$loaderId"
    }

    @Throws(ClassNotFoundException::class)
    fun String.toClass(): Class<*> {
        return classLoader?.loadClass(this) ?: throw ClassNotFoundException(this)
    }

    fun String.toClassOrNull(): Class<*>? {
        return try {
            classLoader?.loadClass(this)
        } catch (_: Throwable) {
            null
        }
    }

    fun Class<*>.method(name: String, vararg parameterTypes: Class<*>): Method {
        return HookerReflectionCache.exactMethod(this, name, parameterTypes.toList())
    }

    fun Class<*>.methodOrNull(name: String, vararg parameterTypes: Class<*>): Method? {
        return runCatching { method(name, *parameterTypes) }.getOrNull()
    }

    /** For obfuscated names without a reliable descriptor, skip ambiguous overloads. */
    fun Class<*>.uniqueMethodOrNull(name: String): Method? {
        return runCatching { HookerReflectionCache.uniqueMethod(this, name) }.getOrNull()
    }

    fun Class<*>.methodExact(name: String, vararg parameterTypes: Class<*>): Method {
        return HookerReflectionCache.exactMethod(this, name, parameterTypes.toList())
    }

    fun Class<*>.constructor(): Array<out Constructor<*>>? {
        return runCatching { HookerReflectionCache.declaredConstructors(this) }.getOrElse { error ->
            logHookError("Failed to get constructors: ${name}", error)
            null
        }
    }

    fun Class<*>.methods(name: String): List<Method> {
        return runCatching {
            HookerReflectionCache.declaredMethods(this).filter { it.name == name }
        }.getOrElse { error ->
            logHookError("Failed to get methods $name: ${this.name}", error)
            emptyList()
        }
    }

    fun Class<*>.cachedDeclaredMethods(): Array<Method> {
        return HookerReflectionCache.declaredMethods(this)
    }

    fun Class<*>.cachedMethods(): Array<Method> {
        return HookerReflectionCache.publicMethods(this)
    }

    fun Method.traceMethod() {
        hook {
            after {
                val stage = when {
                    name.contains("init", ignoreCase = true) -> "init"
                    name.contains("load", ignoreCase = true) ||
                        name.contains("request", ignoreCase = true) -> "load"
                    name.contains("show", ignoreCase = true) -> "show"
                    else -> "sdk"
                }
                logHookDebug(
                    "[AdHook] stage=$stage class=${declaringClass.name} " +
                        "method=$name args=${args.size} " +
                        "result=${result?.javaClass?.name ?: "null"}"
                )
            }
        }
    }

    fun Class<*>.traceMethods(vararg names: String) {
        (cachedDeclaredMethods().asSequence() + cachedMethods().asSequence())
            .filter { it.name in names }
            .distinctBy { it.toGenericString() }
            .forEach { it.traceMethod() }
    }

    private fun Executable.hookExecutable(block: HookDsl.() -> Unit) {
        val dsl = hookInstaller.buildDsl(this, block) ?: return
        runCatching { hookInstaller.install(this, dsl) }.onFailure { error ->
            logHookError("Failed to install hook: ${toGenericString()}", error)
        }
    }

    private fun logHookHandleSummary(owner: String = appName) {
        val ownerHandleCount = hookHandleCount(owner)
        if (ownerHandleCount > 0) {
            logHookDebug("Registered $ownerHandleCount hook handles for $owner")
        }
    }

    protected fun hookHandleCount(owner: String = appName): Int {
        return hookHandles.count(owner)
    }

    fun Method.hook(block: HookDsl.() -> Unit) {
        hookExecutable(block)
    }

    fun Constructor<*>.hook(block: HookDsl.() -> Unit) {
        hookExecutable(block)
    }

    fun List<Method>?.hook(block: HookDsl.() -> Unit) {
        if (this.isNullOrEmpty()) return
        asSequence()
            .distinctBy { it.toGenericString() }
            .forEach { method -> method.hook(block) }
    }

    fun Array<Method>?.hook(block: HookDsl.() -> Unit) {
        if (this.isNullOrEmpty()) return
        asSequence()
            .distinctBy { it.toGenericString() }
            .forEach { method -> method.hook(block) }
    }

    fun getField(obj: Any, fieldName: String): Any? {
        return runCatching {
            HookerReflectionCache.declaredField(obj.javaClass, fieldName).get(obj)
        }.getOrElse { error ->
            logHookError("Failed to get field $fieldName: ${obj.javaClass.name}", error)
            null
        }
    }

    fun setField(obj: Any, fieldName: String, value: Any?) {
        runCatching {
            HookerReflectionCache.declaredField(obj.javaClass, fieldName).set(obj, value)
        }.onFailure { error ->
            logHookError("Failed to set field $fieldName: ${obj.javaClass.name}", error)
        }
    }

    fun isMainProcess(param: XposedModuleInterface.PackageReadyParam): Boolean {
        val packageName = param.packageName
        val processName = currentProcessName() ?: return true
        return processName == packageName
    }

    private fun currentProcessName(): String? {
        return runCatching {
            Application.getProcessName()
        }.getOrNull() ?: runCatching {
            HookerReflectionCache.currentProcessName()
        }.getOrNull()
    }

    fun loadSdk(
        param: XposedModuleInterface.PackageReadyParam,
        pangle: Boolean = false,
        gdt: Boolean = false,
        kw: Boolean = false,
        mimo: Boolean = false,
        smartDigiMkt: Boolean = false
    ) {
        val loader = classLoader
        if (pangle) SdkHookerRegistry.install(SdkHookerConfig.PANGLE, param, loader)
        if (gdt) SdkHookerRegistry.install(SdkHookerConfig.GDT, param, loader)
        if (kw) SdkHookerRegistry.install(SdkHookerConfig.KW, param, loader)
        if (mimo) SdkHookerRegistry.install(SdkHookerConfig.MIMO, param, loader)
        if (smartDigiMkt) SdkHookerRegistry.install(SdkHookerConfig.SMART_DIGI_MKT, param, loader)
    }

    protected fun logI(message: String, throwable: Throwable? = null) {
        HookerLogger.info(message, throwable)
    }

    protected fun logD(message: String, throwable: Throwable? = null) {
        HookerLogger.debug(message, throwable)
    }

    protected fun logE(message: String, throwable: Throwable? = null) {
        HookerLogger.error(message, throwable)
    }

    protected fun logW(message: String, throwable: Throwable? = null) {
        HookerLogger.warn(message, throwable)
    }

    protected fun logHookDebug(message: String) {
        HookerLogger.hookDebug(message)
    }

    private fun logHookError(message: String, throwable: Throwable? = null) {
        HookerLogger.hookError(message, throwable)
    }

    protected fun runMain(function: () -> Unit) {
        HookerRetryScheduler.post(ModuleAccess.guarded(function))
    }

    protected fun runMainDelayed(delayMillis: Long, function: () -> Unit) {
        HookerRetryScheduler.postDelayed(delayMillis, ModuleAccess.guarded(function))
    }

    val HookCallback.instance: Any get() = thisObject as Any
    fun <T> HookCallback.instance(): T = thisObject as T
}
