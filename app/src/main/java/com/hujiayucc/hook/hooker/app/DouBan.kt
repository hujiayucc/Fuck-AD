package com.hujiayucc.hook.hooker.app

import com.hujiayucc.hook.annotation.Run
import com.hujiayucc.hook.hooker.util.Hooker
import io.github.libxposed.api.XposedModuleInterface

@Run(
    appName = "豆瓣",
    packageName = "com.douban.frodo",
    action = "开屏广告",
    versions = [
        "7.105.1"
    ]
)
object DouBan : Hooker() {
    override fun XposedModuleInterface.PackageReadyParam.onPackageReady() {
        loadSdk(this, pangle = true, gdt = true)
        "com.douban.ad.h0".toClassOrNull()
            ?.method("run")
            ?.hook { replaceUnit {} }

        "com.douban.ad.g0".toClassOrNull()
            ?.method("run")
            ?.hook { replaceUnit {} }

        "com.douban.ad.k0".toClassOrNull()
            ?.uniqueMethodOrNull("d")
            ?.hook { replaceUnit {} }

        "com.douban.ad.AdView".toClassOrNull()
            ?.uniqueMethodOrNull("b")
            ?.hook { replaceUnit {} }

        "com.douban.ad.t".toClassOrNull()
            ?.method("onGlobalLayout")
            ?.hook { replaceUnit {} }

        $$"com.douban.frodo.splash.SplashAdNewRequestor$c".toClassOrNull()
            ?.method("handleMessage", android.os.Message::class.java)
            ?.hook { replaceUnit {} }
    }
}
