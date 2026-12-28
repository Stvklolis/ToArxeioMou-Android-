package gr.stvklolis.toarxeiomou

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfDocument
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import androidx.print.PrintHelper
import androidx.activity.ComponentActivity
import androidx.core.content.FileProvider
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.*
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

private const val PREFS = "to_arxeio_mou"
private const val DATA_KEY = "archive_data"
private const val PORT = 39871

data class ArchiveItem(
    val id: String,
    var title: String,
    var fileName: String,
    var category: String,
    var folder: String,
    var favorite: Boolean = false,
    var createdAt: Long = System.currentTimeMillis()
)
data class ArchiveState(
    val items: MutableList<ArchiveItem> = mutableListOf(),
    val folders: MutableList<String> = mutableListOf("Προσωπικά", "Οικονομικά", "Συμβόλαια", "Φωτό"),
    val categories: MutableList<String> = mutableListOf("Ταυτότητα", "Συμβόλαια", "Λογαριασμοί", "Εγγυήσεις", "Ιατρικά", "Άλλα")
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { ArchiveApp(this) }
    }
}

private fun hashPin(pin: String): String =
    MessageDigest.getInstance("SHA-256").digest(pin.toByteArray()).joinToString("") { "%02x".format(it) }

private fun loadState(context: Context): ArchiveState {
    val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(DATA_KEY, null) ?: return ArchiveState()
    return runCatching {
        (Gson().fromJson<ArchiveState>(raw, object : TypeToken<ArchiveState>() {}.type) ?: ArchiveState()).also { loaded ->
            if ("Φωτό" !in loaded.folders) loaded.folders.add("Φωτό")
        }
    }.getOrElse { ArchiveState() }
}

private fun saveState(context: Context, state: ArchiveState) {
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(DATA_KEY, Gson().toJson(state)).apply()
}

private fun documentsDir(context: Context) = File(context.filesDir, "documents").apply { mkdirs() }

private fun createBackup(context: Context, output: OutputStream) {
    ZipOutputStream(BufferedOutputStream(output)).use { zip ->
        zip.putNextEntry(ZipEntry("archive.json"))
        zip.write(Gson().toJson(loadState(context)).toByteArray(Charsets.UTF_8))
        zip.closeEntry()
        documentsDir(context).listFiles()?.filter { it.isFile }?.forEach { file ->
            zip.putNextEntry(ZipEntry("documents/${file.name}"))
            file.inputStream().use { it.copyTo(zip) }
            zip.closeEntry()
        }
        zip.putNextEntry(ZipEntry("settings.json"))
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val settings = mapOf(
            "theme" to (prefs.getString("theme", "Sky Blue") ?: "Sky Blue"),
            "pin_hash" to (prefs.getString("pin_hash", "") ?: "")
        )
        zip.write(Gson().toJson(settings).toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }
}

private fun restoreBackup(context: Context, input: InputStream) {
    val staging = File(context.cacheDir, "restore_${System.currentTimeMillis()}").apply { mkdirs() }
    var restoredState: ArchiveState? = null
    var restoredTheme: String? = null
    var restoredPinHash: String? = null
    ZipInputStream(BufferedInputStream(input)).use { zip ->
        var entry = zip.nextEntry
        while (entry != null) {
            val name = entry.name
            require(!name.startsWith("/") && !name.contains("..")) { "Invalid backup path" }
            when {
                name == "archive.json" -> restoredState = Gson().fromJson(zip.readBytes().toString(Charsets.UTF_8), ArchiveState::class.java)
                name == "settings.json" -> restoredTheme = runCatching {
                    val map = Gson().fromJson<Map<String, String>>(zip.readBytes().toString(Charsets.UTF_8), object : TypeToken<Map<String, String>>() {}.type)
                    restoredPinHash = map["pin_hash"]?.takeIf { it.isNotBlank() }
                    map["theme"]
                }.getOrNull()
                name.startsWith("documents/") -> {
                    val target = File(staging, name.removePrefix("documents/"))
                    target.outputStream().use { zip.copyTo(it) }
                }
            }
            zip.closeEntry()
            entry = zip.nextEntry
        }
    }
    val state = requireNotNull(restoredState) { "Backup file is invalid" }
    val targetDir = documentsDir(context)
    targetDir.listFiles()?.forEach { it.delete() }
    staging.listFiles()?.forEach { it.copyTo(File(targetDir, it.name), overwrite = true) }
    saveState(context, state)
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
        if (restoredTheme != null) putString("theme", restoredTheme)
        if (restoredPinHash != null) putString("pin_hash", restoredPinHash)
    }
    staging.deleteRecursively()
}


private fun shareArchiveFile(context: Context, file: File, title: String) {
    if (!file.exists()) throw FileNotFoundException("File not found")
    val uri = FileProvider.getUriForFile(context, "gr.stvklolis.toarxeiomou.fileprovider", file)
    val mime = when (file.extension.lowercase()) {
        "pdf" -> "application/pdf"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "zip" -> "application/zip"
        else -> "*/*"
    }
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = mime
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, title))
}

private fun createFolderArchive(context: Context, folderPath: String): File {
    val archive = File(context.cacheDir, "shared_${UUID.randomUUID()}.zip")
    val items = loadState(context).items.filter {
        it.folder == folderPath || it.folder.startsWith("$folderPath/")
    }
    require(items.isNotEmpty()) { "Ο φάκελος δεν περιέχει έγγραφα." }
    ZipOutputStream(BufferedOutputStream(archive.outputStream())).use { zip ->
        items.forEach { item ->
            val source = File(documentsDir(context), item.fileName)
            if (source.isFile) {
                val relativeFolder = item.folder.removePrefix(folderPath).trimStart('/')
                val entryName = listOf(relativeFolder, item.title.replace("/", "_") + "." + source.extension)
                    .filter { it.isNotBlank() }.joinToString("/")
                zip.putNextEntry(ZipEntry(entryName))
                source.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }
    return archive
}

private fun printArchiveFile(context: Context, file: File) {
    if (!file.exists()) throw FileNotFoundException("File not found")
    if (file.extension.equals("pdf", ignoreCase = true)) {
        val printManager = context.getSystemService(Context.PRINT_SERVICE) as PrintManager
        printManager.print(file.nameWithoutExtension, object : PrintDocumentAdapter() {
            override fun onLayout(
                oldAttributes: PrintAttributes?,
                newAttributes: PrintAttributes,
                cancellationSignal: CancellationSignal,
                callback: LayoutResultCallback,
                extras: android.os.Bundle?
            ) {
                if (cancellationSignal.isCanceled) {
                    callback.onLayoutCancelled()
                    return
                }
                val info = PrintDocumentInfo.Builder(file.name)
                    .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                    .setPageCount(PrintDocumentInfo.PAGE_COUNT_UNKNOWN)
                    .build()
                callback.onLayoutFinished(info, true)
            }

            override fun onWrite(
                pages: Array<out PageRange>,
                destination: ParcelFileDescriptor,
                cancellationSignal: CancellationSignal,
                callback: WriteResultCallback
            ) {
                try {
                    if (cancellationSignal.isCanceled) {
                        callback.onWriteCancelled()
                        return
                    }
                    FileInputStream(file).use { input ->
                        FileOutputStream(destination.fileDescriptor).use { output -> input.copyTo(output) }
                    }
                    callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
                } catch (error: Exception) {
                    callback.onWriteFailed(error.message)
                }
            }
        }, null)
    } else {
        val bitmap = BitmapFactory.decodeFile(file.absolutePath)
            ?: throw IllegalArgumentException("Δεν ήταν δυνατή η ανάγνωση της εικόνας.")
        PrintHelper(context).apply {
            scaleMode = PrintHelper.SCALE_MODE_FIT
            colorMode = PrintHelper.COLOR_MODE_COLOR
        }.printBitmap(file.nameWithoutExtension, bitmap)
    }
}

private fun localWifiAddress(context: Context): String {
    val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    @Suppress("DEPRECATION")
    val ip = wifi.connectionInfo.ipAddress
    return listOf(ip and 0xff, ip shr 8 and 0xff, ip shr 16 and 0xff, ip shr 24 and 0xff).joinToString(".")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ArchiveApp(context: Context) {
    val prefs = remember { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    var unlocked by remember { mutableStateOf(false) }
    var pinInput by remember { mutableStateOf("") }
    var pinConfirm by remember { mutableStateOf("") }
    var creatingPin by remember { mutableStateOf(!prefs.contains("pin_hash")) }
    var state by remember { mutableStateOf(loadState(context)) }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("Όλα") }
    var themeName by remember { mutableStateOf(prefs.getString("theme", "Sky Blue") ?: "Sky Blue") }
    var showSettings by remember { mutableStateOf(false) }
    var showChangePin by remember { mutableStateOf(false) }
    var oldPin by remember { mutableStateOf("") }
    var newPin by remember { mutableStateOf("") }
    var confirmNewPin by remember { mutableStateOf("") }
    var showAdd by remember { mutableStateOf(false) }
    var showManage by remember { mutableStateOf(false) }
    var showEditCollection by remember { mutableStateOf(false) }
    var returnToManageAfterEdit by remember { mutableStateOf(false) }
    var collectionOld by remember { mutableStateOf("") }
    var collectionNew by remember { mutableStateOf("") }
    var collectionIsFolder by remember { mutableStateOf(true) }
    var folderManagerPath by remember { mutableStateOf("") }
    var folderBrowsePath by remember { mutableStateOf("") }
    var folderNameInput by remember { mutableStateOf("") }
    var showRestoreConfirm by remember { mutableStateOf(false) }
    var showRename by remember { mutableStateOf(false) }
    var showSync by remember { mutableStateOf(false) }
    var showSyncReceiveConfirm by remember { mutableStateOf(false) }
    var selectedItem by remember { mutableStateOf<ArchiveItem?>(null) }
    var title by remember { mutableStateOf("") }
    var category by remember { mutableStateOf("Άλλα") }
    var folder by remember { mutableStateOf("Προσωπικά") }
    var newName by remember { mutableStateOf("") }
    var renameTitle by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var syncIp by remember { mutableStateOf("") }
    var syncBusy by remember { mutableStateOf(false) }
    var syncServer by remember { mutableStateOf<ServerSocket?>(null) }
    var pendingCameraImages by remember { mutableStateOf(mutableListOf<String>()) }
    var showScanFinish by remember { mutableStateOf(false) }

    val tones = linkedMapOf(
        "Sky Blue" to Color(0xFFDCEAF7), "Lavender" to Color(0xFFE7DFF2),
        "Mint Green" to Color(0xFFDDEDE3), "Peach" to Color(0xFFF6E5D9),
        "Vanilla" to Color(0xFFF4EBCB), "Rose" to Color(0xFFF1DFE5)
    )
    val accent = tones[themeName] ?: tones.getValue("Sky Blue")

    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && title.isNotBlank()) {
            runCatching {
                val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
                val ext = when {
                    mime == "application/pdf" -> "pdf"
                    mime.startsWith("image/") -> if (mime.contains("png")) "png" else "jpg"
                    else -> "bin"
                }
                val name = "doc_${UUID.randomUUID()}.$ext"
                val target = File(documentsDir(context), name)
                context.contentResolver.openInputStream(uri)!!.use { input -> target.outputStream().use { input.copyTo(it) } }
                state.items.add(ArchiveItem(UUID.randomUUID().toString(), title.trim(), name, category, folder))
                saveState(context, state); state = loadState(context); title = ""
                notice = "Το έγγραφο αποθηκεύτηκε."
            }.onFailure { notice = "Δεν ήταν δυνατή η εισαγωγή του αρχείου." }
        } else if (uri != null) notice = "Ο τίτλος είναι υποχρεωτικός."
    }
    val backupCreator = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) runCatching {
            context.contentResolver.openOutputStream(uri)!!.use { createBackup(context, it) }
            notice = "Το πλήρες αντίγραφο ασφαλείας δημιουργήθηκε."
        }.onFailure { notice = "Αποτυχία δημιουργίας αντιγράφου." }
    }
    val backupPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            context.contentResolver.openInputStream(uri)?.use { restoreBackup(context, it) }
            state = loadState(context)
            themeName = prefs.getString("theme", "Sky Blue") ?: "Sky Blue"
            notice = "Η επαναφορά ολοκληρώθηκε."
        }
    }
    val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicturePreview()) { bitmap ->
        if (bitmap != null) runCatching {
            val name = "scan_${UUID.randomUUID()}.jpg"
            File(documentsDir(context), name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            pendingCameraImages.add(name)
            showScanFinish = true
            notice = "Η σελίδα προστέθηκε στη σάρωση."
        }.onFailure { notice = "Αποτυχία αποθήκευσης φωτογραφίας." }
    }

    if (!unlocked) {
        Surface(Modifier.fillMaxSize(), color = accent) {
            Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Default.FolderCopy, null, tint = Color(0xFF526D86), modifier = Modifier.size(76.dp))
                Text("ΤΟ ΑΡΧΕΙΟ ΜΟΥ", fontSize = 26.sp, color = Color(0xFF34516D))
                Spacer(Modifier.height(18.dp))
                Text(if (creatingPin) "Δημιουργία προσωπικού PIN" else "Εισαγωγή PIN")
                OutlinedTextField(pinInput, { pinInput = it.filter(Char::isDigit).take(8) }, label = { Text("PIN") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                if (creatingPin) OutlinedTextField(pinConfirm, { pinConfirm = it.filter(Char::isDigit).take(8) }, label = { Text("Επιβεβαίωση PIN") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                Button(onClick = {
                    if (creatingPin && pinInput.length >= 4 && pinInput == pinConfirm) {
                        prefs.edit().putString("pin_hash", hashPin(pinInput)).apply(); unlocked = true
                        pinInput = ""; pinConfirm = ""
                    } else if (!creatingPin && hashPin(pinInput) == prefs.getString("pin_hash", "")) {
                        unlocked = true; pinInput = ""
                    } else notice = if (creatingPin) "Τα PIN πρέπει να ταιριάζουν και να έχουν 4–8 ψηφία." else "Λανθασμένο PIN."
                }) { Text(if (creatingPin) "Αποθήκευση PIN" else "Ξεκλείδωμα") }
                if (notice.isNotBlank()) Text(notice)
            }
        }
        return
    }

    Scaffold(
        containerColor = accent.copy(alpha = 0.28f),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = { TopAppBar(title = { Text("ΤΟ ΑΡΧΕΙΟ ΜΟΥ") }, actions = {
            IconButton(onClick = { showManage = true }) { Icon(Icons.Default.FolderOpen, "Διαχείριση") }
            IconButton(onClick = { showSettings = true }) { Icon(Icons.Default.Settings, "Ρυθμίσεις") }
        }) },
        floatingActionButton = { FloatingActionButton(onClick = { showAdd = true }, containerColor = accent) { Icon(Icons.Default.Add, "Προσθήκη") } }
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                HomeTile("Έγγραφα", Icons.Default.Description, Modifier.weight(1f), accent) { filter = "Όλα" }
                HomeTile("Φάκελοι", Icons.Default.Folder, Modifier.weight(1f), accent) { folderBrowsePath = ""; filter = "Φάκελοι" }
            }
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), placeholder = { Text("Αναζήτηση τίτλου εγγράφου…") }, leadingIcon = { Icon(Icons.Default.Search, null) }, singleLine = true)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { filter = "Όλα" }) { Text("Όλα") }
                TextButton(onClick = { folderBrowsePath = ""; filter = "Φάκελοι" }) { Text("Φάκελοι") }
                TextButton(onClick = { filter = "Κατηγορίες" }) { Text("Κατηγορίες") }
            }
            val activeFilter = if (query.isNotBlank()) "Όλα" else filter
            when (activeFilter) {
                "Φάκελοι" -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (folderBrowsePath.isNotBlank()) {
                            TextButton(onClick = {
                                folderBrowsePath = folderBrowsePath.substringBeforeLast('/', "")
                            }) {
                                Icon(Icons.Default.ArrowBack, contentDescription = null)
                                Text("Πίσω")
                            }
                        }
                        Text(
                            if (folderBrowsePath.isBlank()) "Κεντρικοί φάκελοι"
                            else folderBrowsePath.replace("/", "  ›  "),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { showManage = true }) { Text("Διαχείριση") }
                    }
                    val visibleFolders = state.folders
                        .filter { it.substringBeforeLast('/', "") == folderBrowsePath }
                        .sortedBy { it.substringAfterLast('/') }
                    val visibleDocuments = state.items
                        .filter { it.folder == folderBrowsePath && it.title.contains(query.trim(), ignoreCase = true) }
                        .sortedByDescending { it.createdAt }

                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(visibleFolders, key = { "folder:$it" }) { folderPath ->
                            ListItem(
                                headlineContent = { Text(folderPath.substringAfterLast('/')) },
                                supportingContent = {
                                    val childCount = state.folders.count {
                                        it.substringBeforeLast('/', "") == folderPath
                                    }
                                    val documentCount = state.items.count { it.folder == folderPath }
                                    Text("$childCount υποφάκελοι · $documentCount έγγραφα")
                                },
                                leadingContent = { Icon(Icons.Default.Folder, null) },
                                trailingContent = {
                                    IconButton(onClick = {
                                        runCatching {
                                            val archive = createFolderArchive(context, folderPath)
                                            shareArchiveFile(context, archive, "Αποστολή φακέλου")
                                        }.onFailure { notice = it.message ?: "Αποτυχία αποστολής φακέλου." }
                                    }) { Icon(Icons.Default.Share, contentDescription = "Αποστολή φακέλου") }
                                },
                                modifier = Modifier.clickable { folderBrowsePath = folderPath }
                            )
                        }
                        items(visibleDocuments, key = { "document:${it.id}" }) { item ->
                            Card(
                                Modifier.fillMaxWidth().clickable {
                                    runCatching {
                                        val file = File(documentsDir(context), item.fileName)
                                        val uri = FileProvider.getUriForFile(context, "gr.stvklolis.toarxeiomou.fileprovider", file)
                                        val mime = if (item.fileName.endsWith(".pdf")) "application/pdf" else "image/*"
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW)
                                                .setDataAndType(uri, mime)
                                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        )
                                    }.onFailure { notice = "Δεν βρέθηκε εφαρμογή για το άνοιγμα αυτού του αρχείου." }
                                }
                            ) {
                                Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        if (item.fileName.endsWith(".pdf")) Icons.Default.PictureAsPdf else Icons.Default.Image,
                                        null,
                                        tint = Color(0xFF657D95),
                                        modifier = Modifier.size(30.dp)
                                    )
                                    Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                        Text(item.title)
                                        Text(item.category, style = MaterialTheme.typography.bodySmall)
                                    }
                                    IconButton(onClick = {
                                        runCatching {
                                            shareArchiveFile(context, File(documentsDir(context), item.fileName), "Αποστολή εγγράφου")
                                        }.onFailure { notice = it.message ?: "Αποτυχία αποστολής εγγράφου." }
                                    }) { Icon(Icons.Default.Share, "Αποστολή") }
                                    IconButton(onClick = {
                                        runCatching {
                                            printArchiveFile(context, File(documentsDir(context), item.fileName))
                                        }.onFailure { notice = it.message ?: "Αποτυχία εκτύπωσης." }
                                    }) { Icon(Icons.Default.Print, "Εκτύπωση") }
                                    IconButton(onClick = {
                                        selectedItem = item
                                        renameTitle = item.title
                                        showRename = true
                                    }) { Icon(Icons.Default.Edit, "Επεξεργασία") }
                                    IconButton(onClick = {
                                        File(documentsDir(context), item.fileName).delete()
                                        state.items.removeAll { it.id == item.id }
                                        saveState(context, state)
                                        state = loadState(context)
                                        notice = "Το έγγραφο διαγράφηκε."
                                    }) { Icon(Icons.Default.Delete, "Διαγραφή") }
                                }
                            }
                        }
                        if (visibleFolders.isEmpty() && visibleDocuments.isEmpty()) {
                            item { Text("Δεν υπάρχουν υποφάκελοι ή έγγραφα εδώ.") }
                        }
                    }
                }
                "Κατηγορίες" -> {
                    Text("Κατηγορίες", style = MaterialTheme.typography.titleMedium)
                    LazyColumn {
                        items(state.categories.toList()) { c ->
                            ListItem(
                                headlineContent = { Text(c) },
                                supportingContent = { Text("${state.items.count { it.category == c }} έγγραφα") },
                                leadingContent = { Icon(Icons.Default.Label, null) },
                                modifier = Modifier.clickable { filter = "category:$c" },
                                trailingContent = {
                                    IconButton(onClick = {
                                        collectionOld = c
                                        collectionNew = c
                                        collectionIsFolder = false
                                        returnToManageAfterEdit = false
                                        showEditCollection = true
                                    }) {
                                        Icon(Icons.Default.Edit, contentDescription = "Επεξεργασία κατηγορίας")
                                    }
                                }
                            )
                        }
                    }
                }
                else -> {
                    Text("Τα έγγραφά μου", style = MaterialTheme.typography.titleMedium)
                    val shown = state.items.filter {
                        it.title.contains(query.trim(), ignoreCase = true) &&
                            (!activeFilter.startsWith("folder:") || it.folder == activeFilter.removePrefix("folder:")) &&
                            (!activeFilter.startsWith("category:") || it.category == activeFilter.removePrefix("category:"))
                    }.sortedByDescending { it.createdAt }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(shown, key = { it.id }) { item ->
                            Card(Modifier.fillMaxWidth().clickable {
                                runCatching {
                                    val file = File(documentsDir(context), item.fileName)
                                    val uri = FileProvider.getUriForFile(context, "gr.stvklolis.toarxeiomou.fileprovider", file)
                                    val mime = if (item.fileName.endsWith(".pdf")) "application/pdf" else "image/*"
                                    context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                                }.onFailure { notice = "Δεν βρέθηκε εφαρμογή για το άνοιγμα αυτού του αρχείου." }
                            }) {
                                Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(if (item.fileName.endsWith(".pdf")) Icons.Default.PictureAsPdf else Icons.Default.Image, null, tint = Color(0xFF657D95), modifier = Modifier.size(30.dp))
                                    Column(Modifier.weight(1f).padding(start = 10.dp)) {
                                        Text(item.title)
                                        Text("${item.category} • ${item.folder}", style = MaterialTheme.typography.bodySmall)
                                    }
                                    IconButton(onClick = { selectedItem = item; renameTitle = item.title; showRename = true }) { Icon(Icons.Default.Edit, "Επεξεργασία") }
                                    IconButton(onClick = { File(documentsDir(context), item.fileName).delete(); state.items.removeAll { it.id == item.id }; saveState(context, state); state = loadState(context); notice = "Το έγγραφο διαγράφηκε." }) { Icon(Icons.Default.Delete, "Διαγραφή") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAdd) AlertDialog(
        onDismissRequest = { showAdd = false },
        title = { Text("Προσθήκη εγγράφου") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(title, { title = it }, label = { Text("Τίτλος εγγράφου *") }, singleLine = true)
                Text("Κατηγορία")
                state.categories.forEach { TextButton(onClick = { category = it }) { Text(if (category == it) "✓ $it" else it) } }
                Text("Φάκελος")
                state.folders.forEach { TextButton(onClick = { folder = it }) { Text(if (folder == it) "✓ ${it.replace("/", "  ›  ")}" else it.replace("/", "  ›  ")) } }
            }
        },
        confirmButton = { TextButton(onClick = { if (title.isNotBlank()) { showAdd = false; importPicker.launch(arrayOf("application/pdf", "image/*")) } else notice = "Ο τίτλος είναι υποχρεωτικός." }) { Text("Από αρχεία") } },
        dismissButton = { TextButton(onClick = { if (title.isNotBlank()) { showAdd = false; camera.launch(null) } else notice = "Συμπλήρωσε πρώτα τίτλο." }) { Text("Κάμερα") } }
    )

    if (showScanFinish) AlertDialog(
        onDismissRequest = { showScanFinish = false },
        title = { Text("Σάρωση εγγράφου") },
        text = { Text("Έχουν φωτογραφηθεί ${pendingCameraImages.size} σελίδες. Μπορείς να προσθέσεις άλλη σελίδα ή να δημιουργήσεις ένα ενιαίο PDF.") },
        confirmButton = { TextButton(onClick = { camera.launch(null) }) { Text("Προσθήκη σελίδας") } },
        dismissButton = { TextButton(onClick = {
            runCatching {
                val pdf = PdfDocument()
                pendingCameraImages.forEachIndexed { index, name ->
                    val bitmap = BitmapFactory.decodeFile(File(documentsDir(context), name).absolutePath)
                    val page = pdf.startPage(PdfDocument.PageInfo.Builder(595, 842, index + 1).create())
                    val scaled = Bitmap.createScaledBitmap(bitmap, 555, (bitmap.height * 555f / bitmap.width).toInt().coerceAtMost(790), true)
                    page.canvas.drawBitmap(scaled, 20f, 20f, null)
                    pdf.finishPage(page); bitmap.recycle(); scaled.recycle()
                }
                val pdfName = "scan_${UUID.randomUUID()}.pdf"
                File(documentsDir(context), pdfName).outputStream().use { pdf.writeTo(it) }; pdf.close()
                state.items.add(ArchiveItem(UUID.randomUUID().toString(), if (title.isBlank()) "Σαρωμένο έγγραφο" else title, pdfName, category, folder))
                pendingCameraImages.forEach { File(documentsDir(context), it).delete() }; pendingCameraImages.clear()
                saveState(context, state); state = loadState(context); title = ""
                notice = "Το PDF δημιουργήθηκε."
            }.onFailure { notice = "Αποτυχία δημιουργίας PDF." }
            showScanFinish = false
        }) { Text("Ολοκλήρωση PDF") } }
    )

    if (showRename && selectedItem != null) AlertDialog(
        onDismissRequest = { showRename = false },
        title = { Text("Επεξεργασία εγγράφου") },
        text = {
            Column {
                OutlinedTextField(renameTitle, { renameTitle = it }, label = { Text("Τίτλος") })
                Text("Κατηγορία")
                state.categories.forEach { TextButton(onClick = { selectedItem!!.category = it }) { Text(it) } }
                Text("Φάκελος")
                state.folders.forEach { TextButton(onClick = { selectedItem!!.folder = it }) { Text(it.replace("/", "  ›  ")) } }
            }
        },
        confirmButton = { TextButton(onClick = { if (renameTitle.isNotBlank()) selectedItem!!.title = renameTitle.trim(); saveState(context, state); state = loadState(context); showRename = false }) { Text("Αποθήκευση") } },
        dismissButton = { TextButton(onClick = { showRename = false }) { Text("Άκυρο") } }
    )

    if (showManage) AlertDialog(
        onDismissRequest = { showManage = false; folderManagerPath = ""; folderNameInput = ""; newName = "" },
        title = { Text("Φάκελοι και κατηγορίες") },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 540.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("ΦΑΚΕΛΟΙ", style = MaterialTheme.typography.titleSmall)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (folderManagerPath.isNotBlank()) TextButton(onClick = { folderManagerPath = folderManagerPath.substringBeforeLast('/', "") }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = null); Text("Πίσω")
                    }
                    Text(if (folderManagerPath.isBlank()) "Κεντρικοί φάκελοι" else folderManagerPath.replace("/", "  ›  "))
                }
                val childFolders = state.folders.filter { it.substringBeforeLast('/', "") == folderManagerPath }.sortedBy { it.substringAfterLast('/') }
                childFolders.forEach { child ->
                    Row(Modifier.fillMaxWidth().background(accent.copy(alpha = 0.32f), RoundedCornerShape(12.dp)).padding(start = 10.dp, end = 2.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).clickable { folderManagerPath = child }.padding(vertical = 8.dp)) {
                            Text(child.substringAfterLast('/')); Text("Άνοιγμα υποφακέλων", style = MaterialTheme.typography.bodySmall)
                        }
                        IconButton(onClick = { collectionOld = child; collectionNew = child.substringAfterLast('/'); collectionIsFolder = true; showEditCollection = true; showManage = false }) {
                            Icon(Icons.Default.Edit, contentDescription = "Επεξεργασία")
                        }
                        IconButton(onClick = {
                            val parent = child.substringBeforeLast('/', "")
                            val destination = if (parent.isBlank()) "Προσωπικά" else parent
                            state.items.filter { it.folder == child || it.folder.startsWith("$child/") }.forEach { it.folder = destination }
                            state.folders.removeAll { it == child || it.startsWith("$child/") }
                            saveState(context, state); state = loadState(context); notice = "Ο φάκελος διαγράφηκε."
                        }) { Icon(Icons.Default.Delete, contentDescription = "Διαγραφή") }
                    }
                }
                OutlinedTextField(folderNameInput, { folderNameInput = it }, Modifier.fillMaxWidth(),
                    label = { Text(if (folderManagerPath.isBlank()) "Όνομα νέου φακέλου" else "Όνομα νέου υποφακέλου") }, singleLine = true,
                    leadingIcon = { Icon(Icons.Default.CreateNewFolder, contentDescription = null) })
                Button(onClick = {
                    val clean = folderNameInput.trim()
                    val newPath = if (folderManagerPath.isBlank()) clean else "$folderManagerPath/$clean"
                    if ('/' !in clean && newPath !in state.folders) {
                        state.folders.add(newPath); saveState(context, state); state = loadState(context)
                        folderNameInput = ""; notice = "Ο φάκελος δημιουργήθηκε."
                    } else notice = "Υπάρχει ήδη φάκελος με αυτό το όνομα."
                }, modifier = Modifier.fillMaxWidth(), enabled = folderNameInput.trim().isNotEmpty()) { Text(if (folderManagerPath.isBlank()) "＋ Δημιουργία φακέλου" else "＋ Δημιουργία υποφακέλου") }
                Divider()
                Text("ΚΑΤΗΓΟΡΙΕΣ", style = MaterialTheme.typography.titleSmall)
                state.categories.toList().forEach { categoryName ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(categoryName, Modifier.weight(1f))
                        IconButton(onClick = { collectionOld = categoryName; collectionNew = categoryName; collectionIsFolder = false; returnToManageAfterEdit = true; showEditCollection = true; showManage = false }) {
                            Icon(Icons.Default.Edit, contentDescription = "Επεξεργασία")
                        }
                        IconButton(onClick = {
                            state.categories.remove(categoryName)
                            state.items.filter { it.category == categoryName }.forEach { it.category = "Άλλα" }
                            saveState(context, state); state = loadState(context); notice = "Η κατηγορία διαγράφηκε."
                        }) { Icon(Icons.Default.Delete, contentDescription = "Διαγραφή") }
                    }
                }
                OutlinedTextField(newName, { newName = it }, Modifier.fillMaxWidth(), label = { Text("Όνομα νέας κατηγορίας") }, singleLine = true,
                    leadingIcon = { Icon(Icons.Default.Label, contentDescription = null) })
                Button(onClick = {
                    val clean = newName.trim()
                    if (clean !in state.categories) {
                        state.categories.add(clean); saveState(context, state); state = loadState(context)
                        newName = ""; notice = "Η κατηγορία δημιουργήθηκε."
                    } else notice = "Η κατηγορία υπάρχει ήδη."
                }, modifier = Modifier.fillMaxWidth(), enabled = newName.trim().isNotEmpty()) { Text("＋ Δημιουργία κατηγορίας") }
            }
        },
        confirmButton = { TextButton(onClick = { showManage = false; folderManagerPath = ""; folderNameInput = ""; newName = "" }) { Text("Τέλος") } }
    )

    if (showEditCollection) AlertDialog(
        onDismissRequest = { showEditCollection = false; showManage = returnToManageAfterEdit },
        title = { Text(if (collectionIsFolder) "Μετονομασία φακέλου" else "Επεξεργασία κατηγορίας") },
        text = {
            OutlinedTextField(
                value = collectionNew,
                onValueChange = { collectionNew = it },
                label = { Text(if (collectionIsFolder) "Νέο όνομα φακέλου" else "Νέο όνομα κατηγορίας") },
                singleLine = true
            )
        },
        confirmButton = {
            TextButton(onClick = {
                val clean = collectionNew.trim()
                var canSave = clean.isNotBlank() && (!collectionIsFolder || '/' !in clean)
                if (canSave && collectionIsFolder) {
                    val parent = collectionOld.substringBeforeLast('/', "")
                    val newPath = if (parent.isBlank()) clean else "$parent/$clean"
                    canSave = newPath == collectionOld || newPath !in state.folders
                    if (canSave) {
                        state.folders.replaceAll { path ->
                            if (path == collectionOld) newPath
                            else if (path.startsWith("$collectionOld/")) newPath + path.removePrefix(collectionOld)
                            else path
                        }
                        state.items.filter { it.folder == collectionOld || it.folder.startsWith("$collectionOld/") }.forEach { item ->
                            item.folder = if (item.folder == collectionOld) newPath else newPath + item.folder.removePrefix(collectionOld)
                        }
                        if (folderManagerPath == collectionOld || folderManagerPath.startsWith("$collectionOld/")) {
                            folderManagerPath = newPath + folderManagerPath.removePrefix(collectionOld)
                        }
                    } else {
                        notice = "Υπάρχει ήδη φάκελος με αυτό το όνομα."
                    }
                } else if (canSave) {
                    val index = state.categories.indexOf(collectionOld)
                    val duplicateExists = state.categories.any { it != collectionOld && it.equals(clean, ignoreCase = true) }
                    canSave = index >= 0 && !duplicateExists
                    if (canSave) {
                        state.categories[index] = clean
                        state.items.filter { it.category == collectionOld }.forEach { it.category = clean }
                    } else {
                        notice = if (duplicateExists) "Υπάρχει ήδη κατηγορία με αυτό το όνομα." else "Η κατηγορία δεν βρέθηκε."
                    }
                } else {
                    notice = "Το όνομα δεν είναι έγκυρο."
                }

                if (canSave) {
                    saveState(context, state)
                    state = loadState(context)
                    notice = if (collectionIsFolder) "Ο φάκελος ενημερώθηκε." else "Η κατηγορία ενημερώθηκε."
                    showEditCollection = false
                    showManage = returnToManageAfterEdit
                }
            }) { Text("Αποθήκευση") }
        },
        dismissButton = { TextButton(onClick = { showEditCollection = false; showManage = returnToManageAfterEdit }) { Text("Άκυρο") } }
    )

    if (showSettings) AlertDialog(
        onDismissRequest = { showSettings = false },
        title = { Text("Ρυθμίσεις") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Pastel χρώματα", style = MaterialTheme.typography.titleSmall)
                tones.forEach { (name, _) -> TextButton(onClick = { themeName = name; prefs.edit().putString("theme", name).apply() }) { Text(if (themeName == name) "✓ $name" else name) } }
                Divider()
                TextButton(onClick = { backupCreator.launch("ToArxeioMou-Backup.zip") }) { Text("Δημιουργία πλήρους Backup") }
                TextButton(onClick = { showRestoreConfirm = true }) { Text("Επαναφορά Backup") }
                TextButton(onClick = { showSync = true; showSettings = false }) { Text("Συγχρονισμός μέσω Wi-Fi") }
                TextButton(onClick = { showChangePin = true }) { Text("Αλλαγή PIN") }
                TextButton(onClick = { unlocked = false; creatingPin = false; showSettings = false }) { Text("Κλείδωμα εφαρμογής") }
            }
        },
        confirmButton = { TextButton(onClick = { showSettings = false }) { Text("Κλείσιμο") } }
    )


    if (showChangePin) AlertDialog(
        onDismissRequest = { showChangePin = false; oldPin = ""; newPin = ""; confirmNewPin = "" },
        title = { Text("Αλλαγή PIN") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(oldPin, { oldPin = it.filter(Char::isDigit).take(8) }, label = { Text("Τωρινό PIN") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                OutlinedTextField(newPin, { newPin = it.filter(Char::isDigit).take(8) }, label = { Text("Νέο PIN") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                OutlinedTextField(confirmNewPin, { confirmNewPin = it.filter(Char::isDigit).take(8) }, label = { Text("Επιβεβαίωση νέου PIN") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (hashPin(oldPin) == prefs.getString("pin_hash", "") && newPin.length >= 4 && newPin == confirmNewPin) {
                    prefs.edit().putString("pin_hash", hashPin(newPin)).apply()
                    notice = "Το PIN άλλαξε."
                    showChangePin = false
                    oldPin = ""; newPin = ""; confirmNewPin = ""
                } else notice = "Έλεγξε το τωρινό PIN και τα δύο νέα PIN."
            }) { Text("Αποθήκευση") }
        },
        dismissButton = { TextButton(onClick = { showChangePin = false }) { Text("Άκυρο") } }
    )

    if (showRestoreConfirm) AlertDialog(
        onDismissRequest = { showRestoreConfirm = false },
        title = { Text("Επαναφορά αντιγράφου") },
        text = { Text("Η επαναφορά θα αντικαταστήσει τα υπάρχοντα έγγραφα και τις ρυθμίσεις. Θέλεις να διατηρήσεις τα σημερινά δεδομένα;") },
        confirmButton = {
            TextButton(onClick = { showRestoreConfirm = false; showSettings = false; backupPicker.launch(arrayOf("application/zip", "application/octet-stream")) }) {
                Text("Αντικατάσταση")
            }
        },
        dismissButton = {
            TextButton(onClick = { showRestoreConfirm = false }) { Text("Διατήρηση τωρινών") }
        }
    )

    if (showSyncReceiveConfirm) AlertDialog(
        onDismissRequest = { showSyncReceiveConfirm = false },
        title = { Text("Επιβεβαίωση συγχρονισμού") },
        text = { Text("Τα έγγραφα και οι φάκελοι αυτής της συσκευής θα αντικατασταθούν από τα δεδομένα της άλλης συσκευής. Συνέχεια;") },
        confirmButton = {
            TextButton(onClick = {
                showSyncReceiveConfirm = false
                syncBusy = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            val server = ServerSocket(PORT)
                            syncServer = server
                            val socket = server.accept()
                            socket.getInputStream().use { input ->
                                val temp = File(context.cacheDir, "incoming_backup.zip")
                                temp.outputStream().use { input.copyTo(it) }
                                temp.inputStream().use { restoreBackup(context, it) }
                            }
                            socket.close()
                            server.close()
                        }
                        state = loadState(context)
                        notice = "Ο συγχρονισμός ολοκληρώθηκε."
                    } catch (_: Exception) {
                        notice = "Δεν ολοκληρώθηκε η λήψη. Έλεγξε το Wi-Fi."
                    } finally {
                        syncBusy = false
                        syncServer = null
                    }
                }
            }) { Text("Συνέχεια") }
        },
        dismissButton = { TextButton(onClick = { showSyncReceiveConfirm = false }) { Text("Ακύρωση") } }
    )

    if (showSync) AlertDialog(
        onDismissRequest = { syncServer?.close(); syncServer = null; showSync = false },
        title = { Text("Συγχρονισμός μέσω Wi-Fi") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Σύνδεσε τις δύο συσκευές στο ίδιο Wi-Fi. Ο συγχρονισμός μεταφέρει πλήρες αρχείο Backup.")
                Text("IP αυτής της συσκευής: ${localWifiAddress(context)}")
                OutlinedTextField(syncIp, { syncIp = it }, label = { Text("IP συσκευής αποστολής") }, singleLine = true)
                TextButton(enabled = !syncBusy, onClick = { showSyncReceiveConfirm = true }) {
                    Text(if (syncBusy) "Αναμονή σύνδεσης…" else "Λήψη από άλλη συσκευή")
                }
                TextButton(enabled = !syncBusy && syncIp.isNotBlank(), onClick = {
                    syncBusy = true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                val socket = Socket(syncIp.trim(), PORT)
                                createBackup(context, socket.getOutputStream())
                                socket.close()
                            }
                            notice = "Το αρχείο στάλθηκε επιτυχώς."
                        } catch (_: Exception) { notice = "Αποτυχία αποστολής. Έλεγξε IP και Wi-Fi." }
                        finally { syncBusy = false }
                    }
                }) { Text("Αποστολή σε αυτή την IP") }
            }
        },
        confirmButton = { TextButton(onClick = { syncServer?.close(); syncServer = null; showSync = false }) { Text("Κλείσιμο") } }
    )

    LaunchedEffect(notice) {
        if (notice.isNotBlank()) {
            snackbarHostState.showSnackbar(notice)
            notice = ""
        }
    }
}

@Composable
private fun HomeTile(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, modifier: Modifier, color: Color, click: () -> Unit) {
    Card(modifier.clickable(onClick = click), colors = CardDefaults.cardColors(containerColor = color), shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(icon, null, modifier = Modifier.size(28.dp))
            Text(label, fontSize = 12.sp)
        }
    }
}
