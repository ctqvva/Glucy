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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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

private const val GEMMA_SIZE = "2.48 GB"
internal const val CHAT_GPT = "ChatGPT"
private const val GEMMA = "Gemma 4 E2B"
private const val NANO = "Gemini Nano"
private const val LOCAL_GPU = "GPU"
private enum class Provider { NANO, GEMMA, CHATGPT }

/** The editor owns the window. Only its active contents change during capture. */
internal class MealPhotoState {
    var draft by mutableStateOf<MealPhotoDraft?>(null)
        private set

    fun open() {
        draft = MealPhotoDraft { draft = null }
    }

    fun canHideSheet(): Boolean {
        val active = draft ?: return true
        active.close()
        return false
    }
}

internal class MealPhotoDraft(val dismiss: () -> Unit) {
    var photo by mutableStateOf<Bitmap?>(null)
    var initial by mutableStateOf<MealResult?>(null)
    var edited by mutableStateOf<MealResult?>(null)
    var total by mutableStateOf("")
    var hint by mutableStateOf("")
    var discard by mutableStateOf(false)

    fun close() {
        if (total.isNotBlank() || hint.isNotBlank() || (edited != null && edited != initial)) discard = true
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
internal fun MealPhotoContent(draft: MealPhotoDraft, confirm: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var photo by draft::photo
    var provider by remember { mutableStateOf(Provider.NANO) }
    val gemma = provider == Provider.GEMMA
    val cloud = provider == Provider.CHATGPT
    var modelReady by remember { mutableStateOf(context.mealModel().exists()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val session = remember(draft, gemma, modelReady) {
        if (gemma && modelReady) GemmaSession(context.applicationContext) else null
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

    var cameraOpen by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) cameraOpen = true else error = R.string.meal_photo_read_error
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        session?.pickingPhoto = false
        if (uri != null) runTask(R.string.meal_photo_read_error) { photo = readMealPhoto(context, uri) }
    }
    if (cameraOpen) {
        MealPhotoCamera(
            session = session, manual = cloud,
            onReview = { image, answer ->
                cameraOpen = false
                photo = image
                draft.initial = answer
            },
            onDismiss = draft::close,
            onFailure = {
                cameraOpen = false
                error = R.string.meal_photo_read_error
            },
            onCaptured = { jpeg ->
                cameraOpen = false
                runTask(R.string.meal_photo_read_error) {
                    photo = withContext(Dispatchers.IO) { decodeMealPhoto(jpeg) }
                }
            }
        )
        return
    }
    if (draft.initial != null) {
        MealPhotoReview(requireNotNull(photo), draft, session, confirm)
        return
    }
    if (removeModel) AlertDialog(
        onDismissRequest = { removeModel = false },
        title = { Text(stringResource(R.string.deletequestion)) },
        text = { Text(GEMMA + " · " + GEMMA_SIZE) },
        confirmButton = {
            TextButton(onClick = {
                removeModel = false
                session?.releaseEngine()
                runTask {
                    withContext(Dispatchers.IO) {
                        val removed = context.mealModel().delete()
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
    if (offerDownload) AlertDialog(
        onDismissRequest = { offerDownload = false },
        title = { Text(GEMMA) },
        text = { Text(GEMMA_SIZE + " · GPU · Hugging Face") },
        confirmButton = {
            Button(shapes = ButtonDefaults.shapes(), onClick = {
                offerDownload = false
                runTask {
                    try {
                        progress = 0f
                        context.downloadMealModel { progress = it }
                        modelReady = true
                        provider = Provider.GEMMA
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
        Provider.GEMMA -> GEMMA
        Provider.CHATGPT -> CHAT_GPT
    }
    MealPanel(R.string.meal_photo_heading, if (busy) null else draft::close) {
        Column(
            modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            val prompt = mealPrompt(context.resources.configuration.locales[0].toLanguageTag())
            if (!busy) {
                ConnectedButtonGroup(
                    options = Provider.entries.filter { it != Provider.GEMMA || supportsMealModel() },
                    selectedOption = provider,
                    onOptionSelected = { provider = it; error = null },
                    label = {},
                    labelText = { when (it) {
                        Provider.NANO -> "Nano"
                        Provider.GEMMA -> "Gemma"
                        Provider.CHATGPT -> CHAT_GPT
                    } },
                    modifier = Modifier.fillMaxWidth(), itemHeight = 48.dp,
                    selectedContainerColor = journalTypeSelectedContainerColor(
                        JournalEntryType.CARBS, MaterialTheme.colorScheme.surfaceContainerHigh),
                    selectedContentColor = MaterialTheme.colorScheme.onSurface,
                    unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                if (bitmap != null) MealPreview(bitmap, showEntirePhoto = true)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(model, style = MaterialTheme.typography.titleMedium)
                    val stage = session?.stage
                    if (stage != null) GemmaStatus(stage) else {
                        val status = when {
                            busy || cloud && checking -> stringResource(R.string.debug_loading)
                            cloud -> stringResource(if (signedIn) R.string.mq_account_status_signed_in else R.string.clarity_not_signed_in)
                            gemma && !modelReady -> "$GEMMA_SIZE · $LOCAL_GPU"
                            gemma -> stringResource(R.string.meal_local) + " · $LOCAL_GPU · $GEMMA_SIZE"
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
                bitmap == null -> {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val gallery = stringResource(R.string.select_gallery_button)
                        IconButtonTooltip(gallery) {
                            FilledTonalIconButton(modifier = Modifier.size(56.dp), shapes = IconButtonDefaults.shapes(),
                                onClick = {
                                    try {
                                        session?.pickingPhoto = true
                                        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                    } catch (_: Exception) {
                                        session?.pickingPhoto = false
                                        error = R.string.meal_photo_read_error
                                    }
                                }) { Icon(Symbols.ImageFilled, gallery) }
                        }
                        PhotoButton(stringResource(R.string.meal_photo_camera), Symbols.PhotoCameraFilled, primary = true,
                            modifier = Modifier.weight(1f)) {
                            if (context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                                cameraOpen = true
                            } else permission.launch(Manifest.permission.CAMERA)
                        }
                    }
                }
                !cloud -> {
                    PhotoButton(stringResource(if (!gemma && download) R.string.meal_photo_download else R.string.meal_analyze),
                        primary = true) {
                        runTask {
                            val frame = withContext(Dispatchers.Default) { bitmap.modelSize() }
                            val answer = analyzeLocal(context, listOf(frame), session, download = download)
                            download = answer == null
                            draft.initial = answer
                        }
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
internal fun MealPanel(
    title: Int, back: (() -> Unit)?, action: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit
) {
    Column(Modifier.fillMaxWidth().navigationBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(start = if (back == null) 20.dp else 8.dp, end = 8.dp, bottom = 8.dp)
            .heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            if (back != null) MealIconButton(Symbols.ArrowBackFilled, R.string.navigate_back, back)
            Text(stringResource(title), style = MaterialTheme.typography.headlineSmallEmphasized, modifier = Modifier.weight(1f))
            action()
        }
        content()
    }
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
