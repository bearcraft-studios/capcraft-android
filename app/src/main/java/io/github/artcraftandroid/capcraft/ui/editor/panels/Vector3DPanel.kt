package io.github.artcraftandroid.capcraft.ui.editor.panels

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.artcraftandroid.capcraft.R
import io.github.artcraftandroid.capcraft.core.AutoAdaptiveGovernor
import io.github.artcraftandroid.capcraft.core.DeviceTier
import io.github.artcraftandroid.capcraft.core.Filament3DEngine
import io.github.artcraftandroid.capcraft.core.GlbBuilder
import io.github.artcraftandroid.capcraft.core.RiveEngine
import io.github.artcraftandroid.capcraft.core.RiveInputKind
import io.github.artcraftandroid.capcraft.core.ThreeJsBridgeEngine
import io.github.artcraftandroid.capcraft.core.VectorAnimationEngine
import io.github.artcraftandroid.capcraft.engine.Threads
import io.github.artcraftandroid.capcraft.ui.Glyph
import io.github.artcraftandroid.capcraft.ui.LucideIcons
import io.github.artcraftandroid.capcraft.ui.Palette
import io.github.artcraftandroid.capcraft.ui.Type
import io.github.artcraftandroid.capcraft.ui.editor.EditorViewModel
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.math.roundToInt

private val SCENE_TINTS = listOf(
    "" to Color.Transparent,
    "#00CAE0" to Color(0xFF00CAE0),
    "#FFFFFF" to Color(0xFFFFFFFF),
    "#FFD60A" to Color(0xFFFFD60A),
    "#FF3D7F" to Color(0xFFFF3D7F),
    "#8A5CFF" to Color(0xFF8A5CFF),
    "#2EE59D" to Color(0xFF2EE59D),
)

private val SVG_ANIM_MODES = listOf(
    "none" to "None",
    "pulse" to "Pulse",
    "spin" to "Spin",
    "float" to "Float",
    "draw" to "Reveal",
)

private const val DEFAULT_THREEJS_SCRIPT = """// Custom Three.js render hook (t = sec, w/h = px)
ctx.clearRect(0, 0, w, h);
var cx = w * 0.5, cy = h * 0.5;
for (var i = 0; i < 24; i++) {
  var a = t * params.speed * 1.4 + i * 0.2618;
  var r = Math.min(w, h) * 0.32 * (0.65 + 0.35 * Math.sin(t * 2 + i));
  ctx.fillStyle = "hsla(" + Math.round((params.hue * 360 + i * 12) % 360) + ", 90%, 62%, 0.85)";
  ctx.beginPath();
  ctx.arc(cx + Math.cos(a) * r, cy + Math.sin(a * 1.5) * r * 0.65, 5 + 3 * Math.sin(t * 3 + i), 0, Math.PI * 2);
  ctx.fill();
}"""

@Composable
fun Vector3DPanel(vm: EditorViewModel, initialTab: Int) {
    var tab by remember(initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 4)) }
    val svgPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.importVectorOr3D(it, "svg") }
    }
    val lottiePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.importVectorOr3D(it, "lottie") }
    }
    val modelPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.importVectorOr3D(it, "model3d") }
    }
    val rivePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.importVectorOr3D(it, "rive") }
    }

    val tier = remember { AutoAdaptiveGovernor.budgets().tier }
    val tierTag = when (tier) {
        DeviceTier.CONSTRAINED -> "Auto-Adaptive: Smart Cache"
        DeviceTier.BALANCED -> "Auto-Adaptive: Balanced 3D"
        DeviceTier.HIGH -> "Auto-Adaptive: Full Real-Time PBR"
    }

    val tabLabels = listOf(
        stringResource(R.string.tab_svg),
        stringResource(R.string.tab_lottie),
        stringResource(R.string.tab_3d_model),
        stringResource(R.string.tab_threejs),
        stringResource(R.string.tab_rive),
    )

    PanelFrame(
        title = stringResource(R.string.vector_3d_title),
        vm = vm,
        towering = true,
        titleOnTop = true,
        header = {
            Tabs(tabLabels, tab) { tab = it }
        },
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            when (tab) {
                0 -> ImportPill(
                    label = stringResource(R.string.import_svg),
                    tag = "import_svg_button",
                ) { svgPicker.launch(arrayOf("image/svg+xml", "text/xml", "application/octet-stream", "*/*")) }

                1 -> ImportPill(
                    label = stringResource(R.string.import_lottie),
                    tag = "import_lottie_button",
                ) { lottiePicker.launch(arrayOf("application/json", "application/zip", "application/octet-stream", "*/*")) }

                2 -> ImportPill(
                    label = stringResource(R.string.import_glb),
                    tag = "import_glb_button",
                ) { modelPicker.launch(arrayOf("model/gltf-binary", "model/gltf+json", "application/octet-stream", "*/*")) }

                4 -> ImportPill(
                    label = stringResource(R.string.import_rive),
                    tag = "import_rive_button",
                ) { rivePicker.launch(arrayOf("application/octet-stream", "*/*")) }

                else -> Box(
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF1F3834))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Text("WebGL2 / JS Runtime", style = Type.Small.copy(color = Palette.Accent, fontWeight = FontWeight.Medium))
                }
            }
            Text(
                tierTag,
                style = Type.Tiny.copy(color = Palette.TextSecondary),
                modifier = Modifier.padding(start = 8.dp),
            )
        }

        when (tab) {
            0 -> ChoiceGrid(VectorAnimationEngine.SVG_PRESETS.size, Modifier.weight(1f)) { idx ->
                val item = VectorAnimationEngine.SVG_PRESETS[idx]
                var thumb by remember(item.id) { mutableStateOf<Bitmap?>(null) }
                LaunchedEffect(item.id) {
                    thumb = withContext(Threads.thumbnails) {
                        VectorAnimationEngine.renderSvgBitmap(item.id, 144, 0.4, "none", "", 1.0)
                    }
                }
                GridTile(item.name, false, onClick = {
                    vm.addSvgPreset(item.id, item.name)
                    vm.panel = null
                }) {
                    val bmp = thumb
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = item.name,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize().padding(10.dp).testTag("svg_preset_${item.id}"),
                        )
                    } else {
                        Glyph(LucideIcons.Shapes, Palette.Accent, size = 28.dp, description = item.name)
                    }
                }
            }

            1 -> ChoiceGrid(VectorAnimationEngine.LOTTIE_PRESETS.size, Modifier.weight(1f)) { idx ->
                val item = VectorAnimationEngine.LOTTIE_PRESETS[idx]
                var thumb by remember(item.id) { mutableStateOf<Bitmap?>(null) }
                LaunchedEffect(item.id) {
                    thumb = withContext(Threads.thumbnails) {
                        VectorAnimationEngine.renderLottieBitmap(item.id, 144, 0.35, 1.0, true, false, "", false)
                    }
                }
                GridTile(item.name, false, onClick = {
                    vm.addLottiePreset(item.id, item.name)
                    vm.panel = null
                }) {
                    val bmp = thumb
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = item.name,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize().padding(10.dp).testTag("lottie_preset_${item.id}"),
                        )
                    } else {
                        Glyph(LucideIcons.Sparkles, Palette.Accent, size = 28.dp, description = item.name)
                    }
                }
            }

            2 -> ChoiceGrid(GlbBuilder.PRESETS.size, Modifier.weight(1f)) { idx ->
                val item = GlbBuilder.PRESETS[idx]
                var thumb by remember(item.id) { mutableStateOf<Bitmap?>(null) }
                LaunchedEffect(item.id) {
                    thumb = withContext(Threads.thumbnails) {
                        val fake = JSONObject().put("model3d", JSONObject().put("source", item.id).put("yaw", 32.0).put("pitch", -18.0))
                        Filament3DEngine.renderClipBitmap(fake, 0.2, 144, exactMode = false, scrubFast = true)
                    }
                }
                GridTile(item.name, false, onClick = {
                    vm.addModel3DPreset(item.id, item.name)
                    vm.panel = null
                }) {
                    val bmp = thumb
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = item.name,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize().padding(8.dp).testTag("model3d_preset_${item.id}"),
                        )
                    } else {
                        Glyph(LucideIcons.Layers2, Palette.Accent, size = 28.dp, description = item.name)
                    }
                }
            }

            3 -> ChoiceGrid(ThreeJsBridgeEngine.PRESETS.size, Modifier.weight(1f)) { idx ->
                val item = ThreeJsBridgeEngine.PRESETS[idx]
                var thumb by remember(item.id) { mutableStateOf<Bitmap?>(null) }
                LaunchedEffect(item.id) {
                    thumb = withContext(Threads.thumbnails) {
                        val fake = JSONObject().put(
                            "threejs",
                            JSONObject().put("template", item.template).put("hue", item.hue.toDouble()).put("glow", 0.8),
                        )
                        ThreeJsBridgeEngine.renderClipBitmap(fake, 0.6, 144, exactMode = false, scrubFast = true)
                    }
                }
                GridTile(item.name, false, onClick = {
                    vm.addThreeJsPreset(item.template, item.name, item.hue)
                    vm.panel = null
                }) {
                    val bmp = thumb
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = item.name,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize().padding(8.dp).testTag("threejs_preset_${item.id}"),
                        )
                    } else {
                        Glyph(LucideIcons.WandSparkles, Palette.Accent, size = 28.dp, description = item.name)
                    }
                }
            }

            else -> ChoiceGrid(RiveEngine.PRESETS.size, Modifier.weight(1f)) { idx ->
                val item = RiveEngine.PRESETS[idx]
                var thumb by remember(item.id) { mutableStateOf<Bitmap?>(null) }
                LaunchedEffect(item.id) {
                    thumb = withContext(Threads.thumbnails) {
                        val fake = JSONObject().put("rive", RiveEngine.presetDefaults(item.id))
                        RiveEngine.renderClipBitmap(fake, 0.5, 144, exactMode = false, scrubFast = true)
                    }
                }
                GridTile(item.name, false, onClick = {
                    vm.addRivePreset(item.id, item.name)
                    vm.panel = null
                }) {
                    val bmp = thumb
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = item.name,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize().padding(8.dp).testTag("rive_preset_${item.id}"),
                        )
                    } else {
                        Glyph(LucideIcons.WandSparkles, Palette.Accent, size = 28.dp, description = item.name)
                    }
                }
            }
        }
    }
}

@Composable
private fun ImportPill(label: String, tag: String, onClick: () -> Unit) {
    Row(
        Modifier
            .height(48.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Palette.Card)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp)
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(LucideIcons.FolderOpen, Palette.Accent, size = 18.dp, description = label)
        Spacer(Modifier.width(8.dp))
        Text(label, style = Type.Small.copy(color = Palette.Text, fontWeight = FontWeight.Medium))
    }
}

@Composable
fun SceneInspectorPanel(vm: EditorViewModel) {
    val clip = vm.selectedClip?.takeIf { it.kind in setOf("svg", "lottie", "model3d", "threejs", "rive") }
        ?: run { vm.panel = null; return }
    val rootJson = remember(clip.json) { vm.clipJson(clip.id) ?: JSONObject() }

    val panelTitle = when (clip.kind) {
        "svg" -> "Vector SVG"
        "lottie" -> "Lottie Motion"
        "model3d" -> "Filament 3D"
        "rive" -> "Rive Interactive"
        else -> "Three.js Scene"
    }
    val tallPanel = clip.kind == "model3d" || clip.kind == "threejs" || clip.kind == "rive"

    PanelFrame(title = panelTitle, vm = vm, tall = tallPanel) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(vertical = 8.dp),
        ) {
            when (clip.kind) {
                "svg" -> {
                    val cfg = rootJson.optJSONObject("svg") ?: JSONObject()
                    val anim = cfg.optString("anim", "none")
                    val tint = cfg.optString("tint", "")
                    var speed by remember(clip.id) { mutableFloatStateOf(cfg.optDouble("speed", 1.0).toFloat()) }

                    fun updateSvg(gesture: String?, edit: JSONObject.() -> Unit) {
                        val next = JSONObject(cfg.toString())
                        next.edit()
                        vm.patch(clip.id, JSONObject().put("svg", next), gesture)
                    }

                    Text("Motion", style = Type.Small, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
                        SVG_ANIM_MODES.forEach { (id, label) ->
                            ChoiceTile(label, anim == id, onClick = { updateSvg(null) { put("anim", id) } }, size = 50.dp) {
                                Glyph(LucideIcons.Shapes, if (anim == id) Palette.Accent else Palette.TextSecondary, size = 22.dp)
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    ValueSlider(speed, 0.25f..3f, { "%.2fx".format(it) }, {
                        speed = it
                        updateSvg("svg-speed") { put("speed", it.toDouble()) }
                    }, { vm.endGesture() }, title = "Speed")
                    Spacer(Modifier.height(6.dp))
                    TintSelector(tint) { hex -> updateSvg(null) { put("tint", hex) } }
                }

                "lottie" -> {
                    val cfg = rootJson.optJSONObject("lottie") ?: JSONObject()
                    val loop = cfg.optBoolean("loop", true)
                    val reverse = cfg.optBoolean("reverse", false)
                    val tint = cfg.optString("tint", "")
                    var speed by remember(clip.id) { mutableFloatStateOf(cfg.optDouble("speed", 1.0).toFloat()) }

                    fun updateLottie(gesture: String?, edit: JSONObject.() -> Unit) {
                        val next = JSONObject(cfg.toString())
                        next.edit()
                        vm.patch(clip.id, JSONObject().put("lottie", next), gesture)
                    }

                    ValueSlider(speed, 0.25f..3f, { "%.2fx".format(it) }, {
                        speed = it
                        updateLottie("lottie-speed") { put("speed", it.toDouble()) }
                    }, { vm.endGesture() }, title = "Speed")
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                        CheckChip("Loop", loop) { updateLottie(null) { put("loop", !loop) } }
                        CheckChip("Reverse", reverse) { updateLottie(null) { put("reverse", !reverse) } }
                    }
                    TintSelector(tint) { hex -> updateLottie(null) { put("tint", hex) } }
                }

                "model3d" -> {
                    val cfg = rootJson.optJSONObject("model3d") ?: JSONObject()
                    var spinSpeed by remember(clip.id) { mutableFloatStateOf(cfg.optDouble("spinSpeed", 35.0).toFloat()) }
                    var yaw by remember(clip.id) { mutableFloatStateOf(cfg.optDouble("yaw", 25.0).toFloat()) }
                    var pitch by remember(clip.id) { mutableFloatStateOf(cfg.optDouble("pitch", -14.0).toFloat()) }
                    var zoom by remember(clip.id) { mutableFloatStateOf(cfg.optDouble("zoom", 1.0).toFloat()) }
                    var light by remember(clip.id) { mutableFloatStateOf(cfg.optDouble("light", 1.0).toFloat()) }
                    var animSpeed by remember(clip.id) { mutableFloatStateOf(cfg.optDouble("animSpeed", 1.0).toFloat()) }

                    fun update3D(gesture: String?, edit: JSONObject.() -> Unit) {
                        val next = JSONObject(cfg.toString())
                        next.edit()
                        vm.patch(clip.id, JSONObject().put("model3d", next), gesture)
                    }

                    ValueSlider(spinSpeed, -180f..180f, { "${it.roundToInt()}°/s" }, {
                        spinSpeed = it
                        update3D("3d-spin") { put("spinSpeed", it.toDouble()) }
                    }, { vm.endGesture() }, title = "Spin")
                    ValueSlider(yaw, -180f..180f, { "${it.roundToInt()}°" }, {
                        yaw = it
                        update3D("3d-yaw") { put("yaw", it.toDouble()) }
                    }, { vm.endGesture() }, title = "Yaw")
                    ValueSlider(pitch, -80f..80f, { "${it.roundToInt()}°" }, {
                        pitch = it
                        update3D("3d-pitch") { put("pitch", it.toDouble()) }
                    }, { vm.endGesture() }, title = "Pitch")
                    ValueSlider(zoom, 0.4f..2.6f, { "%.2fx".format(it) }, {
                        zoom = it
                        update3D("3d-zoom") { put("zoom", it.toDouble()) }
                    }, { vm.endGesture() }, title = "Zoom")
                    ValueSlider(light, 0.2f..2.5f, { "%.1fx".format(it) }, {
                        light = it
                        update3D("3d-light") { put("light", it.toDouble()) }
                    }, { vm.endGesture() }, title = "Light")
                    ValueSlider(animSpeed, 0.1f..3f, { "%.2fx".format(it) }, {
                        animSpeed = it
                        update3D("3d-anim") { put("animSpeed", it.toDouble()) }
                    }, { vm.endGesture() }, title = "Anim")
                }

                "rive" -> {
                    val cfg = rootJson.optJSONObject("rive") ?: JSONObject()
                    val source = cfg.optString("source", "rive.orb_reactive")
                    val activeAb = cfg.optString("artboard")
                    val activeSm = cfg.optString("stateMachine")
                    val loop = cfg.optBoolean("loop", true)
                    var speed by remember(clip.id) { mutableFloatStateOf(cfg.optDouble("speed", 1.0).toFloat()) }
                    val spec = remember(source, activeAb, activeSm) { RiveEngine.inspect(source, activeAb, activeSm) }
                    val inputsObj = cfg.optJSONObject("inputs") ?: JSONObject()
                    val triggersObj = cfg.optJSONObject("triggers") ?: JSONObject()

                    fun updateRive(gesture: String?, edit: JSONObject.() -> Unit) {
                        val next = JSONObject(cfg.toString())
                        next.edit()
                        vm.patch(clip.id, JSONObject().put("rive", next), gesture)
                    }

                    if (spec.artboardNames.size > 1) {
                        Text("Artboard", style = Type.Small, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 2.dp)) {
                            spec.artboardNames.forEach { ab ->
                                CheckChip(ab, spec.activeArtboard == ab) {
                                    updateRive(null) { put("artboard", ab) }
                                }
                            }
                        }
                    }
                    if (spec.stateMachineNames.isNotEmpty()) {
                        Text("State Machine", style = Type.Small, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 2.dp)) {
                            spec.stateMachineNames.forEach { sm ->
                                CheckChip(sm, spec.activeStateMachine == sm) {
                                    updateRive(null) { put("stateMachine", sm) }
                                }
                            }
                        }
                    }

                    ValueSlider(speed, 0.25f..3f, { "%.2fx".format(it) }, {
                        speed = it
                        updateRive("rive-speed") { put("speed", it.toDouble()) }
                    }, { vm.endGesture() }, title = "Speed")
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                        CheckChip("Loop", loop) { updateRive(null) { put("loop", !loop) } }
                    }

                    if (spec.inputs.isNotEmpty()) {
                        Text("State Inputs", style = Type.Small, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                        spec.inputs.forEach { inp ->
                            when (inp.kind) {
                                RiveInputKind.BOOLEAN -> {
                                    val on = inputsObj.optBoolean(inp.name, inp.boolDefault)
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 16.dp, vertical = 4.dp)
                                            .testTag("rive_input_${inp.name}"),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(inp.name.replaceFirstChar { it.uppercase() }, style = Type.Small)
                                        CheckChip(if (on) "ON" else "OFF", on) {
                                            updateRive(null) {
                                                val nextInputs = JSONObject(inputsObj.toString()).put(inp.name, !on)
                                                put("inputs", nextInputs)
                                            }
                                        }
                                    }
                                }

                                RiveInputKind.NUMBER -> {
                                    var v by remember(clip.id, inp.name) {
                                        mutableFloatStateOf(inputsObj.optDouble(inp.name, inp.numberDefault.toDouble()).toFloat())
                                    }
                                    Box(Modifier.testTag("rive_slider_${inp.name}")) {
                                        ValueSlider(v, inp.min..inp.max, { "${it.roundToInt()}" }, { nv ->
                                            v = nv
                                            updateRive("rive-in-${inp.name}") {
                                                val nextInputs = JSONObject(inputsObj.toString()).put(inp.name, nv.toDouble())
                                                put("inputs", nextInputs)
                                            }
                                        }, { vm.endGesture() }, title = inp.name.replaceFirstChar { it.uppercase() })
                                    }
                                }

                                RiveInputKind.TRIGGER -> {
                                    val prevCount = triggersObj.optJSONObject(inp.name)?.optInt("count", 0)
                                        ?: triggersObj.optInt(inp.name, 0)
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 16.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(inp.name.replaceFirstChar { it.uppercase() }, style = Type.Small)
                                        Box(
                                            Modifier
                                                .height(48.dp)
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(Palette.Card)
                                                .clickable {
                                                    val localSec = ((vm.playhead - clip.startUs).coerceAtLeast(0L) / 1e6) * speed.toDouble()
                                                    updateRive(null) {
                                                        val nextTriggers = JSONObject(triggersObj.toString())
                                                        nextTriggers.put(
                                                            inp.name,
                                                            JSONObject().put("count", prevCount + 1).put("at", localSec),
                                                        )
                                                        put("triggers", nextTriggers)
                                                    }
                                                }
                                                .padding(horizontal = 14.dp)
                                                .testTag("rive_trigger_${inp.name}"),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text("Fire Trigger", style = Type.Small.copy(color = Palette.Accent, fontWeight = FontWeight.Medium))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                else -> {
                    val cfg = rootJson.optJSONObject("threejs") ?: JSONObject()
                    val template = cfg.optString("template", "hologram_torus")
                    var speed by remember(clip.id) { mutableFloatStateOf(cfg.optDouble("speed", 1.0).toFloat()) }
                    var density by remember(clip.id) { mutableFloatStateOf(cfg.optDouble("density", 1.0).toFloat()) }
                    var hue by remember(clip.id) { mutableFloatStateOf(cfg.optDouble("hue", 0.53).toFloat()) }
                    var glow by remember(clip.id) { mutableFloatStateOf(cfg.optDouble("glow", 0.8).toFloat()) }
                    var zoom by remember(clip.id) { mutableFloatStateOf(cfg.optDouble("zoom", 1.0).toFloat()) }
                    var customCode by remember(clip.id) {
                        mutableStateOf(cfg.optString("customCode").ifBlank { DEFAULT_THREEJS_SCRIPT })
                    }

                    fun updateThree(gesture: String?, edit: JSONObject.() -> Unit) {
                        val next = JSONObject(cfg.toString())
                        next.edit()
                        vm.patch(clip.id, JSONObject().put("threejs", next), gesture)
                    }

                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
                        ThreeJsBridgeEngine.PRESETS.forEach { preset ->
                            ChoiceTile(preset.name, template == preset.template, onClick = {
                                updateThree(null) {
                                    put("template", preset.template)
                                    if (preset.template == "custom_js" && optString("customCode").isBlank()) {
                                        put("customCode", customCode)
                                    }
                                }
                            }, size = 54.dp) {
                                Glyph(LucideIcons.WandSparkles, if (template == preset.template) Palette.Accent else Palette.TextSecondary, size = 22.dp)
                            }
                        }
                    }
                    ValueSlider(speed, 0.1f..4f, { "%.2fx".format(it) }, {
                        speed = it
                        updateThree("three-speed") { put("speed", it.toDouble()) }
                    }, { vm.endGesture() }, title = "Speed")
                    ValueSlider(density, 0.2f..2.5f, { "%.2fx".format(it) }, {
                        density = it
                        updateThree("three-density") { put("density", it.toDouble()) }
                    }, { vm.endGesture() }, title = "Density")
                    ValueSlider(hue, 0f..1f, { "${(it * 360).roundToInt()}°" }, {
                        hue = it
                        updateThree("three-hue") { put("hue", it.toDouble()) }
                    }, { vm.endGesture() }, title = "Hue")
                    ValueSlider(glow, 0f..2f, { "%.2f".format(it) }, {
                        glow = it
                        updateThree("three-glow") { put("glow", it.toDouble()) }
                    }, { vm.endGesture() }, title = "Glow")
                    ValueSlider(zoom, 0.4f..2.5f, { "%.2fx".format(it) }, {
                        zoom = it
                        updateThree("three-zoom") { put("zoom", it.toDouble()) }
                    }, { vm.endGesture() }, title = "Zoom")

                    if (template == "custom_js") {
                        Spacer(Modifier.height(6.dp))
                        Text("Custom JS Scene Hook", style = Type.Small, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                        OutlinedTextField(
                            value = customCode,
                            onValueChange = { code ->
                                customCode = code
                                updateThree("three-js") { put("customCode", code) }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp)
                                .testTag("threejs_custom_code_input"),
                            minLines = 4,
                            maxLines = 8,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = Palette.Accent,
                                unfocusedBorderColor = Palette.Divider,
                                focusedTextColor = Palette.Text,
                                unfocusedTextColor = Palette.Text,
                            ),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TintSelector(selectedHex: String, onSelect: (String) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Tint", style = Type.Small, modifier = Modifier.width(56.dp))
        SCENE_TINTS.forEach { (hex, col) ->
            val picked = selectedHex.equals(hex, ignoreCase = true)
            Box(
                Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(if (hex.isEmpty()) Palette.Card else col)
                    .border(2.dp, if (picked) Palette.Accent else Color(0x44FFFFFF), CircleShape)
                    .clickable { onSelect(hex) },
                contentAlignment = Alignment.Center,
            ) {
                if (hex.isEmpty()) {
                    Glyph(LucideIcons.CircleSlash, Palette.TextSecondary, size = 18.dp, description = "Original")
                }
            }
        }
    }
}
