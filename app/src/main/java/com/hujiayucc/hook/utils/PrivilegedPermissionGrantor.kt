package com.hujiayucc.hook.utils


import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process as AndroidProcess
import android.provider.Settings
import androidx.core.content.ContextCompat
import rikka.shizuku.Shizuku
import java.lang.reflect.Method
import java.util.Locale

object PrivilegedPermissionGrantor {
    const val SHIZUKU_PERMISSION_REQUEST_CODE = 1001

    private const val APP_OP_QUERY_ALL_PACKAGES = "android:query_all_packages"
    private const val APP_OP_QUERY_ALL_PACKAGES_LEGACY = "QUERY_ALL_PACKAGES"
    private const val APP_OP_GET_INSTALLED_APPS = "android:get_installed_apps"
    private const val APP_OP_GET_INSTALLED_APPS_LEGACY = "GET_INSTALLED_APPS"
    private const val APP_OP_MIUI_INSTALLED_APPS = "10022"
    private val requiredAppOpsForInstalledApps = listOf(
        APP_OP_QUERY_ALL_PACKAGES
    )
    private val appOpsForInstalledApps = listOf(
        APP_OP_QUERY_ALL_PACKAGES,
        APP_OP_QUERY_ALL_PACKAGES_LEGACY,
        APP_OP_GET_INSTALLED_APPS,
        APP_OP_GET_INSTALLED_APPS_LEGACY,
        APP_OP_MIUI_INSTALLED_APPS
    )
    private const val COMMAND_TIMEOUT_SECONDS = 5L
    @Volatile
    private var miuiInstalledAppsGrantedByShell = false
    @Volatile
    private var cachedUnsafeCheckOpNoThrowMethod: Method? = null
    @Volatile
    private var cachedCheckOpNoThrowMethod: Method? = null

    enum class GrantResult {
        GRANTED,
        WAITING_FOR_SHIZUKU,
        FAILED
    }

    fun isAccessibilityServiceEnabled(context: Context, componentName: String): Boolean {
        if (Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) {
            return false
        }
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabledServices.split(':').any { serviceName ->
            accessibilityComponentsEqual(serviceName, componentName)
        }
    }

    fun ensureQueryAllPackages(context: Context): GrantResult {
        if (hasQueryAllPackages(context)) return GrantResult.GRANTED

        val shizukuResult = grantByShizuku(context)
        if (shizukuResult == GrantResult.GRANTED) return shizukuResult

        return if (grantByRoot(context)) GrantResult.GRANTED else GrantResult.FAILED
    }

    fun hasQueryAllPackages(context: Context): Boolean {
        return hasQueryAllPackagesPermission(context) && isQueryAllPackagesAppOpAllowed(context)
    }

    private fun hasQueryAllPackagesPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.QUERY_ALL_PACKAGES
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun isQueryAllPackagesAppOpAllowed(context: Context): Boolean {
        val requiredAllowed = requiredAppOpsForInstalledApps.all { operation ->
            queryAppOpMode(context, operation) == AppOpsManager.MODE_ALLOWED
        }
        val miuiAllowed = !isMiuiInstalledAppsAppOpRequired() || miuiInstalledAppsGrantedByShell ||
            queryAppOpMode(context, APP_OP_MIUI_INSTALLED_APPS) == AppOpsManager.MODE_ALLOWED
        return requiredAllowed && miuiAllowed
    }

    private fun queryAppOpMode(context: Context, operation: String): Int? {
        return operation.toIntOrNull()?.let { queryIntAppOpMode(context, it) } ?: queryStringAppOpMode(context, operation)
    }

    private fun queryStringAppOpMode(context: Context, operation: String): Int? {
        return runCatching {
            val appOps = context.getSystemService(AppOpsManager::class.java)
            appOps.unsafeCheckOpNoThrow(
                operation,
                AndroidProcess.myUid(),
                context.packageName
            )
        }.getOrNull()
    }

    private fun queryIntAppOpMode(context: Context, operation: Int): Int? {
        return queryIntAppOpModeByUnsafeCheck(context, operation)
            ?: queryIntAppOpModeByCheck(context, operation)
    }

    private fun queryIntAppOpModeByUnsafeCheck(context: Context, operation: Int): Int? {
        return runCatching {
            val appOps = context.getSystemService(AppOpsManager::class.java)
            unsafeCheckOpNoThrowMethod()
                .invoke(appOps, operation, AndroidProcess.myUid(), context.packageName) as Int
        }.getOrNull()
    }

    private fun queryIntAppOpModeByCheck(context: Context, operation: Int): Int? {
        return runCatching {
            val appOps = context.getSystemService(AppOpsManager::class.java)
            checkOpNoThrowMethod()
                .invoke(appOps, operation, AndroidProcess.myUid(), context.packageName) as Int
        }.getOrNull()
    }

    private fun unsafeCheckOpNoThrowMethod(): Method {
        cachedUnsafeCheckOpNoThrowMethod?.let { return it }
        return synchronized(PrivilegedPermissionGrantor::class.java) {
            cachedUnsafeCheckOpNoThrowMethod ?: AppOpsManager::class.java.getDeclaredMethod(
                "unsafeCheckOpNoThrow",
                Integer.TYPE,
                Integer.TYPE,
                String::class.java
            ).apply { isAccessible = true }
                .also { cachedUnsafeCheckOpNoThrowMethod = it }
        }
    }

    private fun checkOpNoThrowMethod(): Method {
        cachedCheckOpNoThrowMethod?.let { return it }
        return synchronized(PrivilegedPermissionGrantor::class.java) {
            cachedCheckOpNoThrowMethod ?: AppOpsManager::class.java.getDeclaredMethod(
                "checkOpNoThrow",
                Integer.TYPE,
                Integer.TYPE,
                String::class.java
            ).apply { isAccessible = true }
                .also { cachedCheckOpNoThrowMethod = it }
        }
    }

    private fun isMiuiInstalledAppsAppOpRequired(): Boolean {
        val manufacturer = Build.MANUFACTURER.orEmpty().lowercase(Locale.ROOT)
        val brand = Build.BRAND.orEmpty().lowercase(Locale.ROOT)
        val display = Build.DISPLAY.orEmpty().lowercase(Locale.ROOT)
        return manufacturer.contains("xiaomi") || manufacturer.contains("redmi") ||
            manufacturer.contains("poco") || brand.contains("xiaomi") ||
            brand.contains("redmi") || brand.contains("poco") || display.contains("miui") ||
            display.contains("hyperos")
    }

    fun requestShizukuPermissionIfNeeded(): Boolean {
        if (!isShizukuAvailable()) return false
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return false
        if (Shizuku.shouldShowRequestPermissionRationale()) return false
        return runCatching {
            Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
            true
        }.getOrDefault(false)
    }

    private fun grantByShizuku(context: Context): GrantResult {
        if (!isShizukuAvailable()) return GrantResult.FAILED
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            return GrantResult.FAILED
        }

        return if (runGrantCommands(context, ::runShizukuCommand)) {
            GrantResult.GRANTED
        } else {
            GrantResult.FAILED
        }
    }

    private fun grantByRoot(context: Context): Boolean {
        return runGrantCommands(context) { command ->
            runCatching {
                Runtime.getRuntime().exec(arrayOf("su", "-c", command.joinToString(" ")))
                    .waitForSuccess(COMMAND_TIMEOUT_SECONDS)
            }.getOrDefault(false)
        }
    }

    private fun runGrantCommands(context: Context, runner: (Array<String>) -> Boolean): Boolean {
        val ranAnyCommand = appOpsForInstalledApps.fold(false) { anySucceeded, operation ->
            val operationSucceeded = grantCommandsForOperation(context, operation).any { command -> runner(command) }
            if (operation == APP_OP_MIUI_INSTALLED_APPS && operationSucceeded) {
                miuiInstalledAppsGrantedByShell = true
            }
            anySucceeded || operationSucceeded
        }
        if (ranAnyCommand) runner(arrayOf("appops", "write-settings"))
        return hasQueryAllPackages(context)
    }

    private fun grantCommandsForOperation(context: Context, operation: String): List<Array<String>> {
        val userId = AndroidProcess.myUid() / 100000
        return listOf(
            arrayOf("appops", "set", "--user", userId.toString(), context.packageName, operation, "allow"),
            arrayOf("/system/bin/appops", "set", "--user", userId.toString(), context.packageName, operation, "allow"),
            arrayOf("cmd", "appops", "set", "--user", userId.toString(), context.packageName, operation, "allow"),
            arrayOf("appops", "set", context.packageName, operation, "allow"),
            arrayOf("/system/bin/appops", "set", context.packageName, operation, "allow"),
            arrayOf("cmd", "appops", "set", context.packageName, operation, "allow"),
            arrayOf("appops", "set", "--uid", context.packageName, operation, "allow"),
            arrayOf("/system/bin/appops", "set", "--uid", context.packageName, operation, "allow"),
            arrayOf("cmd", "appops", "set", "--uid", context.packageName, operation, "allow")
        )
    }

    private fun runShizukuCommand(command: Array<String>): Boolean {
        return ShizukuProcessExecutor.run(command, COMMAND_TIMEOUT_SECONDS)
    }

    private fun isShizukuAvailable(): Boolean {
        return runCatching { Shizuku.pingBinder() }.getOrDefault(false)
    }
}

internal fun accessibilityComponentsEqual(left: String, right: String): Boolean {
    val normalizedLeft = normalizeAccessibilityComponent(left)
    val normalizedRight = normalizeAccessibilityComponent(right)
    return if (normalizedLeft != null && normalizedRight != null) {
        normalizedLeft == normalizedRight
    } else {
        left.trim().equals(right.trim(), ignoreCase = true)
    }
}

private fun normalizeAccessibilityComponent(value: String): String? {
    val trimmed = value.trim()
    val separator = trimmed.indexOf('/')
    if (separator <= 0 || separator >= trimmed.lastIndex) return null
    val packageName = trimmed.substring(0, separator)
    val className = trimmed.substring(separator + 1)
    val fullClassName = when {
        className.startsWith(".") -> packageName + className
        className.startsWith("$packageName.") -> className
        else -> className
    }
    return "${packageName.lowercase(Locale.ROOT)}/${fullClassName.lowercase(Locale.ROOT)}"
}