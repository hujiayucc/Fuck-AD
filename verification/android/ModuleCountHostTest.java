package com.hujiayucc.hook.autoskip;

import android.app.Application;
import android.content.Context;
import android.content.pm.ProviderInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.os.RemoteException;
import com.hujiayucc.hook.application.XYApplication;
import com.hujiayucc.hook.data.Data;
import com.hujiayucc.hook.ui.dashboard.SessionProvider;
import io.github.libxposed.service.XposedService;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowApplication;
import org.robolectric.shadows.ShadowBinder;
import org.robolectric.util.ReflectionHelpers;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class)
public class ModuleCountHostTest {
    private static final String APP = "sample.app";
    private static final int UID = 38001;
    private Context context;

    @Before public void setUp() throws Exception {
        context = RuntimeEnvironment.getApplication();
        resetProcessState();
    }

    // Robolectric can reuse the Android 15 sandbox across test classes, unlike real process restarts.
    @After public void resetProcessState() throws Exception {
        ShadowBinder.setCallingUid(Process.myUid());
        flushWriter();
        ActivityLedger db = ReflectionHelpers.getStaticField(AutoSkipHitLogStore.class, "database");
        if (db != null) db.close();
        ReflectionHelpers.setStaticField(AutoSkipHitLogStore.class, "database", null);
        ReflectionHelpers.setStaticField(XYApplication.class, "mService", null);
        ReflectionHelpers.setStaticField(Data.class, "cachedLocalPrefs", null);
        Data.INSTANCE.invalidateRemote();
    }

    private static XposedService service(boolean dead) throws Exception {
        Class<?> api = Class.forName("io.github.libxposed.service.IXposedService");
        Object binder = Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[]{api},
            (proxy, method, args) -> {
                if (!method.getName().equals("getScope")) throw new AssertionError(method.getName());
                if (dead) throw new RemoteException("disconnected");
                return List.of(APP);
            });
        var constructor = XposedService.class.getDeclaredConstructor(api);
        constructor.setAccessible(true);
        return constructor.newInstance(binder);
    }

    @Test public void privateScopeLookupReturnsOnlyMembershipAndFailsClosed() throws Exception {
        SessionProvider main = Robolectric.setupContentProvider(SessionProvider.class);
        ProviderInfo info = context.getPackageManager().resolveContentProvider(context.getPackageName() + ".session", 0);
        assertFalse(info.exported);
        assertEquals(context.getPackageName(), info.processName);
        assertEquals(context.getPackageManager().resolveContentProvider(
            context.getPackageName() + ".XposedService", 0).processName, info.processName);
        context.getSharedPreferences("config", 0).edit().putString("token", "local-test").commit();
        String process = Application.getProcessName();
        try {
            ShadowApplication.setProcessName(context.getPackageName());
            assertNull(main.call("session", null, null).getString("token"));
        } finally {
            ShadowApplication.setProcessName(process);
        }
        assertFalse(main.call("inScope", APP, null).getBoolean("allowed"));
        ReflectionHelpers.setStaticField(XYApplication.class, "mService", service(false));
        Bundle valid = main.call("inScope", APP, null);
        assertTrue(valid.getBoolean("allowed"));
        assertEquals(1, valid.size());
        assertFalse(main.call("inScope", APP, new Bundle()).getBoolean("allowed"));
        assertFalse(main.call("inScope", null, null).getBoolean("allowed"));
        assertFalse(main.call("inScope", "other.app", null).getBoolean("allowed"));
        ReflectionHelpers.setStaticField(XYApplication.class, "mService", service(true));
        assertFalse(main.call("inScope", APP, null).getBoolean("allowed"));
        ShadowBinder.setCallingUid(UID);
        assertThrows(IllegalStateException.class, () -> main.call("inScope", APP, null));
        assertThrows(IllegalStateException.class, () -> main.call("session", null, null));
    }

    /** Simulates the main process while the skip process has no local XposedService. */
    public static class ScopeStub extends CallProvider {
        int requests;
        boolean fail;
        @Override public Bundle call(String method, String arg, Bundle extras) {
            requests++;
            if (fail) throw new IllegalStateException("private provider unavailable");
            if (!"inScope".equals(method) || extras != null) return null;
            Bundle response = new Bundle();
            response.putBoolean("allowed", APP.equals(arg));
            return response;
        }
    }

    private void flushWriter() throws Exception {
        ThreadPoolExecutor writer = ReflectionHelpers.getStaticField(AutoSkipHitLogStore.class, "writer");
        writer.submit(() -> {}).get(10, TimeUnit.SECONDS);
    }

    private JSONObject counts() throws Exception {
        AutoSkipHitLogStore store = AutoSkipHitLogStore.INSTANCE;
        flushWriter();
        ExecutorService reader = Executors.newSingleThreadExecutor();
        try {
            return reader.submit(() -> store.summary(context)).get(10, TimeUnit.SECONDS);
        } finally { reader.shutdownNow(); }
    }

    private void caller(ModuleCountProvider provider, int uid, String caller, String... packages) {
        shadowOf(context.getPackageManager()).setPackagesForUid(uid, packages);
        ShadowBinder.setCallingUid(uid);
        shadowOf(provider).setCallingPackage(caller);
    }

    @Test public void counterConsultsMainProcessAndOnlyCountsValidScopedCallers() throws Exception {
        ScopeStub scope = Robolectric.setupContentProvider(ScopeStub.class, context.getPackageName() + ".session");
        ModuleCountProvider provider = Robolectric.setupContentProvider(ModuleCountProvider.class);
        assertEquals(context.getPackageName() + ":autoskip",
            context.getPackageManager().resolveContentProvider(context.getPackageName() + ".counter", 0).processName);
        caller(provider, UID, APP, APP);
        assertNull(provider.call("dismissed", APP, null));
        assertNull(provider.call("dismissed", null, new Bundle()));
        assertNull(provider.call("summary", null, null));
        assertEquals(0, scope.requests);
        assertNull(provider.call("dismissed", null, null));
        assertNull(provider.call("dismissed", null, null));
        assertEquals(UID, Binder.getCallingUid());
        assertEquals(1, scope.requests);
        assertEquals(1, counts().getLong("moduleTotal"));

        caller(provider, UID + 1, APP, APP, "shared.app");
        assertNull(provider.call("dismissed", null, null));
        caller(provider, UID + 2, "other.app", APP);
        assertNull(provider.call("dismissed", null, null));
        caller(provider, UID + 3, context.getPackageName(), context.getPackageName());
        assertNull(provider.call("dismissed", null, null));
        assertEquals(1, scope.requests);
        caller(provider, UID + 4, "other.app", "other.app");
        assertNull(provider.call("dismissed", null, null));
        assertEquals(2, scope.requests);
        scope.fail = true;
        caller(provider, UID + 6, APP, APP);
        assertNull(provider.call("dismissed", null, null));
        assertEquals(UID + 6, Binder.getCallingUid());
        assertEquals(3, scope.requests);
        scope.fail = false;
        context.getSharedPreferences("skip_features", 0).edit().putBoolean("stats", false).commit();
        caller(provider, UID + 5, APP, APP);
        assertNull(provider.call("dismissed", null, null));
        assertEquals(3, scope.requests);
        assertEquals(1, counts().getLong("moduleTotal"));
    }
}
