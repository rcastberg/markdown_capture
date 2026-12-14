package org.castberg.markdowncapture

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.location.LocationManager
import android.media.ExifInterface
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.castberg.markdowncapture.data.ApiException
import org.castberg.markdowncapture.data.AppSettings
import org.castberg.markdowncapture.data.CaptureRecord
import org.castberg.markdowncapture.data.DEFAULT_TABS
import org.castberg.markdowncapture.data.LlmClient
import org.castberg.markdowncapture.data.ProviderCredential
import org.castberg.markdowncapture.data.SettingsRepository
import org.castberg.markdowncapture.data.TabConfig
import org.castberg.markdowncapture.data.isMistralOcr
import org.castberg.markdowncapture.data.providerByName
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Per-save knobs threaded from the capture entry points down to [MainViewModel.saveFiles].
 * [beforeSave] runs after the LLM call and right before anything is written (resubmit-and-replace
 * uses it to refuse a failed analysis and to move the original note aside).
 */
private class SaveOptions(
    val userContext: String = "",
    val datePrefix: String? = null,
    val beforeSave: suspend (hasError: Boolean) -> Unit = {}
)

/** The original note and resources folder, renamed out of the way during a replace. */
private class MovedNote(val baseName: String, val md: DocumentFile?, val resources: DocumentFile?)

/** Automatic retries per failed capture before it is left for a manual resubmit. */
private const val MAX_RECOVERY_ATTEMPTS = 3

/** Waits before each in-place retry of a transient LLM failure (see MainViewModel.withNetworkRetry). */
private val RETRY_DELAYS_MS = longArrayOf(10_000L, 30_000L, 60_000L)
/** How long a retry waits for a validated connection before trying anyway. */
private const val NETWORK_WAIT_MS = 5 * 60 * 1000L

private data class LocationData(
    val latitude: Double,
    val longitude: Double,
    val name: String? = null,
    val address: String? = null
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val settingsRepo = SettingsRepository(application)
    private val httpClient = OkHttpClient()

    val settings = settingsRepo.settings.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        AppSettings()
    )

    val history = settingsRepo.history.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        emptyList()
    )

    sealed class Screen {
        object Camera : Screen()
        object Settings : Screen()
        data class Processing(val step: String) : Screen()
        data class ViewCapture(val record: CaptureRecord) : Screen()
        data class Error(val message: String, val imageBytes: ByteArray?) : Screen()
    }

    var screen by mutableStateOf<Screen>(Screen.Camera)
        private set

    var saveMessage by mutableStateOf<String?>(null)
        private set

    private val _finishEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val finishEvent: SharedFlow<Unit> = _finishEvent.asSharedFlow()

    private var inactivityJob: Job? = null

    fun startInactivityTimer() {
        if (screen !is Screen.Camera) return
        inactivityJob?.cancel()
        inactivityJob = viewModelScope.launch {
            delay(2 * 60 * 1000L)
            // Never close the app while a capture is still being processed — finishing
            // clears the ViewModel and cancels the in-flight job, losing the photo.
            while (!canAutoClose) delay(5_000L)
            _finishEvent.emit(Unit)
        }
    }

    fun cancelInactivityTimer() {
        inactivityJob?.cancel()
        inactivityJob = null
    }

    var activeTabIndex by mutableStateOf(0)
        private set

    fun onTabSelected(index: Int) { activeTabIndex = index }

    var isMultiMode by mutableStateOf(false)
        private set

    var pendingImageCount by mutableStateOf(0)
        private set

    private var jobCount by mutableStateOf(0)

    /** Captures, resubmits and recoveries in flight; non-zero keeps [ProcessingService] running. */
    var backgroundJobCount: Int
        get() = jobCount
        private set(value) {
            val previous = jobCount
            jobCount = value
            ProcessingService.update(getApplication(), previous, value)
        }

    override fun onCleared() {
        ProcessingService.update(getApplication(), jobCount, 0)
        super.onCleared()
    }

    private val _pendingImages = mutableListOf<ByteArray>()

    /** When on, every capture (camera, gallery, or a multi-image Send) asks for context text first. */
    var isContextMode by mutableStateOf(false)
        private set

    fun toggleContextMode() { isContextMode = !isContextMode }

    /** A capture waiting on the context dialog. */
    sealed class PendingContext {
        class Single(val bytes: ByteArray) : PendingContext()
        data class Multi(val count: Int) : PendingContext()
    }

    var pendingContext by mutableStateOf<PendingContext?>(null)
        private set

    /** Called from the context dialog; a blank [text] sends the capture without context. */
    fun submitContext(text: String) {
        when (val p = pendingContext) {
            is PendingContext.Single -> { pendingContext = null; startSingleCapture(p.bytes, text.trim()) }
            is PendingContext.Multi  -> { pendingContext = null; startMultiCapture(text.trim()) }
            null -> {}
        }
    }

    /** Throws away a single photo waiting on the dialog; queued multi-mode photos stay queued. */
    fun discardPendingContext() {
        pendingContext = null
        startInactivityTimer()
    }

    /**
     * Whether the app may close itself (screen-off or inactivity). Only from the bare
     * camera screen with nothing in flight: finishing clears the ViewModel, which would
     * cancel a running capture/resubmit, drop unsent multi-mode photos, or yank away a
     * note or error message the user is still reading.
     */
    val canAutoClose: Boolean
        get() = screen is Screen.Camera && backgroundJobCount == 0 && pendingImageCount == 0 &&
                pendingContext == null

    fun toggleMultiMode() {
        isMultiMode = !isMultiMode
        if (!isMultiMode) {
            _pendingImages.clear()
            pendingImageCount = 0
        }
    }

    init {
        viewModelScope.launch {
            val s = settingsRepo.settings.first()
            activeTabIndex = s.defaultTab.coerceIn(0, (s.tabs.size - 1).coerceAtLeast(0))
            isMultiMode = s.multiCaptureDefault
        }
    }

    private var lastImageBytes: ByteArray? = null

    fun navigateToSettings() { cancelInactivityTimer(); screen = Screen.Settings }
    fun navigateToCamera()   { saveMessage = null; screen = Screen.Camera; startInactivityTimer() }
    fun clearSaveMessage()   { saveMessage = null }

    fun viewCapture(record: CaptureRecord) { cancelInactivityTimer(); screen = Screen.ViewCapture(record) }

    // ── Credential helpers ────────────────────────────────────────────────────

    private fun resolveCredential(s: AppSettings, providerName: String): ProviderCredential =
        s.providerCredentials.find { it.providerName == providerName }
            ?: ProviderCredential(providerName, "")

    private fun resolveBaseUrl(credential: ProviderCredential): String =
        if (credential.providerName == "Custom") credential.customUrl
        else providerByName(credential.providerName).baseUrl

    private fun defaultPromptForTab(tab: TabConfig) = when (tab.id) {
        "transcribe" -> LlmClient.DEFAULT_TRANSCRIBE_PROMPT
        "detail"     -> LlmClient.DEFAULT_ANALYSIS_PROMPT
        else         -> LlmClient.DEFAULT_MEDIUM_ANALYSIS_PROMPT
    }

    private fun tabAt(s: AppSettings, index: Int): TabConfig =
        s.tabs.getOrElse(index) { s.tabs.firstOrNull() ?: DEFAULT_TABS[0] }

    /** Image names written by [saveMultipleFiles]: "image-1.jpg", "image-2.jpg", … */
    private val MULTI_IMAGE_NAME = Regex("image-(\\d+)\\.jpg")

    // ── Single capture ────────────────────────────────────────────────────────

    fun onImageCaptured(bytes: ByteArray) {
        cancelInactivityTimer()
        if (isMultiMode) {
            _pendingImages.add(bytes)
            pendingImageCount = _pendingImages.size
            return
        }
        if (isContextMode) {
            pendingContext = PendingContext.Single(bytes)
            return
        }
        startSingleCapture(bytes, "")
    }

    private fun startSingleCapture(bytes: ByteArray, userContext: String) {
        lastImageBytes = bytes
        screen = Screen.Camera
        val location = getLastKnownLocation()
        val tabIndex = activeTabIndex   // the tab at capture time, even if the user swipes on
        backgroundJobCount++
        viewModelScope.launch {
            try {
                val s = settings.value
                val corrected = fixImageOrientation(bytes, s.imageQuality)
                lastImageBytes = corrected

                val (baseName, markdown, hasError) = processAndSaveSingleImage(corrected, tabIndex, s, location, SaveOptions(userContext))

                settingsRepo.addRecord(CaptureRecord(
                    id        = System.currentTimeMillis().toString(),
                    baseName  = baseName,
                    markdown  = markdown,
                    timestamp = System.currentTimeMillis(),
                    folderUri = s.outputFolderUri,
                    hasError  = hasError,
                    tabId     = tabAt(s, tabIndex).id
                ))

                saveMessage = if (hasError) "Saved with errors: $baseName" else "Saved: $baseName"
                startInactivityTimer()
            } catch (e: Exception) {
                saveMessage = "Save failed: ${e.message ?: "Unknown error"}"
            } finally {
                backgroundJobCount--
            }
        }
    }

    // ── Multi-image capture ───────────────────────────────────────────────────

    fun onSendMultiImages() {
        cancelInactivityTimer()
        if (_pendingImages.isEmpty()) return
        if (isContextMode) {
            pendingContext = PendingContext.Multi(_pendingImages.size)
            return
        }
        startMultiCapture("")
    }

    private fun startMultiCapture(userContext: String) {
        val images = _pendingImages.toList()
        if (images.isEmpty()) return
        _pendingImages.clear()
        pendingImageCount = 0
        val location = getLastKnownLocation()
        val tabIndex = activeTabIndex
        backgroundJobCount++
        viewModelScope.launch {
            try {
                val s = settings.value
                val corrected = images.map { fixImageOrientation(it, s.imageQuality) }

                val (baseName, markdown, hasError) = processAndSaveMultipleImages(corrected, tabIndex, s, location, SaveOptions(userContext))

                settingsRepo.addRecord(CaptureRecord(
                    id        = System.currentTimeMillis().toString(),
                    baseName  = baseName,
                    markdown  = markdown,
                    timestamp = System.currentTimeMillis(),
                    folderUri = s.outputFolderUri,
                    hasError  = hasError,
                    tabId     = tabAt(s, tabIndex).id
                ))

                saveMessage = if (hasError) "Saved with errors: $baseName" else "Saved: $baseName"
                startInactivityTimer()
            } catch (e: Exception) {
                saveMessage = "Save failed: ${e.message ?: "Unknown error"}"
            } finally {
                backgroundJobCount--
            }
        }
    }

    // ── Resubmit ──────────────────────────────────────────────────────────────

    /**
     * Re-analyses a saved capture's images with another tab. With [replace], the new note takes
     * the old one's place: the original is renamed aside just before the new files are written,
     * deleted once they are, and restored if anything fails — a failed analysis never costs the
     * user the note they had. The replacement keeps the original's date prefix.
     */
    fun resubmit(record: CaptureRecord, tabIndex: Int, replace: Boolean = false) {
        cancelInactivityTimer()
        val currentLocation = getLastKnownLocation()
        backgroundJobCount++
        inFlightRecordIds += record.id
        viewModelScope.launch {
            runCatching {
                screen = Screen.Processing("Loading image…")
                val newRecord = resubmitRecord(record, tabIndex, replace, currentLocation) { step ->
                    screen = Screen.Processing(step)
                }
                if (replace) {
                    saveMessage = "Replaced: ${newRecord.baseName}"
                    screen = Screen.ViewCapture(newRecord)
                } else {
                    saveMessage = if (newRecord.hasError) "Saved with errors: ${newRecord.baseName}"
                                  else "Saved: ${newRecord.baseName}"
                    screen = Screen.Camera
                    startInactivityTimer()
                }
            }.onFailure { e ->
                screen = Screen.Error(e.message ?: "Unknown error", lastImageBytes)
            }
            inFlightRecordIds -= record.id
            backgroundJobCount--
        }
    }

    /**
     * The work behind [resubmit], shared with [recoverFailedCaptures]: reloads the record's images
     * and frontmatter, analyses them with the tab at [tabIndex], saves the new note, and updates
     * the history. Throws on failure; with [replace] the original is then left as it was.
     */
    private suspend fun resubmitRecord(
        record: CaptureRecord,
        tabIndex: Int,
        replace: Boolean,
        currentLocation: LocationData?,
        onProgress: (String) -> Unit = {}
    ): CaptureRecord {
        val context: Context = getApplication()
        val s = settings.value

        val folder = withContext(Dispatchers.IO) {
            DocumentFile.fromTreeUri(context, Uri.parse(record.folderUri))
        } ?: error("Cannot access folder")
        val noteDir = folder.findFile("_resources")?.findFile(record.baseName)
            ?: error("Resources folder not found")
        // Single captures save "image.jpg"; multi-image captures save
        // "image-1.jpg", "image-2.jpg", … (see saveFiles / saveMultipleFiles).
        val imageFiles = noteDir.findFile("image.jpg")?.let { listOf(it) }
            ?: noteDir.listFiles()
                .mapNotNull { f -> MULTI_IMAGE_NAME.matchEntire(f.name ?: "")?.let { it.groupValues[1].toInt() to f } }
                .sortedBy { it.first }
                .map { it.second }
        if (imageFiles.isEmpty()) error("Image not found")
        val frontmatter = withContext(Dispatchers.IO) { readFrontmatter(folder, record.baseName) }
        val userContext = frontmatter["context"].orEmpty()
        // Where the photo was taken, not where the phone is now; fall back to the
        // current position only for notes saved without coordinates.
        val location = storedLocation(frontmatter) ?: currentLocation
        val images = withContext(Dispatchers.IO) {
            imageFiles.map { file ->
                context.contentResolver.openInputStream(file.uri)?.use { it.readBytes() }
                    ?: error("Cannot read ${file.name}")
            }
        }

        onProgress(if (images.size > 1) "Analyzing ${images.size} images…" else "Analyzing image…")
        val corrected = images.map { fixImageOrientation(it, s.imageQuality) }
        lastImageBytes = corrected.first()

        var moved: MovedNote? = null
        val opts = SaveOptions(
            userContext = userContext,
            datePrefix  = if (replace) DATE_PREFIX.find(record.baseName)?.value else null,
            beforeSave  = { analysisFailed ->
                if (replace) {
                    if (analysisFailed) error("Analysis failed; the original note was kept")
                    moved = withContext(Dispatchers.IO) { moveAside(folder, record.baseName) }
                }
            }
        )
        val (baseName, markdown, hasError) = try {
            if (corrected.size == 1) {
                processAndSaveSingleImage(corrected.first(), tabIndex, s, location, opts, onProgress)
            } else {
                processAndSaveMultipleImages(corrected, tabIndex, s, location, opts, onProgress)
            }
        } catch (e: Exception) {
            moved?.let { withContext(Dispatchers.IO) { restoreMoved(it) } }
            throw e
        }
        moved?.let { withContext(Dispatchers.IO) { deleteMoved(it) } }

        val newRecord = CaptureRecord(
            id        = System.currentTimeMillis().toString(),
            baseName  = baseName,
            markdown  = markdown,
            timestamp = if (replace) record.timestamp else System.currentTimeMillis(),
            folderUri = s.outputFolderUri,
            hasError  = hasError,
            tabId     = tabAt(s, tabIndex).id
        )
        if (replace) settingsRepo.replaceRecord(record.id, newRecord)
        else settingsRepo.addRecord(newRecord)
        return newRecord
    }

    // ── Recovery of failed captures ───────────────────────────────────────────

    /** History entries a resubmit or recovery is working on right now. */
    private val inFlightRecordIds = mutableSetOf<String>()
    private var recoveryJob: Job? = null

    /**
     * Re-runs captures whose analysis failed, silently, as a resubmit-and-replace with the tab
     * they were taken with. Called on every [MainActivity.onStart]: the usual failure is a
     * connection the OS dropped while the screen was off ("Software caused connection abort"),
     * so the next time the app is opened or the screen comes back on is the time to retry.
     *
     * Only with a validated internet connection, so an offline start does not burn an attempt.
     * Each record gets [MAX_RECOVERY_ATTEMPTS]; after that it stays failed for a manual resubmit.
     * Records saved before 1.7 carry no tab id: they are matched by the `model:` frontmatter
     * and skipped when no tab uses that model.
     */
    fun recoverFailedCaptures() {
        if (recoveryJob?.isActive == true) return
        recoveryJob = viewModelScope.launch {
            val s = settingsRepo.settings.first()
            val failed = settingsRepo.history.first().filter {
                it.hasError && it.recoveryAttempts < MAX_RECOVERY_ATTEMPTS &&
                    it.folderUri == s.outputFolderUri
            }
            for (record in failed) {
                if (!hasInternet()) return@launch
                // Not one the user is resubmitting or has open: replacing it would pull the
                // note out from under them.
                if (record.id in inFlightRecordIds ||
                    (screen as? Screen.ViewCapture)?.record?.id == record.id) continue
                val tabIndex = withContext(Dispatchers.IO) { recoveryTabIndex(record, s) }
                if (tabIndex == null) {
                    settingsRepo.replaceRecord(record.id, record.copy(recoveryAttempts = MAX_RECOVERY_ATTEMPTS))
                    continue
                }
                backgroundJobCount++
                inFlightRecordIds += record.id
                try {
                    val newRecord = resubmitRecord(record, tabIndex, replace = true, currentLocation = null)
                    saveMessage = "Recovered: ${newRecord.baseName}"
                } catch (e: Exception) {
                    settingsRepo.replaceRecord(record.id, record.copy(recoveryAttempts = record.recoveryAttempts + 1))
                } finally {
                    inFlightRecordIds -= record.id
                    backgroundJobCount--
                }
            }
        }
    }

    private fun recoveryTabIndex(record: CaptureRecord, s: AppSettings): Int? {
        if (record.tabId.isNotBlank()) {
            return s.tabs.indexOfFirst { it.id == record.tabId }.takeIf { it >= 0 }
        }
        val folder = DocumentFile.fromTreeUri(getApplication(), Uri.parse(record.folderUri)) ?: return null
        val model = readFrontmatter(folder, record.baseName)["model"] ?: return null
        return s.tabs.indexOfFirst { !it.noLlm && it.model == model }.takeIf { it >= 0 }
    }

    /**
     * Runs an LLM call, retrying transient failures in place: a dropped or timed-out connection
     * (IOException, e.g. "Software caused connection abort" on a network change), a busy server
     * (429) or a server error (5xx). Before each retry it waits [RETRY_DELAYS_MS] and then for a
     * validated connection (up to [NETWORK_WAIT_MS]), so a retry starts as soon as the network is
     * back. Anything else (bad key, unknown model, unparseable answer) fails at once, as do the
     * transient errors once the retries are used up; recovery on the next start then takes over.
     * ProcessingService's wake lock keeps the CPU up through the waits.
     */
    private suspend fun <T> withNetworkRetry(onProgress: (String) -> Unit, block: suspend () -> T): T {
        var attempt = 0
        while (true) {
            try {
                return block()
            } catch (e: Exception) {
                val transient = e is IOException || (e is ApiException && (e.code == 429 || e.code >= 500))
                if (!transient || attempt >= RETRY_DELAYS_MS.size) throw e
                onProgress("Connection problem, retrying (${attempt + 1}/${RETRY_DELAYS_MS.size})…")
                delay(RETRY_DELAYS_MS[attempt++])
                withTimeoutOrNull(NETWORK_WAIT_MS) { while (!hasInternet()) delay(5_000L) }
            }
        }
    }

    private fun hasInternet(): Boolean {
        val cm = getApplication<Application>().getSystemService(ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
               caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    // ── Common single-image processing ────────────────────────────────────────

    private suspend fun processAndSaveSingleImage(
        corrected: ByteArray,
        tabIndex: Int,
        s: AppSettings,
        location: LocationData?,
        opts: SaveOptions,
        onProgress: (String) -> Unit = {}
    ): Triple<String, String, Boolean> {
        val tab = tabAt(s, tabIndex)

        if (tab.noLlm) {
            val filename = LocalTime.now().format(DateTimeFormatter.ofPattern("HHmmss"))
            opts.beforeSave(false)
            onProgress("Saving…")
            val baseName = saveFiles(corrected, filename, "", s, location, opts = opts)
            return Triple(baseName, "", false)
        }

        val credential = resolveCredential(s, tab.providerName)
        val baseUrl    = resolveBaseUrl(credential)

        var hasError = false
        var markdown = ""
        var ocrImages: List<Pair<String, ByteArray>> = emptyList()
        var extractedFilename: String? = null

        try {
            if (isMistralOcr(tab.model)) {
                val result = withNetworkRetry(onProgress) { LlmClient.ocrImage(baseUrl, credential.apiKey, corrected) }
                markdown  = result.markdown
                ocrImages = result.extractedImages
            } else {
                val prompt = tab.systemPrompt.ifBlank { defaultPromptForTab(tab) }
                val raw = withNetworkRetry(onProgress) {
                    LlmClient.analyzeImage(baseUrl, credential.apiKey, corrected, tab.model, prompt, tab.maxTokens, opts.userContext)
                }
                val (extracted, body) = LlmClient.extractFilename(raw)
                markdown = body
                extractedFilename = extracted
            }
        } catch (e: Exception) {
            markdown = "> Analysis failed: ${e.message}"
            hasError = true
        }

        onProgress("Naming document…")
        val filename = extractedFilename ?: fallbackFilename(markdown, hasError)

        opts.beforeSave(hasError)
        onProgress("Saving…")
        val baseName = saveFiles(corrected, filename, markdown, s, location, ocrImages, tab.model, opts)

        return Triple(baseName, markdown, hasError)
    }

    // ── Common multi-image processing ─────────────────────────────────────────

    private suspend fun processAndSaveMultipleImages(
        corrected: List<ByteArray>,
        tabIndex: Int,
        s: AppSettings,
        location: LocationData?,
        opts: SaveOptions,
        onProgress: (String) -> Unit = {}
    ): Triple<String, String, Boolean> {
        val tab = tabAt(s, tabIndex)

        if (tab.noLlm) {
            val filename = LocalTime.now().format(DateTimeFormatter.ofPattern("HHmmss"))
            opts.beforeSave(false)
            onProgress("Saving…")
            val baseName = saveMultipleFiles(corrected, filename, "", s, location, opts = opts)
            return Triple(baseName, "", false)
        }

        val credential = resolveCredential(s, tab.providerName)
        val baseUrl    = resolveBaseUrl(credential)

        var hasError = false
        var markdown = ""
        var ocrImages: List<Pair<String, ByteArray>> = emptyList()
        var extractedFilename: String? = null

        try {
            if (isMistralOcr(tab.model)) {
                val parts = mutableListOf<String>()
                val imgs  = mutableListOf<Pair<String, ByteArray>>()
                corrected.forEach { bytes ->
                    val result = withNetworkRetry(onProgress) { LlmClient.ocrImage(baseUrl, credential.apiKey, bytes) }
                    parts.add(result.markdown)
                    imgs.addAll(result.extractedImages)
                }
                markdown  = parts.joinToString("\n\n---\n\n")
                ocrImages = imgs
            } else {
                val prompt = tab.systemPrompt.ifBlank { defaultPromptForTab(tab) }
                val raw = withNetworkRetry(onProgress) {
                    LlmClient.analyzeImages(baseUrl, credential.apiKey, corrected, tab.model, prompt, tab.maxTokens, opts.userContext)
                }
                val (extracted, body) = LlmClient.extractFilename(raw)
                markdown = body
                extractedFilename = extracted
            }
        } catch (e: Exception) {
            markdown = "> Analysis failed: ${e.message}"
            hasError = true
        }

        val filename = extractedFilename ?: fallbackFilename(markdown, hasError)

        opts.beforeSave(hasError)
        onProgress("Saving…")
        val baseName = saveMultipleFiles(corrected, filename, markdown, s, location, ocrImages, tab.model, opts)

        return Triple(baseName, markdown, hasError)
    }

    // ── File helpers ──────────────────────────────────────────────────────────

    /** Used when the model didn't include a "FILENAME:" line (e.g. Mistral OCR, which
     *  takes no custom instructions, or a model that ignored the request). */
    private fun fallbackFilename(markdown: String, hasError: Boolean): String {
        // A failed analysis's "heading" is the error text ("analysis-failed-software-caused-…").
        if (hasError) return "capture-failed-" + LocalTime.now().format(DateTimeFormatter.ofPattern("HHmmss"))
        val heading = markdown.lineSequence()
            .firstOrNull { it.isNotBlank() }
            ?.trimStart('#', ' ')
            .orEmpty()
        return heading.takeIf { it.isNotBlank() }
            ?.let { LlmClient.sanitizeFilename(it) }
            ?: "captured-${System.currentTimeMillis()}"
    }

    private suspend fun fixImageOrientation(bytes: ByteArray, quality: Int): ByteArray =
        withContext(Dispatchers.IO) {
            runCatching {
                val orientation = ExifInterface(ByteArrayInputStream(bytes))
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                val rotation = when (orientation) {
                    ExifInterface.ORIENTATION_ROTATE_90  -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> return@withContext bytes
                }
                val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    ?: return@withContext bytes
                val rotated = Bitmap.createBitmap(
                    source, 0, 0, source.width, source.height,
                    Matrix().apply { postRotate(rotation) }, true
                )
                source.recycle()
                ByteArrayOutputStream().also { out ->
                    rotated.compress(Bitmap.CompressFormat.JPEG, quality, out)
                    rotated.recycle()
                }.toByteArray()
            }.getOrDefault(bytes)
        }

    private fun getOrCreateDir(parent: DocumentFile, name: String): DocumentFile =
        parent.findFile(name) ?: parent.createDirectory(name)
            ?: error("Cannot create directory: $name")

    /** Quote a string for a YAML double-quoted scalar. */
    /**
     * The YAML frontmatter of an earlier capture's note as key → unquoted value (the flat,
     * one-line-per-key form [buildFrontmatter] writes). Best-effort: a missing or hand-edited
     * note yields an empty map.
     */
    private fun readFrontmatter(folder: DocumentFile, baseName: String): Map<String, String> = runCatching {
        val note = folder.findFile("$baseName.md") ?: return emptyMap()
        val text = getApplication<Application>().contentResolver.openInputStream(note.uri)
            ?.use { it.readBytes().toString(Charsets.UTF_8) } ?: return emptyMap()
        if (!text.startsWith("---")) return emptyMap()
        text.lineSequence().drop(1).takeWhile { it.trim() != "---" }
            .mapNotNull { line ->
                val i = line.indexOf(':').takeIf { it > 0 } ?: return@mapNotNull null
                val raw = line.substring(i + 1).trim()
                val value = if (raw.length >= 2 && raw.startsWith("\"") && raw.endsWith("\"")) {
                    Regex("""\\(.)""").replace(raw.substring(1, raw.length - 1)) { it.groupValues[1] }
                } else raw
                line.substring(0, i).trim() to value
            }
            .toMap()
    }.getOrDefault(emptyMap())

    private fun storedLocation(frontmatter: Map<String, String>): LocationData? {
        val lat = frontmatter["latitude"]?.toDoubleOrNull() ?: return null
        val lon = frontmatter["longitude"]?.toDoubleOrNull() ?: return null
        return LocationData(lat, lon)
    }

    /** "2026-12-01" from "2026-12-01-whiteboard-notes". */
    private val DATE_PREFIX = Regex("^\\d{4}-\\d{2}-\\d{2}")

    /** Renames the note and its resources folder out of the way so the new note can reuse the name. */
    private fun moveAside(folder: DocumentFile, baseName: String): MovedNote {
        val md  = folder.findFile("$baseName.md")
        val res = folder.findFile("_resources")?.findFile(baseName)
        val moved = MovedNote(baseName, md, res)
        val tmp = "$baseName.replacing"
        if (md != null && !md.renameTo("$tmp.md")) error("Could not move the original note aside")
        if (res != null && !res.renameTo(tmp)) {
            restoreMoved(moved)
            error("Could not move the original images aside")
        }
        return moved
    }

    private fun restoreMoved(moved: MovedNote) {
        moved.md?.takeIf { it.name != "${moved.baseName}.md" }?.renameTo("${moved.baseName}.md")
        moved.resources?.takeIf { it.name != moved.baseName }?.renameTo(moved.baseName)
    }

    private fun deleteMoved(moved: MovedNote) {
        moved.md?.delete()
        moved.resources?.delete()   // SAF deletes a directory document recursively
    }

    private fun yamlQuote(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ") + "\""

    private fun buildFrontmatter(location: LocationData?, model: String, userContext: String) = buildString {
        append("---\n")
        if (location != null) {
            append("latitude: ${location.latitude}\n")
            append("longitude: ${location.longitude}\n")
            location.name?.let    { append("place: ${yamlQuote(it)}\n") }
            location.address?.let { append("address: ${yamlQuote(it)}\n") }
            append("map: ${yamlQuote("https://www.google.com/maps?q=${location.latitude},${location.longitude}")}\n")
        }
        if (model.isNotBlank()) append("model: ${yamlQuote(model)}\n")
        if (userContext.isNotBlank()) append("context: ${yamlQuote(userContext)}\n")
        append("---\n\n")
    }

    /**
     * SAF silently renames a colliding file to "name (1).md", which would leave the note
     * pointing at another capture's _resources folder. Pick a base name that is unused for
     * both the note and its resources folder instead.
     */
    private fun uniqueBaseName(folder: DocumentFile, resources: DocumentFile, candidate: String): String {
        fun taken(name: String) =
            folder.findFile("$name.md") != null || resources.findFile(name) != null
        if (!taken(candidate)) return candidate
        var n = 2
        while (taken("$candidate-$n")) n++
        return "$candidate-$n"
    }

    private suspend fun saveFiles(
        bytes: ByteArray,
        filename: String,
        markdown: String,
        settings: AppSettings,
        locationData: LocationData?,
        ocrImages: List<Pair<String, ByteArray>> = emptyList(),
        model: String = "",
        opts: SaveOptions = SaveOptions()
    ): String = withContext(Dispatchers.IO) {
        val context: Context = getApplication()
        val folder = DocumentFile.fromTreeUri(context, Uri.parse(settings.outputFolderUri))
            ?: error("Cannot access output folder")

        val dateStr   = opts.datePrefix ?: LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd"))
        val resources = getOrCreateDir(folder, "_resources")
        val baseName  = uniqueBaseName(folder, resources, "$dateStr-$filename")

        val noteFolder = getOrCreateDir(resources, baseName)

        val imageFile = noteFolder.createFile("image/jpeg", "image.jpg")
            ?: error("Cannot create image file")
        context.contentResolver.openOutputStream(imageFile.uri)?.use { it.write(bytes) }

        var processedMarkdown = markdown
        ocrImages.forEachIndexed { index, (id, imageBytes) ->
            val imageName = "extracted-${index + 1}.jpg"
            noteFolder.createFile("image/jpeg", imageName)?.let { file ->
                context.contentResolver.openOutputStream(file.uri)?.use { it.write(imageBytes) }
            }
            processedMarkdown = processedMarkdown.replace(
                Regex("!\\[[^\\]]*]\\(${Regex.escape(id)}\\)"),
                "![[_resources/$baseName/$imageName]]"
            )
        }

        val fullLocation = if (locationData != null) {
            try { reverseGeocode(locationData) } catch (_: Exception) { locationData }
        } else null

        val mdContent = "${buildFrontmatter(fullLocation, model, opts.userContext)}$processedMarkdown\n\n![$baseName](_resources/$baseName/image.jpg)\n"
        val mdFile = folder.createFile("text/markdown", "$baseName.md")
            ?: error("Cannot create markdown file")
        context.contentResolver.openOutputStream(mdFile.uri)?.use { it.write(mdContent.toByteArray()) }

        baseName
    }

    private suspend fun saveMultipleFiles(
        imagesList: List<ByteArray>,
        filename: String,
        markdown: String,
        settings: AppSettings,
        locationData: LocationData?,
        ocrImages: List<Pair<String, ByteArray>> = emptyList(),
        model: String = "",
        opts: SaveOptions = SaveOptions()
    ): String = withContext(Dispatchers.IO) {
        val context: Context = getApplication()
        val folder = DocumentFile.fromTreeUri(context, Uri.parse(settings.outputFolderUri))
            ?: error("Cannot access output folder")

        val dateStr   = opts.datePrefix ?: LocalDate.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd"))
        val resources = getOrCreateDir(folder, "_resources")
        val baseName  = uniqueBaseName(folder, resources, "$dateStr-$filename")

        val noteFolder = getOrCreateDir(resources, baseName)

        val imageRefs = StringBuilder()
        imagesList.forEachIndexed { index, imgBytes ->
            val imageName = "image-${index + 1}.jpg"
            noteFolder.createFile("image/jpeg", imageName)?.let { file ->
                context.contentResolver.openOutputStream(file.uri)?.use { it.write(imgBytes) }
            }
            imageRefs.append("![$baseName-${index + 1}](_resources/$baseName/$imageName)\n")
        }

        var processedMarkdown = markdown
        ocrImages.forEachIndexed { index, (id, imageBytes) ->
            val imageName = "extracted-${index + 1}.jpg"
            noteFolder.createFile("image/jpeg", imageName)?.let { file ->
                context.contentResolver.openOutputStream(file.uri)?.use { it.write(imageBytes) }
            }
            processedMarkdown = processedMarkdown.replace(
                Regex("!\\[[^\\]]*]\\(${Regex.escape(id)}\\)"),
                "![[_resources/$baseName/$imageName]]"
            )
        }

        val fullLocation = if (locationData != null) {
            try { reverseGeocode(locationData) } catch (_: Exception) { locationData }
        } else null

        val mdContent = "${buildFrontmatter(fullLocation, model, opts.userContext)}$processedMarkdown\n\n$imageRefs"
        val mdFile = folder.createFile("text/markdown", "$baseName.md")
            ?: error("Cannot create markdown file")
        context.contentResolver.openOutputStream(mdFile.uri)?.use { it.write(mdContent.toByteArray()) }

        baseName
    }

    // ── Location ──────────────────────────────────────────────────────────────

    @SuppressLint("MissingPermission")
    private fun getLastKnownLocation(): LocationData? {
        val context: Context = getApplication()
        fun granted(p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
        val fine   = granted(android.Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = granted(android.Manifest.permission.ACCESS_COARSE_LOCATION)
        if (!fine && !coarse) return null
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        // GPS requires FINE (user may grant only "approximate" on Android 12+); a provider that
        // does not exist on the device can throw. Location is best-effort — never fail a capture.
        val providers = buildList {
            if (fine) add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.PASSIVE_PROVIDER)
        }
        val loc = providers.firstNotNullOfOrNull { p ->
            runCatching { lm.getLastKnownLocation(p) }.getOrNull()
        } ?: return null
        return LocationData(loc.latitude, loc.longitude)
    }

    private suspend fun reverseGeocode(location: LocationData): LocationData = withContext(Dispatchers.IO) {
        val url = "https://nominatim.openstreetmap.org/reverse" +
            "?format=json&lat=${location.latitude}&lon=${location.longitude}&zoom=18&addressdetails=1"
        val request = Request.Builder()
            .url(url)
            .addHeader("User-Agent", "MarkdownCapture/1.0")
            .build()

        val body = httpClient.newCall(request).execute().use { it.body?.string() }
            ?: return@withContext location
        val json = JSONObject(body)

        val name = json.optString("name").takeIf { it.isNotBlank() }
        val addr = json.optJSONObject("address")
        val address = addr?.let {
            listOfNotNull(
                it.optString("road").takeIf    { s -> s.isNotBlank() },
                (it.optString("city").takeIf   { s -> s.isNotBlank() }
                    ?: it.optString("town").takeIf    { s -> s.isNotBlank() }
                    ?: it.optString("village").takeIf { s -> s.isNotBlank() }),
                it.optString("country").takeIf { s -> s.isNotBlank() }
            ).joinToString(", ").takeIf { s -> s.isNotBlank() }
        }

        location.copy(name = name, address = address)
    }

    // ── Navigation helpers ────────────────────────────────────────────────────

    fun retry()  { lastImageBytes?.let { onImageCaptured(it) } }
    fun retake() { screen = Screen.Camera; startInactivityTimer() }

    fun saveSettings(new: AppSettings) {
        viewModelScope.launch { settingsRepo.save(new) }
    }
}
