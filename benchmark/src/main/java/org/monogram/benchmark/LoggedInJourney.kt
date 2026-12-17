package org.monogram.benchmark

import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import androidx.test.uiautomator.waitForStable

internal const val EXTRA_SEED_LOGGED_IN = "org.monogram.benchmark.SEED_LOGGED_IN"
private const val LOGGED_IN_TIMEOUT_MS = 15_000L
private val primaryChat = By.pkg(TARGET_PACKAGE).text("Benchmark Team")
private val seededMessage = By.pkg(TARGET_PACKAGE).text("Benchmark message #24 exercising dialog layout and text rendering.")
private val dialogBack = By.pkg(TARGET_PACKAGE).desc("Back")

internal fun clearTargetPackageData() {
    val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    device.executeShellCommand("pm clear $TARGET_PACKAGE")
}

internal fun MacrobenchmarkScope.startLoggedInAndWait() {
    startActivityAndWait { intent ->
        intent.putExtra(EXTRA_SEED_LOGGED_IN, true)
    }
    awaitChatsHome()
}

internal fun MacrobenchmarkScope.awaitChatsHome() {
    check(device.wait(Until.hasObject(primaryChat), LOGGED_IN_TIMEOUT_MS)) {
        "Expected seeded chats home screen"
    }
}

internal fun MacrobenchmarkScope.browseChatsAndDialog() {
    val chatItem = checkNotNull(device.wait(Until.findObject(primaryChat), LOGGED_IN_TIMEOUT_MS)) {
        "Missing primary seeded chat"
    }
    val chatBounds = chatItem.visibleBounds
    val chatsList =
        device.findObjects(By.pkg(TARGET_PACKAGE).scrollable(true)).firstOrNull { container ->
            val box = container.visibleBounds
            chatBounds.centerX() in box.left..box.right && chatBounds.centerY() in box.top..box.bottom
        }
    chatsList?.let {
        it.scroll(Direction.DOWN, 0.7f)
        it.scroll(Direction.UP, 0.7f)
    }

    checkNotNull(device.wait(Until.findObject(primaryChat), LOGGED_IN_TIMEOUT_MS)) {
        "Primary seeded chat unavailable after scroll"
    }.click()

    val message = checkNotNull(device.wait(Until.findObject(seededMessage), LOGGED_IN_TIMEOUT_MS)) {
        "Dialog messages did not render"
    }
    val msgBounds = message.visibleBounds
    val dialogList =
        device.findObjects(By.pkg(TARGET_PACKAGE).scrollable(true)).firstOrNull { container ->
            val box = container.visibleBounds
            msgBounds.centerX() in box.left..box.right && msgBounds.centerY() in box.top..box.bottom
        }
    dialogList?.let {
        it.scroll(Direction.UP, 0.8f)
        it.scroll(Direction.DOWN, 0.8f)
    }

    val back = device.wait(Until.findObject(dialogBack), 5_000L)
    if (back != null) {
        check(!back.waitForStable(requireStableScreenshot = false).isTimeout) {
            "Dialog Back button did not settle"
        }
        val center = checkNotNull(device.findObject(dialogBack)) { "Missing settled dialog Back" }.visibleCenter
        check(device.click(center.x, center.y)) { "Could not tap dialog Back" }
    } else {
        device.pressBack()
    }
    check(device.wait(Until.gone(seededMessage), LOGGED_IN_TIMEOUT_MS)) {
        "Dialog did not close after Back"
    }
    awaitChatsHome()
}
