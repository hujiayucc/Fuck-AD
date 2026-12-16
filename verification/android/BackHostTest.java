package com.hujiayucc.hook.ui.activity;
import android.app.Application;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.view.ContextThemeWrapper;
import android.view.MenuItem;
import android.view.View;
import android.os.Looper;
import androidx.activity.BackEventCompat;
import androidx.activity.OnBackPressedDispatcher;
import androidx.appcompat.widget.Toolbar;
import com.hujiayucc.hook.R;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.android.controller.ActivityController;
import static org.robolectric.Shadows.shadowOf;
import static org.junit.Assert.*;
import java.util.concurrent.TimeUnit;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {34, 35}, application = Application.class)
public class BackHostTest {
    private ActivityController<AppInfoActivity> controller;
    private AppInfoActivity start(boolean root) {
        controller = Robolectric.buildActivity(AppInfoActivity.class);
        AppInfoActivity screen = controller.get();
        shadowOf(screen).setIsTaskRoot(root);
        controller.create().start().resume().visible().windowFocusChanged(true);
        drain();
        android.content.res.TypedArray attrs=screen.obtainStyledAttributes(new int[]{android.R.attr.windowIsTranslucent,android.R.attr.windowBackground});
        assertEquals(!root, attrs.getBoolean(0,true));
        if (root) assertEquals(255,attrs.getColor(1,0)>>>24);
        attrs.recycle();
        return screen;
    }
    @After public void close() {
        if(controller!=null) controller.close();
    }
    private void drain() {
        shadowOf(Looper.getMainLooper()).idleFor(750, TimeUnit.MILLISECONDS);
    }
    private MenuItem getSearch(AppInfoActivity screen) {
        Toolbar t = screen.findViewById(R.id.toolbar);
        if(t.getMenu().findItem(R.id.action_search)==null) screen.onCreateOptionsMenu(t.getMenu());
        return t.getMenu().findItem(R.id.action_search);
    }
    private void gesture(OnBackPressedDispatcher dispatcher, int edge) {
        float x = 0f;
        dispatcher.dispatchOnBackStarted(new BackEventCompat(x, 100f, 0.05f, edge));
        dispatcher.dispatchOnBackProgressed(new BackEventCompat(x, 100f, 0.55f, edge));
    }
    @Test public void opaqueLauncher() throws Exception {
        Context c = RuntimeEnvironment.getApplication();
        int theme=c.getPackageManager().getActivityInfo(new ComponentName(c,MainActivity.class),0).getThemeResource();
        android.content.res.TypedArray a = new ContextThemeWrapper(c,theme).obtainStyledAttributes(new int[]{android.R.attr.windowIsTranslucent,android.R.attr.windowBackground});
        assertFalse(a.getBoolean(0,true));
        assertEquals(255,a.getColor(1,0)>>>24);
        a.recycle();
    }
    @Test @Config(qualifiers="night") public void opaqueLauncherNight() throws Exception {
        opaqueLauncher();
    }
    @Test public void launcherHasNoActiveCallback() {
        try (ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class)) {
            MainActivity m=c.get();
            shadowOf(m).setIsTaskRoot(true);
            c.create().start().resume().visible();
            assertFalse(m.getOnBackPressedDispatcher().hasEnabledCallbacks());
            assertFalse(m.isFinishing());
        }
    }
    @Test public void rootDelegatesToSystem() {
        AppInfoActivity a = start(true);
        assertTrue(a.isTaskRoot());
        assertFalse(a.getOnBackPressedDispatcher().hasEnabledCallbacks());
        controller.pause().stop().restart().start().resume().visible();
        drain();
        assertFalse(a.getOnBackPressedDispatcher().hasEnabledCallbacks());
    }
    @Test public void searchCancelCollapseAndMenuRecreate() {
        AppInfoActivity a = start(true);
        OnBackPressedDispatcher d = a.getOnBackPressedDispatcher();
        MenuItem item = getSearch(a);
        assertTrue(item.expandActionView());
        assertTrue(d.hasEnabledCallbacks());
        gesture(d, BackEventCompat.EDGE_LEFT);
        assertEquals(0f,a.findViewById(R.id.main).getTranslationX(),0);
        d.dispatchOnBackCancelled();
        assertTrue(item.isActionViewExpanded());
        d.onBackPressed();
        assertFalse(item.isActionViewExpanded());
        assertFalse(a.isFinishing());
        assertFalse(d.hasEnabledCallbacks());
        assertTrue(item.expandActionView());
        a.invalidateOptionsMenu();
        drain();
        MenuItem replacement = getSearch(a);
        if (replacement.isActionViewExpanded()) replacement.collapseActionView();
        assertFalse(d.hasEnabledCallbacks());
    }
    @Test public void childQuickReverse() {
        AppInfoActivity a=start(false);
        OnBackPressedDispatcher d=a.getOnBackPressedDispatcher();
        View page=a.findViewById(R.id.main);
        boolean clip=page.getClipToOutline();
        float elevation=page.getElevation();
        gesture(d,BackEventCompat.EDGE_RIGHT);
        d.dispatchOnBackCancelled();
        gesture(d,BackEventCompat.EDGE_LEFT);
        drain();
        assertTrue(page.getTranslationX()>0f);
        d.dispatchOnBackCancelled();
        drain();
        assertEquals(0f,page.getTranslationX(),0);
        assertEquals(clip,page.getClipToOutline());
        assertEquals(elevation,page.getElevation(),0);
        assertFalse(a.isFinishing());
    }
    @Test public void childButtonCommit() {
        AppInfoActivity a=start(false);
        a.getOnBackPressedDispatcher().onBackPressed();
        drain();
        assertTrue(a.isFinishing());
    }
    @Test public void childSwipeCancelAndCommit() {
        AppInfoActivity a = start(false);
        View page=a.findViewById(R.id.main);
        OnBackPressedDispatcher d=a.getOnBackPressedDispatcher();
        assertTrue(d.hasEnabledCallbacks());
        MenuItem item=getSearch(a);
        assertTrue(item.expandActionView());
        gesture(d,BackEventCompat.EDGE_LEFT);
        d.onBackPressed();
        assertFalse(item.isActionViewExpanded());
        assertFalse(a.isFinishing());
        assertTrue(d.hasEnabledCallbacks());
        assertEquals(0f,page.getTranslationX(),0);
        gesture(d,BackEventCompat.EDGE_RIGHT);
        assertTrue(page.getTranslationX()<0f);
        assertEquals(1f,page.getScaleX(),0);
        assertEquals(1f,page.getScaleY(),0);
        d.dispatchOnBackCancelled();
        drain();
        assertEquals(0f,page.getTranslationX(),0);
        assertFalse(a.isFinishing());
        gesture(d,BackEventCompat.EDGE_LEFT);
        assertTrue(page.getTranslationX()>0f);
        d.onBackPressed();
        drain();
        assertTrue(a.isFinishing());
    }
}
