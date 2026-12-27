package com.example.screentranslator

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

class TranslateService : Service() {

    private class Item(val text: String, val box: Rect)

    private val autoMs = 1000L

    private var wm: WindowManager? = null
    private val handler = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vdisplay: VirtualDisplay? = null
    private var controls: LinearLayout? = null
    private var layer: FrameLayout? = null
    private var autoBtn: TextView? = null
    private var auto = false
    private var busy = false
    private var modelReady = false
    private var sw = 0
    private var sh = 0

    private val cache = HashMap<String, String>()
    private var lastItems: List<Item> = emptyList()
    private var lastSeen: Set<String> = emptySet()
    private var shownSig = ""

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }
    private val translator by lazy {
        Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.ENGLISH)
                .setTargetLanguage(TranslateLanguage.RUSSIAN)
                .build()
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (projection != null) return START_NOT_STICKY
        val code = intent?.getIntExtra("code", 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data")
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        startForegroundCompat()

        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = mpm.getMediaProjection(code, data)
        projection = p
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, handler)

        val dm = realMetrics()
        sw = dm.widthPixels
        sh = dm.heightPixels
        val r = ImageReader.newInstance(sw, sh, PixelFormat.RGBA_8888, 2)
        reader = r
        vdisplay = p.createVirtualDisplay(
            "st", sw, sh, dm.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            r.surface, null, handler
        )
        buildOverlay()
        prepareModel()

        auto = true
        autoBtn?.setTextColor(Color.GREEN)
        handler.removeCallbacks(autoRunnable)
        handler.post(autoRunnable)
        return START_NOT_STICKY
    }

    private fun startForegroundCompat() {
        val channelId = "st"
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(channelId, "Переводчик", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, channelId)
            .setContentTitle("Переводчик экрана работает")
            .setSmallIcon(android.R.drawable.ic_menu_info_details)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    @Suppress("DEPRECATION")
    private fun realMetrics(): DisplayMetrics {
        val dm = DisplayMetrics()
        wm?.defaultDisplay?.getRealMetrics(dm)
        return dm
    }

    private fun toast(s: String) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    }

    private fun makeBtn(text: String, onClick: () -> Unit = {}): TextView {
        val d = resources.displayMetrics.density
        val size = (44 * d).toInt()
        val b = TextView(this)
        b.text = text
        b.textSize = 18f
        b.setTextColor(Color.WHITE)
        b.gravity = Gravity.CENTER
        val bg = GradientDrawable()
        bg.shape = GradientDrawable.OVAL
        bg.setColor(0xB0202020.toInt())
        b.background = bg
        val lp = LinearLayout.LayoutParams(size, size)
        lp.bottomMargin = (6 * d).toInt()
        b.layoutParams = lp
        b.setOnClickListener { onClick() }
        return b
    }

    private fun buildOverlay() {
        val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

        val l = FrameLayout(this)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        wm?.addView(l, lp)
        layer = l

        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        val cp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        cp.gravity = Gravity.TOP or Gravity.START
        cp.x = 0
        cp.y = 300

        val handle = makeBtn("≡")
        handle.setOnTouchListener(object : View.OnTouchListener {
            var sx = 0
            var sy = 0
            var tx = 0f
            var ty = 0f
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = cp.x
                        sy = cp.y
                        tx = e.rawX
                        ty = e.rawY
                    }
                    MotionEvent.ACTION_MOVE -> {
                        cp.x = sx + (e.rawX - tx).toInt()
                        cp.y = sy + (e.rawY - ty).toInt()
                        wm?.updateViewLayout(c, cp)
                    }
                }
                return true
            }
        })
        val tBtn = makeBtn("T") { translateScreen(true) }
        val aBtn = makeBtn("A") { toggleAuto() }
        val xBtn = makeBtn("✕") { stopAutoAndClear() }
        autoBtn = aBtn

        c.addView(handle)
        c.addView(tBtn)
        c.addView(aBtn)
        c.addView(xBtn)
        wm?.addView(c, cp)
        controls = c
    }

    private fun prepareModel() {
        translator.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                modelReady = true
                toast("Языковая модель готова")
            }
            .addOnFailureListener {
                toast("Не удалось скачать модель: нужен интернет")
            }
    }

    private val autoRunnable = object : Runnable {
        override fun run() {
            if (!auto) return
            if (!busy && modelReady) translateScreen(false)
            handler.postDelayed(this, autoMs)
        }
    }

    private fun toggleAuto() {
        auto = !auto
        autoBtn?.setTextColor(if (auto) Color.GREEN else Color.WHITE)
        if (auto) {
            handler.removeCallbacks(autoRunnable)
            handler.post(autoRunnable)
        } else {
            clearLayer()
        }
    }

    private fun stopAutoAndClear() {
        auto = false
        autoBtn?.setTextColor(Color.WHITE)
        clearLayer()
    }

    private fun clearLayer() {
        layer?.removeAllViews()
        shownSig = ""
    }

    private fun translateScreen(manual: Boolean) {
        if (busy) return
        if (!modelReady) {
            if (manual) {
                toast("Модель ещё загружается, нужен интернет")
                prepareModel()
            }
            return
        }
        busy = true
        ensureSize()
        val l = layer
        if (l != null && l.childCount > 0) {
            l.visibility = View.INVISIBLE
            handler.postDelayed({ grab(0, manual, true) }, 120)
        } else {
            grab(0, manual, false)
        }
    }

    private fun ensureSize() {
        val dm = realMetrics()
        if (dm.widthPixels != sw || dm.heightPixels != sh) {
            sw = dm.widthPixels
            sh = dm.heightPixels
            val old = reader
            val r = ImageReader.newInstance(sw, sh, PixelFormat.RGBA_8888, 2)
            reader = r
            vdisplay?.resize(sw, sh, dm.densityDpi)
            vdisplay?.surface = r.surface
            old?.close()
        }
    }

    private fun grab(tries: Int, manual: Boolean, hidden: Boolean) {
        val img = try {
            reader?.acquireLatestImage()
        } catch (e: Exception) {
            null
        }
        if (img == null) {
            if (hidden && tries < 10) {
                handler.postDelayed({ grab(tries + 1, manual, true) }, 60)
                return
            }
            // Новых кадров нет: экран не менялся, используем прошлый результат
            layer?.visibility = View.VISIBLE
            process(lastItems, manual)
            return
        }
        val bmp = try {
            toBitmap(img)
        } finally {
            img.close()
        }
        layer?.visibility = View.VISIBLE
        recognize(bmp, manual)
    }

    private fun toBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val pixelStride = plane.pixelStride
        val rowPadding = plane.rowStride - pixelStride * image.width
        val full = Bitmap.createBitmap(
            image.width + rowPadding / pixelStride, image.height, Bitmap.Config.ARGB_8888
        )
        full.copyPixelsFromBuffer(plane.buffer)
        if (rowPadding == 0) return full
        val cropped = Bitmap.createBitmap(full, 0, 0, image.width, image.height)
        full.recycle()
        return cropped
    }

    private fun hasCyrillic(t: String): Boolean = t.any { it in '\u0400'..'\u04FF' }

    private fun recognize(bmp: Bitmap, manual: Boolean) {
        recognizer.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { res ->
                bmp.recycle()
                val items = res.textBlocks.mapNotNull { b ->
                    val r = b.boundingBox
                    val t = b.text.replace("\n", " ").trim()
                    if (r == null || t.count { it.isLetter() } < 2 || hasCyrillic(t)) null
                    else Item(t, r)
                }
                lastItems = items
                process(items, manual)
            }
            .addOnFailureListener {
                bmp.recycle()
                finishCycle()
            }
    }

    private fun process(items: List<Item>, manual: Boolean) {
        val current = items.map { it.text }.toSet()
        // Текст показываем, только если он не менялся между двумя проходами
        val stable = if (manual) items else items.filter { lastSeen.contains(it.text) }
        lastSeen = current

        if (items.isEmpty() && manual) toast("Текст не найден")
        if (stable.isEmpty()) {
            clearLayer()
            finishCycle()
            return
        }

        val need = stable.map { it.text }.filter { !cache.containsKey(it) }.distinct()
        if (need.isEmpty()) {
            render(stable)
            return
        }
        var done = 0
        for (t in need) {
            translator.translate(t).addOnCompleteListener { task ->
                if (task.isSuccessful) cache[t] = task.result
                done++
                if (done == need.size) render(stable)
            }
        }
    }

    private fun render(stable: List<Item>) {
        val l = layer
        if (l == null) {
            finishCycle()
            return
        }
        if (cache.size > 500) cache.clear()
        val sig = stable.joinToString("|") { it.text + "@" + it.box.flattenToString() }
        if (sig == shownSig && l.childCount > 0) {
            finishCycle()
            return
        }
        l.removeAllViews()
        val d = resources.displayMetrics.density
        for (it in stable) {
            val txt = cache[it.text] ?: continue
            val tv = TextView(this)
            tv.text = txt
            tv.setTextColor(Color.WHITE)
            tv.setBackgroundColor(0xEE101010.toInt())
            tv.gravity = Gravity.CENTER_VERTICAL
            tv.setPadding(6, 2, 6, 2)
            tv.setAutoSizeTextTypeUniformWithConfiguration(
                8, 22, 1, TypedValue.COMPLEX_UNIT_SP
            )
            val lp = FrameLayout.LayoutParams(
                maxOf(it.box.width(), (80 * d).toInt()),
                maxOf(it.box.height(), (28 * d).toInt())
            )
            lp.leftMargin = it.box.left
            lp.topMargin = it.box.top
            l.addView(tv, lp)
        }
        shownSig = sig
        finishCycle()
    }

    private fun finishCycle() {
        layer?.visibility = View.VISIBLE
        busy = false
    }

    override fun onDestroy() {
        auto = false
        handler.removeCallbacksAndMessages(null)
        try {
            layer?.let { wm?.removeView(it) }
            controls?.let { wm?.removeView(it) }
        } catch (e: Exception) {
        }
        vdisplay?.release()
        reader?.close()
        projection?.stop()
        translator.close()
        recognizer.close()
        super.onDestroy()
    }
}
