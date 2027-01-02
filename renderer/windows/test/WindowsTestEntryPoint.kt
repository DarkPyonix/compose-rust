@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class, kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.darkpyonix.composerust.test

import kotlin.native.CName
import kotlin.native.internal.test.GeneratedSuites
import kotlin.native.internal.test.testLauncherEntryPoint
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.get
import kotlinx.cinterop.toKString

/** No suite registered itself, so there was nothing to run. Not 1, which a failed test gives. */
private const val NO_TESTS = 3

/**
 * Runs this module's tests, for the C `main` in `windows/native/windows_test_main.c`.
 *
 * The tests are a static library inside an MSVC executable, as the renderer is in an
 * application, so there is no Kotlin `main` to start them. The compiler puts a suite for each
 * test class in the library all the same, and the suites are registered by the time this is
 * called, because entering Kotlin starts its runtime on the calling thread.
 *
 * [argv] is `main`'s, program name first; the rest are the Kotlin/Native test runner's own
 * options, such as `--ktest_filter`. Returns the exit code: 0 when every test passed, 1 when one
 * failed.
 */
@CName("compose_rust_renderer_tests_run")
fun runRendererTests(argc: Int, argv: CPointer<CPointerVar<ByteVar>>?): Int {
    if (GeneratedSuites.suites.sumOf { it.size } == 0) {
        println("no test suite is registered in this executable")
        return NO_TESTS
    }
    val options = (1 until argc).mapNotNull { argv?.get(it)?.toKString() }
    return testLauncherEntryPoint(options.toTypedArray())
}
