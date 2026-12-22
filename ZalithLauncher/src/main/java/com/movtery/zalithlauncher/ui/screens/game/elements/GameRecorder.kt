/* Larp Launcher (GPLv3): grava só a imagem do jogo, sem botões nem cursor. Sem áudio. */
package com.movtery.zalithlauncher.ui.screens.game.elements

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.MediaStore
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.material3.Surface as ComposeSurface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.File

object GameRecorder {
    var recording by mutableStateOf(false)
        private set
    private val main = Handler(Looper.getMainLooper())
    private var stopAction: (() -> Unit)? = null

    fun prefs(c: Context) = c.getSharedPreferences("larp_recorder", Context.MODE_PRIVATE)

    fun stop() {
        stopAction?.invoke()
        stopAction = null
        recording = false
    }

    private fun Context.activity(): Activity? =
        this as? Activity ?: (this as? ContextWrapper)?.baseContext?.activity()

    /** O maior TextureView da janela é o do jogo */
    private fun find(v: View): List<TextureView> = when (v) {
        is TextureView -> listOf(v)
        is ViewGroup -> (0 until v.childCount).flatMap { find(v.getChildAt(it)) }
        else -> emptyList()
    }

    fun start(context: Context) {
        if (recording) return
        val view = context.activity()?.window?.decorView
            ?.let { root -> find(root).maxByOrNull { it.width * it.height } }
        if (view == null || !view.isAvailable || view.height == 0) {
            toast(context, "Abra o jogo para gravar")
            return
        }
        val p = prefs(context)
        val height = p.getInt("res", 720)
        val width = (height * view.width / view.height) / 16 * 16
        val fps = p.getInt("fps", 30)
        val app = context.applicationContext
        var codec: MediaCodec? = null
        try {
            val format = MediaFormat.createVideoFormat("video/avc", width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, p.getInt("mbps", 8) * 1_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val enc = MediaCodec.createEncoderByType("video/avc")
            codec = enc
            enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val input = enc.createInputSurface()
            enc.start()
            run(app, view, enc, input, width, height, fps)
        } catch (e: Exception) {
            codec?.release()
            toast(app, "Seu aparelho não aceitou essa configuração")
        }
    }

    private fun run(app: Context, view: TextureView, codec: MediaCodec, input: Surface, w: Int, h: Int, fps: Int) {
        val name = "Larp_${System.currentTimeMillis()}.mp4"
        var uri: android.net.Uri? = null
        val muxer: MediaMuxer
        var pfd: android.os.ParcelFileDescriptor? = null
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/LarpLauncher")
            }
            uri = app.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)!!
            pfd = app.contentResolver.openFileDescriptor(uri, "rw")!!
            muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } else {
            muxer = MediaMuxer(File(app.getExternalFilesDir(null), name).path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        }

        val thread = HandlerThread("larp-rec").apply { start() }
        val worker = Handler(thread.looper)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val info = MediaCodec.BufferInfo()
        var track = -1
        var busy = false

        fun drain(end: Boolean) {
            if (end) codec.signalEndOfInputStream()
            var waits = 0
            while (true) {
                val i = codec.dequeueOutputBuffer(info, if (end) 10_000 else 0)
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                } else if (i >= 0) {
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (track >= 0 && info.size > 0 && !config) {
                        muxer.writeSampleData(track, codec.getOutputBuffer(i)!!, info)
                    }
                    codec.releaseOutputBuffer(i, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                } else if (!end || ++waits > 100) return
            }
        }

        val interval = 1_000_000_000L / fps
        var next = System.nanoTime()
        val tick = object : Runnable {
            override fun run() {
                if (!view.isAvailable || !view.isAttachedToWindow) return stop()
                if (!busy) {
                    busy = true
                    view.getBitmap(bitmap)
                    worker.post {
                        try {
                            val canvas = input.lockHardwareCanvas()
                            canvas.drawBitmap(bitmap, null, Rect(0, 0, w, h), null)
                            input.unlockCanvasAndPost(canvas)
                            drain(false)
                        } catch (e: Exception) {
                            main.post { stop() }
                        }
                        main.post { busy = false }
                    }
                }
                next = maxOf(next + interval, System.nanoTime())
                main.postDelayed(this, (next - System.nanoTime()) / 1_000_000)
            }
        }

        stopAction = {
            main.removeCallbacks(tick)
            worker.post {
                val ok = runCatching { drain(true); muxer.stop() }.isSuccess
                runCatching { codec.stop() }
                codec.release()
                input.release()
                runCatching { muxer.release() }
                pfd?.close()
                if (!ok) uri?.let { app.contentResolver.delete(it, null, null) }
                main.post { toast(app, if (ok) "Vídeo salvo" else "A gravação falhou") }
                thread.quitSafely()
            }
        }
        recording = true
        main.post(tick)
    }

    private fun toast(c: Context, text: String) = Toast.makeText(c, text, Toast.LENGTH_SHORT).show()
}

@Composable
fun RecorderPanel(showButton: Boolean = true) {
    val context = LocalContext.current
    val prefs = remember { GameRecorder.prefs(context) }
    ComposeSurface(modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(text = "Gravação (sem botões, cursor e áudio)", style = MaterialTheme.typography.titleSmall)
            listOf(
                Triple("res", "Resolução (p)", listOf(480, 720, 1080)),
                Triple("fps", "FPS", listOf(30, 60, 120)),
                Triple("mbps", "Bitrate (Mbps)", listOf(4, 8, 16, 32))
            ).forEach { (key, label, options) ->
                var value by remember {
                    mutableIntStateOf(prefs.getInt(key, if (key == "res") 720 else if (key == "fps") 30 else 8))
                }
                Text(text = label, style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    options.forEach { option ->
                        FilterChip(
                            selected = value == option,
                            enabled = !GameRecorder.recording,
                            onClick = { value = option; prefs.edit().putInt(key, option).apply() },
                            label = { Text(option.toString()) }
                        )
                    }
                }
            }
            if (showButton) {
                Button(onClick = { if (GameRecorder.recording) GameRecorder.stop() else GameRecorder.start(context) }) {
                    Text(if (GameRecorder.recording) "Parar gravação" else "Gravar")
                }
            }
        }
    }
}
