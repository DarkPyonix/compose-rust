/*
 * The `main` of the Windows renderer's tests. The tests are a Kotlin/Native static library, and
 * desktop/scripts/test-windows.sh links it into an MSVC executable with this and the renderer kit.
 */
#include <stdio.h>

/* windows/test/WindowsTestEntryPoint.kt. The generated header spells argv as void *. */
int compose_rust_renderer_tests_run(int argc, void *argv);

int main(int argc, char **argv) {
    int status = compose_rust_renderer_tests_run(argc, argv);
    fflush(stdout);
    return status;
}
