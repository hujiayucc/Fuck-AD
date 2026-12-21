package com.hujiayucc.hook.autoskip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoSkipJson5Test {
    @Test
    fun parsesJson5SyntaxInSingleLocalRule() {
        val input = "\uFEFF" + """
            // The URL contains literal comment delimiters.
            {
                \u0069d: 'example.skip',
                name: 'https://example.test/rules.json5?query=/*literal*/&name=O\'Brien',
                priority: +0x10,
                cooldownMs: 3000.,
                delayMs: .5e3,
                match: {
                    text: ['\x53kip', '\u8DF3过', 'Skip\
            now',], // Trailing commas are allowed.
                },
                metadata: { min: -Infinity, max: +Infinity, unknown: NaN, },
            }
        """.trimIndent()

        val parsed = requireNotNull(AutoSkipRuleParser.parseSingleRule(input, AutoSkipRuleSource.LOCAL, "local"))
        assertEquals("example.skip", parsed.id)
        assertEquals("https://example.test/rules.json5?query=/*literal*/&name=O'Brien", parsed.name)
        assertEquals(16, parsed.priority)
        assertEquals(3000L, parsed.cooldownMs)
        assertEquals(500L, parsed.delayMs)
        assertEquals(listOf("Skip", "跳过", "Skipnow"), parsed.match.text)
        assertEquals(listOf(parsed), AutoSkipRuleParser.parseRules(input, AutoSkipRuleSource.LOCAL, "local"))
    }

    @Test
    fun preservesStrictJsonAndLegacyBacktickStrings() {
        val strict = """{"id":"strict","match":{"text":["Skip"]}}"""
        val quoted = """
            /* A backtick in a comment: ` */
            {
                id: `legacy`,
                name: `Label "\`" \\ https://example.test/a`,
                match: { text: ["Skip ` now"], },
            }
        """.trimIndent()

        val rules = AutoSkipRuleParser.parseRules("[$strict, $quoted,]", AutoSkipRuleSource.LOCAL, "local")
        assertEquals(listOf("strict", "legacy"), rules.map { it.id })
        assertEquals(listOf("Skip"), rules[0].match.text)
        assertEquals("Label \"`\" \\ https://example.test/a", rules[1].name)
        assertEquals(listOf("Skip ` now"), rules[1].match.text)
    }

    @Test
    fun parsesScopedGkdAppsAndGlobalGroups() {
        val appShort = """[text="关闭"]"""
        val appAny = listOf("""[vid="close"]""", """[text="Dismiss"]""")
        val appObject = """[vid="exact"]"""
        val global = listOf("""[text="Skip"]""", """[vid="dismiss"]""")
        val input = """
            {
                id: 100,
                name: 'Example subscription',
                apps: [
                    { id: 'android', groups: [{ key: 1, rules: '$appShort', }], },
                    { id: 'com.example.app', groups: [{
                        key: 2,
                        rules: [
                            { key: 0, anyMatches: ['${appAny[0]}', '${appAny[1]}'], },
                            { key: 1, matches: '$appObject', anyMatches: ['$appShort'], },
                        ],
                    }], },
                    { groups: [{ rules: '$appShort' }], },
                ],
                globalGroups: [{ key: 3, rules: [['${global[0]}', '${global[1]}']], }],
            }
        """.trimIndent()

        val rules = AutoSkipRuleParser.parseRules(input, AutoSkipRuleSource.SUBSCRIPTION, "feed")
        assertEquals(listOf("android", "com.example.app", "com.example.app", "*"), rules.map { it.packageName })
        assertEquals(listOf(listOf(appShort), appAny, listOf(appObject), listOf(global.last())), rules.map { it.match.gkdSelectors })
        assertEquals(listOf(appShort), rules[2].match.anyGkdSelectors)
        assertEquals(global.dropLast(1), rules[3].match.requiredGkdSelectors)
        assertTrue(rules.all { it.source == AutoSkipRuleSource.SUBSCRIPTION && it.sourceId == "feed" })
    }

    @Test
    fun extractsSubscriptionNameFromRuleCollectionsAndDataWrappers() {
        val input = """
            { name: 'Envelope', data: {
                name: '\t Example\r\n subscription\u2028Rules ',
                rules: [{ id: 'native', name: 'Skip button', source: 'builtin', sourceId: 'spoofed',
                    match: { text: 'Skip' } }],
            } }
        """.trimIndent()
        val wrapped = AutoSkipRuleParser.parseSubscriptionRules(input, "feed")
        assertEquals("Example subscription Rules", wrapped.subscriptionName)
        assertEquals("Skip button", wrapped.rules.single().name)
        assertEquals(AutoSkipRuleSource.SUBSCRIPTION, wrapped.rules.single().source)
        assertEquals("feed", wrapped.rules.single().sourceId)

        val strict = """{"name":"Root feed","data":[{"id":"native","match":{"text":"Skip"}}]}"""
        assertEquals("Root feed", AutoSkipRuleParser.parseSubscriptionRules(strict, "feed").subscriptionName)
        val gkd = """{data: {name: 'GKD feed', apps: [{id: 'example.app', groups: [{rules: '[vid="close"]'}]}]}}"""
        assertEquals("GKD feed", AutoSkipRuleParser.parseSubscriptionRules(gkd, "feed").subscriptionName)
    }

    @Test
    fun doesNotUseStandaloneRuleOrApplicationNamesAsSubscriptionName() {
        val documents = listOf(
            """{id: 'native', name: 'Native rule', match: {text: 'Skip'}}""",
            """{name: 'External rule', matches: '[vid="close"]'}""",
            """{id: 'example.app', name: 'App name', groups: [{rules: '[vid="close"]'}]}""",
        )
        for (document in documents) {
            for (input in listOf(document, "{data: $document}", "[$document]")) {
                val parsed = AutoSkipRuleParser.parseSubscriptionRules(input, "feed")
                assertEquals(1, parsed.rules.size)
                assertEquals("", parsed.subscriptionName)
            }
        }
    }

    @Test
    fun capsSubscriptionNameWithoutSplittingSurrogatePairs() {
        val prefix = "x".repeat(119)
        val input = """{name: '$prefix😀tail', rules: [{id: 'rule', match: {text: 'Skip'}}]}"""
        val parsed = AutoSkipRuleParser.parseSubscriptionRules(input, "feed")
        assertEquals(prefix, parsed.subscriptionName)
        assertEquals(1, parsed.rules.size)
    }

    @Test
    fun parsesStandaloneExternalRuleWithExplicitPackage() {
        val input = """{ id: 'direct.rule', pkg: 'android', matches: '[text="Skip"]', }"""
        val single = requireNotNull(AutoSkipRuleParser.parseSingleRule(input, AutoSkipRuleSource.LOCAL, "local"))
        assertEquals("android", single.packageName)
        assertEquals(listOf("""[text="Skip"]"""), single.match.gkdSelectors)
        assertEquals(listOf(single), AutoSkipRuleParser.parseRules(input, AutoSkipRuleSource.LOCAL, "local"))
    }

    @Test
    fun keepsRuleCollectionIdsSeparateFromApplicationIds() {
        val input = """
            {
                id: 'feed',
                data: {
                    id: 'batch',
                    rules: [{ id: 'native.rule', packageName: 'example.test', match: { text: 'Skip' } }],
                },
            }
        """.trimIndent()
        val rules = AutoSkipRuleParser.parseRules(input, AutoSkipRuleSource.SUBSCRIPTION, "feed")
        assertEquals("native.rule", rules.single().id)
        assertEquals("example.test", rules.single().packageName)
        assertEquals(listOf("Skip"), rules.single().match.text)

        val platform = """{ id: 'android', rules: '[text="Skip"]' }"""
        val platformRules = AutoSkipRuleParser.parseRules(platform, AutoSkipRuleSource.LOCAL, "local")
        assertEquals("android", platformRules.single().packageName)
    }

    @Test
    fun reservesExplicitKeysBeforeAssigningMissingGroupAndRuleIds() {
        val input = """
            { apps: [{ id: 'example.app', groups: [
                { rules: [
                    { matches: '[text="Original rule index"]' },
                    '[text="Rule index collision"]',
                    { id: 1, matches: '[text="Explicit rule index"]' },
                    { key: 4, matches: '[text="Explicit next rule index"]' },
                ] },
                { rules: '[text="Group index collision"]' },
                { key: 1, rules: '[text="Explicit group index"]' },
                { id: 4, rules: '[text="Explicit next group index"]' },
            ] }] }
        """.trimIndent()

        val rules = AutoSkipRuleParser.parseRules(input, AutoSkipRuleSource.SUBSCRIPTION, "feed")
        val prefix = "feed.example.app."
        assertEquals(
            listOf("0.0", "0.5", "0.1", "0.4", "5.0", "1.0", "4.0").map { prefix + it },
            rules.map { it.id }
        )
    }

    @Test
    fun rejectsDuplicateExplicitGkdRuleIds() {
        val input = """
            { apps: [{ id: 'example.app', groups: [{ key: 2, rules: [
                { key: 1, matches: '[text="Skip"]' },
                { id: 1, matches: '[text="Close"]' },
            ] }] }] }
        """.trimIndent()
        assertTrue(AutoSkipRuleParser.parseRules(input, AutoSkipRuleSource.SUBSCRIPTION, "feed").isEmpty())
    }

    @Test
    fun keepsDuplicateSubscriptionRuleIdsInvalid() {
        val input = """[
            { id: 'same', match: { text: ['Skip'] } },
            { id: 'same', match: { text: ['Close'] } },
        ]"""
        assertTrue(AutoSkipRuleParser.parseRules(input, AutoSkipRuleSource.SUBSCRIPTION, "feed").isEmpty())
        val local = AutoSkipRuleParser.parseRules(input, AutoSkipRuleSource.LOCAL, "local")
        assertEquals(listOf("Skip"), local.single().match.text)
    }

    @Test
    fun preservesOrderedRequirementsAndAnyConditions() {
        val required = listOf("""[text="Case"]""", """[text="case"]""")
        val target = """[vid="close"]"""
        val alternative = """[vid="ad"]"""
        val longSelector = """[text="${"x".repeat(700)}"]"""
        val input = """
            {
                matches: ['${required[0]}', '${required[1]}', '$longSelector', '$target'],
                anyMatches: ['$alternative'],
                quickFind: 'Skip',
                excludeMatches: ['[text="Excluded"]'],
            }
        """.trimIndent()

        val rule = requireNotNull(AutoSkipRuleParser.parseSingleRule(input, AutoSkipRuleSource.LOCAL, "local"))
        assertEquals(required + longSelector, rule.match.requiredGkdSelectors)
        assertEquals(listOf(target), rule.match.gkdSelectors)
        assertEquals(listOf(alternative), rule.match.anyGkdSelectors)
        assertEquals(listOf("""[text="Excluded"]"""), rule.match.excludeGkdSelectors)
        assertTrue(rule.match.text.isEmpty())
    }

    @Test
    fun keepsGlobalAllowAndExcludeConstraintsAtBothLevels() {
        val input = """
            { globalGroups: [
                { key: 0, matchAnyApp: false, apps: [
                    { id: 'enabled.app', enable: true },
                    { id: 'excluded.app', enable: false },
                    { id: 'activity.app', enable: true, activityIds: ['.SomeActivity'] },
                    { id: 'version.app', versionCode: { min: 100 } },
                ], rules: [{ matches: '[vid="close"]' }] },
                { key: 1, matches: '[vid="close"]', apps: [{ id: 'group.excluded', enable: false }],
                    rules: [{ matchAnyApp: false }, {
                        matchAnyApp: false,
                        apps: [{ id: 'rule.allowed' }, { id: 'rule.excluded', enable: false }],
                    }],
                },
                { key: 2, matchAnyApp: false, matches: '[vid="close"]' },
                { key: 3, matches: '[vid="close"]', apps: [{ id: 'globally.excluded', enable: false }] },
            ] }
        """.trimIndent()

        val rules = AutoSkipRuleParser.parseRules(input, AutoSkipRuleSource.SUBSCRIPTION, "feed")
        assertEquals(5, rules.size)
        assertEquals(listOf("enabled.app"), rules[0].match.allowedPackages)
        assertEquals(listOf("excluded.app", "activity.app", "version.app"), rules[0].match.excludedPackages)
        assertEquals(emptyList<String>(), rules[1].match.allowedPackages)
        assertEquals(listOf("rule.allowed"), rules[2].match.allowedPackages)
        assertEquals(listOf("group.excluded", "rule.excluded"), rules[2].match.excludedPackages)
        assertEquals(emptyList<String>(), rules[3].match.allowedPackages)
        assertNull(rules[4].match.allowedPackages)
        assertEquals(listOf("globally.excluded"), rules[4].match.excludedPackages)
        for (rule in rules) {
            val imported = AutoSkipRuleParser.parseSingleRule(rule.toJson().toString(), rule.source, rule.sourceId)
            assertEquals(rule, imported)
        }
    }

    @Test
    fun rejectsNativeExclusionOnlyRulesAndMalformedSelectorFields() {
        val oversized = "x".repeat(4097)
        val invalid = listOf(
            """{ id: 'rule', match: { excludeText: ['Skip'] }, text: 'Skip' }""",
            """{ id: 'rule', match: { text: [{ excludeText: 'Skip' }] } }""",
            """{ id: 'rule', selector: { text: 'Skip' } }""",
            """{ matches: [{ text: 'Skip' }, '[vid="target"]'] }""",
            """{ matches: ['[vid="target"]', '$oversized'] }""",
            """{ matches: '[vid="target"]', excludeMatches: [{ text: 'Skip' }] }""",
        )
        for (input in invalid) {
            assertNull(AutoSkipRuleParser.parseSingleRule(input, AutoSkipRuleSource.LOCAL, "local"))
            assertTrue(AutoSkipRuleParser.parseRules(input, AutoSkipRuleSource.LOCAL, "local").isEmpty())
            assertTrue(AutoSkipRuleParser.parseRules("[$input]", AutoSkipRuleSource.LOCAL, "local").isEmpty())
        }
    }

    @Test
    fun appliesAnIndependentExpansionBudgetToInheritedActivities() {
        val activities = List(40) { index -> "'.Activity${"x".repeat(80)}$index'" }.joinToString(",")
        fun document(count: Int): String {
            val rules = List(count) { """'[vid="close"]'""" }.joinToString(",")
            return """{ apps: [{ id: 'example.app', groups: [{ activityIds: [$activities], rules: [$rules] }] }] }"""
        }

        val fitting = document(10)
        assertEquals(10, AutoSkipRuleParser.parseRules(fitting, AutoSkipRuleSource.LOCAL, "local").size)
        assertTrue(AutoSkipRuleParser.parseRules(document(1500), AutoSkipRuleSource.LOCAL, "local").isEmpty())
        assertEquals(10, AutoSkipRuleParser.parseRules(fitting, AutoSkipRuleSource.LOCAL, "local").size)
    }

    @Test
    fun countsInheritedPackageScopeForEveryExpandedRule() {
        val apps = List(1000) { index -> "{ id: 'a.p$index' }" }.joinToString(",")
        val rules = List(300) { """'[vid="close"]'""" }.joinToString(",")
        val input = """{ globalGroups: [{ matchAnyApp: false, apps: [$apps], rules: [$rules] }] }"""
        assertTrue(AutoSkipRuleParser.parseRules(input, AutoSkipRuleSource.SUBSCRIPTION, "feed").isEmpty())
    }

    @Test
    fun rejectsTooManyDelimitedActivitiesBeforeCreatingNativeRule() {
        val activity = ".Activity,".repeat(150)
        val input = """{ id: 'native', activity: '$activity', match: { text: 'Skip' } }"""
        assertNull(AutoSkipRuleParser.parseSingleRule(input, AutoSkipRuleSource.LOCAL, "local"))
        assertTrue(AutoSkipRuleParser.parseRules(input, AutoSkipRuleSource.LOCAL, "local").isEmpty())
    }

    @Test
    fun rejectsSyntaxErrorsAndExcessiveNesting() {
        val native = """{id: 'rule', match: {text: ['Skip']}"""
        val invalid = listOf(
            "",
            "null",
            native,
            "$native} trailing",
            "$native} /* unfinished",
            "$native, deep: " + "[".repeat(2048) + "0" + "]".repeat(2048) + "}",
        )
        for (input in invalid) {
            assertNull(AutoSkipRuleParser.parseSingleRule(input, AutoSkipRuleSource.LOCAL, "local"))
            assertTrue(AutoSkipRuleParser.parseRules(input, AutoSkipRuleSource.SUBSCRIPTION, "feed").isEmpty())
        }
    }
}
