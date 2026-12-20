# Hooker Development Guide

**English** | [简体中文](CONTRIBUTING.zh_CN.md)


This guide is for Fuck AD contributors. It explains how to write Hookers for new apps or advertising SDKs. The content matches the current project structure and mainly covers these paths:

- `app/src/main/java/com/hujiayucc/hook/hooker/app/`: app-specific Hookers.
- `app/src/main/java/com/hujiayucc/hook/hooker/sdk/`: reusable advertising SDK Hookers.
- `app/src/main/java/com/hujiayucc/hook/hooker/util/Hooker.kt`: the Hooker base class and Hook DSL.
- `app/src/main/java/com/hujiayucc/hook/ModuleMain.kt`: the Hooker dispatch entry point.

## Build and verify

Use JDK 17, Android SDK 37 and Build Tools 36.0.0. Initialize the Android submodules, then run the unit tests and APK metadata check.

```sh
git submodule update --init author gkd
./gradlew -PhostTests :gkd-selector:jvmTest :app:testDebugUnitTest :author:testDebugUnitTest :app:verifyDebugXposedApk
```

Gradle generates `META-INF/xposed/scope.list` from [scopes.txt](app/src/main/xposed/scopes.txt). Keep the source list sorted and unique. For a host that needs a local AAPT2 binary, add `-Pandroid.aapt2FromMavenOverride=/absolute/path/to/aapt2` to the command.

Release packaging requires an untracked `keystore.properties` at the repository root with `storeFile`, `storePassword`, `keyAlias` and `keyPassword`. The keystore must exist. Missing configuration stops the build. Keep credentials and signing keys out of version control.

The official subscription uses the public key in [app/rule-public-key.txt](app/rule-public-key.txt) by default. The build checks the `FKAD_RULE_PUBLIC_KEY` Gradle property, then the environment variable of the same name, then the file, skipping blank overrides. Use a Base64-encoded X.509 DER public key (EC P-256 or RSA 2048–4096 bits). Keep the signing private key on the server. Distribute a new client build when rotating the public key.

## Runtime Model

`ModuleMain.onPackageReady()` runs when a target app process is ready:

1. It checks the signed authorization. If valid, it looks up app-specific Hookers using `HookerRegistry.create(packageName)`. Signed-out, expired and unavailable sessions leave the host running with its original behavior.
2. It runs built-in Hookers and app-specific Hookers.
3. If the package has no app-specific Hooker, it uses `SdkHookerResolver` to detect advertising SDK marker classes, then runs the matching SDK Hookers according to `SdkHookerConfig`.

Choose the target type before adding a new Hooker:

- For one specific app: place it under `hooker/app/` and register it in `HookerRegistry`.
- For a reusable advertising SDK: place it under `hooker/sdk/` and register it in `SdkHookerRegistry`.
- App Hookers can request individual SDKs through `loadSdk()`. All installations check `SdkHookerConfig`.

## Writing An App Hooker

### 1. Create The Hooker Object

Create a Kotlin object under `hooker/app/`, extend `Hooker`, and implement `onPackageReady()`:

```kotlin
package com.hujiayucc.hook.hooker.app

import com.hujiayucc.hook.annotation.Run
import com.hujiayucc.hook.hooker.util.Hooker
import io.github.libxposed.api.XposedModuleInterface

@Run(
    appName = "Example App",
    packageName = "com.example.app",
    action = "Splash ad",
    versions = ["1.0.0"]
)
object ExampleApp : Hooker() {
    override fun XposedModuleInterface.PackageReadyParam.onPackageReady() {
        "com.example.app.SplashActivity".toClassOrNull()
            ?.methodOrNull("showAd")
            ?.hook {
                replaceUnit()
            }
    }
}
```

Recommendations:

- Use the app name or a clear abbreviation as the `object` name.
- Use `@Run` to record the app name, package name, action, and verified versions.
- Prefer `toClassOrNull()` / `methodOrNull()` for unstable classes or methods, so missing targets do not crash the Hooker.
- Keep `onPackageReady()` focused on the current target only.

### 2. Register It In HookerRegistry

Add the package mapping to `appHookers` in `HookerRegistry.kt`:

```kotlin
"com.example.app" to listOf(ExampleApp)
```

If one package needs multiple Hookers, put them in the same list:

```kotlin
"com.example.app" to listOf(ExampleSplash, ExampleFeed)
```

After registration, `ModuleMain` automatically creates and runs these Hookers when that package loads.

## Writing A Packed App Hooker

Some apps use packers, protection, or multiple ClassLoaders. In that case, the default `param.classLoader` may not load the real business classes. Use `@RunJiaGu` for these apps:

```kotlin
import com.hujiayucc.hook.annotation.RunJiaGu

@RunJiaGu(
    appName = "Example Protected App",
    packageName = "com.example.protected",
    action = "Splash ad"
)
object ProtectedApp : Hooker() {
    override val jiaGuMarkerClasses = listOf(
        "com.example.protected.RealApplication",
        "com.bytedance.sdk.openadsdk.TTAdSdk"
    )

    override fun XposedModuleInterface.PackageReadyParam.onPackageReady() {
        if (!isMainProcess(this)) return

        "com.example.protected.ad.SplashAd".toClassOrNull()
            ?.methodOrNull("show")
            ?.hook {
                replaceUnit()
            }
    }
}
```

Notes for packed Hookers:

- `jiaGuMarkerClasses` is required. It verifies whether the real ClassLoader is available.
- Choose stable marker classes from the target app or SDK that represent loaded business Dex files.
- The `Hooker` base class already handles lifecycle probes, ClassLoader probes, and delayed retries. Do not add heavy polling in an App Hooker.
- If only the main process needs the hook, start with `if (!isMainProcess(this)) return` to reduce side effects.

## Writing An SDK Hooker

`SimpleSdkHooker` can observe SDK initialization, loading and display methods.

```kotlin
package com.hujiayucc.hook.hooker.sdk

import io.github.libxposed.api.XposedModuleInterface

object ExampleSdk : SimpleSdkHooker() {
    override fun XposedModuleInterface.PackageReadyParam.onPackageReady() {
        hookClassMethods(
            "com.example.ads.ExampleAdSdk",
            "initialize",
            "loadAd",
            "show"
        )
    }
}
```

`SimpleSdkHooker` provides:

- `hookClassMethods(className, vararg methodNames)`: hooks named methods when the class exists.
- `Class<*>.hookMethods(vararg names)`: hooks methods with matching names on a class.
- `Method.replaceWithDefault()` observes an invocation in `after` and logs the stage in debug mode. It keeps the original result and callbacks.

### Register The SDK Hooker

Add an entry to `SdkHookerRegistry.targets` with the SDK id, Hooker object and ordered marker classes. The first marker is core, the next two are strong, and the remaining markers are compatibility hints.

```kotlin
tieredTarget(
    id = SdkHookerConfig.EXAMPLE,
    name = "Example Ads",
    hooker = ExampleSdk,
    orderedMarkers = listOf(
        "com.example.ads.ExampleAdSdk",
        "com.example.ads.SplashAd",
        "com.example.ads.RewardAd"
    )
)
```

Also add the SDK id, display name, and component prefixes to `SdkHookerConfig.kt`:

```kotlin
const val EXAMPLE = "example"

val sdkNames = linkedMapOf(
    EXAMPLE to "Example Ads"
)

val sdkComponentPrefixes = linkedMapOf(
    EXAMPLE to listOf("com.example.ads.")
)
```

`SdkHookerResolver` assigns high confidence to a core hit or two strong hits, medium confidence to one strong hit and low confidence to at least two compatibility hits. A single compatibility hit is insufficient.

## Reusing SDK Hookers In An App Hooker

If a package already has an App Hooker, `ModuleMain` will not run the SDK fallback for that package. Load SDK Hookers explicitly inside the App Hooker:

```kotlin
override fun XposedModuleInterface.PackageReadyParam.onPackageReady() {
    loadSdk(this, pangle = true, gdt = true, kw = true)

    // App-specific ad logic
}
```

Available helpers:

- `loadSdk(this, pangle = true, gdt = true, kw = true)`: loads selected built-in SDK Hookers.
- The additional `mimo` and `smartDigiMkt` flags also default to `false`.

Use `SdkHookerRegistry.install(id, param, classLoader)` for other registered targets so manual loading respects per-app SDK switches.

## Common Hook DSL Patterns

The Hooker base class provides a `hook { ... }` DSL for `Method` and `Constructor`.

### Replace The Return Value

```kotlin
method.hook {
    replaceTo(false)
}
```

Use this for Boolean ad checks, switches, or display state methods.

### Replace Unit / void Methods

```kotlin
method.hook {
    replaceUnit()
}
```

Use this for `void` methods such as `show()`, `loadAd()`, and `init()`.

### Compute A Dynamic Return Value

```kotlin
method.hook {
    replace {
        val placementId = args.getOrNull(0) as? String
        placementId != "splash"
    }
}
```

Inside `replace {}`, you can read `args` and `thisObject`, then return the type expected by the target method.

### Run Logic Before The Original Method

```kotlin
method.hook {
    before {
        // Inspect args or record state.
    }
}
```

### Run Logic After The Original Method

```kotlin
method.hook {
    after {
        result = false
    }
}
```

`after {}` runs after the original method. It can read or override `result`.

### Access The Instance

```kotlin
method.hook {
    after {
        val view = instance<android.view.View>()
        if (view.isClickable) view.performClick()
    }
}
```

`instance<T>()` casts `thisObject` to the target type. Make sure the target method is not static before using it.

## Common Helpers

`Hooker.kt` provides these helpers:

- `"class.name".toClass()`: loads a class with the current ClassLoader and throws on failure.
- `"class.name".toClassOrNull()`: returns `null` when the class does not exist.
- `Class<*>.method(name, vararg parameterTypes)` requires an exact signature. Omitting the parameter types selects a zero-argument method.
- `uniqueMethodOrNull(name)` requires exactly one candidate when the descriptor is unknown. Ambiguous overloads are skipped.
- `Class<*>.methodOrNull(name, vararg parameterTypes)`: returns `null` if lookup fails.
- `Class<*>.methodExact(...)`: finds a method by exact parameter types.
- `Class<*>.methods(name)`: finds all declared methods with the given name.
- `Class<*>.cachedDeclaredMethods()` returns the declared methods of the class.
- `Array<Method>?.hook { ... }` / `List<Method>.hook { ... }`: batch hooks methods.
- `getField(obj, name)` / `setField(obj, name, value)`: accesses fields.
- `runMain { ... }` / `runMainDelayed(delay) { ... }`: runs UI work on the main thread.

## Guidelines

- Prefer precise hooks: use explicit class names, method names, parameters, and return types.
- Prefer null-safe lookup: use `toClassOrNull()` and `methodOrNull()` for unstable targets.
- Use `methods(name).hook { }` only after checking every overload of the specified name.
- Avoid duplicate installation: the base class already deduplicates with `installedHookKeys` and `completedHookerKeys`.
- Limit the process scope: use `isMainProcess(this)` when only the main process needs the hook.
- Do not break core app features: SDK methods may return defaults, but app business classes must be checked against login, payment, playback, downloads, and other normal flows.
- Keep verification metadata: fill `@Run` / `@RunJiaGu` with verified versions for maintainability.

## Debugging Tips

- `logHookDebug()` and `logHookError()` only output debug information when error logging is enabled in app settings.
- Use `logI()` for one-time success summaries. Avoid logging inside high-frequency methods.
- If a hook does not work, first check whether the package is in the LSPosed scope and whether the target app was restarted.
- If a class cannot be found, check the target app version, process name, ClassLoader, and whether the app is packed.
- If the SDK fallback does not run, check whether the package already has an App Hooker. Packages with App Hookers must call `loadSdk()` manually.
- If SDK detection is incorrect, check the ordering and specificity of `orderedMarkers`.

## Submission Checklist

Before submitting, check that:

- The new App Hooker is registered in `HookerRegistry.kt`.
- The new SDK Hooker is registered in `SdkHookerRegistry.kt`, and `SdkHookerConfig.kt` is updated.
- `@Run` / `@RunJiaGu` has the correct package name, app name, action, and version information.
- Packed Hookers define `jiaGuMarkerClasses`.
- Unstable classes and methods use `toClassOrNull()` / `methodOrNull()`.
- UI operations use `runMain {}` or are confirmed to already run on the main thread.
- Startup, ad skipping, and core app features have been verified on the actual target app version.
