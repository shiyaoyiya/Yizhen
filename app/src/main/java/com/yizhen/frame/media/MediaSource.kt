package com.yizhen.frame.media

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.net.Uri

/** 统一媒体数据源：content:// 走系统授权，file:// 直接按路径打开（应用自有目录或外部传入的本地文件）。 */
internal fun MediaExtractor.setVideoSource(context: Context, uri: Uri) {
    if (uri.scheme == "file") {
        val path = uri.path
        if (!path.isNullOrEmpty()) {
            setDataSource(path)
            return
        }
    }
    setDataSource(context, uri, null)
}

internal fun MediaMetadataRetriever.setVideoSource(context: Context, uri: Uri) {
    if (uri.scheme == "file") {
        val path = uri.path
        if (!path.isNullOrEmpty()) {
            setDataSource(path)
            return
        }
    }
    setDataSource(context, uri)
}