/* SPDX-License-Identifier: GPL-3.0-only */
package io.github.litecast.tv

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.text.Layout
import android.text.StaticLayout
import android.view.Gravity
import android.view.Window
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import io.github.jqssun.airplay.R
import io.github.litecast.DeviceInfo
import io.github.litecast.diagnostics.Diagnostics
import io.github.litecast.diagnostics.LanIpSelector
import io.github.litecast.diagnostics.LogShareServer
import io.github.litecast.diagnostics.QrCode
import java.util.concurrent.atomic.AtomicInteger

/** Platform widgets only: this page never binds the receiver or loads its native libraries. */
class DiagnosticActivity : Activity() {
    private lateinit var body: TextView
    private lateinit var counter: TextView
    private lateinit var previous: Button
    private lateinit var next: Button
    private var pages = listOf("")
    private var page = 0
    private val qrShareGen = AtomicInteger(0)
    private var qrServer: LogShareServer? = null
    private var qrDialog: Dialog? = null
    private var qrBitmap: Bitmap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        page = savedInstanceState?.getInt("page") ?: 0
        val report = Diagnostics.reports.value
        report?.let(Diagnostics::acknowledge)
        val recovery = Diagnostics.needsRecovery()
        val summary = getString(when (report?.code) {
            "LC-AIRPLAY-LAST-RUN" -> R.string.lc_diag_stages
            "LC-NATIVE-LOAD" -> R.string.lc_diag_native
            "LC-START-INTERRUPTED" -> R.string.lc_diag_interrupted
            "LC-JAVA-CRASH" -> R.string.lc_diag_crash
            null -> R.string.lc_diag_empty
            else -> R.string.lc_diag_start
        })
        val stages = Diagnostics.feedbackStages(
            Diagnostics.nativeTraceText(),
            Diagnostics.dlnaEvents.value,
            Diagnostics.airPlayEvents.value,
        )
        val liveStages = if (stages.isEmpty()) "" else "\n\n$stages"
        val fullText = (report?.text() ?: Diagnostics.device(this)) + liveStages
        val deviceInfo = DeviceInfo.current(this)
        val deviceSummary = "${deviceInfo.brand} / ${deviceInfo.model} · ${deviceInfo.android} · LiteCast ${deviceInfo.app}"
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(36), dp(24), dp(36), dp(24))
            setBackgroundColor(Color.rgb(10, 12, 15))
        }
        counter = label(getString(R.string.lc_diag_title), 24f)
        root.addView(counter)
        root.addView(label(getString(R.string.lc_diag_photo), 16f).apply { setPadding(0, dp(8), 0, dp(12)) })
        body = label("", 18f).apply {
            typeface = Typeface.MONOSPACE
            setLineSpacing(dp(3).toFloat(), 1f)
            setBackgroundColor(Color.rgb(26, 32, 38))
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        root.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        val actions = LinearLayout(this).apply { setPadding(0, dp(12), 0, 0) }
        previous = button(R.string.lc_diag_previous) { page--; render() }
        next = button(R.string.lc_diag_next) { page++; render() }
        val qrShare = button(R.string.lc_diag_qr) { openQrShare(deviceSummary, fullText) }
        val back = button(R.string.lc_feedback_back) { finish() }
        val buttons = mutableListOf(previous, next, qrShare, back)
        if (recovery) buttons.add(button(R.string.lc_diag_retry) {
            Diagnostics.allowRetry()
            startActivity(Intent(this, HomeActivity::class.java))
            finish()
        })
        buttons.forEach { actions.addView(it, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(8) }) }
        root.addView(actions)
        setContentView(root)
        back.requestFocus()
        // First pages contain all device details and the error itself; full stack follows.
        val overview = if (report == null) "$summary\n\n$fullText" else
            "$summary\n\n${report.copy(detail = report.detail.lineSequence().take(2).joinToString("\n").take(400)).text()}"
        body.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                pages = paginate(overview) + if (report != null) paginate(report.detail + liveStages) else emptyList()
                render()
            }
        }
    }

    private fun openQrShare(deviceSummary: String, fullText: String) {
        stopQrShare()
        val gen = qrShareGen.incrementAndGet()
        val appContext = applicationContext ?: this
        val targetPx = dp(240)
        Thread({
            val lanIp = LanIpSelector.findLanIpv4(appContext)
            if (lanIp.isNullOrBlank()) {
                runOnUiThread {
                    if (gen != qrShareGen.get() || isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(this, R.string.lc_diag_qr_no_network, Toast.LENGTH_SHORT).show()
                }
                return@Thread
            }
            val server = runCatching { LogShareServer.start(lanIp, deviceSummary, fullText) }.getOrNull()
            if (server == null) {
                runOnUiThread {
                    if (gen != qrShareGen.get() || isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(this, R.string.lc_diag_qr_start_failed, Toast.LENGTH_SHORT).show()
                }
                return@Thread
            }
            val bmp = runCatching { QrCode.toBitmap(QrCode.encode(server.url), targetPx, quietZoneModules = 4) }.getOrNull()
            if (bmp == null) {
                server.close()
                runOnUiThread {
                    if (gen != qrShareGen.get() || isFinishing || isDestroyed) return@runOnUiThread
                    Toast.makeText(this, R.string.lc_diag_qr_start_failed, Toast.LENGTH_SHORT).show()
                }
                return@Thread
            }
            runOnUiThread {
                if (gen != qrShareGen.get() || isFinishing || isDestroyed) {
                    server.close()
                    bmp.recycle()
                    return@runOnUiThread
                }
                showQrDialog(server, bmp)
            }
        }, "LiteCast-DiagQr").apply { isDaemon = true }.start()
    }

    private fun showQrDialog(server: LogShareServer, bmp: Bitmap) {
        qrServer = server
        qrBitmap = bmp

        val dialog = Dialog(this).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setCancelable(true)
            setCanceledOnTouchOutside(true)
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), dp(22), dp(28), dp(22))
            background = GradientDrawable().apply {
                setColor(Color.rgb(26, 32, 38))
                setStroke(dp(1), Color.rgb(46, 54, 66))
                cornerRadius = dp(20).toFloat()
            }
        }
        val qrView = ImageView(this).apply {
            setImageBitmap(bmp)
            contentDescription = getString(R.string.lc_diag_qr)
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(12).toFloat()
            }
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        card.addView(qrView, LinearLayout.LayoutParams(dp(240), dp(240)))
        card.addView(label(getString(R.string.lc_diag_qr_hint), 16f).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, dp(6))
        })
        card.addView(label(server.url, 13f).apply {
            typeface = Typeface.MONOSPACE
            setTextColor(Color.rgb(180, 191, 200))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(16))
        })
        val closeBtn = button(R.string.lc_diag_qr_close) { dialog.dismiss() }
        card.addView(closeBtn, LinearLayout.LayoutParams(dp(160), dp(44)))

        dialog.setContentView(card)
        dialog.setOnDismissListener { stopQrShare() }
        qrDialog = dialog
        dialog.show()
        closeBtn.requestFocus()
    }

    private fun stopQrShare() {
        qrShareGen.incrementAndGet()
        val dlg = qrDialog
        qrDialog = null
        if (dlg != null && dlg.isShowing) {
            dlg.setOnDismissListener(null)
            runCatching { dlg.dismiss() }
        }
        qrServer?.close()
        qrServer = null
        qrBitmap?.recycle()
        qrBitmap = null
    }

    override fun onStop() {
        stopQrShare()
        super.onStop()
    }

    override fun onDestroy() {
        stopQrShare()
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun paginate(text: String): List<String> {
        val width = (body.width - body.paddingLeft - body.paddingRight).coerceAtLeast(1)
        val height = (body.height - body.paddingTop - body.paddingBottom).coerceAtLeast(1)
        val result = mutableListOf<String>()
        var start = 0
        while (start < text.length) {
            val rest = text.substring(start)
            val layout = StaticLayout(rest, body.paint, width, Layout.Alignment.ALIGN_NORMAL, 1f, dp(3).toFloat(), false)
            var line = layout.getLineForVertical(height)
            while (line > 0 && layout.getLineBottom(line) > height) line--
            val end = layout.getLineEnd(line).coerceAtLeast(1)
            result.add(rest.substring(0, end))
            start += end
        }
        return result.ifEmpty { listOf("") }
    }

    private fun render() {
        page = page.coerceIn(0, pages.lastIndex)
        body.text = pages[page]
        counter.text = getString(R.string.lc_diag_page, page + 1, pages.size)
        previous.isEnabled = page > 0
        next.isEnabled = page < pages.lastIndex
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("page", page)
        super.onSaveInstanceState(outState)
    }

    private fun label(value: String, size: Float) = TextView(this).apply {
        text = value; textSize = size; setTextColor(Color.rgb(237, 241, 245))
        includeFontPadding = false
    }

    private fun button(text: Int, action: () -> Unit) = Button(this).apply {
        setText(text); textSize = 14f; isAllCaps = false
        setTextColor(Color.WHITE)
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(0xFF252D33.toInt()).apply { setStroke(dp(2), 0xFFC7D2D9.toInt()) })
            addState(intArrayOf(), shape(Color.TRANSPARENT))
        }
        setOnClickListener { action() }
    }

    private fun shape(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(10).toFloat() }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
