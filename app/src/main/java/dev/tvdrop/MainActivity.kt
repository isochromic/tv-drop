package dev.tvdrop

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.FileProvider
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.io.File

class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 500)
        }
    }

    private lateinit var store: FileStore
    private val rows = Rows()
    private var files = emptyList<File>()
    private var filesVersion = -1
    private var qrText: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        store = ReceiverService.store(this)
        findViewById<TextView>(R.id.device).text = ReceiverService.deviceName(this)
        findViewById<Button>(R.id.toggle).apply {
            setOnClickListener { if (ReceiverService.server == null) start() else stop() }
            requestFocus()
        }
        findViewById<ListView>(R.id.files).apply {
            adapter = rows
            emptyView = this@MainActivity.findViewById(R.id.empty)
            itemsCanFocus = false
            setOnFocusChangeListener { _, hasFocus ->
                // Rows keep their selected colors after focus leaves the list unless they're laid out again.
                invalidateViews()
                // Android would pick the row nearest the button. Posted, because it does so after this call.
                if (hasFocus) post { setSelection(rows.firstFile()) }
            }
            setOnItemClickListener { _, _, position, _ -> (rows.getItem(position) as? File)?.let(::showActions) }
        }
    }

    override fun onResume() {
        super.onResume()
        filesVersion = -1
        refresh.run()
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    private fun start() {
        val permission = Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (Build.VERSION.SDK_INT <= 29 && checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(permission), 1)
            return
        }
        val intent = Intent(this, ReceiverService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) start()
        else tell(getString(R.string.need_storage))
    }

    private fun stop() {
        val stopNow = { stopService(Intent(this, ReceiverService::class.java)) }
        if (store.transfers.isEmpty()) {
            stopNow()
            return
        }
        AlertDialog.Builder(this)
            .setMessage(R.string.stop_during_upload)
            .setPositiveButton(R.string.stop) { _, _ -> stopNow() }
            .setNegativeButton(R.string.keep_receiving, null)
            .show()
    }

    private fun render() {
        val server = ReceiverService.server
        val address = ReceiverService.localAddress()
        val ready = server != null && address != null

        findViewById<Button>(R.id.toggle).setText(if (server == null) R.string.start else R.string.stop)
        findViewById<View>(R.id.connect).visibility = if (ready) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.message).apply {
            visibility = if (ready) View.GONE else View.VISIBLE
            setText(
                when {
                    server != null -> R.string.no_network
                    ReceiverService.error -> R.string.start_failed
                    else -> R.string.intro
                },
            )
        }
        if (server != null && address != null) {
            val pin = ReceiverService.pin(this)
            findViewById<TextView>(R.id.address).text = getString(R.string.address, address, server.port)
            findViewById<TextView>(R.id.pin).text = getString(R.string.pin, pin)
            showQr("http://$address:${server.port}/#$pin")
        }

        if (store.version != filesVersion) {
            filesVersion = store.version
            files = store.list()
        }
        rows.show(store.transfers.toList() + files)
        findViewById<TextView>(R.id.free).text =
            getString(R.string.free, Formatter.formatShortFileSize(this, store.freeBytes))

        val keepOn = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (store.transfers.isEmpty()) window.clearFlags(keepOn) else window.addFlags(keepOn)
    }

    private fun showQr(text: String) {
        if (text == qrText) return
        qrText = text
        val modules = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0, mapOf(EncodeHintType.MARGIN to 0))
        val ink = getColor(R.color.background)
        val paper = getColor(R.color.text)
        val pixels = IntArray(modules.width * modules.height) {
            if (modules[it % modules.width, it / modules.width]) ink else paper
        }
        // One pixel per module, scaled up without smoothing by the ImageView.
        val bitmap = Bitmap.createBitmap(pixels, modules.width, modules.height, Bitmap.Config.ARGB_8888)
        findViewById<ImageView>(R.id.qr).setImageDrawable(
            BitmapDrawable(resources, bitmap).apply { isFilterBitmap = false },
        )
    }

    private fun showActions(file: File) {
        AlertDialog.Builder(this)
            .setTitle(file.name)
            .setItems(arrayOf(getString(if (isApk(file)) R.string.install else R.string.open), getString(R.string.delete))) { _, which ->
                if (which == 0) open(file) else confirmDelete(file)
            }
            .show()
    }

    private fun confirmDelete(file: File) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.confirm_delete, file.name))
            .setPositiveButton(R.string.delete) { _, _ ->
                if (!store.delete(file.name)) tell(getString(R.string.delete_failed))
                render()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun open(file: File) {
        val type = if (isApk(file)) {
            "application/vnd.android.package-archive"
        } else {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: "*/*"
        }
        try {
            val uri = FileProvider.getUriForFile(this, "dev.tvdrop.files", file)
            startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, type)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            )
        } catch (e: ActivityNotFoundException) {
            tell(getString(R.string.no_app, file.name))
        }
    }

    private fun isApk(file: File) = file.extension.equals("apk", ignoreCase = true)

    /** A dialog rather than a toast, which is easy to miss on a TV. */
    private fun tell(text: String) {
        AlertDialog.Builder(this).setMessage(text).setPositiveButton(R.string.ok, null).show()
    }

    /** Uploads in progress first, then received files. */
    private inner class Rows : BaseAdapter() {
        private var items = emptyList<Any>()

        fun show(new: List<Any>) {
            // Transfers change while they stay in the list; files don't.
            if (new == items && new.none { it is Transfer }) return
            items = new
            notifyDataSetChanged()
        }

        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = when (val item = items[position]) {
            is File -> item.name.hashCode().toLong()
            else -> System.identityHashCode(item).toLong() or (1L shl 32)
        }

        /** Keeps the same file selected when a new one arrives above it. */
        override fun hasStableIds() = true

        fun firstFile() = items.indexOfFirst { it is File }.coerceAtLeast(0)

        override fun getView(position: Int, old: View?, parent: ViewGroup): View {
            val view = old ?: layoutInflater.inflate(R.layout.row_file, parent, false)
            val name = view.findViewById<TextView>(R.id.name)
            val detail = view.findViewById<TextView>(R.id.detail)
            val progress = view.findViewById<ProgressBar>(R.id.progress)
            when (val item = items[position]) {
                is Transfer -> {
                    name.text = item.name
                    detail.text = getString(R.string.percent, item.percent)
                    progress.visibility = View.VISIBLE
                    progress.progress = item.percent
                }
                is File -> {
                    name.text = item.name
                    detail.text = Formatter.formatShortFileSize(this@MainActivity, item.length())
                    progress.visibility = View.GONE
                }
            }
            return view
        }
    }
}
