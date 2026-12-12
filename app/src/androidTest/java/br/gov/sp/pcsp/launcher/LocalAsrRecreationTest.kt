package br.gov.sp.pcsp.launcher

import android.content.Intent
import android.content.res.Configuration
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Recria a Activity real com operações controladas, sem rede ou motor nativo. */
@RunWith(AndroidJUnit4::class)
class LocalAsrRecreationTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext
    private fun screen(): ActivityScenario<LocalAsrModelsActivity> {
        check(app.packageName.endsWith(".asracceptance"))
        return ActivityScenario.launch(Intent(app, LocalAsrModelsActivity::class.java)
            .putExtra(LocalAsrModelsActivity.EXTRA_CATEGORY, LocalAsrModelsActivity.CATEGORY_OFFLINE))
    }

    @Test fun downloadProgressSurvivesRecreationWithoutNewEvents() {
        val ops = LocalAsrHost.operations()
        val label = "fixture · 17/100 B · 17/100 B"
        val previous = ops.stateOf("tagarela") ?: "ABSENT"
        check(previous != "DOWNLOADING")
        try {
            ops.setState("tagarela", "DOWNLOADING")
            ops.setState("progress:tagarela", label)
            screen().use { scenario ->
                val device = UiDevice.getInstance(inst)
                repeat(2) { pass ->
                    if (pass == 1) scenario.recreate()
                    assertTrue(device.wait(Until.hasObject(By.textStartsWith("Toque em Baixar")), 30000))
                    scenario.onActivity { activity ->
                        val card = activity.findViewById<View>(R.id.models_cards).findViewWithTag<View>("tagarela")
                        assertEquals(label, card.findViewById<TextView>(R.id.item_status).text.toString())
                        assertEquals(View.VISIBLE, card.findViewById<View>(R.id.item_cancel_download).visibility)
                    }
                }
            }
        } finally { ops.setState("tagarela", previous) }
    }

    @Test fun recreatedDialogCancelsOriginalBenchmark() {
        val ops = LocalAsrHost.operations()
        val key = "benchmark:OFFLINE"
        val release = CountDownLatch(1)
        val runs = AtomicInteger()
        val worker = ops.submitOnce(key) {
            runs.incrementAndGet()
            ops.setState(key, "RUNNING")
            check(release.await(90, TimeUnit.SECONDS))
            ops.cancelled(key)
        }
        try {
            screen().use { scenario ->
                val device = UiDevice.getInstance(inst)
                assertTrue(device.wait(Until.hasObject(By.textStartsWith("Testando neste aparelho")), 15000))
                scenario.recreate()
                assertTrue(device.wait(Until.hasObject(By.textStartsWith("Testando neste aparelho")), 15000))
                device.wait(Until.findObject(By.res("android", "button2")), 10000).click()
                inst.waitForIdleSync()
                release.countDown()
                assertTrue(worker.awaitResult(10, TimeUnit.SECONDS))
                assertEquals(1, runs.get())
            }
        } finally { release.countDown(); ops.setState(key, "IDLE") }
    }

    @Test fun largeFontHeaderFitsLightAndDarkWithoutOverlappingNavigation() {
        screen().use { scenario -> scenario.onActivity { activity ->
            for (night in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
                val config = Configuration(activity.resources.configuration).apply {
                    fontScale = 1.8f
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
                }
                val themed = android.view.ContextThemeWrapper(activity.createConfigurationContext(config), androidx.appcompat.R.style.Theme_AppCompat_DayNight)
                val root = LayoutInflater.from(themed).inflate(R.layout.activity_local_asr_models, null)
                val title = root.findViewById<TextView>(R.id.models_title)
                title.text = "Modelos locais — streaming"
                val width = (320 * themed.resources.displayMetrics.density).toInt()
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(width * 2, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, width, width * 2)
                assertTrue(title.left >= root.findViewById<View>(R.id.btnBack).right)
                assertTrue(title.height >= title.layout.height)
                assertTrue(title.bottom <= (title.parent as View).height)
            }
        } }
    }
}
