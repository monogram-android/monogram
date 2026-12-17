package org.monogram.benchmark

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
    @get:Rule
    val baselineProfile = BaselineProfileRule()

    @Test
    fun signedOutStartup() {
        clearTargetPackageData()
        baselineProfile.collect(
            packageName = TARGET_PACKAGE,
            includeInStartupProfile = true,
        ) {
            pressHome()
            startActivityAndWait()
            awaitSignIn()
        }
    }

    @Test
    fun connectionSettings() {
        clearTargetPackageData()
        baselineProfile.collect(packageName = TARGET_PACKAGE) {
            pressHome()
            startActivityAndWait()
            awaitSignIn()
            openAndCloseConnectionSettings()
        }
    }

    @Test
    fun loggedInChatsAndDialog() {
        clearTargetPackageData()
        baselineProfile.collect(
            packageName = TARGET_PACKAGE,
            includeInStartupProfile = true,
        ) {
            pressHome()
            startLoggedInAndWait()
            browseChatsAndDialog()
        }
    }
}
