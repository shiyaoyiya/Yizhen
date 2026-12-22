package com.yizhen.frame

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.yizhen.frame.media.FrameExporter
import com.yizhen.frame.media.FrameSaver
import com.yizhen.frame.media.VideoProbe
import com.yizhen.frame.model.CaptureItem
import com.yizhen.frame.model.FrameSpec
import com.yizhen.frame.model.OutputSizes
import com.yizhen.frame.model.SnackEvent
import com.yizhen.frame.model.VideoInfo
import com.yizhen.frame.session.FrameSession
import com.yizhen.frame.util.FileNames
import com.yizhen.frame.util.TimeCodes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class YizhenViewModel(private val app: Application) : AndroidViewModel(app) {

    var session by mutableStateOf<FrameSession?>(null)
        private set
    var opening by mutableStateOf(false)
        private set
    var errorMessage by mutableStateOf<String?>(null)
    var snack by mutableStateOf<SnackEvent?>(null)
    var viewingCapture by mutableStateOf<CaptureItem?>(null)

    private var openJob: Job? = null

    fun openVideo(uri: Uri) {
        if (opening) return
        opening = true
        errorMessage = null
        openJob?.cancel()
        openJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { VideoProbe.probe(app, uri) }
            }
            opening = false
            result.onSuccess { info -> startSession(info) }
                .onFailure { t ->
                    errorMessage = "无法识别该视频：${t.message ?: t.javaClass.simpleName}"
                }
        }
    }

    private fun startSession(info: VideoInfo) {
        val old = session
        session = null
        old?.release()
        session = FrameSession(app, info, viewModelScope)
    }

    fun closeSession() {
        val s = session ?: return
        session = null
        s.release()
    }

    fun step(delta: Int) = session?.step(delta)

    fun setFrame(index: Int) = session?.seekToFrame(index)

fun setScrubbing(active: Boolean) = session?.updateScrubbing(active)

    fun save(spec: FrameSpec) {
        val s = session ?: return
        if (s.savingSpec != null) return
        val index = s.frameIndex
        val pts = s.info.framePtsUs.getOrNull(index) ?: return
        s.savingSpec = spec
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val stamp = TimeCodes.fileStamp(s.info, index)
                    val timecode = TimeCodes.display(s.info, index)
                    val jpeg = FrameExporter.exportJpeg(app, s.info, pts, spec, 95)
                    val baseName = FileNames.build(s.info.displayName, stamp, spec)
                    val saved = FrameSaver.saveJpeg(app, jpeg.bytes, baseName)
                    val thumb = FrameSaver.decodeSampled(app, saved.uri, 240)
                    CaptureItem(
                        id = System.nanoTime(),
                        uri = saved.uri,
                        thumb = thumb?.asImageBitmap(),
                        title = saved.fileName,
                        specLine = "${spec.label} · ${jpeg.width}×${jpeg.height}",
                        timecode = timecode,
                        filePath = saved.displayPath,
                        engine = jpeg.engine,
                    )
                }
            }
            s.savingSpec = null
            result.onSuccess { item ->
                if (session === s) {
                    s.captures.add(0, item)
                    snack = SnackEvent("已保存到相册 ${FrameSaver.ALBUM_DIR}", item)
                }
            }.onFailure { t ->
                errorMessage = "保存失败：${t.message ?: t.javaClass.simpleName}"
            }
        }
    }

    fun deleteCapture(item: CaptureItem) {
        val s = session ?: return
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { FrameSaver.delete(app, item.uri) }
            if (ok) {
                s.captures.remove(item)
                if (viewingCapture?.id == item.id) viewingCapture = null
            } else {
                errorMessage = "删除失败：系统相册拒绝删除该文件"
            }
        }
    }

    fun shareCapture(context: Context, item: CaptureItem) {
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(Intent.EXTRA_STREAM, item.uri)
                clipData = android.content.ClipData.newUri(context.contentResolver, item.title, item.uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "分享帧画面"))
        } catch (t: Throwable) {
            errorMessage = "无法调起分享：${t.message ?: t.javaClass.simpleName}"
        }
    }

    fun dismissSnack(id: Long) {
        if (snack?.id == id) snack = null
    }

    fun outputSizeLabel(info: VideoInfo, spec: FrameSpec): String {
        val size = OutputSizes.displaySize(info, spec)
        return "${size.width}×${size.height}"
    }

    override fun onCleared() {
        super.onCleared()
        session?.release()
    }

    companion object {
        fun factory(app: Application): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T = YizhenViewModel(app) as T
        }
    }
}