package app.videobanner

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.InputType
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import java.io.File
import kotlin.concurrent.thread

class MainActivity : Activity() {
    private val videos = mutableListOf<Uri>()
    private var banner: Uri? = null
    private var transformer: Transformer? = null
    private var temp: File? = null
    private var running = false
    private var run = 0 // номер запуска: отсекает колбэки после "Стоп"
    private var index = 0
    private var done = 0
    private val errors = mutableListOf<String>()
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var videoInfo: TextView
    private lateinit var bannerInfo: TextView
    private lateinit var seconds: EditText
    private lateinit var status: TextView
    private lateinit var bar: ProgressBar
    private lateinit var addButton: Button
    private lateinit var clearButton: Button
    private lateinit var bannerButton: Button
    private lateinit var startButton: Button
    private lateinit var stopButton: Button

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 40, 40, 40)
            fitsSystemWindows = true
        }
        fun text(value: String) = TextView(this).also {
            it.text = value
            it.setPadding(0, 16, 0, 16)
            root.addView(it)
        }
        fun button(value: String, action: () -> Unit) = Button(this).also {
            it.text = value
            it.setOnClickListener { action() }
            root.addView(it)
        }
        addButton = button("Добавить видео") { pick(1, "video/*", true) }
        clearButton = button("Очистить список") { videos.clear(); showVideos() }
        videoInfo = text("Видео не выбраны")
        bannerButton = button("Выбрать баннер (видео или картинка)") { pick(2, "*/*", false) }
        bannerInfo = text("Баннер не выбран")
        text("Секунд для баннера-картинки (видео играет целиком):")
        seconds = EditText(this).also {
            it.setText("5")
            it.inputType = InputType.TYPE_CLASS_NUMBER
            root.addView(it)
        }
        startButton = button("Старт") { start() }
        stopButton = button("Стоп") { stop() }
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        root.addView(bar)
        status = text("Результат сохраняется в Movies/VideoBanner")
        setBusy(false)
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun pick(code: Int, type: String, many: Boolean) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(type)
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, many)
        if (code == 2) intent.putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("video/*", "image/*"))
        startActivityForResult(intent, code)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        val clip = data.clipData
        val uris = if (clip != null) List(clip.itemCount) { clip.getItemAt(it).uri }
        else listOfNotNull(data.data)
        if (requestCode == 1) {
            videos.addAll(uris.filter { it !in videos })
            showVideos()
        } else {
            banner = uris.firstOrNull()
            bannerInfo.text = banner?.let { nameOf(it) } ?: "Баннер не выбран"
        }
    }

    private fun showVideos() {
        videoInfo.text = if (videos.isEmpty()) "Видео не выбраны"
        else "Выбрано: ${videos.size}\n" + videos.joinToString("\n") { nameOf(it) }
    }

    private fun nameOf(uri: Uri): String =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "video"

    private fun durationMs(uri: Uri): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(this, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLong() ?: 0L
        } finally {
            retriever.release()
        }
    }

    private fun setBusy(busy: Boolean) {
        listOf(addButton, clearButton, bannerButton, startButton).forEach { it.isEnabled = !busy }
        seconds.isEnabled = !busy
        stopButton.isEnabled = busy
        if (busy) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun start() {
        if (videos.isEmpty() || banner == null) {
            status.text = "Выберите видео и баннер"
            return
        }
        running = true
        run++
        index = 0
        done = 0
        errors.clear()
        setBusy(true)
        next()
    }

    private fun stop() {
        running = false
        run++
        handler.removeCallbacksAndMessages(null)
        transformer?.cancel()
        transformer = null
        temp?.delete()
        setBusy(false)
        status.text = "Остановлено. Готово: $done"
    }

    private fun next() {
        if (!running) return
        if (index >= videos.size) {
            running = false
            setBusy(false)
            bar.progress = 100
            status.text = "Готово: $done, ошибок: ${errors.size}\n" + errors.joinToString("\n")
            return
        }
        bar.progress = 0
        status.text = "${index + 1} из ${videos.size}: ${nameOf(videos[index])}"
        try {
            export(videos[index], banner!!)
        } catch (e: Exception) {
            fail(e.message)
        }
    }

    private fun fail(message: String?) {
        temp?.delete()
        errors.add("${nameOf(videos[index])}: ${message ?: "ошибка"}")
        index++
        handler.post { next() }
    }

    private fun item(media: MediaItem, layout: Int): EditedMediaItem.Builder {
        val frame = Presentation.createForWidthAndHeight(1920, 1080, layout)
        return EditedMediaItem.Builder(media).setEffects(Effects(listOf(), listOf(frame)))
    }

    private fun part(uri: Uri, fromMs: Long, toMs: Long): EditedMediaItem {
        val clip = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionMs(fromMs)
            .setEndPositionMs(toMs)
            .build()
        val media = MediaItem.Builder().setUri(uri).setClippingConfiguration(clip).build()
        return item(media, Presentation.LAYOUT_SCALE_TO_FIT).build()
    }

    private fun bannerItem(uri: Uri): EditedMediaItem {
        val type = contentResolver.getType(uri) ?: ""
        val media = MediaItem.Builder().setUri(uri)
        val isImage = type.startsWith("image/")
        if (isImage) {
            val s = (seconds.text.toString().toLongOrNull() ?: 5L).coerceIn(1L, 600L)
            media.setMimeType(type).setImageDurationMs(s * 1000)
        }
        // Баннер растягивается до краёв кадра 16:9
        val builder = item(media.build(), Presentation.LAYOUT_STRETCH_TO_FIT)
        if (isImage) {
            val s = (seconds.text.toString().toLongOrNull() ?: 5L).coerceIn(1L, 600L)
            builder.setDurationUs(s * 1_000_000).setFrameRate(30)
        }
        return builder.build()
    }

    private fun export(video: Uri, bannerUri: Uri) {
        val duration = durationMs(video)
        require(duration >= 1000) { "Видео короче секунды или не читается" }
        val mid = duration / 2
        val sequence = EditedMediaItemSequence(
            listOf(part(video, 0, mid), bannerItem(bannerUri), part(video, mid, duration))
        )
        val composition = Composition.Builder(sequence)
            .experimentalSetForceAudioTrack(true) // тишина там, где нет звука
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()
        val output = File(cacheDir, "export.mp4").also { it.delete() }
        temp = output
        val current = run
        val name = nameOf(video).substringBeforeLast('.') + "_banner.mp4"

        val worker = Transformer.Builder(this)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    if (current != run) return
                    transformer = null
                    status.text = "Сохраняю $name"
                    stopButton.isEnabled = false
                    thread {
                        val result = runCatching { save(output, name) }
                        runOnUiThread {
                            stopButton.isEnabled = true
                            result.onSuccess { done++; index++; output.delete(); next() }
                                .onFailure { fail(it.message) }
                        }
                    }
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    if (current != run) return
                    transformer = null
                    fail(exportException.errorCodeName)
                }
            })
            .build()
        transformer = worker
        worker.start(composition, output.absolutePath)
        watch(worker)
    }

    private fun watch(worker: Transformer) {
        handler.postDelayed({
            if (transformer === worker) {
                val holder = ProgressHolder()
                if (worker.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    bar.progress = holder.progress
                }
                watch(worker)
            }
        }, 500)
    }

    private fun save(file: File, name: String) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/VideoBanner")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Не удалось создать файл")
        try {
            contentResolver.openOutputStream(uri)!!.use { out ->
                file.inputStream().use { it.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
    }

    override fun onDestroy() {
        run++
        handler.removeCallbacksAndMessages(null)
        transformer?.cancel()
        super.onDestroy()
    }
}
