package com.hujiayucc.hook.autoskip

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.os.CancellationSignal
import android.os.Looper
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import com.hujiayucc.hook.R
import com.hujiayucc.hook.data.Data
import com.hujiayucc.hook.databinding.DialogAutoSkipRuleEditorBinding
import com.hujiayucc.hook.ui.activity.AutoSkipRulesActivity
import com.hujiayucc.hook.ui.activity.buildLocalRuleJson
import com.hujiayucc.hook.ui.activity.setupRuleEditor
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RuleImportHostTest {
    private lateinit var context: Context
    private lateinit var repo: AutoSkipRuleRepository
    private lateinit var store: RuleDataStore
    private val file = Uri.parse("content://rules.provider/document/sample.json5")
    private val text = """{id:'keep',packageName:'example.app',match:{text:['Skip',]},}"""

    class RuleFileProvider : CallProvider() {
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(File(requireNotNull(context).cacheDir, "sample.json5"), ParcelFileDescriptor.MODE_READ_ONLY)
    }
    private val document get() = File(context.cacheDir, "sample.json5")

    @Before fun setup() {
        context = RuntimeEnvironment.getApplication()
        Robolectric.setupContentProvider(RuleFileProvider::class.java, file.authority)
        ReflectionHelpers.setStaticField(Data::class.java, "cachedLocalPrefs", null)
        ReflectionHelpers.setStaticField(AutoSkipRuleStorage::class.java, "store", null)
        Data.invalidateRemote()
        AccessFixture.sponsor()
        repo = AutoSkipRuleRepository(context)
        store = AutoSkipRuleStorage.get(context)
    }

    @After fun cleanup() {
        AccessFixture.clear()
        ReflectionHelpers.setStaticField(AutoSkipRuleStorage::class.java, "store", null)
    }

    @Test fun fileAndTextPreviewMergeWithoutRemovingOtherRules() {
        val input = """[
            // Multi-rule input may contain both JSON and JSON5
            {id:'new', packageName:'example.app', source:'builtin',match:{text:['Next']}},
            {"id":"replace","match":{"text":["Close"]}},
        ]"""
        assertTrue(repo.importLocalRules("[$text,{id:'replace',match:{text:['Before']}}]").success)
        val before = store.read()
        document.writeText("\uFEFF" + input)
        val fromFile = repo.prepareLocalImport(file)
        val fromText = repo.prepareLocalImport(input)
        assertSame(before, store.read())
        assertEquals(fromText.result, fromFile.result)
        assertEquals(1, fromFile.result.added)
        assertEquals(1, fromFile.result.changed)
        assertEquals(0, fromFile.result.removed)
        assertTrue(fromFile.applyUpdate().success)
        assertFalse(fromText.applyUpdate().success)
        val saved = store.read()
        assertEquals(listOf("keep", "replace", "new"), saved.local.map { it.id })
        assertEquals(listOf("Close"), saved.local[1].match.text)
        assertTrue(saved.local.all { it.source == AutoSkipRuleSource.LOCAL && it.sourceId == "local" })
        assertTrue(saved.sources.isEmpty())
        assertTrue(repo.prepareLocalImport(input).applyUpdate().success)
        assertSame(saved, store.read())
    }

    @Test fun badDocumentsAndRevokedAccessDoNotWriteRules() {
        val before = store.read()
        assertThrows(IllegalArgumentException::class.java) { repo.prepareLocalImport("{id: ") }
        assertThrows(IllegalArgumentException::class.java) { repo.prepareLocalImport("[]") }
        assertThrows(IllegalArgumentException::class.java) { repo.prepareLocalImport("例".repeat(3_500_000)) }
        val exclusionsOnly = """{id:'invalid',packageName:'example.app',match:{excludeText:['Skip']}}"""
        assertFalse(repo.saveLocalRule(exclusionsOnly).success)
        assertThrows(IllegalArgumentException::class.java) { repo.prepareLocalImport(exclusionsOnly) }
        document.writeBytes(ByteArray(10 * 1024 * 1024 + 1))
        assertThrows(IllegalArgumentException::class.java) { repo.prepareLocalImport(file) }
        document.writeBytes(byteArrayOf(0xC3.toByte(), 0x28))
        assertThrows(IllegalArgumentException::class.java) { repo.prepareLocalImport(file) }
        val cancelled = CancellationSignal().apply { cancel() }
        assertThrows(OperationCanceledException::class.java) { repo.prepareLocalImport(file, cancelled) }
        assertThrows(OperationCanceledException::class.java) { repo.prepareLocalImport(text, cancelled) }
        val preview = repo.prepareLocalImport(text)
        AccessFixture.clear()
        assertThrows(IllegalStateException::class.java) { assertFalse(preview.applyUpdate().success) }
        assertThrows(IllegalStateException::class.java) { repo.prepareLocalImport(file) }
        assertSame(before, store.read())
    }

    @Test fun acceptsExactlyTenMiBAndDoesNotCommitOnPreview() {
        document.writeText(text.padStart(10 * 1024 * 1024))
        assertEquals(1, repo.prepareLocalImport(file).result.added)
        assertTrue(store.read().local.isEmpty())
    }

    @Test fun visualEditPreservesImportedConditionsAndPackageRestrictions() {
        val json = """{
            globalGroups: [{key:1, matchAnyApp:false, apps:[{id:'example.app'}], rules:[{
                matches:['[text="Ad"]','[text="Skip"]'], anyMatches:'[text="Video"]'
            }]}]
        }"""
        Robolectric.buildActivity(AutoSkipRulesActivity::class.java).use { controller ->
            val screen = controller.setup().get()
            AccessFixture.sponsor()
            assertTrue(repo.importLocalRules(json).success)
            val rule = store.read().local.single()
            val editor = DialogAutoSkipRuleEditorBinding.inflate(screen.layoutInflater)
            screen.setupRuleEditor(editor, rule)
            editor.ruleNameInput.setText("Updated")
            assertTrue(repo.saveLocalRule(buildLocalRuleJson(editor, rule), rule.id).success)
            val saved = store.read().local.single()
            assertEquals("Updated", saved.name)
            assertEquals(rule.match, saved.match)
            assertTrue(saved.appliesTo("example.app", null))
            assertFalse(saved.appliesTo("other.app", null))
        }
    }

    private fun chooseImport(screen: AutoSkipRulesActivity, option: Int) {
        val menu = PopupMenu(screen, screen.window.decorView).menu
        assertTrue(screen.onCreateOptionsMenu(menu))
        assertFalse((0 until menu.size()).any { menu.getItem(it).title == screen.getString(R.string.auto_skip_add_local_rule) })
        assertTrue(screen.onOptionsItemSelected(requireNotNull(menu.findItem(R.id.menu_import_rules))))
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val list = dialog.listView
        val index = (0 until list.count).single { list.getItemAtPosition(it) == screen.getString(option) }
        assertTrue(list.performItemClick(null, index, list.getItemIdAtPosition(index)))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun await(condition: () -> Boolean) {
        repeat(250) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(20)
        }
        fail("Timed out waiting for the rule import dialog")
    }

    private fun awaitPreview(screen: AutoSkipRulesActivity): AlertDialog {
        await {
            val dialog = ShadowDialog.getLatestDialog() as? AlertDialog
            dialog?.isShowing == true && dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.text ==
                screen.getString(R.string.auto_skip_import_confirm)
        }
        return ShadowDialog.getLatestDialog() as AlertDialog
    }

    @Test fun visualEditorIsAvailableFromImportMenu() {
        Robolectric.buildActivity(AutoSkipRulesActivity::class.java).use { controller ->
            val screen = controller.setup().get()
            AccessFixture.sponsor()
            chooseImport(screen, R.string.auto_skip_visual_rule_editor)
            val editor = ShadowDialog.getLatestDialog() as AlertDialog
            assertNotNull(editor.findViewById<EditText>(R.id.rule_id_input))
            editor.cancel()
            assertTrue(store.read().local.isEmpty())
        }
    }

    @Test fun textInputSurvivesErrorsAndCancelledPreview() {
        Robolectric.buildActivity(AutoSkipRulesActivity::class.java).use { controller ->
            val screen = controller.setup().get()
            AccessFixture.sponsor()
            chooseImport(screen, R.string.auto_skip_import_text)
            val editor = ShadowDialog.getLatestDialog() as AlertDialog
            val input = requireNotNull(editor.findViewById<EditText>(R.id.import_input))
            val preview = editor.getButton(DialogInterface.BUTTON_POSITIVE)
            input.setText("{bad")
            preview.performClick()
            await { preview.isEnabled && input.isEnabled }
            assertEquals("{bad", input.text.toString())
            input.setText(text)
            preview.performClick()
            awaitPreview(screen).cancel()
            await { preview.isEnabled && input.isEnabled }
            assertTrue(store.read().local.isEmpty())
            assertEquals(text, input.text.toString())
            preview.performClick()
            awaitPreview(screen).getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            await { store.read().local.singleOrNull()?.id == "keep" }
        }
    }

    @Test fun pickerCancelDoesNothingAndFileRequiresConfirmation() {
        Robolectric.buildActivity(AutoSkipRulesActivity::class.java).use { controller ->
            val screen = controller.setup().get()
            AccessFixture.sponsor()
            chooseImport(screen, R.string.auto_skip_import_file)
            val first = shadowOf(screen).nextStartedActivityForResult
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, first.intent.action)
            shadowOf(screen).receiveResult(first.intent, Activity.RESULT_CANCELED, Intent())
            assertTrue(store.read().local.isEmpty())
            document.writeText(text)
            chooseImport(screen, R.string.auto_skip_import_file)
            val second = shadowOf(screen).nextStartedActivityForResult
            shadowOf(screen).receiveResult(second.intent, Activity.RESULT_OK, Intent().setData(file))
            val preview = awaitPreview(screen)
            assertTrue(store.read().local.isEmpty())
            preview.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            await { store.read().local.singleOrNull()?.id == "keep" }
        }
    }
}
