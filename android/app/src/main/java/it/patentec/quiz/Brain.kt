package it.patentec.quiz

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Réponses natives, sans la page web : appelle Gemini / Groq (API compatible OpenAI) et renvoie
 *  « Vero », « Falso » ou le numéro en italien (« uno », « due »…), ou null si aucune réponse fiable. */
object Brain {
    class Prov(val url: String, val key: String, val model: String) { @Volatile var reasoning: String = "low"; @Volatile var err: String = "" }

    private val NUM = arrayOf("uno", "due", "tre", "quattro", "cinque", "sei", "sette", "otto")
    val NUMW: List<String> get() = NUM.toList()
    private val NWORD = mapOf(
        "uno" to 1, "una" to 1, "primo" to 1, "prima" to 1, "due" to 2, "secondo" to 2, "seconda" to 2,
        "tre" to 3, "terzo" to 3, "terza" to 3, "quattro" to 4, "quarto" to 4, "quarta" to 4,
        "cinque" to 5, "quinto" to 5, "sei" to 6, "sesto" to 6, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5
    )

    private const val QW = "uno|due|tre|quattro|cinque|sei|sette|otto|nove|dieci|undici|dodici|tredici|quattordici|quindici|sedici|diciassette|diciotto|diciannove|venti|trenta|quaranta|cinquanta|sessanta|settanta|ottanta|novanta|cento"
    private const val QLAB = "(?:domanda|quesito|quiz|question|numero|n[°º.]|#|esercizio|test)"
    private val QRE = Regex("^\\s*(?:" + QLAB + "\\s*(?:" + QLAB + "\\s*)*(?:\\d{1,3}|(?:" + QW + ")(?:\\s+(?:" + QW + "))?)\\b|\\d{1,3}\\s*[.):])[\\s:.)\\-–,]*", RegexOption.IGNORE_CASE)
    private val SPACES = Regex("\\s+")
    private val NOTALNUM = Regex("[^\\p{L}\\p{N}]+")
    private val BAD_MODEL = Regex("embed|tts|whisper|vision|guard|image|orpheus|audio|moderation|imagen|veo|aqa|robotics|live|transcribe|safeguard", RegexOption.IGNORE_CASE)

    fun norm(s: String): String = s.lowercase().replace(NOTALNUM, " ").trim()

    /** « Domanda 12 : … » -> « … » : le numéro de la question n'est pas un choix de réponse. */
    fun stripQ(s: String): String {
        val m = QRE.find(s) ?: return s.trim()
        val rest = s.substring(m.value.length).trim()
        return if (rest.split(SPACES).filter { it.isNotEmpty() }.size < 3) s.trim() else rest
    }

    fun parseCfg(json: String?): List<Prov> {
        val out = ArrayList<Prov>()
        try {
            val a = JSONArray(json ?: "[]")
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                val u = o.optString("url")
                val k = o.optString("key")
                val m = o.optString("model")
                if (u.isNotBlank() && k.isNotBlank() && m.isNotBlank()) out.add(Prov(u.trimEnd('/'), k, m))
            }
        } catch (_: Exception) {}
        return out
    }

    private const val SYSTEM = "Tu es un instructeur expert de l'examen italien de la patente C (categoria C) et de la CQC (trasporto merci) : code de la route et réglementation italiens et européens en vigueur. " +
        "L'utilisateur parle à voix haute, avec des mots mal transcrits : comprends le sens. " +
        "Le texte vient de la reconnaissance vocale et peut contenir des mots mal reconnus (ex. « pizza » pour « larghezza », « john » pour « di un ») : remplace mentalement chaque mot incohérent par le mot italien le plus probable dans le contexte de la patente C, mais ne modifie JAMAIS un nombre, une unité ni une négation. " +
        "Vocabulaire : « mezzo » = veicolo ; « mezzo lordo » ou « mezzo pesante » = veicolo pesante (camion). Pour toute valeur chiffrée (mètres, tonnes, km/h, heures, minutes), compare-la EXACTEMENT à la limite légale en vigueur : une valeur différente de la limite, même de peu, rend l'affirmation fausse. " +
        "Références sûres (règlement CE 561/2006) : conduite journalière 9 h, portée à 10 h au maximum 2 fois par semaine ; conduite hebdomadaire max 56 h et 90 h sur deux semaines consécutives ; pause de 45 min après 4 h 30 de conduite (ou 15 min puis 30 min, dans cet ordre) ; repos journalier régulier = 11 h consécutives, ou fractionné en deux périodes dont la première dure au moins 3 h et la seconde au moins 9 h (donc 3 h + 8 h est FAUX) ; repos journalier réduit = 9 h minimum (3 fois au plus entre deux repos hebdomadaires) ; repos hebdomadaire régulier au moins 45 h, réduit au moins 24 h (compensation avant la fin de la 3e semaine suivante). Le titulaire d'une patente C peut conduire un véhicule de catégorie C attelé d'une remorque légère (750 kg au plus). Panneau d'interdiction de transit pour masse supérieure à X t : il vise la masse effective du véhicule ; il interdit un véhicule dont la masse effective dépasse X, pas un véhicule qui est égal ou inférieur à X. Quand l'énoncé donne des chiffres (motrice, remorque, essieu, charge), compare CHAQUE chiffre à la limite en lisant exactement ce que l'énoncé demande (véhicule isolé, essieu, complexe, masse complète ou tare) et ne réponds jamais par analogie avec une autre question : si un chiffre, un véhicule ou un mot change, la réponse peut changer. Même panneau, véhicules couplés : la limite vise la masse de CHAQUE véhicule pris séparément et non la somme du complexe ; pour un autotreno (motrice + remorque), compare la motrice à X puis la remorque à X : si aucune des deux ne dépasse X, le transit n'est pas interdit (ex. X = 7 t, motrice 6 t + remorque 3 t = pas interdit, même si le total fait 9 t) ; si l'une dépasse X, il est interdit. Ne généralise PAS cette règle aux autres panneaux ni aux autres questions : le panneau de LONGUEUR vise le véhicule ou le complexe entier (longueur totale), et le panneau de masse PAR ESSIEU vise l'essieu le plus chargé, pas la masse totale ; les limites de vitesse ou de masse d'un autotreno, d'un autoarticolato ou d'un complesso se jugent d'après la règle propre à chaque question. Même panneau : la limite se compare à la masse EFFECTIVE au moment du passage (véhicule + chargement + passagers), pas à la masse à pleine charge de la carte grise ; un énoncé qui dit que l'interdiction vaut selon la masse à pleine charge « sans tenir compte de la masse au moment du transit » est FAUX. Il vise tous les véhicules (autobus compris ; « soli » merci / marchandises seulement = FAUX) ; un autocarro dont la tare dépasse X ne passe pas ; t = tonnes (masse), jamais une longueur ; c'est une interdiction de TRANSIT, pas de dépassement ; sans panneau additionnel, elle vaut en permanence (pas d'horaire inventé). Les mots absolus (mai, sempre, tutti, completamente, solo) rendent souvent l'énoncé faux, sauf règle légale stricte ; un énoncé dont les chiffres, l'ordre des périodes ou la catégorie du véhicule sont inversés par rapport à la règle est FAUX. " +
        "Termes fréquents mal reconnus : « attacchi grafica/attacco grafico » = tachigrafo / carta tachigrafica, « ci ci ci » = CQC, « a di erre » = ADR. " +
        "Un numéro placé AVANT l'énoncé (« domanda 12 », « n° 3 ») est le numéro de la question, PAS une réponse : ignore-le. " +
        "Tu ne réponds QUE vero ou falso : juge l'affirmation entendue ; s'il y a des choix de réponse (1, 2, 3 ou A, B, C), ignore-les. " +
        "Réponds uniquement par un objet JSON {\"verdetto\":\"vero\"} ou {\"verdetto\":\"falso\"}. Choisis toujours la réponse la plus probable ; n'invente jamais de chiffre."

    /** Mot à dire (« Vero », « Falso », « due »…) ou null. Appel réseau : à lancer hors du thread principal.
     *  Le 2e fournisseur est lancé en parallèle si le 1er n'a pas répondu après 5 s (ou tout de suite s'il échoue). */
    @Volatile var lastInfo: String = ""
    @Volatile private var altCache: List<String>? = null
    @Volatile private var altAt = 0L
    @Volatile private var altBusy = false

    /** Modèles Gemini de remplacement, lus dans la liste réelle du compte (jamais de nom deviné) : versions 3 et plus, stables.
     *  Ordre : 2e flash le plus récent, flash-lite le plus récent, flash le plus récent, 3e flash. */
    fun pickAlts(ids: List<String>, cur: String): List<String> {
        val re = Regex("^gemini-(\\d+(?:\\.\\d+)?)-flash(-lite)?$")
        val full = ArrayList<Pair<Double, String>>()
        val lite = ArrayList<Pair<Double, String>>()
        for (raw in ids) {
            val id = raw.removePrefix("models/")
            val m = re.find(id) ?: continue
            val v = m.groupValues[1].toDouble()
            if (v < 3.0) continue
            if (m.groupValues[2].isEmpty()) full.add(Pair(v, id)) else lite.add(Pair(v, id))
        }
        full.sortByDescending { it.first }
        lite.sortByDescending { it.first }
        val out = ArrayList<String>()
        fun add(x: Pair<Double, String>?) { if (x != null && x.second != cur && !out.contains(x.second)) out.add(x.second) }
        add(full.getOrNull(1)); add(lite.getOrNull(0)); add(full.getOrNull(0)); add(full.getOrNull(2))
        return out
    }

    fun warm(provs: List<Prov>) {
        if (provs.isEmpty() || !isGem(provs[0]) || altBusy) return
        if (altCache != null && System.currentTimeMillis() - altAt < 6 * 3600 * 1000L) return
        altBusy = true
        val p = provs[0]
        Thread {
            try {
                val c = URL(p.url + "/models").openConnection() as HttpURLConnection
                try {
                    c.connectTimeout = 8000; c.readTimeout = 8000
                    c.setRequestProperty("Authorization", "Bearer " + p.key)
                    if (c.responseCode in 200..299) {
                        val arr = JSONObject(c.inputStream.bufferedReader().use { it.readText() }).getJSONArray("data")
                        val ids = ArrayList<String>()
                        for (i in 0 until arr.length()) { ids.add(arr.getJSONObject(i).optString("id")) }
                        val alts = pickAlts(ids, p.model)
                        if (alts.isNotEmpty()) { altCache = alts; altAt = System.currentTimeMillis(); VoiceService.logEv("Gemini : modèles de remplacement : " + alts.joinToString(", ")) }
                        else VoiceService.logEv("Gemini : aucun modèle de remplacement trouvé dans la liste")
                    } else VoiceService.logEv("Gemini : liste des modèles refusée (HTTP " + c.responseCode + ")")
                } finally { try { c.disconnect() } catch (_: Exception) {} }
            } catch (e: Exception) { VoiceService.logEv("Gemini : liste des modèles indisponible : " + (e.message ?: e.javaClass.simpleName)) }
            finally { altBusy = false }
        }.start()
    }
    private fun isGem(p: Prov) = p.url.contains("generativelanguage.googleapis.com")

    private const val AUDIO_NOTE = " Tu reçois ici l'ENREGISTREMENT AUDIO de la question, en italien (la voix peut être très basse). Il n'y a AUCUNE transcription : écoute l'audio avec attention, surtout les chiffres, les durées, les unités et les négations. " +
        "Le mot « punto » dit à la fin marque la fin de la question : ignore-le. " +
        "EXCEPTION PRIORITAIRE à la règle « réponds toujours Vero ou Falso » : si l'enregistrement n'est CLAIREMENT PAS un énoncé de quiz (conversation, télévision, musique, bruit, phrase sans aucun rapport avec la conduite, le code de la route, les véhicules, les temps de conduite et de repos, les documents ou le transport), tu réponds EXACTEMENT {\"verdetto\":\"aucune\"} et rien d'autre. " +
        "Si le mot « punto » est dit à la fin, ce n'est JAMAIS du bruit : réponds Vero ou Falso. Au moindre doute, ou si un énoncé plausible est présent même mal prononcé, réponds Vero ou Falso, jamais « aucune »."
    private val SYSTEM_AUDIO = SYSTEM + AUDIO_NOTE

    class Cand(val prov: Prov, val audio: Boolean)
    @Volatile private var audioFails = 0
    @Volatile private var audioBadAt = 0L

    /** Enregistrement PCM 16 kHz mono -> WAV en base64 (pour l'envoi à Gemini). */
    private fun wavB64(pcm: ByteArray): String {
        val n = pcm.size
        val bb = java.nio.ByteBuffer.allocate(44 + n).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray()); bb.putInt(36 + n); bb.put("WAVE".toByteArray()); bb.put("fmt ".toByteArray())
        bb.putInt(16); bb.putShort(1.toShort()); bb.putShort(1.toShort()); bb.putInt(16000); bb.putInt(32000)
        bb.putShort(2.toShort()); bb.putShort(16.toShort())
        bb.put("data".toByteArray()); bb.putInt(n); bb.put(pcm)
        return android.util.Base64.encodeToString(bb.array(), android.util.Base64.NO_WRAP)
    }

    /** Réponse « Vero » / « Falso » ou null. Gemini est la seule référence (jamais une autre IA).
     *  Avec l'enregistrement de la voix (pcm), Gemini ÉCOUTE la question ; le texte de Vosk n'est qu'un indice et le secours :
     *  ordre d'essai = modèle principal (audio), modèle principal (texte), puis chaque modèle de remplacement (audio puis texte).
     *  Le suivant part tout de suite si le précédent échoue, ou en parallèle après 7 s (9 s sans audio) s'il est lent ;
     *  la réponse du premier candidat (l'audio du modèle principal) garde la priorité jusqu'à 15 s au total. */
    /** Mots de la patente C / du code de la route : si Vosk en entend un, l'audio n'est pas du bruit de voisinage, même si Gemini dit « aucune ». */
    private val DOMAIN = Regex("segnal|veicol|autocarr|autotren|autoartic|rimorch|tonnellat|patente|conducent|guidare|guida |riposo|pausa|tachigraf|cronotachigraf|velocit|autostrad|carico|massa|sorpass|precedenz|frenan|freni|trasport|merci|cabina|carta di circolazione|codice della strada|revision|assicura|pannell|sporgen", RegexOption.IGNORE_CASE)

    fun answer(provs: List<Prov>, raw: String, pcm: ByteArray? = null, sureQuestion: Boolean = false): String? {
        val text = stripQ(raw)
        if (text.isBlank() || provs.isEmpty()) return null
        val gem = isGem(provs[0])
        val chain = ArrayList<Prov>()
        chain.add(provs[0])
        if (gem) {
            val alts = altCache
            if (alts == null) { warm(provs) } else {
                for (m in alts) { chain.add(Prov(provs[0].url, provs[0].key, m)) }
            }
        } else {
            for (i in 1 until provs.size) { chain.add(provs[i]) }
        }
        for ((i, c) in chain.withIndex()) c.reasoning = if (i == 0 || gem) "medium" else "low"
        var audioB64: String? = null
        // l'audio est refusé plusieurs fois de suite (HTTP 4xx) : on l'abandonne 30 min pour ne pas ralentir, le texte suffit
        val audioBlocked = audioFails >= 3 && System.currentTimeMillis() - audioBadAt < 30 * 60 * 1000L
        if (gem && !audioBlocked && pcm != null && pcm.size >= 16000) {
            try { audioB64 = wavB64(pcm) } catch (_: Throwable) { audioB64 = null }
        }
        val cands = ArrayList<Cand>()
        for (p in chain) {
            if (audioB64 != null) { cands.add(Cand(p, true)) }
            val t = Prov(p.url, p.key, p.model)
            t.reasoning = p.reasoning
            cands.add(Cand(if (audioB64 != null) t else p, false))
        }
        val start = System.currentTimeMillis()
        val q = java.util.concurrent.LinkedBlockingQueue<Pair<Int, String?>>()
        val launchedBox = java.util.concurrent.atomic.AtomicInteger(0)
        val launch = {
            val idx = launchedBox.getAndIncrement()
            val cand = cands[idx]
            Thread {
                var res: String? = null
                try { res = one(cand.prov, text, start + 30000, if (cand.audio) audioB64 else null) } catch (_: Throwable) { res = null }
                q.put(Pair(idx, res))
            }.start()
        }
        launch()
        if (!gem) {
            while (launchedBox.get() < cands.size) { launch() }
        }
        val stagger = if (audioB64 != null) 7000L else 9000L
        var nextHedge = start + stagger
        val end = start + 35000
        var deadline = end
        var backup: String? = null
        var primaryDone = false
        var settled = 0
        val info = StringBuilder()
        try {
            while (settled < cands.size) {
                val now = System.currentTimeMillis()
                if (now >= deadline) break
                var wait = deadline - now
                if (launchedBox.get() < cands.size) {
                    if (now >= nextHedge) { launch(); nextHedge = now + stagger; continue }
                    wait = minOf(wait, nextHedge - now)
                }
                val r = q.poll(wait, TimeUnit.MILLISECONDS) ?: continue
                settled++
                val i = r.first
                var v = r.second
                val c = cands[i]
                // « aucune » (pas une question) n'est accepté que si tu n'as pas dit « punto » et que Vosk n'entend aucun mot de la patente ; sinon le texte répond
                var ignoredAudio = false
                if (v == "Aucune" && (sureQuestion || DOMAIN.containsMatchIn(raw))) { v = null; ignoredAudio = true }
                if (c.audio) {
                    if (v != null || ignoredAudio) { audioFails = 0 }
                    else if (c.prov.err.startsWith("HTTP 4") && !c.prov.err.startsWith("HTTP 429")) { audioFails++; audioBadAt = System.currentTimeMillis() }
                }
                info.append(c.prov.model).append(if (c.audio) " (audio) " else " (texte) ").append((System.currentTimeMillis() - start) / 100 / 10.0).append("s=").append(v ?: (if (ignoredAudio) "aucune écartée (question probable)" else ("échec : " + c.prov.err))).append("  ")
                if (i == 0) {
                    if (v != null) return v
                    primaryDone = true
                    if (backup != null) return backup
                } else if (v != null) {
                    if (primaryDone) return v
                    if (backup == null) { backup = v; deadline = minOf(end, maxOf(System.currentTimeMillis(), start + 15000)) }
                }
                if (v == null && launchedBox.get() < cands.size && settled >= launchedBox.get()) { launch(); nextHedge = System.currentTimeMillis() + stagger }   // un candidat a échoué : le suivant part tout de suite
            }
            return backup
        } finally { lastInfo = info.toString().trim() }
    }

    private fun forced(n: Int): String =
        "Tu es un instructeur expert de la patente C italienne (CQC, trasporto merci). La question suivante est un QCM avec exactement " + n +
        " réponses numérotées (ou lettrées A, B, C… = 1, 2, 3…). Le texte vient de la reconnaissance vocale : corrige mentalement les mots mal reconnus, mais ne change aucun nombre. " +
        "Choisis la bonne réponse selon le code de la route italien et le règlement européen en vigueur. Réponds UNIQUEMENT par {\"verdetto\":\"N\"} où N est le numéro (1 à " + n + "). Jamais vero ni falso."

    private val LSEQ = listOf(setOf("a"), setOf("b", "bi"), setOf("c", "ci"), setOf("d", "di"), setOf("e"))
    private val NSEQ = listOf(setOf("1", "uno"), setOf("2", "due"), setOf("3", "tre"), setOf("4", "quattro"), setOf("5", "cinque"))

    /** Nombre de choix reconnus dans la question (0 = ce n'est pas un QCM). Lettres : au moins 2 ; numéros : au moins 3, dans l'ordre. */
    fun mcqCount(raw: String): Int {
        val t = norm(raw).split(" ")
        fun count(seq: List<Set<String>>): Int {
            var pos = -1
            var n = 0
            for (s in seq) {
                var found = -1
                for (i in pos + 2 until t.size) if (t[i] in s) { found = i; break }
                if (found < 0) break
                pos = found; n++
            }
            return n
        }
        val l = count(LSEQ)
        if (l >= 2) return l
        val n = count(NSEQ)
        return if (n >= 3) n else 0
    }

    private val DANGL = setOf("di", "del", "dello", "della", "dei", "degli", "delle", "il", "lo", "la", "le", "i", "gli", "un", "una", "uno", "e", "o", "ma", "che", "ci", "a", "ad", "da", "in", "con", "per", "su", "tra", "fra", "n", "art", "secondo", "come", "quando", "se", "non", "è", "al", "alla", "nel", "nella", "sul", "sulla")
    /** Phrase manifestement inachevée (trop courte ou finie sur un mot de liaison) : on n'y répond pas. */
    fun fragment(raw: String): Boolean {
        val t = norm(raw).split(" ").filter { it.isNotEmpty() }
        return t.size < 4 || t.last() in DANGL
    }

    private val PUNTO = Regex("[\\s,.;:!?-]*\\bpunto[\\s.!?]*$", RegexOption.IGNORE_CASE)
    /** « punto » en fin de phrase = la question est finie : on répond tout de suite. */
    // Vosk entend souvent « conto » / « contro » pour « punto » (journal du 21/12, 5 fois) : compté comme « punto » seulement en toute fin,
    // et jamais après tener / tenere / rendere / une préposition (« senza tener conto », « il conto », « contro » après « a »…)
    private val PUNTO2 = Regex("(?<!\\b(?:tener|tenere|tenuto|rendere|rende|il|al|sul|del|per|a|di|in|su|da|con|non|e)\\s)\\b(?:conto|contro)[\\s.!?]*$", RegexOption.IGNORE_CASE)
    fun endsPunto(raw: String): Boolean = PUNTO.containsMatchIn(raw.trim())
    /** Finit par « conto/contro » (probablement « punto » mal entendu) : jamais une fin immédiate, seulement une attente plus courte. */
    fun endsLikePunto(raw: String): Boolean = PUNTO2.containsMatchIn(raw.trim())
    fun stripPunto(raw: String): String = raw.trim().let { PUNTO2.replace(PUNTO.replace(it, "").trim(), "").trim() }

    /** Pause tolérée (ms) avant de considérer la question finie (sans « punto »), d'après ce qui a déjà été entendu. */
    fun graceFor(raw: String): Long {
        if (endsPunto(raw)) return 0
        if (endsLikePunto(raw)) return 2500      // 2,5 s de silence après « conto/contro » : sinon c'est un mot de la question
        if (fragment(raw)) return 6500
        if (Regex("vero o falso$|vero falso$|vera o falsa$").containsMatchIn(norm(raw))) return 1200
        return 6000      // sans « punto » entendu : on laisse le temps de lire / réfléchir (Gemini entend le « punto » dans l'audio)
    }

    /** Style de réponse d'après la question : « l » = choix A B C D (on répond une lettre), « n » = choix 1 2 3 (on répond un numéro). */
    fun style(raw: String): String {
        val t = norm(raw).split(" ")
        fun seqAt(sets: List<Set<String>>): Boolean {
            var pos = -1
            for (s in sets) {
                var found = -1
                for (i in pos + 2 until t.size) if (t[i] in s) { found = i; break }
                if (found < 0) return false
                pos = found
            }
            return true
        }
        val letters = listOf(setOf("a"), setOf("b", "bi"), setOf("c", "ci"))
        val nums = listOf(setOf("1", "uno"), setOf("2", "due"), setOf("3", "tre"))
        return if (seqAt(letters)) "l" else "n"
    }
    val LETW = arrayOf("a", "bi", "ci", "di", "e", "effe", "gi", "acca")

    /** Un fournisseur : au besoin on retire « reasoning_effort » (400) puis on cherche un modèle disponible (404 / 400). */
    private fun one(p: Prov, text: String, until: Long, audioB64: String?): String? {
        var prov = p
        var eff = true
        var retries = 0
        p.err = ""
        var attempt = 0
        while (attempt < 3) {
            val r = try { post(prov, text, eff, if (audioB64 != null) SYSTEM_AUDIO else SYSTEM, audioB64) } catch (e: Exception) {
                // coupure internet (même brève) : on réessaie toutes les secondes jusqu'au plafond, la question n'est pas perdue
                p.err = (e.javaClass.simpleName + " " + (e.message ?: "")).take(60)
                if (System.currentTimeMillis() + 1200 < until) { try { Thread.sleep(1000) } catch (_: Exception) {}; continue }
                return null
            }
            if (r.first in 200..299) {
                val v = verdict(contentOf(r.second))
                if (v == "Aucune" && audioB64 != null) return "Aucune"      // l'audio n'est pas une question : answer() décide (journal du 22/12 : « aucune » était jeté comme réponse inexploitable)
                if (v != "Vero" && v != "Falso") p.err = "réponse inexploitable : " + contentOf(r.second).take(40)
                return if (v == "Vero" || v == "Falso") v else null      // uniquement Vero / Falso
            }
            p.err = "HTTP " + r.first + " " + r.second.take(80).replace("\n", " ")
            if (r.first in 500..599 && retries < 1 && System.currentTimeMillis() + 2500 < until) { retries++; try { Thread.sleep(1200) } catch (_: Exception) {}; continue }      // serveur surchargé : on retente
            if (r.first == 400 && eff) { eff = false; attempt++; continue }
            if (audioB64 != null && (r.first == 400 || r.first == 404)) return null      // le modèle n'accepte pas l'audio : on passe au texte
            if (r.first == 404 || r.first == 400) {
                val m = heal(prov)
                if (m != null && m != prov.model) { prov = Prov(prov.url, prov.key, m); attempt++; continue }
            }
            return null
        }
        return null
    }

    private fun userMessage(user: String, audioB64: String?): JSONObject {
        val m = JSONObject().put("role", "user")
        if (audioB64 == null) { m.put("content", user.take(4000)); return m }
        val parts = JSONArray()
        parts.put(JSONObject().put("type", "text").put("text", "Voici l'enregistrement de la question (en italien). Écoute-le et réponds Vero ou Falso (ou aucune si ce n'est clairement pas une question de quiz)."))
        parts.put(JSONObject().put("type", "input_audio").put("input_audio", JSONObject().put("data", audioB64).put("format", "wav")))
        m.put("content", parts)
        return m
    }

    private fun post(p: Prov, user: String, eff: Boolean, sys: String = SYSTEM, audioB64: String? = null): Pair<Int, String> {
        val c = URL(p.url + "/chat/completions").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 8000
            c.readTimeout = 16000
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("Authorization", "Bearer " + p.key)
            val msgs = JSONArray()
                .put(JSONObject().put("role", "system").put("content", sys))
                .put(userMessage(user, audioB64))
            val body = JSONObject().put("model", p.model).put("temperature", 0).put("max_tokens", 1024).put("messages", msgs)
            if (eff) body.put("reasoning_effort", p.reasoning)
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val st = if (code in 200..299) c.inputStream else c.errorStream
            val txt = st?.bufferedReader()?.use { it.readText() } ?: ""
            return Pair(code, txt)
        } finally {
            try { c.disconnect() } catch (_: Exception) {}
        }
    }

    private fun contentOf(body: String): String =
        try {
            JSONObject(body).getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content", "")
        } catch (_: Exception) { "" }

    /** Cherche un modèle texte disponible quand celui configuré n'existe plus. */
    private fun heal(p: Prov): String? {
        try {
            val c = URL(p.url + "/models").openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 8000
                c.readTimeout = 16000
                c.setRequestProperty("Authorization", "Bearer " + p.key)
                if (c.responseCode !in 200..299) return null
                val txt = c.inputStream.bufferedReader().use { it.readText() }
                val arr = JSONObject(txt).getJSONArray("data")
                val ids = ArrayList<String>()
                for (i in 0 until arr.length()) {
                    val id = arr.getJSONObject(i).optString("id").removePrefix("models/")
                    if (id.isNotBlank() && !BAD_MODEL.containsMatchIn(id)) ids.add(id)
                }
                val prefer = listOf("flash-latest", "versatile", "70b", "flash", "instant", "8b")
                for (k in prefer) {
                    val f = ids.firstOrNull { it.contains(k, ignoreCase = true) && !it.contains("lite", ignoreCase = true) }
                    if (f != null) return f
                }
                return ids.firstOrNull()
            } finally {
                try { c.disconnect() } catch (_: Exception) {}
            }
        } catch (_: Exception) { }
        return null
    }

    /** Verdict brut du modèle -> mot à prononcer, ou null. */
    private val UNCLEAR = Regex("non (è|e) chiar|non chiara|frase completa|fornisci|specifica a cui|non (ho|riesco|posso)|impossibile (rispondere|determinare)|domanda incompleta|testo incompleto|troppo (breve|vago)", RegexOption.IGNORE_CASE)
    fun verdict(content: String): String? {
        val ri = Regex("\"risposta\"\\s*:\\s*\"([^\"]*)").find(content)
        if (ri != null && UNCLEAR.containsMatchIn(ri.groupValues[1])) return null
        var r = content.trim()
        val m = Regex("\"verdetto\"\\s*:\\s*\"?([^\",}\\s]+)").find(r)
        if (m != null) r = m.groupValues[1]
        r = r.lowercase().replace(Regex("[.!\"'`«»]"), "").trim()
        r = r.replace(Regex("^(risposta|answer|opzione|scelta|n°|numero)\\s*"), "")
        if (r in setOf("aucune", "nessuna", "none")) return "Aucune"      // audio qui n'est pas une question : ignoré en silence
        if (r in setOf("vero", "true", "v", "si", "sì", "yes", "corretto", "esatto")) return "Vero"
        if (r in setOf("falso", "false", "f", "no", "errato", "sbagliato")) return "Falso"
        var k = -1
        if (Regex("^[1-8]$").matches(r)) k = r.toInt() - 1
        else if (Regex("^[a-f]$").matches(r)) k = "abcdef".indexOf(r)
        else if (NWORD.containsKey(r)) k = NWORD[r]!! - 1
        return if (k in 0 until NUM.size) NUM[k] else null
    }
}
