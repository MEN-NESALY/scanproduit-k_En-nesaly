package ma.ennesaly.scanproduct

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.text.Html
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ma.ennesaly.scanproduct.databinding.ActivityMainBinding
import java.net.URL

class MainActivity : AppCompatActivity() {

    private lateinit var ui: ActivityMainBinding
    private var mode = "food"
    private var provider: ProcessCameraProvider? = null

    @Volatile
    private var busy = false

    private val ar: Boolean
        get() = resources.configuration.locales[0].language == "ar"

    private val scanner by lazy {
        BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder()
                .setBarcodeFormats(
                    Barcode.FORMAT_EAN_13, Barcode.FORMAT_EAN_8,
                    Barcode.FORMAT_UPC_A, Barcode.FORMAT_UPC_E, Barcode.FORMAT_CODE_128
                )
                .build()
        )
    }

    private val camPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) startCamera() else showError(getString(R.string.err_camera))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ActivityMainBinding.inflate(layoutInflater)
        setContentView(ui.root)
        Hazards.load(assets.open("hazards.json").bufferedReader().use { it.readText() })

        updateTabs()
        ui.tabFood.setOnClickListener { setMode("food") }
        ui.tabBeauty.setOnClickListener { setMode("beauty") }
        ui.btnCam.setOnClickListener { toggleCamera() }
        ui.btnCheck.setOnClickListener { search(ui.etInput.text.toString()) }
        ui.etInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                search(ui.etInput.text.toString())
                true
            } else {
                false
            }
        }
        ui.btnSettings.setOnClickListener { showSettings() }
    }

    override fun onDestroy() {
        super.onDestroy()
        scanner.close()
    }

    // ---------- Réglages : langue (français / arabe) ----------
    private fun showSettings() {
        val items = arrayOf("Français", "العربية")
        AlertDialog.Builder(this)
            .setTitle("⚙️ Paramètres · الإعدادات")
            .setSingleChoiceItems(items, if (ar) 1 else 0) { dialog, which ->
                dialog.dismiss()
                AppCompatDelegate.setApplicationLocales(
                    LocaleListCompat.forLanguageTags(if (which == 1) "ar" else "fr")
                )
            }
            .show()
    }

    // ---------- Onglets ----------
    private fun setMode(m: String) {
        mode = m
        updateTabs()
        ui.resultCard.visibility = View.GONE
        ui.tvError.visibility = View.GONE
    }

    private fun updateTabs() {
        ui.tabFood.alpha = if (mode == "food") 1f else 0.45f
        ui.tabBeauty.alpha = if (mode == "beauty") 1f else 0.45f
        ui.etInput.hint = getString(if (mode == "food") R.string.hint_food else R.string.hint_beauty)
    }

    // ---------- Caméra + ML Kit ----------
    private fun toggleCamera() {
        if (ui.previewContainer.visibility == View.VISIBLE) {
            stopCamera()
        } else if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            camPerm.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startCamera() {
        ui.tvError.visibility = View.GONE
        ui.previewContainer.visibility = View.VISIBLE
        ui.btnCam.setText(R.string.cam_stop)
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val p = future.get()
            provider = p
            val preview = Preview.Builder().build()
            preview.setSurfaceProvider(ui.preview.surfaceProvider)
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(ContextCompat.getMainExecutor(this)) { proxy -> analyze(proxy) }
            p.unbindAll()
            p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stopCamera() {
        provider?.unbindAll()
        ui.previewContainer.visibility = View.GONE
        ui.btnCam.setText(R.string.cam_start)
    }

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun analyze(proxy: ImageProxy) {
        val media = proxy.image
        if (media == null || busy) {
            proxy.close()
            return
        }
        val image = InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees)
        scanner.process(image)
            .addOnSuccessListener { codes ->
                val value = codes.firstOrNull { !it.rawValue.isNullOrBlank() }?.rawValue
                if (value != null && !busy) {
                    busy = true
                    vibrate()
                    stopCamera()
                    ui.etInput.setText(value)
                    search(value)
                }
            }
            .addOnCompleteListener { proxy.close() }
    }

    @Suppress("DEPRECATION")
    private fun vibrate() {
        val v = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        v.vibrate(VibrationEffect.createOneShot(150, VibrationEffect.DEFAULT_AMPLITUDE))
    }

    // ---------- Recherche multi-sources ----------
    private fun search(raw: String) {
        val code = raw.filter { it.isDigit() }
        if (code.isEmpty()) {
            busy = false
            showError(getString(R.string.err_empty))
            return
        }
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(ui.etInput.windowToken, 0)
        ui.tvError.visibility = View.GONE
        ui.resultCard.visibility = View.GONE
        ui.tvRecall.visibility = View.GONE
        ui.tvSources.visibility = View.GONE
        ui.tvLoading.visibility = View.VISIBLE

        lifecycleScope.launch {
            val rec = async(Dispatchers.IO) { runCatching { Api.recall(code) }.getOrNull() }
            val first = withContext(Dispatchers.IO) { Api.lookup(code, mode) }
            var prod = first.first
            val log = first.second.toMutableList()
            if (prod == null) {
                val r = withContext(Dispatchers.IO) { runCatching { Api.usda(code) } }
                prod = r.getOrNull()
                log.add(Pair("USDA FoodData Central", if (r.isFailure) 2 else if (prod != null) 0 else 1))
            }
            val recall = rec.await()
            log.add(Pair("RappelConso (DGCCRF · France)", if (recall == null) 2 else if (recall.isEmpty()) 1 else 0))

            ui.tvLoading.visibility = View.GONE
            busy = false
            showSources(log)
            showRecall(recall)
            if (prod != null) {
                mode = prod.mode
                updateTabs()
                show(prod)
            } else if (first.second.all { it.second == 2 }) {
                showError(getString(R.string.err_offline))
            } else {
                showError(getString(R.string.err_notfound))
            }
        }
    }

    private fun showError(msg: String) {
        ui.tvLoading.visibility = View.GONE
        ui.tvError.text = msg
        ui.tvError.visibility = View.VISIBLE
    }

    private fun showSources(log: List<Pair<String, Int>>) {
        val lines = log.joinToString("\n") {
            (if (it.second == 0) "✅" else if (it.second == 1) "➖" else "⚠️") + " " + it.first
        }
        ui.tvSources.text = getString(R.string.sources_title) + "\n" + lines
        ui.tvSources.visibility = View.VISIBLE
    }

    private fun showRecall(r: List<String>?) {
        if (r.isNullOrEmpty()) {
            ui.tvRecall.visibility = View.GONE
            return
        }
        ui.tvRecall.text = "🚨 " + getString(R.string.recall_title) + "\n" + r.joinToString("\n") { "• $it" }
        ui.tvRecall.visibility = View.VISIBLE
    }

    // ---------- Affichage du résultat ----------
    private fun card(html: String, accent: Int?): TextView = TextView(this).apply {
        text = Html.fromHtml(html, Html.FROM_HTML_MODE_COMPACT)
        textSize = 13f
        setTextColor(0xFF333333.toInt())
        setPadding(28, 20, 28, 20)
        if (accent != null) {
            background = GradientDrawable().apply {
                setColor(0xFFF9F9F9.toInt())
                cornerRadius = 20f
                setStroke(6, accent)
            }
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = 16 }
    }

    private fun enc(s: String): String = TextUtils.htmlEncode(s)

    private fun show(p: Product) {
        val (hits, hasData) = Hazards.detect(p, ar)
        val unknown = getString(R.string.unknown)
        val na = getString(R.string.na)

        val sb = StringBuilder()
        fun row(label: Int, v: String) {
            sb.append("<p><b>").append(getString(label)).append("</b> ").append(enc(v)).append("</p>")
        }
        row(R.string.cat, getString(if (p.mode == "food") R.string.tab_food else R.string.tab_beauty))
        if (p.mode == "food") {
            row(R.string.nutri, p.nutri ?: unknown)
            row(R.string.nova, if (p.nova != null) "${p.nova}/4" else unknown)
            row(R.string.additives_detected, p.additivesN.toString())
            row(R.string.sugar, if (p.sugars != null) "${p.sugars} g" else na)
            row(R.string.salt, if (p.salt != null) "${p.salt} g" else na)
        } else {
            row(R.string.nb_ingr, if (p.ingredientsN > 0) p.ingredientsN.toString() else getString(R.string.not_provided))
            row(R.string.additives_watch, p.additivesN.toString())
            row(R.string.labels, p.labels ?: getString(R.string.no_label))
        }
        row(R.string.data_source, p.source)
        ui.tvDetails.text = Html.fromHtml(sb.toString(), Html.FROM_HTML_MODE_COMPACT)
        ui.tvName.text = p.name ?: getString(R.string.no_name)
        ui.tvBrand.text = p.brand ?: getString(R.string.no_brand)

        val score = Hazards.score(p, hits)
        val (label, color) = when {
            score >= 75 -> Pair(R.string.excellent, 0xFF2ECC71.toInt())
            score >= 50 -> Pair(R.string.good, 0xFFF1C40F.toInt())
            score >= 25 -> Pair(R.string.mediocre, 0xFFE67E22.toInt())
            else -> Pair(R.string.bad, 0xFFE74C3C.toInt())
        }
        ui.tvScore.text = "${getString(label)} ($score/100)"
        ui.tvScore.background = GradientDrawable().apply {
            cornerRadius = 80f
            setColor(color)
        }

        ui.ivProduct.setImageDrawable(null)
        p.imageUrl?.let { u ->
            lifecycleScope.launch {
                val bmp = withContext(Dispatchers.IO) {
                    try {
                        URL(u).openStream().use { BitmapFactory.decodeStream(it) }
                    } catch (e: Exception) {
                        null
                    }
                }
                if (bmp != null) ui.ivProduct.setImageBitmap(bmp)
            }
        }

        // Substances préoccupantes, par leur nom
        val box = ui.hazContainer
        box.removeAllViews()
        box.addView(card("<b>⚠️ ${enc(getString(R.string.hazards_title))}</b>", null))
        for (h in hits) {
            val (lvl, col) = when (h.level) {
                3 -> Pair(R.string.lvl_high, 0xFFE74C3C.toInt())
                2 -> Pair(R.string.lvl_mid, 0xFFE67E22.toInt())
                else -> Pair(R.string.lvl_low, 0xFFC9A60C.toInt())
            }
            val title = enc(h.name + (if (h.found.isNotEmpty()) " : " + h.found.joinToString(", ") else ""))
            box.addView(
                card(
                    "<b>$title</b> — ${getString(lvl)}<br>${enc(h.why)}<br>" +
                        "<small>${getString(R.string.source_lbl)} ${enc(Hazards.srcLoc(h.source, ar))}</small>",
                    col
                )
            )
        }
        if (hits.isEmpty()) {
            box.addView(card(enc(getString(if (hasData) R.string.none_found else R.string.no_ingredients)), 0xFF2ECC71.toInt()))
        }

        fun names(tags: List<String>): List<String> = tags.map { t ->
            val k = t.substringAfter(':')
            val a = Hazards.allergens[k]
            if (a != null) (if (ar) a.second else a.first) else k.replace('-', ' ')
        }
        val adds = p.additives.map { it.substringAfter(':').uppercase() }
        if (adds.isNotEmpty()) box.addView(card("<b>${getString(R.string.additives_lbl)}</b> ${enc(adds.joinToString(", "))}", null))
        if (p.allergens.isNotEmpty()) box.addView(card("<b>${getString(R.string.allergens_lbl)}</b> ${enc(names(p.allergens).joinToString(", "))}", null))
        if (p.traces.isNotEmpty()) box.addView(card("<b>${getString(R.string.traces_lbl)}</b> ${enc(names(p.traces).joinToString(", "))}", null))
        box.addView(card("<small>${enc(getString(R.string.disclaimer))}</small>", null))

        ui.resultCard.visibility = View.VISIBLE
    }
}
