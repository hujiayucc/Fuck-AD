package com.hujiayucc.hook.autoskip

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.enums.StringMatchType
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class DependencyUpgradeDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Before fun requireIsolatedBuild() {
        assumeTrue(context.packageName == "com.hujiayucc.hook.verification")
    }

    @Test fun dexKitLoadsAndResolvesAMethodInTheTestedApk() {
        System.loadLibrary("dexkit")
        val loader = context.classLoader
        val event = ActivityLedger.Event::class.java
        val queries = ActivityLedger.Queries::class.java
        DexKitBridge.create(loader, true).use { bridge ->
            val method = bridge.findMethod {
                matcher {
                    paramCount(1)
                    addParamType(event.name, StringMatchType.Equals)
                }
            }.single { it.declaredClassName == queries.name && it.methodName == "add" }
            assertEquals(queries.getDeclaredMethod("add", event), method.getMethodInstance(loader))
        }
    }

    @Test fun reschedulingKeepsTheExistingMaintenanceJob() {
        val manager = WorkManager.getInstance(context)
        fun activeJob() = manager.getWorkInfosForUniqueWork("fkad.maintenance")
            .get(10, TimeUnit.SECONDS).single { !it.state.isFinished }

        val scheduledAtStartup = activeJob()
        DailySkipWorker.schedule(context)
        assertEquals(scheduledAtStartup.id, activeJob().id)
    }
}
