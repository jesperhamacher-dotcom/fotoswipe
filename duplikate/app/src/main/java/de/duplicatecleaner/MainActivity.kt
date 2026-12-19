package de.duplicatecleaner

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.security.MessageDigest
import java.util.concurrent.Executors

data class Item(
    val id: Long,
    val uri: Uri,
    val name: String,
    val size: Long,
    val date: Long,
    val isVideo: Boolean,
    val width: Int,
    val height: Int,
)

/** items[0] ist immer das Exemplar, das behalten wird. */
class Group(val items: MutableList<Item>, val exact: Boolean)

private class Tile(val frame: FrameLayout, val label: TextView)

class MainActivity : Activity() {

    private companion object {
        const val REQ_PERM = 1
        const val REQ_DELETE = 2
        const val CHUNK = 500
        const val SIMILAR_BITS = 6

        val BG = 0xFF111214.toInt()
        val CARD = 0xFF1C1D21.toInt()
        val TEXT = 0xFFF2F2F2.toInt()
        val DIM = 0xFF9A9CA3.toInt()
        val RED = 0xFFE5484D.toInt()
        val GREEN = 0xFF30A46C.toInt()
        val BLUE = 0xFF3E7BFA.toInt()
    }

    private val main = Handler(Looper.getMainLooper())
    private val thumbPool = Executors.newFixedThreadPool(3)
    private val thumbCache = object : LruCache<Long, Bitmap>(32 * 1024 * 1024) {
        override fun sizeOf(key: Long, value: Bitmap): Int = value.byteCount
    }

    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var scanBtn: Button
    private lateinit var similarBox: CheckBox
    private lateinit var markSimilarBtn: Button
    private lateinit var deleteBtn: Button
    private lateinit var list: LinearLayout

    private val groups = mutableListOf<Group>()
    private val itemsById = HashMap<Long, Item>()
    private val groupOf = HashMap<Long, Group>()
    private val selected = LinkedHashSet<Long>()
    private val tiles = HashMap<Long, Tile>()
    private var scanning = false

    private val deleteQueue = ArrayDeque<List<Item>>()
    private var pendingChunk: List<Item> = emptyList()
    private var deletedCount = 0
    private var deletedBytes = 0L

    // ---------------------------------------------------------------- UI

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        } else {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
        }
        root.setOnApplyWindowInsetsListener { v, insets ->
            val top: Int
            val bottom: Int
            if (Build.VERSION.SDK_INT >= 30) {
                val i = insets.getInsets(WindowInsets.Type.systemBars())
                top = i.top; bottom = i.bottom
            } else {
                top = insets.systemWindowInsetTop; bottom = insets.systemWindowInsetBottom
            }
            v.setPadding(dp(16), top + dp(12), dp(16), bottom + dp(12))
            insets
        }

        root.addView(TextView(this).apply {
            text = "Duplikat-Cleaner"
            textSize = 26f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(TEXT)
        })
        root.addView(TextView(this).apply {
            text = "Findet doppelte Fotos und Videos und löscht sie auf einen Rutsch. Von jeder Datei bleibt immer ein Exemplar erhalten."
            textSize = 14f
            setTextColor(DIM)
            setPadding(0, dp(4), 0, dp(12))
        })

        similarBox = CheckBox(this).apply {
            text = "Auch ähnliche Fotos suchen (z. B. Serienbilder)"
            setTextColor(TEXT)
            textSize = 14f
        }
        root.addView(similarBox)

        scanBtn = button("Handy durchsuchen", BLUE) { startScan() }
        root.addView(scanBtn, lp(top = dp(8)))

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            visibility = View.GONE
        }
        root.addView(progress, lp(top = dp(10)))

        status = TextView(this).apply {
            text = "Tippe auf „Handy durchsuchen“, um loszulegen."
            textSize = 15f
            setTextColor(TEXT)
            setPadding(0, dp(10), 0, dp(6))
        }
        root.addView(status)

        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(list) }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        markSimilarBtn = button("Auch alle ähnlichen markieren", CARD) { markAllSimilar() }
        markSimilarBtn.visibility = View.GONE
        root.addView(markSimilarBtn, lp(top = dp(8)))

        deleteBtn = button("Keine Duplikate markiert", RED) { confirmDelete() }
        root.addView(deleteBtn, lp(top = dp(8)))
        updateDeleteButton()

        setContentView(root)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun lp(top: Int = 0) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = top }

    private fun button(label: String, color: Int, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 16f
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(color)
        }
        setPadding(dp(16), dp(14), dp(16), dp(14))
        stateListAnimator = null
        setOnClickListener { onClick() }
    }

    private fun ui(block: () -> Unit) {
        main.post(block)
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> "%.2f GB".format(bytes / 1024.0 / 1024.0 / 1024.0)
        bytes >= 1024L * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
        bytes >= 1024 -> "%.0f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }

    // ---------------------------------------------------------------- Berechtigung

    private fun neededPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    private fun startScan() {
        if (scanning) return
        val missing = neededPermissions().filter {
            checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) scan() else requestPermissions(missing.toTypedArray(), REQ_PERM)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PERM) return
        if (grantResults.any { it == PackageManager.PERMISSION_GRANTED }) {
            scan()
        } else {
            status.text = "Ohne Zugriff auf Fotos und Videos kann nichts durchsucht werden. " +
                "Du kannst den Zugriff in den Android-Einstellungen unter Apps → Duplikat-Cleaner erlauben."
        }
    }

    // ---------------------------------------------------------------- Scan

    private fun scan() {
        scanning = true
        scanBtn.isEnabled = false
        scanBtn.alpha = 0.5f
        list.removeAllViews()
        tiles.clear(); selected.clear(); groups.clear(); itemsById.clear(); groupOf.clear()
        markSimilarBtn.visibility = View.GONE
        updateDeleteButton()
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = true
        status.text = "Lese Galerie …"
        val withSimilar = similarBox.isChecked

        Thread {
            try {
                val all = queryAll()
                ui { status.text = "${all.size} Dateien gefunden. Suche identische Kopien …" }
                val exact = findExact(all)
                var similar: List<Group> = emptyList()
                if (withSimilar) {
                    val copies = HashSet<Long>()
                    exact.forEach { g -> g.items.drop(1).forEach { copies.add(it.id) } }
                    similar = findSimilar(all.filter { !it.isVideo && it.id !in copies })
                }
                ui { showResults(all.size, exact, similar) }
            } catch (e: Exception) {
                ui {
                    status.text = "Fehler beim Durchsuchen: ${e.message}"
                    finishScan()
                }
            }
        }.start()
    }

    private fun finishScan() {
        scanning = false
        scanBtn.isEnabled = true
        scanBtn.alpha = 1f
        scanBtn.text = "Erneut durchsuchen"
        progress.visibility = View.GONE
    }

    private fun queryAll(): List<Item> {
        val out = ArrayList<Item>()
        fun query(base: Uri, video: Boolean) {
            val proj = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_TAKEN,
                MediaStore.MediaColumns.DATE_ADDED,
                MediaStore.MediaColumns.WIDTH,
                MediaStore.MediaColumns.HEIGHT,
            )
            contentResolver.query(base, proj, null, null, null)?.use { c ->
                val iId = c.getColumnIndexOrThrow(proj[0])
                val iName = c.getColumnIndexOrThrow(proj[1])
                val iSize = c.getColumnIndexOrThrow(proj[2])
                val iTaken = c.getColumnIndexOrThrow(proj[3])
                val iAdded = c.getColumnIndexOrThrow(proj[4])
                val iW = c.getColumnIndexOrThrow(proj[5])
                val iH = c.getColumnIndexOrThrow(proj[6])
                while (c.moveToNext()) {
                    val id = c.getLong(iId)
                    val taken = if (c.isNull(iTaken)) 0L else c.getLong(iTaken)
                    val date = if (taken > 0) taken else c.getLong(iAdded) * 1000
                    out.add(
                        Item(
                            id = id,
                            uri = ContentUris.withAppendedId(base, id),
                            name = c.getString(iName) ?: "Datei",
                            size = if (c.isNull(iSize)) 0L else c.getLong(iSize),
                            date = date,
                            isVideo = video,
                            width = if (c.isNull(iW)) 0 else c.getInt(iW),
                            height = if (c.isNull(iH)) 0 else c.getInt(iH),
                        )
                    )
                }
            }
        }
        query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false)
        query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
        return out
    }

    /** Identische Dateien: erst nach Dateigröße vorsortieren, dann per MD5 vergleichen. */
    private fun findExact(all: List<Item>): List<Group> {
        val buckets = all.filter { it.size > 0 }
            .groupBy { Pair(it.size, it.isVideo) }
            .values.filter { it.size > 1 }
        val total = buckets.sumOf { it.size }
        ui {
            progress.isIndeterminate = false
            progress.max = maxOf(total, 1)
            progress.progress = 0
        }
        var done = 0
        val result = ArrayList<Group>()
        for (bucket in buckets) {
            val byHash = HashMap<String, MutableList<Item>>()
            for (item in bucket) {
                val h = md5(item.uri)
                if (h != null) byHash.getOrPut(h) { mutableListOf() }.add(item)
                done++
                if (done % 10 == 0 || done == total) {
                    val d = done
                    ui {
                        progress.progress = d
                        status.text = "Vergleiche Dateien … $d / $total"
                    }
                }
            }
            for (same in byHash.values) {
                if (same.size > 1) {
                    // Ältestes Exemplar behalten (das ist meist das Original)
                    same.sortWith(compareBy<Item>({ it.date }, { it.name.length }, { it.id }))
                    result.add(Group(same, exact = true))
                }
            }
        }
        result.sortByDescending { g -> g.items.drop(1).sumOf { it.size } }
        return result
    }

    private fun md5(uri: Uri): String? = try {
        val md = MessageDigest.getInstance("MD5")
        val ok = contentResolver.openInputStream(uri)?.use { s ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = s.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
            true
        } ?: false
        if (ok) md.digest().joinToString("") { "%02x".format(it) } else null
    } catch (e: Exception) {
        null
    }

    /** Ähnliche Fotos per Differenz-Hash (dHash) auf kleinen Vorschaubildern. */
    private fun findSimilar(items: List<Item>): List<Group> {
        ui {
            progress.isIndeterminate = false
            progress.max = maxOf(items.size, 1)
            progress.progress = 0
        }
        val hashed = ArrayList<Pair<Item, Long>>()
        items.forEachIndexed { i, item ->
            val h = try {
                val raw = contentResolver.loadThumbnail(item.uri, Size(64, 64), null)
                val bmp = if (raw.config == Bitmap.Config.HARDWARE) raw.copy(Bitmap.Config.ARGB_8888, false) else raw
                val hash = dHash(bmp)
                if (bmp !== raw) bmp.recycle()
                raw.recycle()
                hash
            } catch (e: Exception) {
                null
            }
            if (h != null) hashed.add(Pair(item, h))
            if (i % 20 == 0 || i == items.size - 1) {
                val d = i + 1
                ui {
                    progress.progress = d
                    status.text = "Suche ähnliche Fotos … $d / ${items.size}"
                }
            }
        }
        val used = BooleanArray(hashed.size)
        val result = ArrayList<Group>()
        for (i in hashed.indices) {
            if (used[i]) continue
            val g = mutableListOf(hashed[i].first)
            val hi = hashed[i].second
            for (j in i + 1 until hashed.size) {
                if (!used[j] && java.lang.Long.bitCount(hi xor hashed[j].second) <= SIMILAR_BITS) {
                    used[j] = true
                    g.add(hashed[j].first)
                }
            }
            if (g.size > 1) {
                // Das Foto mit der höchsten Auflösung behalten
                g.sortWith(
                    compareByDescending<Item> { it.width.toLong() * it.height }
                        .thenByDescending { it.size }
                )
                result.add(Group(g, exact = false))
            }
        }
        return result
    }

    private fun dHash(src: Bitmap): Long {
        val s = Bitmap.createScaledBitmap(src, 9, 8, true)
        var h = 0L
        var bit = 0
        for (y in 0 until 8) {
            for (x in 0 until 8) {
                if (lum(s.getPixel(x, y)) > lum(s.getPixel(x + 1, y))) h = h or (1L shl bit)
                bit++
            }
        }
        if (s !== src) s.recycle()
        return h
    }

    private fun lum(c: Int): Int = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000

    // ---------------------------------------------------------------- Ergebnisse

    private fun showResults(total: Int, exact: List<Group>, similar: List<Group>) {
        groups.clear()
        groups.addAll(exact)
        groups.addAll(similar)
        for (g in groups) for (item in g.items) {
            itemsById[item.id] = item
            groupOf[item.id] = g
        }
        // Identische Kopien sind sofort zum Löschen markiert, ähnliche nicht
        exact.forEach { g -> g.items.drop(1).forEach { selected.add(it.id) } }

        val copies = exact.sumOf { it.items.size - 1 }
        val bytes = exact.sumOf { g -> g.items.drop(1).sumOf { it.size } }
        status.text = buildString {
            append("$total Dateien geprüft. ")
            if (copies == 0) append("Keine identischen Kopien gefunden.")
            else append("$copies identische Kopien (${formatSize(bytes)}) sind zum Löschen markiert.")
            if (similar.isNotEmpty()) append(" Dazu ${similar.size} Gruppen ähnlicher Fotos zum Prüfen.")
        }
        finishScan()
        renderList()
    }

    private fun renderList() {
        list.removeAllViews()
        tiles.clear()
        markSimilarBtn.visibility = if (groups.any { !it.exact }) View.VISIBLE else View.GONE

        if (groups.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "Keine Duplikate gefunden. 🎉"
                textSize = 17f
                setTextColor(TEXT)
                setPadding(0, dp(24), 0, 0)
            })
            updateDeleteButton()
            return
        }

        list.addView(TextView(this).apply {
            text = "Antippen: markieren / Markierung aufheben · Lange drücken: Bild groß ansehen"
            textSize = 12f
            setTextColor(DIM)
            setPadding(0, dp(4), 0, dp(4))
        })

        for (g in groups) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(CARD)
                }
                setPadding(dp(12), dp(10), dp(12), dp(12))
            }
            val header = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            header.addView(TextView(this).apply {
                text = if (g.exact) "Identisch · ${g.items.size}× · je ${formatSize(g.items[0].size)}"
                else "Ähnlich · ${g.items.size} Fotos"
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(if (g.exact) TEXT else 0xFFFFC53D.toInt())
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            header.addView(TextView(this).apply {
                text = "Alle markieren"
                textSize = 13f
                setTextColor(BLUE)
                setPadding(dp(8), dp(4), 0, dp(4))
                setOnClickListener { markGroup(g) }
            })
            card.addView(header)

            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            g.items.forEach { row.addView(makeTile(it)) }
            card.addView(HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                addView(row)
            }, lp(top = dp(8)))

            list.addView(card, lp(top = dp(10)))
        }
        updateDeleteButton()
    }

    private fun makeTile(item: Item): FrameLayout {
        val size = dp(104)
        val frame = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(size, size).apply { marginEnd = dp(8) }
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(0xFF2A2B30.toInt())
            tag = item.id
        }
        frame.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (item.isVideo) {
            frame.addView(TextView(this).apply {
                text = "▶ Video"
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor(0x99000000.toInt())
                setPadding(dp(5), dp(2), dp(5), dp(2))
            }, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START
            ))
        }
        val label = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(3), 0, dp(3))
        }
        frame.addView(label, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM
        ))
        frame.setOnClickListener { toggle(item) }
        frame.setOnLongClickListener { openItem(item); true }

        tiles[item.id] = Tile(frame, label)
        styleTile(item.id)
        loadThumb(item, img)
        return frame
    }

    private fun styleTile(id: Long) {
        val t = tiles[id] ?: return
        val marked = id in selected
        t.frame.setBackgroundColor(if (marked) RED else GREEN)
        t.label.text = if (marked) "LÖSCHEN" else "BEHALTEN"
        t.label.setBackgroundColor(if (marked) 0xDDE5484D.toInt() else 0xDD30A46C.toInt())
    }

    private fun loadThumb(item: Item, img: ImageView) {
        thumbCache.get(item.id)?.let { img.setImageBitmap(it); return }
        thumbPool.execute {
            val b = try {
                contentResolver.loadThumbnail(item.uri, Size(256, 256), null)
            } catch (e: Exception) {
                null
            }
            if (b != null) {
                thumbCache.put(item.id, b)
                main.post { if (img.tag == item.id) img.setImageBitmap(b) }
            }
        }
    }

    private fun openItem(item: Item) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(item.uri, if (item.isVideo) "video/*" else "image/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (e: Exception) {
            Toast.makeText(this, "Keine App zum Anzeigen gefunden.", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------------------------------------------------------- Auswahl

    private fun toggle(item: Item) {
        val g = groupOf[item.id] ?: return
        if (item.id in selected) {
            selected.remove(item.id)
        } else {
            val othersKept = g.items.count { it.id != item.id && it.id !in selected }
            if (othersKept == 0) {
                Toast.makeText(this, "Ein Exemplar bleibt immer erhalten.", Toast.LENGTH_SHORT).show()
                return
            }
            selected.add(item.id)
        }
        styleTile(item.id)
        updateDeleteButton()
    }

    private fun markGroup(g: Group) {
        val keep = g.items.firstOrNull { it.id !in selected } ?: g.items[0]
        g.items.forEach { if (it.id != keep.id) selected.add(it.id) }
        selected.remove(keep.id)
        g.items.forEach { styleTile(it.id) }
        updateDeleteButton()
    }

    private fun markAllSimilar() {
        groups.filter { !it.exact }.forEach { markGroup(it) }
        Toast.makeText(this, "Ähnliche Fotos markiert. Bitte vor dem Löschen kurz durchsehen.", Toast.LENGTH_LONG).show()
    }

    private fun updateDeleteButton() {
        val count = selected.size
        val bytes = selected.sumOf { itemsById[it]?.size ?: 0L }
        deleteBtn.text = if (count == 0) "Keine Duplikate markiert"
        else "Alle $count Duplikate löschen · ${formatSize(bytes)}"
        deleteBtn.isEnabled = count > 0
        deleteBtn.alpha = if (count > 0) 1f else 0.4f
    }

    // ---------------------------------------------------------------- Löschen

    private fun confirmDelete() {
        val items = selected.mapNotNull { itemsById[it] }
        if (items.isEmpty()) return
        val bytes = items.sumOf { it.size }
        AlertDialog.Builder(this)
            .setTitle("${items.size} Dateien löschen?")
            .setMessage(
                "Damit werden ${formatSize(bytes)} frei. Von jeder Gruppe bleibt das grün markierte Exemplar erhalten.\n\n" +
                    "Android fragt gleich noch einmal nach."
            )
            .setPositiveButton("Löschen") { _, _ -> startDelete(items) }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun startDelete(items: List<Item>) {
        deleteQueue.clear()
        deleteQueue.addAll(items.chunked(CHUNK))
        deletedCount = 0
        deletedBytes = 0L
        nextDeleteChunk()
    }

    private fun nextDeleteChunk() {
        val chunk = deleteQueue.removeFirstOrNull()
        if (chunk == null) {
            finishDelete(cancelled = false)
            return
        }
        pendingChunk = chunk
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val request = MediaStore.createDeleteRequest(contentResolver, chunk.map { it.uri })
                startIntentSenderForResult(request.intentSender, REQ_DELETE, null, 0, 0, 0)
            } catch (e: Exception) {
                status.text = "Löschen nicht möglich: ${e.message}"
                deleteQueue.clear()
                finishDelete(cancelled = true)
            }
        } else {
            // Android 10: direkt löschen, soweit Android es erlaubt
            Thread {
                val gone = chunk.filter {
                    try {
                        contentResolver.delete(it.uri, null, null) > 0
                    } catch (e: Exception) {
                        false
                    }
                }
                ui {
                    applyDeleted(gone)
                    nextDeleteChunk()
                }
            }.start()
        }
    }

    @Deprecated("Activity-API ohne AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQ_DELETE) {
            @Suppress("DEPRECATION")
            super.onActivityResult(requestCode, resultCode, data)
            return
        }
        if (resultCode == RESULT_OK) {
            applyDeleted(pendingChunk)
            nextDeleteChunk()
        } else {
            deleteQueue.clear()
            finishDelete(cancelled = true)
        }
    }

    private fun applyDeleted(gone: List<Item>) {
        for (item in gone) {
            selected.remove(item.id)
            groupOf[item.id]?.items?.removeAll { it.id == item.id }
            groupOf.remove(item.id)
            itemsById.remove(item.id)
            thumbCache.remove(item.id)
            deletedCount++
            deletedBytes += item.size
        }
    }

    private fun finishDelete(cancelled: Boolean) {
        groups.removeAll { it.items.size < 2 }
        // Einzelne Reste aus aufgelösten Gruppen nicht mehr führen
        val stillListed = HashSet<Long>()
        groups.forEach { g -> g.items.forEach { stillListed.add(it.id) } }
        selected.retainAll(stillListed)
        renderList()
        status.text = when {
            deletedCount > 0 && cancelled ->
                "$deletedCount Dateien gelöscht (${formatSize(deletedBytes)} frei). Der Rest wurde abgebrochen."
            deletedCount > 0 ->
                "✓ $deletedCount Dateien gelöscht – ${formatSize(deletedBytes)} Speicher frei geworden."
            else -> "Löschen abgebrochen. Es wurde nichts entfernt."
        }
    }

    override fun onDestroy() {
        thumbPool.shutdownNow()
        super.onDestroy()
    }
}
