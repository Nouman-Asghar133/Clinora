package com.clinora.app

import android.Manifest
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.*

private val Red = Color(0xFFC62828)
private val Cream = Color(0xFFFAF9F5)
private val Ink = Color(0xFF2B2B28)
private val Muted = Color(0xFF75736B)
private val Line = Color(0xFFE0DED6)
private val UserBubble = Color(0xFFEDEBE3)

@Composable
private fun ClinoraTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = lightColorScheme(
        primary = Color(0xFF00695C), onPrimary = Color.White,
        primaryContainer = Color(0xFFB2DFDB), onPrimaryContainer = Color(0xFF00201C),
        surfaceVariant = Color(0xFFE6F0EF), background = Cream, surface = Color.White,
    ),
) { Surface(Modifier.fillMaxSize(), color = Cream, content = content) }

private class Found(val file: DocumentFile, val kind: Kind, val problem: String?, val dim: Long?)

class MainActivity : ComponentActivity() {
    private var resumes by mutableStateOf(0)
    @Volatile private var working = false
    private val native = Executors.newSingleThreadExecutor().asCoroutineDispatcher()

    override fun onResume() {
        super.onResume()
        resumes++ // re-check the model folder
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // low memory and idle: drop the vision encoder (it reloads when the next image arrives)
        if (level >= 10 /* running low on memory */ && !working)
            native.executor.execute { Engine.releaseVision() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // screenshots stay blocked in release; debug builds allow them for CI tests
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent { ClinoraTheme { Screen() } }
    }

    override fun onDestroy() {
        native.executor.execute { Engine.unload() }
        native.close()
        super.onDestroy()
    }

    // searches subfolders, so a model folder moved inside the chosen folder is found again
    private fun walk(d: DocumentFile, depth: Int = 0): List<DocumentFile> = d.listFiles().flatMap {
        if (!it.isDirectory) listOf(it) else if (depth < 3) walk(it, depth + 1) else emptyList()
    }

    private fun ggufFiles(folder: Uri?): List<DocumentFile>? {
        val debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        val dir = when {
            folder == null -> null
            folder.scheme == "file" -> if (debuggable) DocumentFile.fromFile(File(folder.path!!)) else null // test hook, debug builds only
            else -> DocumentFile.fromTreeUri(this, folder)
        }
        if (dir == null || !dir.canRead()) return null
        return walk(dir).filter { it.name.orEmpty().lowercase().endsWith(".gguf") }
    }

    @Composable
    private fun Screen() {
        val prefs = remember { getPreferences(MODE_PRIVATE) }
        // debug builds only: lets automated tests open the chat screen without a model folder
        val debuggable = remember { applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 }
        val ciSkip = remember { debuggable && intent.getBooleanExtra("ci_skip_gate", false) }
        val ciDir = remember { if (debuggable) intent.getStringExtra("ci_model_dir") else null } // test folder inside the app's own storage
        var folder by remember { mutableStateOf(ciDir?.let { Uri.fromFile(File(it)) } ?: prefs.getString("folder", null)?.let(Uri::parse)) }
        var loaded by remember { mutableStateOf<String?>(null) }
        var error by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }
        var text by remember { mutableStateOf("") }
        val chat = remember { mutableStateListOf<Turn>().apply { addAll(History.list(this@MainActivity).firstOrNull()?.let { History.load(this@MainActivity, it.first) }.orEmpty()) } }
        var chatId by remember { mutableStateOf(History.list(this).firstOrNull()?.first ?: System.currentTimeMillis().toString()) }
        var chatsVersion by remember { mutableStateOf(0) }
        var renaming by remember { mutableStateOf<String?>(null) }
        var renameText by remember { mutableStateOf("") }
        var status by remember { mutableStateOf("") }
        var job by remember { mutableStateOf<Job?>(null) }
        val attached = remember { mutableStateListOf<Attachment>() }
        var menu by remember { mutableStateOf(false) }
        var report by remember { mutableStateOf<Turn?>(null) }
        var about by remember { mutableStateOf(false) }
        var pwFor by remember { mutableStateOf<Uri?>(null) }
        var pwWrong by remember { mutableStateOf(false) }
        var pwText by remember { mutableStateOf("") }
        var attachedOnce by remember { mutableStateOf(false) }
        var ciSent by remember { mutableStateOf(false) }
        var pendingQ by remember { mutableStateOf<String?>(null) }
        var live by remember { mutableStateOf("") }
        var attempts by remember { mutableStateOf(0) }
        var pickerOpen by remember { mutableStateOf(false) }
        val dots by produceState("") { var i = 0; while (true) { value = ".".repeat(i++ % 4); delay(400) } }
        val listState = rememberLazyListState()
        LaunchedEffect(chat.size, pendingQ, live.length / 30) {
            val n = chat.size + (if (pendingQ != null) 1 else 0)
            if (n > 0) listState.scrollToItem(n - 1)
        }
        val drawer = rememberDrawerState(DrawerValue.Closed)
        val scope = rememberCoroutineScope()
        val files = remember(folder, resumes) { ggufFiles(folder) }
        val ram = remember { ModelGate.ramGb(this) }
        var scan by remember { mutableStateOf<List<Found>?>(null) }
        var autoTried by remember(folder) { mutableStateOf(false) }
        val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            pickerOpen = false
            if (uri != null) {
                contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                prefs.edit().putString("folder", uri.toString()).apply()
                folder = uri
            }
        }
        fun launchPicker() {
            attempts++
            pickerOpen = true
            runCatching { pick.launch(null) }.onFailure { pickerOpen = false; error = "No file manager found on this phone." }
        }
        val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { Updater.install(this@MainActivity) }
        fun install() {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                notify.launch(Manifest.permission.POST_NOTIFICATIONS) // lets Clinora offer "Relaunch" after the update
            else Updater.install(this@MainActivity)
        }
        LaunchedEffect(Unit) { if (debuggable) intent.getIntExtra("ci_max_new", 0).takeIf { it > 0 }?.let { Engine.setMaxNew(it) } }
        LaunchedEffect(Unit) { Updater.check(this@MainActivity, manual = false) } // quiet, at most once a day

        LaunchedEffect(files?.map { it.uri }) {
            scan = null
            scan = files?.let { list ->
                withContext(Dispatchers.IO) {
                    list.map { f ->
                        val v = runCatching { contentResolver.openInputStream(f.uri)!!.use { ModelGate.check(it, ram) } }
                            .getOrDefault(Verdict(Kind.OTHER, UNSUPPORTED))
                        Found(f, v.kind, v.problem, v.dim)
                    }
                }
            }
        }
        LaunchedEffect(files) {
            if (loaded != null && !busy && files?.none { it.name == loaded } != false) {
                withContext(native) { Engine.unload() }
                loaded = null
                error = "The loaded model was moved or deleted."
            }
        }

        fun attach(uris: List<Uri>, password: String? = null) = scope.launch {
            busy = true
            error = null
            for (u in uris) {
                val label = u.lastPathSegment?.substringAfterLast('/') ?: "file"
                runCatching { withContext(Dispatchers.IO) { Attachments.read(this@MainActivity, u, password) } }
                    .onSuccess {
                        attached += it
                        it.note?.let { n -> error = "${it.name}: $n" }
                        if (debuggable) Log.i("ClinoraCI", "attached ${it.name} images=${it.images.size} text=${it.text.length}")
                    }
                    .onFailure { e ->
                        if (e is PasswordRequired) { pwFor = u; pwWrong = e.wrong; if (debuggable) Log.w("ClinoraCI", "failed $label: password") }
                        else { error = "Could not read $label: ${e.message}"; if (debuggable) Log.w("ClinoraCI", "failed $label: ${e.message}") }
                    }
            }
            if (debuggable) Log.i("ClinoraCI", "done")
            attachedOnce = true
            busy = false
        }
        val browse = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { attach(it) }
        LaunchedEffect(Unit) { // debug builds only: attach test files given as paths
            if (debuggable) intent.getStringExtra("ci_attach")?.split(",")?.filter { it.isNotBlank() }?.map { Uri.fromFile(File(it)) }?.let { attach(it) }
        }
        val shot = remember { File(cacheDir, "camera").apply { mkdirs() }.resolve("shot.jpg") }
        val shotUri = remember { FileProvider.getUriForFile(this, "$packageName.files", shot) }
        val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
            if (ok) scope.launch { attach(listOf(shotUri)).join(); shot.delete() }
        }
        val savePdf = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
            val t = report
            if (uri != null && t != null) scope.launch(Dispatchers.IO) {
                runCatching { contentResolver.openOutputStream(uri)!!.use { PdfReport.write(this@MainActivity, t, it) } }
                    .onFailure { error = "Could not save the PDF." }
            }
        }

        // the vision encoder needs a real file path, so keep a private copy
        fun copyMmproj(src: DocumentFile): String {
            val dst = File(noBackupFilesDir, "mmproj.gguf")
            if (dst.length() != src.length() || dst.lastModified() < src.lastModified())
                contentResolver.openInputStream(src.uri)!!.use { i -> dst.outputStream().use { i.copyTo(it) } }
            return dst.path
        }

        fun load(model: Found, mm: Found) = scope.launch {
            busy = true
            error = withContext(native) {
                Engine.unload() // only one model at a time
                loaded = null
                runCatching {
                    val path = copyMmproj(mm.file)
                    contentResolver.openFileDescriptor(model.file.uri, "r")!!.use {
                        if (Engine.load(it.fd, path, if (ram >= 12) 8192 else 4096)) { loaded = model.file.name; null }
                        else "The model could not be loaded."
                    }
                }.getOrElse { "Cannot read the files. Choose the model folder again." }
            }
            busy = false
        }

        fun unload() = scope.launch { withContext(native) { Engine.unload() }; loaded = null }
        fun open(id: String) {
            chatId = id; chat.clear(); chat.addAll(History.load(this@MainActivity, id)); attached.clear()
            scope.launch { drawer.close() }
        }
        val models = scan?.filter { it.kind == Kind.MODEL }.orEmpty()
        val usable = models.firstOrNull { it.problem == null }
        // prefer the mmproj whose size matches the model; otherwise any valid one
        val projectors = scan?.filter { it.kind == Kind.MMPROJ && it.problem == null }.orEmpty()
        val projector = projectors.firstOrNull { usable?.dim != null && it.dim == usable.dim } ?: projectors.firstOrNull()
        val checking = files != null && scan == null
        val ready = ciSkip || (usable != null && projector != null)

        // no valid folder yet: open the picker by itself, a few times, until one works
        LaunchedEffect(ready) { if (ready) attempts = 0 }
        LaunchedEffect(ready, checking, pickerOpen, attempts, folder) {
            if (!ready && !checking && !pickerOpen && attempts < 3) {
                delay(if (attempts == 0) 300 else 1200)
                launchPicker()
            }
        }
        // one usable model and a valid mmproj: load without asking
        LaunchedEffect(scan) {
            if (loaded == null && !busy && !autoTried && usable != null && projector != null) { autoTried = true; load(usable, projector) }
        }

        fun send() {
            val q = text.ifBlank { "Describe the attachment." }
            val images = attached.flatMap { it.images }
            val picked = attached.toList()
            var n = 0
            val manifest = picked.joinToString("\n") { a ->
                if (a.images.isEmpty()) "- ${a.name} (text)"
                else "- ${a.name} (image ${n + 1}-${n + a.images.size})".also { n += a.images.size }
            }
            val docs = (if (picked.size > 1) "Attached files:\n$manifest\nAnalyze all files together as one case and give one combined answer.\n\n" else "") +
                picked.filter { it.text.isNotEmpty() }.joinToString("\n\n") { "${it.name}:\n${it.text}" }
            val past = chat.toList()
            if (debuggable) Log.i("ClinoraCI", "sending question: ${images.size} image(s), ${docs.length} characters of text")
            busy = true; error = null; pendingQ = q; live = ""; working = true
            job = scope.launch {
                try {
                    val answer = withContext(native) {
                        Assistant.answer(this@MainActivity, past, q, docs, images, { live = it }) { status = it; if (debuggable) Log.i("ClinoraCI", "step: $it") }
                    }
                    if (answer.isEmpty()) { error = "No answer. Try a shorter question."; if (debuggable) Log.w("ClinoraCI", "answer failed: empty") }
                    else {
                        chat += Turn(q, answer, images)
                        History.save(this@MainActivity, chatId, chat)
                        if (debuggable) Log.i("ClinoraCI", "answer complete chars=${answer.length}")
                        text = ""; attached.clear()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    error = "Failed: ${e.message}. Images need the mmproj file in the model folder."
                    if (debuggable) Log.w("ClinoraCI", "answer failed: ${e.message}")
                } finally {
                    withContext(NonCancellable + native) { Engine.releaseVision() }
                    busy = false; status = ""; pendingQ = null; live = ""; working = false
                }
            }
        }

        // debug builds only: a test can hand the app a question (base64, so no shell quoting) and have it sent
        // once the model is loaded and the test files are attached
        LaunchedEffect(loaded, busy, attachedOnce) {
            if (debuggable && !ciSent && loaded != null && !busy) {
                val b64 = intent.getStringExtra("ci_prompt_b64")
                if (b64 != null && (intent.getStringExtra("ci_attach") == null || attachedOnce)) {
                    ciSent = true
                    Log.i("ClinoraCI", "autosend: the app sends the test question")
                    text = String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT), Charsets.UTF_8)
                    send()
                }
            }
        }

        if (!ready) {
            // ---- model folder not connected yet: no chat screen
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(28.dp),
                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                if (checking) {
                    CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
                    Spacer(Modifier.height(12.dp))
                    Text("Checking models…", color = Muted)
                } else {
                    Box(Modifier.size(72.dp).clip(RoundedCornerShape(18.dp)).background(Color(0xFF0E7C86))) {
                        Canvas(Modifier.fillMaxSize()) {
                            val c = center; val r = size.minDimension * 0.27f; val w = size.minDimension * 0.17f
                            drawLine(Color.White, Offset(c.x - r, c.y), Offset(c.x + r, c.y), w, StrokeCap.Round)
                            drawLine(Color.White, Offset(c.x, c.y - r), Offset(c.x, c.y + r), w, StrokeCap.Round)
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    Text("Choose your model folder", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                    Spacer(Modifier.height(8.dp))
                    Text("Select the folder that holds the MedGemma 1 4B model (4-bit) and its mmproj file (8-bit).",
                        color = Muted, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(12.dp))
                    if (ram < MIN_RAM_GB) Text("This device has $ram GB RAM. Clinora needs at least $MIN_RAM_GB GB.", color = Red, textAlign = TextAlign.Center)
                    if (files == null && folder != null) Text("Model folder missing or moved. Choose it again.", color = Red, textAlign = TextAlign.Center)
                    val found = scan.orEmpty()
                    if (files != null && found.isEmpty()) Text("No .gguf model found in this folder.", color = Red, textAlign = TextAlign.Center)
                    models.forEach { m -> m.problem?.let { Text("${m.file.name}: $it", color = Red, textAlign = TextAlign.Center) } }
                    if (usable != null && projector == null) Text("Put the 8-bit mmproj .gguf in the same folder.", color = Red, textAlign = TextAlign.Center)
                    found.filter { it.kind != Kind.MODEL && it.problem != null }.forEach {
                        Text("${it.file.name}: ${it.problem}", color = Red, textAlign = TextAlign.Center)
                    }
                    error?.let { Text(it, color = Red, textAlign = TextAlign.Center) }
                    Spacer(Modifier.height(16.dp))
                    Button({ attempts = 0; launchPicker() }, enabled = !pickerOpen,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0E7C86))) { Text("Choose folder") }
                }
            }
        } else ModalNavigationDrawer(drawerState = drawer, drawerContent = {
            ModalDrawerSheet(drawerContainerColor = Cream) {
                Column(Modifier.fillMaxSize().padding(16.dp)) {
                    Button({ open(System.currentTimeMillis().toString()) }, Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0E7C86))) { Text("New chat") }
                    Spacer(Modifier.height(10.dp))
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        if (loaded != null) OutlinedButton({ unload(); scope.launch { drawer.close() } }, enabled = !busy) { Text("Unload model") }
                        else OutlinedButton({ if (usable != null && projector != null) load(usable, projector); scope.launch { drawer.close() } },
                            enabled = !busy && usable != null && projector != null) { Text("Load model") }
                    }
                    Spacer(Modifier.height(16.dp))
                    Text("Chat history", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Ink)
                    val list = remember(chatsVersion, drawer.currentValue, chat.size) { History.list(this@MainActivity) }
                    LazyColumn(Modifier.weight(1f)) {
                        items(list) { (id, title) ->
                            Row(Modifier.fillMaxWidth().clickable(enabled = !busy) { open(id) }.padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(title, Modifier.weight(1f), maxLines = 1,
                                    fontWeight = if (id == chatId) FontWeight.Bold else FontWeight.Normal)
                                TextButton({ renaming = id; renameText = title }, enabled = !busy) { Text("Rename") }
                                TextButton({
                                    History.delete(this@MainActivity, id)
                                    chatsVersion++
                                    if (id == chatId) open(System.currentTimeMillis().toString())
                                }, enabled = !busy) { Text("Delete") }
                            }
                        }
                    }
                    Row {
                        TextButton({ about = true; scope.launch { drawer.close() } }) { Text("About") }
                        TextButton({ attempts = 0; launchPicker(); scope.launch { drawer.close() } }, enabled = !busy) { Text("Change model folder") }
                    }
                }
            }
        }) {
            Column(Modifier.fillMaxSize().background(Cream).safeDrawingPadding().imePadding()) {
                Row(Modifier.padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ scope.launch { drawer.open() } }, Modifier.semantics { contentDescription = "Menu" }) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { // two-line menu icon
                            repeat(2) { Box(Modifier.width(22.dp).height(2.5.dp).background(Ink)) }
                        }
                    }
                    Column(Modifier.padding(start = 6.dp)) {
                        Text("Clinora", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                        Text(if (loaded != null) "MedGemma 1 4B · ready" else if (busy) "Loading model…" else "Model not loaded",
                            fontSize = 12.sp, color = Muted)
                    }
                }
                UpdateBanner(onInstall = { install() })
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    items(chat) { t ->
                        Column(Modifier.fillMaxWidth()) {
                            Surface(Modifier.align(Alignment.End).widthIn(max = 300.dp), shape = RoundedCornerShape(20.dp), color = UserBubble) {
                                Text(t.question, Modifier.padding(horizontal = 16.dp, vertical = 10.dp), color = Ink)
                            }
                            Spacer(Modifier.height(10.dp))
                            Text(t.answer, color = Ink, lineHeight = 22.sp)
                            TextButton({ report = t; savePdf.launch("clinora-report.pdf") }) { Text("Download PDF", fontSize = 13.sp) }
                        }
                    }
                    pendingQ?.let { pq ->
                        item {
                            Column(Modifier.fillMaxWidth()) {
                                Surface(Modifier.align(Alignment.End).widthIn(max = 300.dp), shape = RoundedCornerShape(20.dp), color = UserBubble) {
                                    Text(pq, Modifier.padding(horizontal = 16.dp, vertical = 10.dp), color = Ink)
                                }
                                Spacer(Modifier.height(10.dp))
                                if (live.isNotEmpty()) Text(live, color = Ink, lineHeight = 22.sp)
                                Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(8.dp))
                                    Text("${status.ifEmpty { "Analyzing" }}$dots", fontSize = 13.sp, color = Muted)
                                }
                            }
                        }
                    }
                }
                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    error?.let { Text(it, color = Red, fontWeight = FontWeight.Medium, modifier = Modifier.padding(bottom = 6.dp)) }
                    if (status.isNotEmpty()) TextButton({ Engine.stop(); job?.cancel(); status = "Stopping after this part" }) { Text("Stop") }
                    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(28.dp), color = Color.White,
                        shadowElevation = 2.dp, border = BorderStroke(1.dp, Line)) {
                        Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                            if (attached.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()).padding(bottom = 2.dp)) {
                                attached.forEach { a ->
                                    Surface(Modifier.padding(end = 6.dp), shape = RoundedCornerShape(12.dp), color = UserBubble) {
                                        Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Text(a.name, fontSize = 13.sp, color = Ink, maxLines = 1, modifier = Modifier.widthIn(max = 200.dp))
                                            TextButton({ if (!busy) attached.remove(a) }, contentPadding = PaddingValues(horizontal = 8.dp)) { Text("✕", color = Muted) }
                                        }
                                    }
                                }
                            }
                            TextField(text, { text = it }, Modifier.fillMaxWidth(), placeholder = { Text("Ask Clinora…", color = Muted) },
                                maxLines = 6, colors = TextFieldDefaults.colors(
                                    focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                                    disabledContainerColor = Color.Transparent, focusedIndicatorColor = Color.Transparent,
                                    unfocusedIndicatorColor = Color.Transparent, disabledIndicatorColor = Color.Transparent))
                            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box {
                                    Box(Modifier.size(36.dp).clip(CircleShape).border(1.dp, Line, CircleShape)
                                        .clickable(enabled = !busy) { menu = true }, contentAlignment = Alignment.Center) {
                                        Text("+", fontSize = 22.sp, color = Ink)
                                    }
                                    DropdownMenu(menu, { menu = false }) {
                                        DropdownMenuItem({ Text("Camera") }, {
                                            menu = false
                                            runCatching { camera.launch(shotUri) }.onFailure { error = "No camera app found." }
                                        })
                                        DropdownMenuItem({ Text("Image or document") }, {
                                            menu = false
                                            browse.launch(arrayOf("image/*", "application/pdf", "text/*",
                                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document", "application/dicom", "application/octet-stream"))
                                        })
                                    }
                                }
                                Spacer(Modifier.weight(1f))
                                IconButton({ send() }, Modifier.size(38.dp).semantics { contentDescription = "Send" },
                                    enabled = loaded != null && !busy && (text.isNotBlank() || attached.isNotEmpty()),
                                    colors = IconButtonDefaults.iconButtonColors(containerColor = Color(0xFF0E7C86), contentColor = Color.White,
                                        disabledContainerColor = Color(0xFFD9D7CF), disabledContentColor = Color.White)) {
                                    Canvas(Modifier.size(20.dp)) { // upward arrow
                                        val w = size.width; val s = 2.6.dp.toPx()
                                        drawLine(Color.White, Offset(w / 2, w * 0.86f), Offset(w / 2, w * 0.14f), s, StrokeCap.Round)
                                        drawLine(Color.White, Offset(w / 2, w * 0.14f), Offset(w * 0.2f, w * 0.46f), s, StrokeCap.Round)
                                        drawLine(Color.White, Offset(w / 2, w * 0.14f), Offset(w * 0.8f, w * 0.46f), s, StrokeCap.Round)
                                    }
                                }
                            }
                        }
                    }
                    Text("Decision support only. A clinician must verify every answer.", fontSize = 11.sp, color = Muted,
                        modifier = Modifier.padding(top = 6.dp).align(Alignment.CenterHorizontally))
                }
            }
        }

        pwFor?.let { u ->
            AlertDialog(onDismissRequest = { pwFor = null; pwText = "" }, title = { Text("Password-protected PDF") },
                text = {
                    Column {
                        if (pwWrong) Text("Wrong password. Try again.", color = Red)
                        OutlinedTextField(pwText, { pwText = it }, singleLine = true, label = { Text("Password") },
                            visualTransformation = PasswordVisualTransformation())
                    }
                },
                confirmButton = { TextButton({ val p = pwText; pwText = ""; pwFor = null; attach(listOf(u), p) }) { Text("Open") } },
                dismissButton = { TextButton({ pwFor = null; pwText = "" }) { Text("Cancel") } })
        }
        if (about) AboutDialog(this@MainActivity, { about = false }, { install() })
        renaming?.let { id ->
            AlertDialog(onDismissRequest = { renaming = null }, title = { Text("Rename chat") },
                text = { OutlinedTextField(renameText, { renameText = it.take(60) }, singleLine = true) },
                confirmButton = { TextButton({ History.rename(this@MainActivity, id, renameText); chatsVersion++; renaming = null }) { Text("Save") } },
                dismissButton = { TextButton({ renaming = null }) { Text("Cancel") } })
        }
    }
}
