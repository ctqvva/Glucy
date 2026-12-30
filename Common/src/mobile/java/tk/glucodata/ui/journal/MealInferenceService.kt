package tk.glucodata.ui.journal

import android.app.ActivityManager
import android.app.Application
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.ResponseFormat
import java.io.File
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import tk.glucodata.Log
import tk.glucodata.R

internal enum class MealModel(
    val repo: String, val filename: String, val revision: String, val digest: String,
    val bytes: Long, val sizeLabel: String, val accelerator: String
) {
    E2B("gemma-4-E2B-it-litert-lm", "gemma-4-E2B-it.litertlm",
        "c6a1202a829ddd234650c1adaebfa7215c935c8b",
        "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415", 2481831936L, "2.48 GB", "GPU"),
    E4B("gemma-4-E4B-it-litert-lm", "gemma-4-E4B-it.litertlm",
        "b36a48015f01c40eb6f973fc4dd3b7e67d1f734e",
        "5fe10535721076d52470ace26f54952b1648fbbaf5e56f707e5432a74dc5bd1d", 3486040064L, "3.49 GB", "GPU"),
    E4B_G6("Gemma4-E4B-IT-Tensor-NPU", "Gemma4-E4B-IT_Tensor_G6.litertlm",
        "c042912c1487ca92720fffbad41d3c805ce013f4",
        "2b2813bab2d96368f5350c466bf6fefd0cf0d4da2c723fd8f4ed685badd5d519", 3847006836L, "3.85 GB", "NPU");

    val title get() = if (this == E2B) "Gemma 4 E2B" else "Gemma 4 E4B"
    val url get() = "https://huggingface.co/litert-community/$repo/resolve/$revision/$filename"
}

internal fun largeMealModel(totalMem: Long, soc: String, arm64: Boolean): MealModel? = when {
    // Android reports usable physical memory after hardware reservations.
    totalMem < 10L * 1024 * 1024 * 1024 -> null
    arm64 && soc.trim().lowercase() in setOf("tensor g6", "google tensor g6") -> MealModel.E4B_G6
    else -> MealModel.E4B
}

internal fun Context.largeMealModel(): MealModel? {
    if (!supportsMealModel()) return null
    val info = ActivityManager.MemoryInfo()
    getSystemService(ActivityManager::class.java).getMemoryInfo(info)
    return largeMealModel(info.totalMem, if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else "",
        Build.SUPPORTED_64_BIT_ABIS.firstOrNull() == "arm64-v8a")
}

private const val SCHEMA = """{"type":"object","properties":{"vessel":{"type":"string"},"items":{"type":"array","maxItems":12,"items":{"type":"object","properties":{"name":{"type":"string"},"preparation":{"type":"string"},"grams":{"type":"integer"}},"required":["name","preparation","grams"]}}},"required":["vessel","items"]}"""

internal fun Context.mealModel(model: MealModel = MealModel.E2B) = File(noBackupFilesDir, "${model.revision}-${model.filename}")
internal fun Context.mealModelPart(model: MealModel = MealModel.E2B) = File(noBackupFilesDir, "${model.filename}.part")

// Process death during the download leaves the .part file behind. The picker
// only checks the completed model, so reclaim the partial file when the
// feature is reopened instead of letting it occupy gigabytes invisibly.
internal fun Context.cleanAbandonedMealDownload() {
    if (!downloadLock.tryLock()) return
    try {
        MealModel.entries.forEach { mealModelPart(it).delete() }
    } finally {
        downloadLock.unlock()
    }
}

internal fun supportsMealModel() = Build.VERSION.SDK_INT >= 28 && Process.is64Bit()

private val downloadLock = Mutex()

internal suspend fun Context.downloadMealModel(model: MealModel, progress: (Float) -> Unit) = withContext(Dispatchers.IO) {
    downloadLock.withLock {
        require(model == MealModel.E2B || model == largeMealModel())
        if (!mealModel(model).exists()) fetchMealModel(model, progress)
    }
}

private suspend fun Context.fetchMealModel(model: MealModel, progress: (Float) -> Unit) {
    // Reclaim any partial download left behind by process death before checking space.
    val tmp = mealModelPart(model)
    if (tmp.exists()) check(tmp.delete())
    check(supportsMealModel() && noBackupFilesDir.usableSpace > model.bytes + 512_000_000L)
    val digest = MessageDigest.getInstance("SHA-256")
    val url = URL(model.url)
    val connection = url.openConnection() as HttpsURLConnection
    try {
        connection.connectTimeout = 15000
        connection.readTimeout = 30000
        check(connection.responseCode == 200)
        connection.inputStream.use { input ->
            tmp.outputStream().use { out ->
                val buffer = ByteArray(128 * 1024)
                var total = 0L
                var last = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    check(total <= model.bytes)
                    digest.update(buffer, 0, count)
                    out.write(buffer, 0, count)
                    if (total - last >= 8_000_000) {
                        last = total
                        withContext(Dispatchers.Main) { progress(total.toFloat() / model.bytes) }
                    }
                }
                check(total == model.bytes && digest.digest().joinToString("") { "%02x".format(it) } == model.digest)
            }
        }
        currentCoroutineContext().ensureActive()
        check(tmp.renameTo(mealModel(model)))
    } finally {
        connection.disconnect()
        tmp.delete()
    }
}

internal class MealGpuTimeout : Exception()

private const val WARM_GEMMA = 1
private const val GEMMA_REQUEST = 2
private const val NANO_REQUEST = 3

// Keep both SDKs off the CGM process. Only Gemma clients request accelerator warmup.
class MealInferenceService : Service() {
    private val worker = HandlerThread("MealInference")
    private var engine: Engine? = null
    private var loaded: MealModel? = null
    private var mlKitInitialized = false
    private lateinit var inbox: Messenger

    override fun onCreate() {
        super.onCreate()
        check(supportsMealModel() && Application.getProcessName() == "$packageName:ml")
        worker.start()
        inbox = Messenger(Handler(worker.looper) { request ->
            handle(request)
            true
        })
    }

    @OptIn(com.google.ai.edge.litertlm.ExperimentalApi::class)
    private fun handle(request: Message) {
        val response = Message.obtain(null, request.what)
        try {
            if (request.what == WARM_GEMMA) {
                val model = MealModel.valueOf(requireNotNull(request.data.getString("model")))
                require(model == MealModel.E2B || model == largeMealModel())
                if (loaded != model) {
                    loaded = null
                    engine?.close()
                    engine = null
                    val tensor = model == MealModel.E4B_G6
                    ExperimentalFlags.enableSpeculativeDecoding = false
                    val config = EngineConfig(modelPath = mealModel(model).path,
                        backend = if (tensor) Backend.NPU(applicationInfo.nativeLibraryDir) else Backend.GPU(),
                        visionBackend = Backend.GPU(), cacheDir = codeCacheDir.path, maxNumImages = 2,
                        maxNumTokens = if (tensor) 4096 else 2048)
                    engine = Engine(config).apply { initialize() }
                    loaded = model
                }
                response.data.putBoolean("ready", true)
                request.replyTo.send(response)
                return
            }
            val frames = (0..1).mapNotNull { request.data.getByteArray("frame$it") }
            val prompt = requireNotNull(request.data.getString("prompt"))
            val label = request.data.getBoolean("label")
            val bitmaps = if (request.what == NANO_REQUEST) frames else frames.takeLast(1)
            val images = bitmaps.map { requireNotNull(BitmapFactory.decodeByteArray(it, 0, it.size)) }
            // Android initializes ML Kit in the default process only.
            if (!mlKitInitialized && (request.what == NANO_REQUEST || images.isNotEmpty())) {
                try {
                    com.google.mlkit.common.MlKit.initialize(applicationContext)
                    mlKitInitialized = true
                } catch (failure: Exception) {
                    if (request.what == NANO_REQUEST) throw failure
                }
            }
            val hints = if (mlKitInitialized && images.isNotEmpty()) runBlocking {
                visualMealHints(applicationContext, images.last(), label) {
                    response.data.putString("imageKey", it)
                }
            } else ""
            if (request.what == NANO_REQUEST) {
                val result = runBlocking {
                    nanoMeal(images, prompt + hints, request.data.getBoolean("download")) {
                        response.data.putString("baseModel", it)
                    }
                }
                if (result == null) response.data.putBoolean("download", true)
                else response.data.putString("result", result)
            } else {
                check(request.what == GEMMA_REQUEST && loaded?.name == request.data.getString("model"))
                val parts = frames.map { Content.ImageBytes(it) } + Content.Text(prompt + hints)
                val config = ConversationConfig(enableResponseFormat = true, maxOutputToken = 384)
                val result = checkNotNull(engine).createConversation(config).use {
                    it.sendMessage(Contents.of(parts), responseFormat = ResponseFormat.json(if (label) LABEL_SCHEMA else SCHEMA))
                        .contents.contents.filterIsInstance<Content.Text>().single().text
                }
                if (result.length <= 8192) response.data.putString("result", result)
            }
        } catch (_: NanoUnavailable) {
            response.data.putBoolean("unavailable", true)
        } catch (failure: Throwable) {
            if (failure is VirtualMachineError || failure is ThreadDeath) throw failure
            // No SDK messages, prompts, photo contents or model replies in the trace.
            response.data.putString("failure", failure.javaClass.simpleName)
        }
        request.replyTo?.let { runCatching { it.send(response) } }
    }

    override fun onBind(intent: Intent): IBinder = inbox.binder

    override fun onDestroy() {
        super.onDestroy()
        // A native call can still be compiling or generating. Only this dedicated process may exit.
        if (Build.VERSION.SDK_INT >= 28 && Application.getProcessName() == "$packageName:ml") {
            Process.killProcess(Process.myPid())
        }
    }
}

internal data class GemmaStage(val label: Int, val since: Long = SystemClock.elapsedRealtime())

// One binding per open meal, shared across the camera, gallery and text corrections.
// Lifecycle callbacks and requests all run on the main thread.
internal class GemmaSession(private val context: Context, private val model: MealModel = MealModel.E2B) : DefaultLifecycleObserver, AutoCloseable {
    private var engine by mutableStateOf<MealEngine?>(null)
    private var started = false
    var pickingPhoto = false
    private val main = Handler(Looper.getMainLooper())
    private val release = Runnable { close() }
    val stage get() = engine?.stage

    override fun onStart(owner: LifecycleOwner) {
        main.removeCallbacks(release)
        started = true
        acquire()
    }

    override fun onStop(owner: LifecycleOwner) {
        started = false
        // A full-screen system picker stops the activity too. Bound the exception
        // so leaving the picker open cannot pin the GPU indefinitely.
        if (pickingPhoto) main.postDelayed(release, 120_000L) else close()
    }

    private fun acquire(): MealEngine {
        check(started)
        return engine?.takeIf { it.bound } ?: MealEngine(context, model = model).also { engine = it }
    }

    suspend fun label(frame: Bitmap) = acquire().label(frame)
    suspend fun run(frames: List<Bitmap>, prompt: String) = acquire().run(frames, prompt)

    override fun close() {
        main.removeCallbacks(release)
        started = false
        releaseEngine()
    }

    fun releaseEngine() {
        engine?.close()
        engine = null
    }
}

internal class MealEngine(
    private val context: Context, private val gemma: Boolean = true, private val model: MealModel = MealModel.E2B
) : ServiceConnection, AutoCloseable {
    private val service = CompletableDeferred<Messenger>()
    private var active: CompletableDeferred<android.os.Bundle>? = null
    var bound = supportsMealModel() && try {
        context.bindService(Intent(context, MealInferenceService::class.java), this, Context.BIND_AUTO_CREATE)
    } catch (_: RuntimeException) {
        false
    }
        private set
    var stage by mutableStateOf(if (gemma && bound) GemmaStage(R.string.meal_starting_model) else null)
        private set

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        if (!bound) return
        val remote = Messenger(binder)
        try {
            if (!gemma) {
                service.complete(remote)
                return
            }
            val start = SystemClock.elapsedRealtime()
            Log.i("MealPhoto", "Gemma ${model.name} ${model.accelerator} initialization started")
            val warm = Message.obtain(null, WARM_GEMMA)
            warm.data.putString("model", model.name)
            warm.replyTo = Messenger(Handler(Looper.getMainLooper()) { response ->
                if (!bound) return@Handler true
                stage = null
                if (response.data.getBoolean("ready")) {
                    Log.i("MealPhoto", "Gemma ${model.name} ${model.accelerator} ready in ${SystemClock.elapsedRealtime() - start} ms")
                    service.complete(remote)
                } else {
                    Log.w("MealPhoto", "Gemma ${model.name} ${model.accelerator} initialization failed: ${response.data.getString("failure")}")
                    service.completeExceptionally(IllegalStateException())
                    close()
                }
                true
            })
            remote.send(warm)
        } catch (_: android.os.RemoteException) {
            onServiceDisconnected(name)
        }
    }

    override fun onServiceDisconnected(name: ComponentName) {
        tk.glucodata.Log.w("MealPhoto", "Inference service disconnected (Gemma=$gemma)")
        val failure = IllegalStateException()
        service.completeExceptionally(failure)
        active?.completeExceptionally(failure)
        close()
    }

    override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
    override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)

    private suspend fun <T : Any> gpuStage(stage: String, limit: Long, action: suspend () -> T): T {
        return withTimeoutOrNull(limit) { action() } ?: run {
            Log.w("MealPhoto", "Gemma ${model.name} ${model.accelerator} $stage timed out after $limit ms")
            close()
            throw MealGpuTimeout()
        }
    }

    suspend fun run(frames: List<Bitmap>, prompt: String, download: Boolean = false): MealPlate? =
        generate(frames, prompt, download, label = false)?.let { readPlate(requireNotNull(it.getString("result"))) }

    suspend fun label(frame: Bitmap, download: Boolean = false): MealPackage? =
        generate(listOf(frame), LABEL_PROMPT, download, label = true)?.let {
            readPackage(requireNotNull(it.getString("result")), it.getString("imageKey"))
        }

    private suspend fun generate(frames: List<Bitmap>, prompt: String, download: Boolean, label: Boolean): android.os.Bundle? {
        if (!gemma && !bound) throw NanoUnavailable()
        check(bound && frames.size <= 2 && active == null)
        val reply = CompletableDeferred<android.os.Bundle>()
        active = reply
        val start = SystemClock.elapsedRealtime()
        var generation: GemmaStage? = null
        try {
            val request = Message.obtain(null, if (gemma) GEMMA_REQUEST else NANO_REQUEST)
            if (gemma) request.data.putString("model", model.name)
            request.data.putBoolean("download", download)
            request.data.putString("prompt", prompt)
            request.data.putBoolean("label", label)
            val bytes = withContext(Dispatchers.Default) {
                frames.map { frame ->
                    val jpeg = frame.mealJpeg()
                    // Keep the label resolution while fitting a noisy frame into the Binder budget.
                    if (label && jpeg.size > 480_000) frame.mealJpeg(quality = 65) else jpeg
                }
            }
            require(bytes.sumOf { it.size } <= 480_000)
            bytes.forEachIndexed { index, image -> request.data.putByteArray("frame$index", image) }
            request.replyTo = Messenger(Handler(Looper.getMainLooper()) {
                reply.complete(it.data)
                true
            })
            val data = if (gemma) {
                val remote = gpuStage("startup", 120_000L) { service.await() }
                // The session may have stopped while JPEG encoding was off-thread.
                reply.ensureActive()
                generation = GemmaStage(
                    if (frames.isEmpty()) R.string.meal_updating_items else R.string.meal_analyzing_photo
                )
                stage = generation
                Log.i("MealPhoto", "Gemma ${model.name} ${model.accelerator} generation started")
                remote.send(request)
                gpuStage("generation", 90_000L) { reply.await() }
            } else withTimeout(if (download) 600_000L else 90_000L) {
                service.await().send(request)
                reply.await()
            }
            data.getString("baseModel")?.let { Log.i("MealPhoto", "AICore base model: $it") }
            if (data.getBoolean("unavailable")) throw NanoUnavailable()
            if (data.getBoolean("download")) return null
            data.getString("failure")?.let { tk.glucodata.Log.w("MealPhoto", "Inference failed (Gemma=$gemma): $it") }
            return data
        } finally {
            active = null
            if (gemma) {
                val end = SystemClock.elapsedRealtime()
                val duration = generation?.let { "${end - it.since} ms" } ?: "not started"
                Log.i("MealPhoto", "Gemma ${model.name} ${model.accelerator} generation: $duration, request total: ${end - start} ms")
                // Cancelling a coroutine cannot interrupt a native generation. Drop
                // the binding so a later request never queues behind abandoned work.
                if (generation != null) {
                    stage = null
                    if (!reply.isCompleted) close()
                }
            }
        }
    }

    override fun close() {
        stage = null
        service.cancel()
        active?.cancel()
        if (bound) {
            bound = false
            context.unbindService(this)
        }
    }
}
