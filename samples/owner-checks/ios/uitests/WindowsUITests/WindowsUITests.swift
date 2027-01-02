import XCTest

/// The owner-checks sample's windows check on an iPad simulator, driven from outside its process
/// as a user would. `scripts/fr53-ios-windows-check.sh` installs the application afresh before
/// each case, because the system brings an application's scenes back when it starts again. XCTest
/// runs only methods whose names start with `test`, hence the prefix.
final class WindowsUITests: XCTestCase {
    // The sample's identifier, from its Dioxus.toml.
    private let app = XCUIApplication(bundleIdentifier: "dev.darkpyonix.composerust.samples.ownerchecks")

    // What the windows check says (samples/owner-checks/src/windows_check.rs).
    private let openSecond = "Open a second window"
    private let press = "Count a press in every window"
    private let wait: TimeInterval = 20

    override func setUpWithError() throws {
        continueAfterFailure = false
        XCTAssertEqual(UIDevice.current.userInterfaceIdiom, .pad, "these cases need an iPad simulator")
        app.launch()
        XCTAssertTrue(app.buttons[openSecond].waitForExistence(timeout: wait), "the first window draws")
    }

    /// A second `Window` node is a second scene beside the first, and both draw one state: a
    /// press in the new one is counted in both.
    func test_fr53_ipados_second_window_is_a_second_scene() {
        app.buttons[openSecond].tap()
        XCTAssertTrue(app.staticTexts["Second window"].waitForExistence(timeout: wait), "the second window draws")
        expect(app.buttons.matching(identifier: press), count: 2, "both scenes are on the screen")

        // The button that is not in the first window's `UIWindow`.
        let second = app.windows.containing(.staticText, identifier: "Second window").buttons[press].firstMatch
        XCTAssertTrue(second.waitForExistence(timeout: wait), "the second scene has its own window")
        second.tap()
        expect(app.staticTexts.matching(identifier: "Presses in every window: 1"), count: 2, "both scenes show the press")
    }

    /// A tab let go at the edge of the screen becomes a scene, and the application hears its key.
    func test_fr53_ipados_drop_at_edge_requests_a_window() {
        let tab = app.staticTexts["Tab A"]
        XCTAssertTrue(tab.waitForExistence(timeout: wait), "the tab is in the first window")
        let edge = XCUIApplication(bundleIdentifier: "com.apple.springboard")
            .coordinate(withNormalizedOffset: CGVector(dx: 0.995, dy: 0.5))
        tab.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
            .press(forDuration: 1.0, thenDragTo: edge, withVelocity: .slow, thenHoldForDuration: 1.5)
        let heard = app.staticTexts["Last window event: WindowRequested \"tab:a\""].firstMatch
        XCTAssertTrue(heard.waitForExistence(timeout: wait), "the application hears the tab's key")
        let window = app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH %@", "This tab was pulled out"))
        XCTAssertTrue(window.firstMatch.waitForExistence(timeout: wait), "the tab's window draws")
    }

    private func expect(_ query: XCUIElementQuery, count: Int, _ message: String) {
        let reached = XCTNSPredicateExpectation(predicate: NSPredicate(format: "count == %d", count), object: query)
        let result = XCTWaiter.wait(for: [reached], timeout: wait)
        XCTAssertEqual(result, .completed, "\(message): \(query.count) found")
    }
}
