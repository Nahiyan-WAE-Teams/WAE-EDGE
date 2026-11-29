package com.wae.edge

import android.os.Bundle
import android.os.StatFs
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import java.io.File

private val Mint = Color(0xFF8CF5CE)
private val DarkBg = Color(0xFF0D1110)
private val DarkSurface = Color(0xFF171D1B)
private val DarkRaised = Color(0xFF202825)
private val LightBg = Color(0xFFF4F7F5)
private val LightSurface = Color(0xFFFFFFFF)
private val Ink = Color(0xFF14201B)
private val MutedDark = Color(0xFF9AA9A2)
private val MutedLight = Color(0xFF66756E)

private fun formatBytes(bytes: Double): String {
    val units = listOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.coerceAtLeast(0.0)
    var unit = 0
    while (value >= 1024.0 && unit < units.lastIndex) {
        value /= 1024.0
        unit++
    }
    return if (unit == 0) "${value.toLong()} ${units[unit]}" else "%.1f %s".format(value, units[unit])
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val deviceProfile = DeviceProfile.detect(this)
        setContent { WaeEdgeApp(deviceProfile) }
    }
}

private enum class AppTab(val label: String) {
    Chat("Chat"), Models("Models"), Runtime("Runtime"), Settings("Settings")
}

internal data class ModelEntry(
    val name: String,
    val format: String,
    val uri: String? = null,
    val sizeBytes: Long? = null,
    val accessible: Boolean = true
)

@Composable
private fun WaeEdgeApp(deviceProfile: DeviceProfile) {
    val context = LocalContext.current
    val preferences = remember(context) { context.getSharedPreferences("wae_edge_preferences", android.content.Context.MODE_PRIVATE) }
    val modelStore = remember(context) { ModelLibraryStore(context) }
    val recoveryStore = remember(context) { DownloadRecoveryStore(context) }
    val recoveredDownloads = remember(context) { recoveryStore.load() }
    val secretStore = remember(context) { LocalSecretStore(context) }
    val hubRepository = remember(secretStore) { HuggingFaceRepository(tokenProvider = { secretStore.read("hf_token") }) }
    var importedModels by remember { mutableStateOf(modelStore.load()) }
    var hubQuery by remember { mutableStateOf("") }
    var hubModels by remember { mutableStateOf(emptyList<HubModel>()) }
    var hubFiles by remember { mutableStateOf(emptyList<HubFile>()) }
    var downloadQueue by remember { mutableStateOf(recoveredDownloads) }
    var activeHubModel by remember { mutableStateOf(recoveredDownloads.firstOrNull()?.repoId) }
    var hubLoading by remember { mutableStateOf(false) }
    var hubError by remember { mutableStateOf<String?>(null) }
    var downloadProgress by remember { mutableStateOf<ResumableModelDownloader.Progress?>(null) }
    var downloadMessage by remember {
        mutableStateOf(recoveredDownloads.takeIf { it.isNotEmpty() }?.let { "${it.size} download(s) restored. Resume the queue when ready." })
    }
    var downloadJob by remember { mutableStateOf<Job?>(null) }
    var hfToken by remember { mutableStateOf(secretStore.read("hf_token").orEmpty()) }
    var dark by remember { mutableStateOf(preferences.getBoolean("dark_theme", true)) }
    var tab by remember { mutableStateOf(AppTab.Chat) }
    var prompt by remember { mutableStateOf("") }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val savedModel = preferences.getString("selected_model", null)
    var selectedModel by remember {
        mutableStateOf(savedModel?.takeIf { saved -> importedModels.any { it.uri == saved && it.accessible } })
    }
    val initialGenerationKey = selectedModel?.let { "model_${it.hashCode()}_" } ?: "model_default_"
    var temperature by remember { mutableFloatStateOf(preferences.getFloat(initialGenerationKey + "temperature", 0.7f)) }
    var topP by remember { mutableFloatStateOf(preferences.getFloat(initialGenerationKey + "top_p", 0.9f)) }
    var topK by remember { mutableIntStateOf(preferences.getInt(initialGenerationKey + "top_k", 40)) }
    var repeatPenalty by remember { mutableFloatStateOf(preferences.getFloat(initialGenerationKey + "repeat_penalty", 1.1f)) }
    var maxTokens by remember { mutableIntStateOf(preferences.getInt(initialGenerationKey + "max_tokens", 512)) }
    var contextLength by remember { mutableIntStateOf(preferences.getInt(initialGenerationKey + "context_length", 2048)) }
    val generationKey = selectedModel?.let { "model_${it.hashCode()}_" } ?: "model_default_"

    LaunchedEffect(tab) {
        if (tab == AppTab.Models) {
            val snapshot = importedModels
            val refreshed = withContext(Dispatchers.IO) {
                snapshot.map { model -> model.copy(accessible = modelStore.isAccessible(model.uri)) }
            }
            importedModels = refreshed
            if (selectedModel != null && refreshed.none { it.uri == selectedModel && it.accessible }) {
                selectedModel = null
                preferences.edit().remove("selected_model").apply()
            }
        }
    }

    fun startDownloadQueue() {
        if (downloadJob?.isActive == true || downloadQueue.isEmpty()) return
        downloadJob = scope.launch {
            while (downloadQueue.isNotEmpty()) {
                val request = downloadQueue.first()
                activeHubModel = request.repoId
                downloadMessage = "Downloading ${request.path.substringAfterLast('/')}"
                downloadProgress = null
                try {
                    val repoFolder = File(
                        File(context.filesDir, "models"),
                        "hf_${kotlin.math.abs(request.repoId.hashCode().toLong())}"
                    )
                    val parentPath = request.path.substringBeforeLast('/', "")
                    val stagingFolder = if (parentPath.isBlank()) repoFolder else {
                        File(repoFolder, "dir_${kotlin.math.abs(parentPath.hashCode().toLong())}")
                    }
                    val expectedSize = request.sizeBytes
                    if (expectedSize != null) {
                        val availableBytes = StatFs(context.filesDir.absolutePath).availableBytes
                        val reserveBytes = 128L * 1024L * 1024L
                        val existingPartialBytes = File(stagingFolder, "${request.fileName}.part")
                            .takeIf { it.isFile }?.length()?.coerceAtMost(expectedSize) ?: 0L
                        val remainingBytes = expectedSize - existingPartialBytes
                        val requiredBytes = remainingBytes.toDouble() + reserveBytes
                        if (availableBytes.toDouble() < requiredBytes) {
                            throw IllegalStateException(
                                "Not enough app storage. Free at least ${formatBytes(requiredBytes - availableBytes)} more before downloading."
                            )
                        }
                    }
                    val downloader = ResumableModelDownloader(stagingFolder)
                    val downloaded = downloader.download(
                        url = hubRepository.downloadUrl(request.repoId, request.path),
                        fileName = request.fileName,
                        expectedSha256 = request.sha256,
                        expectedSizeBytes = request.sizeBytes,
                        headers = secretStore.read("hf_token")?.let { token ->
                            mapOf("Authorization" to "Bearer $token")
                        } ?: emptyMap()
                    ) { progress -> downloadProgress = progress }
                    val entry = ModelEntry(
                        name = request.path.substringAfterLast('/'),
                        format = "GGUF · Hugging Face · ${request.repoId}",
                        uri = downloaded.absolutePath,
                        sizeBytes = downloaded.length(),
                        accessible = true
                    )
                    importedModels = importedModels.filterNot { it.uri == entry.uri } + entry
                    modelStore.save(importedModels)
                    downloadQueue = downloadQueue.drop(1)
                    recoveryStore.save(downloadQueue)
                    downloadMessage = "Downloaded ${entry.name} · ${downloadQueue.size} remaining"
                } catch (cancelled: CancellationException) {
                    downloadMessage = "Queue paused. Partial data is retained for resume."
                    throw cancelled
                } catch (error: Exception) {
                    downloadMessage = "Download failed: ${error.message ?: "network error"}. Retry the queue to resume."
                    break
                }
            }
            if (downloadQueue.isEmpty()) {
                recoveryStore.save(emptyList())
                downloadMessage = "Download queue complete."
            }
            downloadJob = null
        }
    }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let {
            val displayName = try {
                context.contentResolver.query(it, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                } ?: it.lastPathSegment?.substringAfterLast('/') ?: "Imported GGUF model"
            } catch (_: Exception) {
                it.lastPathSegment?.substringAfterLast('/') ?: "Imported GGUF model"
            }
            if (!displayName.lowercase().endsWith(".gguf")) {
                scope.launch {
                    snackbarHostState.showSnackbar("Choose a GGUF model file (.gguf).")
                }
                return@let
            }
            if (importedModels.any { model -> model.uri == it.toString() }) {
                scope.launch {
                    snackbarHostState.showSnackbar("This model is already in your library.")
                }
                return@let
            }
            try {
                context.contentResolver.takePersistableUriPermission(
                    it,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) { }
            val sizeBytes = try {
                context.contentResolver.query(it, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
                }
            } catch (_: Exception) { null }
            val entry = ModelEntry(
                name = displayName,
                format = "GGUF · imported file",
                uri = it.toString(),
                sizeBytes = sizeBytes,
                accessible = context.contentResolver.persistedUriPermissions.any { grant -> grant.uri == it && grant.isReadPermission }
            )
            importedModels = importedModels + entry
            modelStore.save(importedModels)
        }
    }

    val colors = if (dark) {
        darkColorScheme(
            primary = Mint,
            onPrimary = Color(0xFF06251A),
            background = DarkBg,
            onBackground = Color(0xFFEAF2EE),
            surface = DarkSurface,
            onSurface = Color(0xFFEAF2EE),
            surfaceVariant = DarkRaised,
            onSurfaceVariant = MutedDark,
            secondary = Mint
        )
    } else {
        lightColorScheme(
            primary = Color(0xFF087D59),
            onPrimary = Color.White,
            background = LightBg,
            onBackground = Ink,
            surface = LightSurface,
            onSurface = Ink,
            surfaceVariant = Color(0xFFE8EFEB),
            onSurfaceVariant = MutedLight,
            secondary = Color(0xFF087D59)
        )
    }

    MaterialTheme(
        colorScheme = colors,
        shapes = Shapes(
            extraSmall = RoundedCornerShape(8.dp),
            small = RoundedCornerShape(12.dp),
            medium = RoundedCornerShape(16.dp),
            large = RoundedCornerShape(22.dp),
            extraLarge = RoundedCornerShape(28.dp)
        )
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val useNavigationRail = maxWidth >= 600.dp
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                snackbarHost = { SnackbarHost(snackbarHostState) },
                bottomBar = {
                    if (!useNavigationRail) {
                        NavigationBar(
                            containerColor = MaterialTheme.colorScheme.surface,
                            tonalElevation = 2.dp,
                            windowInsets = NavigationBarDefaults.windowInsets
                        ) {
                            AppTab.values().forEach { item ->
                                NavigationBarItem(
                                    selected = tab == item,
                                    onClick = { tab = item },
                                    icon = {
                                        Icon(
                                            imageVector = when (item) {
                                                AppTab.Chat -> Icons.Rounded.Forum
                                                AppTab.Models -> Icons.Rounded.Memory
                                                AppTab.Runtime -> Icons.Rounded.Tune
                                                AppTab.Settings -> Icons.Rounded.Settings
                                            },
                                            contentDescription = item.label
                                        )
                                    },
                                    label = { Text(item.label, fontSize = 11.sp, fontWeight = if (tab == item) FontWeight.SemiBold else FontWeight.Medium) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = MaterialTheme.colorScheme.primary,
                                        selectedTextColor = MaterialTheme.colorScheme.primary,
                                        indicatorColor = MaterialTheme.colorScheme.surfaceVariant
                                    )
                                )
                            }
                        }
                    }
                }
            ) { insets ->
                Row(Modifier.fillMaxSize().padding(insets).imePadding()) {
                    if (useNavigationRail) {
                        NavigationRail(
                            containerColor = MaterialTheme.colorScheme.surface,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            windowInsets = NavigationRailDefaults.windowInsets
                        ) {
                            AppTab.values().forEach { item ->
                                NavigationRailItem(
                                    selected = tab == item,
                                    onClick = { tab = item },
                                    icon = {
                                        Icon(
                                            imageVector = when (item) {
                                                AppTab.Chat -> Icons.Rounded.Forum
                                                AppTab.Models -> Icons.Rounded.Memory
                                                AppTab.Runtime -> Icons.Rounded.Tune
                                                AppTab.Settings -> Icons.Rounded.Settings
                                            },
                                            contentDescription = item.label
                                        )
                                    },
                                    label = { Text(item.label, fontSize = 10.sp) },
                                    alwaysShowLabel = true
                                )
                            }
                        }
                    }
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        TopBar(dark = dark, onThemeToggle = {
                            dark = !dark
                            preferences.edit().putBoolean("dark_theme", dark).apply()
                        })
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                            Box(Modifier.fillMaxHeight().widthIn(max = 960.dp).fillMaxWidth()) {
                                AnimatedContent(
                                    modifier = Modifier.fillMaxSize(),
                                    targetState = tab,
                                    label = "screen-transition"
                                ) { current ->
                    when (current) {
                        AppTab.Chat -> ChatScreen(
                            prompt = prompt,
                            onPromptChange = { prompt = it },
                            onOpenModels = { tab = AppTab.Models },
                            onSendPrompt = { scope.launch { snackbarHostState.showSnackbar("Inference engine is not connected yet. Your draft is preserved.") } }
                        )
                        AppTab.Models -> ModelsScreen(
                            models = importedModels,
                            deviceProfile = deviceProfile,
                            onImport = { picker.launch(arrayOf("*/*")) },
                            selectedModel = selectedModel,
                            hubQuery = hubQuery,
                            hubModels = hubModels,
                            hubFiles = hubFiles,
                            activeHubModel = activeHubModel,
                            hubLoading = hubLoading,
                            hubError = hubError,
                            downloadProgress = downloadProgress,
                            downloadMessage = downloadMessage,
                            onHubQueryChange = { hubQuery = it },
                            onSearchHub = { query ->
                                hubQuery = query
                                hubLoading = true
                                hubError = null
                                scope.launch {
                                    try {
                                        hubModels = withContext(Dispatchers.IO) { hubRepository.searchModels(query) }
                                        activeHubModel = null
                                        hubFiles = emptyList()
                                    } catch (error: Exception) {
                                        hubError = error.message ?: "Could not reach Hugging Face."
                                    } finally {
                                        hubLoading = false
                                    }
                                }
                            },
                            onBackHubResults = {
                                activeHubModel = null
                                hubFiles = emptyList()
                                hubError = null
                            },
                            onOpenHubModel = { modelId ->
                                activeHubModel = modelId
                                hubFiles = emptyList()
                                hubLoading = true
                                hubError = null
                                scope.launch {
                                    try {
                                        hubFiles = withContext(Dispatchers.IO) { hubRepository.listGgufFiles(modelId) }
                                        if (hubFiles.isEmpty()) hubError = "No GGUF files were found in this repository."
                                    } catch (error: Exception) {
                                        hubError = error.message ?: "Could not load repository files."
                                    } finally {
                                        hubLoading = false
                                    }
                                }
                            },
                            onDownloadHubFile = { file ->
                                val modelId = activeHubModel
                                if (modelId != null) {
                                    val safeName = file.displayName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(175)
                                    val destinationName = if (safeName.endsWith(".gguf", true)) safeName else "$safeName.gguf"
                                    val request = PendingModelDownload(
                                        repoId = modelId,
                                        path = file.path,
                                        fileName = destinationName,
                                        sha256 = file.lfsSha256,
                                        sizeBytes = file.sizeBytes
                                    )
                                    if (downloadQueue.none { it.repoId == request.repoId && it.path == request.path }) {
                                        downloadQueue = downloadQueue + request
                                        recoveryStore.save(downloadQueue)
                                        downloadMessage = "${downloadQueue.size} file(s) in download queue."
                                    }
                                    startDownloadQueue()
                                }
                            },
                            queuedDownloadCount = downloadQueue.size,
                            onCancelDownload = { downloadJob?.cancel() },
                            onResumeDownloadQueue = { startDownloadQueue() },
                            onRemoveModel = { model ->
                                val source = model.uri
                                if (source != null) {
                                    if (source.startsWith("content://")) {
                                        runCatching {
                                            context.contentResolver.releasePersistableUriPermission(
                                                Uri.parse(source),
                                                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                                            )
                                        }
                                    } else {
                                        runCatching { File(source).delete() }
                                    }
                                    if (selectedModel == source) {
                                        selectedModel = null
                                        preferences.edit().remove("selected_model").apply()
                                    }
                                    importedModels = importedModels.filterNot { it.uri == source }
                                    modelStore.save(importedModels)
                                    scope.launch { snackbarHostState.showSnackbar("Removed ${model.name} from the local library.") }
                                }
                            },
                            onSelectModel = { uri ->
                                selectedModel = uri
                                preferences.edit().putString("selected_model", uri).apply()
                                val key = "model_${uri.hashCode()}_"
                                temperature = preferences.getFloat(key + "temperature", 0.7f)
                                topP = preferences.getFloat(key + "top_p", 0.9f)
                                topK = preferences.getInt(key + "top_k", 40)
                                repeatPenalty = preferences.getFloat(key + "repeat_penalty", 1.1f)
                                maxTokens = preferences.getInt(key + "max_tokens", 512)
                                contextLength = preferences.getInt(key + "context_length", 2048)
                            },
                            onNotify = { message -> scope.launch { snackbarHostState.showSnackbar(message) } }
                        )
                        AppTab.Runtime -> RuntimeScreen(deviceProfile)
                        AppTab.Settings -> SettingsScreen(
                            hfToken = hfToken,
                            onHfTokenChange = { hfToken = it },
                            onSaveHfToken = {
                                secretStore.write("hf_token", hfToken.trim().takeIf { it.isNotEmpty() })
                                hfToken = secretStore.read("hf_token").orEmpty()
                                scope.launch { snackbarHostState.showSnackbar(if (hfToken.isBlank()) "Hugging Face token removed." else "Hugging Face token saved securely.") }
                            },
                            dark = dark,
                            onThemeChange = { dark = it; preferences.edit().putBoolean("dark_theme", it).apply() },
                            selectedModelName = importedModels.firstOrNull { it.uri == selectedModel }?.name ?: "No model selected",
                            temperature = temperature, onTemperatureChange = { temperature = it; preferences.edit().putFloat(generationKey + "temperature", it).apply() },
                            topP = topP, onTopPChange = { topP = it; preferences.edit().putFloat(generationKey + "top_p", it).apply() },
                            topK = topK, onTopKChange = { topK = it; preferences.edit().putInt(generationKey + "top_k", it).apply() },
                            repeatPenalty = repeatPenalty, onRepeatPenaltyChange = { repeatPenalty = it; preferences.edit().putFloat(generationKey + "repeat_penalty", it).apply() },
                            maxTokens = maxTokens, onMaxTokensChange = { maxTokens = it; preferences.edit().putInt(generationKey + "max_tokens", it).apply() },
                            contextLength = contextLength, onContextLengthChange = { contextLength = it; preferences.edit().putInt(generationKey + "context_length", it).apply() },
                            onResetGeneration = {
                                temperature = 0.7f; topP = 0.9f; topK = 40; repeatPenalty = 1.1f; maxTokens = 512; contextLength = 2048
                                preferences.edit().putFloat(generationKey + "temperature", 0.7f).putFloat(generationKey + "top_p", 0.9f).putInt(generationKey + "top_k", 40).putFloat(generationKey + "repeat_penalty", 1.1f).putInt(generationKey + "max_tokens", 512).putInt(generationKey + "context_length", 2048).apply()
                            }
                                )
                            }
                        }
                    }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TopBar(dark: Boolean, onThemeToggle: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier.size(42.dp).clip(RoundedCornerShape(14.dp)).background(Mint),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Rounded.Bolt, contentDescription = null, tint = Color(0xFF06251A), modifier = Modifier.size(24.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("WAE edge", fontWeight = FontWeight.Bold, fontSize = 19.sp, letterSpacing = (-0.5).sp)
                Text(
                    "PRIVATE AI WORKSTATION",
                    fontSize = 11.sp,
                    letterSpacing = 1.35.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.22f), RoundedCornerShape(50))
            ) {
                Row(
                    Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(Color(0xFFE5A64B)))
                    Spacer(Modifier.width(7.dp))
                    Text("ENGINE OFFLINE", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            IconButton(onClick = onThemeToggle) {
                Icon(
                    if (dark) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                    contentDescription = "Toggle theme",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ScreenHeading(kicker: String, title: String, subtitle: String? = null) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(3.dp).height(13.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
            Spacer(Modifier.width(8.dp))
            Text(
                kicker.uppercase(),
                color = MaterialTheme.colorScheme.primary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.35.sp
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(title, fontSize = 28.sp, lineHeight = 33.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.85).sp)
        if (subtitle != null) {
            Spacer(Modifier.height(5.dp))
            Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp, lineHeight = 19.sp)
        }
    }
}

@Composable
private fun ChatScreen(
    prompt: String,
    onPromptChange: (String) -> Unit,
    onOpenModels: () -> Unit,
    onSendPrompt: () -> Unit
) {
    Column(Modifier.fillMaxSize()) {
        ScreenHeading(
            "WORKSPACE / SESSION 01",
            "Your local AI space.",
            "A private workspace for on-device models. Runtime integration is in progress."
        )
        Column(
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 20.dp)
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.22f), RoundedCornerShape(18.dp)),
                tonalElevation = 2.dp
            ) {
                Column(Modifier.padding(18.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Rounded.Hub,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(17.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("INFERENCE STATUS", fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                        Spacer(Modifier.weight(1f))
                        Text("NOT CONNECTED", color = Color(0xFFFFB85C), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.height(12.dp))
                    Text("Your workspace is ready.", fontSize = 17.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.25).sp)
                    Spacer(Modifier.height(5.dp))
                    Text(
                        "Import a GGUF model to prepare your library. Local generation will become available when the native runtime is connected.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.sp,
                        lineHeight = 18.sp
                    )
                    Spacer(Modifier.height(14.dp))
                    Button(
                        onClick = onOpenModels,
                        shape = RoundedCornerShape(11.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 9.dp)
                    ) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(7.dp))
                        Text("Open model library", fontSize = 12.sp)
                    }
                }
            }
            Spacer(Modifier.height(20.dp))
            Text(
                "WORKSTATION",
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                letterSpacing = 1.4.sp
            )
            Spacer(Modifier.height(8.dp))
            QuickAction(Icons.Rounded.Memory, "Local model runtime", "GGUF inference · llama.cpp integration planned")
            QuickAction(Icons.Rounded.Speed, "Hardware diagnostics", "Vulkan capability and device checks")
            QuickAction(Icons.Rounded.Lock, "Local-first privacy", "No cloud inference configured")
            Spacer(Modifier.weight(1f))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "TARGET DEVICE",
                    fontSize = 11.sp,
                    letterSpacing = 1.1.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.weight(1f))
                Text(
                    "DEVICE PROFILE DETECTED",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
        Surface(
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            modifier = Modifier.border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.16f), RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp))
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                BasicTextField(
                    value = prompt,
                    onValueChange = onPromptChange,
                    modifier = Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 12.dp),
                    textStyle = LocalTextStyle.current.copy(
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = 14.sp
                    ),
                    decorationBox = { inner ->
                        Box {
                            if (prompt.isEmpty()) {
                                Text(
                                    "Message your local model…",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    fontSize = 14.sp
                                )
                            }
                            inner()
                        }
                    }
                )
                IconButton(
                    onClick = onSendPrompt,
                    enabled = prompt.isNotBlank(),
                    modifier = Modifier.clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f))
                ) {
                    Icon(
                        Icons.Rounded.ArrowUpward,
                        contentDescription = "Send unavailable until runtime is connected",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}

@Composable
private fun QuickAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    detail: String
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(15.dp),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.18f), RoundedCornerShape(15.dp))
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 13.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(42.dp).clip(RoundedCornerShape(13.dp))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.11f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
            }
            Spacer(Modifier.width(13.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                Spacer(Modifier.height(2.dp))
                Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp, lineHeight = 15.sp)
            }
        }
    }
}

@Composable
private fun ModelsScreen(
    models: List<ModelEntry>,
    deviceProfile: DeviceProfile,
    onImport: () -> Unit,
    selectedModel: String?,
    hubQuery: String,
    hubModels: List<HubModel>,
    hubFiles: List<HubFile>,
    activeHubModel: String?,
    hubLoading: Boolean,
    hubError: String?,
    downloadProgress: ResumableModelDownloader.Progress?,
    downloadMessage: String?,
    queuedDownloadCount: Int,
    onResumeDownloadQueue: () -> Unit,
    onHubQueryChange: (String) -> Unit,
    onSearchHub: (String) -> Unit,
    onBackHubResults: () -> Unit,
    onOpenHubModel: (String) -> Unit,
    onDownloadHubFile: (HubFile) -> Unit,
    onCancelDownload: () -> Unit,
    onRemoveModel: (ModelEntry) -> Unit,
    onSelectModel: (String) -> Unit,
    onNotify: (String) -> Unit
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    var pendingRemoval by remember { mutableStateOf<ModelEntry?>(null) }
    LaunchedEffect(selectedTab, activeHubModel, hubFiles.size, hubError, hubLoading) {
        if (selectedTab == 1 && !hubLoading) {
            if (activeHubModel != null && hubFiles.isEmpty() && hubError == null) {
                onOpenHubModel(activeHubModel)
            } else if (activeHubModel == null && hubModels.isEmpty()) {
                onSearchHub("")
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        pendingRemoval?.let { model ->
            AlertDialog(
                onDismissRequest = { pendingRemoval = null },
                title = { Text("Remove model?") },
                text = { Text("Remove ${model.name} from this library? Downloaded app-managed files will be deleted. Imported files remain in their original location.") },
                confirmButton = {
                    TextButton(onClick = {
                        onRemoveModel(model)
                        pendingRemoval = null
                    }) { Text("Remove") }
                },
                dismissButton = {
                    TextButton(onClick = { pendingRemoval = null }) { Text("Cancel") }
                }
            )
        }
        ScreenHeading("MODEL DISCOVERY", "Model library", "Browse public Hugging Face repositories or manage local GGUF files.")
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.padding(horizontal = 20.dp).fillMaxWidth()
                .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.2f), RoundedCornerShape(16.dp))
        ) {
            Column(Modifier.padding(13.dp)) {
                Text("DEVICE PROFILE READY", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                Spacer(Modifier.height(4.dp))
                Text("${deviceProfile.manufacturer} ${deviceProfile.model}", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Text("${deviceProfile.totalRamGb.toInt()} GB RAM · ${deviceProfile.cpuCores} CPU cores · Android ${deviceProfile.androidVersion}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        TabRow(selectedTabIndex = selectedTab, modifier = Modifier.padding(horizontal = 20.dp)) {
            Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("Local · ${models.size}") })
            Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }, text = { Text("Hugging Face") })
        }
        if (selectedTab == 0) {
            Row(
                Modifier.padding(horizontal = 20.dp, vertical = 8.dp).fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("IMPORTED MODELS", fontSize = 11.sp, letterSpacing = 1.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                Button(onClick = onImport, shape = RoundedCornerShape(11.dp), contentPadding = PaddingValues(horizontal = 13.dp, vertical = 9.dp)) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text("Import GGUF", fontSize = 12.sp)
                }
            }
            if (models.isEmpty()) {
                Column(
                    Modifier.fillMaxWidth().weight(1f).padding(28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(Icons.Rounded.FolderOpen, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(38.dp))
                    Spacer(Modifier.height(12.dp))
                    Text("Your library is empty", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Spacer(Modifier.height(5.dp))
                    Text("Import a .gguf file or find one in the Hugging Face tab.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, lineHeight = 18.sp)
                    TextButton(onClick = { selectedTab = 1 }) { Text("Discover models") }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(models, key = { it.uri ?: it.name }) { model ->
                        Surface(
                            color = MaterialTheme.colorScheme.surface,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.18f), RoundedCornerShape(16.dp))
                        ) {
                            Column(Modifier.fillMaxWidth().padding(15.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(42.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
                                        Icon(Icons.Rounded.Memory, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                    }
                                    Spacer(Modifier.width(12.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(model.name, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(if (model.accessible) model.format else "Source permission unavailable", fontSize = 11.sp, color = if (model.accessible) MaterialTheme.colorScheme.onSurfaceVariant else Color(0xFFD65B5B), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                    Column(horizontalAlignment = Alignment.End) {
                                        RecommendationChip(ModelCompatibility.assess(model.sizeBytes, deviceProfile).level)
                                        Text(model.sizeBytes?.asGb() ?: "Size unknown", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                                Text(
                                    ModelCompatibility.assess(model.sizeBytes, deviceProfile).reason,
                                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                                    TextButton(onClick = { pendingRemoval = model }) { Text("Remove") }
                                    TextButton(enabled = model.accessible && model.uri != null, onClick = {
                                        model.uri?.let(onSelectModel)
                                        onNotify("Selected ${model.name}. Generation settings apply to this model.")
                                    }) { Text(if (selectedModel == model.uri) "Selected" else "Use model") }
                                }
                            }
                        }
                    }
                }
            }
        } else {
            HubDiscoveryScreen(
                query = hubQuery,
                models = hubModels,
                files = hubFiles,
                activeModel = activeHubModel,
                loading = hubLoading,
                error = hubError,
                downloadProgress = downloadProgress,
                downloadMessage = downloadMessage,
                queuedDownloadCount = queuedDownloadCount,
                onResumeDownloadQueue = onResumeDownloadQueue,
                deviceProfile = deviceProfile,
                onQueryChange = onHubQueryChange,
                onSearch = onSearchHub,
                onOpenModel = onOpenHubModel,
                onBackToResults = onBackHubResults,
                onDownload = onDownloadHubFile,
                onCancelDownload = onCancelDownload
            )
        }
    }
}

@Composable
private fun HubDiscoveryScreen(
    query: String,
    models: List<HubModel>,
    files: List<HubFile>,
    activeModel: String?,
    loading: Boolean,
    error: String?,
    downloadProgress: ResumableModelDownloader.Progress?,
    downloadMessage: String?,
    queuedDownloadCount: Int,
    onResumeDownloadQueue: () -> Unit,
    deviceProfile: DeviceProfile,
    onQueryChange: (String) -> Unit,
    onSearch: (String) -> Unit,
    onOpenModel: (String) -> Unit,
    onBackToResults: () -> Unit,
    onDownload: (HubFile) -> Unit,
    onCancelDownload: () -> Unit
) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                modifier = Modifier.weight(1f),
                singleLine = true,
                label = { Text("Search Hugging Face") },
                placeholder = { Text("e.g. Qwen, Llama, Gemma") }
            )
            Spacer(Modifier.width(8.dp))
            Button(onClick = { onSearch(query) }, enabled = !loading, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 15.dp)) {
                Icon(Icons.Rounded.Search, contentDescription = "Search Hugging Face")
            }
        }
        Text(
            "Public Hub catalogue · ranked by downloads · device compatibility never filters results",
            modifier = Modifier.padding(horizontal = 20.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 11.sp
        )
        if (downloadMessage != null || queuedDownloadCount > 0) {
            Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)) {
                Column(Modifier.padding(12.dp)) {
                    if (downloadMessage != null) Text(downloadMessage, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    if (queuedDownloadCount > 0) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("$queuedDownloadCount file(s) queued or active", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                            TextButton(onClick = onResumeDownloadQueue) { Text("Start / resume") }
                        }
                    }
                    downloadProgress?.let { progress ->
                        Spacer(Modifier.height(7.dp))
                        LinearProgressIndicator(progress = { progress.fraction ?: 0f }, modifier = Modifier.fillMaxWidth())
                        Text(
                            "${progress.downloadedBytes.asGb()} / ${progress.totalBytes?.asGb() ?: "Unknown"} · attempt ${progress.attempt}",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        TextButton(onClick = onCancelDownload) { Text("Pause download") }
                    }
                }
            }
        }
        if (error != null) {
            Surface(
                color = Color(0xFFD65B5B).copy(alpha = 0.08f),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Rounded.ErrorOutline, contentDescription = null, tint = Color(0xFFD65B5B), modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(error, color = Color(0xFFD65B5B), fontSize = 11.sp, lineHeight = 15.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        if (activeModel != null) onOpenModel(activeModel) else onSearch(query)
                    }, enabled = !loading) {
                        Text("Retry")
                    }
                }
            }
        }
        if (loading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp))
        }
        if (activeModel != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBackToResults) { Text("Back to results") }
                Text(activeModel, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
            if (files.isEmpty() && !loading && error == null) {
                Text("No GGUF files are available in this repository.", modifier = Modifier.padding(20.dp), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(files, key = { it.path }) { file ->
                    val assessment = ModelCompatibility.assess(file.sizeBytes, deviceProfile)
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(15.dp),
                        modifier = Modifier.border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.18f), RoundedCornerShape(15.dp))
                    ) {
                        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(file.displayName, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(file.sizeBytes?.asGb() ?: "Size unknown", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                RecommendationChip(assessment.level)
                                Text(assessment.reason, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            Button(onClick = { onDownload(file) }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)) {
                                Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Queue", fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        } else if (models.isEmpty() && !loading && error == null) {
            Column(
                Modifier.fillMaxWidth().weight(1f).padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(Icons.Rounded.SearchOff, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(38.dp))
                Spacer(Modifier.height(12.dp))
                Text("No repositories to show", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Spacer(Modifier.height(5.dp))
                Text(
                    if (query.isBlank()) "Search Hugging Face for a model family or repository name." else "Try a broader model name or a different search term.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    lineHeight = 18.sp
                )
            }
        } else {
            LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(models, key = { it.id }) { model ->
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(15.dp),
                        modifier = Modifier.border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.18f), RoundedCornerShape(15.dp))
                    ) {
                        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(model.id, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text("${model.downloads} downloads · ${model.likes} likes", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(model.pipeline ?: "Model repository", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                                if (model.gated) Text("Gated repository · access approval may be required", fontSize = 11.sp, color = Color(0xFFE0A43B))
                            }
                            TextButton(onClick = { onOpenModel(model.id) }) { Text("GGUF files") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RecommendationChip(level: RecommendationLevel) {
    val (label, tint) = when (level) {
        RecommendationLevel.RECOMMENDED -> "RECOMMENDED" to Color(0xFF2EAD78)
        RecommendationLevel.POSSIBLE -> "POSSIBLE" to Color(0xFFE0A43B)
        RecommendationLevel.NOT_RECOMMENDED -> "NOT RECOMMENDED" to Color(0xFFD65B5B)
        RecommendationLevel.UNKNOWN -> "UNKNOWN" to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(color = tint.copy(alpha = 0.14f), shape = RoundedCornerShape(7.dp)) {
        Text(label, modifier = Modifier.padding(horizontal = 7.dp, vertical = 5.dp), color = tint, fontSize = 11.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun RuntimeScreen(device: DeviceProfile) {
    Column(Modifier.fillMaxSize()) {
        ScreenHeading("DEVICE TELEMETRY", "Runtime", "Backend status and measured performance.")
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        "TARGET HARDWARE",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 11.sp,
                        letterSpacing = 1.2.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(8.dp))
                    Text("${device.manufacturer} ${device.model}", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Text("${device.soc.ifBlank { device.hardware }} · ${device.supportedAbis.firstOrNull() ?: "ABI unknown"}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(14.dp))
                    RuntimeRow("Android", "${device.androidVersion} (API ${device.sdkInt})")
                    RuntimeRow("CPU cores", device.cpuCores.toString())
                    RuntimeRow("Total RAM", device.totalRamBytes.asGb())
                    RuntimeRow("Available RAM", device.availableRamBytes.asGb())
                    RuntimeRow("Free storage", device.availableStorageBytes.asGb())
                    RuntimeRow("Vulkan advertised", if (device.vulkanAdvertised) "Yes · level ${device.vulkanLevel ?: "unknown"}" else "No / not reported")
                    RuntimeRow("GPU offload", "Not initialized")
                    RuntimeRow("Inference engine", "Not integrated")
                }
            }
            Text(
                "RESOURCE MONITOR",
                fontSize = 11.sp,
                letterSpacing = 1.2.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontWeight = FontWeight.Bold
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricCard("RAM", String.format("%.1f GB", device.availableRamGb), "Available at startup", Modifier.weight(1f))
                MetricCard("STORAGE", String.format("%.1f GB", device.availableStorageGb), "Available", Modifier.weight(1f))
            }
            Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(14.dp)) {
                Row(Modifier.padding(13.dp), verticalAlignment = Alignment.Top) {
                    Icon(Icons.Rounded.Info, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(9.dp))
                    Text(
                        "Android has no universal GPU-utilization API. WAE edge will display measured values where available, never invented percentages.",
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun RuntimeRow(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth().padding(top = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(value, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun MetricCard(title: String, value: String, detail: String, modifier: Modifier) {
    Surface(modifier, color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.padding(14.dp)) {
            Text(title, fontSize = 11.sp, letterSpacing = 1.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(10.dp))
            Text(value, fontSize = 25.sp, fontWeight = FontWeight.Bold)
            Text(detail, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun SettingsScreen(
    hfToken: String,
    onHfTokenChange: (String) -> Unit,
    onSaveHfToken: () -> Unit,
    dark: Boolean, onThemeChange: (Boolean) -> Unit,
    selectedModelName: String,
    temperature: Float, onTemperatureChange: (Float) -> Unit,
    topP: Float, onTopPChange: (Float) -> Unit,
    topK: Int, onTopKChange: (Int) -> Unit,
    repeatPenalty: Float, onRepeatPenaltyChange: (Float) -> Unit,
    maxTokens: Int, onMaxTokensChange: (Int) -> Unit,
    contextLength: Int, onContextLengthChange: (Int) -> Unit,
    onResetGeneration: () -> Unit
) {
    Column(Modifier.fillMaxSize()) {
        ScreenHeading("PREFERENCES", "Settings", "Configure the workstation.")
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        "APPEARANCE",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.2.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        Modifier.fillMaxWidth().padding(top = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Dark theme", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            Text("Graphite and electric mint palette", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Switch(checked = dark, onCheckedChange = onThemeChange)
                    }
                }
            }
            SettingsCard("INFERENCE", "Runtime backend", "llama.cpp · Vulkan / CPU")
            GenerationSettingsCard(
                selectedModelName, temperature, onTemperatureChange, topP, onTopPChange,
                topK, onTopKChange, repeatPenalty, onRepeatPenaltyChange,
                maxTokens, onMaxTokensChange, contextLength, onContextLengthChange, onResetGeneration
            )
            Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(16.dp)) {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Text("HUGGING FACE ACCESS", fontSize = 11.sp, letterSpacing = 1.2.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(6.dp))
                    Text("Optional access token", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = hfToken,
                        onValueChange = onHfTokenChange,
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        placeholder = { Text("hf_…") }
                    )
                    Text("Used only for Hugging Face API and model-file access. Encrypted with Android Keystore on this device.", fontSize = 11.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = onSaveHfToken) { Text(if (hfToken.isBlank()) "Remove saved token" else "Save token securely") }
                }
            }
            SettingsCard("PRIVACY", "Local-first storage", "No cloud inference configured")
            SettingsCard("ABOUT", "WAE edge", "Version 0.1.0 · Development build")
        }
    }
}

@Composable
private fun GenerationSettingsCard(
    modelName: String,
    temperature: Float, onTemperatureChange: (Float) -> Unit,
    topP: Float, onTopPChange: (Float) -> Unit,
    topK: Int, onTopKChange: (Int) -> Unit,
    repeatPenalty: Float, onRepeatPenaltyChange: (Float) -> Unit,
    maxTokens: Int, onMaxTokensChange: (Int) -> Unit,
    contextLength: Int, onContextLengthChange: (Int) -> Unit,
    onReset: () -> Unit
) {
    Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("MODEL GENERATION", fontSize = 11.sp, letterSpacing = 1.2.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                    Text("Sampling and output controls", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
                TextButton(onClick = onReset) { Text("Reset") }
            }
            Text("Applies to: $modelName", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(12.dp))
            SettingSlider("Temperature", "%.2f".format(temperature), temperature, 0f..2f, onTemperatureChange, "Lower is more deterministic. Higher increases variation.")
            SettingSlider("Top-p", "%.2f".format(topP), topP, 0.05f..1f, onTopPChange, "Nucleus sampling threshold.")
            SettingSlider("Repeat penalty", "%.2f".format(repeatPenalty), repeatPenalty, 1f..2f, onRepeatPenaltyChange, "Discourages repetitive output.")
            SettingSlider("Top-k", topK.toString(), topK.toFloat(), 1f..100f, { onTopKChange(it.toInt()) }, "Limits sampling to the top K tokens.")
            SettingSlider("Maximum output tokens", maxTokens.toString(), maxTokens.toFloat(), 64f..2048f, { onMaxTokensChange(it.toInt()) }, "Upper limit for each generated response.")
            SettingSlider("Context length", contextLength.toString(), contextLength.toFloat(), 512f..8192f, { onContextLengthChange(it.toInt()) }, "Prompt plus conversation context. Larger values use more memory.")
            Spacer(Modifier.height(8.dp))
            Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(10.dp)) {
                Text("Saved on this device. These settings will be passed to the inference engine once it is integrated.", Modifier.padding(11.dp), fontSize = 11.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun SettingSlider(
    label: String, valueLabel: String, value: Float,
    range: ClosedFloatingPointRange<Float>, onValueChange: (Float) -> Unit, help: String
) {
    Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Text(valueLabel, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
        }
        Slider(value = value, onValueChange = onValueChange, valueRange = range)
        Text(help, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, lineHeight = 14.sp)
    }
}

@Composable
private fun SettingsCard(group: String, title: String, detail: String) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.18f), RoundedCornerShape(16.dp))
    ) {
        Column(Modifier.fillMaxWidth().padding(17.dp)) {
            Text(group, fontSize = 11.sp, letterSpacing = 1.25.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(7.dp))
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(3.dp))
            Text(detail, fontSize = 12.sp, lineHeight = 17.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
