package dev.darkpyonix.composerust.runtime

/**
 * Whether this renderer records frame phases. A build constant, so a renderer built without
 * it carries no clock read and no branch for them: every use is behind `if (FRAME_PHASES)`
 * and the compiler drops it. `renderer/scripts/frame-phases-variant.sh` sets it to true for
 * a build with the `framePhases` feature and puts it back afterwards.
 */
internal const val FRAME_PHASES = false
