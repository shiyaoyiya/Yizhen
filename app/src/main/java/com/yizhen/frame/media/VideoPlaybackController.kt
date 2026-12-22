package com.yizhen.frame.media

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.view.Surface
import android.view.TextureView
import com.yizhen.frame.model.VideoInfo

/**
 * 工作台里的视频播放预览：用平台 MediaPlayer 把画面输出到 TextureView 的 Surface。
 * 暂停时由界面抓取 TextureView 当前画面作为预览帧，再回到精确的单帧解码。
 */
class VideoPlaybackController(
    context: Context,
    private val info: VideoInfo,
) {
    private val appContext = context.applicationContext
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var attachedTexture: SurfaceTexture? = null
    private var attachedView: TextureView? = null
    private var prepared = false
    private var pendingStartUs: Long? = null
    private var pendingStartAfterSeek = false
    private var released = false
    private var frameCallback: (() -> Unit)? = null

    @Volatile
    var playing = false
        private set
    @Volatile
    var completed = false
        private set
    @Volatile
    var errored = false
        private set

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
            attachSurface(st)
        }

        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit

        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
            if (attachedTexture === st) {
                attachedTexture = null
                detachSurface()
            }
            return true
        }

        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
            val cb = frameCallback
            if (cb != null) {
                frameCallback = null
                cb()
            }
        }
    }

    fun attach(view: TextureView, onFirstFrame: (() -> Unit)? = null) {
        if (released) return
        if (attachedView === view && attachedTexture != null) return
        attachedView?.let { old ->
            if (old.surfaceTextureListener === surfaceListener) old.surfaceTextureListener = null
        }
        frameCallback = onFirstFrame
        attachedView = view
        view.surfaceTextureListener = surfaceListener
        val st = view.surfaceTexture
        if (st != null) attachSurface(st)
    }

    fun detach(view: TextureView) {
        if (attachedView === view) {
            view.surfaceTextureListener = null
            attachedView = null
            attachedTexture = null
            frameCallback = null
            detachSurface()
        }
    }

    private fun attachSurface(st: SurfaceTexture) {
        if (released) return
        if (attachedTexture === st && surface != null) return
        attachedTexture = st
        val newSurface = Surface(st)
        val oldSurface = surface
        surface = newSurface
        val mp = player
        if (mp == null) {
            setupPlayer(newSurface)
        } else {
            try {
                mp.setSurface(newSurface)
            } catch (_: Throwable) {
            }
            try {
                oldSurface?.release()
            } catch (_: Throwable) {
            }
            if (prepared) maybeStart()
        }
    }

    private fun detachSurface() {
        val mp = player
        try {
            mp?.setSurface(null)
        } catch (_: Throwable) {
        }
        val old = surface
        surface = null
        try {
            old?.release()
        } catch (_: Throwable) {
        }
        playing = false
        pendingStartAfterSeek = false
    }

    private fun setupPlayer(target: Surface) {
        val mp = MediaPlayer()
        try {
            mp.setDataSource(appContext, info.uri)
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            mp.setSurface(target)
            mp.setOnPreparedListener { p ->
                if (released) return@setOnPreparedListener
                prepared = true
                try {
                    p.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT)
                } catch (_: Throwable) {
                }
                maybeStart()
            }
            mp.setOnSeekCompleteListener { p ->
                if (released) return@setOnSeekCompleteListener
                if (pendingStartAfterSeek) {
                    pendingStartAfterSeek = false
                    try {
                        p.start()
                        playing = true
                    } catch (_: Throwable) {
                        errored = true
                    }
                }
            }
            mp.setOnCompletionListener {
                playing = false
                completed = true
            }
            mp.setOnErrorListener { _, _, _ ->
                playing = false
                errored = true
                true
            }
            player = mp
            mp.prepareAsync()
        } catch (_: Throwable) {
            try {
                mp.release()
            } catch (_: Throwable) {
            }
            player = null
            errored = true
        }
    }

    fun startFrom(ptsUs: Long) {
        if (released) return
        completed = false
        errored = false
        pendingStartUs = ptsUs.coerceAtLeast(0L)
        if (prepared) maybeStart()
    }

    private fun maybeStart() {
        val p = player ?: return
        if (surface == null || !prepared) return
        val startUs = pendingStartUs ?: return
        pendingStartUs = null
        val duration = try {
            p.duration.coerceAtLeast(0)
        } catch (_: Throwable) {
            0
        }
        val ms = (startUs / 1000L).coerceAtLeast(0L).coerceAtMost(duration.toLong()).toInt()
        pendingStartAfterSeek = true
        try {
            p.seekTo(ms.toLong(), MediaPlayer.SEEK_CLOSEST)
        } catch (_: Throwable) {
            pendingStartAfterSeek = false
            try {
                p.start()
                playing = true
            } catch (_: Throwable) {
                errored = true
            }
        }
    }

    /** 暂停后原地继续播放（不重新 seek，画面保持当前帧直到下一帧输出）。 */
    fun resume(): Boolean {
        if (released) return false
        val p = player ?: return false
        if (!prepared || surface == null) return false
        completed = false
        errored = false
        return try {
            pendingStartUs = null
            pendingStartAfterSeek = false
            p.start()
            playing = true
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun pause() {
        val p = player
        if (p != null) {
            try {
                if (p.isPlaying) p.pause()
            } catch (_: Throwable) {
            }
        }
        playing = false
        pendingStartUs = null
        pendingStartAfterSeek = false
    }

    fun currentPositionMs(): Int {
        val p = player ?: return 0
        return try {
            p.currentPosition.coerceAtLeast(0)
        } catch (_: Throwable) {
            0
        }
    }

    /** 按视频真实帧时间戳把播放位置映射到最近的帧索引。 */
    fun frameIndexForPosition(ms: Int): Int {
        val pts = info.framePtsUs
        if (pts.isEmpty()) return 0
        val us = ms.toLong() * 1000L + 500L
        var lo = 0
        var hi = pts.size - 1
        var ans = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (pts[mid] <= us) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans.coerceIn(0, pts.size - 1)
    }

    fun release() {
        if (released) return
        released = true
        playing = false
        frameCallback = null
        attachedView?.let { v ->
            if (v.surfaceTextureListener === surfaceListener) v.surfaceTextureListener = null
        }
        attachedView = null
        attachedTexture = null
        val p = player
        player = null
        try {
            p?.setSurface(null)
        } catch (_: Throwable) {
        }
        try {
            p?.stop()
        } catch (_: Throwable) {
        }
        try {
            p?.release()
        } catch (_: Throwable) {
        }
        val s = surface
        surface = null
        try {
            s?.release()
        } catch (_: Throwable) {
        }
    }
}