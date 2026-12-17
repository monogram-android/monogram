package org.monogram.benchmark

import android.graphics.Rect
import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import androidx.test.uiautomator.waitForStable
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UiJourneyBenchmark {
    @get:Rule
    val benchmark = MacrobenchmarkRule()

    private val compilationMode =
        CompilationMode.Partial(baselineProfileMode = BaselineProfileMode.UseIfAvailable)

    @Test
    fun chatsScrollFoldersAndSearch() {
        clearTargetPackageData()
        benchmark.measureRepeated(
            packageName = TARGET_PACKAGE,
            metrics = listOf(FrameTimingMetric()),
            compilationMode = compilationMode,
            iterations = 3,
            setupBlock = {
                pressHome()
                startLoggedInAndWait()
            },
        ) {
            awaitChatsHome()
            check(device.wait(Until.hasObject(By.pkg(TARGET_PACKAGE).text("Work")), 10_000L)) {
                "Work folder chip not loaded on startup"
            }
            val primary = waitObject(By.pkg(TARGET_PACKAGE).text("Benchmark Team"), "Missing Benchmark Team row")
            findScrollableContaining(primary.visibleBounds)?.let { list ->
                list.scroll(Direction.DOWN, 0.6f)
                list.scroll(Direction.UP, 0.7f)
                list.scroll(Direction.UP, 0.7f)
            }

            tapSettled(waitObject(By.pkg(TARGET_PACKAGE).text("Work"), "Missing Work folder chip"))
            device.waitForIdle()
            scrollMain(Direction.DOWN, 0.5f)

            tapSettled(waitObject(By.pkg(TARGET_PACKAGE).text("News"), "Missing News folder chip"))
            device.waitForIdle()

            tapSettled(waitObject(By.pkg(TARGET_PACKAGE).text("All Chats"), "Missing All Chats folder chip"))
            device.waitForIdle()
            if (!device.wait(Until.hasObject(By.pkg(TARGET_PACKAGE).text("Benchmark Team")), 2_000L)) {
                scrollMain(Direction.UP, 0.7f)
                scrollMain(Direction.UP, 0.7f)
            }
            awaitChatsHome()

            waitObject(By.pkg(TARGET_PACKAGE).desc("Search chats"), "Missing Search chats button").click()
            val input = waitObject(By.pkg(TARGET_PACKAGE).clazz("android.widget.EditText"), "Missing search input")
            input.text = "Benchmark"
            device.wait(Until.hasObject(By.pkg(TARGET_PACKAGE).text("Messages")), 5_000L)
            val close = checkNotNull(
                device.findObjects(By.pkg(TARGET_PACKAGE).desc("Close search")).minByOrNull { it.visibleBounds.top },
            ) { "Missing Close search" }
            tapSettled(close)
            check(device.wait(Until.hasObject(By.pkg(TARGET_PACKAGE).text("Work")), 5_000L)) {
                "Folder chips did not return after closing search"
            }
            awaitChatsHome()
        }
    }

    @Test
    fun dialogScrollComposerAndPeerProfile() {
        clearTargetPackageData()
        benchmark.measureRepeated(
            packageName = TARGET_PACKAGE,
            metrics = listOf(FrameTimingMetric()),
            compilationMode = compilationMode,
            iterations = 3,
            setupBlock = {
                pressHome()
                startLoggedInAndWait()
            },
        ) {
            awaitChatsHome()
            waitObject(By.pkg(TARGET_PACKAGE).text("Benchmark Team"), "Missing Benchmark Team chat").click()
            val message = waitObject(
                By.pkg(TARGET_PACKAGE).text("Benchmark message #24 exercising dialog layout and text rendering."),
                "Dialog messages did not render",
            )
            findScrollableContaining(message.visibleBounds)?.let { list ->
                list.scroll(Direction.UP, 0.8f)
                list.scroll(Direction.UP, 0.8f)
                list.scroll(Direction.DOWN, 0.8f)
                list.scroll(Direction.DOWN, 0.8f)
            }

            (device.findObject(By.pkg(TARGET_PACKAGE).clazz("android.widget.EditText"))
                ?: device.findObject(By.pkg(TARGET_PACKAGE).text("Message")))?.let { field ->
                field.click()
                device.findObject(By.pkg(TARGET_PACKAGE).clazz("android.widget.EditText"))?.let { editor ->
                    editor.text = "Checking frame timings"
                    device.waitForIdle()
                    editor.text = ""
                    device.waitForIdle()
                }
            }

            val dialogHeader = checkNotNull(
                device.findObjects(By.pkg(TARGET_PACKAGE).text("Benchmark Team")).maxByOrNull { it.visibleBounds.left },
            ) { "Missing dialog header title" }
            dialogHeader.click()
            check(device.wait(Until.hasObject(By.pkg(TARGET_PACKAGE).text("Message")), 10_000L)) {
                "Peer profile did not open"
            }
            scrollDetail(Direction.DOWN, 0.6f)
            scrollDetail(Direction.UP, 0.6f)
            tapBack()
            check(
                device.wait(
                    Until.hasObject(By.pkg(TARGET_PACKAGE).text("Benchmark message #24 exercising dialog layout and text rendering.")),
                    10_000L,
                ),
            ) { "Did not return to dialog from profile" }
            tapBack()
            check(
                device.wait(
                    Until.gone(By.pkg(TARGET_PACKAGE).text("Benchmark message #24 exercising dialog layout and text rendering.")),
                    10_000L,
                ),
            ) { "Dialog did not close after Back" }
            awaitChatsHome()
        }
    }

    @Test
    fun settingsSelfProfileAndSubPages() {
        clearTargetPackageData()
        benchmark.measureRepeated(
            packageName = TARGET_PACKAGE,
            metrics = listOf(FrameTimingMetric()),
            compilationMode = compilationMode,
            iterations = 3,
            setupBlock = {
                pressHome()
                startLoggedInAndWait()
            },
        ) {
            awaitChatsHome()
            waitObject(By.pkg(TARGET_PACKAGE).desc("Settings"), "Missing Settings button").click()
            val selfHeader = waitObject(By.pkg(TARGET_PACKAGE).text("Benchmark User"), "Missing Settings self header")
            selfHeader.click()
            check(device.wait(Until.gone(By.pkg(TARGET_PACKAGE).text("Data and Storage")), 10_000L)) {
                "Self profile did not open from Settings"
            }
            check(device.wait(Until.hasObject(By.pkg(TARGET_PACKAGE).text("@benchuser")), 10_000L)) {
                "Self profile did not render cached handle @benchuser"
            }
            check(device.wait(Until.hasObject(By.pkg(TARGET_PACKAGE).desc("Back")), 10_000L)) {
                "Self profile Back missing"
            }
            tapBack()
            waitObject(By.pkg(TARGET_PACKAGE).text("Data and Storage"), "Did not return to Settings home")

            val pages = listOf(
                "Chats",
                "Folders",
                "Notifications and Sounds",
                "Proxy",
                "Devices",
                "Data and Storage",
            )
            for (title in pages) {
                waitObject(By.pkg(TARGET_PACKAGE).text(title), "Missing Settings tile: $title").click()
                check(device.wait(Until.gone(By.pkg(TARGET_PACKAGE).text("Theme, wallpapers, and chat list")), 5_000L)) {
                    "Did not leave Settings home for $title"
                }
                device.waitForIdle()
                scrollDetail(Direction.DOWN, 0.5f)
                scrollDetail(Direction.UP, 0.5f)
                tapBack()
                waitObject(By.pkg(TARGET_PACKAGE).text("Theme, wallpapers, and chat list"), "Did not return to Settings home from $title")
            }
            tapBack()
            check(device.wait(Until.gone(By.pkg(TARGET_PACKAGE).text("Data and Storage")), 10_000L)) {
                "Settings did not close after Back"
            }
            awaitChatsHome()
        }
    }

    private fun MacrobenchmarkScope.waitObject(selector: BySelector, message: String): UiObject2 =
        checkNotNull(device.wait(Until.findObject(selector), 10_000L)) { message }

    private fun MacrobenchmarkScope.findScrollableContaining(bounds: Rect): UiObject2? =
        device.findObjects(By.pkg(TARGET_PACKAGE).scrollable(true)).firstOrNull { container ->
            runCatching {
                val box = container.visibleBounds
                bounds.centerX() in box.left..box.right && bounds.centerY() in box.top..box.bottom
            }.getOrDefault(false)
        }

    private fun MacrobenchmarkScope.findMainScrollable(): UiObject2? =
        device.findObjects(By.pkg(TARGET_PACKAGE).scrollable(true))
            .mapNotNull { obj ->
                runCatching {
                    val b = obj.visibleBounds
                    obj to (b.width() * b.height())
                }.getOrNull()
            }
            .maxByOrNull { it.second }
            ?.first

    private fun MacrobenchmarkScope.findDetailScrollable(): UiObject2? {
        val listVisible = device.findObject(By.pkg(TARGET_PACKAGE).desc("Search chats")) != null
        val minLeft = if (listVisible) device.displayWidth / 3 else 0
        return device.findObjects(By.pkg(TARGET_PACKAGE).scrollable(true))
            .mapNotNull { obj ->
                runCatching {
                    val b = obj.visibleBounds
                    if (b.left >= minLeft) obj to (b.width() * b.height()) else null
                }.getOrNull()
            }
            .maxByOrNull { it.second }
            ?.first
    }

    private fun MacrobenchmarkScope.scrollMain(direction: Direction, percent: Float) {
        repeat(2) { attempt ->
            try {
                findMainScrollable()?.scroll(direction, percent)
                return
            } catch (_: StaleObjectException) {
                if (attempt == 1) return
                device.waitForIdle()
            }
        }
    }

    private fun MacrobenchmarkScope.scrollDetail(direction: Direction, percent: Float) {
        val target = findDetailScrollable() ?: return
        val box = runCatching { target.visibleBounds }.getOrNull() ?: return
        val safeTop = maxOf(box.top + (box.height() * 0.32f).toInt(), (device.displayHeight * 0.25f).toInt())
        val safeBottom = minOf(box.bottom - (box.height() * 0.15f).toInt(), (device.displayHeight * 0.85f).toInt())
        if (safeBottom <= safeTop + 100) return
        val startY: Int
        val endY: Int
        val span = ((safeBottom - safeTop) * percent.coerceIn(0.2f, 0.9f)).toInt().coerceAtLeast(150)
        if (direction == Direction.DOWN) {
            startY = safeBottom
            endY = (safeBottom - span).coerceAtLeast(safeTop)
        } else {
            startY = safeTop
            endY = (safeTop + span).coerceAtMost(safeBottom)
        }
        val x = box.centerX()
        device.swipe(x, startY, x, endY, 18)
        device.waitForIdle()
    }

    private fun MacrobenchmarkScope.tapSettled(obj: UiObject2) {
        obj.waitForStable(requireStableScreenshot = false)
        val center = obj.visibleCenter
        device.click(center.x, center.y)
    }

    private fun MacrobenchmarkScope.tapBack() {
        val back = device.wait(Until.findObject(By.pkg(TARGET_PACKAGE).desc("Back")), 5_000L)
        if (back != null) {
            tapSettled(back)
        } else {
            device.pressBack()
        }
    }
}
