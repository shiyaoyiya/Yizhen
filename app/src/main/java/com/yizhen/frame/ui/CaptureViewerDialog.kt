package com.yizhen.frame.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.yizhen.frame.R
import com.yizhen.frame.media.FrameSaver
import com.yizhen.frame.model.CaptureItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun CaptureViewerDialog(
    item: CaptureItem,
    onDismiss: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    var bitmap by remember(item.uri) { mutableStateOf<ImageBitmap?>(null) }
    var loading by remember(item.uri) { mutableStateOf(true) }

    LaunchedEffect(item.uri) {
        val b = withContext(Dispatchers.IO) { FrameSaver.decodeSampled(context, item.uri, 2048)?.asImageBitmap() }
        bitmap = b
        loading = false
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            shape = RoundedCornerShape(24.dp),
            color = Color(0xFF151513),
            contentColor = Color.White,
        ) {
            Column(Modifier.padding(12.dp)) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp, max = 480.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.Black),
                    contentAlignment = Alignment.Center,
                ) {
                    val b = bitmap
                    if (b != null) {
                        Image(
                            bitmap = b,
                            contentDescription = item.title,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 480.dp),
                            contentScale = ContentScale.Fit,
                        )
                    } else if (loading) {
                        CircularProgressIndicator(color = YizhenYellow, strokeWidth = 3.dp, modifier = Modifier.size(36.dp))
                    } else {
                        Text("无法预览该图片", color = Color(0xFFAAAAAA), fontSize = 13.sp)
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    text = item.title,
                    fontSize = 13.sp,
                    color = Color.White,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "${item.specLine} · ${item.timecode} · ${item.engine}",
                    fontSize = 12.sp,
                    color = Color(0xFFB6B6B0),
                )
                Spacer(Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth()) {
                    ViewerAction(R.drawable.ic_share, "分享", YizhenYellow, Modifier.weight(1f), onShare)
                    ViewerAction(R.drawable.ic_delete, "删除", Color(0xFFFF6B6B), Modifier.weight(1f), onDelete)
                    ViewerAction(null, "关闭", Color.White, Modifier.weight(1f), onDismiss)
                }
            }
        }
    }
}

@Composable
private fun ViewerAction(
    iconRes: Int?,
    text: String,
    tint: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    TextButton(onClick = onClick, modifier = modifier) {
        if (iconRes != null) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.size(4.dp))
        }
        Text(text = text, color = tint, fontWeight = FontWeight.SemiBold)
    }
}