# Desktop accessibility check

Does a screen reader see what the desktop renderer draws? The elements, their labels and their
values are read by a program. Whether VoiceOver's speech makes sense needs a person, and that
procedure is at the end of this file.

On macOS the renderer hands the scene's semantics to AppKit after each frame
(`renderer/desktop/src/AppKitAccessibility.kt` and the fork's AppKit window), and AppKit answers
VoiceOver from it.

## Tools

`ax-dump.swift` walks a running process's accessibility tree with
`AXUIElementCreateApplication` and prints roles, labels and values. This is the same tree
VoiceOver reads, so it is real evidence rather than a proxy, and it can run unattended.

    swift ax-dump.swift <pid> [maxDepth]

It needs the calling terminal to hold the Accessibility permission (System Settings >
Privacy & Security > Accessibility). Without it the reads fail with `-25211`
(`kAXErrorAPIDisabled`) and the tool says so, rather than printing an empty tree and
letting an unrelated permission problem look like a renderer failure.

What it cannot tell you is whether VoiceOver's *speech* is sensible: reading order, whether
a label is useful rather than merely present, and whether focus follows the caret. That
part needs a human, and the procedure is at the end of this file.

## Automated procedure

    cargo run -p sample-calculator &
    swift experiments/accessibility/ax-dump.swift "$(pgrep -f sample-calculator)"

Under the window there must be a labelled element for every control the sample draws, not a bare
window, and the application must still be running after the dump.

## Manual VoiceOver procedure (needs a human)

The tree dump proves the elements and labels are exposed; only a listener can confirm VoiceOver
speaks them usefully.

Setup. Grant Accessibility permission to the terminal you will use, or the dump step fails with
`-25211`. Start a sample with `cargo run -p sample-calculator`.

Turn VoiceOver on with Command-F5. Keep the VoiceOver caption panel visible (VoiceOver
Utility > General > Show caption panel) so the spoken text can be transcribed and pasted
into the result rather than recalled.

Steps, recording the spoken text verbatim for each:

1. Click the app window. VoiceOver should announce the window by name.
2. Press Control-Option-Shift-Down to enter the window's contents. Expected: it does not
   announce an empty group.
3. Press Control-Option-Right repeatedly to walk every element. Expected: the static text
   is read with its content, and the button is read with its label followed by "button".
   Record the order and compare it with the visual order.
4. On the button, press Control-Option-Space. Expected: the button activates and the label
   text updates, and VoiceOver announces the new value.
5. Press Tab, then Shift-Tab. Expected: focus moves between the focusable controls, the
   focus ring is visible, and VoiceOver announces each newly focused element.
6. If the screen under test has a text field, focus it and type. Expected: the typed
   characters are echoed. Then switch to a Korean input source and type a syllable.
   Expected: the composing text is announced without the process aborting. This crosses the
   input method path and the accessibility path at once.
7. Turn VoiceOver off with Command-F5 and confirm the app is still running. A crash that
   only appears on VoiceOver teardown is a distinct failure worth recording.

Record for each step: the spoken text, and whether it matched the expectation.
