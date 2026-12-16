package io.github.jqssun.airplay.discovery

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import io.github.jqssun.airplay.Prefs
import io.github.jqssun.airplay.service.AirPlayService
import io.github.litecast.dlna.DlnaRenderer
import io.github.litecast.tv.HomeContent
import io.github.litecast.tv.HomeUi
import io.github.litecast.tv.LiteCastTheme
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "zh-rCN-w960dp-h540dp-land-television-xhdpi")
class AirPlayDiscoveryTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun identityGeneratesPersistedLaaMacIsolatedFromHardwareMac() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("test_identity_1", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        val first = AirPlayIdentity.loadOrCreateMac(prefs)
        assertEquals(6, first.size)
        assertTrue("Must be locally administered unicast (bit1=1, bit0=0)", AirPlayIdentity.isLocallyAdministeredUnicast(first))
        assertEquals(0x02, first[0].toInt() and 0x03)
        assertTrue(AirPlayIdentity.isUsableIdentityMac(first))

        val second = AirPlayIdentity.loadOrCreateMac(prefs)
        assertArrayEquals("Persisted LAA MAC must remain stable across restarts", first, second)

        val formatted = AirPlayIdentity.formatDeviceId(first)
        assertTrue(Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$").matches(formatted))
    }

    @Test
    fun identityRejectsHardwareOuiAndPlaceholderMacsInPrefs() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("test_identity_2", Context.MODE_PRIVATE)

        // Real hardware MAC (e.g. Xiaomi OUI 28:6c:07:... has bit1=0 globally administered)
        prefs.edit().putString(Prefs.FALLBACK_MAC_ADDRESS, "28:6c:07:11:22:33").commit()
        val replacedHardware = AirPlayIdentity.loadOrCreateMac(prefs)
        assertTrue(AirPlayIdentity.isLocallyAdministeredUnicast(replacedHardware))
        assertFalse(AirPlayIdentity.macToString(replacedHardware).equals("28:6c:07:11:22:33", ignoreCase = true))

        // Android 6+ placeholder MAC 02:00:00:00:00:00
        prefs.edit().putString(Prefs.FALLBACK_MAC_ADDRESS, "02:00:00:00:00:00").commit()
        val replacedPlaceholder = AirPlayIdentity.loadOrCreateMac(prefs)
        assertTrue(AirPlayIdentity.isUsableIdentityMac(replacedPlaceholder))
        assertFalse(AirPlayIdentity.macToString(replacedPlaceholder) == "02:00:00:00:00:00")

        // Existing valid LAA MAC (e.g. Android 12 upgrade) must be preserved untouched
        prefs.edit().putString(Prefs.FALLBACK_MAC_ADDRESS, "3a:4b:5c:6d:7e:8f").commit()
        val preserved = AirPlayIdentity.loadOrCreateMac(prefs)
        assertEquals("3a:4b:5c:6d:7e:8f", AirPlayIdentity.macToString(preserved))
    }

    @Test
    fun missingSystemNsdReportsRegistrationFailureInsteadOfCrashing() {
        val context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
            override fun getSystemService(name: String): Any? =
                if (name == Context.NSD_SERVICE) null else super.getSystemService(name)
        }
        val manager = NsdServiceManager(context)
        val services = listOf("_raop._tcp", "_airplay._tcp").map {
            MdnsService("LiteCast", it, 7000, emptyMap())
        }
        val failed = mutableListOf<MdnsService>()
        manager.register(services, object : NsdServiceManager.Listener {
            override fun onRegisterFailed(service: MdnsService, errorCode: Int, error: Throwable?) {
                assertEquals(-1, errorCode)
                assertTrue(error is IllegalStateException)
                failed.add(service)
            }
        })
        manager.release()
        assertEquals(services, failed)
    }

    @Test
    fun mdnsTrackerNeverReportsReadyWithoutValidIpAndAllRegistrations() {
        val tracker = AirPlayMdnsTracker()
        assertEquals(AirPlayDiscoveryState.STOPPED, tracker.state)

        // Boot before Wi-Fi is connected
        assertEquals(AirPlayDiscoveryState.NO_NETWORK, tracker.onNoNetwork())
        assertEquals(AirPlayDiscoveryState.NO_NETWORK, tracker.state)

        // Wi-Fi connects -> registration starts for both _raop._tcp and _airplay._tcp
        val gen1 = tracker.beginRegistration(setOf("_raop._tcp", "_airplay._tcp"))
        assertEquals(AirPlayDiscoveryState.REGISTERING, tracker.state)

        // Only _raop._tcp registered so far -> still REGISTERING, NOT READY
        assertEquals(AirPlayDiscoveryState.REGISTERING, tracker.onRegistered(gen1, "_raop._tcp"))

        // _airplay._tcp fails -> FAILED (must not report READY)
        assertEquals(AirPlayDiscoveryState.FAILED, tracker.onFailed(gen1, "_airplay._tcp"))

        // Retry starts a new generation; stale callbacks from gen1 must be ignored
        val gen2 = tracker.beginRegistration(setOf("_raop._tcp", "_airplay._tcp"))
        assertEquals(AirPlayDiscoveryState.REGISTERING, tracker.state)
        assertNull(tracker.onFailed(gen1, "_raop._tcp"))
        assertEquals(AirPlayDiscoveryState.REGISTERING, tracker.state)

        // Both services register in gen2 -> READY
        assertEquals(AirPlayDiscoveryState.REGISTERING, tracker.onRegistered(gen2, "_raop._tcp"))
        assertEquals(AirPlayDiscoveryState.READY, tracker.onRegistered(gen2, "_airplay._tcp"))

        // Network drops -> NO_NETWORK, stale gen2 callback ignored
        assertEquals(AirPlayDiscoveryState.NO_NETWORK, tracker.onNoNetwork())
        assertNull(tracker.onRegistered(gen2, "_airplay._tcp"))
    }

    @Test
    fun homeStatusChipDoesNotFalsePositiveReadyWhenMdnsFailedOrNoNetwork() {
        val base = HomeUi(
            name = "轻投",
            airplay = AirPlayService.ServerState.RUNNING,
            airplayDiscovery = AirPlayDiscoveryState.FAILED,
            dlna = DlnaRenderer.Status.READY,
            dlnaEnabled = true,
            ip = "192.168.1.50",
            canPopUp = true,
            sessionActive = false,
            receiverPaused = false,
            packageName = "io.github.litecast",
        )

        compose.setContent {
            LiteCastTheme {
                HomeContent(base, {}, {}, {}, {}, {})
            }
        }
        compose.onNodeWithText("AirPlay 广播失败").assertIsDisplayed()
        compose.onNodeWithText("AirPlay 已就绪").assertDoesNotExist()
    }

    @Test
    fun homeStatusChipShowsNoNetworkAndStartingAccurately() {
        val noNet = HomeUi(
            name = "轻投",
            airplay = AirPlayService.ServerState.RUNNING,
            airplayDiscovery = AirPlayDiscoveryState.NO_NETWORK,
            dlna = DlnaRenderer.Status.ERROR,
            dlnaEnabled = true,
            ip = "",
            canPopUp = true,
            sessionActive = false,
            receiverPaused = false,
            packageName = "io.github.litecast",
        )
        compose.setContent {
            LiteCastTheme {
                HomeContent(noNet, {}, {}, {}, {}, {})
            }
        }
        compose.onNodeWithText("AirPlay 没有网络").assertIsDisplayed()
        compose.onNodeWithText("AirPlay 已就绪").assertDoesNotExist()
    }
}
