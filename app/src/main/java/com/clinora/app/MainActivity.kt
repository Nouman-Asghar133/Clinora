package com.clinora.app

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.*

private val Red = Color(0xFFC62828)

@Composable
private fun ClinoraTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = lightColorScheme(
        primary = Color(0xFF00695C), onPrimary = Color.White,
        primaryContainer = Color(0xFFB2DFDB), onPrimaryContainer = Color(0xFF00201C),
        surfaceVariant = Color(0xFFE6F0EF), background = Color(0xFFF6FAFA), surface = Color.White,
    ),
) { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background, content = content) }

private class Found(val file: DocumentFile, val kind: Kind, val problem: String?)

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
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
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
        val dir = folder?.let { DocumentFile.fromTreeUri(this, it) }
        if (dir == null || !dir.canRead()) return null
        return walk(dir).filter { it.name.orEmpty().lowercase().endsWith(".gguf") }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun Screen() {
        val prefs = remember { getPreferences(MODE_PRIVATE) }
        var folder by remember { mutableStateOf(prefs.getString("folder", null)?.let(Uri::parse)) }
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
        var pendingQ by remember { mutableStateOf<String?>(null) }
        var live by remember { mutableStateOf("") }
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
            if (uri != null) {
                contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                prefs.edit().putString("folder", uri.toString()).apply()
                folder = uri
            }
        }
        val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { Updater.install(this@MainActivity) }
        fun install() {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                notify.launch(Manifest.permission.POST_NOTIFICATIONS) // lets Clinora offer "Relaunch" after the update
            else Updater.install(this@MainActivity)
        }
        LaunchedEffect(Unit) { Updater.check(this@MainActivity, manual = false) } // quiet, at most once a day
        // first start, or folder not connected: ask for it straight away
        LaunchedEffect(Unit) {
            // automated tests (debug builds only) can keep the picker from covering the app
            val debuggable = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
            if (files == null && !(debuggable && intent.getBooleanExtra("ci_no_picker", false))) pick.launch(null)
        }

        LaunchedEffect(files?.map { it.uri }) {
            scan = null
            scan = files?.let { list ->
                withContext(Dispatchers.IO) {
                    list.map { f ->
                        val v = runCatching { contentResolver.openInputStream(f.uri)!!.use { ModelGate.check(it, ram) } }
                            .getOrDefault(Verdict(Kind.OTHER, UNSUPPORTED))
                        Found(f, v.kind, v.problem)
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

        fun attach(uris: List<Uri>) = scope.launch {
            busy = true
            error = null
            for (u in uris) runCatching { withContext(Dispatchers.IO) { Attachments.read(this@MainActivity, u) } }
                .onSuccess { attached += it }
                .onFailure { error = "Could not read a file: ${it.message}" }
            busy = false
        }
        val browse = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { attach(it) }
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
        val projector = scan?.firstOrNull { it.kind == Kind.MMPROJ && it.problem == null }

        // exactly one usable model and a valid mmproj: load without asking
        LaunchedEffect(scan) {
            val ok = models.filter { it.problem == null }
            if (loaded == null && !busy && !autoTried && ok.size == 1 && projector != null) { autoTried = true; load(ok[0], projector) }
        }

        ModalNavigationDrawer(drawerState = drawer, drawerContent = {
            ModalDrawerSheet {
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().padding(16.dp)) {
                        OutlinedButton({ unload(); scope.launch { drawer.close() } }, Modifier.fillMaxWidth(),
                            enabled = loaded != null && !busy) { Text("Unload model") }
                        Spacer(Modifier.height(16.dp))
                        Text("Chat history", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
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
                        Spacer(Modifier.height(72.dp))
                    }
                    TextButton({ about = true; scope.launch { drawer.close() } },
                        Modifier.align(Alignment.BottomStart).padding(16.dp)) { Text("About") }
                    ExtendedFloatingActionButton({ open(System.currentTimeMillis().toString()) },
                        Modifier.align(Alignment.BottomEnd).padding(16.dp),
                        containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary) {
                        Text("New chat")
                    }
                }
            }
        }) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primary) {
            Row(Modifier.padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton({ scope.launch { drawer.open() } }, Modifier.semantics { contentDescription = "Menu" }) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) { // two-line menu icon
                        repeat(2) { Box(Modifier.width(22.dp).height(2.5.dp).background(Color.White)) }
                    }
                }
                Column(Modifier.padding(start = 8.dp)) {
                    Text("Clinora", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimary)
                    Text("Offline clinical assistant", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimary)
                }
            }
        }
        UpdateBanner(onInstall = { install() })
        Column(Modifier.fillMaxSize().padding(12.dp)) {
        Card(Modifier.fillMaxWidth().padding(bottom = 8.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(12.dp)) {
            Text("Device RAM: $ram GB. Clinora needs at least $MIN_RAM_GB GB.", style = MaterialTheme.typography.bodySmall)
            if (ram < MIN_RAM_GB) Text("This device has $ram GB RAM. Clinora needs at least $MIN_RAM_GB GB.", color = Red, fontWeight = FontWeight.Medium)
            Button({ pick.launch(null) }, enabled = !busy) { Text("Model folder") }
            if (files == null) Text("Model folder missing or moved. Choose it again.", color = Red)
            else if (loaded == null) {
                val found = scan
                if (found == null) Text("Checking models…", style = MaterialTheme.typography.bodySmall)
                else if (found.isEmpty()) Text("No .gguf model found in this folder.", color = Red)
                else {
                    models.forEach { m ->
                        OutlinedButton({ load(m, projector!!) }, enabled = !busy && m.problem == null && projector != null) {
                            Text("${m.file.name} · 4-bit")
                        }
                        m.problem?.let { Text(it, color = Red, style = MaterialTheme.typography.bodySmall) }
                    }
                    if (models.any { it.problem == null } && projector == null)
                        Text("Put the 8-bit mmproj .gguf in the same folder.", color = Red, style = MaterialTheme.typography.bodySmall)
                    found.filter { it.kind != Kind.MODEL && it.problem != null }.forEach {
                        Text("${it.file.name}: ${it.problem}", color = Red, style = MaterialTheme.typography.bodySmall)
                    }
                }
            } else Text("Loaded: $loaded (4-bit) + mmproj (8-bit)")
            error?.let { Text(it, color = Red, fontWeight = FontWeight.Medium) }
        }
        }
            LazyColumn(Modifier.weight(1f), state = listState) {
                items(chat) { t ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Surface(Modifier.align(Alignment.End).widthIn(max = 320.dp), shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.primaryContainer) { Text(t.question, Modifier.padding(12.dp)) }
                        Spacer(Modifier.height(6.dp))
                        Surface(Modifier.align(Alignment.Start), shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant) {
                            Column(Modifier.padding(12.dp)) {
                                Text(t.answer)
                                TextButton({ report = t; savePdf.launch("clinora-report.pdf") }) { Text("Download PDF") }
                            }
                        }
                    }
                }
                pendingQ?.let { pq ->
                    item {
                        Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                            Surface(Modifier.align(Alignment.End).widthIn(max = 320.dp), shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.primaryContainer) { Text(pq, Modifier.padding(12.dp)) }
                            Spacer(Modifier.height(6.dp))
                            Surface(Modifier.align(Alignment.Start), shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant) {
                                Column(Modifier.padding(12.dp)) {
                                    if (live.isNotEmpty()) Text(live)
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                        Spacer(Modifier.width(8.dp))
                                        Text("${status.ifEmpty { "Analyzing" }}$dots", style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            attached.forEach { a -> InputChip(false, { if (!busy) attached.remove(a) }, { Text("${a.name}  ✕") }) }
            if (status.isNotEmpty()) Row {
                Text(status, Modifier.weight(1f))
                TextButton({ Engine.stop(); job?.cancel(); status = "Stopping after this part" }) { Text("Stop") }
            }
            Row {
                Box {
                    TextButton({ menu = true }, enabled = !busy) { Text("+", style = MaterialTheme.typography.headlineMedium) }
                    DropdownMenu(menu, { menu = false }) {
                        DropdownMenuItem({ Text("Camera") }, {
                            menu = false
                            runCatching { camera.launch(shotUri) }.onFailure { error = "No camera app found." }
                        })
                        DropdownMenuItem({ Text("Image or document") }, {
                            menu = false
                            browse.launch(arrayOf("image/*", "application/pdf", "text/*",
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document"))
                        })
                    }
                }
                OutlinedTextField(text, { text = it }, Modifier.weight(1f), placeholder = { Text("Ask a clinical question") },
                    shape = RoundedCornerShape(24.dp))
                Button({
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
                    busy = true; error = null; pendingQ = q; live = ""; working = true
                    job = scope.launch {
                        try {
                            val answer = withContext(native) {
                                Assistant.answer(this@MainActivity, past, q, docs, images, { live = it }) { status = it }
                            }
                            if (answer.isEmpty()) error = "No answer. Try a shorter question."
                            else {
                                chat += Turn(q, answer, images)
                                History.save(this@MainActivity, chatId, chat)
                                text = ""; attached.clear()
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            error = "Failed: ${e.message}. Images need the mmproj file in the model folder."
                        } finally {
                            withContext(NonCancellable + native) { Engine.releaseVision() }
                            busy = false; status = ""; pendingQ = null; live = ""; working = false
                        }
                    }
                }, enabled = loaded != null && !busy && (text.isNotBlank() || attached.isNotEmpty())) { Text("Send") }
            }
            Text("Decision support only. A clinician must verify every answer.", style = MaterialTheme.typography.bodySmall)
        }
        }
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
