package com.example.meowmba

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.example.meowmba.core.agent.ModelDownloader
import com.example.meowmba.core.security.SecureStorageManager
import com.example.meowmba.ui.companion.SettingsScreen
import com.example.meowmba.ui.theme.MeowmbaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ImageDownloadCancelUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun deniedCancelRetainsProgressAndAWorkingCancelAction() {
        val warning = "Could not cancel. The download may still be running; try Cancel again."
        var attempts = 0
        compose.setContent {
            MeowmbaTheme {
                SettingsScreen(
                    secureStorage = mock(SecureStorageManager::class.java),
                    initialPage = "Images",
                    imageModelDownload = ModelDownloader.DownloadProgress(received = 1234, total = 4321),
                    onCancelImageModelDownload = { attempts++; warning },
                    onClose = {},
                )
            }
        }
        compose.onNodeWithText("Cancel download").performScrollTo().performClick()
        compose.onNodeWithText(warning).assertExists()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.onNodeWithText("Cancel download").performScrollTo().performClick()
        assertEquals(2, attempts)
    }
}
