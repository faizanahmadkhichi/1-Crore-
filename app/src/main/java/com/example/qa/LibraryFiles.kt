package com.example.qa

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.room.withTransaction
import com.example.MainActivity
import com.example.R
import com.example.announcements.isValidHttpUrlWithHost
import com.example.data.local.AppDatabase
import com.example.data.local.LocalQaEntity
import com.example.safeGetInt
import com.example.safeGetString
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Locale
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

// Files system (owner order 25 Dec 2026, approved plan):
// Ask popup ki khaali jagah mein saari data files ki list aati hai.
// List server manifest ("library" array) se aati hai, is liye future
// file bina app update show ho jati hai. Download SIRF user ke
// dabane par hota hai (purana auto-download Ask/books ke liye band);
// progress wahiin chalta hai; complete hotay hi us file ke
// sawalat/jawabat Ask search mein aa jate hain (local_qa rows,
// id prefix "lib:<fileId>:" — starter/durood rows se kabhi takraav
// nahi, aur starter import in rows ko preserve karta hai).
//
// Har file ka version hai. Ghalti fix ya mazeed add = server par
// naya version + ek chhota delta file (sirf badlay hue sawalat +
// hataye gaye ids). Update mein sirf delta download hota hai,
// poori file nahi. Delta na mile (purana version jump) to poori
// file download hoti hai. Har cheez SHA-256 + size + count se
// verify hoti hai aur Room transaction mein lagti hai — download
// ya update beech mein ruk jaye to purana version waisa hi chalta
// rehta hai. Bari ghalti par file "important" mark ho sakti hai:
// notification + Ask popup mein wazeh message.
//
// Nayi file/update par notification aata hai (ek version par ek
// dafa). Check app khulne par (LocalDataSync.syncNow) aur 30-minute
// periodic worker se hota hai. Durood Collection/Qasida is system
// se alag app file ke andar hi rehte hain (owner order).
object LibraryFiles {
    private const val TAG = "LibraryFiles"
    private const val PREFS = "one_crore_library_files"
    private const val CHANNEL_ID = "library_files"
    private const val MAX_FILE_BYTES = 16 * 1024 * 1024
    private const val MAX_MANIFEST_BYTES = 512 * 1024
    private const val MAX_DECOMPRESSED_BYTES = 96 * 1024 * 1024
    const val STARTER_ID = "starter"
    const val ID_PREFIX = "lib:"
    const val MAX_PARALLEL_DOWNLOADS = 2

    data class LibraryFile(
        val id: String,
        val title: String,
        val description: String,
        val version: Int,
        val bytes: Int,
        val sha256: String,
        val url: String,
        val entries: Int,
        val important: Boolean = false,
        val bundled: Boolean = false,
        val deltaFromVersion: Int = 0,
        val deltaUrl: String = "",
        val deltaBytes: Int = 0,
        val deltaSha256: String = ""
    )

    enum class FileState {
        NOT_DOWNLOADED, DOWNLOADED, UPDATE_AVAILABLE, DOWNLOADING, QUEUED, ERROR
    }

    // Owner order 26 Dec 2026: ek waqt mein 2 files parallel
    // download hon; teesri/chothi queue mein lagein aur jaisay hi
    // ek complete/fail ho, agli khud auto start ho jaye — user ko
    // dobara dabana na paray, chup chaap ignore kabhi nahi.
    internal class DownloadGate(private val maxParallel: Int = MAX_PARALLEL_DOWNLOADS) {
        enum class Admission { STARTED, QUEUED, ALREADY }

        private val active = mutableSetOf<String>()
        private val queue = ArrayDeque<String>()

        @Synchronized
        fun admit(fileId: String): Admission = when {
            fileId in active || fileId in queue -> Admission.ALREADY
            active.size < maxParallel -> {
                active += fileId
                Admission.STARTED
            }
            else -> {
                queue.addLast(fileId)
                Admission.QUEUED
            }
        }

        // Ek download khatam (complete ya fail): jagah khaali ho to
        // queue ki pehli file ko active karke us ka id wapas karo —
        // caller usay foran auto start karay. Warna null.
        @Synchronized
        fun finish(fileId: String): String? {
            // Fix #4: jo active hi nahi (double finish / ajnabi id)
            // woh queue se agli file nahi nikaal sakta — warna slot
            // ginti bigadti aur queued file gum ho sakti thi.
            if (!active.remove(fileId)) return null
            if (active.size >= maxParallel) return null
            val next = queue.pollFirst() ?: return null
            active += next
            return next
        }

        @Synchronized
        fun activeCount(): Int = active.size

        @Synchronized
        fun queuedIds(): List<String> = queue.toList()
    }

    data class FileRow(
        val file: LibraryFile,
        val installedVersion: Int,
        val state: FileState,
        val isNew: Boolean = false,
        val progressPercent: Int = 0,
        val progressBytesDone: Long = 0L,
        val progressBytesTotal: Long = 0L,
        val errorMessage: String? = null
    )

    private val _rows = MutableStateFlow<List<FileRow>>(emptyList())
    val rows: StateFlow<List<FileRow>> = _rows.asStateFlow()

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    // Important update jo abhi tak nahi liya gaya — Ask popup mein
    // wazeh message ke liye.
    private val _importantUpdate = MutableStateFlow<LibraryFile?>(null)
    val importantUpdate: StateFlow<LibraryFile?> = _importantUpdate.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = DownloadGate()
    // Queue mein lagi files ke pending kaam: jagah khaali hotay hi
    // yahin se auto start hotay hain.
    private val pendingDownloads = mutableMapOf<String, Pair<Context, LibraryFile>>()
    // Fix #4 (28 Dec 2026 trace): gate aur pendingDownloads do alag
    // locks par thay. Race: file queue mein admit hui, lekin pending
    // map mein likhne se pehle doosri download khatam ho gayi —
    // finish() ne queued id nikaal kar active kar diya, pending
    // lookup null aaya, file kabhi start na hui aur slot hamesha
    // ke liye phans gaya (restart tak Queued). Ab admit+pending aur
    // finish+pending-remove ek hi lock mein atomic hain.
    private val queueLock = Any()
    @Volatile private var lastFiles: List<LibraryFile> = emptyList()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal fun installedVersion(context: Context, fileId: String): Int =
        prefs(context).safeGetInt("installed_$fileId", 0)

    private fun rememberInstalled(context: Context, fileId: String, version: Int) {
        prefs(context).edit().putInt("installed_$fileId", version).apply()
    }

    internal fun rowState(file: LibraryFile, installed: Int): FileState = when {
        installed <= 0 -> FileState.NOT_DOWNLOADED
        installed >= file.version -> FileState.DOWNLOADED
        else -> FileState.UPDATE_AVAILABLE
    }

    // ---- Manifest parsing -------------------------------------------

    internal fun parseLibrary(manifestText: String): List<LibraryFile> {
        if (!LocalDataSync.jsonDepthAcceptable(manifestText)) return emptyList()
        val root = runCatching { JSONObject(manifestText) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<LibraryFile>()
        // Bundled starter hamesha list mein pehle: "Downloaded" jab
        // phone par wahi version ho, warna Update (manual download).
        val filesObj = root.optJSONObject("files")
        val starterObj = filesObj?.optJSONObject("starter")
        if (starterObj != null) {
            val version = LocalDataSync.exactManifestInt(root, "version", 0) ?: 0
            val entriesObj = starterObj.optJSONObject("entries")
            val qa = entriesObj?.let { LocalDataSync.exactManifestInt(it, "qa", 0) } ?: 0
            val notes = entriesObj?.let { LocalDataSync.exactManifestInt(it, "notes", 0) } ?: 0
            val books = entriesObj?.let { LocalDataSync.exactManifestInt(it, "books", 0) } ?: 0
            out += LibraryFile(
                id = STARTER_ID,
                title = "Books, Notes & Answers",
                description = "$qa sawalat/jawabat, $notes notes, $books books",
                version = version,
                bytes = LocalDataSync.exactManifestInt(starterObj, "bytes", 0) ?: 0,
                sha256 = starterObj.optString("sha256"),
                url = starterObj.optString("url"),
                entries = qa + notes + books,
                bundled = true
            )
        }
        val library = root.optJSONArray("library") ?: return out
        val seenIds = mutableSetOf(STARTER_ID)
        for (i in 0 until library.length()) {
            val obj = library.optJSONObject(i) ?: continue
            val file = parseLibraryFile(obj) ?: continue
            if (!seenIds.add(file.id)) continue
            out += file
        }
        return out
    }

    private val ID_PATTERN = Regex("[a-z0-9][a-z0-9_-]{0,63}")

    internal fun parseLibraryFile(obj: JSONObject): LibraryFile? {
        val id = obj.optString("id").trim().lowercase(Locale.ROOT)
        if (!ID_PATTERN.matches(id)) return null
        val title = obj.optString("title").trim().take(120)
        if (title.isEmpty()) return null
        val version = LocalDataSync.exactManifestInt(obj, "version", 0) ?: return null
        val bytes = LocalDataSync.exactManifestInt(obj, "bytes", 0) ?: return null
        val entries = LocalDataSync.exactManifestInt(obj, "entries", 0) ?: return null
        val url = obj.optString("url").trim()
        val sha = obj.optString("sha256").trim().lowercase(Locale.ROOT)
        if (version <= 0 || bytes <= 0 || bytes > MAX_FILE_BYTES || entries <= 0) return null
        if (!isValidHttpUrlWithHost(url)) return null
        if (!Regex("[0-9a-f]{64}").matches(sha)) return null
        val delta = obj.optJSONObject("delta")
        var deltaFrom = 0
        var deltaUrl = ""
        var deltaBytes = 0
        var deltaSha = ""
        if (delta != null) {
            val from = LocalDataSync.exactManifestInt(delta, "fromVersion", 0) ?: 0
            val dUrl = delta.optString("url").trim()
            val dBytes = LocalDataSync.exactManifestInt(delta, "bytes", 0) ?: 0
            val dSha = delta.optString("sha256").trim().lowercase(Locale.ROOT)
            if (from > 0 && from < version && dBytes > 0 && dBytes <= MAX_FILE_BYTES &&
                isValidHttpUrlWithHost(dUrl) && Regex("[0-9a-f]{64}").matches(dSha)
            ) {
                deltaFrom = from
                deltaUrl = dUrl
                deltaBytes = dBytes
                deltaSha = dSha
            }
        }
        return LibraryFile(
            id = id,
            title = title,
            description = obj.optString("description").trim().take(240),
            version = version,
            bytes = bytes,
            sha256 = sha,
            url = url,
            entries = entries,
            important = obj.optBoolean("important", false),
            deltaFromVersion = deltaFrom,
            deltaUrl = deltaUrl,
            deltaBytes = deltaBytes,
            deltaSha256 = deltaSha
        )
    }

    // ---- Bundled base (offline fresh install) -----------------------
    // Fix #2 (28 Dec 2026 trace): list sirf server manifest se banti
    // thi — net band + fresh install par httpGetText null, lastFiles
    // khaali, rows khaali; bundled starter ki "Downloaded" row bhi
    // nahi dikhti thi halanke data APK ke andar hai. Ab list ki
    // bunyaad bundled manifest (assets/local-data/manifest.json) hai,
    // server list us par merge hoti hai: server ki entry jeet-ti hai,
    // duplicate row kabhi nahi banti.
    @Volatile private var bundledCache: List<LibraryFile>? = null

    internal fun bundledFiles(context: Context): List<LibraryFile> {
        bundledCache?.let { return it }
        val text = runCatching {
            context.applicationContext.assets.open("local-data/manifest.json")
                .bufferedReader().use { it.readText() }
        }.getOrNull() ?: return emptyList()
        val files = parseLibrary(text)
        if (files.isNotEmpty()) bundledCache = files
        return files
    }

    internal fun mergeFiles(
        base: List<LibraryFile>,
        server: List<LibraryFile>
    ): List<LibraryFile> {
        if (server.isEmpty()) return base
        val serverIds = server.mapTo(mutableSetOf()) { it.id }
        val baseOnly = base.filter { it.id !in serverIds }
        // Bundled starter hamesha pehle, baqi server ki tartib mein.
        val starter = baseOnly.firstOrNull { it.id == STARTER_ID }
        return listOfNotNull(starter) + server +
            baseOnly.filter { it.id != STARTER_ID }
    }

    // ---- List refresh + notifications -------------------------------

    fun refreshList(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            _loading.value = true
            try {
                // Offline fresh install par bhi bundled starter row
                // foran dikhe — server ka intezaar nahi.
                val base = bundledFiles(appContext)
                if (base.isNotEmpty() && _rows.value.isEmpty()) {
                    publishRows(appContext, mergeFiles(base, lastFiles))
                }
                val text = httpGetText(LocalDataSync.MANIFEST_URL)
                if (text != null) {
                    val serverFiles = parseLibrary(text)
                    if (serverFiles.isNotEmpty()) {
                        val files = mergeFiles(base, serverFiles)
                        lastFiles = files
                        publishRows(appContext, files)
                        notifyNewOrUpdated(appContext, files)
                    }
                } else if (lastFiles.isNotEmpty()) {
                    publishRows(appContext, mergeFiles(base, lastFiles))
                } else if (base.isNotEmpty()) {
                    publishRows(appContext, base)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Library list refresh failed", e)
            } finally {
                _loading.value = false
            }
        }
    }

    // App khulne / periodic worker se: nayi file ya update ho to
    // notification (har version par sirf ek dafa). Pehli dafa
    // (naya install) purani files par notification nahi jata.
    fun checkAndNotify(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            try {
                val base = bundledFiles(appContext)
                val text = httpGetText(LocalDataSync.MANIFEST_URL)
                if (text == null) {
                    if (base.isNotEmpty() && _rows.value.isEmpty()) {
                        publishRows(appContext, mergeFiles(base, lastFiles))
                    }
                    return@launch
                }
                val serverFiles = parseLibrary(text)
                if (serverFiles.isEmpty()) return@launch
                val files = mergeFiles(base, serverFiles)
                lastFiles = files
                publishRows(appContext, files)
                notifyNewOrUpdated(appContext, files)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Library check failed", e)
            }
        }
    }

    private suspend fun publishRows(context: Context, files: List<LibraryFile>) {
        val db = AppDatabase.getInstance(context)
        // Bundled starter APK ke andar hai: fresh install par DB meta
        // abhi 0 ho sakta hai (import chal raha ho), phir bhi row
        // "Downloaded" hai, "Download" nahi. Downloaded naya version
        // (meta zyada) hamesha jeet-ta hai.
        val bundledStarterVersion = bundledFiles(context)
            .firstOrNull { it.id == STARTER_ID }?.version ?: 0
        val starterLocal = maxOf(
            db.localDataMetaDao().getMeta(LocalDataSync.KEY_STARTER)?.version ?: 0,
            bundledStarterVersion
        )
        val current = _rows.value.associateBy { it.file.id }
        _rows.value = files.map { file ->
            val installed = if (file.id == STARTER_ID) starterLocal
                else installedVersion(context, file.id)
            val prev = current[file.id]
            if (prev != null && (prev.state == FileState.DOWNLOADING ||
                    prev.state == FileState.QUEUED || prev.state == FileState.ERROR)
            ) {
                prev.copy(file = file, installedVersion = installed)
            } else {
                FileRow(
                    file = file,
                    installedVersion = installed,
                    state = rowState(file, installed),
                    isNew = installed <= 0 && file.id != STARTER_ID &&
                        prefs(context).safeGetInt("notified_${file.id}", 0) >= file.version &&
                        prefs(context).getBoolean("seen_once", false)
                )
            }
        }
        _importantUpdate.value = files.firstOrNull { file ->
            file.important && file.id != STARTER_ID &&
                installedVersion(context, file.id) in 1 until file.version
        }
    }

    private fun notifyNewOrUpdated(context: Context, files: List<LibraryFile>) {
        val p = prefs(context)
        val firstCheck = !p.getBoolean("seen_once", false)
        val editor = p.edit()
        for (file in files) {
            if (file.id == STARTER_ID) continue
            val notified = p.safeGetInt("notified_${file.id}", 0)
            if (file.version <= notified) continue
            editor.putInt("notified_${file.id}", file.version)
            if (firstCheck) continue
            val installed = installedVersion(context, file.id)
            val isUpdate = installed > 0
            if (installed >= file.version) continue
            showNotification(
                context,
                notificationId = 7000 + (file.id.hashCode() and 0x3FF),
                title = if (isUpdate) "File update aa gaya" else "New file aa gayi",
                text = file.title
            )
        }
        editor.putBoolean("seen_once", true).apply()
    }

    private fun showNotification(context: Context, notificationId: Int, title: String, text: String) {
        runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "New files", NotificationManager.IMPORTANCE_DEFAULT)
                )
            }
            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pending = PendingIntent.getActivity(
                context, notificationId, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
                .setContentIntent(pending)
                .build()
            manager.notify(notificationId, notification)
        }.onFailure { Log.w(TAG, "Library notification failed", it) }
    }

    // ---- Download / update ------------------------------------------

    fun download(context: Context, file: LibraryFile) {
        val appContext = context.applicationContext
        val admission = synchronized(queueLock) {
            val result = gate.admit(file.id)
            if (result == DownloadGate.Admission.QUEUED) {
                pendingDownloads[file.id] = appContext to file
            }
            result
        }
        when (admission) {
            DownloadGate.Admission.ALREADY -> return
            DownloadGate.Admission.QUEUED -> {
                updateRow(file.id) {
                    it.copy(
                        state = FileState.QUEUED, progressPercent = 0,
                        progressBytesDone = 0L, errorMessage = null
                    )
                }
            }
            DownloadGate.Admission.STARTED -> startDownload(appContext, file)
        }
    }

    private fun startDownload(appContext: Context, file: LibraryFile) {
        scope.launch {
            try {
                updateRow(file.id) {
                    it.copy(
                        state = FileState.DOWNLOADING, progressPercent = 0,
                        progressBytesDone = 0L, errorMessage = null
                    )
                }
                val ok = if (file.id == STARTER_ID) {
                    LocalDataSync.downloadStarterManually(appContext) { done, total ->
                        updateProgress(file.id, done, total)
                    }
                } else {
                    downloadLibraryFile(appContext, file) { done, total ->
                        updateProgress(file.id, done, total)
                    }
                }
                if (ok) {
                    if (file.id != STARTER_ID) rememberInstalled(appContext, file.id, file.version)
                    LocalDataSync.bumpDataVersion()
                }
                if (lastFiles.isNotEmpty()) publishRows(appContext, lastFiles)
                updateRow(file.id) {
                    if (ok) {
                        it.copy(
                            state = FileState.DOWNLOADED,
                            installedVersion = file.version,
                            progressPercent = 100, errorMessage = null
                        )
                    } else {
                        it.copy(
                            state = FileState.ERROR,
                            errorMessage = "Download nahi ho saka. Net check karke dobara try karein."
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Library download failed", e)
                updateRow(file.id) {
                    it.copy(
                        state = FileState.ERROR,
                        errorMessage = "Download nahi ho saka. Net check karke dobara try karein."
                    )
                }
            } finally {
                // Complete ho ya fail: jagah khaali, queue ki agli
                // file khud auto start — fail wali Retry par rukti
                // hai, queue aage barhti rehti hai.
                val next = synchronized(queueLock) {
                    gate.finish(file.id)?.let { pendingDownloads.remove(it) }
                }
                if (next != null) startDownload(next.first, next.second)
            }
        }
    }

    private fun updateRow(fileId: String, transform: (FileRow) -> FileRow) {
        _rows.value = _rows.value.map { if (it.file.id == fileId) transform(it) else it }
    }

    private fun updateProgress(fileId: String, done: Long, total: Long) {
        updateRow(fileId) {
            it.copy(
                progressBytesDone = done,
                progressBytesTotal = total,
                progressPercent = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else 0
            )
        }
    }

    // Delta mumkin ho to pehle sirf delta. Fix #3 (28 Dec 2026
    // trace): delta ke har fail raaste (download null, SHA mismatch,
    // gunzip fail, import reject) par pehle seedha false wapas aata
    // tha — Retry wohi kharab delta dobara mangta, user atak jata.
    // Ab delta fail ho to poori file ka fallback chalta hai, wohi
    // size/SHA/count verify + transaction import ke saath. Purana
    // data har haal mein mehfooz: verify database badalne se pehle.
    internal suspend fun downloadLibraryFile(
        context: Context,
        file: LibraryFile,
        // fetch onProgress se pehle: call site trailing lambda
        // onProgress ke liye hai, aakhri parameter se bandhta hai.
        fetch: (String, Int, (Long, Long) -> Unit) -> ByteArray? =
            { url, bytes, progress -> downloadBytes(url, bytes, progress) },
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): Boolean {
        val db = AppDatabase.getInstance(context)
        val installed = installedVersion(context, file.id)
        val useDelta = installed > 0 && file.deltaFromVersion == installed &&
            file.deltaUrl.isNotEmpty()
        if (useDelta && tryDelta(db, file, onProgress, fetch)) return true
        if (useDelta) {
            Log.w(TAG, "Delta fail for ${file.id} v${file.version}; poori file fallback")
            onProgress(0L, file.bytes.toLong())
        }
        val gz = fetch(file.url, file.bytes, onProgress) ?: return false
        if (sha256Hex(gz) != file.sha256) return false
        val json = gunzipToString(gz) ?: return false
        return importFullFile(db, file, json)
    }

    private suspend fun tryDelta(
        db: AppDatabase,
        file: LibraryFile,
        onProgress: (Long, Long) -> Unit,
        fetch: (String, Int, (Long, Long) -> Unit) -> ByteArray?
    ): Boolean {
        val gz = fetch(file.deltaUrl, file.deltaBytes, onProgress) ?: return false
        if (sha256Hex(gz) != file.deltaSha256) return false
        val json = gunzipToString(gz) ?: return false
        return importDelta(db, file, json)
    }

    internal fun prefixedId(fileId: String, entryId: String): String =
        "$ID_PREFIX$fileId:$entryId"

    internal suspend fun importFullFile(
        db: AppDatabase,
        file: LibraryFile,
        jsonText: String
    ): Boolean {
        if (!LocalDataSync.jsonDepthAcceptable(jsonText)) return false
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return false
        val qaArray = root.optJSONArray("qa") ?: return false
        if (!LocalDataSync.importArrayLengthAcceptable(qaArray, file.entries)) return false
        val rows = parsePrefixedRows(file, qaArray) ?: return false
        if (rows.size != file.entries || rows.isEmpty()) return false
        db.withTransaction {
            db.localQaDao().deleteByIdPrefix("$ID_PREFIX${file.id}:")
            db.localQaDao().insertAll(rows)
        }
        return true
    }

    internal suspend fun importDelta(
        db: AppDatabase,
        file: LibraryFile,
        jsonText: String
    ): Boolean {
        if (!LocalDataSync.jsonDepthAcceptable(jsonText)) return false
        val root = runCatching { JSONObject(jsonText) }.getOrNull() ?: return false
        if (root.optString("fileId") != file.id) return false
        if (root.optInt("toVersion", 0) != file.version) return false
        val upsertsArray = root.optJSONArray("upserts") ?: JSONArray()
        val deletesArray = root.optJSONArray("deletes") ?: JSONArray()
        if (upsertsArray.length() > LocalDataSync.MAX_IMPORT_ROWS ||
            deletesArray.length() > LocalDataSync.MAX_IMPORT_ROWS
        ) return false
        val upserts = parsePrefixedRows(file, upsertsArray) ?: return false
        val deleteIds = mutableListOf<String>()
        for (i in 0 until deletesArray.length()) {
            val raw = deletesArray.optString(i).trim()
            if (raw.isEmpty() || raw.length > LocalDataSync.MAX_IMPORT_ID_CHARS) return false
            deleteIds += prefixedId(file.id, raw)
        }
        // Transaction se pehle natija gin lo: ghalat delta purana
        // data kharab nahi karega.
        val prefix = "$ID_PREFIX${file.id}:"
        val existingIds = db.localQaDao().getIdsByIdPrefix(prefix).toSet()
        val finalIds = (existingIds - deleteIds.toSet()) + upserts.map { it.id }.toSet()
        if (finalIds.size != file.entries) return false
        db.withTransaction {
            if (deleteIds.isNotEmpty()) db.localQaDao().deleteByIds(deleteIds)
            if (upserts.isNotEmpty()) db.localQaDao().insertAll(upserts)
        }
        return db.localQaDao().countByIdPrefix(prefix) == file.entries
    }

    private fun parsePrefixedRows(
        file: LibraryFile,
        array: JSONArray
    ): List<LocalQaEntity>? {
        val parsed = LocalDataSync.parseQaArray(array)
        if (parsed.size != array.length()) return null
        if (parsed.any {
                it.category.trim().equals(LocalDataSync.DUROOD_CATEGORY, ignoreCase = true)
            }
        ) return null
        val rows = parsed.map { it.copy(id = prefixedId(file.id, it.id)) }
        if (rows.distinctBy { it.id }.size != rows.size) return null
        return rows
    }

    // ---- HTTP helpers ------------------------------------------------

    private fun httpGetText(url: String): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 15_000
                setRequestProperty("Accept", "application/json")
            }
            if (connection.responseCode !in 200..299) return null
            val out = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    if (out.size() > MAX_MANIFEST_BYTES) return null
                }
            }
            out.toString(Charsets.UTF_8.name())
        } catch (e: Exception) {
            Log.w(TAG, "Manifest fetch failed", e)
            null
        } finally {
            connection?.disconnect()
        }
    }

    internal fun downloadBytes(
        url: String,
        expectedBytes: Int,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): ByteArray? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 30_000
            }
            if (connection.responseCode !in 200..299) return null
            val out = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    if (out.size() > MAX_FILE_BYTES) return null
                    onProgress(out.size().toLong(), expectedBytes.toLong())
                }
            }
            val bytes = out.toByteArray()
            if (bytes.size != expectedBytes) null else bytes
        } catch (e: Exception) {
            Log.w(TAG, "Download failed", e)
            null
        } finally {
            connection?.disconnect()
        }
    }

    internal fun gunzipToString(gzBytes: ByteArray): String? = runCatching {
        val out = ByteArrayOutputStream()
        GZIPInputStream(gzBytes.inputStream()).use { input ->
            val buffer = ByteArray(32 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
                if (out.size() > MAX_DECOMPRESSED_BYTES) return null
            }
        }
        out.toString(Charsets.UTF_8.name())
    }.getOrNull()

    internal fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    internal fun formatSize(bytes: Int): String = when {
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1024 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
