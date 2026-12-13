package com.samaliyan.portwatch

import android.content.res.Configuration
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Renders the main screens for a visual check. Images: app/src/test/snapshots (recordPaparazziDebug). */
class ScreenshotTest {
    @get:Rule
    val paparazzi = Paparazzi(deviceConfig = DeviceConfig.PIXEL_5, theme = "android:Theme.Material.Light.NoActionBar")

    private val now = System.currentTimeMillis()

    @Before
    fun data() {
        val web = Server("w", "Web server", "example.com", listOf(22, 443), true, listOf(Probe(Proto.HTTPS, 443, "/health")), group = "Work")
        val mail = Server("m", "Mail", "mail.example.com", emptyList(), true, listOf(Probe(Proto.SMTP, 25), Probe(Proto.IMAP, 993)), group = "Work")
        val router = Server("r", "Home router", "192.168.1.1", emptyList(), true, listOf(Probe(Proto.HTTPS, 443, insecure = true)))
        val nas = Server("n", "Backup NAS", "nas.lan", listOf(5000), false, group = "Home", mutedUntil = Server.MUTED_FOREVER)
        fun r(s: Server, p: Probe, ok: Boolean, ms: Long?, d: String, warn: Boolean = false, ago: Long = 42_000) =
            CheckResult(s.id, s.name, p, ok, ms, d, now - ago, warn = warn)
        Live.servers.value = listOf(web, mail, router, nas)
        Live.results.value = listOf(
            CheckResult(web.id, web.name, Probe(Proto.PING), true, 23, "Reply · 25% loss", now - 42_000, loss = 25, jitter = 4),
            r(web, Probe(Proto.TCP, 22), true, 31, "Open"),
            r(web, Probe(Proto.TCP, 443), true, 30, "Open"),
            r(web, Probe(Proto.HTTPS, 443, "/health"), true, 120, "200 OK"),
            r(mail, Probe(Proto.PING), true, 48, "Reply"),
            r(mail, Probe(Proto.SMTP, 25), false, null, "No greeting"),
            r(mail, Probe(Proto.IMAP, 993), true, 95, "Ready"),
            r(router, Probe(Proto.PING), true, 2, "Reply"),
            r(router, Probe(Proto.HTTPS, 443, insecure = true), true, 15, "Cert expires in 5 days", warn = true),
        ).associateBy { it.key }
        Live.lastRun.value = now - 42_000
        Live.monitoring.value = true
        Live.settings.value = Settings(60, 3000, true)
        Live.net.value = NetState.Normal
        Live.checking.value = emptySet()
        Live.update.value = null
        Lang.setting = Language.English
    }

    @After
    fun reset() {
        Lang.setting = Language.System
    }

    @Composable
    private fun Host(dark: Boolean = false, fontScale: Float = 1f, content: @Composable () -> Unit) {
        val cfg = Configuration(LocalConfiguration.current).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                (if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO)
        }
        val density = LocalDensity.current
        CompositionLocalProvider(
            LocalConfiguration provides cfg,
            LocalDensity provides Density(density.density, fontScale),
            LocalActivityResultRegistryOwner provides FakeRegistryOwner,
            LocalOnBackPressedDispatcherOwner provides FakeBackOwner,
        ) { AppTheme(content) }
    }

    @Test fun servers_light() = paparazzi.snapshot { Host { App() } }
    @Test fun servers_dark() = paparazzi.snapshot { Host(dark = true) { App() } }
    @Test fun servers_large_font() = paparazzi.snapshot { Host(fontScale = 1.3f) { App() } }

    @Test fun servers_empty() {
        Live.servers.value = emptyList()
        Live.monitoring.value = false
        paparazzi.snapshot { Host { App() } }
    }

    @Test fun servers_vpn_blocked() {
        Live.net.value = NetState.Blocked
        paparazzi.snapshot { Host { ServersScreen(SnackbarHostState(), {}, {}, {}) } }
    }

    @Test fun detail() = paparazzi.snapshot { Host { DetailScreen("m", {}, {}, {}) } }
    @Test fun editor_new() = paparazzi.snapshot { Host { EditorScreen(null, {}, {}) } }
    @Test fun editor_existing() = paparazzi.snapshot { Host(dark = true) { EditorScreen("w", {}, {}) } }
    @Test fun settings() = paparazzi.snapshot { Host { SettingsScreen {} } }
    @Test fun history_empty() = paparazzi.snapshot { Host { HistoryScreen() } }

    /** Made-up day of response times: a slow hour, a gap with no checks, and an outage. */
    private fun chartData(): List<Bucket> {
        val step = StatRange.Day.bucket
        val first = (now - StatRange.Day.ms) / step * step
        return (0 until 96).mapNotNull { i ->
            val t = first + i * step
            when (i) {
                in 30..33 -> null // phone was off
                in 60..62 -> Bucket(t, 15, 2, 900)
                else -> Bucket(t, 15, 15, 40L + (i % 7) * 6 + if (i in 45..50) 300 else 0)
            }
        }
    }

    @Test fun chart() = paparazzi.snapshot { Host { ResponseChart(chartData(), StatRange.Day, now) } }

    @Test fun fa_chart() {
        Lang.setting = Language.Persian
        paparazzi.snapshot { Host(dark = true) { ResponseChart(chartData(), StatRange.Day, now) } }
    }

    @Test fun servers_no_internet() {
        Live.net.value = NetState.NoInternet
        paparazzi.snapshot { Host { ServersScreen(SnackbarHostState(), {}, {}, {}) } }
    }

    @Test fun fa_servers() {
        Lang.setting = Language.Persian
        paparazzi.snapshot { Host { App() } }
    }

    @Test fun fa_detail() {
        Lang.setting = Language.Persian
        paparazzi.snapshot { Host(dark = true) { DetailScreen("w", {}, {}, {}) } }
    }

    @Test fun fa_settings() {
        Lang.setting = Language.Persian
        paparazzi.snapshot { Host { SettingsScreen {} } }
    }

    @Test fun fa_editor() {
        Lang.setting = Language.Persian
        paparazzi.snapshot { Host { EditorScreen("w", {}, {}) } }
    }
}

private object FakeRegistryOwner : ActivityResultRegistryOwner {
    override val activityResultRegistry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(
            requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?,
        ) {}
    }
}

private object FakeBackOwner : OnBackPressedDispatcherOwner {
    private val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
    override val lifecycle: Lifecycle get() = registry
    override val onBackPressedDispatcher = OnBackPressedDispatcher()
}
