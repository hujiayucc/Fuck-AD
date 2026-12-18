package com.hujiayucc.hook.ui.activity;

import android.app.Application;
import android.graphics.Insets;
import android.graphics.RenderNode;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;

import com.hujiayucc.hook.R;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import static android.view.View.MeasureSpec.EXACTLY;
import static android.view.View.MeasureSpec.makeMeasureSpec;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {34, 35}, application = Application.class)
public class DashboardInsetsHostTest {
    private void apply(View root, int right, int bottom, int keyboard) {
        apply(root, 720, 1280, 32, Insets.of(0, 0, right, bottom), keyboard);
    }

    private void apply(View root, int width, int height, int statusTop, Insets navigation, int keyboard) {
        root.dispatchApplyWindowInsets(new WindowInsets.Builder()
                .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, statusTop, 0, 0))
                .setInsets(WindowInsets.Type.navigationBars(), navigation)
                .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, keyboard))
                .setVisible(WindowInsets.Type.ime(), keyboard > 0)
                .build());
        root.measure(makeMeasureSpec(width, EXACTLY), makeMeasureSpec(height, EXACTLY));
        root.layout(0, 0, width, height);
    }

    @Test public void glassTitleStaysInsideSystemInsetsAndReservesSpaceOnEveryTab() {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class)) {
            shadowOf(controller.get()).setIsTaskRoot(true);
            controller.create().start().resume().visible();
            View navigation = controller.get().findViewById(R.id.dashboard_navigation);
            View root = (View) navigation.getParent();
            View titleBar = root.findViewById(R.id.app_bar);

            for (int keyboard : new int[]{0, 0, 360, 360, 0}) {
                apply(root, 0, 24, keyboard);
                assertTitleSpacing(root, titleBar, navigation, 32, 0, 0, keyboard);
            }

            root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
            apply(root, 1280, 720, 24, Insets.of(36, 0, 60, 24), 0);
            assertTitleSpacing(root, titleBar, navigation, 24, 36, 60, 0);
        }
    }

    private void assertTitleSpacing(View root, View titleBar, View navigation, int statusTop,
                                    int left, int right, int keyboard) {
        assertTrue(titleBar.getHeight() > 0 && titleBar.getWidth() > 0);
        assertTrue(titleBar.getTop() >= statusTop);
        assertTrue(titleBar.getLeft() >= left);
        assertTrue(titleBar.getRight() <= root.getWidth() - right);
        for (int pageId : new int[]{R.id.dashboard_home, R.id.dashboard_apps,
                R.id.dashboard_rules, R.id.dashboard_account}) {
            assertEquals(titleBar.getHeight(), root.findViewById(pageId).getPaddingTop());
        }
        assertEquals(root.getHeight() - keyboard, navigation.getBottom());
        for (int pageId : new int[]{R.id.dashboard_home, R.id.dashboard_rules, R.id.dashboard_account}) {
            assertEquals(navigation.getHeight(), root.findViewById(pageId).getPaddingBottom());
        }
        assertTrue(root.findViewById(R.id.app_list).getPaddingBottom() >= navigation.getHeight());
    }

    @Test public void navigationBackgroundReachesEdgeWhileTabsStayAboveGestures() {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class)) {
            shadowOf(controller.get()).setIsTaskRoot(true);
            controller.create().start().resume().visible();
            ViewGroup bar = controller.get().findViewById(R.id.dashboard_navigation);
            View root = (View) bar.getParent();
            apply(root, 0, 0, 0);
            int contentHeight = bar.getHeight();
            int gap = bar.getPaddingBottom();
            assertTrue(contentHeight > 0);

            // Gesture handle, repeated dispatch, three-button navigation and hidden navigation.
            for (int bottom : new int[]{24, 24, 72, 0}) {
                apply(root, 0, bottom, 0);
                assertEquals(32, root.getPaddingTop());
                assertEquals(root.getHeight(), bar.getBottom());
                assertEquals(gap + bottom, bar.getPaddingBottom());
                assertEquals(contentHeight + bottom, bar.getHeight());
                assertTrue(bar.getChildAt(0).getBottom() <= contentHeight - gap);
                assertEquals(bar.getHeight(), root.findViewById(R.id.dashboard_home).getPaddingBottom());
                assertTrue(root.findViewById(R.id.app_list).getPaddingBottom() >= bar.getHeight());
            }

            apply(root, 0, 24, 360);
            assertEquals(root.getHeight() - 360, bar.getBottom());
            assertEquals(contentHeight, bar.getHeight());
            apply(root, 0, 24, 0);
            assertEquals(root.getHeight(), bar.getBottom());
            assertEquals(contentHeight + 24, bar.getHeight());

            apply(root, 64, 0, 0);
            assertEquals(root.getWidth() - 64, bar.getRight());
            assertEquals(bar.getPaddingLeft(), bar.getPaddingRight());
            assertEquals(contentHeight, bar.getHeight());
        }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void glassBackdropRecordsWithThePageAndSurvivesInsetChanges() {
        try (ActivityController<MainActivity> controller = Robolectric.buildActivity(MainActivity.class)) {
            shadowOf(controller.get()).setIsTaskRoot(true);
            controller.create().start().resume().visible();
            View bar = controller.get().findViewById(R.id.dashboard_navigation);
            View root = (View) bar.getParent();
            RenderNode frame = new RenderNode("dashboard");
            for (int keyboard : new int[]{0, 360, 0}) {
                apply(root, 0, 24, keyboard);
                frame.setPosition(0, 0, root.getWidth(), root.getHeight());
                var canvas = frame.beginRecording();
                try {
                    assertTrue(canvas.isHardwareAccelerated());
                    root.draw(canvas);
                } finally {
                    frame.endRecording();
                }
                assertTrue(frame.hasDisplayList());
            }
            frame.discardDisplayList();
        }
    }
}
