package dev.darkpyonix.composerust.foundation

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.constrainWidth
import dev.darkpyonix.composerust.design.IconStyle
import dev.darkpyonix.composerust.design.ResolvedTheme
import androidx.compose.ui.graphics.Path
import dev.darkpyonix.composerust.design.iconGeometry
import dev.darkpyonix.composerust.protocol.ColorRole
import dev.darkpyonix.composerust.protocol.ContentScale
import dev.darkpyonix.composerust.protocol.HostEvent
import dev.darkpyonix.composerust.protocol.IconRole
import dev.darkpyonix.composerust.protocol.ImagePlayback
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.runtime.EventDispatcher
import dev.darkpyonix.composerust.ui.intProp
import dev.darkpyonix.composerust.ui.node.AnimatedPicture
import dev.darkpyonix.composerust.ui.node.AnimationRun
import dev.darkpyonix.composerust.ui.node.Asset
import dev.darkpyonix.composerust.ui.node.AssetCache
import dev.darkpyonix.composerust.ui.node.drawBitmapScaled
import dev.darkpyonix.composerust.ui.node.largePicture
import dev.darkpyonix.composerust.ui.node.rememberReducedMotion
import dev.darkpyonix.composerust.ui.node.drawVectorDocumentFitted
import dev.darkpyonix.composerust.ui.node.Node
import dev.darkpyonix.composerust.ui.node.TableError
import dev.darkpyonix.composerust.ui.node.vectorHasViewBox
import dev.darkpyonix.composerust.ui.node.vectorIntrinsicSize
import dev.darkpyonix.composerust.ui.node.vectorNaturalSize
import dev.darkpyonix.composerust.ui.role
import dev.darkpyonix.composerust.ui.paintProp
import kotlin.math.roundToInt

/**
 * A registered asset drawn as a picture.
 *
 * The node carries an id and nothing else: the bytes were read once, when the Host
 * registered them, so a frame that draws the same picture again costs a lookup in the
 * cache. An id the cache does not know, because it was never registered or because the Host
 * has since released it, is reported to the Host and draws nothing. It is not a crash and it
 * is not a placeholder standing in for a picture the Renderer does not have.
 */
@Composable
internal fun HostImage(
    node: Node,
    modifier: Modifier,
    assets: AssetCache,
    dispatcher: EventDispatcher,
) {
    val assetId = node.intProp(PropertyKind.Asset)?.toInt()
    val asset = assetId?.let(assets::asset)
    // A picture a decoder is still reading is waited for, not reported missing.
    if (assetId == null || !assets.isPending(assetId)) {
        ReportMissingAsset(node.id, assetId, asset, dispatcher)
    }
    ReportRefusedPicture(node, assetId, assets, dispatcher)
    // Not sent is `Fit`, which is how every picture was drawn before there was a choice.
    val scale = node.role(PropertyKind.ContentScale, ContentScale.entries.toTypedArray())
        ?: ContentScale.Fit
    val sized = pictureSize(asset)?.let { modifier.sizedAs(it) } ?: modifier
    val animation = (asset as? Asset.Raster)?.animation
    if (animation != null) {
        AnimatedHostImage(node, sized, animation, scale, dispatcher)
        return
    }
    Canvas(sized.largePicture(asset, scale)) {
        when (asset) {
            is Asset.Raster -> drawRaster(asset, scale)
            is Asset.Vector -> drawVector(asset, scale)
            // A symbol carries a meaning rather than a picture, so drawn as a picture it
            // takes the surface's own colour.
            is Asset.Symbol -> Unit
            // Neither a face, a fill nor raw bytes is a picture. An `Image` that names one is a
            // mistake, and the report above is what says so.
            is Asset.Font, is Asset.Brush, is Asset.Bytes -> Unit
            null -> Unit
        }
    }
}

/**
 * The size a picture has of its own, a pixel of a bitmap or a unit of a document counted as
 * one dp, or null for a document that says none and for what is not a picture.
 */
internal fun pictureSize(asset: Asset?): Size? = when (asset) {
    is Asset.Raster -> Size(asset.size.width.toFloat(), asset.size.height.toFloat())
    is Asset.Vector -> vectorNaturalSize(asset.document)
    else -> null
}?.takeIf { it.width > 0f && it.height > 0f }

/**
 * Gives what the modifiers before it left free the size of a picture of [own] dp.
 *
 * With one side settled the other follows from the picture's proportions. With neither
 * settled the picture takes its own size, made smaller as a whole where that is more than
 * there is room for. The limits of the modifiers hold in every case, and where one of them
 * decides, the picture is laid into the box as its content scale says.
 */
private fun Modifier.sizedAs(own: Size): Modifier = layout { measurable, constraints ->
    val room = if (constraints.hasFixedWidth && constraints.hasFixedHeight) {
        constraints
    } else {
        val factor = when {
            constraints.hasFixedWidth -> constraints.maxWidth / own.width
            constraints.hasFixedHeight -> constraints.maxHeight / own.height
            else -> minOf(
                density,
                if (constraints.hasBoundedWidth) constraints.maxWidth / own.width else density,
                if (constraints.hasBoundedHeight) constraints.maxHeight / own.height else density,
            )
        }
        val width = constraints.constrainWidth((own.width * factor).roundToInt())
        val height = constraints.constrainHeight((own.height * factor).roundToInt())
        // A picture thousands of times longer than it is wide can come to more than a layout
        // can hold, which this cuts to what it can.
        Constraints.fitPrioritizingWidth(width, width, height, height)
    }
    val placeable = measurable.measure(room)
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

/**
 * A registered icon, drawn in this design system's icon set.
 *
 * What the Host registered is a meaning, `Back` or `Search`, never a picture and never a
 * system icon name. The artwork and its metrics come from the design system, so the same
 * declaration is a rounded thin stroke under Cupertino and a heavier flat-ended one under
 * Material 3 without the Host being told which platform it is on.
 */
@Composable
internal fun HostIcon(
    node: Node,
    modifier: Modifier,
    assets: AssetCache,
    dispatcher: EventDispatcher,
    theme: ResolvedTheme,
) {
    val paint = node.paintProp(PropertyKind.Color)
    val tint = if (paint != null) theme.color(paint) else theme.color(ColorRole.OnSurface)
    // A role on its own, with no asset: the same artwork a button or a destination draws
    // for it, at this design system's size for that role and in the icon's colour.
    val role = node.role(PropertyKind.Icon, IconRole.entries.toTypedArray())
    if (role != null) {
        RoleIcon(role, tint, theme, modifier)
        return
    }
    val pictureId = node.intProp(PropertyKind.IconAsset)?.toInt()
    if (pictureId != null) {
        val picture = assets.asset(pictureId)
        ReportMissingAsset(node.id, pictureId, picture, dispatcher)
        TintedIcon(picture, tint, theme, modifier)
        return
    }
    val assetId = node.intProp(PropertyKind.Asset)?.toInt()
    val asset = assetId?.let(assets::asset)
    ReportMissingAsset(node.id, assetId, asset, dispatcher)
    when (asset) {
        is Asset.Symbol -> {
            val style = theme.rules.icon(asset.role, theme)
            Canvas(modifier.size(style.size)) { drawSymbol(asset, style, tint) }
        }

        // An icon slot can also hold a picture. It still takes the icon's optical size, so
        // a row of icons lines up whatever each one was registered as.
        is Asset.Raster -> Canvas(modifier.size(theme.rules.icon(fallbackRole, theme).size).largePicture(asset)) {
            drawRaster(asset)
        }

        is Asset.Vector -> Canvas(modifier.size(theme.rules.icon(fallbackRole, theme).size)) {
            drawVector(asset)
        }

        // Neither a face nor a fill has a shape to draw. An `Icon` that names one is a
        // mistake, and the report above is what says so.
        is Asset.Font, is Asset.Brush, is Asset.Bytes -> Box(modifier)

        null -> Box(modifier)
    }
}

/**
 * A picture the application shipped, drawn as an icon: in the icon slot, at the optical
 * size of this design system's icons, and in the icon's colour.
 *
 * The picture is drawn into a layer of its own and the layer is put down through a tint,
 * which keeps what the picture covered and how opaque it was there, and replaces its colour.
 * So a black stroke comes out in the tint, a stroke at half opacity comes out in the tint at
 * half opacity, and a fill and a stroke are treated alike. The tint is resolved from the
 * theme on every composition, so a role follows the light and the dark scheme.
 */
@Composable
private fun TintedIcon(picture: Asset?, tint: Color, theme: ResolvedTheme, modifier: Modifier) {
    val sized = modifier.size(theme.rules.icon(fallbackRole, theme).size)
    val layer = remember(tint) { Paint().apply { colorFilter = ColorFilter.tint(tint, BlendMode.SrcIn) } }
    when (picture) {
        is Asset.Vector -> Canvas(sized) { tinted(layer) { drawVectorDocumentFitted(picture.document) } }
        is Asset.Raster -> Canvas(sized.largePicture(picture)) { tinted(layer) { drawRaster(picture) } }
        // A meaning has its own artwork, which already takes the icon's colour.
        is Asset.Symbol -> {
            val style = theme.rules.icon(picture.role, theme)
            Canvas(modifier.size(style.size)) { drawSymbol(picture, style, tint) }
        }
        // Neither a face, a fill nor raw bytes is a picture, and a missing id has been reported.
        is Asset.Font, is Asset.Brush, is Asset.Bytes, null -> Box(sized)
    }
}

/** Draws [content] in a layer put down through [layer]'s tint, keeping the content's alpha. */
private inline fun DrawScope.tinted(layer: Paint, content: DrawScope.() -> Unit) {
    drawIntoCanvas { canvas ->
        canvas.saveLayer(Rect(Offset.Zero, size), layer)
        content()
        canvas.restore()
    }
}

/**
 * One icon, drawn from its meaning in this design system's set.
 *
 * Used where the meaning is a property rather than a registered asset, which is how a
 * navigation destination carries its icon: there is no picture to register, only a role.
 */
@Composable
internal fun RoleIcon(
    role: IconRole,
    tint: Color,
    theme: ResolvedTheme,
    modifier: Modifier = Modifier,
) {
    val style = theme.rules.icon(role, theme)
    Canvas(modifier.size(style.size)) { drawRole(role, style, tint) }
}

/** Only one role is needed to ask the design system what an icon's optical size is. */
private val fallbackRole = IconRole.Back

/**
 * The design system's icons as pixels for an operating system menu, in [tint], for a
 * platform that has no symbol of its own for a role.
 *
 * Each icon is drawn the way [RoleIcon] draws it, scaled so the design system's optical
 * size fills the square it is asked for, strokes included, so it keeps its proportions at
 * any size a platform asks for.
 */
internal fun roleIconArt(theme: ResolvedTheme, tint: Color): OsMenuIconArt = OsMenuIconArt { role, sizePx ->
    if (sizePx <= 0) return@OsMenuIconArt null
    val style = theme.rules.icon(role, theme)
    if (style.size.value <= 0f) return@OsMenuIconArt null
    val bitmap = ImageBitmap(sizePx, sizePx)
    val square = Size(sizePx.toFloat(), sizePx.toFloat())
    CanvasDrawScope().draw(
        Density(sizePx / style.size.value),
        LayoutDirection.Ltr,
        androidx.compose.ui.graphics.Canvas(bitmap),
        square,
    ) {
        drawRole(role, style, tint)
    }
    bitmap
}

/**
 * Tells the Host once that the id names nothing.
 *
 * Once, not every frame: the report is keyed on the id, so a picture that stays missing
 * does not turn into a stream of events, and it goes out after composition rather than
 * during it.
 */
@Composable
private fun ReportMissingAsset(
    nodeId: Int,
    assetId: Int?,
    asset: Asset?,
    dispatcher: EventDispatcher,
) {
    if (assetId == null || asset != null) return
    LaunchedEffect(nodeId, assetId) {
        dispatcher.dispatch(
            HostEvent.ProtocolError(
                nodeId = nodeId,
                handlerId = 0,
                code = TableError.UNKNOWN_ASSET,
                message = "asset $assetId is not registered, so node $nodeId drew nothing",
            ),
        )
    }
}

/**
 * Tells an image's `on_error` handler that the picture it names was refused, once for each
 * registration, whether the refusal came before this node or after it.
 *
 * In a function of its own, so that a refusal that comes later, from the browser's decoder,
 * composes this again and not the image.
 */
@Composable
private fun ReportRefusedPicture(
    node: Node,
    assetId: Int?,
    assets: AssetCache,
    dispatcher: EventDispatcher,
) {
    val handler = node.handler(PropertyKind.OnImageError) ?: return
    val refusal = assetId?.let(assets::refusal) ?: return
    LaunchedEffect(node.id, refusal) {
        if (refusal.tell(node.id)) {
            dispatcher.dispatch(HostEvent.ImageError(node.id, handler, refusal.code, refusal.message))
        }
    }
}

/**
 * Lays the bitmap into the box it was given, as [scale] says.
 *
 * `Fit` keeps its proportions and shows all of it, centred. `Crop` keeps its proportions and
 * covers the box, centred, cut to the box. `FillBounds` stretches it to the box in each
 * direction on its own.
 */
private fun DrawScope.drawRaster(asset: Asset.Raster, scale: ContentScale = ContentScale.Fit) {
    asset.drawn?.let { drawBitmapScaled(it, scale) }
}

/**
 * An animated GIF or WebP, played here.
 *
 * Which frame is on screen is this side's state, as an open dialog's is: the Host said once
 * how the picture plays, and hears only that a run reached its end. The picture stands
 * still where it cannot be seen (no visible area) and where the system asks for reduced
 * motion, and carries on from where it stopped when it can be seen again.
 */
@Composable
private fun AnimatedHostImage(
    node: Node,
    modifier: Modifier,
    animation: AnimatedPicture,
    scale: ContentScale,
    dispatcher: EventDispatcher,
) {
    // Not sent, or 0, is `Auto`. A tag this renderer does not know was reported when it
    // arrived and is played as `Auto`.
    val playback = when (node.intProp(PropertyKind.ImagePlayback)) {
        1L -> ImagePlayback.Paused
        2L -> ImagePlayback.Once
        else -> ImagePlayback.Auto
    }
    val reducedMotion = rememberReducedMotion()
    val visible = remember { mutableStateOf(true) }
    val size = remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    val handler = node.handler(PropertyKind.OnMotionFinished)
    val player = animation.rememberPlayer(
        AnimationRun(playback, reducedMotion, visible.value),
        onFinished = {
            if (handler != null) {
                dispatcher.dispatch(
                    HostEvent.MotionFinished(
                        nodeId = node.id,
                        handlerId = handler,
                        widthDp = size.value.width / density.density,
                        heightDp = size.value.height / density.density,
                    ),
                )
            }
        },
    )
    Canvas(
        modifier.onGloballyPositioned { coordinates ->
            size.value = coordinates.size
            val bounds = coordinates.boundsInWindow()
            visible.value = bounds.width > 0f && bounds.height > 0f
        },
    ) {
        with(player) { drawFrame(scale) }
    }
}

/**
 * Lays the vector document into the box, as [fit] says.
 *
 * `Fit` hands a document with a viewBox the whole box and lets it place itself, which for a
 * document that does not say otherwise is the same centred, whole, proportional fit. A width
 * and height on its root do not hold it to that size, as a bitmap is not held to its pixels.
 * Everything else needs the document's own proportions: it is drawn into a box of its own
 * size, and that box is scaled onto the node's. A document that gives no size of its own has
 * no proportions to keep or to give up, and is given the whole box.
 */
private fun DrawScope.drawVector(asset: Asset.Vector, fit: ContentScale = ContentScale.Fit) {
    if (size.width <= 0f || size.height <= 0f) return
    val placesItself = fit == ContentScale.Fit && vectorHasViewBox(asset.document)
    val intrinsic = if (placesItself) null else vectorIntrinsicSize(asset.document)
    if (intrinsic == null) {
        drawVectorDocumentFitted(asset.document)
        return
    }
    val box = size
    var scaleX = box.width / intrinsic.width
    var scaleY = box.height / intrinsic.height
    if (fit != ContentScale.FillBounds) {
        val factor = if (fit == ContentScale.Crop) maxOf(scaleX, scaleY) else minOf(scaleX, scaleY)
        scaleX = factor
        scaleY = factor
    }
    val left = (box.width - intrinsic.width * scaleX) / 2f
    val top = (box.height - intrinsic.height * scaleY) / 2f
    clipRect {
        withTransform({
            translate(left, top)
            scale(scaleX, scaleY, pivot = Offset.Zero)
            // The document reads its size from the drawing area, so the area is made the
            // document's own size in the scaled space.
            inset(0f, 0f, box.width - intrinsic.width, box.height - intrinsic.height)
        }) {
            // Fitted, because a root may give a width and a height other than its viewBox's.
            drawVectorDocumentFitted(asset.document)
        }
    }
}

/**
 * Draws one icon's geometry at this design system's weight.
 *
 * The unit box the geometry is written in is scaled to the whole drawing area, and the
 * stroke is inset by half its width so a shape that touches the edge is not clipped in half.
 */
private fun DrawScope.drawSymbol(asset: Asset.Symbol, style: IconStyle, tint: Color) =
    drawRole(asset.role, style, tint)

/**
 * A run of points as a path, with each corner turned through an arc rather than met.
 *
 * A run whose last point repeats its first is a closed shape, and the path starts halfway
 * along one of its edges so that the corner where it began and ended is turned like the
 * others. Left as it came, that one corner stayed square while the other three were round,
 * which is more obviously wrong than four square ones.
 *
 * The turn is shortened where an edge is too short to give it room, so a small glyph does
 * not round itself away.
 */
internal fun turnedPath(points: List<Offset>, corner: Float): Path {
    val closed = points.size >= 4 && points.first() == points.last()
    val run = if (!closed) {
        points
    } else {
        val ring = points.dropLast(1)
        val seam = (ring.last() + ring.first()) / 2f
        listOf(seam) + ring + listOf(seam)
    }
    val path = Path()
    path.moveTo(run.first().x, run.first().y)
    if (corner <= 0f || run.size < 3) {
        run.drop(1).forEach { path.lineTo(it.x, it.y) }
        return path
    }
    for (index in 1 until run.size - 1) {
        val before = run[index - 1]
        val here = run[index]
        val after = run[index + 1]
        val back = (before - here).getDistance()
        val on = (after - here).getDistance()
        if (back == 0f || on == 0f) {
            path.lineTo(here.x, here.y)
            continue
        }
        val entry = minOf(corner, back / 2f)
        val exit = minOf(corner, on / 2f)
        val from = here + (before - here) * (entry / back)
        val to = here + (after - here) * (exit / on)
        path.lineTo(from.x, from.y)
        path.quadraticTo(here.x, here.y, to.x, to.y)
    }
    path.lineTo(run.last().x, run.last().y)
    return path
}

private fun DrawScope.drawRole(role: IconRole, style: IconStyle, tint: Color) {
    val stroke = style.strokeWidth.toPx()
    val inset = stroke / 2f
    val box = Size(size.width - stroke, size.height - stroke)
    if (box.width <= 0f || box.height <= 0f) return
    fun at(point: Offset) =
        Offset(inset + point.x * box.width, inset + point.y * box.height)

    val geometry = iconGeometry(role)
    val outline = Stroke(width = stroke, cap = style.cap, join = style.join)
    // As a path per run, not a line per pair. Drawn pair by pair, every corner in every
    // glyph was two ends laid over each other and the design system's join never applied
    // to anything: a frame came out with four blunt corners whatever the system asked for.
    geometry.strokes.forEach { points ->
        if (points.size < 2) return@forEach
        drawPath(turnedPath(points.map(::at), style.corner.toPx()), tint, style = outline)
    }
    geometry.dots.forEach { dot ->
        drawCircle(
            color = tint,
            radius = dot.radius * minOf(box.width, box.height),
            center = at(dot.center),
            style = if (dot.filled) Fill else outline,
        )
    }
}
