package com.hujiayucc.hook.hooker.app

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.view.View
import androidx.core.view.isVisible
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.hujiayucc.hook.ModuleMain
import com.hujiayucc.hook.annotation.RunJiaGu
import com.hujiayucc.hook.hooker.util.AdCloseController
import com.hujiayucc.hook.hooker.util.AdViewScanner
import com.hujiayucc.hook.hooker.util.DexKitMethodCache
import com.hujiayucc.hook.hooker.util.Hooker
import dalvik.system.BaseDexClassLoader
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Method
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.enums.StringMatchType

@RunJiaGu(
    appName = "酷安",
    packageName = "com.coolapk.market",
    action = "禁用SDK, 信息流广告",
    versions = ["16.6.1"]
)
object CoolMarket : Hooker() {
    private const val QUERY_REPLY_BIND = "coolapk_reply_bind"
    override val jiaGuMarkerClasses = listOf(
        "com.coolapk.market.view.splash.SplashAdActivity",
        "com.coolapk.market.view.splash.SplashAdFragment",
        "com.coolapk.market.view.splash.SplashAdLoader",
        "com.coolapk.market.view.splash.CoolapkSplashView",
        "com.coolapk.market.view.splash.CountdownView",
        "hg5",
        "com.bytedance.sdk.openadsdk.TTAdSdk",
        "com.bytedance.sdk.openadsdk.TTInitializer",
        "com.bytedance.sdk.openadsdk.TTAdNative",
        "com.bytedance.sdk.openadsdk.TTAdManager",
        "com.bytedance.sdk.openadsdk.CSJSplashAd",
        "com.bytedance.sdk.openadsdk.c.a.a\$a",
        "com.bytedance.sdk.openadsdk.api.a\$c",
        "com.bytedance.sdk.openadsdk.c.a.a.b",
        "com.bytedance.sdk.openadsdk.core.AdSdkInitializerHolder",
        "com.kwad.components.ad.splashscreen.widget.SkipView",
        "com.kwad.components.ad.splashscreen.widget.CircleSkipView",
        "com.kwad.components.ad.splashscreen.widget.CloseCountDownView",
        "com.kwad.components.core.widget.KsAutoCloseView",
        "com.miui.zeus.mimo.sdk.ad.interstitial.view.InterstitialSkipCountDownView",
        "com.miui.zeus.mimo.sdk.ad.reward.view.RewardSkipCountDownView",
        "com.smartdigimkt.sdk.basead.ui.CloseImageView",
        "com.smartdigimkt.sdk.basead.ui.CloseFrameLayout",
        "com.smartdigimkt.sdk.basead.ui.CountDownCloseView",
        "com.smartdigimkt.sdk.basead.ui.CountDownView"
    )
    override fun XposedModuleInterface.PackageReadyParam.onPackageReady() {
        if (!isMainProcess(this)) return

        // 酷安自身开屏由 Activity/布局直接收敛；CountdownView 不触发广告动作入口。
        runPhase { loadSdk(this, pangle = true, kw = true, mimo = true, smartDigiMkt = true) }
        runPhase { hookActivityLifecycle() }
        runPhase { hookAdLayoutChanges() }
        runPhase { hookCoolapkSplash() }
        runPhase { hookFeedAdBinding() }
        runPhase { hookGenericEntityBinding() }
        runPhase { hookReplyAdBinding() }
        runPhase { hookReplyBindingWithDexKit(applicationInfo.sourceDir) }
        runPhase { hookReplyCloseView() }
    }

    private fun runPhase(block: () -> Unit) {
        runCatching(block)
    }


    private fun hookFeedAdBinding() {
        val cardClass = "com.coolapk.market.design.CoolapkCardView".toClassOrNull()
        if (cardClass == null) return
        val bindMethod = cardClass.cachedDeclaredMethods().singleOrNull { method ->
            method.name == "Ԩ" && method.parameterTypes.size == 2 &&
                RecyclerView.ViewHolder::class.java.isAssignableFrom(method.parameterTypes[0])
        } ?: cardClass.cachedDeclaredMethods().singleOrNull { method ->
            method.name == "Ԩ" && method.parameterTypes.size == 2 &&
                method.parameterTypes[1] == Any::class.java
        }
        if (bindMethod == null) return
        bindMethod.hook {
            after {
                val entity = args.getOrNull(1)
                val type = entity?.let { readStringProperty(it, "getEntityType") }
                val template = entity?.let { readStringProperty(it, "getEntityTemplate") }
                val hit = CoolMarketClassifier.isSponsorEntity(type, template)
                val holderItem = CoolMarketViews.readHolderItemView(args.getOrNull(0))
                val target = CoolMarketViews.resolveRecyclerItem(holderItem ?: (thisObject as? View)) ?: return@after
                if (hit) {
                    CoolMarketViews.collapseFeedItem(target)
                } else {
                    CoolMarketViews.restoreFeedItem(target)
                }
            }
        }
    }

    private fun hookGenericEntityBinding() {
        val genericClass = "hg5".toClassOrNull()
        if (genericClass == null) return
        val bindMethod = genericClass.cachedDeclaredMethods().singleOrNull { method ->
            method.name == "ވ" && method.parameterTypes.size == 1 &&
                method.parameterTypes[0] == Any::class.java &&
                method.returnType == Void.TYPE
        }
        if (bindMethod == null) return
        bindMethod.hook {
            after {
                val entity = args.firstOrNull()
                val type = entity?.let { readStringProperty(it, "getEntityType") }
                val template = entity?.let { readStringProperty(it, "getEntityTemplate") }
                val hit = CoolMarketClassifier.isSponsorEntity(type, template)
                val holderItem = CoolMarketViews.readHolderItemView(thisObject)
                val itemView = CoolMarketViews.resolveRecyclerItem(holderItem)
                if (itemView != null) {
                    if (hit) {
                        CoolMarketViews.collapseFeedItem(itemView)
                    } else {
                        CoolMarketViews.restoreFeedItem(itemView)
                    }
                }
            }
        }
    }

    private val replyBindingMethods = Collections.synchronizedSet(mutableSetOf<String>())

    private fun hookReplyAdBinding() {
        val replyHolderClass = "du9".toClassOrNull()
        if (replyHolderClass == null) return
        val bindMethod = replyHolderClass.cachedDeclaredMethods().singleOrNull { method ->
            method.parameterTypes.size == 1 &&
                method.parameterTypes[0].name == "com.coolapk.market.model.FeedReply" &&
                method.returnType == Void.TYPE
        }
        if (bindMethod == null) return
        installReplyBindingHook(bindMethod)
    }

    private fun installReplyBindingHook(method: Method) {
        if (!replyBindingMethods.add(method.toGenericString())) return
        method.hook {
            after {
                handleReplyBinding(
                    reply = args.firstOrNull(),
                    holder = thisObject
                )
            }
        }
    }

    private fun handleReplyBinding(reply: Any?, holder: Any?) {
        if (reply == null) return
        val type = readStringProperty(reply, "getEntityType")
        val flag = readStringProperty(reply, "getExtraFlag")
        val id = readStringProperty(reply, "getId")
        val extra = readObjectProperty(reply, "getExtraData")
        val sponsorType = extra?.let { readStringProperty(it, "getSponsorType") }
        val hit = CoolMarketClassifier.isReplyAd(type, flag, id, sponsorType, extra)
        val itemView = CoolMarketViews.resolveRecyclerItem(CoolMarketViews.readHolderItemView(holder))
        if (itemView != null) {
            if (hit) {
                CoolMarketViews.collapseFeedItem(itemView)
            } else {
                CoolMarketViews.restoreFeedItem(itemView)
            }
        }
    }

    private fun hookReplyBindingWithDexKit(apkPath: String) {
        val targetLoader = classLoader ?: return
        val cached = DexKitMethodCache.get(
            ModuleMain.prefs,
            packageName = "com.coolapk.market",
            apkPath = apkPath,
            queryId = QUERY_REPLY_BIND,
            classLoader = targetLoader
        )
        if (cached != null) {
            installReplyBindingHook(cached)
            return
        }
        if (!ModuleMain.ensureDexKitLoaded()) return
        runCatching {
            DexKitBridge.create(targetLoader, true).use { bridge ->
                val candidates = bridge.findMethod {
                    matcher {
                        paramCount(1)
                        addParamType("com.coolapk.market.model.FeedReply", StringMatchType.Equals)
                    }
                }
                val methods = candidates.filter { data -> data.returnTypeName == "void" || data.returnTypeName == "V" }
                val candidateData = methods.singleOrNull { data ->
                    data.declaredClassName == "du9" && data.methodName == "ޝ"
                } ?: methods.singleOrNull(::isViewHolderMethodData)
                val candidate = candidateData?.let { data ->
                    runCatching { data.getMethodInstance(targetLoader) }.getOrNull()
                }
                if (candidate != null) {
                    runCatching {
                        DexKitMethodCache.put(
                            ModuleMain.prefs,
                            "com.coolapk.market",
                            apkPath,
                            QUERY_REPLY_BIND,
                            candidate
                        )
                    }
                    runCatching { installReplyBindingHook(candidate) }
                }
            }
        }
    }

    private fun isViewHolderMethodData(data: org.luckypray.dexkit.result.MethodData): Boolean {
        return runCatching {
            var current = data.declaredClass?.getInstance(classLoader ?: return@runCatching false)
            repeat(8) {
                if (current == RecyclerView.ViewHolder::class.java) return@runCatching true
                current = current?.superclass
            }
            false
        }.getOrDefault(false)
    }
    private fun hookReplyCloseView() {
        View::class.java.method("onAttachedToWindow").hook {
            after {
                val view = instance<View>()
                if (!CoolMarketViews.isFeedDetailView(view)) return@after
                CoolMarketViews.scheduleReplyCloseIfMatch(view)
                listOf(180L, 500L, 1_000L).forEach { delay ->
                    runMainDelayed(delay) {
                        CoolMarketViews.scheduleReplyCloseIfMatch(view)
                    }
                }
            }
        }
        View::class.java.method("setVisibility", Int::class.javaPrimitiveType!!).hook {
            after {
                val view = instance<View>()
                if (view.isVisible && CoolMarketViews.isFeedDetailView(view)) {
                    CoolMarketViews.scheduleReplyCloseIfMatch(view)
                }
            }
        }
        View::class.java.method("setOnClickListener", View.OnClickListener::class.java).hook {
            after {
                val view = instance<View>()
                if (CoolMarketViews.isFeedDetailView(view)) CoolMarketViews.scheduleReplyCloseIfMatch(view)
            }
        }
        // 详情页根扫描已合并到 hookActivityLifecycle()，此处只保留 View 时序入口。
    }

    private fun readStringProperty(value: Any, methodName: String): String? {
        return readObjectProperty(value, methodName) as? String
    }

    private fun readObjectProperty(value: Any, methodName: String): Any? {
        return runCatching {
            value.javaClass.getMethod(methodName).invoke(value)
        }.getOrNull()
    }

    private fun hookActivityLifecycle() {
        // 目标 Activity 会覆写 onResume；Instrumentation 入口可覆盖所有恢复路径。
        Instrumentation::class.java.method("callActivityOnResume", Activity::class.java).hook {
            after {
                (args.firstOrNull() as? Activity)?.let { activity ->
                    handleActivityResumed(activity, "instrumentation-resume")
                }
            }
        }
        Activity::class.java.method("onResume").hook {
            after {
                handleActivityResumed(instance<Activity>(), "activity-resume")
            }
        }
        Activity::class.java.method("onWindowFocusChanged", Boolean::class.javaPrimitiveType!!).hook {
            after {
                if (args.firstOrNull() == true) {
                    scheduleReplyCloseScan(instance<Activity>())
                }
            }
        }
    }

    private fun handleActivityResumed(activity: Activity, source: String) {
        if (activity.javaClass.name.contains("SplashAdActivity")) {
            AdViewScanner.scheduleActivity(activity, source)
            runMainDelayed(260L) {
                AdViewScanner.scheduleActivity(activity, "splash-observe")
            }
        }
        scheduleReplyCloseScan(activity)
    }

    private fun scheduleReplyCloseScan(activity: Activity) {
        if (!activity.javaClass.name.contains("FeedDetailActivity")) return
        val root = runCatching { activity.window?.decorView }.getOrNull() ?: return
        listOf(120L, 400L, 900L, 1_800L, 3_000L).forEach { delay ->
            runMainDelayed(delay) {
                CoolMarketViews.scanReplyCloseViews(root)
            }
        }
    }

    private fun hookAdLayoutChanges() {
        ViewGroup::class.java.methods("addView").hook {
            after {
                val added = args.firstOrNull() as? View ?: return@after
                if (CoolMarketViews.isCollectionSelectView(added)) return@after
                if (CoolMarketViews.isAdRelatedView(added)) {
                    AdViewScanner.scheduleView(added, "add-view")
                }
            }
        }
        View::class.java.method("setVisibility", Int::class.javaPrimitiveType!!).hook {
            after {
                val view = instance<View>()
                if (CoolMarketViews.isCollectionSelectView(view)) return@after
                if (view.isVisible && CoolMarketViews.isAdRelatedView(view)) {
                    AdViewScanner.scheduleView(view, "visibility")
                }
            }
        }
        View::class.java.method("setOnClickListener", View.OnClickListener::class.java).hook {
            after {
                val view = instance<View>()
                if (CoolMarketViews.isCollectionSelectView(view)) return@after
                if (AdViewScanner.isKnownCloseCandidate(view)) {
                    AdCloseController.schedule(view, "coolapk-close-listener", 80L)
                }
            }
        }
    }

    private fun hookCoolapkSplash() {
        "com.coolapk.market.view.splash.SplashAdFragment".toClassOrNull()
            ?.cachedDeclaredMethods()
            ?.filter { it.name in setOf("onCreateView", "onViewCreated", "onResume") }
            ?.forEach { method ->
                method.hook {
                    after {
                        (result as? View)?.let { root ->
                            AdViewScanner.schedule(root, "coolapk-splash-fragment")
                        }
                    }
                }
            }
        "com.coolapk.market.view.splash.CoolapkSplashView".toClassOrNull()
            ?.uniqueMethodOrNull("setupSkipView")
            ?.hook {
                after {
                    (instance as? View)?.visibility = View.GONE
                }
            }
    }
}
