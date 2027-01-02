package dev.darkpyonix.composerust.tooling

import dev.darkpyonix.composerust.ui.platform.runRenderer

/**
 * JVM development shell for the interpreter.
 *
 * The screen itself is [m0DemoHost], which the web development shell renders too: one
 * scripted Host, so a change to the demo screen is seen on both without building Rust.
 */
fun main() = runRenderer { m0DemoHost() }
