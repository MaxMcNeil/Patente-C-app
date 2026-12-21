package it.patentec.quiz

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.StorageService

/** Reconnaissance vocale hors ligne (Vosk, italien) : marche écran verrouillé et sans moteur vocal Google.
 *  Même méthode que l'appli Prompteur. Le modèle est embarqué dans l'APK (assets/model-it). */
object VoskEngine {
    @Volatile var model: Model? = null
    @Volatile var failed: String? = null
    @Volatile private var loading = false
    @Volatile private var sess = 0
    @Volatile private var pcmOut: ByteArray? = null

    /** Enregistrement (PCM 16 kHz mono) de la dernière question entendue, ou null. Une seule lecture. */
    fun takePcm(): ByteArray? { val p = pcmOut; pcmOut = null; return p }

    fun load(ctx: Context) {
        if (model != null || loading) return
        loading = true
        try {
            StorageService.unpack(ctx, "model-it", "model",
                { m -> model = m; loading = false; VoiceService.logEv("Vosk : modèle italien prêt") },
                { e -> failed = e.message ?: "erreur"; loading = false; VoiceService.logEv("Vosk : modèle indisponible : " + failed) })
        } catch (e: Throwable) {
            loading = false
            failed = e.message ?: "erreur"
            VoiceService.logEv("Vosk : chargement impossible : " + failed)
        }
    }

    fun stop() { sess++ }

    /** Écoute UNE question. Les morceaux séparés par une pause plus courte que graceMs sont fusionnés.
     *  onDone(texte, erreur) est appelé sur le thread principal : texte null + erreur si rien d'exploitable. */
    fun listen(h: Handler, graceOf: (String) -> Long, onDone: (String?, String) -> Unit) {
        val m = model
        if (m == null) { onDone(null, "nomodel"); return }
        val my = ++sess
        Thread {
            var ar: AudioRecord? = null
            var rec: Recognizer? = null
            var err = ""
            var result: String? = null
            val rec16 = java.io.ByteArrayOutputStream()
            var started = false
            try {
                val rate = 16000
                val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val a = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(minBuf, rate))
                ar = a
                if (a.state != AudioRecord.STATE_INITIALIZED) { err = "audio-capture"; throw IllegalStateException("micro indisponible") }
                val r = Recognizer(m, 16000.0f)
                rec = r
                a.startRecording()
                if (a.recordingState != AudioRecord.RECORDSTATE_RECORDING) { err = "audio-capture"; throw IllegalStateException("micro refusé") }
                val buf = ShortArray(1600)
                val out = ByteArray(3200)
                var text = ""
                var pieces = 0
                var lastFinal = 0L
                var peak = 0
                var puntoSince = 0L
                var lastPartial = ""
                var lastDiag = System.currentTimeMillis()
                var zeroSince = 0L          // micro muet (appel SIM / WhatsApp qui occupe le micro) : on le rouvre
                var emptySince = 0L
                var env = 0f
                VoiceService.logEv("Vosk : écoute démarrée")
                while (sess == my) {
                    val n = a.read(buf, 0, buf.size)
                    if (n < 0) { err = "audio-capture"; break }
                    if (n == 0) {
                        if (emptySince == 0L) emptySince = System.currentTimeMillis()
                        if (System.currentTimeMillis() - emptySince > 3000) { err = "audio-capture"; VoiceService.logEv("Vosk : micro ne rend rien depuis 3 s (appel en cours ?) : on le rouvre"); break }
                        try { Thread.sleep(20) } catch (_: Exception) {}
                        continue
                    }
                    emptySince = 0L
                    var blockPeak = 0
                    for (i in 0 until n) { val x = Math.abs(buf[i].toInt()); if (x > blockPeak) blockPeak = x }
                    if (blockPeak == 0) {
                        if (zeroSince == 0L) zeroSince = System.currentTimeMillis()
                        if (System.currentTimeMillis() - zeroSince > 6000) { err = "audio-capture"; VoiceService.logEv("Vosk : micro muet depuis 6 s (appel SIM/WhatsApp ?) : on le rouvre"); break }
                    } else zeroSince = 0L
                    // voix très basse (kit filaire) : gain automatique, jusqu'à ×8, pour que la reconnaissance entende bien
                    env = Math.max(blockPeak.toFloat(), env * 0.97f)
                    val gain = if (env > 200f) Math.min(8f, Math.max(1f, 12000f / env)) else 1f
                    for (i in 0 until n) {
                        val raw = buf[i].toInt()
                        if (Math.abs(raw) > peak) peak = Math.abs(raw)
                        val v = Math.max(-32768, Math.min(32767, (raw * gain).toInt()))
                        out[2 * i] = (v and 0xff).toByte()
                        out[2 * i + 1] = (v shr 8).toByte()
                    }
                    // on garde le son de la question (1,5 s avant le début de la parole, 75 s au plus) pour l'envoyer à Gemini
                    if (!started) {
                        rec16.write(out, 0, n * 2)
                        if (rec16.size() > 64000) { val old = rec16.toByteArray(); rec16.reset(); rec16.write(old, old.size - 48000, 48000) }
                    } else if (rec16.size() < 2400000) { rec16.write(out, 0, n * 2) }
                    val fin = r.acceptWaveForm(out, n * 2)
                    val now = System.currentTimeMillis()
                    if (now - lastDiag > 20000) {      // diagnostic : le micro capte-t-il vraiment du son écran verrouillé ?
                        val pp = try { JSONObject(r.partialResult).optString("partial", "") } catch (_: Exception) { "" }
                        VoiceService.logEv("Vosk : micro niveau max " + peak + "/32767" + (if (peak < 30) " (SILENCE TOTAL : micro coupé ?)" else "") + (if (pp.isNotEmpty()) ", partiel « " + pp.take(60) + " »" else ""))
                        peak = 0; lastDiag = now
                    }
                    if (fin) {
                        val t = JSONObject(r.result).optString("text", "").trim()
                        if (t.isNotEmpty()) { text = (text + " " + t).trim(); pieces++; lastFinal = now; started = true }
                        puntoSince = 0L; lastPartial = ""
                    } else {
                        val pt = JSONObject(r.partialResult).optString("partial", "").trim()
                        lastPartial = pt
                        if (pt.isNotEmpty()) started = true
                        if (pt.isNotEmpty() && text.isNotEmpty()) lastFinal = now      // il reparle : on repousse la fin
                        // « punto » dit en dernier et resté stable 0,3 s : la question est finie, pas besoin d'attendre la fin du morceau
                        if (Brain.endsPunto(pt)) { if (puntoSince == 0L) puntoSince = now } else puntoSince = 0L
                    }
                    if (text.isNotEmpty() && Brain.endsPunto(text)) { result = text; break }
                    if (puntoSince != 0L && now - puntoSince >= 300) { result = (text + " " + lastPartial).trim(); break }
                    if (text.isNotEmpty() && (now - lastFinal > graceOf(text) || pieces >= 10)) { result = text; break }
                }
            } catch (e: Throwable) {
                if (err.isEmpty()) err = "error"
                VoiceService.logEv("Vosk : erreur " + (e.message ?: e.javaClass.simpleName))
            } finally {
                try { ar?.stop() } catch (_: Exception) {}
                try { ar?.release() } catch (_: Exception) {}
                try { rec?.close() } catch (_: Exception) {}
            }
            if (sess == my) {
                val res = result
                pcmOut = if (res != null && started) { try { rec16.toByteArray() } catch (_: Throwable) { null } } else null
                h.post { onDone(res, if (res != null) "" else if (err.isEmpty()) "aborted" else err) }
            }
        }.start()
    }
}
