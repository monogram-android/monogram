package org.monogram.benchmark

import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StartupBenchmark {
    @get:Rule
    val benchmark = MacrobenchmarkRule()

    @Test
    fun coldStartupWithoutProfile() = coldStartup(CompilationMode.None())

    @Test
    fun coldStartupWithProfile() = coldStartup(
        CompilationMode.Partial(baselineProfileMode = BaselineProfileMode.Require),
    )

    @Test
    fun loggedInColdStartupWithoutProfile() = loggedInColdStartup(CompilationMode.None())

    @Test
    fun loggedInColdStartupWithProfile() = loggedInColdStartup(
        CompilationMode.Partial(baselineProfileMode = BaselineProfileMode.Require),
    )

    private fun coldStartup(compilationMode: CompilationMode) {
        clearTargetPackageData()
        benchmark.measureRepeated(
            packageName = TARGET_PACKAGE,
            metrics = listOf(StartupTimingMetric()),
            compilationMode = compilationMode,
            startupMode = StartupMode.COLD,
            iterations = 5,
            setupBlock = { pressHome() },
        ) {
            startActivityAndWait()
            awaitSignIn()
        }
    }

    private fun loggedInColdStartup(compilationMode: CompilationMode) {
        clearTargetPackageData()
        benchmark.measureRepeated(
            packageName = TARGET_PACKAGE,
            metrics = listOf(StartupTimingMetric()),
            compilationMode = compilationMode,
            startupMode = StartupMode.COLD,
            iterations = 5,
            setupBlock = { pressHome() },
        ) {
            startLoggedInAndWait()
        }
    }

    @Test
    fun connectionSettingsFrames() {
        clearTargetPackageData()
        benchmark.measureRepeated(
            packageName = TARGET_PACKAGE,
            metrics = listOf(FrameTimingMetric()),
            compilationMode = CompilationMode.Partial(baselineProfileMode = BaselineProfileMode.Require),
            iterations = 5,
            setupBlock = {
                pressHome()
                startActivityAndWait()
                awaitSignIn()
            },
        ) {
            openAndCloseConnectionSettings()
        }
    }
}
