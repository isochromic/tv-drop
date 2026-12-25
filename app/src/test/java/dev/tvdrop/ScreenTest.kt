package dev.tvdrop

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Environment
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowEnvironment
import java.io.File
import java.io.InputStream
import java.time.Duration
import kotlin.concurrent.thread

/** Drives the TV screen and saves pictures of it to build/screens. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-television-xhdpi")
class ScreenTest {
    // A TV has no touchscreen, so focus works as it does with a remote.
    init {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        Settings.Global.putString(RuntimeEnvironment.getApplication().contentResolver, "device_name", "Living Room TV")
        // Robolectric keeps these two apart; on a device one contains the other.
        @Suppress("DEPRECATION")
        ShadowEnvironment.setExternalStorageDirectory(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).parentFile!!.toPath(),
        )
    }

    private val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
    private val toggle = activity.findViewById<Button>(R.id.toggle)

    private fun tick() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))

    private fun shoot(name: String, view: View = activity.window.decorView) {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File("build/screens").apply { mkdirs() }.resolve("$name.png").outputStream()
            .use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun `start, receive, delete, stop`() {
        tick()
        assertTrue("remote starts on the button", toggle.isFocused)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.empty).visibility)
        shoot("1-stopped")

        toggle.performClick()
        val started = shadowOf(activity.application).nextStartedService
        assertEquals(ReceiverService::class.java.name, started.component!!.className)
        val service = Robolectric.buildService(ReceiverService::class.java, started).create().startCommand(0, 1)
        assertNotNull(ReceiverService.server)
        tick()
        assertEquals("Stop receiving", toggle.text)
        ReceiverService.addressForTest = "192.168.1.23"
        tick()
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.connect).visibility)

        val store = ReceiverService.store(RuntimeEnvironment.getApplication())
        shoot("2-running-empty")
        listOf("Beach day.mov" to 48_200_000, "IMG_2041.HEIC" to 2_310_000, "Recipe scans for the holidays, final version (corrected).pdf" to 845_000)
            .forEach { (name, size) -> store.receive(name, size.toLong(), ByteArray(size).inputStream()) }
        val halfway = object : InputStream() {
            var sent = 0
            @Volatile var end = false
            override fun read() = 0
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (sent < 620_000) return minOf(len, 620_000 - sent).also { sent += it }
                while (!end) Thread.sleep(10)
                return -1
            }
        }
        val upload = thread { runCatching { store.receive("Birthday video.mp4", 1_000_000, halfway) } }
        while (store.transfers.firstOrNull()?.received != 620_000L) Thread.sleep(10)
        tick()
        val list = activity.findViewById<ListView>(R.id.files)
        assertEquals(4, list.count)
        list.requestFocus()
        tick()
        assertEquals("newest file, below the upload", 1, list.selectedItemPosition)
        shoot("3-receiving")
        val selected = list.selectedItem
        store.receive("Newer.txt", 0, ByteArray(0).inputStream())
        tick()
        assertEquals("still on the same file", selected, list.selectedItem)
        store.delete("Newer.txt")
        tick()
        assertEquals(selected, list.selectedItem)
        fun nameColor(row: Int) = list.getChildAt(row).findViewById<TextView>(R.id.name).currentTextColor
        assertEquals("selected row", activity.getColor(R.color.background), nameColor(1))
        assertEquals("other rows", activity.getColor(R.color.text), nameColor(2))

        list.performItemClick(list.getChildAt(1), 1, 1)
        tick()
        shoot("4-actions", ShadowDialog.getLatestDialog().window!!.decorView)
        // Nothing here can open a PDF, and the screen has to say so.
        shadowOf(activity.application).checkActivities(true)
        shadowOf((ShadowDialog.getLatestDialog() as AlertDialog).listView).performItemClick(0)
        tick()
        val message = ShadowDialog.getLatestDialog()
        assertTrue(message.findViewById<TextView>(android.R.id.message).text.startsWith("No app on this TV can open Recipe"))
        shoot("5-no-app", message.window!!.decorView)
        message.dismiss()

        toggle.requestFocus()
        tick()
        assertEquals("list lost focus", activity.getColor(R.color.text), nameColor(1))
        shoot("6-button-focused")
        assertFalse("no highlight without focus", android.R.attr.state_focused in list.selector.state)

        // Stopping now would lose the upload, so it asks first.
        toggle.performClick()
        assertNotNull(ShadowDialog.getLatestDialog())
        ShadowDialog.getLatestDialog().dismiss()
        halfway.end = true
        upload.join()

        store.delete("Beach day.mov")
        tick()
        assertEquals(2, list.count)

        toggle.performClick()
        assertNotNull(shadowOf(activity.application).nextStoppedService)
        service.destroy()
        assertNull(ReceiverService.server)
        tick()
        assertEquals("Start receiving", toggle.text)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.connect).visibility)
    }
}
