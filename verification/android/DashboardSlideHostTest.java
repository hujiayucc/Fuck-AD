package com.hujiayucc.hook.ui.activity;

import android.app.Activity;
import android.app.Application;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;

import com.google.android.material.bottomnavigation.BottomNavigationView;
import com.hujiayucc.hook.R;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowChoreographer;

import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {34, 35}, application = Application.class)
public class DashboardSlideHostTest {
    private ActivityController<Activity> controller;
    private BottomNavigationView bar;
    private long downTime;
    private final List<Integer> selected = new ArrayList<>();

    @Before public void inflateDashboard() {
        controller = Robolectric.buildActivity(Activity.class);
        Activity activity = controller.get();
        activity.setTheme(R.style.Theme_XYHook_TaskRoot);
        controller.create();
        View root = activity.getLayoutInflater().inflate(R.layout.activity_main, null);
        activity.setContentView(root);
        controller.start().resume().visible().windowFocusChanged(true);
        shadowOf(Looper.getMainLooper()).idle();
        bar = root.findViewById(R.id.dashboard_navigation);
        bar.setSelectedItemId(R.id.dashboard_tab_home);
        bar.setOnItemSelectedListener(item -> {
            selected.add(item.getItemId());
            return true;
        });
        layoutDashboard();
    }

    @After public void closeDashboard() {
        if (controller != null) controller.close();
    }

    private void layoutDashboard() {
        // Let the attached window measure itself before reading real hit targets.
        shadowOf(Looper.getMainLooper()).idleFor(40, TimeUnit.MILLISECONDS);
        assertTrue(bar.getWidth() > 0);
    }

    private float centerX(int id) {
        ViewGroup menu = (ViewGroup) bar.getChildAt(0);
        View item = menu.findViewById(id);
        return menu.getLeft() + (item.getLeft() + item.getRight()) / 2f;
    }

    private float centerY() {
        View menu = bar.getChildAt(0);
        return (menu.getTop() + menu.getBottom()) / 2f;
    }

    private void dispatch(int action, float x, float y) {
        dispatch(bar, action, x, y);
    }

    private void dispatch(View target, int action, float x, float y) {
        long now = SystemClock.uptimeMillis();
        if (action == MotionEvent.ACTION_DOWN) downTime = now;
        MotionEvent event = MotionEvent.obtain(downTime, now, action, x, y, 0);
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        try {
            target.dispatchTouchEvent(event);
        } finally {
            event.recycle();
        }
    }

    private void touch(int action, int tab) {
        dispatch(action, centerX(tab), centerY());
    }

    private void tap(int tab) {
        touch(MotionEvent.ACTION_DOWN, tab);
        touch(MotionEvent.ACTION_UP, tab);
        advanceFrames(1);
    }

    private void advanceFrames(int count) {
        for (int i = 0; i < count; i++) {
            shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS);
        }
    }

    private void hold() {
        shadowOf(Looper.getMainLooper()).idleFor(ViewConfiguration.getLongPressTimeout() + 1L, TimeUnit.MILLISECONDS);
    }

    private void assertUnchanged() {
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(R.id.dashboard_tab_home, bar.getSelectedItemId());
        assertTrue(selected.isEmpty());
    }

    private Bitmap drawBar() {
        Bitmap image = Bitmap.createBitmap(bar.getWidth(), bar.getHeight(), Bitmap.Config.ARGB_8888);
        bar.draw(new Canvas(image));
        return image;
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void glassFollowsTouchWithoutDrawingIntoTheGestureInset() throws IOException {
        int inset = 32;
        bar.setPadding(bar.getPaddingLeft(), bar.getPaddingTop(), bar.getPaddingRight(), bar.getPaddingBottom() + inset);
        layoutDashboard();
        int width = bar.getWidth(), height = bar.getHeight();
        int x = (int) centerX(R.id.dashboard_tab_rules);
        Bitmap before = drawBar();
        touch(MotionEvent.ACTION_DOWN, R.id.dashboard_tab_home);
        hold();
        touch(MotionEvent.ACTION_MOVE, R.id.dashboard_tab_rules);
        shadowOf(Looper.getMainLooper()).idleFor(250, TimeUnit.MILLISECONDS);
        Bitmap held = drawBar();
        // Sample the flat track just beyond the lens, clear of the adjacent tab's icon.
        int tabWidth = bar.findViewById(R.id.dashboard_tab_rules).getWidth();
        int edge = x + Math.round(tabWidth * 0.72f);
        int midY = Math.round(centerY());
        assertEquals("The moving lens must not darken the surrounding track",
                before.getPixel(edge, midY), held.getPixel(edge, midY));
        // Inside the lens, the clear glass must not take on the opaque theme color.
        int inside = x - Math.round(tabWidth * 0.4f);
        int lens = held.getPixel(inside, midY);
        int track = before.getPixel(inside, midY);
        assertTrue("The lens should preserve the track color away from icons and rim",
                Math.abs((Color.red(lens) - Color.green(lens)) - (Color.red(track) - Color.green(track))) < 20);
        String preview = System.getenv("FKAD_PROFILE_PREVIEW");
        if (preview != null) {
            try (FileOutputStream output = new FileOutputStream(preview + "-held-" + android.os.Build.VERSION.SDK_INT + ".png")) {
                held.compress(Bitmap.CompressFormat.PNG, 100, output);
            }
        }
        int stripe = bar.getPaddingTop() + 5;
        Bitmap repeated = drawBar();
        assertTrue("The lens must not pick up its previous rim gradient on redraw",
                Bitmap.createBitmap(held, x - 8, stripe, 16, 3).sameAs(
                        Bitmap.createBitmap(repeated, x - 8, stripe, 16, 3)));
        assertFalse(Bitmap.createBitmap(before, x - 18, 0, 36, height - inset).sameAs(
                Bitmap.createBitmap(held, x - 18, 0, 36, height - inset)));
        assertTrue(Bitmap.createBitmap(before, 0, height - inset, width, inset).sameAs(
                Bitmap.createBitmap(held, 0, height - inset, width, inset)));
        touch(MotionEvent.ACTION_CANCEL, R.id.dashboard_tab_rules);
        shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS);
        Bitmap after = drawBar();
        // The icon itself may be re-rasterized after zoom. The capsule around it must disappear.
        assertTrue(Bitmap.createBitmap(before, x - 8, stripe, 16, 3).sameAs(
                Bitmap.createBitmap(after, x - 8, stripe, 16, 3)));
        assertUnchanged();
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void tapMovesOneCapsuleFromThePreviousTabAndCanReverseInFlight() {
        // Otherwise Robolectric drains all animation frames at once when dispatching the click.
        ShadowChoreographer.setPaused(true);
        int home = R.id.dashboard_tab_home, profile = R.id.dashboard_tab_profile;
        int start = Math.round(centerX(home)), end = Math.round(centerX(profile));
        int middle = (start + end) / 2;
        // Sample above the icons so the immediate text and icon selection cannot affect the result.
        int y = bar.getPaddingTop() + Math.round(7 * bar.getResources().getDisplayMetrics().density);
        Bitmap rest = drawBar();
        tap(profile);
        assertEquals(profile, bar.getSelectedItemId());
        Bitmap first = drawBar();
        assertEquals(rest.getPixel(start, y), first.getPixel(start, y));
        assertEquals(rest.getPixel(end, y), first.getPixel(end, y));

        advanceFrames(11);
        assertNotEquals(rest.getPixel(middle, y), drawBar().getPixel(middle, y));
        tap(home);
        assertNotEquals("Redirect from the moving lens, without snapping to either endpoint",
                rest.getPixel(middle, y), drawBar().getPixel(middle, y));
        advanceFrames(25);
        Bitmap settled = drawBar();
        for (int x : new int[]{ start, middle, end }) {
            assertEquals(rest.getPixel(x, y), settled.getPixel(x, y));
        }
        assertEquals(List.of(profile, home), selected);
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void rejectedAndRepeatedSelectionsLeaveTheCapsuleAtRest() {
        ShadowChoreographer.setPaused(true);
        tap(R.id.dashboard_tab_home);
        Bitmap rest = drawBar();
        advanceFrames(8);
        assertTrue(rest.sameAs(drawBar()));
        bar.setOnItemSelectedListener(item -> false);
        tap(R.id.dashboard_tab_rules);
        advanceFrames(8);
        assertEquals(R.id.dashboard_tab_home, bar.getSelectedItemId());
        assertTrue(rest.sameAs(drawBar()));
    }

    @Test public void clickAndImmediateSlideEachSelectOneTab() {
        touch(MotionEvent.ACTION_DOWN, R.id.dashboard_tab_apps);
        assertNull("Material ripple would darken both taps and long presses", bar.getItemRippleColor());
        touch(MotionEvent.ACTION_UP, R.id.dashboard_tab_apps);
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(List.of(R.id.dashboard_tab_apps), selected);
        assertEquals(R.id.dashboard_tab_apps, bar.getSelectedItemId());

        touch(MotionEvent.ACTION_DOWN, R.id.dashboard_tab_apps);
        assertTrue(bar.findViewById(R.id.dashboard_tab_apps).isActivated());
        touch(MotionEvent.ACTION_MOVE, R.id.dashboard_tab_profile);
        touch(MotionEvent.ACTION_MOVE, R.id.dashboard_tab_home);
        touch(MotionEvent.ACTION_MOVE, R.id.dashboard_tab_rules);
        assertEquals(List.of(R.id.dashboard_tab_apps), selected);
        assertEquals(R.id.dashboard_tab_apps, bar.getSelectedItemId());

        touch(MotionEvent.ACTION_UP, R.id.dashboard_tab_rules);
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(List.of(R.id.dashboard_tab_apps, R.id.dashboard_tab_rules), selected);
        assertEquals(R.id.dashboard_tab_rules, bar.getSelectedItemId());
    }

    @Test public void slideUsesPhysicalItemPositionsInRightToLeftLayout() {
        bar.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        layoutDashboard();
        assertTrue(centerX(R.id.dashboard_tab_home) > centerX(R.id.dashboard_tab_profile));

        touch(MotionEvent.ACTION_DOWN, R.id.dashboard_tab_home);
        hold();
        touch(MotionEvent.ACTION_MOVE, R.id.dashboard_tab_profile);
        assertUnchanged();
        touch(MotionEvent.ACTION_UP, R.id.dashboard_tab_profile);
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(List.of(R.id.dashboard_tab_profile), selected);
        assertEquals(R.id.dashboard_tab_profile, bar.getSelectedItemId());
    }

    @Test public void slideTracksOutsideTheBarAndCommitsAboveIt() {
        View parent = (View) bar.getParent();
        float y = bar.getTop() + centerY();
        float above = bar.getTop() - bar.getHeight();
        float apps = bar.getLeft() + centerX(R.id.dashboard_tab_apps);
        float rules = bar.getLeft() + centerX(R.id.dashboard_tab_rules);
        dispatch(parent, MotionEvent.ACTION_DOWN, bar.getLeft() + centerX(R.id.dashboard_tab_home), y);
        hold();
        dispatch(parent, MotionEvent.ACTION_MOVE, rules, above);
        assertTrue(bar.findViewById(R.id.dashboard_tab_rules).isActivated());
        dispatch(parent, MotionEvent.ACTION_MOVE, apps, above);
        assertTrue(bar.findViewById(R.id.dashboard_tab_apps).isActivated());
        dispatch(parent, MotionEvent.ACTION_MOVE, rules, bar.getBottom() - 1f);
        assertTrue(bar.findViewById(R.id.dashboard_tab_rules).isActivated());
        assertUnchanged();

        dispatch(parent, MotionEvent.ACTION_UP, rules, above);
        assertFalse(bar.findViewById(R.id.dashboard_tab_rules).isActivated());
        assertEquals(List.of(R.id.dashboard_tab_rules), selected);
        assertEquals(R.id.dashboard_tab_rules, bar.getSelectedItemId());
    }

    @Test public void slideTracksPhysicalEdgesInRtlAndCommitsAtLeftEdge() {
        bar.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        layoutDashboard();
        touch(MotionEvent.ACTION_DOWN, R.id.dashboard_tab_home);
        dispatch(MotionEvent.ACTION_MOVE, -10f, centerY());
        assertTrue(bar.findViewById(R.id.dashboard_tab_profile).isActivated());
        dispatch(MotionEvent.ACTION_MOVE, bar.getWidth() + 10f, centerY());
        assertTrue(bar.findViewById(R.id.dashboard_tab_home).isActivated());
        assertUnchanged();
        dispatch(MotionEvent.ACTION_UP, -10f, -bar.getHeight());
        assertEquals(List.of(R.id.dashboard_tab_profile), selected);
    }

    @Test public void releaseUsesFinalXEvenBelowTheBarWithoutAMatchingMove() {
        touch(MotionEvent.ACTION_DOWN, R.id.dashboard_tab_home);
        touch(MotionEvent.ACTION_MOVE, R.id.dashboard_tab_apps);
        dispatch(MotionEvent.ACTION_UP, centerX(R.id.dashboard_tab_rules), bar.getHeight() * 2f);
        assertEquals(List.of(R.id.dashboard_tab_rules), selected);
        assertFalse(bar.findViewById(R.id.dashboard_tab_apps).isActivated());

        touch(MotionEvent.ACTION_DOWN, R.id.dashboard_tab_rules);
        dispatch(MotionEvent.ACTION_UP, bar.getWidth() + 10f, -bar.getHeight());
        assertEquals(List.of(R.id.dashboard_tab_rules, R.id.dashboard_tab_profile), selected);
    }

    @Test public void onlyTheSelectedTabStartsASlideImmediately() {
        int[] tabs = { R.id.dashboard_tab_home, R.id.dashboard_tab_apps,
                R.id.dashboard_tab_rules, R.id.dashboard_tab_profile };
        for (int active : tabs) {
            bar.setSelectedItemId(active);
            selected.clear();
            for (int start : tabs) {
                touch(MotionEvent.ACTION_DOWN, start);
                View item = bar.findViewById(start);
                assertEquals(start == active, item.isActivated());
                hold();
                assertEquals(start == active, item.isActivated());
                touch(MotionEvent.ACTION_MOVE, active);
                assertEquals(start == active, bar.findViewById(active).isActivated());
                touch(MotionEvent.ACTION_UP, active);
                assertFalse(bar.findViewById(active).isActivated());
                assertEquals(active, bar.getSelectedItemId());
                assertTrue(selected.isEmpty());
            }
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void holdingAnotherTabLeavesGlassAtRestUntilClick() {
        Bitmap rest = drawBar();
        touch(MotionEvent.ACTION_DOWN, R.id.dashboard_tab_apps);
        hold();
        assertTrue(rest.sameAs(drawBar()));
        assertUnchanged();
        touch(MotionEvent.ACTION_UP, R.id.dashboard_tab_apps);
        assertEquals(List.of(R.id.dashboard_tab_apps), selected);
    }

    @Test public void cancelFocusLossAndReturningToCurrentTabDoNotSelect() {
        touch(MotionEvent.ACTION_DOWN, R.id.dashboard_tab_home);
        touch(MotionEvent.ACTION_MOVE, R.id.dashboard_tab_profile);
        touch(MotionEvent.ACTION_CANCEL, R.id.dashboard_tab_profile);
        assertFalse(bar.findViewById(R.id.dashboard_tab_profile).isActivated());
        assertUnchanged();

        touch(MotionEvent.ACTION_DOWN, R.id.dashboard_tab_home);
        touch(MotionEvent.ACTION_MOVE, R.id.dashboard_tab_profile);
        bar.onWindowFocusChanged(false);
        touch(MotionEvent.ACTION_UP, R.id.dashboard_tab_profile);
        assertFalse(bar.findViewById(R.id.dashboard_tab_profile).isActivated());
        assertUnchanged();
        bar.onWindowFocusChanged(true);

        touch(MotionEvent.ACTION_DOWN, R.id.dashboard_tab_home);
        touch(MotionEvent.ACTION_MOVE, R.id.dashboard_tab_profile);
        dispatch(MotionEvent.ACTION_UP, centerX(R.id.dashboard_tab_home), -bar.getHeight());
        assertUnchanged();
    }

    @Test public void rejectedSlideSettlesBackToSelectedTab() {
        bar.setOnItemSelectedListener(item -> false);
        touch(MotionEvent.ACTION_DOWN, R.id.dashboard_tab_home);
        touch(MotionEvent.ACTION_MOVE, R.id.dashboard_tab_profile);
        dispatch(MotionEvent.ACTION_UP, centerX(R.id.dashboard_tab_profile), -bar.getHeight());
        assertFalse(bar.findViewById(R.id.dashboard_tab_profile).isActivated());
        assertUnchanged();
    }

    @Test public void crossingADisabledTabDoesNotEndTheSlideOrSelectIt() {
        bar.getMenu().findItem(R.id.dashboard_tab_apps).setEnabled(false);
        touch(MotionEvent.ACTION_DOWN, R.id.dashboard_tab_home);
        hold();
        touch(MotionEvent.ACTION_MOVE, R.id.dashboard_tab_apps);
        assertFalse(bar.findViewById(R.id.dashboard_tab_apps).isActivated());
        touch(MotionEvent.ACTION_MOVE, R.id.dashboard_tab_rules);
        assertTrue(bar.findViewById(R.id.dashboard_tab_rules).isActivated());
        touch(MotionEvent.ACTION_UP, R.id.dashboard_tab_apps);
        assertUnchanged();
    }

    @Test public void dragFromAnotherTabAndTouchesInSystemPaddingDoNotSelect() {
        touch(MotionEvent.ACTION_DOWN, R.id.dashboard_tab_apps);
        touch(MotionEvent.ACTION_MOVE, R.id.dashboard_tab_profile);
        hold();
        touch(MotionEvent.ACTION_UP, R.id.dashboard_tab_profile);
        assertUnchanged();

        int inset = 48;
        bar.setPadding(bar.getPaddingLeft(), bar.getPaddingTop(), bar.getPaddingRight(), inset);
        layoutDashboard();
        float y = bar.getHeight() - inset / 2f;
        dispatch(MotionEvent.ACTION_DOWN, centerX(R.id.dashboard_tab_home), y);
        hold();
        dispatch(MotionEvent.ACTION_MOVE, centerX(R.id.dashboard_tab_profile), y);
        dispatch(MotionEvent.ACTION_UP, centerX(R.id.dashboard_tab_profile), y);
        assertUnchanged();
    }

    @Test public void floatingBarBlocksClicksOnUnderlyingRowsInTheSystemInset() {
        ViewGroup root = (ViewGroup) bar.getParent();
        View behind = new View(bar.getContext());
        behind.setOnTouchListener((view, event) -> {
            throw new AssertionError("Touch reached the page behind the bar");
        });
        root.addView(behind, root.indexOfChild(bar), new ViewGroup.LayoutParams(-1, -1));
        bar.setPadding(bar.getPaddingLeft(), bar.getPaddingTop(), bar.getPaddingRight(), 48);
        layoutDashboard();
        for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            long now = SystemClock.uptimeMillis();
            MotionEvent event = MotionEvent.obtain(now, now, action, root.getWidth() / 2f, bar.getBottom() - 10, 0);
            try {
                assertTrue(root.dispatchTouchEvent(event));
            } finally {
                event.recycle();
            }
        }
        assertUnchanged();
    }

    @Test public void secondPointerCancelsAnActiveSlide() {
        touch(MotionEvent.ACTION_DOWN, R.id.dashboard_tab_home);
        hold();
        touch(MotionEvent.ACTION_MOVE, R.id.dashboard_tab_rules);

        MotionEvent.PointerProperties[] pointers = new MotionEvent.PointerProperties[2];
        MotionEvent.PointerCoords[] positions = new MotionEvent.PointerCoords[2];
        for (int i = 0; i < pointers.length; i++) {
            pointers[i] = new MotionEvent.PointerProperties();
            pointers[i].id = i;
            pointers[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            positions[i] = new MotionEvent.PointerCoords();
            positions[i].x = centerX(i == 0 ? R.id.dashboard_tab_rules : R.id.dashboard_tab_profile);
            positions[i].y = centerY();
        }
        for (int eventType : new int[]{MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP}) {
            int action = eventType | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
            MotionEvent event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action,
                    pointers.length, pointers, positions, 0, 0, 1f, 1f, 0, 0,
                    InputDevice.SOURCE_TOUCHSCREEN, 0);
            try {
                bar.dispatchTouchEvent(event);
            } finally {
                event.recycle();
            }
        }
        touch(MotionEvent.ACTION_UP, R.id.dashboard_tab_rules);
        assertUnchanged();
    }
}
