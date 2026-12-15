package org.monogram.benchmark

import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until

internal const val TARGET_PACKAGE = "org.monogram.benchmark"
private const val TIMEOUT_MS = 15_000L

internal fun MacrobenchmarkScope.awaitSignIn() {
    check(device.wait(Until.hasObject(By.text("Log in to Telegram")), TIMEOUT_MS)) {
        "Expected a fresh signed-out target in English"
    }
    check(device.wait(Until.hasObject(By.desc("Connection settings")), TIMEOUT_MS))
}

internal fun MacrobenchmarkScope.openAndCloseConnectionSettings() {
    device.findObject(By.desc("Connection settings")).click()
    check(device.wait(Until.hasObject(By.text("Saved proxies")), TIMEOUT_MS)) {
        "Connection settings did not render"
    }
    check(device.wait(Until.hasObject(By.desc("Back")), TIMEOUT_MS))
    device.findObject(By.desc("Back")).click()
    awaitSignIn()
}
