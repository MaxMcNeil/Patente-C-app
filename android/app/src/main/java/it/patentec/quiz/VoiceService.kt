package it.patentec.quiz

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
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
        fun setWanted(ctx: Context, on: Boolean) { try { ctx.getSharedPreferences("p", 0).edit().putBoolean("want", on).apply() } catch (_: Exception) {} }
        fun wanted(ctx: Context): Boolean = try { ctx.getSharedPreferences("p", 0).getBoolean("want", false) } catch (_: Exception) { false }
        @Volatile var resumeFlag = false
        @Volatile var lastAlive = System.currentTimeMillis()
        @Volatile var cfgJson: String? = null
        @Volatile var ttsItalian = true
        /** Vrai tant que l'écran de l'appli est visible. Hors de l'appli, le moteur vocal Google n'entend rien (erreur 7) : c'est Vosk, dans le service, qui écoute. */
        @Volatile var fg = true
        /** Réponse par vibrations (silencieux) : Vero = 1 vibration, Falso = 3 vibrations, pas de réponse = 2 vibrations. */
        fun buzzPattern(kind: String): LongArray? = when (kind.trim().lowercase()) {
            "vero" -> longArrayOf(0, 150)
            "falso" -> longArrayOf(0, 150, 170, 150, 170, 150)
            "restart" -> longArrayOf(0, 120, 120, 120, 120, 120, 120, 120, 120, 120)
            "none" -> longArrayOf(0, 200, 300, 200)
            else -> null
        }
        /** Fait vibrer et renvoie la durée totale en ms (0 = rien). Alarme : marche même si les vibrations tactiles sont coupées. */
        fun buzz(ctx: Context, kind: String): Long {
            val p = buzzPattern(kind) ?: return 0
            try {
                val v = ctx.getSystemService(Vibrator::class.java)
                if (v == null || !v.hasVibrator()) { logEv("vibration : ce téléphone n'a pas de vibreur"); return 0 }
                val eff = VibrationEffect.createWaveform(p, -1)
                try {
                    v.vibrate(eff, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                } catch (_: Throwable) { v.vibrate(eff) }
            } catch (e: Exception) { logEv("vibration : erreur " + (e.message ?: e.javaClass.simpleName)); return 0 }
            var n = 0
            for (i in 1 until p.size step 2) n++
            logEv("vibration : " + n + " × (" + kind + ")")
            return p.sum()
        }
        /** L'appli revient au premier plan : si le service avait le relais et que l'écran est allumé, la page reprend la main. */
        fun appForeground() {
            fg = true
            val s = inst
            if (s != null) s.h.post { if (s.native && s.screenOn()) s.handback() }
        }
        fun appBackground() {
            fg = false
            val s = inst
            if (s != null) s.h.post { if (convOn && !s.native) s.takeover(null, "appli passée en arrière-plan") }
        }
        private val journal = ArrayDeque<String>()
        private val clock = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
        /** Journal de diagnostic (80 derniers événements), lisible dans Réglages. */
        @Volatile private var logCtx: Context? = null
        /** Recharge le journal sauvegardé (il survit à la mort du processus) et signale un redémarrage. */
        fun initLog(ctx: Context) {
            if (logCtx != null) return
            logCtx = ctx.applicationContext
            try {
                val old = logCtx!!.getSharedPreferences("p", 0).getString("journal", "") ?: ""
                synchronized(journal) {
                    if (journal.isEmpty() && old.isNotEmpty()) { old.split("\n").forEach { if (it.isNotBlank()) journal.addLast(it) }; journal.addLast("--- l'appli a été (re)lancée ---") }
                }
            } catch (_: Exception) {}
        }
        fun logEv(msg: String) {
            val snap: String
            synchronized(journal) {
                journal.addLast(clock.format(java.util.Date()) + " " + msg)
                while (journal.size > 400) journal.removeFirst()
                snap = journal.joinToString("\n")
            }
            try { logCtx?.getSharedPreferences("p", 0)?.edit()?.putString("journal", snap)?.apply() } catch (_: Exception) {}
        }
        fun journalText(): String = synchronized(journal) { journal.joinToString("\n") }
        /** La page a répondu au « ping » : si le service avait pris le relais, il le rend. */
        fun alive() { lastAlive = System.currentTimeMillis(); val s = inst; if (s != null) s.h.post { s.onPong() } }
        /** La page a bien reçu la phrase entendue. */
        fun ack() { val s = inst; if (s != null) s.h.post { s.onAck() } }
        /** Clés et modèles des IA, transmis par la page : le service s'en sert seul quand la page est figée. */
        fun setConfig(ctx: Context, json: String) {
            cfgJson = json
            try { Brain.warm(Brain.parseCfg(json)) } catch (_: Exception) {}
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

    /** Écran éteint : la page web n'est plus fiable, le service prend le relais tout de suite (Vosk + IA). Déverrouillage : il la lui rend. */
    private val screenRx = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            when (i?.action) {
                Intent.ACTION_SCREEN_OFF -> { logEv("écran éteint"); if (convOn && !native) takeover(null, "écran verrouillé") }
                Intent.ACTION_USER_PRESENT -> { logEv("écran déverrouillé"); if (native && fg) handback() }       // appli pas au premier plan : le service garde la main
            }
        }
    }

    private fun screenOn(): Boolean = try { (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive } catch (_: Exception) { true }

    /** Chien de garde : toutes les 5 s on interroge la page.
     *  - sans réponse depuis 15 s (page figée, écran verrouillé…) : le service prend le relais SEUL (écoute, IA, voix) ;
     *  - sans réponse depuis 60 s : on recharge aussi la page, qui relancera son écoute. */
    private var lastReload = 0L
    private var lastTick = 0L
    private var lastUp = 0L          // uptime (hors veille profonde) au dernier tick : la différence avec l'horloge dit si le CPU dormait
    private val bornAt = System.currentTimeMillis()
    private val bornUp = SystemClock.uptimeMillis()

    /** Le téléphone a suspendu l'appli (économie de batterie) : on le note dans le journal, on relance l'écoute à zéro et on prévient par vibrations brèves. */
    /** Photo de l'état du téléphone au moment d'un gel : écran, charge, température, économie d'énergie, mode Doze, chauffe, optimisation batterie. */
    private fun diag(upMs: Long, ms: Long): String {
        val parts = ArrayList<String>()
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            parts.add("écran " + (if (pm.isInteractive) "allumé" else "éteint"))
            parts.add("Doze " + (if (pm.isDeviceIdleMode) "OUI" else "non"))
            parts.add("économiseur " + (if (pm.isPowerSaveMode) "OUI" else "non"))
            try { parts.add("optimisation batterie de l'appli " + (if (pm.isIgnoringBatteryOptimizations(packageName)) "désactivée" else "ACTIVE")) } catch (_: Throwable) {}
            if (android.os.Build.VERSION.SDK_INT >= 29) { try { parts.add("chauffe système niveau " + pm.currentThermalStatus + " (0 = normal)") } catch (_: Throwable) {} }
        } catch (_: Throwable) {}
        try {
            val b = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (b != null) {
                val plugged = b.getIntExtra("plugged", 0)
                val temp = b.getIntExtra("temperature", 0) / 10.0
                val lvl = b.getIntExtra("level", -1)
                parts.add((if (plugged != 0) "en charge" else "sur batterie") + " " + lvl + " %, " + temp + " °C")
            }
        } catch (_: Throwable) {}
        parts.add("CPU éveillé " + (upMs / 1000) + " s sur " + (ms / 1000) + " s d'horloge")
        return parts.joinToString(" · ")
    }

    private fun onFrozen(ms: Long, upMs: Long = ms) {
        val f = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT)
        val now = System.currentTimeMillis()
        logEv("GEL : le téléphone a suspendu l'appli pendant " + (ms / 1000) + " s (de " + f.format(java.util.Date(now - ms)) + " à " + f.format(java.util.Date(now)) + ") : l'écoute repart à zéro")
        logEv("GEL détail : " + diag(upMs, ms))
        if (convOn && native) {
            VoskEngine.stop()
            h.postDelayed({ if (native) nListen(false) }, 300)
            buzz(this, "restart")
        }
    }

    private val watch = object : Runnable {
        override fun run() {
            try {
                val tk = System.currentTimeMillis()
                val up = SystemClock.uptimeMillis()
                if (lastTick != 0L && tk - lastTick > 20000) onFrozen(tk - lastTick, up - lastUp)
                lastTick = tk
                lastUp = up
                if (convOn) {
                    js("window.__nv&&window.__nv.ping&&window.__nv.ping()")
                    val now = System.currentTimeMillis()
                    if (!native && now - lastAlive > 15000) takeover(null, "page muette depuis 15 s")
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
        initLog(this)
        lastAlive = System.currentTimeMillis()
        logEv("service démarré (Android " + android.os.Build.VERSION.SDK_INT + ", " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL + ")")
        try {
            registerReceiver(screenRx, IntentFilter().apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_USER_PRESENT) })
        } catch (_: Exception) {}
        VoskEngine.load(applicationContext)
        h.postDelayed(watch, 5000)
        h.postDelayed(beat, 300000)
        if (cfgJson == null) cfgJson = try { getSharedPreferences("p", 0).getString("brain", null) } catch (_: Exception) { null }
        try { Brain.warm(Brain.parseCfg(cfgJson)) } catch (_: Exception) {}
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "patente:voice").also { it.acquire() }
        } catch (_: Exception) {}
        forceMute(false)
        tts = TextToSpeech(this, this)
    }

    override fun onInit(status: Int) {
        ttsReady = status == TextToSpeech.SUCCESS
        // Ligne rouge : tout est dit en italien. Si le téléphone n'a pas de voix italienne, on le signale tout de suite.
        try {
            val r = tts?.isLanguageAvailable(Locale.ITALY) ?: TextToSpeech.LANG_NOT_SUPPORTED
            ttsItalian = r >= TextToSpeech.LANG_AVAILABLE
            logEv("voix italienne : " + (if (ttsItalian) "disponible" else "ABSENTE (code " + r + ")"))
            if (!ttsItalian) js("window.__nv&&window.__nv.warn&&window.__nv.warn('Voix italienne absente : Réglages Android → Synthèse vocale → installer l\\'italien, sinon les réponses seront dites avec une autre langue.')")
        } catch (_: Exception) {}
        try { tts?.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()) } catch (_: Exception) {}
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) { h.post { h.removeCallbacks(silentCheck); logEv("parole : début") } }
            override fun onStop(id: String?, interrupted: Boolean) { logEv("parole : interrompue") }
            override fun onError(id: String?, errorCode: Int) { logEv("parole : ERREUR TTS code " + errorCode); focus(false); h.post { if (native) nAfterSpeak() else js("window.__nv&&window.__nv.spoken&&window.__nv.spoken()") } }
            override fun onDone(id: String?) { logEv("parole : terminée"); focus(false); h.post { if (native) nAfterSpeak() else js("window.__nv&&window.__nv.spoken&&window.__nv.spoken()") } }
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
        if (i == null && !wanted(this)) { stopSelf(); return START_NOT_STICKY }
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
        if (i == null) {         // relancé par Android après une mort du service : l'écoute reprend toute seule, 5 vibrations brèves préviennent
            logEv("service RELANCÉ par Android : l'écoute reprend")
            convOn = true
            h.post { takeover(null, "service relancé par Android"); buzz(this, "restart") }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        logEv("appli retirée des applis récentes : le service continue" + (if (wanted(this)) "" else " (écoute non demandée)"))
        super.onTaskRemoved(rootIntent)
    }

    private val beat = object : Runnable {
        var n = 0
        override fun run() { n++; logEv("service vivant : " + ((System.currentTimeMillis() - bornAt) / 60000) + " min d'horloge, " + ((SystemClock.uptimeMillis() - bornUp) / 60000) + " min éveillé · relais " + (if (native) "service" else "page") + " · Vosk " + (if (VoskEngine.model != null) "prêt" else "absent")); h.postDelayed(this, 300000) }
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
        forceMute(on)
    }

    /** Jamais le flux MUSIC (c'est celui de la voix : le couper rendait les réponses muettes). Seulement les flux de bips. */
    private fun forceMute(on: Boolean) {
        val am = getSystemService(AudioManager::class.java)
        val d = if (on) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
        for (st in intArrayOf(AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_SYSTEM))
            try { am.adjustStreamVolume(st, d, 0) } catch (_: Exception) {}
        if (!on) try { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0) } catch (_: Exception) {}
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

    private val silentCheck = Runnable {
        logEv("parole : AUCUN son démarré après 4 s (moteur de synthèse vocale bloqué ?)")
        try { getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createOneShot(600, VibrationEffect.DEFAULT_AMPLITUDE)) } catch (_: Exception) {}
    }

    private fun speak(text: String, lang: String) {
        if (buzzPattern(text) != null) {                                  // réponse silencieuse : vibrations au lieu de la voix
            VoskEngine.stop()
            val ms = buzz(this, text)
            h.postDelayed({ if (native) nAfterSpeak() else js("window.__nv&&window.__nv.spoken&&window.__nv.spoken()") }, ms + 300)
            return
        }
        VoskEngine.stop()
        try { sr?.cancel() } catch (_: Exception) {}
        muteBeep(false)
        val t = tts
        if (t == null || !ttsReady) { logEv("parole : moteur pas prêt, mise en attente"); pending = Pair(text, lang); return }
        if (text.isBlank()) { js("window.__nv&&window.__nv.spoken&&window.__nv.spoken()"); return }
        try { val rl = t.setLanguage(Locale.forLanguageTag(lang)); if (rl < TextToSpeech.LANG_AVAILABLE) logEv("voix : langue " + lang + " non disponible (code " + rl + ")") } catch (_: Exception) {}
        focus(true)
        val am = getSystemService(AudioManager::class.java)
        logEv("parole : « " + text.take(40) + " » (volume média " + am.getStreamVolume(AudioManager.STREAM_MUSIC) + "/" + am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) + (if (am.isStreamMute(AudioManager.STREAM_MUSIC)) ", MUET" else "") + ")")
        val bp = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f); putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC) }
        val r = t.speak(text.take(3500), TextToSpeech.QUEUE_FLUSH, bp, "u" + System.nanoTime())
        if (r != TextToSpeech.SUCCESS) logEv("parole : speak() refusé (code " + r + ")")
        h.removeCallbacks(silentCheck); h.postDelayed(silentCheck, 4000)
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
        logEv("reconnaissance Google : erreur " + e + " (" + code + ")")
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
        if (ackPending) { ackPending = false; val t = ackText; ackText = null; takeover(t, "la page n'a pas confirmé la phrase") }
    }
    private var nBuf = ""
    private var nPieces = 0
    private var nErrs = 0
    private var nLastSpokenAt = 0L
    private var nLastQ = ""
    private var nLastQAt = 0L
    private val NLANG = "it-IT"
    private val ANS = setOf("vero", "falso", "uno", "due", "tre", "quattro", "cinque", "sei")
    private val STOPRE = Regex("^\\W*(stop|basta|ferma|fermati|fermo|termina|esci|smetti|chiudi)\\b", RegexOption.IGNORE_CASE)
    private val ENDRE = Regex("[\\s,.;:!?-]*\\b(stop)\\b[\\s.!?]*$", RegexOption.IGNORE_CASE)
    private val nGuard = Runnable { if (native) nAfterSpeak() }

    fun onAck() { ackPending = false; ackText = null; h.removeCallbacks(ackCheck) }

    fun onPong() { if (native && screenOn() && fg) handback() }      // écran éteint : on garde la main (la page, même vivante, est ralentie)

    private fun takeover(first: String?, why: String = "") {
        if (native) return
        if (Brain.parseCfg(cfgJson).isEmpty()) { logEv("relais impossible : aucune clé IA transmise par la page (" + why + ")"); return }
        native = true
        logEv("RELAIS pris par le service : " + why + (if (VoskEngine.model != null) " [Vosk prêt]" else " [Vosk absent : " + (VoskEngine.failed ?: "chargement…") + "]"))
        ackPending = false; h.removeCallbacks(ackCheck)
        try { tts?.stop() } catch (_: Exception) {}
        nBuf = ""; nPieces = 0; nErrs = 0
        if (first != null) onNative(first, "") else nListen(false)
    }

    /** La page répond de nouveau : on lui rend la main et on débloque ses attentes. */
    private fun handback() {
        logEv("relais rendu à la page")
        native = false
        VoskEngine.stop()
        h.removeCallbacks(graceStop); h.removeCallbacks(nGuard)
        try { sr?.cancel() } catch (_: Exception) {}
        try { tts?.stop() } catch (_: Exception) {}
        nBuf = ""; nPieces = 0
        js("window.__nv&&window.__nv.heard&&window.__nv.heard(null,'aborted');window.__nv&&window.__nv.spoken&&window.__nv.spoken()")
    }

    private fun nListen(cont: Boolean) {
        if (!native) return
        if (VoskEngine.model != null) { nVoskListen(); return }     // moteur hors ligne : marche écran verrouillé
        listen(NLANG, if (cont) 2200L else 0L)
    }

    private fun nVoskListen() {
        try { sr?.cancel() } catch (_: Exception) {}
        muteBeep(false)
        VoskEngine.listen(h, { t -> Brain.graceFor(t) }) { text, err ->
            if (native) {
                if (text != null) {
                    nErrs = 0
                    logEv("entendu (Vosk) : " + text.take(160))
                    nBuf = (nBuf + " " + text).trim()
                    nPcm = VoskEngine.takePcm()
                    nFinalize()
                } else {
                    logEv("Vosk sans texte : " + err)
                    nErrs = minOf(nErrs + 1, 8)
                    nLater(if (err == "audio-capture") minOf(1000L * nErrs, 3000L) else 500L)
                }
            }
        }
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

    private var nPcm: ByteArray? = null

    private fun nFinalize() {
        var q = nBuf.trim()
        val pcm = nPcm
        nPcm = null
        nBuf = ""; nPieces = 0
        if (q.isEmpty()) { nListen(false); return }
        // pas de commande vocale « stop » : un « stop » parlé est du bruit, la question est finie quand on se tait
        val sure = Brain.endsPunto(q) || Brain.endsLikePunto(q)       // « punto » entendu par Vosk : c'est une vraie question, jamais du bruit
        q = Brain.stripPunto(ENDRE.replace(q, "").trim())
        if (q.isEmpty() || Brain.fragment(q) || (Brain.norm(q).split(" ").size <= 1 && STOPRE.containsMatchIn(q))) { nLater(300); return }
        val n = Brain.norm(q)
        val now = System.currentTimeMillis()
        val echo = (now - nLastSpokenAt < 9000 && n.split(" ").all { it in ANS }) || (now - nLastQAt < 8000 && n == nLastQ)
        if (echo) { nLater(500); return }
        nLastQ = n; nLastQAt = now
        val provs = Brain.parseCfg(cfgJson)
        if (pcm != null) logEv("audio de la question joint à la demande : " + (pcm.size / 1024) + " Ko, " + (pcm.size / 32000) + " s")
        Thread {
            val v = try { Brain.answer(provs, q, pcm, sure) } catch (_: Throwable) { null }
            h.post { nAnswered(q, v) }
        }.start()
    }

    private fun nAnswered(q: String, v: String?) {
        if (!convOn) return          // même si la page a repris la main entre-temps : une réponse trouvée n'est jamais perdue
        logEv("IA détail : " + Brain.lastInfo)
        logEv("IA : " + (if (v == "Aucune") "ignoré (pas une question)" else (v ?: "aucune réponse")) + (if (native) "" else " (réponse tardive)") + " pour « " + q.take(120) + " »")
        if (v == "Aucune") { nLater(300); return }               // Gemini a entendu une conversation / du bruit, pas une question : aucune vibration
        if (v == null) {
            buzz(this, "none")                                  // pas de réponse : 2 vibrations
            nLater(1500)
            return
        }
        var shown = v
        var said = v
        val k = Brain.NUMW.indexOf(v)
        if (k >= 0 && Brain.style(q) == "l") { shown = ("ABCDEFGH")[k].toString(); said = Brain.LETW[k] }      // QCM à lettres : on répond la lettre
        js("window.__nv&&window.__nv.nat&&window.__nv.nat(" + JSONObject.quote(q) + "," + JSONObject.quote(shown) + ")")
        speak(said, NLANG)
        h.removeCallbacks(nGuard)
        h.postDelayed(nGuard, 8000)
    }

    private fun nAfterSpeak() {
        h.removeCallbacks(nGuard)
        nLastSpokenAt = System.currentTimeMillis()
        nLater(1300)
    }

    private fun shutdown() {
        setWanted(this, false)
        logEv("service arrêté")
        native = false
        VoskEngine.stop()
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
        logEv("service détruit par Android ou arrêté")
        try { unregisterReceiver(screenRx) } catch (_: Exception) {}
        VoskEngine.stop()
        convOn = false
        h.removeCallbacks(watch); h.removeCallbacks(beat)
        focus(false)
        muteBeep(false)
        inst = null
        try { sr?.destroy() } catch (_: Exception) {}
        try { tts?.shutdown() } catch (_: Exception) {}
        try { wake?.let { if (it.isHeld) it.release() } } catch (_: Exception) {}
        super.onDestroy()
    }
}
