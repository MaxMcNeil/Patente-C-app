package it.patentec.quiz

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONObject
import java.util.Locale

/** Service au premier plan (notification permanente) : garde le micro et la voix actifs écran verrouillé.
 *  L'appli web décide de tout (questions, réponses) ; ici on ne fait qu'écouter et parler. */
class VoiceService : Service(), RecognitionListener, TextToSpeech.OnInitListener {
    companion object {
        @Volatile var inst: VoiceService? = null
        @Volatile var convOn = false
        @Volatile var resumeFlag = false
        @Volatile var lastAlive = System.currentTimeMillis()
        @Volatile var cfgJson: String? = null
        /** La page a répondu au « ping » : si le service avait pris le relais, il le rend. */
        fun alive() { lastAlive = System.currentTimeMillis(); val s = inst; if (s != null) s.h.post { s.onPong() } }
        /** La page a bien reçu la phrase entendue. */
        fun ack() { val s = inst; if (s != null) s.h.post { s.onAck() } }
        /** Clés et modèles des IA, transmis par la page : le service s'en sert seul quand la page est figée. */
        fun setConfig(ctx: Context, json: String) {
            cfgJson = json
            try { ctx.getSharedPreferences("p", 0).edit().putString("brain", json).apply() } catch (_: Exception) {}
        }

        /** what = listen | speak | stop */
        fun cmd(ctx: Context, what: String, lang: String?, text: String?) {
            val s = inst
            if (s != null) { s.h.post { s.handle(what, lang, text) }; return }
            if (what == "stop") return
            try {
                ctx.startForegroundService(Intent(ctx, VoiceService::class.java)
                    .putExtra("w", what).putExtra("l", lang).putExtra("t", text))
            } catch (e: Exception) {
                js("window.__nv&&window.__nv.heard&&window.__nv.heard(null,'service')")
            }
        }

        fun js(code: String) {
            val w = MainActivity.web ?: return
            w.post { try { w.evaluateJavascript(code, null) } catch (_: Exception) {} }
        }
    }

    val h = Handler(Looper.getMainLooper())
    private var sr: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pending: Pair<String, String>? = null
    private var wake: PowerManager.WakeLock? = null
    private var muted = false

    override fun onBind(i: Intent?): IBinder? = null

    /** Chien de garde : toutes les 5 s on interroge la page.
     *  - sans réponse depuis 15 s (page figée, écran verrouillé…) : le service prend le relais SEUL (écoute, IA, voix) ;
     *  - sans réponse depuis 60 s : on recharge aussi la page, qui relancera son écoute. */
    private var lastReload = 0L
    private val watch = object : Runnable {
        override fun run() {
            try {
                if (convOn) {
                    js("window.__nv&&window.__nv.ping&&window.__nv.ping()")
                    val now = System.currentTimeMillis()
                    if (!native && now - lastAlive > 15000) takeover(null)
                    if (now - lastAlive > 60000 && now - lastReload > 60000) {
                        lastReload = now
                        val w = MainActivity.web
                        resumeFlag = true
                        if (w != null) w.post { try { w.reload() } catch (_: Exception) {} }
                    }
                }
            } catch (_: Exception) {}
            h.postDelayed(this, 5000)
        }
    }

    private var focus: AudioFocusRequest? = null
    /** Focus audio : la musique ou une vidéo d'une autre appli baisse son pendant la réponse. */
    private fun focus(on: Boolean) {
        try {
            val am = getSystemService(AudioManager::class.java)
            if (on) {
                val r = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()).build()
                focus = r; am.requestAudioFocus(r)
            } else { focus?.let { am.abandonAudioFocusRequest(it) }; focus = null }
        } catch (_: Exception) {}
    }

    override fun onCreate() {
        super.onCreate()
        inst = this
        lastAlive = System.currentTimeMillis()
        h.postDelayed(watch, 5000)
        if (cfgJson == null) cfgJson = try { getSharedPreferences("p", 0).getString("brain", null) } catch (_: Exception) { null }
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "patente:voice").also { it.acquire() }
        } catch (_: Exception) {}
        tts = TextToSpeech(this, this)
    }

    override fun onInit(status: Int) {
        ttsReady = status == TextToSpeech.SUCCESS
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { focus(false); h.post { if (native) nAfterSpeak() else js("window.__nv&&window.__nv.spoken&&window.__nv.spoken()") } }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { focus(false); h.post { if (native) nAfterSpeak() else js("window.__nv&&window.__nv.spoken&&window.__nv.spoken()") } }
        })
        val p = pending
        if (ttsReady && p != null) { pending = null; speak(p.first, p.second) }
    }

    override fun onStartCommand(i: Intent?, f: Int, id: Int): Int {
        if (i?.action == "STOP") {
            js("window.__nv&&window.__nv.stopped&&window.__nv.stopped()")
            shutdown(); return START_NOT_STICKY
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("v", "Écoute", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, VoiceService::class.java).setAction("STOP"), PendingIntent.FLAG_IMMUTABLE)
        @Suppress("DEPRECATION")
        val n = Notification.Builder(this, "v").setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Patente C : écoute active").setContentText("Touche pour ouvrir. « stop » ou le bouton arrête.")
            .setContentIntent(open).addAction(0, "Arrêter", stop).setOngoing(true).build()
        try { startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) } catch (e: Exception) {
            js("window.__nv&&window.__nv.heard&&window.__nv.heard(null,'not-allowed')")
            stopSelf(); return START_NOT_STICKY
        }
        val w = i?.getStringExtra("w")
        val l = i?.getStringExtra("l")
        val t = i?.getStringExtra("t")
        if (w != null) h.post { handle(w, l, t) }
        return START_NOT_STICKY
    }

    fun handle(what: String, lang: String?, text: String?) {
        if (native && what != "stop") return      // le service a pris le relais : on ignore les ordres d'une page figée
        when (what) {
            "listen" -> listen(lang ?: "it-IT", text?.toLongOrNull() ?: 0L)
            "speak" -> speak(text ?: "", lang ?: "it-IT")
            "stop" -> shutdown()
        }
    }

    // Le bip de début d'écoute est coupé pendant l'écoute et rétabli avant de parler.
    private fun muteBeep(on: Boolean) {
        if (muted == on) return
        muted = on
        val am = getSystemService(AudioManager::class.java)
        val d = if (on) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
        for (st in intArrayOf(AudioManager.STREAM_MUSIC, AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_SYSTEM))
            try { am.adjustStreamVolume(st, d, 0) } catch (_: Exception) {}
    }

    private var began = false
    private val graceStop = Runnable {
        if (!began) { try { sr?.cancel() } catch (_: Exception) {}; send(null, "no-speech") }
    }

    /** graceMs > 0 : écoute de continuation, abandonnée si personne ne se remet à parler dans ce délai. */
    private fun listen(lang: String, graceMs: Long) {
        try { tts?.stop() } catch (_: Exception) {}
        focus(false)
        began = false
        h.removeCallbacks(graceStop)
        muteBeep(true)
        try { sr?.cancel() } catch (_: Exception) {}
        if (sr == null) {
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                send(null, "service-not-allowed"); return
            }
            sr = SpeechRecognizer.createSpeechRecognizer(this).also { it.setRecognitionListener(this) }
        }
        try {
            sr!!.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L))
            if (graceMs > 0) h.postDelayed(graceStop, graceMs)
        } catch (e: Exception) {
            send(null, "start")
        }
    }

    private fun speak(text: String, lang: String) {
        try { sr?.cancel() } catch (_: Exception) {}
        muteBeep(false)
        val t = tts
        if (t == null || !ttsReady) { pending = Pair(text, lang); return }
        if (text.isBlank()) { js("window.__nv&&window.__nv.spoken&&window.__nv.spoken()"); return }
        try { t.language = Locale.forLanguageTag(lang) } catch (_: Exception) {}
        focus(true)
        t.speak(text.take(3500), TextToSpeech.QUEUE_FLUSH, null, "u" + System.nanoTime())
    }

    private fun send(text: String?, err: String) {
        if (native) { onNative(text, err); return }
        if (text != null && convOn) {          // la page doit confirmer la réception (ack) sous 3,5 s, sinon elle est figée : on répond nous-mêmes
            ackPending = true; ackText = text
            h.removeCallbacks(ackCheck); h.postDelayed(ackCheck, 3500)
        }
        val t = if (text == null) "null" else JSONObject.quote(text)
        js("window.__nv&&window.__nv.heard&&window.__nv.heard($t,'$err')")
    }

    override fun onResults(b: Bundle?) {
        h.removeCallbacks(graceStop)
        val s = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
        send(if (s.isNullOrBlank()) null else s, "")
    }

    override fun onError(e: Int) {
        h.removeCallbacks(graceStop)
        val code = when (e) {
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "not-allowed"
            SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "no-speech"
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER -> "network"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "aborted"
            SpeechRecognizer.ERROR_AUDIO -> "audio-capture"
            else -> "error"
        }
        if (e == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || e == SpeechRecognizer.ERROR_AUDIO || code == "error") {
            // reconnaisseur bloqué (micro pris par une autre appli, etc.) : on le recrée au prochain essai
            try { sr?.cancel(); sr?.destroy() } catch (_: Exception) {}
            sr = null
        }
        send(null, code)
    }

    override fun onReadyForSpeech(p: Bundle?) {}
    override fun onBeginningOfSpeech() { began = true; h.removeCallbacks(graceStop) }
    override fun onRmsChanged(r: Float) {}
    override fun onBufferReceived(b: ByteArray?) {}
    override fun onEndOfSpeech() {}
    override fun onPartialResults(b: Bundle?) {}
    override fun onEvent(t: Int, b: Bundle?) {}

    // ---------------------------------------------------------------------------------------------------
    //  Mode « relais » : la page web est figée (écran verrouillé, appli en arrière-plan tuée…). Le service écoute,
    //  interroge l'IA et répond tout seul : uniquement « Vero », « Falso » ou le numéro en italien.
    // ---------------------------------------------------------------------------------------------------
    @Volatile private var native = false
    private var ackPending = false
    private var ackText: String? = null
    private val ackCheck = Runnable {
        if (ackPending) { ackPending = false; val t = ackText; ackText = null; takeover(t) }
    }
    private var nBuf = ""
    private var nPieces = 0
    private var nErrs = 0
    private var nLastSpokenAt = 0L
    private var nLastQ = ""
    private var nLastQAt = 0L
    private val NLANG = "it-IT"
    private val ANS = setOf("vero", "falso", "uno", "due", "tre", "quattro", "cinque", "sei")
    private val STOPRE = Regex("^\\W*(stop|basta|ferma|fermati|fermo|termina|esci|fine|smetti|chiudi)\\b", RegexOption.IGNORE_CASE)
    private val ENDRE = Regex("[\\s,.;:!?-]*\\b(stop|basta|fine)\\b[\\s.!?]*$", RegexOption.IGNORE_CASE)
    private val nGuard = Runnable { if (native) nAfterSpeak() }

    fun onAck() { ackPending = false; ackText = null; h.removeCallbacks(ackCheck) }

    fun onPong() { if (native) handback() }

    private fun takeover(first: String?) {
        if (native) return
        if (Brain.parseCfg(cfgJson).isEmpty()) return      // pas de clés connues : rien à faire sans la page
        native = true
        ackPending = false; h.removeCallbacks(ackCheck)
        try { tts?.stop() } catch (_: Exception) {}
        nBuf = ""; nPieces = 0; nErrs = 0
        if (first != null) onNative(first, "") else nListen(false)
    }

    /** La page répond de nouveau : on lui rend la main et on débloque ses attentes. */
    private fun handback() {
        native = false
        h.removeCallbacks(graceStop); h.removeCallbacks(nGuard)
        try { sr?.cancel() } catch (_: Exception) {}
        try { tts?.stop() } catch (_: Exception) {}
        nBuf = ""; nPieces = 0
        js("window.__nv&&window.__nv.heard&&window.__nv.heard(null,'aborted');window.__nv&&window.__nv.spoken&&window.__nv.spoken()")
    }

    private fun nListen(cont: Boolean) {
        if (!native) return
        listen(NLANG, if (cont) 2200L else 0L)
    }

    private fun nLater(ms: Long) { h.postDelayed({ if (native) nListen(false) }, ms) }

    private fun onNative(text: String?, err: String) {
        if (!native) return
        if (text != null) {
            nErrs = 0
            nBuf = (nBuf + " " + text).trim(); nPieces++
            if (nPieces >= 10) nFinalize() else nListen(true)      // on attend la suite de la phrase (pause courte)
            return
        }
        if (nBuf.isNotEmpty()) { nFinalize(); return }
        when (err) {
            "not-allowed", "service-not-allowed" -> {
                js("window.__nv&&window.__nv.heard&&window.__nv.heard(null,'not-allowed')")
                native = false; shutdown(); return
            }
            "network" -> { nErrs = minOf(nErrs + 1, 8); nLater(minOf(2500L * nErrs, 12000L)) }
            "no-speech", "aborted" -> nLater(300)
            else -> nLater(1500)
        }
    }

    private fun nFinalize() {
        var q = nBuf.trim()
        nBuf = ""; nPieces = 0
        if (q.isEmpty()) { nListen(false); return }
        // « stop » dit seul arrête ; en fin de question ce n'est qu'un mot de fin : on l'enlève et on répond
        if (Brain.norm(q).split(" ").size <= 1 && STOPRE.containsMatchIn(q)) {
            js("window.__nv&&window.__nv.stopped&&window.__nv.stopped()")
            native = false; shutdown(); return
        }
        q = ENDRE.replace(q, "").trim()
        if (q.isEmpty()) { nLater(300); return }
        val n = Brain.norm(q)
        val now = System.currentTimeMillis()
        val echo = (now - nLastSpokenAt < 9000 && n.split(" ").all { it in ANS }) || (now - nLastQAt < 8000 && n == nLastQ)
        if (echo) { nLater(500); return }
        nLastQ = n; nLastQAt = now
        val provs = Brain.parseCfg(cfgJson)
        Thread {
            val v = try { Brain.answer(provs, q) } catch (_: Exception) { null }
            h.post { nAnswered(q, v) }
        }.start()
    }

    private fun nAnswered(q: String, v: String?) {
        if (!native) return
        if (v == null) {
            try {
                val vib = getSystemService(Vibrator::class.java)
                vib?.vibrate(VibrationEffect.createOneShot(300, VibrationEffect.DEFAULT_AMPLITUDE))
            } catch (_: Exception) {}
            nLater(1500)
            return
        }
        js("window.__nv&&window.__nv.nat&&window.__nv.nat(" + JSONObject.quote(q) + "," + JSONObject.quote(v) + ")")
        speak(v, NLANG)
        h.removeCallbacks(nGuard)
        h.postDelayed(nGuard, 8000)
    }

    private fun nAfterSpeak() {
        h.removeCallbacks(nGuard)
        nLastSpokenAt = System.currentTimeMillis()
        nLater(1300)
    }

    private fun shutdown() {
        native = false
        convOn = false
        h.removeCallbacks(watch)
        h.removeCallbacks(nGuard)
        h.removeCallbacks(ackCheck)
        focus(false)
        muteBeep(false)
        try { sr?.cancel() } catch (_: Exception) {}
        try { tts?.stop() } catch (_: Exception) {}
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        convOn = false
        h.removeCallbacks(watch)
        focus(false)
        muteBeep(false)
        inst = null
        try { sr?.destroy() } catch (_: Exception) {}
        try { tts?.shutdown() } catch (_: Exception) {}
        try { wake?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        super.onDestroy()
    }
}
