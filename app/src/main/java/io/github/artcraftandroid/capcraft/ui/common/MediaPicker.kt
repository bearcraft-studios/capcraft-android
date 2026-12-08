package io.github.artcraftandroid.capcraft.ui.common

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.artcraftandroid.capcraft.ui.Glyph
import io.github.artcraftandroid.capcraft.ui.LucideIcons
import io.github.artcraftandroid.capcraft.ui.Palette
import io.github.artcraftandroid.capcraft.ui.Type

/** What a pick may hold. */
enum class MediaKinds { VIDEO, IMAGE, BOTH }

/**
 * An open request for media: what it may hold, one or many, and where the choice goes. With
 * [onCollage], offers picking two to nine photos or videos for a collage alongside normal media picking.
 */
class MediaRequest(
    val kinds: MediaKinds,
    val multiple: Boolean,
    val onCancel: () -> Unit,
    val onPicked: (List<Uri>) -> Unit,
    val onCollage: ((List<Uri>) -> Unit)? = null,
)

/**
 * Coordinates system Photo Picker requests without requiring broad storage permissions.
 */
object MediaPick {
    var request by mutableStateOf<MediaRequest?>(null)

    /** The project open in the editor. */
    var project: String? = null

    fun open(
        kinds: MediaKinds,
        multiple: Boolean,
        onCancel: () -> Unit = {},
        onCollage: ((List<Uri>) -> Unit)? = null,
        onPicked: (List<Uri>) -> Unit,
    ) {
        request = MediaRequest(kinds, multiple, onCancel, onPicked, onCollage)
    }
}

/** Hosts the zero-permission Android Photo Picker over the app; put once at the root. */
@Composable
fun MediaPickerHost() {
    val req = MediaPick.request ?: return
    var pickingCollage by remember(req) { mutableStateOf(false) }

    fun finish(uris: List<Uri>) {
        MediaPick.request = null
        if (uris.isEmpty()) {
            req.onCancel()
        } else if (pickingCollage && req.onCollage != null && uris.size >= 2) {
            req.onCollage.invoke(uris.take(9))
        } else {
            req.onPicked(uris)
        }
    }

    val many = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(50)) { finish(it) }
    val one = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { finish(listOfNotNull(it)) }
    val collageMany = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(9)) { uris ->
        MediaPick.request = null
        if (uris.size >= 2) req.onCollage?.invoke(uris) else if (uris.isNotEmpty()) req.onPicked(uris) else req.onCancel()
    }

    val launchSystemPicker: () -> Unit = {
        val type = when (req.kinds) {
            MediaKinds.VIDEO -> ActivityResultContracts.PickVisualMedia.VideoOnly
            MediaKinds.IMAGE -> ActivityResultContracts.PickVisualMedia.ImageOnly
            MediaKinds.BOTH -> ActivityResultContracts.PickVisualMedia.ImageAndVideo
        }
        if (req.multiple) many.launch(PickVisualMediaRequest(type)) else one.launch(PickVisualMediaRequest(type))
    }

    if (req.onCollage == null) {
        LaunchedEffect(req) {
            launchSystemPicker()
        }
        return
    }

    BackHandler { finish(emptyList()) }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0x99000000))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { finish(emptyList()) },
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp))
                .background(Color(0xFF1A1A1A))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Add media", style = Type.BodyStrong.copy(color = Color.White, fontSize = 17.sp), modifier = Modifier.weight(1f))
                Box(
                    Modifier.size(40.dp).clickable { finish(emptyList()) }.testTag("media_picker_close"),
                    contentAlignment = Alignment.Center,
                ) {
                    Glyph(LucideIcons.X, Color.White, size = 20.dp, description = "Close")
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF262626))
                    .clickable {
                        pickingCollage = false
                        launchSystemPicker()
                    }
                    .padding(horizontal = 16.dp, vertical = 14.dp)
                    .testTag("pick_videos_photos"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Glyph(LucideIcons.ImagePlay, Palette.Accent, size = 22.dp, description = "Photos and videos")
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text("Videos & Photos", style = Type.BodyStrong.copy(color = Color.White, fontSize = 15.sp))
                    Text("Pick clips or images from your library", style = Type.Small.copy(color = Palette.TextSecondary))
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF262626))
                    .border(1.dp, Color(0xFF333333), RoundedCornerShape(12.dp))
                    .clickable {
                        pickingCollage = true
                        collageMany.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                    }
                    .padding(horizontal = 16.dp, vertical = 14.dp)
                    .testTag("pick_collage"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Glyph(LucideIcons.Grid3x3, Palette.Accent, size = 22.dp, description = "Collage")
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text("Collage (2–9 items)", style = Type.BodyStrong.copy(color = Color.White, fontSize = 15.sp))
                    Text("Combine multiple photos or videos into one frame", style = Type.Small.copy(color = Palette.TextSecondary))
                }
            }
            Spacer(Modifier.height(4.dp))
        }
    }
}
