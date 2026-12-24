package com.hifimusic.player

import android.app.Activity
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.media.VolumeProvider
import android.os.Bundle
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.graphics.Color
import android.view.Gravity
import android.widget.*
import android.content.Context
import android.net.wifi.WifiManager
import java.net.*
import java.io.*
import java.util.concurrent.Executors
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

private data class Renderer(
    val name: String,
    val location: String,
    val controlUrl: String,
    val serviceType: String,
    val renderingControlUrl: String? = null,
    val renderingControlType: String? = null,
    val connectionManagerUrl: String? = null,
    val connectionManagerType: String? = null
)

private data class CueTrack(val number: Int, val title: String, val performer: String, val startFrame: Long)
private data class WavInfo(val fmtChunk: ByteArray, val dataOffset: Long, val dataSize: Long, val byteRate: Long, val blockAlign: Int)
private data class WavSlice(val sourceOffset: Long, val dataLength: Long, val header: ByteArray)

class MainActivity : Activity() {
    private val io = Executors.newCachedThreadPool()
    private val volumeIo = Executors.newSingleThreadExecutor()
    private val playIo = Executors.newSingleThreadExecutor()
    private val playRequest = java.util.concurrent.atomic.AtomicInteger()
    private val renderers = mutableListOf<Renderer>()
    private var selected: Renderer? = null
    private var selectedUri: Uri? = null
    private var selectedName = "尚未选择歌曲"
    private var pendingCueText: String? = null
    private val cueTracks = mutableListOf<CueTrack>()
    private val playlist = mutableListOf<Pair<Uri, String>>()
    private var selectedCueTrack: CueTrack? = null
    private var sacdDisc: SacdDisc? = null
    private lateinit var nowView: NowPlayingView
    private lateinit var artistText: TextView
    private val localTicker = object : Runnable {
        override fun run() {
            val p = player
            if (p != null && ::nowView.isInitialized) try {
                val cue = selectedCueTrack?.takeIf { cueTracks.isNotEmpty() }
                if (p.isPlaying) {
                    val start = cue?.let { it.startFrame * 1000 / 75 } ?: 0L
                    val next = cue?.let { c -> cueTracks.getOrNull(cueTracks.indexOfFirst { it.number == c.number } + 1) }
                    val end = next?.let { it.startFrame * 1000 / 75 } ?: p.duration.toLong()
                    nowView.update(true, (p.currentPosition - start).coerceAtLeast(0) / 1000, (end - start).coerceAtLeast(0) / 1000)
                } else if (nowView.isPlayingNow) nowView.update(false, p.currentPosition / 1000L, p.duration / 1000L)
            } catch (_: IllegalStateException) { }
            ui.postDelayed(this, 500)
        }
    }
    private var paused = false
    private lateinit var phoneCheck: android.widget.CheckBox
    private var player: android.media.MediaPlayer? = null
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())
    private val videoAudio = HashMap<Uri, Uri>()
    private val sleepTask = Runnable { stopAll(); status("定时时间到，已停止播放") }
    private val cueEndTask = object : Runnable {
        var endMs = 0
        override fun run() {
            val p = player ?: return
            if (p.isPlaying && p.currentPosition >= endMs) playNextAutomatically() else ui.postDelayed(this, 300)
        }
    }
    private lateinit var cueSpinner: Spinner
    private lateinit var volumeText: TextView
    private var httpServer: LocalAudioServer? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var mediaSession: MediaSession? = null
    private var currentPositionSeconds = 0L
    private lateinit var deviceText: TextView
    private lateinit var songText: TextView
    private lateinit var statusText: TextView
    private lateinit var deviceSpinner: Spinner

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(10, 12, 16)
        window.navigationBarColor = Color.rgb(10, 12, 16)
        volumeControlStream = AudioManager.STREAM_MUSIC
        setupMediaSession()
        buildUi()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 30, 24, 24); setBackgroundColor(Color.rgb(10,12,16)) }
        fun label(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply { text=s; textSize=size; setTextColor(color); if (bold) setTypeface(null, 1) }
        root.addView(label("H I F I   M U S I C  v0.9.1", 12f, Color.rgb(115,190,165), true))
        fun row(vararg views: android.view.View) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            views.forEach { addView(it, LinearLayout.LayoutParams(0, -2, 1f)) }
        }
        deviceSpinner = Spinner(this).apply { setBackgroundColor(Color.rgb(30,34,40)) }
        root.addView(LinearLayout(this).apply {
            addView(actionButton("搜索音箱") { discover() })
            addView(deviceSpinner, LinearLayout.LayoutParams(0, -1, 1f))
        })
        phoneCheck = android.widget.CheckBox(this).apply {
            text = "在手机上播放（不推送音箱）"; setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, _ -> paused = false; stopAll() }
        }
        root.addView(phoneCheck)
        nowView = NowPlayingView(this)
        root.addView(nowView, LinearLayout.LayoutParams(-1, -2))
        songText = label(selectedName, 17f, Color.WHITE, true).apply { gravity = Gravity.CENTER; maxLines = 2 }
        root.addView(songText, LinearLayout.LayoutParams(-1, -2))
        artistText = label("", 13f, Color.GRAY).apply { gravity = Gravity.CENTER; maxLines = 1 }
        root.addView(artistText, LinearLayout.LayoutParams(-1, -2))
        val toggle = actionButton("▶") {
            if (nowView.isPlayingNow) transport("Pause")
            else if (paused) transport("Play")
            else playToRenderer()
        }
        nowView.onPlayingChanged = { toggle.text = if (it) "Ⅱ" else "▶" }
        root.addView(row(actionButton("⏮") { changeCueTrack(-1) }, toggle,
            actionButton("■") { transport("Stop") }, actionButton("⏭") { changeCueTrack(1) }))
        volumeText = label("", 13f, Color.GRAY)
        volumeText.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                android.widget.Toast.makeText(this@MainActivity, s.toString(), android.widget.Toast.LENGTH_SHORT).show()
            }
        })
        root.addView(row(actionButton("选择文件") { pickAudio() }, actionButton("定时停止") { chooseSleepTimer() },
            actionButton("更多") {
                android.app.AlertDialog.Builder(this).setItems(arrayOf("快退 15 秒", "快进 15 秒", "检查音箱播放状态", "读取音箱音量")) { _, i ->
                    when (i) { 0 -> seekBy(-15); 1 -> seekBy(15); 2 -> checkPlaybackState(); else -> readRendererVolume() }
                }.show()
            }))
        cueSpinner = Spinner(this).apply { setBackgroundColor(Color.rgb(30,34,40)) }
        cueSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("未选择 CUE 文件"))
        cueSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                pickTrack(position)
            }
        }
        val trackList = android.widget.ListView(this).apply {
            setBackgroundColor(Color.rgb(30,34,40)); choiceMode = android.widget.ListView.CHOICE_MODE_SINGLE
            setOnItemClickListener { _, _, position, _ -> pickTrack(position) }
        }
        root.addView(trackList, LinearLayout.LayoutParams(-1, 0, 1f))
        root.viewTreeObserver.addOnGlobalLayoutListener {
            val artist = if (cueTracks.isNotEmpty()) selectedCueTrack?.performer.orEmpty() else ""
            if (artistText.text.toString() != artist) artistText.text = artist
            if (trackList.adapter !== cueSpinner.adapter) trackList.adapter = cueSpinner.adapter as? android.widget.ListAdapter
            val now = if (cueTracks.isNotEmpty()) cueTracks.indexOfFirst { it.number == selectedCueTrack?.number }
                else playlist.indexOfFirst { it.first == selectedUri }
            if (now >= 0 && trackList.checkedItemPosition != now) trackList.setItemChecked(now, true)
        }
        statusText = label("状态：请先搜索音箱并选择音乐文件。", 12f, Color.rgb(150,160,170)).apply { maxLines = 2 }
        root.addView(statusText)
        ui.post(localTicker)
        setContentView(root)
    }

    private fun pickTrack(position: Int) {
                val track = cueTracks.getOrNull(position)
                if (track != null) {
                    if (track.number == selectedCueTrack?.number) return
                    selectedCueTrack = track; selectedName = track.title
                } else {
                    val item = playlist.getOrNull(position) ?: return
                    if (item.first == selectedUri) return
                    selectedUri = item.first; selectedName = item.second
                }
                songText.text = selectedName
                currentPositionSeconds = 0L
                if ((selected != null || phoneCheck.isChecked) && selectedUri != null) playToRenderer()
    }

    private fun isVideo(uri: Uri) = queryName(uri).substringAfterLast('.', "").lowercase() in listOf("mp4", "mkv", "m4v", "mov", "webm")

    private fun stopAll() {
        playRequest.incrementAndGet()
        ui.removeCallbacks(cueEndTask)
        player?.release(); player = null
        val r = selected
        if (r != null) io.execute { try { soap(r, "Stop", "<InstanceID>0</InstanceID>") } catch (_: Exception) {} }
        deactivateMediaSession(); stopKeepAlive()
    }

    private fun playLocal() {
        val uri = selectedUri ?: run { status("请先选择音乐文件"); return }
        val ext = queryName(uri).substringAfterLast('.', "").lowercase()
        if (sacdDisc != null || ext in listOf("iso", "dsf", "ape")) { status("播放失败：手机播放暂不支持 ISO / DSF / APE"); return }
        playRequest.incrementAndGet()
        ui.removeCallbacks(cueEndTask)
        player?.release(); player = null
        deactivateMediaSession()
        startKeepAlive()
        val cue = selectedCueTrack?.takeIf { cueTracks.isNotEmpty() }
        val next = cue?.let { c -> cueTracks.getOrNull(cueTracks.indexOfFirst { it.number == c.number } + 1) }
        val p = android.media.MediaPlayer()
        player = p
        try {
            p.setWakeMode(applicationContext, android.os.PowerManager.PARTIAL_WAKE_LOCK)
            p.setDataSource(this, uri)
            p.setOnPreparedListener {
                if (cue != null) it.seekTo((cue.startFrame * 1000 / 75).toInt())
                it.start(); status("正在手机上播放")
                if (next != null) { cueEndTask.endMs = (next.startFrame * 1000 / 75).toInt(); ui.postDelayed(cueEndTask, 1000) }
            }
            p.setOnCompletionListener { playNextAutomatically() }
            p.setOnErrorListener { _, what, extra -> status("播放失败：手机无法解码（$what/$extra）"); true }
            p.prepareAsync()
        } catch (e: Exception) { status("播放失败：${e.message}") }
    }

    /** 不重新编码，把视频里的 AAC 或 MP3 音轨拷贝到缓存文件后推送。 */
    private fun extractThenPush(source: Uri) {
        status("正在提取视频音轨…")
        val request = playRequest.incrementAndGet()
        io.execute {
            val extractor = android.media.MediaExtractor()
            try {
                extractor.setDataSource(this, source, null)
                val track = (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: throw IOException("视频里没有音轨")
                val format = extractor.getTrackFormat(track)
                val mime = format.getString(android.media.MediaFormat.KEY_MIME)
                if (mime != "audio/mp4a-latm" && mime != "audio/mpeg") throw IOException("暂只支持 AAC / MP3 音轨，当前为 $mime")
                extractor.selectTrack(track)
                val out = java.io.File(cacheDir, "video_${source.hashCode()}." + if (mime == "audio/mpeg") "mp3" else "m4a")
                val buffer = java.nio.ByteBuffer.allocate(1 shl 20)
                if (mime == "audio/mpeg") {
                    java.io.FileOutputStream(out).use { stream ->
                        while (true) {
                            val n = extractor.readSampleData(buffer, 0); if (n < 0) break
                            stream.write(buffer.array(), 0, n); extractor.advance()
                        }
                    }
                } else {
                    val muxer = android.media.MediaMuxer(out.path, android.media.MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                    try {
                        val target = muxer.addTrack(format); muxer.start()
                        val info = android.media.MediaCodec.BufferInfo()
                        while (true) {
                            val n = extractor.readSampleData(buffer, 0); if (n < 0) break
                            info.set(0, n, extractor.sampleTime, android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME)
                            muxer.writeSampleData(target, buffer, info); extractor.advance()
                        }
                        muxer.stop()
                    } finally { muxer.release() }
                }
                runOnUiThread { videoAudio[source] = Uri.fromFile(out); if (request == playRequest.get()) playToRenderer() }
            } catch (e: Exception) { status("提取音轨失败：${e.message}") }
            finally { extractor.release() }
        }
    }

    private fun chooseSleepTimer() {
        val minutes = intArrayOf(0, 15, 30, 45, 60, 90)
        val names = minutes.map { if (it == 0) "关闭定时" else "$it 分钟后停止" }.toTypedArray()
        android.app.AlertDialog.Builder(this).setItems(names) { _, i ->
            ui.removeCallbacks(sleepTask)
            if (minutes[i] > 0) ui.postDelayed(sleepTask, minutes[i] * 60_000L)
            status("定时：${names[i]}")
        }.show()
    }

    private fun actionButton(text: String, click: () -> Unit) = Button(this).apply {
        this.text = text; isAllCaps = false; setTextColor(Color.WHITE); setBackgroundColor(Color.rgb(34,43,48)); setOnClickListener { click() }
        layoutParams = LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin=8 }
    }
    private fun status(s: String) {
        runOnUiThread {
            statusText.text = "状态：$s"
            if (s.contains("失败") || s.startsWith("已经是")) android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun pickAudio() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            // Do not restrict EXTRA_MIME_TYPES: Android/HarmonyOS may report ISO
            // images with vendor-specific MIME types, causing them to appear greyed out.
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        startActivityForResult(i, 101)
    }

    @Deprecated("legacy activity result for broad Android compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != Activity.RESULT_OK) return
        if (requestCode == 101 && data?.clipData != null && data.clipData!!.itemCount > 1) {
            val items = data.clipData!!
            playlist.clear(); sacdDisc = null
            val picked = (0 until items.itemCount).map { items.getItemAt(it).uri }.map { it to queryName(it) }
            val cue = picked.firstOrNull { it.second.endsWith(".cue", true) }
            if (cue != null) {
                val waves = picked.filter { it.second.endsWith(".wav", true) }
                val audio = waves.firstOrNull { it.second.substringBeforeLast('.').equals(cue.second.substringBeforeLast('.'), true) } ?: waves.firstOrNull()
                loadCue(cue.first, audio)
                return
            }
            for (i in 0 until items.itemCount) {
                val itemUri = items.getItemAt(i).uri
                try { contentResolver.takePersistableUriPermission(itemUri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
                val itemName = queryName(itemUri)
                if (itemName.substringAfterLast('.', "").lowercase() !in listOf("cue", "iso")) playlist.add(itemUri to itemName)
            }
            if (playlist.isNotEmpty()) {
                selectedUri = playlist.first().first
                selectedName = playlist.first().second
                songText.text = selectedName
                cueTracks.clear(); selectedCueTrack = null
                cueSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, playlist.map { it.second })
                status("已加入 ${playlist.size} 首歌曲，可使用上一首 / 下一首切换")
            } else status("没有选择可播放的音频文件")
            return
        }
        val uri = data?.data ?: return
        try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: Exception) {}
        val name = queryName(uri)
        if (requestCode == 101) sacdDisc = null
        if (requestCode == 101 && name.substringAfterLast('.', "").equals("iso", true)) {
            loadSacd(uri, name)
            return
        }
        if (requestCode == 101 && name.substringAfterLast('.', "").equals("cue", true)) {
            loadCue(uri, null)
        } else if (requestCode == 101 || requestCode == 102) {
            if (requestCode == 101) playlist.clear()
            selectedUri = uri
            if (requestCode == 101) playlist.add(uri to name)
            selectedName = if (requestCode == 102) (selectedCueTrack?.title ?: name) else name
            songText.text = selectedName
            if (requestCode == 102) status("已关联音频文件：$name；请选择 CUE 曲目后播放") else {
                cueTracks.clear(); selectedCueTrack = null
                cueSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("未选择 CUE 文件"))
                status("已选择音频文件")
            }
        }
    }

    private fun loadCue(uri: Uri, audio: Pair<Uri, String>?) {
        io.execute {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw IOException("无法读取 CUE 文件")
                val utf8 = String(bytes, Charsets.UTF_8)
                val text = if (utf8.contains('\uFFFD')) String(bytes, java.nio.charset.Charset.forName("GB18030")) else utf8
                val parsed = parseCue(text)
                if (parsed.isEmpty()) throw IOException("CUE 文件中没有找到有效音轨或 INDEX 01")
                runOnUiThread {
                    pendingCueText = text
                    playlist.clear(); selectedUri = audio?.first
                    cueTracks.clear(); cueTracks.addAll(parsed)
                    cueSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, cueTracks.map { "%02d  %s".format(it.number, it.title) })
                    selectedCueTrack = cueTracks.first()
                    selectedName = cueTracks.first().title; songText.text = selectedName
                    if (audio != null) status("已读取 ${cueTracks.size} 首曲目，并关联 ${audio.second}")
                    else {
                        status("已读取 ${cueTracks.size} 首曲目。请选择对应的整轨 WAV 文件。")
                        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "audio/*" }
                        startActivityForResult(pick, 102)
                    }
                }
            } catch (e: Exception) { status("CUE 读取失败：${e.message}") }
        }
    }

    private fun loadSacd(uri: Uri, name: String) {
        selectedUri = null; selectedCueTrack = null; cueTracks.clear(); playlist.clear()
        cueSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("正在读取 ISO…"))
        status("正在解析 SACD ISO…")
        var finished = false
        fun showProblem(text: String) {
            cueSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf(text))
            songText.text = "$name\n$text"
            status(text)
        }
        cueSpinner.postDelayed({
            if (!finished) showProblem("读取超过 20 秒仍无响应，请把 ISO 复制到手机本地存储后再试")
        }, 20000)
        io.execute {
            var stage = "打开文件"
            try {
                val disc = withIso(uri) { reader -> stage = "读取目录"; parseSacd(reader) }
                runOnUiThread {
                    finished = true
                    sacdDisc = disc; selectedUri = uri
                    val album = name.substringBeforeLast('.')
                    cueTracks.addAll(disc.tracks.map { CueTrack(it.number, "$album - 曲目 ${it.number}", "", it.startFrame.toLong()) })
                    cueSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
                        disc.tracks.map { "%02d  曲目 %d  (%d:%02d)".format(it.number, it.number, it.frameCount / 4500, it.frameCount / 75 % 60) })
                    selectedCueTrack = cueTracks.firstOrNull()
                    selectedCueTrack?.let { selectedName = it.title; songText.text = it.title }
                    status("已读取 SACD，共 ${disc.tracks.size} 首（DSD64，按 DSF 推送）")
                }
            } catch (e: Throwable) {
                runOnUiThread { finished = true; showProblem("ISO 解析失败（$stage）：${e.message ?: e.javaClass.simpleName}") }
            }
        }
    }

    private fun <T> withIso(uri: Uri, block: (RandomReader) -> T): T = openRandomReader(this, uri, block)

    private fun parseCue(text: String): List<CueTrack> {
        val result = mutableListOf<CueTrack>()
        var albumPerformer = ""
        var currentTitle = ""
        var currentPerformer = ""
        var currentNumber = 0
        var currentFrame: Long? = null
        for (raw in text.replace("\uFEFF", "").lines()) {
            val line = raw.trim()
            val performer = Regex("(?i)^PERFORMER\\s+\"(.*)\"$").find(line)
            if (performer != null) {
                if (currentNumber == 0) albumPerformer = performer.groupValues[1] else currentPerformer = performer.groupValues[1]
                continue
            }
            val track = Regex("(?i)^TRACK\\s+(\\d+)\\s+AUDIO").find(line)
            if (track != null) {
                if (currentNumber > 0 && currentFrame != null) result.add(CueTrack(currentNumber, currentTitle.ifBlank { "曲目 $currentNumber" }, currentPerformer.ifBlank { albumPerformer }, currentFrame!!))
                currentNumber = track.groupValues[1].toIntOrNull() ?: (result.size + 1)
                currentTitle = ""; currentPerformer = ""; currentFrame = null
                continue
            }
            val title = Regex("(?i)^TITLE\\s+\"(.*)\"$").find(line)
            if (title != null) { if (currentNumber > 0) currentTitle = title.groupValues[1]; continue }
            val index = Regex("(?i)^INDEX\\s+01\\s+(\\d{2}):(\\d{2}):(\\d{2})").find(line)
            if (index != null) currentFrame = index.groupValues[1].toLong() * 60L * 75L + index.groupValues[2].toLong() * 75L + index.groupValues[3].toLong()
        }
        if (currentNumber > 0 && currentFrame != null) result.add(CueTrack(currentNumber, currentTitle.ifBlank { "曲目 $currentNumber" }, currentPerformer.ifBlank { albumPerformer }, currentFrame!!))
        return result
    }

    private fun makeWavSlice(uri: Uri, startCueFrame: Long, endCueFrame: Long?): WavSlice {
        val info = readWavInfo(uri)
        val rawStart = (startCueFrame * info.byteRate / 75L)
        val startBytes = (rawStart / info.blockAlign) * info.blockAlign
        val rawEnd = endCueFrame?.let { it * info.byteRate / 75L } ?: info.dataSize
        val endBytes = minOf(info.dataSize, (rawEnd / info.blockAlign) * info.blockAlign)
        val length = endBytes - startBytes
        if (length <= 0) throw IOException("CUE 曲目起止位置无效")
        val header = ByteArrayOutputStream().use { buffer ->
            val out = DataOutputStream(buffer)
            out.writeBytes("RIFF"); writeLe32(out, 4L + info.fmtChunk.size + 8L + length)
            out.writeBytes("WAVE"); out.write(info.fmtChunk)
            out.writeBytes("data"); writeLe32(out, length)
            out.flush(); buffer.toByteArray()
        }
        return WavSlice(info.dataOffset + startBytes, length, header)
    }

    private fun readWavInfo(uri: Uri): WavInfo {
        val input = contentResolver.openInputStream(uri) ?: throw IOException("无法读取 WAV 文件")
        input.use { stream ->
            fun readExact(count: Int): ByteArray {
                val bytes = ByteArray(count); var offset = 0
                while (offset < count) { val n = stream.read(bytes, offset, count - offset); if (n < 0) throw EOFException("WAV 文件结构不完整"); offset += n }
                return bytes
            }
            fun le32(b: ByteArray, off: Int): Long = (b[off].toLong() and 255) or ((b[off+1].toLong() and 255) shl 8) or ((b[off+2].toLong() and 255) shl 16) or ((b[off+3].toLong() and 255) shl 24)
            fun le16(b: ByteArray, off: Int): Int = (b[off].toInt() and 255) or ((b[off+1].toInt() and 255) shl 8)
            val top = readExact(12)
            if (String(top, 0, 4, Charsets.US_ASCII) != "RIFF" || String(top, 8, 4, Charsets.US_ASCII) != "WAVE") throw IOException("CUE 分轨目前要求标准 RIFF/WAVE 文件")
            var fmt: ByteArray? = null; var dataOffset = -1L; var dataSize = -1L
            var byteRate = 0L; var blockAlign = 0
            var position = 12L
            while (position < 1024L * 1024L) {
                val ch = readExact(8); position += 8
                val id = String(ch, 0, 4, Charsets.US_ASCII); val size = le32(ch, 4)
                if (id != "data" && size > 1024L * 1024L) throw IOException("WAV chunk 过大或无效")
                if (id == "fmt ") {
                    val payload = readExact(size.toInt()); fmt = ch + payload
                    if (payload.size < 16) throw IOException("WAV fmt 区块不完整")
                    byteRate = le32(payload, 8); blockAlign = le16(payload, 12)
                    if (size and 1L == 1L) stream.read()
                    position += size + (size and 1L)
                } else if (id == "data") {
                    dataOffset = position; dataSize = size
                    break
                } else {
                    var remaining = size + (size and 1L)
                    while (remaining > 0) { val skipped = stream.skip(remaining); if (skipped > 0) remaining -= skipped else { if (stream.read() < 0) throw EOFException(); remaining-- } }
                    position += size + (size and 1L)
                }
            }
            if (fmt == null || dataOffset < 0 || dataSize < 0 || byteRate <= 0 || blockAlign <= 0) throw IOException("未找到可用的 WAV fmt/data 区块")
            return WavInfo(fmt!!, dataOffset, dataSize, byteRate, blockAlign)
        }
    }

    private fun writeLe32(out: DataOutputStream, value: Long) {
        out.writeByte((value and 255).toInt()); out.writeByte(((value shr 8) and 255).toInt())
        out.writeByte(((value shr 16) and 255).toInt()); out.writeByte(((value shr 24) and 255).toInt())
    }

    private fun queryName(uri: Uri): String {
        if (uri.scheme == "file") return uri.lastPathSegment ?: "audio"
        var name = uri.lastPathSegment ?: "音频文件"
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) name = it.getString(0) ?: name }
        return name
    }

    private fun discover() {
        status("正在搜索 DLNA 播放设备…")
        io.execute {
            try {
                val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                multicastLock = wifi.createMulticastLock("hifi-ssdp").apply { setReferenceCounted(true); acquire() }
                val socket = DatagramSocket().apply { soTimeout = 3500; broadcast = true }
                val msg = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n".toByteArray()
                socket.send(DatagramPacket(msg, msg.size, InetAddress.getByName("239.255.255.250"), 1900))
                val found = linkedMapOf<String, Renderer>()
                val until = System.currentTimeMillis() + 3500
                while (System.currentTimeMillis() < until) {
                    try {
                        val buf = ByteArray(8192); val packet = DatagramPacket(buf, buf.size); socket.receive(packet)
                        val response = String(packet.data, 0, packet.length)
                        val loc = Regex("(?im)^LOCATION:\\s*(.+)$").find(response)?.groupValues?.get(1)?.trim() ?: continue
                        if (!found.containsKey(loc)) parseRenderer(loc)?.let { found[loc] = it }
                    } catch (_: SocketTimeoutException) { break }
                }
                socket.close()
                synchronized(renderers) { renderers.clear(); renderers.addAll(found.values) }
                runOnUiThread {
                    val names = renderers.map { it.name }
                    deviceSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, if (names.isEmpty()) listOf("未发现播放设备") else names)
                    deviceSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                        override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
                        override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) { selected = renderers.getOrNull(position) }
                    }
                    selected = renderers.firstOrNull()
                }
                status(if (found.isEmpty()) "没有发现 DLNA 音箱，请检查 Wi-Fi 和音箱网络设置。" else "发现 ${found.size} 台播放设备")
            } catch (e: Exception) { status("搜索失败：${e.message}") }
        }
    }

    private fun parseRenderer(location: String): Renderer? {
        return try {
            val conn = URL(location).openConnection() as HttpURLConnection; conn.connectTimeout=3500; conn.readTimeout=3500
            val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware=false }.newDocumentBuilder().parse(conn.inputStream); conn.disconnect()
            val services = doc.getElementsByTagName("service")
            var control: String? = null; var type: String? = null
            var rcControl: String? = null; var rcType: String? = null
            var cmControl: String? = null; var cmType: String? = null
            for (i in 0 until services.length) {
                val e = services.item(i) as Element
                val st = e.getElementsByTagName("serviceType").item(0)?.textContent ?: continue
                val cu = e.getElementsByTagName("controlURL").item(0)?.textContent ?: continue
                if (st.contains("AVTransport")) { type=st; control=cu }
                if (st.contains("RenderingControl")) { rcType=st; rcControl=cu }
                if (st.contains("ConnectionManager")) { cmType=st; cmControl=cu }
            }
            val friendly = doc.getElementsByTagName("friendlyName").item(0)?.textContent ?: "DLNA 音箱"
            if (control == null || type == null) null else Renderer(friendly, location, URL(URL(location), control).toString(), type!!,
                rcControl?.let { URL(URL(location), it).toString() }, rcType,
                cmControl?.let { URL(URL(location), it).toString() }, cmType)
        } catch (_: Exception) { null }
    }

    private fun playToRenderer() {
        paused = false
        if (phoneCheck.isChecked) { playLocal(); return }
        val source = selectedUri
        if (source != null && isVideo(source) && videoAudio[source] == null) { extractThenPush(source); return }
        val r = selected; val uri = source?.let { videoAudio[it] ?: it }
        if (r == null) { status("请先搜索并选择 DLNA 音箱"); return }
        if (uri == null) { status("请先选择音乐文件"); return }
        val disc = sacdDisc
        val trackNumber = selectedCueTrack?.number
        if (disc == null && queryName(uri).substringAfterLast('.', "").equals("iso", true)) {
            status("ISO 尚未解析成功，请重新选择")
            return
        }
        status("正在建立原始文件网络传输…")
        startKeepAlive()
        val cueTrack = selectedCueTrack
        val songName = selectedName
        val request = playRequest.incrementAndGet()
        playIo.execute {
            if (request != playRequest.get()) return@execute
            try {
                stopAndWait(r)
                httpServer?.stopServer()
                val dsf = disc?.let { d -> DsfStream(d, d.tracks.first { it.number == trackNumber }) }
                val slice = if (dsf == null && cueTrack != null) {
                    if (!queryName(uri).substringAfterLast('.', "").equals("wav", true)) throw IOException("当前 CUE 分轨播放先支持 WAV 音频；FLAC 分轨将在后续版本加入")
                    val index = cueTracks.indexOfFirst { it.number == cueTrack.number }
                    val nextFrame = cueTracks.getOrNull(index + 1)?.startFrame
                    makeWavSlice(uri, cueTrack.startFrame, nextFrame)
                } else null
                val ext = if (dsf != null) "dsf" else if (slice != null) "wav" else queryName(uri).substringAfterLast('.', "").lowercase()
                val mime = rendererMime(r, ext, if (dsf != null) "audio/x-dsf" else if (slice != null) "audio/wav" else audioMime(uri, queryName(uri)))
                httpServer = LocalAudioServer(this, uri, mime, slice, dsf).also { it.start() }
                val host = wifiIpv4() ?: throw IOException("未获取到 Wi-Fi 地址。请确认手机已连接路由器，而不是仅开启移动数据。")
                val streamUrl = "http://$host:8765/audio.$ext?t=${System.currentTimeMillis()}"
                val title = xml(songName)
                val didl = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\"><item id=\"0\" parentID=\"-1\" restricted=\"1\"><dc:title>$title</dc:title><upnp:class>object.item.audioItem.musicTrack</upnp:class><res protocolInfo=\"http-get:*:$mime:*\">$streamUrl</res></item></DIDL-Lite>"
                retry { soap(r, "SetAVTransportURI", "<InstanceID>0</InstanceID><CurrentURI>${xml(streamUrl)}</CurrentURI><CurrentURIMetaData>${xml(didl)}</CurrentURIMetaData>") }
                retry { soap(r, "Play", "<InstanceID>0</InstanceID><Speed>1</Speed>") }
                activateMediaSession()
                status("已向 ${r.name} 发送播放命令。手机地址：$host；正在等待音箱读取文件…")
                Thread.sleep(700)
                val state = getTransportState(r)
                status("音箱反馈：$state。若没有声音，请检查音箱是否能访问手机的局域网地址 $host")
                val knownSeconds = when {
                    dsf != null -> (disc!!.tracks.first { it.number == trackNumber }.frameCount / 75).toLong()
                    slice != null -> slice.dataLength / readWavInfo(uri).byteRate
                    else -> 0L
                }
                io.execute { watchForTrackEnd(r, request, knownSeconds) }
            } catch (e: Exception) { status("播放失败：${e.message}") }
        }
    }

    /** 轮询音箱：一首播到结尾后自动切到下一首。新的播放请求或停止操作会结束监视。 */
    private fun watchForTrackEnd(r: Renderer, request: Int, knownSeconds: Long) {
        var duration = knownSeconds
        var position = 0L
        var playedMillis = 0L
        var last = android.os.SystemClock.elapsedRealtime()
        var wasPlaying = false
        var idleCount = 0
        var stuckCount = 0
        fun seconds(response: String, name: String): Long {
            val m = Regex("<$name>(\\d+):(\\d{2}):(\\d{2})").find(response) ?: return 0L
            return m.groupValues[1].toLong() * 3600 + m.groupValues[2].toLong() * 60 + m.groupValues[3].toLong()
        }
        while (request == playRequest.get()) {
            try {
                Thread.sleep(1000)
                val info = soap(r, "GetTransportInfo", "<InstanceID>0</InstanceID>")
                val state = Regex("<CurrentTransportState>(.*?)</CurrentTransportState>").find(info)?.groupValues?.get(1)?.trim()?.uppercase() ?: "UNKNOWN"
                val now = android.os.SystemClock.elapsedRealtime()
                val elapsed = now - last
                last = now
                // 位置查询失败不影响状态判断
                val where = try { soap(r, "GetPositionInfo", "<InstanceID>0</InstanceID>") } catch (_: IOException) { "" }
                val current = seconds(where, "RelTime")
                if (duration <= 0) duration = seconds(where, "TrackDuration")
                if (state == "PLAYING") {
                    wasPlaying = true; idleCount = 0; playedMillis += elapsed
                    stuckCount = if (current > 0 && current == position) stuckCount + 1 else 0
                    if (current > 0) position = current
                } else idleCount++
                val shownPosition = if (current > 0) current else position
                val shownDuration = duration
                runOnUiThread { if (request == playRequest.get()) nowView.update(state == "PLAYING", shownPosition, shownDuration) }
                if (!wasPlaying) continue

                val reached = maxOf(position, playedMillis / 1000)
                val nearEnd = duration > 0 && reached >= duration - 8
                val stopped = state == "STOPPED" || state == "NO_MEDIA_PRESENT"
                status("播放监视：$state  ${reached}秒 / ${duration}秒")
                val finished =
                    // 接近结尾后停下（有些音箱对 DSF 报告的不是 STOPPED）
                    (nearEnd && idleCount >= 3 && state != "PAUSED_PLAYBACK") ||
                    (duration > 0 && reached >= duration - 2 && idleCount >= 3) ||
                    // 仍报告“播放中”，但进度已停在结尾或明显超时
                    (duration > 0 && state == "PLAYING" && ((nearEnd && stuckCount >= 5) || playedMillis / 1000 >= duration + 10)) ||
                    (duration <= 0 && stopped && idleCount >= 2 && reached > 10)
                if (finished) {
                    runOnUiThread { if (request == playRequest.get()) playNextAutomatically() }
                    return
                }
                if (stopped && idleCount >= 3 && !nearEnd) {
                    status("播放在 ${reached}秒 / ${duration}秒 处停止，不自动切歌")
                    return
                }
            } catch (_: InterruptedException) { return }
            catch (_: Exception) { }   // 偶尔的网络超时，下一轮再查
        }
    }

    private fun playNextAutomatically() {
        val hasNext = if (cueTracks.isNotEmpty())
            cueTracks.indexOfFirst { it.number == selectedCueTrack?.number } < cueTracks.lastIndex
        else playlist.indexOfFirst { it.first == selectedUri } in 0 until playlist.lastIndex
        if (hasNext) changeCueTrack(1) else { status("全部曲目播放完毕"); deactivateMediaSession(); stopKeepAlive() }
    }

    private fun stopAndWait(r: Renderer) {
        try {
            soap(r, "Stop", "<InstanceID>0</InstanceID>")
            for (i in 0 until 25) {
                val info = soap(r, "GetTransportInfo", "<InstanceID>0</InstanceID>")
                if (info.contains(">STOPPED<") || info.contains(">NO_MEDIA_PRESENT<")) break
                Thread.sleep(200)
            }
        } catch (_: Exception) { }   // 空闲时有些音箱会拒绝 Stop
    }

    /** 音箱切换状态时可能暂时拒绝命令，稍等后重试。 */
    private fun retry(block: () -> Unit) {
        for (i in 1..4) {
            try { block(); return } catch (_: IOException) { Thread.sleep(500) }
        }
        block()
    }

    private fun transport(action: String) {
        paused = action == "Pause"
        if (phoneCheck.isChecked) {
            if (action == "Stop") { stopAll(); status("已停止") }
            else player?.let { if (action == "Pause") it.pause() else it.start() }
            return
        }
        val r=selected ?: run { status("请先搜索音箱"); return }
        if (action == "Stop") playRequest.incrementAndGet()
        io.execute {
            try {
                val extra=if(action=="Play") "<Speed>1</Speed>" else ""
                soap(r, action, "<InstanceID>0</InstanceID>$extra")
                if (action == "Play") { startKeepAlive(); activateMediaSession() }
                if (action == "Stop") { deactivateMediaSession(); stopKeepAlive() }
                status(when(action) { "Play" -> "已发送继续播放命令"; "Pause" -> "已发送暂停命令"; else -> "已发送停止命令" })
            } catch(e:Exception) { status("操作失败：${e.message}") }
        }
    }

    private fun changeCueTrack(delta: Int) {
        if (cueTracks.isNotEmpty()) {
            val current = selectedCueTrack ?: cueTracks.first()
            val index = cueTracks.indexOfFirst { it.number == current.number }
            val next = (index + delta).coerceIn(0, cueTracks.lastIndex)
            if (next == index) { status(if (delta > 0) "已经是最后一首" else "已经是第一首"); return }
            selectedCueTrack = cueTracks[next]
            currentPositionSeconds = 0L
            cueSpinner.setSelection(next)
            selectedName = selectedCueTrack!!.title
            songText.text = selectedName
            playToRenderer()
            return
        }
        if (playlist.size == 1) { status("已经是最后一首：当前只选了 1 个文件，请长按文件多选后再切歌"); return }
        if (playlist.isEmpty()) { status("请先选择一首歌曲，或一次选择多首歌曲建立播放列表"); return }
        val index = playlist.indexOfFirst { it.first == selectedUri }
        val next = (index + delta).coerceIn(0, playlist.lastIndex)
        if (next == index) { status(if (delta > 0) "已经是最后一首" else "已经是第一首"); return }
        selectedUri = playlist[next].first
        currentPositionSeconds = 0L
        selectedName = playlist[next].second
        songText.text = selectedName
        cueSpinner.setSelection(next)
        playToRenderer()
    }

    private fun seekBy(deltaSeconds: Long) {
        if (phoneCheck.isChecked) {
            player?.let { it.seekTo((it.currentPosition + deltaSeconds.toInt() * 1000).coerceAtLeast(0)) }
            return
        }
        val r = selected ?: run { status("请先搜索音箱"); return }
        io.execute {
            try {
                val response = soap(r, "GetPositionInfo", "<InstanceID>0</InstanceID>")
                val rel = Regex("<RelTime>(\\d{2}):(\\d{2}):(\\d{2})</RelTime>").find(response)
                val current = rel?.let { it.groupValues[1].toLong()*3600 + it.groupValues[2].toLong()*60 + it.groupValues[3].toLong() } ?: currentPositionSeconds
                val target = (current + deltaSeconds).coerceAtLeast(0)
                val h = target / 3600; val m = (target % 3600) / 60; val sec = target % 60
                val time = "%02d:%02d:%02d".format(h, m, sec)
                soap(r, "Seek", "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>$time</Target>")
                currentPositionSeconds = target
                status("已跳转到 $time")
            } catch (e: Exception) { status("快进/快退失败：音箱可能不支持该音频的时间定位：${e.message}") }
        }
    }

    private fun setupMediaSession() {
        mediaSession = MediaSession(this, "HiFiMusicSession").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { transport("Play") }
                override fun onPause() { transport("Pause") }
                override fun onSkipToNext() { changeCueTrack(1) }
                override fun onSkipToPrevious() { changeCueTrack(-1) }
            })
            setPlaybackToRemote(object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, 100, 50) {
                override fun onSetVolumeTo(volume: Int) { setRemoteVolume(volume) }
                override fun onAdjustVolume(direction: Int) {
                    if (direction != 0) adjustRendererVolume(if (direction > 0) 2 else -2)
                }
            })
        }
    }

    private fun setRemoteVolume(value: Int) {
        val r = selected ?: return
        volumeIo.execute {
            try { setRendererVolume(r, value.coerceIn(0, 100)); runOnUiThread { volumeText.text = "音箱音量：${value.coerceIn(0,100)} / 100" } }
            catch (e: Exception) { status("音箱音量调整失败：${e.message}") }
        }
    }

    private fun activateMediaSession() {
        mediaSession?.apply {
            setPlaybackState(PlaybackState.Builder().setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS).setState(PlaybackState.STATE_PLAYING, currentPositionSeconds * 1000, 1f).build())
            isActive = true
        }
    }

    private fun deactivateMediaSession() { mediaSession?.isActive = false }

    private fun startKeepAlive() {
        val intent = Intent(this, PlaybackKeepAliveService::class.java).setAction(PlaybackKeepAliveService.ACTION_START)
        if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
    }

    private fun stopKeepAlive() {
        try { startService(Intent(this, PlaybackKeepAliveService::class.java).setAction(PlaybackKeepAliveService.ACTION_STOP)) } catch (_: Exception) {}
    }
    private fun checkPlaybackState() {
        val r = selected ?: run { status("请先搜索并选择音箱"); return }
        io.execute { try { status("音箱播放状态：${getTransportState(r)}") } catch (e: Exception) { status("读取播放状态失败：${e.message}") } }
    }
    private fun getTransportState(r: Renderer): String {
        val response = soap(r, "GetTransportInfo", "<InstanceID>0</InstanceID>")
        val state = Regex("<CurrentTransportState>(.*?)</CurrentTransportState>", RegexOption.DOT_MATCHES_ALL).find(response)?.groupValues?.get(1)
        return when (state?.uppercase()) {
            "PLAYING" -> "正在播放"
            "PAUSED_PLAYBACK" -> "已暂停"
            "STOPPED" -> "已停止"
            "TRANSITIONING" -> "正在切换"
            else -> state ?: "设备已响应，但未返回状态"
        }
    }
    private fun soap(r: Renderer, action: String, body: String): String {
        val envelope = "<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:$action xmlns:u=\"${r.serviceType}\">$body</u:$action></s:Body></s:Envelope>"
        val c=URL(r.controlUrl).openConnection() as HttpURLConnection
        c.requestMethod="POST"; c.connectTimeout=5000; c.readTimeout=5000; c.doOutput=true
        c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
        c.setRequestProperty("SOAPACTION", "\"${r.serviceType}#$action\"")
        c.outputStream.use { it.write(envelope.toByteArray(Charsets.UTF_8)) }
        val code=c.responseCode
        val response = try {
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        } finally { c.disconnect() }
        if(code !in 200..299) {
            val fault = Regex("<\\w*:?errorDescription>(.*?)</\\w*:?errorDescription>", RegexOption.DOT_MATCHES_ALL).find(response)?.groupValues?.get(1)
            throw IOException("UPnP $action 返回 HTTP $code" + (fault?.let { "：$it" } ?: "。请检查音箱支持情况。"))
        }
        return response
    }
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (phoneCheck.isChecked) return super.dispatchKeyEvent(event)
        if (mediaSession?.isActive == true && selected != null && (event.keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (event.action == android.view.KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                val delta = if (event.keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP) 2 else -2
                adjustRendererVolume(delta)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun adjustRendererVolume(delta: Int) {
        val r = selected ?: run { status("请先搜索并选择 Naim 音箱"); return }
        volumeIo.execute {
            try {
                val current = getRendererVolume(r)
                val next = (current + delta).coerceIn(0, 100)
                setRendererVolume(r, next)
                runOnUiThread { volumeText.text = "音箱音量：$next / 100" }
                status("已将音箱音量调整为 $next")
            } catch (e: Exception) { status("音箱不支持或未开放 DLNA 音量控制：${e.message}") }
        }
    }

    private fun readRendererVolume() {
        val r = selected ?: run { status("请先搜索并选择 Naim 音箱"); return }
        io.execute { try { val v = getRendererVolume(r); runOnUiThread { volumeText.text = "音箱音量：$v / 100" }; status("已读取音箱音量") } catch (e: Exception) { status("读取音箱音量失败：${e.message}") } }
    }

    private fun getRendererVolume(r: Renderer): Int {
        val url = r.renderingControlUrl ?: throw IOException("设备未公布 RenderingControl 服务")
        val type = r.renderingControlType ?: throw IOException("缺少 RenderingControl 服务类型")
        val response = soapService(url, type, "GetVolume", "<InstanceID>0</InstanceID><Channel>Master</Channel>")
        return Regex("<CurrentVolume>(\\d+)</CurrentVolume>").find(response)?.groupValues?.get(1)?.toInt()
            ?: throw IOException("音箱没有返回音量值")
    }

    private fun setRendererVolume(r: Renderer, volume: Int) {
        val url = r.renderingControlUrl ?: throw IOException("设备未公布 RenderingControl 服务")
        val type = r.renderingControlType ?: throw IOException("缺少 RenderingControl 服务类型")
        soapService(url, type, "SetVolume", "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>$volume</DesiredVolume>")
    }

    private fun soapService(url: String, serviceType: String, action: String, body: String): String {
        val envelope = "<?xml version=\"1.0\" encoding=\"utf-8\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:$action xmlns:u=\"$serviceType\">$body</u:$action></s:Body></s:Envelope>"
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.connectTimeout = 5000; c.readTimeout = 5000; c.doOutput = true
        c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
        c.setRequestProperty("SOAPACTION", "\"$serviceType#$action\"")
        c.outputStream.use { it.write(envelope.toByteArray(Charsets.UTF_8)) }
        val code = c.responseCode
        val response = try { (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: "" } finally { c.disconnect() }
        if (code !in 200..299) throw IOException("UPnP $action 返回 HTTP $code")
        return response
    }

    /** 优先使用音箱自己声明的 MIME 写法；查询失败时用默认值。 */
    private fun rendererMime(r: Renderer, ext: String, fallback: String): String {
        val choices = when (ext) {
            "dsf" -> listOf("audio/x-dsf", "audio/dsf", "audio/x-dsd", "audio/dsd")
            "flac" -> listOf("audio/flac", "audio/x-flac")
            else -> return fallback
        }
        return try {
            val info = soapService(r.connectionManagerUrl!!, r.connectionManagerType!!, "GetProtocolInfo", "")
            val supported = info.split(',').mapNotNull { it.split(':').getOrNull(2)?.lowercase() }.toSet()
            choices.firstOrNull { it in supported } ?: fallback
        } catch (_: Exception) { fallback }
    }

    private fun audioMime(uri: Uri, name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "wav", "wave" -> "audio/wav"
            "flac" -> "audio/flac"
            "mp3" -> "audio/mpeg"
            "m4a", "mp4" -> "audio/mp4"
            "aac" -> "audio/aac"
            "aiff", "aif" -> "audio/aiff"
            "ape" -> "audio/x-ape"
            "dsf" -> "audio/x-dsf"
            "dff" -> "audio/x-dff"
            else -> contentResolver.getType(uri) ?: "application/octet-stream"
        }
    }
    private fun xml(s:String)=s.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;").replace("'","&apos;")
    private fun wifiIpv4(): String? {
        // Prefer Android's Wi-Fi interface address. The previous generic interface scan could
        // accidentally choose a VPN/tunnel address that the Naim speaker cannot reach.
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val ip = wifi.connectionInfo?.ipAddress ?: 0
            if (ip != 0) {
                val address = InetAddress.getByAddress(byteArrayOf(
                    (ip and 0xff).toByte(), ((ip shr 8) and 0xff).toByte(),
                    ((ip shr 16) and 0xff).toByte(), ((ip shr 24) and 0xff).toByte()
                ))
                if (address is Inet4Address && !address.isLoopbackAddress) return address.hostAddress
            }
        } catch (_: Exception) { }
        // Fallback: prefer wlan interfaces over VPN/tunnel interfaces.
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .sortedBy { if (it.name.startsWith("wlan", true) || it.name.startsWith("wifi", true)) 0 else 1 }
            interfaces.asSequence().flatMap { it.inetAddresses.toList().asSequence() }
                .filterIsInstance<Inet4Address>().firstOrNull { !it.isLoopbackAddress }?.hostAddress
        } catch (_: Exception) { null }
    }
    override fun onDestroy() { ui.removeCallbacksAndMessages(null); player?.release(); httpServer?.stopServer(); try { multicastLock?.release() } catch (_:Exception) {}; mediaSession?.release(); io.shutdownNow(); playIo.shutdownNow(); volumeIo.shutdownNow(); super.onDestroy() }
}

private class LocalAudioServer(private val context: Context, private val uri: Uri, private val mimeType: String, private val slice: WavSlice? = null, private val dsf: DsfStream? = null) {
    @Volatile private var running=false
    private var server: ServerSocket?=null
    private val clients = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<Socket, Boolean>())
    fun start() {
        server=ServerSocket().apply { reuseAddress = true; bind(java.net.InetSocketAddress("0.0.0.0", 8765), 8) }; running=true
        Thread {
            while(running) try { val client=server!!.accept(); clients.add(client); Thread { try { serve(client) } finally { clients.remove(client) } }.start() } catch (_:Exception) { if(running) continue }
        }.start()
    }
    private fun serve(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 15000
                val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.US_ASCII))
                val first = reader.readLine() ?: return
                var range: String? = null
                while (true) {
                    val h = reader.readLine() ?: break
                    if (h.isEmpty()) break
                    if (h.startsWith("Range:", true)) range = h.substringAfter(':').trim()
                }
                val method = first.substringBefore(' ').uppercase()
                val out = s.getOutputStream()
                if (method != "GET" && method != "HEAD") {
                    out.write("HTTP/1.1 405 Method Not Allowed\r\nAllow: GET, HEAD\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    out.flush()
                    return
                }
                val fileSize = if (dsf != null) dsf.size else context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                val prefix = slice?.header ?: ByteArray(0)
                val sourceOffset = slice?.sourceOffset ?: 0L
                val sourceLength = slice?.dataLength ?: fileSize
                val size = if (slice != null) prefix.size.toLong() + sourceLength else fileSize
                var start = 0L
                var end = if (size > 0) size - 1 else -1L
                var partial = false
                if (range != null && size > 0) {
                    val spec = range!!.removePrefix("bytes=").trim()
                    val left = spec.substringBefore('-', "").toLongOrNull()
                    val right = spec.substringAfter('-', "").toLongOrNull()
                    if (spec.startsWith("-")) { val suffix = right ?: 0L; if (suffix <= 0L) throw IOException("无效的 Range 请求"); start = (size - suffix).coerceAtLeast(0L); end = size - 1 }
                    else { start = left ?: 0L; end = right?.coerceAtMost(size - 1) ?: (size - 1) }
                    if (start >= size || end < start) {
                        out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$size\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray()); out.flush(); return
                    }
                    partial = true
                }
                val length = if (size >= 0) end - start + 1 else -1L
                val statusLine = if (partial) "206 Partial Content" else "200 OK"
                val headers = StringBuilder("HTTP/1.1 $statusLine\r\n").append("Content-Type: $mimeType\r\n").append("Accept-Ranges: bytes\r\n").append("Connection: close\r\n").append("Cache-Control: no-cache\r\n")
                if (length >= 0) headers.append("Content-Length: $length\r\n")
                if (partial) headers.append("Content-Range: bytes $start-$end/$size\r\n")
                headers.append("\r\n"); out.write(headers.toString().toByteArray(Charsets.US_ASCII)); out.flush()
                if (method == "HEAD") return
                if (dsf != null) {
                    openRandomReader(context, uri) { dsf.write(it, start, end, out) }
                    return
                }
                var remaining = length
                if (prefix.isNotEmpty() && start < prefix.size) {
                    val prefixEnd = minOf(end + 1, prefix.size.toLong())
                    val prefixStart = start.toInt()
                    val prefixCount = (prefixEnd - start).toInt()
                    if (prefixCount > 0) { out.write(prefix, prefixStart, prefixCount); remaining -= prefixCount }
                }
                val virtualAudioStart = maxOf(start, prefix.size.toLong())
                if (end + 1 > virtualAudioStart) {
                    val skipTo = sourceOffset + (virtualAudioStart - prefix.size)
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        var skipped = 0L
                        while (skipped < skipTo) { val n = input.skip(skipTo - skipped); if (n > 0) skipped += n else { if (input.read() < 0) throw EOFException("音频数据提前结束"); skipped++ } }
                        var left = if (length >= 0) end - virtualAudioStart + 1 else Long.MAX_VALUE
                        val buffer = ByteArray(64 * 1024)
                        while (left > 0) { val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt()); if (n < 0) break; out.write(buffer, 0, n); left -= n }
                        out.flush()
                    } ?: throw IOException("无法打开所选音乐文件")
                }
            } catch (_: Exception) {
                // Client disconnects are normal when a renderer probes or cancels a resource.
            }
        }
    }
    fun stopServer() { running=false; try { server?.close() } catch (_:Exception) {}; clients.forEach { try { it.close() } catch (_:Exception) {} } }
}

private fun <T> openRandomReader(context: Context, uri: Uri, block: (RandomReader) -> T): T {
    val descriptor = context.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("无法打开 ISO 文件")
    descriptor.use { pfd ->
        FileInputStream(pfd.fileDescriptor).use { stream ->
            val channel = stream.channel
            return block(RandomReader { position, buffer, length ->
                val target = java.nio.ByteBuffer.wrap(buffer, 0, length)
                while (target.hasRemaining()) {
                    if (channel.read(target, position + target.position()) < 0) throw EOFException("ISO 文件不完整")
                }
            })
        }
    }
}
