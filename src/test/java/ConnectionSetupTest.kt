package tw.komugi.alphawifi

import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.Manifest.permission.BLUETOOTH_CONNECT
import android.Manifest.permission.BLUETOOTH_SCAN
import android.Manifest.permission.NEARBY_WIFI_DEVICES
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import tw.komugi.alphawifi.Requirement.*

class ConnectionSetupTest {
    @Test fun smartChecksWifiBeforeBleAndPermissionsBeforeAccess() = runBlocking {
        val prompts = mutableListOf<Requirement>()
        Pathway.SMART.prepare(35, { it in prompts }) { prompts.add(it) }
        assertEquals(listOf(WIFI, PERMISSION, BLUETOOTH), prompts)
        assertEquals(listOf(BLUETOOTH_SCAN, BLUETOOTH_CONNECT, NEARBY_WIFI_DEVICES),
            Pathway.SMART.permissions(35))
    }

    @Test fun cancelledWifiPanelStopsBeforeScanning() {
        val requests = mutableListOf<Requirement>()
        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking { Pathway.SMART.prepare(33, { false }) { requests.add(it) } }
        }
        assertEquals(WIFI.failure, failure.message)
        assertEquals(listOf(WIFI), requests)
    }

    @Test fun deniedPermissionsDoNotReadBluetoothState() {
        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                Pathway.SMART.prepare(32, {
                    check(it != BLUETOOTH)
                    it == WIFI
                }) {}
            }
        }
        assertEquals(PERMISSION.failure, failure.message)
    }

    @Test fun changedWifiWhileRequestingBluetoothIsRechecked() {
        var wifi = true
        var ble = false
        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                Pathway.SMART.prepare(35, {
                    when (it) {
                        WIFI -> wifi
                        BLUETOOTH -> ble
                        else -> true
                    }
                }) {
                    ble = true
                    wifi = false
                }
            }
        }
        assertEquals(WIFI.failure, failure.message)
    }

    @Test fun independentModesDoNotPromptForUnrelatedRadios() = runBlocking {
        for (api in 29..35) {
            Pathway.USB.prepare(api, { error("USB queried $it") }) { error("USB requested $it") }
            assertEquals(listOf(WIFI), Pathway.MANUAL.requirements(api))
            assertFalse(WIFI in Pathway.SHUTTER.requirements(api))
            assertFalse(NEARBY_WIFI_DEVICES in Pathway.SHUTTER.permissions(api))
            assertEquals(api <= 32, LOCATION in Pathway.SMART.requirements(api))
            assertEquals(api <= 30, ACCESS_FINE_LOCATION in Pathway.SHUTTER.permissions(api))
            Pathway.SMART.prepare(api, { true }) { error("unnecessary prompt") }
        }
    }

    @Test fun completedBatchReleasesNetworkBeforeStandbyAndReopensOnlyOnce() = runBlocking {
        val log = mutableListOf<String>()
        var active: GalleryCycle? = null
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            smartGallery(open = { cycle ->
                log.add("open")
                active = cycle
                try { cycle.awaitPublished() } finally { log.add("release") }
            }, standby = { cycle, count ->
                log.add("standby $count")
                cycle.awaitBrowse()
            })
        }
        val first = checkNotNull(active)
        assertEquals(listOf("open"), log)
        first.published(2)
        yield()
        assertEquals(listOf("open", "release", "standby 2"), log)
        assertTrue(first.browseAgain())
        assertFalse(first.browseAgain())
        yield()
        assertNotSame(first, active)
        job.cancelAndJoin()
        assertEquals(listOf("open", "release", "standby 2", "open", "release"), log)
    }

    @Test fun failureDoesNotEnterStandbyOrStartAnotherBatch() {
        var attempts = 0
        val failure = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                smartGallery(open = { attempts++; error("lost") }, standby = { _, _ -> error("unexpected standby") })
            }
        }
        assertEquals("lost", failure.message)
        assertEquals(1, attempts)
    }
}
