package com.hujiayucc.hook.autoskip;

import android.app.Application;
import android.graphics.Rect;
import android.text.SpannableString;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowAccessibilityNodeInfo;

import java.util.ArrayList;
import java.util.List;

import li.gkd.selector.Selector;
import li.gkd.selector.SelectorCompileResult;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, application = Application.class)
public class GkdSelectorHostTest {
    private static final String PREFIX = "sample.app:id/";
    private final GkdSelectorMatcher legacy = new GkdSelectorMatcher(1000, 2000);
    private final GkdOfficialSelectorMatcher matcher = new GkdOfficialSelectorMatcher(1000, 2000, legacy);

    @SuppressWarnings("deprecation")
    private static AccessibilityNodeInfo node(String type, String vid, String text,
                                              AccessibilityNodeInfo... children) {
        AccessibilityNodeInfo node = AccessibilityNodeInfo.obtain();
        node.setPackageName("sample.app");
        node.setClassName("android.widget." + type);
        node.setViewIdResourceName(PREFIX + vid);
        node.setText(new SpannableString(text));
        node.setVisibleToUser(true);
        node.setBoundsInScreen(new Rect(800, 100, 900, 160));
        for (AccessibilityNodeInfo child : children) shadowOf(node).addChild(child);
        return node;
    }

    private static AccessibilityNodeInfo button(String id) {
        return node("Button", id, "跳过");
    }

    private void assertTarget(GkdSelectorSnapshot snapshot, String source, String vid) {
        assertTrue(source, Selector.Companion.compile(source) instanceof SelectorCompileResult.Success);
        GkdSelectorMatch match = matcher.findFirst(snapshot, List.of(source), true, null);
        assertTrue(source, match.getAttempted());
        assertNotNull(source, match.getNode());
        assertEquals(source, PREFIX + vid, match.getNode().getViewIdResourceName());
    }

    @Test public void attributesAliasesAndBuiltinsWorkWithStyledAndroidText() {
        AccessibilityNodeInfo button = button("skip");
        button.setContentDescription("关闭广告");
        button.setClickable(true);
        button.setCheckable(true);
        button.setChecked(true);
        GkdSelectorSnapshot snapshot = matcher.snapshot(button);
        assertTarget(snapshot, "[parent=null][depth=0][index=0][childCount=0]", "skip");
        assertTarget(snapshot, "Button[vid='skip'][id='sample.app:id/skip'][className=name]", "skip");
        assertTarget(snapshot, "[text.length=2][text.substring(0,1)='跳'][text~='跳.*']", "skip");
        assertTarget(snapshot, "[desc='关闭广告'][description=desc][contentDescription=desc]", "skip");
        assertTarget(snapshot, "[clickable=true][checkable=true][checked=true][visibleToUser=true]", "skip");
        assertTarget(snapshot, "[width.plus(10)=110][height=60][left=800][top=100][right=900][bottom=160]", "skip");
    }

    @Test public void relationsReturnTheMarkedTargetAndKeepTheCorrectContext() {
        AccessibilityNodeInfo label = node("TextView", "label", "广告");
        AccessibilityNodeInfo card = node("FrameLayout", "card", "", label, button("skip"));
        GkdSelectorSnapshot snapshot = matcher.snapshot(node("LinearLayout", "root", "", card));
        assertTarget(snapshot, "FrameLayout[childCount=2][getChild(1).vid='skip']", "card");
        assertTarget(snapshot, "Button[parent.vid='card'][index=1][depth=2]", "skip");
        assertTarget(snapshot, "@FrameLayout[vid='card'] > Button[text='跳过']", "card");
        assertTarget(snapshot, "@TextView[prev.vid='skip'][getPrev(0).current.vid=prev.vid] + Button", "label");
        assertTarget(snapshot, "LinearLayout Button[vid='skip']", "skip");
    }

    @Test public void skipsUnusableTargetsInPreOrderAndPreservesSelectorPriority() {
        AccessibilityNodeInfo hidden = button("hidden");
        hidden.setVisibleToUser(false);
        AccessibilityNodeInfo outside = button("offscreen");
        outside.setBoundsInScreen(new Rect(1050, 100, 1120, 150));
        AccessibilityNodeInfo lower = button("bottom");
        lower.setBoundsInScreen(new Rect(800, 1300, 900, 1360));
        AccessibilityNodeInfo card = node("FrameLayout", "card", "", button("nested"));
        GkdSelectorSnapshot snapshot = matcher.snapshot(
                node("LinearLayout", "root", "", hidden, outside, lower, card, button("last")));
        AutoSkipRegion region = new AutoSkipRegion("top_right");
        List<String> selectors = List.of(" ", "[text='跳过']");
        assertEquals(PREFIX + "nested", matcher.findFirst(snapshot, selectors, true, region)
                .getNode().getViewIdResourceName());
        assertEquals(PREFIX + "hidden", matcher.findFirst(snapshot, selectors, false, region)
                .getNode().getViewIdResourceName());
        assertEquals(PREFIX + "last", matcher.findFirst(snapshot, List.of("[vid='last']", "Button"), true, null)
                .getNode().getViewIdResourceName());
        assertTrue(matcher.hasAny(snapshot, List.of("[vid='hidden']")));
    }

    @Test public void invalidSyntaxFallsBackButAValidMissDoesNot() {
        GkdSelectorSnapshot snapshot = matcher.snapshot(node("FrameLayout", "root", "", button("skip")));
        String oldSyntax = "[text=='跳过']";
        assertTrue(Selector.Companion.compile(oldSyntax) instanceof SelectorCompileResult.Failure);
        assertTrue(matcher.hasAny(snapshot, List.of(oldSyntax)));
        assertNotNull(matcher.findFirst(snapshot, List.of(oldSyntax), true, null).getNode());
        assertFalse(matcher.findFirst(snapshot, List.of(" ", "[text="), true, null).getAttempted());

        AccessibilityNodeInfo foreign = button("skip");
        foreign.setViewIdResourceName("different.app:id/skip");
        AccessibilityNodeInfo root = node("FrameLayout", "root", "", foreign);
        List<String> selector = List.of("[vid='skip']");
        assertTrue(legacy.hasAny(root, selector));
        assertFalse(matcher.hasAny(root, selector));
        GkdSelectorMatch miss = matcher.findFirst(root, selector, true, null);
        assertTrue(miss.getAttempted());
        assertNull(miss.getNode());
    }

    @Test public void excludesBeforeClickAndNeverFallsThroughToBroadTextOnMiss() throws JSONException {
        AccessibilityNodeInfo marker = node("TextView", "blocked", "提示");
        marker.setVisibleToUser(false);
        AccessibilityNodeInfo root = node("FrameLayout", "root", "", marker, button("skip"));
        AutoSkipRule excluded = rule("excluded", "[vid='skip']", "[vid='blocked']");
        AutoSkipRule miss = rule("miss", "[vid='missing']", "");
        AutoSkipRule allowed = rule("allowed", "[vid='skip']", "");
        AutoSkipRuleMatcher rules = new AutoSkipRuleMatcher(1000, 2000);
        assertNull(rules.findMatch(root, List.of(excluded, miss)));
        AutoSkipMatchResult result = rules.findMatch(root, List.of(excluded, miss, allowed));
        assertSame(allowed, result.getRule());
        assertEquals(PREFIX + "skip", result.getNode().getViewIdResourceName());
        assertFalse(result.getPoints().isEmpty());
    }

    private static AutoSkipRule rule(String id, String selector, String exclude) throws JSONException {
        JSONObject match = new JSONObject().put("matches", new JSONArray().put(selector))
                .put("text", new JSONArray().put("跳过"));
        if (!exclude.isEmpty()) match.put("excludeMatches", new JSONArray().put(exclude));
        return rule(id, match);
    }

    private static AutoSkipRule rule(String id, JSONObject match) throws JSONException {
        return AutoSkipRule.Companion.fromJson(new JSONObject().put("id", id).put("match", match),
                AutoSkipRuleSource.SUBSCRIPTION, "fixture");
    }

    @Test public void everyRequiredSelectorAndOneAlternativeMustMatchBeforeSelectingTheTarget()
            throws JSONException {
        AutoSkipRuleMatcher engine = new AutoSkipRuleMatcher(1000, 2000);
        AutoSkipRule rule = rule("guarded", new JSONObject()
                .put("gkdSelectors", new JSONArray(List.of("[vid='skip']")))
                .put("requiredGkdSelectors", new JSONArray(List.of("[vid='marker']", "[vid='details']")))
                .put("anyGkdSelectors", new JSONArray(List.of("[vid='first']", "[vid='second']")))
                .put("excludeGkdSelectors", new JSONArray(List.of("[vid='blocked']")))
                .put("text", new JSONArray(List.of("跳过"))));
        AccessibilityNodeInfo root = node("FrameLayout", "root", "", button("skip"));

        assertNull(engine.findMatch(root, List.of(rule)));
        assertEquals(Boolean.FALSE, engine.targetVisible(root, rule));
        shadowOf(root).addChild(node("TextView", "marker", "广告"));
        shadowOf(root).addChild(node("TextView", "second", ""));
        assertNull(engine.findMatch(root, List.of(rule)));

        shadowOf(root).addChild(node("TextView", "details", ""));
        assertEquals(PREFIX + "skip",
                engine.findMatch(root, List.of(rule)).getNode().getViewIdResourceName());
        assertEquals(Boolean.TRUE, engine.targetVisible(root, rule));
        shadowOf(root).addChild(node("TextView", "blocked", ""));
        assertNull(engine.findMatch(root, List.of(rule)));

        AccessibilityNodeInfo noAlternatives = node("FrameLayout", "root", "", button("skip"),
                node("TextView", "marker", "广告"), node("TextView", "details", ""));
        assertNull(engine.findMatch(noAlternatives, List.of(rule)));
        assertEquals(Boolean.FALSE, engine.targetVisible(noAlternatives, rule));
    }

    @Test public void constrainedRulesRejectInvalidExclusionsAndKeepTargetMissesStrict() throws JSONException {
        AutoSkipRuleMatcher engine = new AutoSkipRuleMatcher(1000, 2000);
        AccessibilityNodeInfo root = node("FrameLayout", "root", "", button("skip"),
                node("TextView", "marker", "广告"));
        String legacyOnly = "[text=='跳过']";
        assertNotNull(engine.findMatch(root, List.of(rule("legacy", legacyOnly, ""))));

        JSONObject match = new JSONObject()
                .put("requiredGkdSelectors", new JSONArray(List.of("[vid='marker']")))
                .put("text", new JSONArray(List.of("跳过")));
        for (String target : List.of(legacyOnly, "[vid='missing']", "")) {
            match.put("gkdSelectors", new JSONArray(List.of(target)));
            AutoSkipRule strict = rule("strict", match);
            assertNull(target, engine.findMatch(root, List.of(strict)));
            assertEquals(target, Boolean.FALSE, engine.targetVisible(root, strict));
        }
        match.remove("gkdSelectors");
        assertNull(engine.findMatch(root, List.of(rule("no-target", match))));

        match.put("gkdSelectors", new JSONArray(List.of("[vid='skip']")));
        for (String invalid : List.of("[text=", "")) {
            match.put("excludeGkdSelectors", new JSONArray(List.of(invalid)));
            assertNull(engine.findMatch(root, List.of(rule("bad-exclusion", match))));
        }
    }

    @Test @Config(shadows = CountingNode.class)
    public void unreadableNodesCannotEstablishThatAConstrainedRuleHasNoExclusion() throws JSONException {
        AutoSkipRuleMatcher engine = new AutoSkipRuleMatcher(1000, 2000);
        AccessibilityNodeInfo root = node("FrameLayout", "root", "", button("skip"),
                node("TextView", "marker", "广告"), node("TextView", "ordinary", ""));
        AutoSkipRule guarded = rule("guarded", new JSONObject()
                .put("gkdSelectors", new JSONArray(List.of("[vid='skip']")))
                .put("requiredGkdSelectors", new JSONArray(List.of("[vid='marker']")))
                .put("excludeGkdSelectors", new JSONArray(List.of("[vid='blocked']"))));
        CountingNode counter = Shadow.extract(root);
        counter.unavailable = 2;
        assertNull(engine.findMatch(root, List.of(guarded)));
        assertNull(engine.targetVisible(root, guarded));
        counter.unavailable = -1;
        assertNotNull(engine.findMatch(root, List.of(guarded)));
        assertEquals(Boolean.TRUE, engine.targetVisible(root, guarded));
    }

    @Test public void packageScopeAndSelectorConditionsSurviveRuleJsonRoundTrips() throws JSONException {
        String pkg = "sample.app";
        List<String> required = List.of("[vid='marker']");
        List<String> any = List.of("[vid='first']", "[vid='second']");
        JSONObject match = new JSONObject()
                .put("gkdSelectors", new JSONArray(List.of("[vid='skip']")))
                .put("requiredGkdSelectors", new JSONArray(required))
                .put("anyGkdSelectors", new JSONArray(any))
                .put("excludedPackages", new JSONArray(List.of("blocked.app")));
        AutoSkipRule unbounded = rule("unbounded", match);
        assertNull(roundTrip(unbounded).getMatch().getAllowedPackages());
        assertTrue(unbounded.appliesTo("other.app", null));
        assertFalse(unbounded.appliesTo("blocked.app", null));

        match.put("allowedPackages", new JSONArray());
        AutoSkipRule none = roundTrip(rule("none", match));
        assertEquals(List.of(), none.getMatch().getAllowedPackages());
        assertFalse(none.appliesTo(pkg, null));

        List<String> allowed = List.of(pkg, "blocked.app");
        match.put("allowedPackages", new JSONArray(allowed));
        AutoSkipRule scoped = roundTrip(rule("scoped", match));
        assertEquals(required, scoped.getMatch().getRequiredGkdSelectors());
        assertEquals(any, scoped.getMatch().getAnyGkdSelectors());
        assertEquals(allowed, scoped.getMatch().getAllowedPackages());
        assertEquals(List.of("blocked.app"), scoped.getMatch().getExcludedPackages());
        assertTrue(scoped.appliesTo(pkg, null));
        assertFalse(scoped.appliesTo("blocked.app", null));
        assertFalse(scoped.appliesTo("other.app", null));

        AutoSkipRule specific = AutoSkipRule.Companion.fromJson(scoped.toJson().put("packageName", "other.app"),
                AutoSkipRuleSource.SUBSCRIPTION, "fixture");
        assertFalse(specific.appliesTo(pkg, null));
        assertFalse(specific.appliesTo("other.app", null));

        AutoSkipRuleMatcher engine = new AutoSkipRuleMatcher(1000, 2000);
        AccessibilityNodeInfo root = node("FrameLayout", "root", "", button("skip"),
                node("TextView", "marker", "广告"), node("TextView", "second", ""));
        assertNull(engine.findMatch(root, List.of(none)));
        assertNotNull(engine.findMatch(root, List.of(scoped)));
        root.setPackageName("blocked.app");
        assertNull(engine.findMatch(root, List.of(scoped)));
        assertEquals(Boolean.FALSE, engine.targetVisible(root, scoped));
    }

    private static AutoSkipRule roundTrip(AutoSkipRule rule) throws JSONException {
        return AutoSkipRule.Companion.fromJson(new JSONObject(rule.toJson().toString()), rule.getSource(), rule.getSourceId());
    }

    @Test public void builtInCountdownMatchesTextOrDescriptionWithoutMatchingLongerPhrases() {
        AutoSkipRule builtin = builtinSkip();
        List<String> selectors = builtin.getMatch().getGkdSelectors();
        assertEquals(2, selectors.size());
        for (String source : selectors) {
            assertTrue(Selector.Companion.compile(source) instanceof SelectorCompileResult.Success);
        }
        for (String text : List.of("跳过 3", "5秒 跳過廣告", "Skip Ads", "Skip Ad: 2s",
                "跳过（5秒）", "跳过 (3s)", "5s ｜ 跳过", "3秒 | 跳过广告", "跳 过丨4",
                "广告 · 跳过 3", "跳过[3]", "跳过，3秒", "SKIP AD (3S)", "跳过｜３秒", "跳过\n5s")) {
            assertTrue(text, matcher.hasAny(node("Button", "timer", text), selectors));
        }
        AccessibilityNodeInfo close = node("ImageButton", "close", "");
        close.setContentDescription("跳过广告");
        assertTrue(matcher.hasAny(close, selectors));
        for (String text : List.of("如何跳过广告", "跳过前奏", "跳过尾奏", "跳过片头片尾", "跳过片头...",
                "跳过视频", "跳过诊断，直接反馈", "5秒后可跳过", "跳过并安装", "Skip tutorial", "下载广告")) {
            assertFalse(text, matcher.hasAny(node("TextView", "other", text), selectors));
        }
    }

    private AutoSkipRule builtinSkip() {
        return new AutoSkipRuleRepository(RuntimeEnvironment.getApplication()).rules().stream()
                .filter(r -> r.getId().equals("builtin.skip.top_right")).findFirst().orElseThrow();
    }

    @Test public void lateTencentSplashControlsReachTheActualTapAndVerificationMatcher() {
        AutoSkipRuleMatcher rules = new AutoSkipRuleMatcher(1000, 2000);
        AutoSkipRule skip = builtinSkip();
        for (String pkg : List.of("com.tencent.karaoke", "com.tencent.qqlive")) {
            AccessibilityNodeInfo root = node("FrameLayout", "root", "");
            root.setPackageName(pkg);
            assertNull(rules.findMatch(root, List.of(skip)));
            AccessibilityNodeInfo play = node("Button", "unrelated", pkg.endsWith("karaoke") ? "跳过前奏" : "跳过片头片尾");
            play.setPackageName(pkg);
            shadowOf(root).addChild(play);
            assertNull(rules.findMatch(root, List.of(skip)));
            AccessibilityNodeInfo target = node("TextView", "obfuscated", pkg.endsWith("karaoke") ? "跳过(4s)" : "");
            target.setPackageName(pkg);
            if (pkg.endsWith("qqlive")) target.setContentDescription("3秒｜跳过");
            shadowOf(root).addChild(target);
            AutoSkipMatchResult hit = rules.findMatch(root, List.of(skip));
            assertNotNull(pkg, hit);
            assertEquals(PREFIX + "obfuscated", hit.getNode().getViewIdResourceName());
            assertEquals(850, hit.getPoints().get(0).x);
            assertEquals(130, hit.getPoints().get(0).y);
            assertEquals(Boolean.TRUE, rules.targetVisible(root, skip));
        }
    }

    @Test public void marketRequiresTheSpecificVisibleClickableSplashCountdown() {
        String market = "com.xiaomi.market";
        String id = market + ":id/mimo_splash_skip_count_down";
        AutoSkipRule skip = builtinSkip();
        AutoSkipRuleMatcher rules = new AutoSkipRuleMatcher(1000, 2000);
        AccessibilityNodeInfo root = node("FrameLayout", "root", "");
        root.setPackageName(market);
        AccessibilityNodeInfo timer = node("View", "timer", "4");
        timer.setPackageName(market);
        timer.setViewIdResourceName(id);
        timer.setClickable(true);
        timer.setEnabled(true);
        shadowOf(root).addChild(timer);
        AutoSkipMatchResult result = rules.findMatch(root, List.of(skip));
        assertNotNull(result);
        assertEquals(id, result.getNode().getViewIdResourceName());
        assertEquals(Boolean.TRUE, rules.targetVisible(root, skip));
        for (String other : List.of("provision_skip", "skip", "mimo_reward_skip", "tv_skip_count")) {
            timer.setViewIdResourceName(market + ":id/" + other);
            assertNull(other, rules.findMatch(root, List.of(skip)));
        }
        timer.setText("跳过");
        for (String setup : List.of("provision_skip", "provision_install_or_skip", "query_skip", "btn_ota_recommend_skip")) {
            timer.setViewIdResourceName(market + ":id/" + setup);
            assertNull(setup, rules.findMatch(root, List.of(skip)));
        }
        timer.setViewIdResourceName(id);
        timer.setText("5秒后可跳过");
        assertNull(rules.findMatch(root, List.of(skip)));
        timer.setText("");
        assertNotNull(rules.findMatch(root, List.of(skip)));
        timer.setContentDescription("安装");
        assertNull(rules.findMatch(root, List.of(skip)));
        timer.setContentDescription("");
        timer.setEnabled(false);
        assertNull(rules.findMatch(root, List.of(skip)));
        timer.setEnabled(true);
        timer.setClickable(false);
        assertNull(rules.findMatch(root, List.of(skip)));
        timer.setClickable(true);
        timer.setVisibleToUser(false);
        assertNull(rules.findMatch(root, List.of(skip)));
        timer.setVisibleToUser(true);
        root.setPackageName("other.app");
        assertNull(rules.findMatch(root, List.of(skip)));
        root.setPackageName(market);
        timer.setBoundsInScreen(new Rect(0, 0, 900, 700));
        assertNull(rules.findMatch(root, List.of(skip)));
    }

    @Test public void importedJson5GroupExclusionsAndMarkedTargetsReachTheRuleMatcher() {
        String subscription = """
                {apps: [{id: 'sample.app', groups: [{
                  key: 1, name: '关闭广告', excludeMatches: ["[vid='blocked']"],
                  rules: [{key: 2, matches: ["@FrameLayout[vid='card'] > Button[text='跳过']"]}],
                }]}]}
                """;
        List<AutoSkipRule> rules = AutoSkipRuleParser.INSTANCE.parseRules(
                subscription, AutoSkipRuleSource.SUBSCRIPTION, "source");
        assertEquals(1, rules.size());
        assertEquals("sample.app", rules.get(0).getPackageName());
        AutoSkipRuleMatcher engine = new AutoSkipRuleMatcher(1000, 2000);
        AccessibilityNodeInfo card = node("FrameLayout", "card", "", button("skip"));
        AccessibilityNodeInfo root = node("LinearLayout", "root", "", card);
        assertEquals(PREFIX + "card", engine.findMatch(root, rules).getNode().getViewIdResourceName());
        shadowOf(root).addChild(node("TextView", "blocked", ""));
        assertNull(engine.findMatch(root, rules));
    }

    @Implements(AccessibilityNodeInfo.class)
    public static class CountingNode extends ShadowAccessibilityNodeInfo {
        final List<Integer> reads = new ArrayList<>();
        int unavailable = -1;

        @Implementation @Override protected AccessibilityNodeInfo getChild(int index) {
            reads.add(index);
            return index == unavailable ? null : super.getChild(index);
        }
    }

    @Test @SuppressWarnings("deprecation")
    public void overlayOrInactiveWindowCannotProveThatTheAdWindowIsGone() {
        AccessibilityWindowInfo ad = AccessibilityWindowInfo.obtain();
        shadowOf(ad).setId(1);
        AccessibilityWindowInfo next = AccessibilityWindowInfo.obtain();
        shadowOf(next).setId(2);
        shadowOf(next).setActive(true);
        shadowOf(next).setType(AccessibilityWindowInfo.TYPE_APPLICATION);
        assertFalse(AutoSkipEngineKt.isWindowReplaced(List.of(), 1, 2));
        assertFalse(AutoSkipEngineKt.isWindowReplaced(List.of(ad, next), 1, 2));
        assertTrue(AutoSkipEngineKt.isWindowReplaced(List.of(next), 1, 2));
        shadowOf(next).setActive(false);
        assertFalse(AutoSkipEngineKt.isWindowReplaced(List.of(next), 1, 2));
        shadowOf(next).setActive(true);
        shadowOf(next).setType(AccessibilityWindowInfo.TYPE_SYSTEM);
        assertFalse(AutoSkipEngineKt.isWindowReplaced(List.of(next), 1, 2));
    }

    @Test @Config(shadows = CountingNode.class)
    public void verificationDistinguishesMissingTargetsFromUnreadableNodes() throws JSONException {
        AutoSkipRuleMatcher rules = new AutoSkipRuleMatcher(1000, 2000);
        AccessibilityNodeInfo root = node("FrameLayout", "root", "",
                node("TextView", "title", "标题"), button("skip"));
        CountingNode counter = Shadow.extract(root);
        for (String selector : List.of("[vid='skip']", "[text=='跳过']", "")) {
            AutoSkipRule skip = rule("skip", selector, "");
            counter.unavailable = 1;
            assertNull(selector, rules.targetVisible(root, skip));
            counter.unavailable = -1;
            assertEquals(selector, Boolean.TRUE, rules.targetVisible(root, skip));
            AccessibilityNodeInfo home = node("FrameLayout", "home", "", node("TextView", "title", "首页"));
            assertEquals(selector, Boolean.FALSE, rules.targetVisible(home, skip));
            home.setVisibleToUser(false);
            assertNull(selector, rules.targetVisible(home, skip));
            assertNull(selector, rules.targetVisible(node("FrameLayout", "empty", ""), skip));
        }
    }

    @Test @Config(shadows = CountingNode.class)
    public void stopsReadingAtFirstTargetAndCachesMissingSlotsOnlyWithinTheSnapshot() {
        AccessibilityNodeInfo root = node("FrameLayout", "root", "", button("first"), button("last"));
        CountingNode counter = Shadow.extract(root);
        GkdSelectorSnapshot first = matcher.snapshot(root);
        assertFalse(matcher.hasAny(first, List.of("[text=")));
        assertFalse(matcher.findFirst(first, List.of("[text="), true, null).getAttempted());
        assertTarget(first, "[parent=null]", "root");
        assertTrue(counter.reads.isEmpty());
        assertTarget(first, "Button", "first");
        assertTrue(matcher.hasAny(first, List.of("[vid='first']")));
        assertEquals(List.of(0), counter.reads);

        counter.unavailable = 0;
        counter.reads.clear();
        GkdSelectorSnapshot next = matcher.snapshot(root);
        assertTarget(next, "Button[index=1]", "last");
        assertTarget(next, "[getChild(0)=null][getChild(1).vid='last']", "root");
        assertEquals(List.of(0, 1), counter.reads);
    }

    @Test public void repeatedNodesDoNotCreateFalseDescendantsOrHideLaterSiblings() {
        AccessibilityNodeInfo root = node("FrameLayout", "root", "");
        shadowOf(root).addChild(root);
        shadowOf(root).addChild(button("last"));
        GkdSelectorSnapshot snapshot = matcher.snapshot(root);
        assertFalse(matcher.hasAny(snapshot, List.of("[depth>1]")));
        assertTarget(snapshot, "Button[index=1]", "last");
    }

    @Test public void snapshotKeepsChildAndDescendantLimitsWithoutRecursiveTraversal() {
        AccessibilityNodeInfo wide = node("FrameLayout", "root", "");
        for (int i = 0; i <= 512; i++) shadowOf(wide).addChild(button("child" + i));
        GkdSelectorSnapshot many = matcher.snapshot(wide);
        assertFalse(matcher.hasAny(many, List.of("[vid='absent']")));
        assertTrue(many.getIncomplete());
        assertTarget(many, "Button[index=511]", "child511");
        assertFalse(matcher.hasAny(many, List.of("Button[index=512]", "[getChild(512)!=null]")));

        AccessibilityNodeInfo deep = node("FrameLayout", "root", "");
        AccessibilityNodeInfo parent = deep;
        for (int i = 1; i <= 4097; i++) {
            AccessibilityNodeInfo next = node("FrameLayout", "node" + i, "");
            shadowOf(parent).addChild(next);
            parent = next;
        }
        GkdSelectorSnapshot chain = matcher.snapshot(deep);
        assertTarget(chain, "[depth=4096]", "node4096");
        assertFalse(matcher.hasAny(chain, List.of("[depth>4096]")));
        assertTarget(chain, "[depth=1]", "node1");
    }
}
