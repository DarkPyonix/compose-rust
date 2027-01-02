package dev.darkpyonix.composerust.test

import dev.darkpyonix.composerust.protocol.ColorScheme
import dev.darkpyonix.composerust.protocol.DesignSystem
import dev.darkpyonix.composerust.protocol.Modifier as ProtocolModifier
import dev.darkpyonix.composerust.protocol.Mutation
import dev.darkpyonix.composerust.protocol.Paint
import dev.darkpyonix.composerust.protocol.PropertyKind
import dev.darkpyonix.composerust.protocol.PropertyValue
import dev.darkpyonix.composerust.protocol.ScrollWire
import dev.darkpyonix.composerust.protocol.ScrollbarWidth
import dev.darkpyonix.composerust.protocol.Theme
import dev.darkpyonix.composerust.protocol.WidgetKind
import kotlin.math.sqrt
import kotlin.time.TimeSource

/** The page the native view tests scroll, the same on every target. */
internal object NativeViewPage {
    const val ROOT = 1
    const val LIST = 2
    const val GAP = 3
    const val MARK_ABOVE = 4
    const val VIEW = 5
    const val MARK_BELOW = 6
    const val FILLER = 7
    const val FOCUS_HANDLER = 51L

    const val GREEN = 0xFF00C000.toInt()
    const val BLUE = 0xFF0000E0.toInt()

    /** The view sizes and the column, in points. */
    const val COLUMN_W = 300f
    const val COLUMN_H = 260f
    const val GAP_H = 60f
    const val MARK_H = 40f
    const val VIEW_H = 100f

    fun theme() = Mutation.SetTheme(Theme(DesignSystem.Material3, DesignSystem.Material3, ColorScheme.Light, adaptive = false))

    fun box(id: Int, width: Float, height: Float, argb: Int? = null): List<Mutation> = buildList {
        add(Mutation.Create(id, WidgetKind.Box))
        add(Mutation.SetModifier(id, 0, ProtocolModifier.Size(width, height)))
        if (argb != null) add(Mutation.SetModifier(id, 1, ProtocolModifier.Background(Paint.Literal(argb))))
    }

    fun nativeView(id: Int, width: Float, height: Float, handle: Long): List<Mutation> = listOf(
        Mutation.Create(id, WidgetKind.NativeView),
        Mutation.SetModifier(id, 0, ProtocolModifier.Size(width, height)),
        Mutation.SetProp(id, PropertyKind.OnNativeViewFocus, PropertyValue.Integer(FOCUS_HANDLER)),
        Mutation.AttachNativeView(id, handle),
    )

    /**
     * A green page, and on it a column [COLUMN_W] by [COLUMN_H] points that scrolls: a gap, a blue
     * marker, the view, another blue marker, and a long filler. The view starts at y 100.
     */
    fun page(handle: Long, viewCount: Int = 1, extraHandles: List<Long> = emptyList()): List<Mutation> = buildList {
        add(theme())
        add(Mutation.Create(ROOT, WidgetKind.Row))
        add(Mutation.SetModifier(ROOT, 0, ProtocolModifier.FillMaxWidth))
        add(Mutation.SetModifier(ROOT, 1, ProtocolModifier.FillMaxHeight))
        add(Mutation.SetModifier(ROOT, 2, ProtocolModifier.Background(Paint.Literal(GREEN))))
        add(Mutation.Create(LIST, WidgetKind.ScrollColumn))
        add(Mutation.SetModifier(LIST, 0, ProtocolModifier.Size(COLUMN_W, COLUMN_H)))
        add(Mutation.Insert(ROOT, LIST, 0))
        addAll(box(GAP, COLUMN_W, GAP_H))
        add(Mutation.Insert(LIST, GAP, 0))
        addAll(box(MARK_ABOVE, COLUMN_W, MARK_H, BLUE))
        add(Mutation.Insert(LIST, MARK_ABOVE, 1))
        if (handle != 0L) {
            addAll(nativeView(VIEW, COLUMN_W, VIEW_H, handle))
        } else {
            addAll(box(VIEW, COLUMN_W, VIEW_H))
        }
        add(Mutation.Insert(LIST, VIEW, 2))
        addAll(box(MARK_BELOW, COLUMN_W, MARK_H, BLUE))
        add(Mutation.Insert(LIST, MARK_BELOW, 3))
        // More views below, for the benchmark.
        extraHandles.forEachIndexed { index, extra ->
            val id = 100 + index
            if (extra != 0L) addAll(nativeView(id, COLUMN_W, 60f, extra)) else addAll(box(id, COLUMN_W, 60f))
            add(Mutation.Insert(LIST, id, 4 + index))
        }
        addAll(box(FILLER, COLUMN_W, 2000f))
        add(Mutation.Insert(LIST, FILLER, 4 + extraHandles.size))
    }

    fun scrollTo(y: Double, animate: Boolean = false) =
        Mutation.ScrollTo(LIST, 0, ScrollWire.TO_Y or (if (animate) ScrollWire.TO_ANIMATE else 0), 0.0, y)

    /**
     * The page whose frames are timed: [first] and [extra] are the native views, or 0 for a
     * plain box in a view's place.
     *
     * Without the column's scrollbar: it lingers and fades for most of a second after every
     * scroll, and those frames move nothing. With it, three frames in four were the bar's, and
     * the median was a frame the scroll had no part in.
     */
    fun timedPage(first: Long, extra: List<Long>): List<Mutation> =
        page(first, extraHandles = extra) +
            Mutation.SetProp(LIST, PropertyKind.ScrollbarWidth, PropertyValue.Integer((ScrollbarWidth.None.ordinal + 1).toLong()))
}

/** Fewer frames than this and the middle one says little about the rest. */
internal const val FRAMES_FOR_A_MEDIAN = 30

/** How many pairs the frame budget is judged from. */
internal const val FRAME_BUDGET_PAIRS = 12

/**
 * One measurement of the page without native views and the measurement of the page with them
 * taken right after it, as median frame times in milliseconds.
 */
internal data class FramePair(val without: Double, val with: Double)

internal enum class FrameBudget {
    /** The measured cost is not shown to be over the allowance. */
    INSIDE,

    /** The measured cost is over the allowance by more than its noise. */
    OVER,

    /** Too few pairs, or a time that is not a positive finite number: nothing was judged. */
    NOT_MEASURED,
}

/**
 * What the views cost a frame, [cost] (the mean of the paired differences) and its
 * [standardError], against the [allowance] at the mean [baseline], all in milliseconds.
 */
internal data class FrameBudgetVerdict(
    val budget: FrameBudget,
    val cost: Double,
    val standardError: Double,
    val baseline: Double,
    val allowance: Double,
    val reason: String,
) {
    val margin: Double get() = allowance - cost
}

/**
 * Judges the frame budget from interleaved pairs.
 *
 * The cost is the mean of the paired differences, with minus without; each pair is measured
 * back to back, so load on the machine lands on both of its halves. The allowance is a tenth
 * of the mean frame time without views, plus 0.05 ms for the clock. The verdict is over when
 * the cost minus two standard errors of that mean is still above the allowance.
 *
 * What it proves: the test fails when the measurement shows the cost over the budget. What it
 * does not: a single pair's difference swings by about 0.3 ms on a loaded machine, so with
 * twelve pairs two standard errors are about 0.17 ms, and a cost over the allowance by less
 * than that is not told apart from noise. The test reliably catches a cost of about 0.3 ms a
 * frame over the allowance and up. Telling smaller overruns apart needs many more pairs (about
 * 65, ten minutes of measuring), which is not what a test run can afford.
 *
 * Two rules were tried first and dropped. The lowest median of each page paired one lucky
 * fast baseline with whatever the other page did, and failed fine runs. The best single pair
 * failed a fine run about a quarter of the time over five pairs, and let most real
 * regressions through.
 */
internal fun judgeFrameBudget(pairs: List<FramePair>): FrameBudgetVerdict {
    fun refused(reason: String) = FrameBudgetVerdict(FrameBudget.NOT_MEASURED, Double.NaN, Double.NaN, Double.NaN, Double.NaN, reason)
    if (pairs.size < 2) return refused("${pairs.size} pairs measured; a spread needs two at least")
    val bad = pairs.firstOrNull { pair -> listOf(pair.without, pair.with).any { !it.isFinite() || it <= 0.0 } }
    if (bad != null) return refused("a frame time that is not a positive finite number: $bad")
    val differences = pairs.map { it.with - it.without }
    val cost = differences.average()
    val variance = differences.sumOf { (it - cost) * (it - cost) } / (differences.size - 1)
    val standardError = sqrt(variance / differences.size)
    val baseline = pairs.map { it.without }.average()
    val allowance = 0.10 * baseline + 0.05
    val over = cost - 2 * standardError > allowance
    val reason = "${if (over) "over" else "inside"}: cost ${thousandths(cost)} ms, less two standard errors " +
        "${thousandths(cost - 2 * standardError)} ms, against ${thousandths(allowance)} ms allowed"
    return FrameBudgetVerdict(if (over) FrameBudget.OVER else FrameBudget.INSIDE, cost, standardError, baseline, allowance, reason)
}

/** [value] cut to three decimals, for printing. */
internal fun thousandths(value: Double) = (value * 1000).toLong() / 1000.0

internal fun List<Long>.medianMs(): Double = this[size / 2] / 1e6

internal fun FramePair.printed() = "(${thousandths(without)}, ${thousandths(with)})"

internal fun FrameBudgetVerdict.printed(): String =
    "fr81 native views cost ${thousandths(cost)} ms a frame (standard error ${thousandths(standardError)} ms) at a baseline of " +
        "${thousandths(baseline)} ms; allowed ${thousandths(allowance)} ms; margin ${thousandths(margin)} ms"

/** How long the page is given for one animated scroll, in milliseconds. */
internal const val SCROLL_PASS_MILLIS = 1200L

/** Where scroll number [pass] goes: down on the even ones and back up on the odd ones. */
internal fun scrollOfPass(pass: Int, scale: Double): Mutation =
    NativeViewPage.scrollTo(if (pass % 2 == 0) 900.0 * scale else 0.0, animate = true)

/** Whether a scroll back and forth needs another pass, with [frames] frames drawn so far. */
internal fun needsAnotherPass(pass: Int, frames: Int): Boolean = pass < 3 || (frames < FRAMES_FOR_A_MEDIAN && pass < 24)

/**
 * The median frame time, in milliseconds, of an animated scroll back and forth. [send] gives
 * the page a batch. [turn] runs one turn of the target's own loop and answers how long the
 * frame it drew took in nanoseconds, or null when it drew none.
 */
internal fun medianScrollingFrameMs(scale: Double, send: (Mutation) -> Unit, turn: () -> Long?): Double {
    val times = ArrayList<Long>()
    var pass = 0
    while (needsAnotherPass(pass, times.size)) {
        send(scrollOfPass(pass, scale))
        val begun = TimeSource.Monotonic.markNow()
        while (begun.elapsedNow().inWholeMilliseconds < SCROLL_PASS_MILLIS) turn()?.let { times += it }
        pass++
    }
    check(times.size >= FRAMES_FOR_A_MEDIAN) { "frames drawn: ${times.size} in $pass passes" }
    times.sort()
    return times.medianMs()
}

/** How a verdict is said: what was judged, or both frame times where nothing is judged. */
internal fun FrameBudgetVerdict.outcome(judged: Boolean): String =
    if (judged) {
        budget.name.lowercase()
    } else {
        "fr81 frame budget not judged on CI: without views ${thousandths(baseline)} ms, with four ${thousandths(baseline + cost)} ms"
    }

/**
 * Prints what [pairs] say about [target], and fails when they say nothing. The budget itself is
 * judged only where [judged]: a shared runner's frame times swing by more than the tenth it
 * allows. [clock] says what the times are.
 */
internal fun recordFrameBudget(target: String, clock: String, pairs: List<FramePair>, judged: Boolean) {
    val verdict = judgeFrameBudget(pairs)
    println("fr81 $target frame time pairs (without views, with four) in ms of $clock: ${pairs.joinToString { it.printed() }}")
    println("$target: ${verdict.printed()}; ${verdict.outcome(judged)}")
    check(verdict.budget != FrameBudget.NOT_MEASURED) { verdict.reason }
    if (judged) {
        check(verdict.budget == FrameBudget.INSIDE) { "four native views cost more than the budget allows: ${verdict.reason}" }
    }
}
