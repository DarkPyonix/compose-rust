import Foundation
import SwiftUI
import KotlinModules

// The application the webview cases run in: a window scene in the foreground, which the bare
// test executable Amper runs on a simulator does not have. The cases start once it shows.
//
// They start from a run-loop timer, not from a main-queue block: the web view delivers its
// callbacks on the main queue, which is serial, so a case that waits inside a main-queue block
// would turn the run loop without that queue ever draining.
//
// SwiftUI's names are written with their module, as the renderer's Kotlin has some of the same.
@main
struct WebViewProbeApp: SwiftUI.App {
    var body: some SwiftUI.Scene {
        SwiftUI.WindowGroup {
            SwiftUI.Text("webview probe").onAppear {
                Foundation.Timer.scheduledTimer(withTimeInterval: 0, repeats: false) { _ in
                    exit(WebViewProbeKt.runWebViewProbe())
                }
            }
        }
    }
}
