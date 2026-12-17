package org.monogram.benchmark

import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import androidx.test.uiautomator.waitForStable

internal const val TARGET_PACKAGE = "org.monogram.benchmark"
private const val TIMEOUT_MS = 15_000L
private val signInTitle = By.pkg(TARGET_PACKAGE).text("Log in to Telegram")
private val savedProxies = By.pkg(TARGET_PACKAGE).text("Saved proxies")
private val connectionSettings = By.pkg(TARGET_PACKAGE).desc("Connection settings")
private val toolbarBack = By.pkg(TARGET_PACKAGE).desc("Back")

internal fun MacrobenchmarkScope.awaitSignIn() {
    check(device.wait(Until.hasObject(signInTitle), TIMEOUT_MS)) {
        "Expected a fresh signed-out target in English"
    }
    check(device.wait(Until.hasObject(connectionSettings), TIMEOUT_MS))
}

internal fun MacrobenchmarkScope.openAndCloseConnectionSettings() {
    device.findObject(connectionSettings).click()
    check(device.wait(Until.hasObject(savedProxies), TIMEOUT_MS)) {
        "Connection settings did not render"
    }
    // The new screen is discoverable before the sign-in screen finishes its exit transition.
    check(device.wait(Until.gone(signInTitle), TIMEOUT_MS)) { "Sign-in did not exit" }
    val back = checkNotNull(device.wait(Until.findObject(toolbarBack), TIMEOUT_MS)) { "Missing toolbar Back" }
    // The outgoing title may already be gone while the incoming toolbar is still moving.
    check(!back.waitForStable(requireStableScreenshot = false).isTimeout) { "Toolbar Back did not settle" }
    val center = checkNotNull(device.findObject(toolbarBack)) { "Missing settled toolbar Back" }.visibleCenter
    check(device.click(center.x, center.y)) { "Could not tap toolbar Back" }
    check(device.wait(Until.gone(savedProxies), TIMEOUT_MS)) {
        "Connection settings did not close after toolbar Back"
    }
    awaitSignIn()
}
