package com.yizhen.frame.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.yizhen.frame.YizhenViewModel
import com.yizhen.frame.model.FrameSpec

@Composable
fun YizhenApp(vm: YizhenViewModel) {
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }

    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) vm.openVideo(uri)
    }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.openVideo(uri)
    }
    var pendingSpec by remember { mutableStateOf<FrameSpec?>(null) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val spec = pendingSpec
        pendingSpec = null
        if (granted && spec != null) {
            vm.save(spec)
        } else if (!granted) {
            vm.errorMessage = "未授予存储权限，无法保存到相册（Android 9 及以下需要）"
        }
    }
    val requestSave: (FrameSpec) -> Unit = { spec ->
        if (Build.VERSION.SDK_INT < 29 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingSpec = spec
            permissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            vm.save(spec)
        }
    }

    LaunchedEffect(vm.snack?.id) {
        val ev = vm.snack ?: return@LaunchedEffect
        val result = snackbarHostState.showSnackbar(
            message = ev.message,
            actionLabel = if (ev.capture != null) "查看" else null,
            duration = SnackbarDuration.Short,
        )
        if (result == SnackbarResult.ActionPerformed && ev.capture != null) {
            vm.viewingCapture = ev.capture
        }
        vm.dismissSnack(ev.id)
    }

    // 系统返回：在取帧工作台时回到选择视频页，而不是直接退出应用；在选择页时保持默认退出行为
    BackHandler(enabled = vm.session != null) {
        when {
            vm.viewingCapture != null -> vm.viewingCapture = null
            vm.errorMessage != null -> vm.errorMessage = null
            else -> vm.closeSession()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        val session = vm.session
        if (session == null) {
            HomeScreen(
                onPickVideo = {
                    pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                },
                onPickFile = { pickFile.launch(arrayOf("video/*")) },
            )
        } else {
            WorkspaceScreen(
                session = session,
                onBack = { vm.closeSession() },
                onStep = { vm.stepSeconds(it) },
                onSeek = { vm.setFrame(it) },
                onScrub = { vm.setScrubbing(it) },
                onSave = requestSave,
            )
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(12.dp),
            snackbar = { data ->
                Snackbar(
                    snackbarData = data,
                    containerColor = Color(0xFF26261F),
                    contentColor = Color.White,
                    actionColor = YizhenYellow,
                    shape = RoundedCornerShape(14.dp),
                )
            },
        )

        if (vm.opening) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f)),
                contentAlignment = Alignment.Center,
            ) {
                Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface) {
                    Column(
                        modifier = Modifier.padding(horizontal = 28.dp, vertical = 22.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        CircularProgressIndicator(color = YizhenYellow, strokeWidth = 3.dp)
                        Spacer(Modifier.height(12.dp))
                        Text("正在识别视频…", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }

    vm.errorMessage?.let { msg ->
        AlertDialog(
            onDismissRequest = { vm.errorMessage = null },
            title = { Text("提示") },
            text = { Text(msg) },
            confirmButton = {
                Button(onClick = { vm.errorMessage = null }) { Text("知道了") }
            },
        )
    }

    vm.viewingCapture?.let { item ->
        CaptureViewerDialog(
            item = item,
            onDismiss = { vm.viewingCapture = null },
            onShare = { vm.shareCapture(context, item) },
            onDelete = { vm.deleteCapture(item) },
        )
    }
}