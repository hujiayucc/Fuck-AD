package com.hujiayucc.hook.ui.dashboard;

import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.view.ContextThemeWrapper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;

import com.google.android.material.materialswitch.MaterialSwitch;
import com.hujiayucc.hook.R;
import com.hujiayucc.hook.data.Item;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowPackageManager;

import java.util.ArrayList;
import java.util.List;

import kotlin.Unit;

import static android.view.View.MeasureSpec.EXACTLY;
import static android.view.View.MeasureSpec.UNSPECIFIED;
import static android.view.View.MeasureSpec.makeMeasureSpec;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {34, 35}, application = Application.class)
public class DashboardRowsHostTest {
    private static final String FIRST_PACKAGE = "example.dashboard.first";
    private static final String LAST_PACKAGE = "example.dashboard.last";
    private static final String SUPPORTED_PACKAGE = "example.dashboard.supported";
    private static final String LONG_LABEL = "A long application name for narrow display layouts";
    private static final String LONG_PACKAGE = "example.dashboard.long.application.package.name";

    private Context themedContext() {
        return new ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_XYHook_TaskRoot);
    }

    private void installLauncherApp(Context context, String name, String label, int iconColor) {
        ShadowPackageManager shadow = shadowOf(context.getPackageManager());
        PackageInfo installed = new PackageInfo();
        installed.packageName = name;
        installed.versionName = "1.0";
        installed.setLongVersionCode(1);
        installed.applicationInfo = new ApplicationInfo();
        installed.applicationInfo.packageName = name;
        installed.applicationInfo.nonLocalizedLabel = label;
        installed.applicationInfo.enabled = true;

        ActivityInfo launcher = new ActivityInfo();
        launcher.name = name + ".LauncherActivity";
        launcher.packageName = name;
        launcher.applicationInfo = installed.applicationInfo;
        launcher.enabled = true;
        launcher.exported = true;
        shadow.installPackage(installed);
        shadow.addOrUpdateActivity(launcher);
        IntentFilter filter = new IntentFilter(Intent.ACTION_MAIN);
        filter.addCategory(Intent.CATEGORY_LAUNCHER);
        shadow.addIntentFilterForActivity(new ComponentName(name, launcher.name), filter);
        ColorDrawable icon = new ColorDrawable(iconColor);
        shadow.setApplicationIcon(name, icon);
        shadow.setUnbadgedApplicationIcon(name, icon);
    }

    @Test public void installedAppsWithoutRulesDisplayTheirOwnIconsAfterRecycling() {
        Context context = themedContext();
        installLauncherApp(context, FIRST_PACKAGE, "First launcher app", Color.RED);
        installLauncherApp(context, LAST_PACKAGE, "Last launcher app", Color.BLUE);

        try (DashboardApps adapter = adapter(new ArrayList<>())) {
            adapter.update(DashboardApp.Companion.load(context));
            int first = positionOf(adapter, FIRST_PACKAGE);
            int last = positionOf(adapter, LAST_PACKAGE);
            assertTrue(adapter.getItem(first).getInstalled());
            assertFalse(adapter.getItem(first).getAdapted());
            assertFalse(adapter.getItem(last).getAdapted());

            ListView list = new ListView(context);
            View row = adapter.getView(first, null, list);
            assertIconColor(row, Color.RED);
            assertSame(row, adapter.getView(last, row, list));
            assertIconColor(row, Color.BLUE);
            assertSame(row, adapter.getView(first, row, list));
            assertIconColor(row, Color.RED);
        }
    }

    @Test public void reusedRowRestoresActionsAndUpdatesTheDetailsTarget() {
        DashboardApp supported = supportedApp();
        DashboardApp other = new DashboardApp(LAST_PACKAGE, "Last app", "2.0", 2L, null,
                new ColorDrawable(Color.BLUE));
        List<DashboardApp> details = new ArrayList<>();
        try (DashboardApps adapter = adapter(details)) {
            ListView list = new ListView(themedContext());
            adapter.update(List.of(supported, other));
            int supportedPosition = positionOf(adapter, SUPPORTED_PACKAGE);
            int otherPosition = positionOf(adapter, LAST_PACKAGE);

            View row = adapter.getView(supportedPosition, null, list);
            MaterialSwitch toggle = row.findViewById(R.id.switch_button);
            View info = row.findViewById(R.id.info_button);
            assertIconColor(row, Color.GREEN);
            assertEquals(View.VISIBLE, toggle.getVisibility());
            assertTrue(info.performClick());
            toggle.setChecked(true);

            assertSame(row, adapter.getView(otherPosition, row, list));
            assertIconColor(row, Color.BLUE);
            assertEquals(View.GONE, toggle.getVisibility());
            assertEquals(View.VISIBLE, info.getVisibility());
            assertTrue(info.performClick());

            assertSame(row, adapter.getView(supportedPosition, row, list));
            assertIconColor(row, Color.GREEN);
            assertEquals(View.VISIBLE, toggle.getVisibility());
            assertFalse(toggle.isChecked());
            assertTrue(info.performClick());
            assertEquals(List.of(supported, other, supported), details);
        }
    }

    @Test public void missingAppOnlyShowsTestedVersionWhenRowIsReused() {
        Context context = themedContext();
        DashboardApp installed = supportedApp();
        DashboardApp missing = new DashboardApp(SUPPORTED_PACKAGE, LONG_LABEL, null, null,
                installed.getRule(), installed.getIcon());
        try (DashboardApps adapter = adapter(new ArrayList<>())) {
            ListView list = new ListView(context);
            adapter.update(List.of(installed));
            View row = adapter.getView(0, null, list);
            TextView action = row.findViewById(R.id.action);
            String before = action.getText().toString();
            assertTrue(before.contains(context.getString(R.string.dashboard_app_version,
                    installed.getInstalledVersion(), "10.0.0-long")));

            adapter.update(List.of(missing));
            assertSame(row, adapter.getView(0, row, list));
            TextView status = row.findViewById(R.id.dashboard_app_status);
            assertEquals(context.getString(R.string.dashboard_missing), status.getText().toString());
            assertEquals(context.getString(R.string.dashboard_tested_version, "10.0.0-long") + "\n"
                    + LONG_LABEL, action.getText().toString());

            adapter.update(List.of(installed));
            assertSame(row, adapter.getView(0, row, list));
            assertEquals(before, action.getText().toString());
        }
    }

    @Test public void longNamesFitBesideActionsOnNarrowScreensInBothDirections() {
        DashboardApp other = new DashboardApp(LONG_PACKAGE, LONG_LABEL, "2026.12.16.49301", 10L, null,
                new ColorDrawable(Color.BLUE));
        Context context = themedContext();
        int width = Math.round(280 * context.getResources().getDisplayMetrics().density);
        try (DashboardApps adapter = adapter(new ArrayList<>())) {
            adapter.update(List.of(supportedApp(), other));
            ListView list = new ListView(context);
            int supported = positionOf(adapter, SUPPORTED_PACKAGE);
            int unsupported = positionOf(adapter, LONG_PACKAGE);
            for (int direction : new int[]{View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL}) {
                ViewGroup row = (ViewGroup) adapter.getView(supported, null, list);
                measure(row, direction, width);
                assertLayout(row, direction, true);
                assertSame(row, adapter.getView(unsupported, row, list));
                measure(row, direction, width);
                assertLayout(row, direction, false);
            }
        }
    }

    private DashboardApps adapter(List<DashboardApp> details) {
        return new DashboardApps(app -> Unit.INSTANCE, app -> {
            details.add(app);
            return Unit.INSTANCE;
        }, empty -> Unit.INSTANCE);
    }

    private DashboardApp supportedApp() {
        ColorDrawable icon = new ColorDrawable(Color.GREEN);
        Item rule = new Item(LONG_LABEL, SUPPORTED_PACKAGE, new String[]{"10.0.0-long"}, LONG_LABEL, icon);
        return new DashboardApp(SUPPORTED_PACKAGE, LONG_LABEL, "10.0.0-long", 10L, rule, icon);
    }

    private int positionOf(DashboardApps adapter, String packageName) {
        for (int index = 0; index < adapter.getCount(); index++) {
            if (adapter.getItem(index).getPackageName().equals(packageName)) return index;
        }
        throw new AssertionError("Missing launcher package " + packageName);
    }

    private void assertIconColor(View row, int color) {
        ImageView icon = row.findViewById(R.id.app_icon);
        Drawable image = icon.getDrawable();
        assertTrue("Expected the launcher icon from the fixture", image instanceof ColorDrawable);
        assertEquals(color, ((ColorDrawable) image).getColor());
    }

    private void measure(ViewGroup row, int direction, int width) {
        row.setLayoutDirection(direction);
        row.measure(makeMeasureSpec(width, EXACTLY), makeMeasureSpec(0, UNSPECIFIED));
        row.layout(0, 0, row.getMeasuredWidth(), row.getMeasuredHeight());
        assertEquals(direction, row.getLayoutDirection());
        assertEquals(width, row.getWidth());
    }

    private void assertLayout(ViewGroup row, int direction, boolean supported) {
        Rect icon = bounds(row, R.id.app_icon);
        Rect details = bounds(row, R.id.info_button);
        int target = Math.round(48 * row.getResources().getDisplayMetrics().density);
        assertTrue("Details touch target is too small", details.width() >= target && details.height() >= target);
        assertTrue("Details not aligned with icon", Math.abs(details.centerY() - icon.centerY()) <= 1);
        Rect text = bounds(row, R.id.app_info_container);
        TextView label = row.findViewById(R.id.app_name);
        assertEquals(LONG_LABEL, label.getText().toString());
        assertAfter(direction, icon, text);
        assertAfter(direction, text, details);
        if (supported) {
            Rect toggle = bounds(row, R.id.switch_button);
            assertAfter(direction, text, toggle);
            assertFalse("Details and scope switch overlap", Rect.intersects(details, toggle));
        } else {
            assertEquals(View.GONE, row.findViewById(R.id.switch_button).getVisibility());
        }
    }

    private Rect bounds(ViewGroup row, int id) {
        View view = row.findViewById(id);
        assertEquals(View.VISIBLE, view.getVisibility());
        Rect out = new Rect();
        view.getDrawingRect(out);
        row.offsetDescendantRectToMyCoords(view, out);
        assertFalse("Empty row element " + id, out.isEmpty());
        assertTrue("Row element is clipped " + id, new Rect(0, 0, row.getWidth(), row.getHeight()).contains(out));
        return out;
    }

    private void assertAfter(int direction, Rect start, Rect end) {
        assertTrue("Row elements overlap along the reading direction",
                direction == View.LAYOUT_DIRECTION_RTL ? end.right <= start.left : start.right <= end.left);
    }
}
