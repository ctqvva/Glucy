@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package tk.glucodata.ui.journal

import android.Manifest
import android.os.SystemClock
import android.text.format.DateUtils
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.produceState
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.vector.ImageVector
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.components.IconButtonTooltip
import tk.glucodata.ui.util.ConnectedButtonGroup
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import tk.glucodata.R
import tk.glucodata.data.journal.JournalEntryType

internal const val CHAT_GPT = "ChatGPT"
private const val NANO = "Gemini Nano"
private enum class Provider { NANO, GEMMA, E4B, CHATGPT }

/** The editor owns the window. Only its active contents change during capture. */
internal class MealPhotoState {
    var draft by mutableStateOf<MealPhotoDraft?>(null)
        private set

    fun open(label: Boolean = false) {
        draft = MealPhotoDraft(label) { draft = null }
    }

    fun canHideSheet(): Boolean {
        val active = draft ?: return true
        active.closeRequested = true
        return false
    }
}

internal class MealPhotoDraft(val startWithLabel: Boolean = false, val dismiss: () -> Unit) {
    var closeRequested by mutableStateOf(false)
    var photo by mutableStateOf<Bitmap?>(null)
    var initial by mutableStateOf<MealResult?>(null)
    var pack by mutableStateOf<MealPackage?>(null)
    var description by mutableStateOf("")
    var packageEdited by mutableStateOf(false)
    var eatenPercent by mutableStateOf(100)
    var edited by mutableStateOf<MealResult?>(null)
    var total by mutableStateOf("")
    var hint by mutableStateOf("")
    var discard by mutableStateOf(false)

    fun close() {
        if (packageEdited || eatenPercent != 100 || description.isNotBlank() || total.isNotBlank() || hint.isNotBlank() || (edited != null && edited != initial)) discard = true
        else dismiss()
    }
}

@Composable
internal fun MealPhotoAction(onClick: () -> Unit) {
    MealIconButton(Symbols.PhotoCameraFilled, R.string.meal_photo_title, onClick)
}

@Composable
internal fun MealIconButton(icon: ImageVector, description: Int, onClick: () -> Unit) {
    val label = stringResource(description)
    IconButtonTooltip(label) {
        IconButton(onClick = onClick, shapes = IconButtonDefaults.shapes()) {
            Icon(icon, contentDescription = label, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun MealPhotoContent(draft: MealPhotoDraft, foodPicker: FoodPickerState?, online: Boolean = false, confirm: (ReviewedMeal) -> Unit) {
    MealDiscard(draft)
    var describing by remember { mutableStateOf(false) }
    var readingLabel by remember { mutableStateOf(draft.startWithLabel) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var photo by draft::photo
    var provider by remember { mutableStateOf(Provider.NANO) }
    // Keep an active request alive if the user scrolls below the inline scanner.
    val container = LocalPinnableContainer.current
    DisposableEffect(container) {
        val pin = container?.pin()
        onDispose { pin?.release() }
    }
    val largeModel = remember(context) { context.largeMealModel() }
    val weights = when (provider) {
        Provider.GEMMA -> MealModel.E2B
        Provider.E4B -> requireNotNull(largeModel)
        else -> null
    }
    val gemma = weights != null
    val cloud = provider == Provider.CHATGPT
    var modelReady by remember(weights) { mutableStateOf(weights != null && context.mealModel(weights).exists()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val session = remember(draft, weights, modelReady) {
        if (weights != null && modelReady) GemmaSession(context.applicationContext, weights) else null
    }
    DisposableEffect(lifecycle, session) {
        if (session != null) lifecycle.addObserver(session)
        onDispose {
            if (session != null) {
                lifecycle.removeObserver(session)
                session.close()
            }
        }
    }
    var removeModel by remember { mutableStateOf(false) }
    var offerDownload by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<Float?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var download by remember { mutableStateOf(false) }
    var signedIn by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(true) }
    var account by remember { mutableStateOf(false) }
    var registration by remember { mutableStateOf(ChatGptSignIn.Registration.NONE) }
    var loginDenied by remember { mutableStateOf<Int?>(null) }

    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) { context.cleanAbandonedMealDownload() }
    }
    // A cached result or rate limit can complete within one frame. A busy flag
    // alone misses those transitions and can leave the account controls hidden.
    var accountRevision by remember { mutableStateOf(0) }
    LaunchedEffect(accountRevision) {
        try {
            registration = ChatGptSignIn.registrationState(context)
            signedIn = ChatGptSignIn.signedIn(context)
        } catch (_: Exception) {
            ensureActive()
            error = R.string.status_connection_failed
        } finally { checking = false }
    }
    fun runTask(failure: Int = R.string.meal_photo_failed, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                action()
            } catch (e: OpenAiHttpError) {
                error = if (e.status == 429) R.string.meal_photo_login_limited else R.string.status_connection_failed
            } catch (_: MealGpuTimeout) {
                error = R.string.meal_gpu_timeout
            } catch (_: NanoUnavailable) {
                error = R.string.meal_photo_unavailable
            } catch (_: Exception) {
                ensureActive()
                error = failure
            } finally {
                checking = true
                accountRevision++
                busy = false
            }
        }
    }

    var cameraOpen by remember {
        mutableStateOf(context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        cameraOpen = allowed
    }
    LaunchedEffect(draft) {
        if (!cameraOpen && photo == null) permission.launch(Manifest.permission.CAMERA)
    }
    suspend fun analyze(bitmap: Bitmap?) {
        if (readingLabel) {
            val image = requireNotNull(bitmap)
            val pack = if (session != null) session.label(image) else {
                MealEngine(context.applicationContext, gemma = false).use { it.label(image, download) }
            }
            download = pack == null
            draft.pack = pack
        } else {
            val frames = withContext(Dispatchers.Default) { listOfNotNull(bitmap?.modelSize()) }
            val answer = analyzeLocal(context, frames, session, download = download,
                description = if (describing) draft.description else "")
            download = answer == null
            draft.initial = answer
        }
    }
    fun acceptPhoto(read: suspend () -> Bitmap) {
        runTask {
            val bitmap = try { read() } catch (_: Exception) {
                error = R.string.meal_photo_read_error
                return@runTask
            }
            photo = bitmap
            if (!cloud && !download) analyze(bitmap)
        }
    }
    var selecting by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        selecting = false
        session?.pickingPhoto = false
        if (uri != null) acceptPhoto { readMealPhoto(context, uri) }
    }
    fun gallery() {
        try {
            selecting = true
            session?.pickingPhoto = true
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } catch (_: Exception) {
            selecting = false
            session?.pickingPhoto = false
            error = R.string.meal_photo_read_error
        }
    }
    draft.pack?.let { pack ->
        MealPackageReview(requireNotNull(photo), pack, draft, foodPicker?.library.orEmpty(), online, onSearch = { query, searchOnline ->
            foodPicker?.packageAlias = pack.alias
            foodPicker?.packagePhoto = tk.glucodata.data.journal.MealAttachment(requireNotNull(photo),
                tk.glucodata.data.journal.PhotoLifetime.NONE, fingerprint = pack.fingerprint)
            foodPicker?.onQueryChange(query)
            if (searchOnline) foodPicker?.searchOnline()
            draft.dismiss()
        }, confirm = confirm)
        return
    }
    if (draft.initial != null) {
        MealPhotoReview(photo, draft, session, foodPicker, confirm)
        return
    }
    if (removeModel && weights != null) AlertDialog(
        onDismissRequest = { removeModel = false },
        title = { Text(stringResource(R.string.deletequestion)) },
        text = { Text(weights.title + " · " + weights.sizeLabel) },
        confirmButton = {
            TextButton(onClick = {
                removeModel = false
                session?.releaseEngine()
                runTask {
                    withContext(Dispatchers.IO) {
                        val removed = context.mealModel(weights).delete()
                        context.cleanAbandonedMealDownload()
                        check(removed)
                    }
                    modelReady = false
                }
            }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.delete)) }
        },
        dismissButton = {
            TextButton(onClick = { removeModel = false }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
    if (offerDownload && weights != null) AlertDialog(
        onDismissRequest = { offerDownload = false },
        title = { Text(weights.title) },
        text = { Text(weights.sizeLabel + " · " + weights.accelerator + " · Hugging Face") },
        confirmButton = {
            Button(shapes = ButtonDefaults.shapes(), onClick = {
                offerDownload = false
                runTask {
                    try {
                        progress = 0f
                        context.downloadMealModel(weights) { progress = it }
                        modelReady = true
                    } finally { progress = null }
                }
            }) { Text(stringResource(R.string.app_updates_action_download)) }
        },
        dismissButton = {
            TextButton(onClick = { offerDownload = false }, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
    val bitmap = photo
    val model = when (provider) {
        Provider.NANO -> NANO
        Provider.GEMMA, Provider.E4B -> requireNotNull(weights).title
        Provider.CHATGPT -> CHAT_GPT
    }
    val live = cameraOpen && !busy && bitmap == null && (!gemma || modelReady) && !selecting
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (live) androidx.compose.runtime.key(provider, readingLabel, describing) {
            MealPhotoCamera(
                session = session, manual = cloud || readingLabel || describing,
                onReview = { image, answer ->
                    photo = image
                    draft.initial = answer
                },
                onGallery = ::gallery,
                onFailure = {
                    cameraOpen = false
                    error = R.string.meal_photo_read_error
                },
                onCaptured = { jpeg, ratio ->
                    acceptPhoto { withContext(Dispatchers.IO) { decodeMealPhoto(jpeg).mealCrop(ratio) } }
                }
            )
        }
        val prompt = mealPrompt(context.resources.configuration.locales[0].toLanguageTag())
        if (!busy) {
            ConnectedButtonGroup(
                options = Provider.entries.filter {
                    when (it) {
                        Provider.GEMMA -> supportsMealModel()
                        Provider.E4B -> largeModel != null
                        else -> true
                    }
                },
                selectedOption = provider,
                onOptionSelected = {
                    provider = it
                    error = null
                    download = false
                    if (it == Provider.CHATGPT) {
                        describing = false
                        readingLabel = false
                    }
                },
                label = {},
                labelText = { when (it) {
                    Provider.NANO -> "Nano"
                    Provider.GEMMA -> if (largeModel == null) "Gemma" else "E2B"
                    Provider.E4B -> "E4B"
                    Provider.CHATGPT -> CHAT_GPT
                } },
                modifier = Modifier.fillMaxWidth(), itemHeight = 48.dp,
                selectedContainerColor = journalTypeSelectedContainerColor(
                    JournalEntryType.CARBS, MaterialTheme.colorScheme.surfaceContainerHigh),
                selectedContentColor = MaterialTheme.colorScheme.onSurface,
                unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (!cloud && !busy && (!gemma || modelReady)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (foodPicker != null) FilterChip(selected = readingLabel, onClick = {
                    readingLabel = !readingLabel
                    describing = false
                    error = null
                }, label = { Text(stringResource(R.string.meal_label)) })
                FilterChip(selected = describing, onClick = {
                    describing = !describing
                    readingLabel = false
                    error = null
                }, label = { Text(stringResource(R.string.meal_describe)) })
            }
            if (describing) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    JournalTextField(value = draft.description, onValueChange = { draft.description = it.take(240) },
                        label = stringResource(R.string.meal_describe), modifier = Modifier.weight(1f), maxLines = 3)
                    MealDictation { draft.description = it.take(240) }
                }
                if (bitmap == null && draft.description.isNotBlank()) {
                    PhotoButton(stringResource(if (download) R.string.meal_photo_download else R.string.meal_text_only)) {
                        runTask { analyze(null) }
                    }
                }
            }
        }
        if (!live || cloud || gemma) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (bitmap != null) MealPreview(bitmap, showEntirePhoto = true)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(model, style = MaterialTheme.typography.titleMedium)
                val stage = session?.stage?.takeUnless { live }
                if (stage != null) GemmaStatus(stage) else {
                    val status = when {
                        busy || cloud && checking -> stringResource(R.string.debug_loading)
                        cloud -> stringResource(if (signedIn) R.string.mq_account_status_signed_in else R.string.clarity_not_signed_in)
                        weights != null && !modelReady -> "${weights.sizeLabel} · ${weights.accelerator}"
                        weights != null -> stringResource(R.string.meal_local) + " · ${weights.accelerator}"
                        else -> stringResource(R.string.meal_local)
                    }
                    Text(status, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (cloud && !busy && !checking) {
                MealIconButton(Symbols.InfoFilled, R.string.mq_account_section_credentials) { account = true }
            }
            if (gemma && modelReady && !busy && bitmap == null) {
                MealIconButton(Symbols.DeleteFilled, R.string.delete) { removeModel = true }
            }
            if (busy && progress == null) LoadingIndicator()
            if (bitmap != null && !busy) {
                MealIconButton(Symbols.CloseFilled, R.string.remove) { photo = null; error = null }
            }
        }
        error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
        when {
            busy -> {
                progress?.let { fraction ->
                    LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                }
                PhotoButton(stringResource(R.string.cancel), onClick = draft::close)
            }
            gemma && !modelReady -> {
                PhotoButton(stringResource(R.string.app_updates_action_download), Symbols.DownloadFilled, primary = true) {
                    offerDownload = true
                }
            }
            bitmap == null && !live && !selecting -> {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val gallery = stringResource(R.string.select_gallery_button)
                    IconButtonTooltip(gallery) {
                        FilledTonalIconButton(modifier = Modifier.size(56.dp), shapes = IconButtonDefaults.shapes(),
                            onClick = ::gallery) { Icon(Symbols.ImageFilled, gallery) }
                    }
                    PhotoButton(stringResource(R.string.meal_photo_camera), Symbols.PhotoCameraFilled, primary = true,
                        modifier = Modifier.weight(1f)) {
                        if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                            cameraOpen = true
                        } else permission.launch(Manifest.permission.CAMERA)
                    }
                }
            }
            !cloud && bitmap != null -> {
                PhotoButton(stringResource(if (!gemma && download) R.string.meal_photo_download else R.string.meal_analyze),
                    primary = true) {
                    runTask { analyze(bitmap) }
                }
            }
        }
        if (!busy && cloud && !checking) {
            if (bitmap != null) Text(stringResource(R.string.meal_photo_cloud), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            val denial = loginDenied
            if (!signedIn && denial != null) {
                Text(stringResource(denial), color = MaterialTheme.colorScheme.error)
            } else if (!signedIn) {
                PhotoButton(stringResource(R.string.meal_photo_login), primary = bitmap != null) {
                    runTask(R.string.status_connection_failed) {
                        try {
                            ChatGptSignIn.connect(context)
                        } catch (e: OpenAiHttpError) {
                            loginDenied = when (e.status) {
                                403 -> R.string.meal_photo_login_denied
                                429 -> R.string.meal_photo_login_limited
                                else -> throw e
                            }
                        }
                    }
                }
            } else if (bitmap != null) {
                PhotoButton(stringResource(R.string.meal_photo_send), primary = true) {
                    runTask(R.string.status_connection_failed) {
                        val token = ChatGptSignIn.access(context)
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        draft.initial = withContext(Dispatchers.IO) {
                            val items = withTimeout(90_000) { parseMealEstimate(chatGptEstimate(token, bitmap.mealJpeg(), prompt)) }
                            val catalog = MealCatalog.get(context)
                            MealResult("", items.map { catalog.ground(MealIngredient(it.name, "unknown", it.grams)) }, items)
                        }
                    }
                }
            }
            if (account) AlertDialog(
                onDismissRequest = { account = false },
                title = { Text(CHAT_GPT) },
                text = { Text(stringResource(R.string.meal_photo_cloud)) },
                confirmButton = {
                    TextButton(onClick = {
                        account = false
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://openai.com/policies/privacy-policy/")))
                        } catch (_: Exception) { error = R.string.status_connection_failed }
                    }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.meal_photo_privacy)) }
                },
                dismissButton = {
                    if (registration != ChatGptSignIn.Registration.NONE) TextButton(
                        onClick = {
                            account = false
                            runTask {
                                if (!ChatGptSignIn.disconnect(context, forget = !signedIn)) error = R.string.meal_revoke_failed
                                signedIn = false
                            }
                        }, shapes = ButtonDefaults.shapes()
                    ) { Text(stringResource(if (signedIn) R.string.mq_account_sign_out_action else R.string.forget)) }
                }
            )
        }
    }
}

@Composable
internal fun GemmaStatus(stage: GemmaStage, modifier: Modifier = Modifier) {
    val elapsed by produceState(0L, stage) {
        while (true) {
            value = (SystemClock.elapsedRealtime() - stage.since) / 1000
            delay(1000)
        }
    }
    Text(stringResource(stage.label) + " · " + DateUtils.formatElapsedTime(elapsed),
        modifier = modifier, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun PhotoButton(
    label: String, icon: ImageVector? = null, primary: Boolean = false, modifier: Modifier = Modifier, onClick: () -> Unit
) {
    Button(onClick = onClick, modifier = modifier.fillMaxWidth().heightIn(min = 56.dp),
        colors = if (primary) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
        shapes = ButtonDefaults.shapes()) {
        if (icon != null) {
            Icon(icon, contentDescription = null)
            Spacer(Modifier.width(8.dp))
        }
        Text(label)
    }
}
