package com.yizhen.frame

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.IntentCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.yizhen.frame.ui.YizhenApp
import com.yizhen.frame.ui.YizhenTheme

class MainActivity : ComponentActivity() {
    private val sharedUri = mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.action == PerfBench.ACTION) {
            val uri = intent.data
            if (uri != null) PerfBench.run(this, uri)
            return
        }
        enableEdgeToEdge()
        handleIntent(intent)
        val app = application
        setContent {
            YizhenTheme {
                val vm: YizhenViewModel = viewModel(factory = YizhenViewModel.factory(app))
                val shared = sharedUri.value
                LaunchedEffect(shared) {
                    if (shared != null) {
                        vm.openVideo(shared)
                        sharedUri.value = null
                    }
                }
                YizhenApp(vm)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == Intent.ACTION_SEND) {
            val type = intent.type ?: ""
            if (type.startsWith("video/")) {
                val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
                    ?: intent.data
                if (uri != null) sharedUri.value = uri
            }
        }
    }
}