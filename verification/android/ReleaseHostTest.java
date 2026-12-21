package com.hujiayucc.hook.autoskip;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.os.Looper;
import android.content.SharedPreferences;
import androidx.room.Room;
import com.hujiayucc.hook.data.Data;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.InetSocketAddress;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.util.ReflectionHelpers;
import static org.robolectric.Shadows.shadowOf;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class)
public class ReleaseHostTest {
    Context c;
    @Before public void start() {
        c=RuntimeEnvironment.getApplication();
        ReflectionHelpers.setStaticField(Data.class,"cachedLocalPrefs",null);
        ReflectionHelpers.setStaticField(AutoSkipRuleStorage.class,"store",null);
        Data.INSTANCE.invalidateRemote();
    }
    @org.junit.After public void resetAccess() { AccessFixture.clear(); }
    @Test public void newActivitiesOpen() throws Exception {
        for(String page : new String[]{"privacy","backup","subscriptions","app","logs"}) {
            Intent intent=new Intent(c,ControlCenterActivity.class).putExtra("page",page).putExtra("pkg","sample.app");
            try(ActivityController<ControlCenterActivity> a = Robolectric.buildActivity(ControlCenterActivity.class,intent)) {
                a.create().start().resume().visible();
                Thread.sleep(180);
                shadowOf(Looper.getMainLooper()).idleFor(200,TimeUnit.MILLISECONDS);
                assertFalse(page,a.get().isFinishing());
                assertNotNull(a.get().getSupportActionBar());
            }
        }
    }
    @Test public void roomOpensExistingVersionOneLedgerWithoutLosingRows() {
        String name = "upgrade-ledger.db";
        // Reproduce the schema and identity written by the Room 2.7.0 generated delegate.
        try (var db = c.openOrCreateDatabase(name, Context.MODE_PRIVATE, null)) {
            db.execSQL("CREATE TABLE events (`key` TEXT NOT NULL PRIMARY KEY, time INTEGER NOT NULL, body TEXT NOT NULL)");
            db.execSQL("CREATE INDEX index_events_time ON events(time)");
            db.execSQL("CREATE TABLE totals (day INTEGER NOT NULL, app TEXT NOT NULL, kind INTEGER NOT NULL, " +
                    "count INTEGER NOT NULL, PRIMARY KEY (day, app, kind))");
            db.execSQL("CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)");
            db.execSQL("INSERT INTO room_master_table VALUES(42, '8a3db3fe6dd9058c3d2d828e17e8d4b1')");
            db.execSQL("INSERT INTO events VALUES('event', 100, 'legacy')");
            db.execSQL("INSERT INTO totals VALUES(1, 'sample.app', 0, 4)");
            db.setVersion(1);
        }
        ActivityLedger ledger = Room.databaseBuilder(c, ActivityLedger.class, name)
                .allowMainThreadQueries().build();
        try {
            ActivityLedger.Queries queries = ledger.queries();
            assertEquals(java.util.List.of("legacy"), queries.recent(0, 10));
            assertEquals(4L, queries.total(0));
            queries.increment(1, "sample.app", 0);
            assertEquals(5L, queries.total(0));
        } finally {
            ledger.close();
            c.deleteDatabase(name);
        }
    }

    @Test public void migrateLogRecordCountAndClear() throws Exception {
        ExecutorService e=Executors.newSingleThreadExecutor();
        try {
            e.submit(() -> {
                AutoSkipHitLogStore logs=AutoSkipHitLogStore.INSTANCE;
                long now=System.currentTimeMillis();
                AutoSkipHitLog hit=new AutoSkipHitLog(now,"sample.app","Screen","rule","name","click",1,2,"ok; verified: target disappeared");
                SharedPreferences bridge=c.getSharedPreferences("config",0);
                bridge.edit().putString("autoSkipHitLogs",new JSONArray().put(hit.toJson()).toString()).commit();
                assertEquals(1,logs.hitLogs(c).size());
                assertEquals(1,logs.hitLogs(c).size());
                assertFalse(bridge.contains("autoSkipHitLogs"));
                logs.recordHit(c,hit);
                logs.module(c,"sample.app");
                for(int i=0;i<60 && logs.summary(c).getLong("moduleTotal")==0;i++) Thread.sleep(50);
                assertEquals(1L,logs.summary(c).getLong("total"));
                assertEquals(1L,logs.summary(c).getLong("moduleToday"));
                assertEquals(2,logs.hitLogs(c).size());
                logs.clear(c,true);
                assertEquals(0L,logs.summary(c).getLong("total"));
                assertEquals(0,logs.hitLogs(c).size());
                return null;
            }).get(30,TimeUnit.SECONDS);
        } finally {e.shutdownNow();}
    }
    @Test public void configRoundTripSnapshotAndCredentialExclusion() throws Exception {
        AccessFixture.sponsor();
        ConfigVault vault=new ConfigVault(c);
        SharedPreferences prefs=c.getSharedPreferences("config",0);
        prefs.edit().putString("token","DO-NOT-COPY").putBoolean("autoSkipUseRootInput",true)
            .putString("autoSkipEnabledPackages","[\"sample.app\"]").commit();
        SharedPreferences flags=c.getSharedPreferences("skip_features",0);
        flags.edit().putBoolean("protected:sample.app",true).commit();
        AutoSkipRuleRepository repo=new AutoSkipRuleRepository(c);
        repo.addSource("https://demo.test/rules.json?signature=DO-NOT-COPY");
        repo.addSource("https://demo.test/rules.json");
        String original=vault.export();
        assertFalse(original.contains("DO-NOT-COPY"));
        assertFalse(original.contains("autoSkipUseRootInput"));
        JSONObject changed=new JSONObject(original).put("feeds",new JSONArray()).put("features",new JSONObject());
        PortableConfig next=new PortableConfig(changed,null);
        try { vault.restore(next,"stale"); fail("stale import"); } catch(IllegalStateException ok) {}
        vault.restore(next,SubscriptionsKt.sha256(original));
        assertEquals(1,repo.sources().size());
        assertFalse(flags.contains("protected:sample.app"));
        assertEquals("DO-NOT-COPY",prefs.getString("token",""));
        vault.restore(vault.previous(),SubscriptionsKt.sha256(vault.export()));
        assertEquals(2,repo.sources().size());
        assertTrue(flags.getBoolean("protected:sample.app",false));
        assertEquals(original,vault.export());
    }
    @Test public void stagedSourceHistoryRollbackAndConcurrentEdits() throws Exception {
        AccessFixture.sponsor();
        ServerSocket server=new ServerSocket();
        server.bind(new InetSocketAddress("127.0.0.1",0));
        AtomicReference<String> response=new AtomicReference<>(namedFeed("Original feed", "new"));
        Thread listener=new Thread(() -> {
            while(!server.isClosed()) try(Socket client=server.accept()) {
                java.io.BufferedReader request = new java.io.BufferedReader(new java.io.InputStreamReader(client.getInputStream()));
                while (true) { String line=request.readLine(); if(line==null || line.isEmpty()) break; }
                byte[] body=response.get().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                client.getOutputStream().write(("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: application/json5\r\nContent-Length: "+body.length+"\r\n\r\n").getBytes());
                client.getOutputStream().write(body);
            } catch(java.io.IOException stop) { break; }
        });
        listener.setDaemon(true);
        listener.start();
        try {
            String url="http://127.0.0.1:"+server.getLocalPort()+"/rules.json5";
            AutoSkipRuleRepository repo=new AutoSkipRuleRepository(c);
            AutoSkipRuleRepository.PreparedUpdate preview=repo.prepareNew$app(url);
            assertTrue(preview.getResult().getDetails(),preview.getResult().getSuccess());
            assertTrue(repo.sources().isEmpty());
            assertTrue(preview.getApplyUpdate().invoke().getSuccess());
            assertEquals("Original feed",repo.sources().get(0).getName());
            String id=repo.sources().get(0).getId();
            repo.setSourceEnabled(id,false);
            repo.prepareNew$app(url);
            assertFalse(repo.sources().get(0).getEnabled());
            repo.setSourceEnabled(id,true);
            for(int i=0;i<6;i++) {
                response.set(namedFeed("  Renamed\\nfeed  ", "r"+i));
                assertTrue(repo.prepare$app(id).getApplyUpdate().invoke().getSuccess());
            }
            assertEquals("Renamed feed",repo.sources().get(0).getName());
            response.set("{name:'Rejected feed',rules:[]}");
            assertFalse(repo.prepare$app(id).getApplyUpdate().invoke().getSuccess());
            assertEquals("Renamed feed",repo.sources().get(0).getName());
            RuleHistory h=new RuleHistory(c,id);
            assertEquals(5,h.versions().size());
            response.set(namedFeed("Stale feed", "r5"));
            AutoSkipRuleRepository.PreparedUpdate stale=repo.prepare$app(id);
            repo.rollback$app(id,h.versions().get(0));
            assertFalse(stale.getApplyUpdate().invoke().getSuccess());
            assertEquals("r4",AutoSkipRuleStorage.INSTANCE.get(c).read().getSubscriptions().get(id).get(0).getName());
            assertFalse(c.getSharedPreferences("skip_features",0).getBoolean("auto:"+id,true));
            ReflectionHelpers.setStaticField(AutoSkipRuleStorage.class,"store",null);
            assertEquals("Renamed feed",new AutoSkipRuleRepository(c).sources().get(0).getName());
        } finally { server.close(); }
    }

    private static String namedFeed(String name, String ruleName) {
        return "{/* JSON5 */ data:{name:'"+name+"',rules:[{id:'rule',name:'"+ruleName+
                "',packageName:'sample.app',match:{text:['Skip',]},},],},}";
    }
}
