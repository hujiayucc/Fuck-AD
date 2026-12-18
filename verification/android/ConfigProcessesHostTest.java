package com.hujiayucc.hook.autoskip;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Process;
import com.hujiayucc.hook.data.Data;
import com.hujiayucc.hook.data.SdkHookerConfig;
import com.hujiayucc.hook.ui.dashboard.SessionProvider;
import org.json.JSONObject;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowApplication;
import org.robolectric.shadows.ShadowBinder;
import org.robolectric.util.ReflectionHelpers;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class)
public class ConfigProcessesHostTest {
    private Context context;
    private SharedPreferences main;
    private String oldProcess;
    private static final String PKG = "test.example";

    @Before public void start() {
        context = RuntimeEnvironment.getApplication();
        oldProcess = Application.getProcessName();
        ShadowApplication.setProcessName(context.getPackageName());
        ShadowBinder.setCallingUid(Process.myUid());
        ReflectionHelpers.setStaticField(Data.class, "cachedLocalPrefs", null);
        ReflectionHelpers.setStaticField(AutoSkipRuleStorage.class, "store", null);
        main = context.getSharedPreferences("config", 0);
    }

    @After public void end() {
        AccessFixture.clear();
        ShadowBinder.setCallingUid(Process.myUid());
        ShadowApplication.setProcessName(oldProcess);
        ReflectionHelpers.setStaticField(Data.class, "cachedLocalPrefs", null);
        ReflectionHelpers.setStaticField(AutoSkipRuleStorage.class, "store", null);
    }

    @Test public void skipSettingsMigrateOnceWithoutCredentialsOrLegacyLogs() {
        main.edit().putString("token", "test-session").putBoolean("autoSkipEnabled", true)
            .putString("autoSkipLocalRules", "[]").putLong("autoSkipRuleGeneration", 7L)
            .putString("autoSkipHitLogs", "[]").putString(SdkHookerConfig.PREF_KEY, "{}").commit();
        ShadowApplication.setProcessName(context.getPackageName() + ":autoskip");
        SharedPreferences skip = Data.INSTANCE.getPrefsBridge(context);
        assertNotSame(main, skip);
        assertTrue(skip.getBoolean("autoSkipEnabled", false));
        assertEquals(7, skip.getLong("autoSkipRuleGeneration", 0));
        assertEquals("[]", skip.getString("autoSkipLocalRules", null));
        assertFalse(skip.contains("token"));
        assertFalse(skip.contains(SdkHookerConfig.PREF_KEY));
        assertFalse(skip.contains("autoSkipHitLogs"));
        skip.edit().putBoolean("autoSkipEnabled", false).commit();
        main.edit().putString("token", "changed").commit();
        assertFalse(Data.INSTANCE.getPrefsBridge(context).getBoolean("autoSkipEnabled", true));
        assertTrue(main.getBoolean("autoSkipEnabled", false));
        assertEquals("changed", main.getString("token", null));
    }

    @Test public void sdkProviderChecksOwnerAndRejectsStaleData() throws Exception {
        AccessFixture.sponsor();
        SessionProvider provider = Robolectric.setupContentProvider(SessionProvider.class);
        main.edit().putString("token", "test-session").commit();
        Bundle original = provider.call("sdkConfig", null, null);
        assertEquals(1, original.size());
        assertEquals("{}", original.getString("sdkConfig"));
        SdkHookerConfig.INSTANCE.setEnabled(main, PKG, "gdt", false);
        Bundle expected = new Bundle();
        expected.putString("expected", SubscriptionsKt.sha256("{}"));
        assertThrows(IllegalStateException.class, () -> provider.call("sdkConfig", "{}", expected));
        assertFalse(SdkHookerConfig.INSTANCE.isEnabled(main, PKG, "gdt"));
        ShadowBinder.setCallingUid(38001);
        assertThrows(IllegalStateException.class, () -> provider.call("sdkConfig", null, null));
        assertThrows(IllegalStateException.class, () -> provider.call("sdkConfig", "{}", expected));
        assertThrows(IllegalStateException.class, () -> provider.call("clearLegacyHits", null, null));
    }

    /** The two provider calls switch process identities in the one Robolectric VM. */
    public static class MainProcess extends CallProvider {
        SessionProvider real;
        Runnable beforeWrite;
        @Override public Bundle call(String method, String arg, Bundle extras) {
            String current = Application.getProcessName();
            ShadowApplication.setProcessName(getContext().getPackageName());
            try {
                if (arg != null && beforeWrite != null) beforeWrite.run();
                return real.call(method, arg, extras);
            } finally {
                ShadowApplication.setProcessName(current);
            }
        }
    }

    @Test public void backupRoundTripPreservesSdkSettingsAndRollsBackOnConcurrentEdit() throws Exception {
        AccessFixture.sponsor();
        SessionProvider real = Robolectric.setupContentProvider(SessionProvider.class);
        MainProcess bridge = Robolectric.setupContentProvider(MainProcess.class, context.getPackageName() + ".session");
        bridge.real = real;
        main.edit().putString("token", "test-session").commit();
        SdkHookerConfig.INSTANCE.setEnabled(main, PKG, "gdt", false);
        ShadowApplication.setProcessName(context.getPackageName() + ":autoskip");
        ConfigVault vault = new ConfigVault(context);
        String original = vault.export();
        assertFalse(original.contains("test-session"));
        assertFalse(new JSONObject(original).getJSONObject("sdk").getJSONObject(PKG).getBoolean("gdt"));
        JSONObject changed = new JSONObject(original).put("sdk", new JSONObject());
        changed.getJSONObject("features").put("protected:" + PKG, true);
        PortableConfig next = new PortableConfig(changed, null);
        bridge.beforeWrite = () -> SdkHookerConfig.INSTANCE.setEnabled(main, PKG, "kw", false);
        assertThrows(IllegalStateException.class, () -> vault.restore(next, SubscriptionsKt.sha256(original)));
        assertFalse(context.getSharedPreferences("skip_features", 0).contains("protected:" + PKG));
        assertFalse(SdkHookerConfig.INSTANCE.isEnabled(main, PKG, "kw"));
        bridge.beforeWrite = null;
        String latest = vault.export();
        vault.restore(next, SubscriptionsKt.sha256(latest));
        assertTrue(SdkHookerConfig.INSTANCE.isEnabled(main, PKG, "gdt"));
        assertFalse(Data.INSTANCE.getPrefsBridge(context).contains(SdkHookerConfig.PREF_KEY));
        vault.restore(vault.previous(), SubscriptionsKt.sha256(vault.export()));
        assertFalse(SdkHookerConfig.INSTANCE.isEnabled(main, PKG, "kw"));
        assertFalse(SdkHookerConfig.INSTANCE.isEnabled(main, PKG, "gdt"));
        assertEquals("test-session", main.getString("token", null));
    }
}
