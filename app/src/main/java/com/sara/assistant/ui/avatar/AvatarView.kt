package com.sara.assistant.ui.avatar

import android.view.SurfaceView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.sara.assistant.data.EmotionTag
import com.sara.assistant.live.AssistantState

@Composable
fun AvatarView(
    gender: String,
    assistantState: AssistantState,
    emotionTag: EmotionTag,
    blendShapeController: BlendShapeController,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val surfaceView = remember { SurfaceView(context) }
    val renderer = remember { AvatarRenderer(context, surfaceView, blendShapeController) }

    val assetPath = if (gender == "male") "avatar/sara_male.glb" else "avatar/sara_female.glb"

    LaunchedEffect(assetPath) {
        renderer.loadAvatar(assetPath)
    }

    LaunchedEffect(assistantState) {
        renderer.assistantState = assistantState
    }

    LaunchedEffect(emotionTag) {
        renderer.emotionTag = emotionTag
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> renderer.onResume()
                Lifecycle.Event.ON_PAUSE -> renderer.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        renderer.onResume()
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            renderer.destroy()
        }
    }

    AndroidView(
        factory = { surfaceView },
        modifier = modifier
    )
}
