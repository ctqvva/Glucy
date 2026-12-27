package tk.glucodata.ui.journal

import android.content.ServiceConnection
import android.app.ActivityManager
import android.content.Context
import android.os.Handler
import android.os.Message
import android.os.Messenger
import android.content.Intent
import android.graphics.Bitmap
import android.os.Looper
import androidx.camera.view.PreviewView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.Applic
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.ui.JugglucoTheme
import tk.glucodata.ui.ThemeMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], application = MealPhotoDialogTests.TestApplication::class, qualifiers = "en-w360dp-h760dp-xhdpi")
class MealPhotoDialogTests {
    class TestApplication : Applic() {
        override fun onCreate() = Unit
        var remote: Messenger? = null
        var binds = 0
        var unbinds = 0
        private var connection: ServiceConnection? = null

        override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int): Boolean {
            if (intent.component?.className != MealInferenceService::class.java.name)
                return super.bindService(intent, conn, flags)
            val service = remote ?: return false
            binds++
            connection = conn
            Handler(Looper.getMainLooper()).post { conn.onServiceConnected(intent.component!!, service.binder) }
            return true
        }

        override fun unbindService(conn: ServiceConnection) {
            if (conn !== connection) return super.unbindService(conn)
            unbinds++
            connection = null
        }
    }
    @get:Rule val compose = createComposeRule()

    private fun capture(name: String) {
        val file = File("build/reports/meal-photo/$name.png")
        file.parentFile?.mkdirs()
        file.outputStream().use {
            compose.onNode(isDialog()).captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    private val photos = MealPhotoState()

    @Composable
    private fun FoodEntry() {
        JournalEntrySheet(
            unit = "mmol/L", selectedTimestamp = 1L, insulinPresets = emptyList(),
            initialType = JournalEntryType.CARBS, photoState = photos,
            onDismiss = { error("Photo dismissed the editor") },
            onSave = { error("Photo must never save a meal") },
            sensorSerialProvider = { null }
        )
    }

    private fun assertOnlyCameraPermissionRequested() {
        val app = shadowOf(RuntimeEnvironment.getApplication())
        val request = requireNotNull(app.nextStartedActivity)
        assertEquals("android.content.pm.action.REQUEST_PERMISSIONS", request.action)
        assertEquals(listOf(android.Manifest.permission.CAMERA),
            request.getStringArrayExtra("android.content.pm.extra.REQUEST_PERMISSIONS_NAMES")?.toList())
        assertNull(app.peekNextStartedActivity())
    }

    private fun assertInEditor(label: String) {
        compose.onAllNodes(isDialog()).assertCountEquals(1)
        compose.onNode(hasText(label) and hasAnyAncestor(hasTestTag("journal_entry_sheet")), useUnmergedTree = true)
            .assertExists()
        compose.onNodeWithText("Search food").assertExists()
        compose.onNodeWithContentDescription("Close").assertExists()
        compose.onNodeWithText("Meal photo").assertDoesNotExist()
        compose.onNodeWithText("Review meal").assertDoesNotExist()
    }

    private fun review(bitmap: Bitmap, result: MealResult, mode: ThemeMode = ThemeMode.DARK) {
        compose.setContent { JugglucoTheme(mode) { FoodEntry() } }
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performScrollTo().performClick()
        assertInEditor("Gemini Nano")
        compose.runOnIdle {
            val draft = requireNotNull(photos.draft)
            draft.photo = bitmap
            draft.initial = result
        }
        assertInEditor("Ingredients")
    }

    @Test fun newFoodEntryOffersPhotoEstimationInTheStandardEditor() {
        compose.setContent { JugglucoTheme(ThemeMode.DARK) { FoodEntry() } }
        compose.mainClock.advanceTimeBy(1500)
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performScrollTo().assertIsDisplayed()
        capture("entry")
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performClick()
        compose.onNodeWithText("Take a photo").assertExists()
        compose.onNodeWithText("ChatGPT").performScrollTo().performClick()
        compose.onNodeWithText("Continue with ChatGPT").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Send photo to ChatGPT").assertDoesNotExist()
    }

    @Test fun savedRegistrationCanBeRemovedBeforeChoosingAPhotoAfterRestart() {
        lateinit var context: Context
        compose.setContent {
            context = LocalContext.current
            JugglucoTheme(ThemeMode.DARK) { FoodEntry() }
        }
        val file = File(context.noBackupFilesDir, "meal-chatgpt.json")
        file.writeText("""{"host":"test-host","client":"previous-account","subject":"test-subject"}""")
        assertEquals(ChatGptSignIn.Registration.VERIFIED, runBlocking { ChatGptSignIn.registrationState(context) })
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performClick()
        compose.onNodeWithText("ChatGPT").performScrollTo().performClick()
        compose.waitUntil(5000) { compose.onAllNodes(hasText("Continue with ChatGPT")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Account").performClick()
        compose.waitUntil(5000) { compose.onAllNodes(hasText("Forget")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Forget").performClick()
        compose.waitUntil(5000) {
            compose.onAllNodes(hasText("Continue with ChatGPT")).fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodes(hasText("Forget")).fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithText("Forget").assertDoesNotExist()
        assertEquals("""{"host":"test-host"}""", file.readText())
    }

    @Test fun staticPhotoCanBeReplacedInPlaceWithoutUploading() {
        compose.setContent { JugglucoTheme(ThemeMode.DARK) { FoodEntry() } }
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performScrollTo().performClick()
        compose.runOnIdle {
            requireNotNull(photos.draft).photo = Bitmap.createBitmap(180, 240, Bitmap.Config.ARGB_8888)
                .apply { eraseColor(android.graphics.Color.GRAY) }
        }
        assertInEditor("Analyze photo")
        compose.onNodeWithText("ChatGPT").performClick()
        compose.waitUntil(5000) { compose.onAllNodes(hasText("Continue with ChatGPT")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Send photo to ChatGPT").assertDoesNotExist()
        capture("preview")
        compose.onNodeWithContentDescription("Remove").performClick()
        assertInEditor("Take a photo")
        assertOnlyCameraPermissionRequested()
    }

    @Test fun rateLimitKeepsLocalOptionsAndDoesNotLaunchBrowser() {
        val app = RuntimeEnvironment.getApplication()
        val file = File(app.noBackupFilesDir, "meal-chatgpt.json")
        val until = System.currentTimeMillis() + 300_000
        file.writeText("""{"host":"test-host","pendingClient":"oaiapp_fixture","retryAt":$until}""")
        compose.setContent {
            JugglucoTheme(ThemeMode.LIGHT) { FoodEntry() }
        }
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performClick()
        compose.onNodeWithText("ChatGPT").performScrollTo().performClick()
        compose.onNodeWithText("Continue with ChatGPT").performScrollTo().performClick()
        val warning = "ChatGPT limited sign-in attempts (HTTP 429). Try again later."
        compose.waitUntil(5000) { compose.onAllNodes(hasText(warning)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(warning).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Continue with ChatGPT").assertDoesNotExist()
        compose.onNodeWithText("Take a photo").assertExists()
        compose.onNodeWithText("Forget").assertDoesNotExist()
        assertOnlyCameraPermissionRequested()
        capture("login-limited")
    }

    @Test fun loginOpensTheSystemBrowserWithoutAPhoto() {
        val app = shadowOf(RuntimeEnvironment.getApplication())
        compose.setContent {
            JugglucoTheme(ThemeMode.DARK) { FoodEntry() }
        }
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performClick()
        compose.onNodeWithText("ChatGPT").performScrollTo().performClick()
        compose.onNodeWithText("Continue with ChatGPT").performScrollTo().performClick()
        compose.waitUntil(5000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onNodeWithText("Connection failed").assertDoesNotExist()
            app.peekNextStartedActivity()?.action == Intent.ACTION_VIEW
        }
        val url = requireNotNull(app.nextStartedActivity.data)
        assertEquals("https", url.scheme)
        assertEquals("auth.openai.com", url.host)
        assertEquals("/api/accounts/authorize", url.path)
        compose.onAllNodes(isDialog()).assertCountEquals(1)
        capture("waiting")
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Search food").assertExists()
    }

    @OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
    @Test fun cameraPreviewHasSpaceAndShutterWaitsForCamera() {
        RuntimeEnvironment.setFontScale(1.3f)
        val ready = mutableStateOf(false)
        var captures = 0
        val stage = mutableStateOf<GemmaStage?>(null)
        val torch = mutableStateOf(false)
        var galleryOpened = false
        lateinit var view: PreviewView
        compose.setContent {
            val context = LocalContext.current
            view = remember { PreviewView(context) }
            JugglucoTheme(ThemeMode.DARK) {
                tk.glucodata.ui.components.StableModalBottomSheet(onDismissRequest = {}, adaptiveHeight = true,
                    sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true),
                    dragHandle = { tk.glucodata.ui.components.CompactSheetDragHandle() }) {
                    MealPhotoViewfinder(view, ready.value, { galleryOpened = true }, torch = torch.value,
                        processing = stage.value != null, stage = stage.value,
                        onTorch = { torch.value = it }) { captures++ }
                }
            }
        }
        compose.mainClock.advanceTimeBy(1500)
        capture("camera-opening")
        compose.onAllNodes(isDialog()).assertCountEquals(1)
        val shutter = compose.onNodeWithContentDescription("Take a photo")
        shutter.assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle {
            assertTrue(view.width > 0 && view.height > 0)
            ready.value = true
        }
        compose.onNodeWithContentDescription("Flash").performClick()
        assertTrue(torch.value)
        capture("camera")
        compose.runOnIdle { stage.value = GemmaStage(tk.glucodata.R.string.meal_starting_model) }
        compose.onNodeWithText("Starting model", substring = true).assertIsDisplayed()
        capture("camera-starting")
        shutter.performClick()
        assertEquals(1, captures)
        compose.onNodeWithContentDescription("Select from Gallery").assertIsDisplayed().performClick()
        assertTrue(galleryOpened)
        assertEquals(1, captures)
    }

    @Test fun gemmaWarmsBeforePhotoAndReusesOneBindingForCorrection() {
        val app = RuntimeEnvironment.getApplication() as TestApplication
        app.mealModel().writeText("fixture")
        val replies = mutableListOf<Messenger>()
        val frames = mutableListOf<Boolean>()
        app.remote = Messenger(Handler(Looper.getMainLooper()) {
            replies.add(it.replyTo)
            frames.add(it.data.containsKey("frame0"))
            true
        })
        fun awaitMessage(count: Int) {
            compose.waitUntil(5000) {
                shadowOf(Looper.getMainLooper()).idle()
                replies.size == count
            }
        }
        fun reply(index: Int, grams: Int) {
            val plate = MealPlate("plate", listOf(MealIngredient("Banana", "raw", grams)))
            replies[index].send(Message.obtain().apply { data.putString("result", plate.json()) })
            shadowOf(Looper.getMainLooper()).idle()
        }
        compose.setContent { JugglucoTheme(ThemeMode.LIGHT) { FoodEntry() } }
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performClick()
        compose.onNodeWithText("Gemma").performClick()
        awaitMessage(1)
        compose.onNodeWithText("Starting model", substring = true).assertIsDisplayed()
        compose.runOnIdle {
            requireNotNull(photos.draft).photo = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
                .apply { eraseColor(android.graphics.Color.GRAY) }
        }
        compose.onNodeWithText("Analyze photo").performClick()
        replies.first().send(Message.obtain().apply { data.putBoolean("ready", true) })
        awaitMessage(2)
        compose.onNodeWithText("Analyzing photo", substring = true).assertIsDisplayed()
        capture("gemma-analysis")
        reply(1, 150)
        compose.waitUntil(5000) { photos.draft?.initial != null }
        compose.onNodeWithText("Add a detail").performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and isEnabled()).performScrollTo().performTextReplacement("Banana weighs 90 grams")
        compose.onNodeWithText("Apply").performScrollTo().performClick()
        awaitMessage(3)
        compose.onNodeWithText("Updating ingredients", substring = true).performScrollTo().assertIsDisplayed()
        capture("gemma-correction")
        reply(2, 90)
        compose.waitUntil(5000) { photos.draft?.edited != null }
        assertEquals(90, photos.draft!!.edited!!.lines.single().item.grams)
        assertEquals(listOf(false, true, false), frames)
        assertEquals(1, app.binds)
        assertEquals(0, app.unbinds)
        compose.runOnIdle { photos.draft!!.dismiss() }
        compose.waitForIdle()
        assertEquals(1, app.unbinds)
    }

    @Test
    @Config(qualifiers = "en-w320dp-h720dp-xhdpi")
    fun largePhoneOffersIndependentGemmaInstalls() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.getSystemService(ActivityManager::class.java)).setMemoryInfo(
            ActivityManager.MemoryInfo().apply { totalMem = 12L shl 30 })
        RuntimeEnvironment.setFontScale(1.3f)
        val small = app.mealModel().apply { writeText("small") }
        val large = app.mealModel(MealModel.E4B).apply { writeText("large") }
        compose.setContent { JugglucoTheme(ThemeMode.DARK) { FoodEntry() } }
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performScrollTo().performClick()
        compose.onNodeWithText("E4B").performScrollTo().performClick()
        compose.onNodeWithText("Gemma 4 E4B").performScrollTo().assertIsDisplayed()
        capture("large-model")
        compose.onNodeWithContentDescription("Delete").performScrollTo().performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntil(5000) { !large.exists() }
        compose.onNodeWithText("E2B").performScrollTo().performClick()
        compose.onNodeWithText("Gemma 4 E2B").performScrollTo().assertIsDisplayed()
        assertTrue(small.exists())
    }

    @Test fun removingLocalWeightsRequiresConfirmationAndRestoresTheDownloadOption() {
        val file = RuntimeEnvironment.getApplication().mealModel()
        file.writeText("fake model")
        compose.setContent {
            JugglucoTheme(ThemeMode.LIGHT) { FoodEntry() }
        }
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performClick()
        compose.onNodeWithText("Gemma").performClick()
        compose.onNodeWithContentDescription("Delete").performScrollTo().performClick()
        assertTrue(file.exists())
        val part = RuntimeEnvironment.getApplication().mealModelPart()
        part.writeText("interrupted download")
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntil(5000) { !file.exists() && !part.exists() }
        compose.waitUntil(5000) {
            compose.onAllNodes(hasText("Download")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Download").performScrollTo().performClick()
        compose.onNodeWithText("2.48 GB · GPU · Hugging Face").assertIsDisplayed()
        assertTrue(!file.exists())
    }

    @Test fun abandonedModelDownloadIsReclaimedWhenPickerOpens() {
        RuntimeEnvironment.getApplication().mealModel().delete()
        val part = RuntimeEnvironment.getApplication().mealModelPart()
        part.writeText("partial download")
        compose.setContent {
            JugglucoTheme(ThemeMode.LIGHT) { FoodEntry() }
        }
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performClick()
        compose.waitUntil(5000) { !part.exists() }
        compose.onNodeWithText("Gemma").performClick()
        compose.onNodeWithText("Download").performScrollTo().assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "ar-ldrtl-w320dp-h720dp-xhdpi")
    fun narrowRtlChooserKeepsActionsReachable() {
        RuntimeEnvironment.setFontScale(1.3f)
        val app = RuntimeEnvironment.getApplication()
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Rtl
            ) {
                JugglucoTheme(ThemeMode.LIGHT) { FoodEntry() }
            }
        }
        compose.onNodeWithContentDescription(app.getString(tk.glucodata.R.string.meal_photo_title)).performClick()
        compose.onNodeWithText("ChatGPT").performScrollTo().performClick()
        compose.onNodeWithText(app.getString(tk.glucodata.R.string.meal_photo_login)).performScrollTo().assertIsDisplayed()
        capture("rtl")
    }

    @Test fun cancelBeforeSelectionNeverChangesTheDraft() {
        compose.setContent { JugglucoTheme(ThemeMode.DARK) { FoodEntry() } }
        compose.onNodeWithText("Note").performScrollTo().performTextReplacement("Keep my note")
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performScrollTo().performClick()
        assertInEditor("Gemini Nano")
        compose.onNodeWithText("Take a photo").assertExists()
        compose.onNodeWithContentDescription("Select from Gallery").assertIsDisplayed()
        capture("picker")
        compose.onNodeWithContentDescription("Close").performScrollTo().performClick()
        compose.onAllNodes(isDialog()).assertCountEquals(1)
        compose.onNodeWithText("Keep my note").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Estimate carbs from a photo").assertExists()
    }

    @Test
    @Config(qualifiers = "ru-w360dp-h760dp-xhdpi")
    fun installedModelIsAnExplicitChoiceAndNeverOpensLogin() {
        val app = RuntimeEnvironment.getApplication() as TestApplication
        app.remote = Messenger(Handler(Looper.getMainLooper()))
        app.mealModel().writeText("fixture")
        compose.setContent {
            JugglucoTheme(ThemeMode.DARK) { FoodEntry() }
        }
        compose.onNodeWithContentDescription("Оценить углеводы по фото").performClick()
        compose.onNodeWithText("Gemma").performClick()
        compose.onNodeWithText("Gemma 4 E2B").assertIsDisplayed()
        compose.onNodeWithText("Nano").assertIsDisplayed()
        compose.onNodeWithText("Запуск модели", substring = true).assertIsDisplayed()
        capture("picker-ru")
        compose.onNodeWithText("ChatGPT").performClick()
        compose.waitForIdle()
        assertEquals(1, app.unbinds)
        compose.onNodeWithText("Продолжить с ChatGPT").performScrollTo().assertIsDisplayed()
        assertOnlyCameraPermissionRequested()
    }

    @Test fun compactReviewKeepsVerificationVisibleAndHidesRawMetadata() {
        val bitmap = Bitmap.createBitmap(320, 160, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.GRAY) }
        val meal = runBlocking {
            val catalog = MealCatalog.get(RuntimeEnvironment.getApplication())
            MealResult("wooden cutting board", listOf("cucumber", "orange", "cracker").map {
                catalog.ground(MealIngredient(it, "unknown", 100))
            })
        }
        review(bitmap, meal)
        compose.onNodeWithText("wooden cutting board").assertDoesNotExist()
        compose.onNodeWithText("SR 168409", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Verified carbs (g)").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Confirm").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        capture("ingredients")
        compose.onNodeWithText("Cucumber · 100 g").performScrollTo().performClick()
        compose.onNodeWithText("SR 168409", substring = true).assertExists()
    }

    @Test fun tappingOutsideProtectsReviewEditsAndReturnsToFoodAfterDiscard() {
        val meal = MealResult("plate", listOf(MealLine(MealIngredient("Apple", "raw", 150), emptyList(), null)))
        review(Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888), meal)
        compose.onNode(hasSetTextAction() and isEnabled()).performScrollTo().performTextReplacement("20")
        compose.onNode(isDialog()).performTouchInput { click(topCenter + androidx.compose.ui.geometry.Offset(0f, 10f)) }
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("20").assertExists()
        compose.onNodeWithContentDescription("Close").performScrollTo().performClick()
        compose.onNodeWithText("Discard").performClick()
        compose.onNodeWithText("Search food").assertExists()
        compose.onAllNodes(isDialog()).assertCountEquals(1)
    }

    @Test fun draggingThePickerAwayReturnsToTheSameEntry() {
        compose.setContent { JugglucoTheme(ThemeMode.DARK) { FoodEntry() } }
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performScrollTo().performClick()
        assertInEditor("Gemini Nano")
        compose.onNodeWithTag("journal_entry_sheet", useUnmergedTree = true)
            .performTouchInput { swipeDown(startY = 10f, endY = height * 0.95f) }
        compose.mainClock.advanceTimeBy(1500)
        compose.onAllNodes(isDialog()).assertCountEquals(1)
        compose.onNodeWithText("Search food").assertIsDisplayed()
        assertNull(photos.draft)
    }

    @Test fun cancellingADetailLeavesNoHiddenTextAndRestoresVerification() {
        val meal = MealResult("plate", listOf(MealLine(MealIngredient("Apple", "raw", 150), emptyList(), null)))
        review(Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888), meal)
        compose.onNodeWithText("Add a detail").performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and isEnabled()).performScrollTo().performTextReplacement("One apple")
        compose.onNodeWithText("Confirm").assertDoesNotExist()
        compose.onNodeWithText("Cancel").performScrollTo().performClick()
        compose.onNodeWithText("Verified carbs (g)").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Close").performScrollTo().performClick()
        compose.onNodeWithText("Search food").assertExists()
    }

    @Test fun cancellingAnIngredientSearchDoesNotAddFoodOrDirtyTheReview() {
        val line = MealLine(MealIngredient("Orange", "raw", 131), emptyList(), null)
        val meal = MealResult("plate", listOf(line))
        review(Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888), meal)
        compose.onNodeWithText("Add item").performScrollTo().performClick()
        compose.onNodeWithText("Food · 100 g").assertDoesNotExist()
        compose.onNode(hasText("Search food") and hasSetTextAction() and isEnabled()).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Cancel").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Close").performScrollTo().performClick()
        compose.onNodeWithText("Search food").assertExists()
        compose.onAllNodes(isDialog()).assertCountEquals(1)
    }

    @Test fun choosingOneMandarinExplicitlyReplacesTheFruitAndInvalidatesVerification() {
        val line = runBlocking {
            MealCatalog.get(RuntimeEnvironment.getApplication()).ground(MealIngredient("Orange", "raw", 150))
        }
        review(Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888), MealResult("plate", listOf(line)))
        compose.onNodeWithText("Verified carbs (g)").performScrollTo().performTextReplacement("20")
        compose.waitUntil(5000) { compose.onAllNodes(hasText("Mandarin · 88 g")).fetchSemanticsNodes().isNotEmpty() }
        assertNull(photos.draft?.edited)
        capture("citrus")
        compose.onNodeWithText("Mandarin · 88 g").performScrollTo().performClick()
        compose.runOnIdle {
            val changed = requireNotNull(photos.draft?.edited).lines.single()
            assertEquals("SR 169105", changed.selected?.source)
            assertEquals(88, changed.item.grams)
            assertEquals("", photos.draft?.total)
        }
        compose.onNodeWithText("Confirm").assertIsNotEnabled()
    }

    @Test fun portionEditRecomputesCatalogTotalAndClearsPriorConfirmation() {
        val bitmap = Bitmap.createBitmap(320, 160, Bitmap.Config.ARGB_8888)
        val line = runBlocking {
            MealCatalog.get(RuntimeEnvironment.getApplication()).ground(MealIngredient("Penne", "cooked", 150))
        }
        review(bitmap, MealResult("plate", listOf(line)))
        compose.onNode(hasSetTextAction() and isEnabled()).performScrollTo().performTextReplacement("44")
        compose.onNodeWithText("Penne · 150 g").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Increase value").performScrollTo().performClick()
        compose.onNodeWithText("Penne · 175 g").assertExists()
        compose.onNodeWithText("Catalog carbs exclude fibre.").assertExists()
        compose.onNodeWithText("Confirm").assertDoesNotExist()
        capture("portions")
        compose.onNodeWithText("Done").performScrollTo().performClick()
        compose.onNodeWithText("Confirm").assertIsNotEnabled()
    }

    @Test fun estimateDoesNotBecomeAConfirmedAmount() {
        RuntimeEnvironment.setFontScale(1.3f)
        val bitmap = Bitmap.createBitmap(320, 160, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.GRAY) }
        val items = listOf(EstimatedFood("Rice", 150, 32, 50), EstimatedFood("Soup", 300, 10, 15))
        review(bitmap, MealResult(UNKNOWN_VESSEL, items.map {
            MealLine(MealIngredient(it.name, "cooked", it.grams), emptyList(), null)
        }, items), ThemeMode.LIGHT)
        compose.onNodeWithText(UNKNOWN_VESSEL).assertDoesNotExist()
        compose.onNodeWithText("Estimated carbs 42–65 g").assertExists()
        compose.onNodeWithText("Confirm").assertIsNotEnabled()
        compose.onNodeWithText("Do not dose", substring = true).performScrollTo().assertIsDisplayed()
        capture("review")
        val field = compose.onNode(hasSetTextAction() and isEnabled()).performScrollTo()
        field.performTextReplacement("42–65")
        compose.onNodeWithText("Confirm").assertIsNotEnabled()
        field.performTextReplacement("28,5")
        compose.onNodeWithText("Save").assertDoesNotExist()
        compose.onNodeWithText("Confirm").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        compose.runOnIdle { assertNull(photos.draft) }
        compose.onAllNodes(isDialog()).assertCountEquals(1)
        compose.onNodeWithText("28.5").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Save").assertExists()
        compose.onNodeWithContentDescription("Estimate carbs from a photo").assertDoesNotExist()
    }

    @Test fun photoRetentionDefaultsOffAndChangesInsideFood() {
        val bitmap = Bitmap.createBitmap(320, 160, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.GRAY) }
        review(bitmap, MealResult(UNKNOWN_VESSEL, listOf(MealLine(MealIngredient("Toast", "dry", 100), emptyList(), null))))
        compose.onNode(hasSetTextAction() and isEnabled()).performScrollTo().performTextReplacement("28")
        compose.onNodeWithText("Confirm").performScrollTo().performClick()
        compose.onNodeWithText("Keep photo on this phone").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Off").performScrollTo().performClick()
        compose.onNodeWithText("30 days").performClick()
        compose.onNodeWithText("30 days").performScrollTo().assertIsDisplayed()
        compose.onAllNodes(isDialog()).assertCountEquals(1)
        capture("local-photo")
    }

    @Test
    @Config(qualifiers = "en-ldrtl-w320dp-h720dp-xhdpi")
    fun narrowRtlRetentionRemainsSelectableAtLargeFont() {
        RuntimeEnvironment.setFontScale(1.3f)
        val bitmap = Bitmap.createBitmap(320, 160, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.GRAY) }
        val photo = mutableStateOf(tk.glucodata.data.journal.MealAttachment(bitmap, tk.glucodata.data.journal.PhotoLifetime.NONE))
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Rtl
            ) {
                JugglucoTheme(ThemeMode.LIGHT) {
                    androidx.compose.ui.window.Dialog(onDismissRequest = {}) {
                        androidx.compose.material3.Surface {
                            MealPhotoRetention(photo.value) { photo.value = it }
                        }
                    }
                }
            }
        }
        compose.onNodeWithText("Off").performClick()
        compose.onNodeWithText("Until deleted").performClick()
        compose.onNodeWithText("Until deleted").assertIsDisplayed()
        capture("local-photo-rtl")
    }

    @Test fun historyShowsMeasuredValuesInDisplayUnits() {
        RuntimeEnvironment.setFontScale(1.3f)
        val start = 1_700_000_000_000L
        val points = (0..180 step 5).map { tk.glucodata.ui.GlucosePoint(
            180f - kotlin.math.abs(it - 60).coerceAtMost(60) * 1.5f, "", start + it * 60_000L, sensorSerial = "test") }
            .filterIndexed { index, _ -> index !in 15..18 }
        val curve = requireNotNull(mealCurve(start, points))
        compose.setContent {
            JugglucoTheme(ThemeMode.LIGHT) {
                androidx.compose.ui.window.Dialog(onDismissRequest = {}) {
                    androidx.compose.material3.Surface {
                        androidx.compose.foundation.layout.Column {
                            MealChart(listOf(curve), "mmol/L")
                            MealChart(listOf(curve), "mg/dL")
                        }
                    }
                }
            }
        }
        compose.onNodeWithText("5–10 mmol/L", substring = true).assertExists()
        compose.onNodeWithText("90–180 mg/dL", substring = true).assertExists()
        capture("curves")
    }

    @Test fun labelReviewRequiresConventionAndAChangedPortionClearsVerification() {
        RuntimeEnvironment.setFontScale(1.3f)
        compose.setContent { JugglucoTheme(ThemeMode.DARK) { FoodEntry() } }
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performClick()
        compose.onNodeWithText("Nutrition label").performClick()
        compose.runOnIdle {
            val draft = requireNotNull(photos.draft)
            draft.photo = Bitmap.createBitmap(72, 96, Bitmap.Config.ARGB_8888)
            draft.pack = MealPackage("Farm", "Yogurt", "Berry", 300.0, 50.0, 100.0, 12.0, 4.0, 2.0, 2.0, null)
        }
        compose.onNodeWithText("Confirm").assertDoesNotExist()
        compose.onNodeWithText("Carbs include fibre").performScrollTo().performClick()
        compose.onNodeWithText("10 g carbs").assertExists()
        capture("label-review")
        compose.onNodeWithText("Verified carbs (g)").performScrollTo().performTextReplacement("10")
        compose.onNodeWithText("½ pack").performScrollTo().performClick()
        compose.onNodeWithText("Confirm").assertIsNotEnabled()
        compose.onNodeWithText("15 g carbs").assertExists()
        compose.onNodeWithText("Verified carbs (g)").performScrollTo().performTextReplacement("15")
        compose.onNodeWithText("Confirm").performScrollTo().performClick()
        compose.onNodeWithTag("food_meal_list").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Yogurt Berry").assertExists()
        compose.onNodeWithText("Save").assertExists()
        compose.onAllNodes(isDialog()).assertCountEquals(1)
    }

    @Test fun descriptionCanBeAnalyzedWithoutAFrameAndNeverGoesToCloud() {
        val app = RuntimeEnvironment.getApplication() as TestApplication
        var sent: android.os.Bundle? = null
        app.remote = Messenger(Handler(Looper.getMainLooper()) {
            sent = it.data
            it.replyTo.send(Message.obtain().apply {
                data.putString("result", MealPlate("bowl", listOf(MealIngredient("rice", "cooked", 220))).json())
            })
            true
        })
        compose.setContent { JugglucoTheme(ThemeMode.LIGHT) { FoodEntry() } }
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performClick()
        compose.onNodeWithText("Describe meal").performClick()
        compose.onNode(hasText("Describe meal") and hasSetTextAction()).performScrollTo().performTextReplacement("60 g dry rice")
        compose.onNodeWithText("ChatGPT").performScrollTo().performClick()
        compose.onNodeWithText("Use description only").assertDoesNotExist()
        compose.onNodeWithText("Send photo to ChatGPT").assertDoesNotExist()
        compose.onNodeWithText("Nano").performClick()
        compose.onNodeWithText("Describe meal").performClick()
        compose.onNodeWithText("Use description only").performScrollTo().assertIsDisplayed()
        capture("describe")
        compose.onNodeWithText("Use description only").performClick()
        compose.waitUntil(10000) {
            shadowOf(Looper.getMainLooper()).idle()
            photos.draft?.initial != null
        }
        assertTrue(requireNotNull(sent).getString("prompt")!!.contains("60 g dry rice"))
        assertTrue(!requireNotNull(sent).containsKey("frame0"))
        compose.runOnIdle {
            assertNull(photos.draft!!.photo)
            assertEquals(MealIngredient("white rice", "dry", 60), photos.draft!!.initial!!.lines.single().item)
        }
        compose.onNodeWithText("Confirm").assertIsNotEnabled()
    }

    @Test fun packageCaptureUsesFullPreviewAndFrontOpensSearchWithoutAnEstimate() {
        val app = RuntimeEnvironment.getApplication() as TestApplication
        var sent: android.os.Bundle? = null
        app.remote = Messenger(Handler(Looper.getMainLooper()) {
            sent = it.data
            it.replyTo.send(Message.obtain().apply {
                data.putString("result", """{"brand":"Farm","product":"Yogurt","variant":"Berry","net_g":"150","serving_g":"","basis":"","carbs":"","protein":"","fat":"","fiber":"","convention":""}""")
            })
            true
        })
        compose.setContent { JugglucoTheme(ThemeMode.LIGHT) { FoodEntry() } }
        compose.onNodeWithContentDescription("Estimate carbs from a photo").performClick()
        compose.onNodeWithText("Nutrition label").performClick()
        compose.runOnIdle {
            photos.draft!!.photo = Bitmap.createBitmap(1024, 600, Bitmap.Config.ARGB_8888)
        }
        compose.onNodeWithText("Analyze photo").performScrollTo().performClick()
        compose.waitUntil(10000) {
            shadowOf(Looper.getMainLooper()).idle()
            photos.draft?.pack != null
        }
        assertTrue(requireNotNull(sent).getBoolean("label"))
        val bytes = requireNotNull(sent!!.getByteArray("frame0"))
        assertEquals(1024, android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size).width)
        compose.onNodeWithText("Confirm").assertDoesNotExist()
        compose.onNodeWithText("Search").performScrollTo().performClick()
        compose.onNodeWithText("Farm Yogurt Berry").assertExists()
        compose.runOnIdle { assertNull(photos.draft) }
        assertOnlyCameraPermissionRequested()
    }
}
