package app.freshtuber.ui.player

import android.app.Activity
import android.content.Context
import android.media.AudioManager
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import app.freshtuber.R
import app.freshtuber.player.Chapter
import app.freshtuber.player.PlayerState
import app.freshtuber.player.Storyboard
import app.freshtuber.ui.theme.BrandColors
import app.freshtuber.ui.util.formatDuration
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

private val Shade = TextStyle(shadow = Shadow(Color.Black.copy(alpha = 0.6f), blurRadius = 8f))

/**
 * Fullscreen: the phone is turned and the controls gather in an arc in the bottom corner under
 * the holding hand. Tap: middle pauses, ends skip 10 s and add up. Hold: 2×. Tap on the
 * outer arc: jump there; drag: scrub at a third of the finger's speed. Small chips
 * for speed, captions, exit and next. After a few idle seconds the fan disappears and the picture
 * stays clean, with no timeline; a tap brings the fan back. Outside the arc the video keeps YouTube's gestures.
 */
@Composable
fun FullscreenPlayer(
    player: Player,
    state: PlayerState,
    ui: PadUi,
    pages: StoryboardPages,
    left: Boolean,
    gesturesEnabled: Boolean,
    captionsOn: Boolean,
    captionsAvailable: Boolean,
    hasNext: Boolean,
    showRotateHint: Boolean,
    onExit: () -> Unit,
    onNext: () -> Unit,
    onQuality: () -> Unit,
    onSpeed: () -> Unit,
    onCaptions: () -> Unit,
    onBoost: (Boolean) -> Unit,
) {
    val now = state.nowPlaying
    val chapters = now?.chapters.orEmpty()
    val storyboard: Storyboard? = now?.storyboard
    val live = now?.isLive == true
    val progress = rememberProgress(player)
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val secondsFormat = stringResource(R.string.player_seconds)
    val holdText = stringResource(R.string.player_hold_2x)
    var awake by remember { mutableStateOf(true) }
    var touching by remember { mutableStateOf(false) }
    var wakeId by remember { mutableIntStateOf(0) }
    var level by remember { mutableStateOf<Pair<ImageVector, Float>?>(null) }
    var hint by remember { mutableStateOf(showRotateHint) }
    val buttons = remember { mutableStateMapOf<String, Rect>() }
    fun wake() { awake = true; wakeId++ }
    LaunchedEffect(wakeId, touching, progress.isPlaying) {
        if (touching || !progress.isPlaying) return@LaunchedEffect
        delay(FanGeometry.IDLE_MS)
        awake = false
    }
    LaunchedEffect(ui.bubbleId) { if (ui.bubble != null && !ui.bubbleKeep) { delay(800); ui.hush() } }
    LaunchedEffect(showRotateHint) { if (showRotateHint) { hint = true; delay(2_600); hint = false } }
    // The controls arrive layer by layer out of the corner and leave in reverse (see FanMotion).
    val shown by animateFloatAsState(if (awake) 1f else 0f,
        androidx.compose.animation.core.tween(if (awake) FanMotion.IN_MS else FanMotion.OUT_MS, easing = androidx.compose.animation.core.LinearEasing),
        label = "fan")
    fun stage(startMs: Int, lengthMs: Int = 220) = FanMotion.stage(shown, startMs, lengthMs)

    val spans = androidx.compose.runtime.remember(state.segments, progress.durationMs) { SegmentMarks.spans(state.segments, progress.durationMs) }
    Box(Modifier.fillMaxSize()) {
    BoxWithConstraints(Modifier.fillMaxSize()
        .windowInsetsPadding(WindowInsets.displayCutout.union(WindowInsets.mandatorySystemGestures.only(WindowInsetsSides.Bottom)))) {
        val geo = remember(maxWidth, maxHeight, left) { FanGeometry(maxWidth.value, maxHeight.value, left) }
        val boxHeight = maxHeight
        val durationMs = progress.durationMs
        val shownMs = ui.scrubMs ?: progress.positionMs
        val timeline = ui.timeline
        val fraction = if (durationMs > 0) timeline.positionOf(shownMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
        // The player's own state, not [progress]: the gesture handler below keeps this lambda from
        // when it started, and an ended video seen then would send every later Play/Pause to the start.
        val toggle = { if (player.playbackState == Player.STATE_ENDED) { player.seekTo(0); player.play() } else if (player.isPlaying) player.pause() else player.play() }

        Box(Modifier.fillMaxSize().pointerInput(geo, live, gesturesEnabled, durationMs) {
            var pending: Job? = null
            var lastSide = 0
            var lastAt = 0L
            awaitEachGesture { try {
                val down = awaitFirstDown(requireUnconsumed = false)
                if (awake && buttons.values.any { it.contains(down.position) }) return@awaitEachGesture
                val (r0, u0) = geo.polar(down.position.x / density, down.position.y / density)
                // Hidden, the fan takes no taps: double taps seek anywhere, as on the bare video.
                if (awake && r0 <= geo.radius) {
                    // The fan.
                    val woke = awake
                    touching = true
                    wake()
                    val onArc = geo.onTrack(r0) && !live && durationMs > 0
                    var cancelled = false
                    var move = false
                    var lifted: PointerInputChange? = null
                    val decided = withTimeoutOrNull(if (!onArc && !live) PadGestures.HOLD_MS else Long.MAX_VALUE) {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.changes.any { it.isConsumed } || event.changes.size > 1) { cancelled = true; return@withTimeoutOrNull true }
                            val change = event.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull true
                            if (!change.pressed) { lifted = change; return@withTimeoutOrNull true }
                            if (!live && (change.position - down.position).getDistance() > PadGestures.SEEK_SLOP_DP * density) { change.consume(); move = true; return@withTimeoutOrNull true }
                        }
                    }
                    if (cancelled) { touching = false; return@awaitEachGesture }
                    if (decided == null) {
                        ui.boost = true; onBoost(true); ui.say(holdText, keep = true)
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        while (true) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            change.consume()
                            if (!change.pressed) break
                        }
                        ui.boost = false; onBoost(false); ui.hush(); touching = false; wake()
                        return@awaitEachGesture
                    }
                    val up = lifted
                    if (up != null && !move) {
                        up.consume()
                        touching = false
                        if (!woke) return@awaitEachGesture
                        val (_, u) = geo.polar(up.position.x / density, up.position.y / density)
                        if (onArc && durationMs > 0) {
                            val target = (FanGeometry.fromArc(u) * durationMs).toLong()
                            player.seekTo(target)
                            ui.say("→ ${formatDuration(target / 1000)}${Chapter.at(chapters, target / 1000)?.let { " · ${it.title}" }.orEmpty()}")
                        } else when (if (live) PadZone.Play else FanGeometry.zone(u)) {
                            PadZone.Back -> ui.skip(player, -10) { secondsFormat.format(it) }
                            PadZone.Forward -> ui.skip(player, 10) { secondsFormat.format(it) }
                            PadZone.Play -> toggle()
                        }
                        return@awaitEachGesture
                    }
                    // Scrub along the fan: the dot starts where it is and always runs a third as far as
                    // the finger (SlowScrub). The finger's travel is measured along its own circle, the
                    // dot's along the timeline arc, so on screen the dot moves at a third of the finger's speed.
                    if (durationMs <= 0) { touching = false; return@awaitEachGesture }
                    val durationSeconds = durationMs / 1000f
                    val glide = SlowScrub(player.currentPosition.toFloat() / durationMs)
                    val startSeconds = glide.fraction * durationSeconds
                    var lastU = u0
                    ui.hush()
                    ui.fine = null
                    ui.scrubMs = (glide.fraction * durationMs).toLong()
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.changes.any { it.isConsumed } || event.changes.size > 1) {
                            ui.scrubMs = null; ui.fine = null; touching = false
                            return@awaitEachGesture
                        }
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        change.consume()
                        val (r, u) = geo.polar(change.position.x / density, change.position.y / density)
                        glide.move(FanGeometry.travel(lastU, u, r), geo.videoArc)
                        lastU = u
                        ui.scrubMs = (glide.fraction * durationMs).toLong()
                        if (!change.pressed) break
                    }
                    val seconds = glide.fraction * durationSeconds
                    val target = (seconds * 1000).toLong()
                    player.seekTo(target)
                    ui.scrubMs = null; ui.fine = null
                    ui.say("${signedSeek((seconds - startSeconds).toLong())}  →  ${formatDuration(target / 1000)}")
                    touching = false
                    wake()
                    return@awaitEachGesture
                }
                // The video outside the fan.
                var end = down
                var vertical = false
                val leftHalf = down.position.x < size.width / 2
                var volume = currentVolumeSteps(context)
                var lastY = down.position.y
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.changes.any { it.isConsumed } || event.changes.size > 1) { pending?.cancel(); return@awaitEachGesture }
                    val change = event.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                    end = change
                    val d = change.position - down.position
                    if (!vertical && gesturesEnabled && abs(d.y) > 16 * density && abs(d.y) > abs(d.x)) vertical = true
                    if (vertical) {
                        change.consume()
                        val delta = -(change.position.y - lastY) / size.height
                        level = if (leftHalf) Icons.Rounded.BrightnessMedium to adjustBrightness(context, delta)
                        else { volume = setVolumeSteps(context, volume + delta * maxVolumeSteps(context)); Icons.AutoMirrored.Rounded.VolumeUp to volume / maxVolumeSteps(context) }
                        lastY = change.position.y
                    }
                    if (!change.pressed) break
                }
                if (vertical) { level = null; return@awaitEachGesture }
                val dx = (end.position.x - down.position.x) / density
                val dy = (end.position.y - down.position.y) / density
                if (dy > 50 && abs(dy) > abs(dx)) { onExit(); return@awaitEachGesture }
                if (abs(dx) >= 10 || abs(dy) >= 10) return@awaitEachGesture
                val fx = end.position.x / size.width
                val side = if (live) 0 else if (fx < 0.33f) -1 else if (fx > 0.67f) 1 else 0
                val t = System.currentTimeMillis()
                if (side != 0 && lastSide == side && t - lastAt < 300) {
                    pending?.cancel(); lastAt = t
                    ui.skip(player, 10 * side) { secondsFormat.format(it) }
                    return@awaitEachGesture
                }
                pending?.cancel()
                lastSide = side; lastAt = t
                pending = scope.launch { delay(if (side != 0) 300L else 0L); lastSide = 0; if (awake) awake = false else wake() }
            } finally {
                // A gesture cut short (rotation, new video) must not keep the controls up or 2× on.
                touching = false
                if (ui.boost) { ui.boost = false; onBoost(false); ui.hush() }
            } }
        }) {
            // Shade under the fan, so white icons read on any picture; it spreads out of the corner.
            val shade = app.freshtuber.ui.motion.Motion.Decelerate.transform(stage(0, 200))
            if (shade > 0f) Canvas(Modifier.fillMaxSize()) {
                val corner = Offset(if (left) 0f else size.width, size.height)
                val r = geo.radius.dp.toPx() * (0.6f + 0.4f * shade)
                val outer = r + 80.dp.toPx()
                drawCircle(Brush.radialGradient(0f to Color.Black.copy(alpha = 0.6f * shade), (r / outer) to Color.Black.copy(alpha = 0.45f * shade),
                    1f to Color.Transparent, center = corner, radius = outer), outer, corner)
                // A soft wash along the top keeps the title readable.
                drawRect(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.42f * shade), Color.Transparent), endY = 96.dp.toPx()),
                    size = Size(size.width, 96.dp.toPx()))
            }
            // The arc: chapters with gaps, progress in red, a dot. It draws itself from the back end
            // to the forward end as the controls arrive.
            val arcIn = stage(40, 300)
            val sweep = app.freshtuber.ui.motion.Motion.Decelerate.transform(arcIn)
            val dotIn = FanOvershoot.transform(stage(260, 200))
            if (arcIn > 0f) Canvas(Modifier.fillMaxSize().graphicsLayer {
                alpha = (arcIn * 3f).coerceAtMost(1f)
                val s = 0.86f + 0.14f * sweep
                scaleX = s; scaleY = s
                transformOrigin = androidx.compose.ui.graphics.TransformOrigin(if (left) 0f else 1f, 1f)
            }) {
                val corner = Offset(if (left) 0f else size.width, size.height)
                val r = geo.track.dp.toPx()
                val box = Rect(corner - Offset(r, r), Size(2 * r, 2 * r))
                val base = if (left) 270f else 180f
                val stroke = Stroke(5.dp.toPx())
                val chapterCuts = if (live || durationMs <= 0) emptyList() else chapters
                    .map { timeline.positionOf(it.startSeconds * 1000f / durationMs) }
                    .filter { it > 0f && it < 1f }
                val cuts = listOf(0f) + chapterCuts + 1f
                val gap = if (cuts.size > 2) 0.014f else 0f
                for (i in 0 until cuts.lastIndex) {
                    val a = cuts[i] + if (i > 0) gap / 2 else 0f
                    val b = minOf(sweep, cuts[i + 1] - if (i < cuts.lastIndex - 1) gap / 2 else 0f)
                    if (b <= a) continue
                    val ua = FanGeometry.toArc(a); val ub = FanGeometry.toArc(b)
                    drawArc(Color.White.copy(alpha = 0.4f), base + ua * 90f, (ub - ua) * 90f, false, box.topLeft, box.size, style = stroke)
                    if (!live && fraction > a) {
                        val uf = FanGeometry.toArc(minOf(b, fraction))
                        drawArc(BrandColors.Red, base + ua * 90f, (uf - ua) * 90f, false, box.topLeft, box.size, style = stroke)
                    }
                }
                // Sponsor and intro marks over the arc, cut to the part already drawn in.
                spans.forEach { (a, b, color) ->
                    val start = timeline.positionOf(a).coerceAtLeast(0f)
                    val end = minOf(timeline.positionOf(b), sweep)
                    if (end <= start) return@forEach
                    val ua = FanGeometry.toArc(start); val ub = FanGeometry.toArc(end)
                    drawArc(color, base + ua * 90f, (ub - ua) * 90f, false, box.topLeft, box.size, style = Stroke(5.dp.toPx(), cap = StrokeCap.Butt))
                }
                if (!live && dotIn > 0f) {
                    val p = geo.position(geo.track, FanGeometry.toArc(fraction))
                    drawCircle(BrandColors.Red, (if (ui.scrubMs != null) 11.dp else 8.dp).toPx() * dotIn, Offset(p.x.dp.toPx(), p.y.dp.toPx()))
                }
            }
            fun Modifier.at(p: Offset, size: Float) = offset { IntOffset(((p.x - size / 2).dp).roundToPx(), ((p.y - size / 2).dp).roundToPx()) }
            if (awake || shown > 0f) Box(Modifier.fillMaxSize()) {
                val playing = progress.isPlaying || (progress.buffering && player.playWhenReady)
                FanIcon(Icons.Rounded.Replay10, stringResource(R.string.player_back_10), Modifier.at(geo.position(geo.main, 0.14f), 56f).layerIn(stage(90), left), enabled = !live) {
                    ui.skip(player, -10) { secondsFormat.format(it) } }
                val playLabel = stringResource(if (playing) R.string.player_pause else R.string.player_play)
                Box(Modifier.at(geo.position(geo.main, 0.5f), 68f).layerIn(stage(140), left).size(68.dp).background(Color.White.copy(alpha = 0.14f), CircleShape)
                    .semantics { contentDescription = playLabel; role = Role.Button; onClick { toggle(); true } }, contentAlignment = Alignment.Center) {
                    Icon(if (progress.ended) Icons.Rounded.Replay else if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        null, Modifier.size(44.dp), tint = Color.White)
                }
                FanIcon(Icons.Rounded.Forward10, stringResource(R.string.player_forward_10), Modifier.at(geo.position(geo.main, 0.86f), 56f).layerIn(stage(190), left), enabled = !live) {
                    ui.skip(player, 10) { secondsFormat.format(it) } }
                val chip: @Composable (String, Offset, Float, @Composable () -> Unit, Boolean, Float, () -> Unit) -> Unit = { key, p, width, content, selected, appear, click ->
                    Surface(onClick = { click(); wake() }, enabled = awake, shape = RoundedCornerShape(22.dp),
                        color = if (selected) Color.White else Color.White.copy(alpha = 0.18f), contentColor = if (selected) Color(0xFF0F0F0F) else Color.White,
                        modifier = Modifier.offset { IntOffset(((p.x - width / 2).dp).roundToPx(), ((p.y - 22).dp).roundToPx()) }
                            .size(width.dp, 44.dp).then(if (key == "quality") Modifier.qualityAnchor() else Modifier).onGloballyPositioned { buttons[key] = it.boundsInParent() }.layerIn(appear, left)) {
                        Box(contentAlignment = Alignment.Center) { content() }
                    }
                    // A chip that goes away must stop taking taps at its old place.
                    DisposableEffect(key) { onDispose { buttons.remove(key) } }
                }
                // Exit alone sits in the inner corner; the rest share the outer ring, spread evenly,
                // so no two chips crowd each other whatever is present.
                chip("exit", geo.position(geo.inner, 0.5f), 44f, { Icon(Icons.Rounded.FullscreenExit, stringResource(R.string.player_exit_fullscreen), Modifier.size(22.dp)) }, false, stage(210), onExit)
                val ring = FanGeometry.outerSlots(listOfNotNull("speed".takeIf { !live }, "quality", "cc".takeIf { captionsAvailable }, "next".takeIf { hasNext }))
                ring["speed"]?.let { u -> chip("speed", geo.position(geo.outer, u), 56f, {
                    Text(if (ui.boost) "2×" else speedLabel(state.speed), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                }, ui.boost || state.speed != 1f, stage(250), onSpeed) }
                ring["quality"]?.let { u -> chip("quality", geo.position(geo.outer, u), 48f, {
                    Icon(Icons.Rounded.HighQuality, stringResource(R.string.player_quality), Modifier.size(22.dp))
                }, false, stage(270), onQuality) }
                ring["cc"]?.let { u -> chip("cc", geo.position(geo.outer, u), 44f, {
                    Icon(if (captionsOn) Icons.Rounded.ClosedCaption else Icons.Rounded.ClosedCaptionDisabled, stringResource(R.string.player_subtitles), Modifier.size(22.dp))
                }, captionsOn, stage(290), onCaptions) }
                ring["next"]?.let { u -> chip("next", geo.position(geo.outer, u), 44f, {
                    Icon(Icons.Rounded.SkipNext, stringResource(R.string.player_next), Modifier.size(22.dp))
                }, false, stage(310), onNext) }

            }
            // The title comes into focus out of a blur, last of all.
            val titleIn = app.freshtuber.ui.motion.Motion.Decelerate.transform(stage(200, 260))
            if (titleIn > 0f) Text(now?.title.orEmpty(), color = Color.White, style = MaterialTheme.typography.titleSmall.merge(Shade), maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 20.dp, top = 14.dp).fillMaxWidth(if (geo.upright) 0.9f else 0.58f)
                    .graphicsLayer {
                        alpha = titleIn
                        val r = (1f - titleIn) * 10.dp.toPx()
                        renderEffect = if (android.os.Build.VERSION.SDK_INT >= 31 && r > 0.5f)
                            androidx.compose.ui.graphics.BlurEffect(r, r, androidx.compose.ui.graphics.TileMode.Decal) else null
                    })
            // Elapsed / total sits at the start of the timeline, the way YouTube puts it at the left
            // end of its bar: just outside where the arc begins, on the bottom edge, away from the fan.
            if (!live && shown > 0f && durationMs > 0) {
                val start = geo.position(geo.track, FanGeometry.U0)
                Text("${formatDuration(shownMs / 1000)} / ${formatDuration(durationMs / 1000)}", color = Color.White,
                    style = MaterialTheme.typography.labelLarge.merge(Shade).copy(fontFeatureSettings = app.freshtuber.ui.theme.TabularNumbers),
                    maxLines = 1, modifier = Modifier
                        .align(if (left) Alignment.BottomStart else Alignment.BottomEnd)
                        .padding(start = if (left) (start.x + FanGeometry.TIME_GAP).dp else 0.dp,
                            end = if (left) 0.dp else (geo.width - start.x + FanGeometry.TIME_GAP).dp, bottom = 2.dp)
                        .testTag("video:time")
                        .graphicsLayer { alpha = titleIn })
            }
            val freeX = geo.freeCenterX.dp
            ui.bubble?.let { Bubble(it, Modifier.offset { IntOffset((freeX - 80.dp).roundToPx(), 58.dp.roundToPx()) }.width(160.dp).wrapContentWidth()) }
            ui.scrubMs?.let { ms ->
                ScrubPreview(storyboard, ms, chapters, ui.fine, fanHint = true, pages = pages,
                    modifier = Modifier.offset { IntOffset((freeX - 76.dp).roundToPx(), (boxHeight * 0.2f).roundToPx()) })
            }
            if (hint) Column(Modifier.offset { IntOffset((freeX - 90.dp).roundToPx(), (boxHeight * 0.28f).roundToPx()) }.width(180.dp)
                .background(Color(0x9E000000), RoundedCornerShape(16.dp)).padding(vertical = 14.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Rounded.ScreenRotation, null, Modifier.size(36.dp), tint = Color.White)
                Text(stringResource(R.string.player_rotate), color = Color.White, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 6.dp))
            }
            level?.let { (icon, value) ->
                Row(Modifier.align(Alignment.TopCenter).padding(top = 24.dp).background(Color(0x99000000), RoundedCornerShape(24.dp))
                    .padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(icon, null, tint = Color.White)
                    Spacer(Modifier.width(8.dp))
                    Text("${(value * 100).toInt()}%", color = Color.White, style = MaterialTheme.typography.titleMedium)
                }
            }
            when {
                state.loadingId != null || progress.buffering -> CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
            }
        }
    }
    }
}

/** Buttons pop slightly past their size before settling. */
private val FanOvershoot = androidx.compose.animation.core.CubicBezierEasing(0.34f, 1.45f, 0.64f, 1f)

/**
 * One layer of the fan arriving: it grows out of the corner's direction, sharpens out of a
 * blur and pops a little past its size. [p] runs 0..1.
 */
private fun Modifier.layerIn(p: Float, left: Boolean): Modifier = graphicsLayer {
    val e = app.freshtuber.ui.motion.Motion.Decelerate.transform(p)
    alpha = e
    val s = 0.55f + 0.45f * FanOvershoot.transform(p)
    scaleX = s; scaleY = s
    val r = (1f - e) * 8f * density
    renderEffect = if (android.os.Build.VERSION.SDK_INT >= 31 && r > 0.5f)
        androidx.compose.ui.graphics.BlurEffect(r, r, androidx.compose.ui.graphics.TileMode.Decal) else null
}

@Composable
private fun FanIcon(icon: ImageVector, label: String, modifier: Modifier, enabled: Boolean, onClick: () -> Unit) {
    Box(modifier.size(56.dp).semantics { contentDescription = label; role = Role.Button; onClick { if (enabled) onClick(); enabled } },
        contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(32.dp), tint = Color.White.copy(alpha = if (enabled) 1f else 0.38f))
    }
}

/** Changes this window's brightness by [delta] (−1..1) and returns the new level 0..1. */
private fun adjustBrightness(context: Context, delta: Float): Float {
    val window = (context as? Activity)?.window ?: return 0f
    val attributes = window.attributes
    val current = attributes.screenBrightness.takeIf { it >= 0 } ?: 0.5f
    attributes.screenBrightness = (current + delta).coerceIn(0.01f, 1f)
    window.attributes = attributes
    return attributes.screenBrightness
}

private fun maxVolumeSteps(context: Context): Float =
    context.getSystemService(AudioManager::class.java)?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.toFloat() ?: 1f

private fun currentVolumeSteps(context: Context): Float =
    context.getSystemService(AudioManager::class.java)?.getStreamVolume(AudioManager.STREAM_MUSIC)?.toFloat() ?: 0f

/**
 * Sets media volume to [steps] (fractional, so small drags still add up) and returns the
 * clamped value.
 */
private fun setVolumeSteps(context: Context, steps: Float): Float {
    val audio = context.getSystemService(AudioManager::class.java) ?: return steps
    val clamped = steps.coerceIn(0f, maxVolumeSteps(context))
    if (clamped.toInt() != audio.getStreamVolume(AudioManager.STREAM_MUSIC)) {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, clamped.toInt(), 0)
    }
    return clamped
}


