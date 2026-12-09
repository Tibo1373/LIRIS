package com.liris.reader

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.Locale

/**
 * Liris — mode stylo pointeur, alimenté par l'otoscope Wi-Fi iTiMO.
 *
 * La tablette doit être connectée au réseau Wi-Fi de l'otoscope (ITIMO-XXXXXX).
 * L'app reçoit le flux vidéo (UDP 8031), l'affiche, et sur un simple toucher :
 * OCR de la ligne sous le cadre -> lecture MOT PAR MOT en grand et à voix haute.
 */
class MainActivity : AppCompatActivity() {

    // ---- Flux vidéo ----
    private lateinit var streamView: ImageView
    private lateinit var root: FrameLayout
    private var stream: ItimoStream? = null
    @Volatile private var lastFrame: Bitmap? = null

    // ---- OCR ----
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    // ---- Lecteur mot à mot ----
    private var words: List<String> = emptyList()
    private var wordIdx = 0
    private var playing = false
    private var wpm = 160
    private var textSize = 48f
    private var voiceOn = true
    private val themes = listOf(
        intArrayOf(0xFF000000.toInt(), 0xFFFFD400.toInt()), // jaune / noir
        intArrayOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt()), // blanc / noir
        intArrayOf(0xFFFFFFFF.toInt(), 0xFF000000.toInt()), // noir / blanc
        intArrayOf(0xFF0A1A3A.toInt(), 0xFF7FD4FF.toInt())  // bleu
    )
    private var themeIdx = 0
    private var wordTimer: android.os.Handler? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var readerView: LinearLayout? = null
    private var wordText: TextView? = null
    private var progressText: TextView? = null
    private var progressBar: ProgressBar? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.FRENCH
                ttsReady = true
            }
        }

        root = FrameLayout(this)
        setContentView(root)
        buildStreamView()
    }

    // ================= Flux otoscope =================

    @SuppressLint("ClickableViewAccessibility")
    private fun buildStreamView() {
        streamView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(0xFF101418.toInt())
        }
        root.addView(streamView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // État de connexion
        val status = TextView(this).apply {
            text = "Recherche de l'otoscope…\n(connectez la tablette au Wi-Fi ITIMO-XXXXXX)"
            setTextColor(0xFF94A3B8.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
        }
        root.addView(status, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        // Cadre du "stylo" (zone qui sera lue)
        val reticle = View(this).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setStroke(6, 0xFF2DD4BF.toInt())
                cornerRadius = 24f
            }
        }
        root.addView(reticle, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 140, Gravity.CENTER))

        val hint = TextView(this).apply {
            text = "Visez la ligne, puis touchez l'écran"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 15f
            gravity = Gravity.CENTER
        }
        root.addView(hint, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply { bottomMargin = 90 })

        // Un toucher = lecture de la ligne
        streamView.setOnClickListener { captureLine() }

        stream = ItimoStream(onFrame = { bmp ->
            runOnUiThread {
                lastFrame = bmp
                streamView.setImageBitmap(bmp)
                if (status.visibility == View.VISIBLE) {
                    status.text = "Otoscope connecté ✓"
                    status.postDelayed({ status.visibility = View.GONE }, 1200)
                }
            }
        })
        stream?.onFirstData = {
            runOnUiThread {
                if (status.visibility == View.VISIBLE) status.text =
                    "Signal de l'otoscope reçu… décodage de l'image"
            }
        }
        stream?.start()
    }

    private fun captureLine() {
        val bmp = lastFrame ?: run {
            Toast.makeText(this, "Pas encore d'image de l'otoscope", Toast.LENGTH_SHORT).show()
            return
        }
        recognizer.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { result ->
                val line = bestLine(result.text)
                runOnUiThread {
                    if (line.isNullOrBlank()) Toast.makeText(this,
                        "Aucun texte lisible : rapprochez le stylo (2-3 cm) et visez une seule ligne",
                        Toast.LENGTH_LONG).show()
                    else openReader(line)
                }
            }
            .addOnFailureListener {
                runOnUiThread { Toast.makeText(this, "Erreur OCR : ${it.message}", Toast.LENGTH_SHORT).show() }
            }
    }

    /** Ligne la plus crédible : assez longue et majoritairement des lettres. */
    private fun bestLine(fullText: String): String? {
        var best: String? = null
        var bestScore = 0
        fullText.lines().map { it.trim() }.filter { it.length >= 4 }.forEach { l ->
            val letters = l.count { it.isLetter() }
            if (letters.toDouble() / l.length >= 0.7 && letters > bestScore) {
                bestScore = letters; best = l
            }
        }
        return best
    }

    // ================= Lecteur mot à mot =================

    private fun openReader(text: String) {
        stopPlaying()
        words = text.split(Regex("\\s+")).filter { it.isNotBlank() }
        wordIdx = 0
        if (readerView == null) buildReaderView()
        refreshTheme()
        readerView?.visibility = View.VISIBLE
        showWord()
        startPlaying()
    }

    private fun buildReaderView() {
        val v = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        root.addView(v, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        wordText = TextView(this).apply {
            gravity = Gravity.CENTER
            setPadding(40, 20, 40, 20)
        }
        v.addView(wordText, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        v.addView(progressBar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(48, 0, 48, 0) })

        progressText = TextView(this).apply { textSize = 12f; gravity = Gravity.CENTER }
        v.addView(progressText, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 8, 0, 16) })

        val row = LinearLayout(this).apply { gravity = Gravity.CENTER }
        fun btn(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label; setOnClickListener { onClick() }
            row.addView(this, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(8, 0, 8, 0) })
        }
        btn("⏸ / ▶") { if (playing) stopPlaying() else startPlaying() }
        btn("↺") { stopPlaying(); wordIdx = 0; showWord() }
        btn("🔊") { voiceOn = !voiceOn; if (!voiceOn) tts?.stop() }
        btn("Aa") { themeIdx = (themeIdx + 1) % themes.size; refreshTheme(); showWord() }
        btn("✕") { stopPlaying(); readerView?.visibility = View.GONE }
        v.addView(row, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        v.addView(TextView(this).apply { text = "Vitesse"; textSize = 12f; gravity = Gravity.CENTER })
        v.addView(SeekBar(this).apply {
            max = 36; progress = (wpm - 40) / 10
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) { wpm = 40 + p * 10 }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(48, 0, 48, 0) })

        v.addView(TextView(this).apply { text = "Taille du mot"; textSize = 12f; gravity = Gravity.CENTER })
        v.addView(SeekBar(this).apply {
            max = 33; progress = ((textSize - 24) / 2).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    textSize = 24f + p * 2; showWord()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(48, 0, 48, 24) })

        wordText?.setOnClickListener { if (playing) stopPlaying() else startPlaying() }
        readerView = v
    }

    private fun refreshTheme() {
        val t = themes[themeIdx]
        readerView?.setBackgroundColor(t[0])
        wordText?.setTextColor(t[1])
        progressText?.setTextColor(t[1])
    }

    private fun showWord() {
        val w = words.getOrNull(wordIdx) ?: return
        wordText?.text = w
        wordText?.textSize = textSize
        progressText?.text = "Mot ${wordIdx + 1} / ${words.size}"
        progressBar?.progress = (wordIdx + 1) * 100 / words.size
    }

    private fun startPlaying() {
        if (words.isEmpty()) return
        playing = true
        speakWord()
        wordTimer = android.os.Handler(mainLooper)
        wordTimer?.postDelayed(object : Runnable {
            override fun run() {
                if (!playing) return
                if (wordIdx + 1 >= words.size) { stopPlaying(); return }
                wordIdx++
                showWord()
                speakWord()
                wordTimer?.postDelayed(this, (60000L / wpm).coerceAtLeast(150L))
            }
        }, (60000L / wpm).coerceAtLeast(150L))
    }

    private fun stopPlaying() {
        playing = false
        wordTimer?.removeCallbacksAndMessages(null)
        tts?.stop()
    }

    private fun speakWord() {
        if (!voiceOn || !ttsReady) return
        val w = words.getOrNull(wordIdx) ?: return
        tts?.setSpeechRate((wpm / 160f).coerceIn(0.8f, 2f))
        tts?.speak(w, TextToSpeech.QUEUE_ADD, null, "w$wordIdx")
    }

    override fun onDestroy() {
        stopPlaying()
        tts?.shutdown()
        stream?.stop()
        recognizer.close()
        super.onDestroy()
    }
}
