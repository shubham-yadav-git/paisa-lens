import XCTest

/// End to end through Apple's Shortcuts app: build a shortcut that runs Paisa Lens's
/// "Log bank message" action on the clipboard, run it, and check the app's reply.
/// Run with: xcodebuild test -scheme ShortcutsE2E -destination 'platform=iOS Simulator,name=iPhone 17'
final class ShortcutsE2ETests: XCTestCase {
    let shortcuts = XCUIApplication(bundleIdentifier: "com.apple.shortcuts")
    let springboard = XCUIApplication(bundleIdentifier: "com.apple.springboard")
    static let sms = "Sent Rs.1.00 From HDFC Bank A/C *1234 To TEST SHOP On 24/12/26 Ref 436512345678"

    func dismissSystemAlerts() {
        for b in ["Not Now", "Allow Paste", "Allow", "OK"] where springboard.buttons[b].exists {
            springboard.buttons[b].tap(); sleep(1)
        }
    }

    func testLogBankMessageThroughShortcuts() throws {
        // Not launched by the test (XCTest attaching to the app changes how it starts).
        // The app must have been opened once since install so its actions are registered.
        let app = XCUIApplication(bundleIdentifier: "com.shubhamy.paisalens")
        UIPasteboard.general.string = Self.sms
        shortcuts.terminate()               // fresh state: no editor left open by an earlier run
        shortcuts.launch()
        sleep(2)
        if shortcuts.buttons["BackButton"].exists && !shortcuts.buttons["Create Shortcut"].exists { shortcuts.buttons["BackButton"].tap(); sleep(1) }
        if shortcuts.alerts.buttons["OK"].exists { shortcuts.alerts.buttons["OK"].tap() }
        shortcuts.buttons["Create Shortcut"].tap()
        sleep(2)
        let search = shortcuts.searchFields["Search Actions"]
        XCTAssertTrue(search.waitForExistence(timeout: 5))
        search.tap(); sleep(1)
        search.typeText("Log bank message")
        sleep(2)
        shortcuts.cells["Log bank message"].firstMatch.tap()
        sleep(2)
        dismissSystemAlerts()
        let row = shortcuts.otherElements["Log , Message,  in Paisa Lens"]
        row.coordinate(withNormalizedOffset: CGVector(dx: 0.3, dy: 0.28)).tap()
        sleep(2)
        dismissSystemAlerts()
        let clip = shortcuts.buttons["Clipboard"]
        XCTAssertTrue(clip.waitForExistence(timeout: 5))
        clip.coordinate(withNormalizedOffset: CGVector(dx: 0.2, dy: 0.5)).tap()
        sleep(1)
        shortcuts.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.45)).tap()   // end editing
        sleep(1)
        shortcuts.buttons["play"].tap()
        sleep(4)
        dismissSystemAlerts()
        // If the parameter wasn't bound, iOS asks for the message: answer the prompt.
        let prompt = springboard.textViews.firstMatch
        if prompt.waitForExistence(timeout: 3) {
            prompt.typeText(Self.sms)
            springboard.staticTexts["Done"].tap()
        }
        sleep(6)
        dismissSystemAlerts()
        let reply = NSPredicate(format: "label CONTAINS[c] %@", "Logged in Paisa Lens")
        let found = shortcuts.descendants(matching: .any).matching(reply).firstMatch.exists
            || springboard.descendants(matching: .any).matching(reply).firstMatch.exists
        XCTAssertTrue(found, "Paisa Lens didn't reply 'Logged in Paisa Lens'")
        // The action must run in the background: Paisa Lens must not come to the front.
        XCTAssertNotEqual(app.state, .runningForeground, "Running the action opened Paisa Lens")
    }
}
