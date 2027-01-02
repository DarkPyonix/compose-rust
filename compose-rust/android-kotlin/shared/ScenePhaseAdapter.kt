package dev.darkpyonix.composerust.runtime

// The one place the renderer meets the scene's phase callback. A window the renderer draws
// itself runs recomposition, layout and drawing one after the other and records each there
// (SceneFrames). Where the toolkit's own window draws the scene, all three are inside one call
// of the toolkit's, so only it can say where each one starts and ends. The Compose fork gives its scene a small observer for that; it is not part
// of Compose's stable API, so everything that touches it stays in this file, and moving the
// fork's pin is the only change it ever needs.
//
// Until a scene reports its phases, a frame that did not open compose, layout or draw marks
// them not measured (FramePhaseFlags.SCENE_AND_PRESENT), so a missing callback never reads as
// a phase that took no time.

/** Told by the scene where each of its phases starts and ends, on the UI thread. */
internal interface ScenePhaseObserver {
    fun onComposeStart()
    fun onComposeEnd()
    fun onLayoutStart()
    fun onLayoutEnd()
    fun onDrawStart()
    fun onDrawEnd()
}

/** A scene that reports its phases to one observer, or to none when given null. */
internal interface ScenePhaseSource {
    fun setScenePhaseObserver(observer: ScenePhaseObserver?)
}

/**
 * Records [scene]'s compose, layout and draw phases with [recorder]. Answers the function that
 * stops it, which takes the observer off the scene.
 */
internal fun attachScenePhases(scene: ScenePhaseSource, recorder: FramePhaseRecorder): () -> Unit {
    val observer = object : ScenePhaseObserver {
        override fun onComposeStart() = recorder.begin(FramePhase.Compose)
        override fun onComposeEnd() = recorder.end(FramePhase.Compose)
        override fun onLayoutStart() = recorder.begin(FramePhase.Layout)
        override fun onLayoutEnd() = recorder.end(FramePhase.Layout)
        override fun onDrawStart() = recorder.begin(FramePhase.Draw)
        override fun onDrawEnd() = recorder.end(FramePhase.Draw)
    }
    scene.setScenePhaseObserver(observer)
    return { scene.setScenePhaseObserver(null) }
}
