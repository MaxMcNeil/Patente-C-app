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
        "Références sûres (règlement CE 561/2006) : conduite journalière 9 h, portée à 10 h au maximum 2 fois par semaine ; conduite hebdomadaire max 56 h et 90 h sur deux semaines consécutives ; pause de 45 min après 4 h 30 de conduite (ou 15 min puis 30 min, dans cet ordre) ; repos journalier régulier = 11 h consécutives, ou fractionné en deux périodes dont la première dure au moins 3 h et la seconde au moins 9 h (donc 3 h + 8 h est FAUX) ; repos journalier réduit = 9 h minimum (3 fois au plus entre deux repos hebdomadaires) ; repos hebdomadaire régulier au moins 45 h, réduit au moins 24 h (compensation avant la fin de la 3e semaine suivante). Le titulaire d'une patente C peut conduire un véhicule de catégorie C attelé d'une remorque légère (750 kg au plus). Les mots absolus (mai, sempre, tutti, completamente, solo) rendent souvent l'énoncé faux, sauf règle légale stricte ; un énoncé dont les chiffres, l'ordre des périodes ou la catégorie du véhicule sont inversés par rapport à la règle est FAUX. " +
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

    /** Réponse « Vero » / « Falso » ou null. Gemini est la seule référence : en cas d'échec (quota, surcharge, lenteur) on passe
     *  à un AUTRE modèle Gemini (jamais à une autre IA). Le modèle suivant démarre tout de suite si le précédent échoue,
     *  ou en parallèle après 9 s s'il est trop lent ; le modèle principal garde la priorité jusqu'à 15 s au total. */
    fun answer(provs: List<Prov>, raw: String): String? {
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
        val start = System.currentTimeMillis()
        val q = java.util.concurrent.LinkedBlockingQueue<Pair<Int, String?>>()
        val launchedBox = java.util.concurrent.atomic.AtomicInteger(0)
        val launch = {
            val idx = launchedBox.getAndIncrement()
            val prov = chain[idx]
            Thread {
                var res: String? = null
                try { res = one(prov, text, start + 30000) } catch (_: Exception) { res = null }
                q.put(Pair(idx, res))
            }.start()
        }
        launch()
        if (!gem) {
            while (launchedBox.get() < chain.size) { launch() }
        }
        val stagger = 9000L
        var nextHedge = start + stagger
        val end = start + 35000
        var deadline = end
        var backup: String? = null
        var primaryDone = false
        var settled = 0
        val info = StringBuilder()
        try {
            while (settled < chain.size) {
                val now = System.currentTimeMillis()
                if (now >= deadline) break
                var wait = deadline - now
                if (launchedBox.get() < chain.size) {
                    if (now >= nextHedge) { launch(); nextHedge = now + stagger; continue }
                    wait = minOf(wait, nextHedge - now)
                }
                val r = q.poll(wait, TimeUnit.MILLISECONDS) ?: continue
                settled++
                val i = r.first
                val v = r.second
                info.append(chain[i].model).append(' ').append((System.currentTimeMillis() - start) / 100 / 10.0).append("s=").append(v ?: ("échec : " + chain[i].err)).append("  ")
                if (i == 0) {
                    if (v != null) return v
                    primaryDone = true
                    if (backup != null) return backup
                } else if (v != null) {
                    if (primaryDone) return v
                    if (backup == null) { backup = v; deadline = minOf(end, maxOf(System.currentTimeMillis(), start + 15000)) }
                }
                if (v == null && launchedBox.get() < chain.size && settled >= launchedBox.get()) { launch(); nextHedge = System.currentTimeMillis() + stagger }   // un modèle a échoué : le suivant part tout de suite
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
    fun endsPunto(raw: String): Boolean = PUNTO.containsMatchIn(raw.trim())
    fun stripPunto(raw: String): String = PUNTO.replace(raw.trim(), "").trim()

    /** Pause tolérée (ms) avant de considérer la question finie (sans « punto »), d'après ce qui a déjà été entendu. */
    fun graceFor(raw: String): Long {
        if (endsPunto(raw)) return 0
        if (fragment(raw)) return 6500
        if (Regex("vero o falso$|vero falso$|vera o falsa$").containsMatchIn(norm(raw))) return 1200
        return 3000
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
    private fun one(p: Prov, text: String, until: Long): String? {
        var prov = p
        var eff = true
        var retries = 0
        p.err = ""
        var attempt = 0
        while (attempt < 3) {
            val r = try { post(prov, text, eff) } catch (e: Exception) {
                // coupure internet (même brève) : on réessaie toutes les secondes jusqu'au plafond, la question n'est pas perdue
                p.err = (e.javaClass.simpleName + " " + (e.message ?: "")).take(60)
                if (System.currentTimeMillis() + 1200 < until) { try { Thread.sleep(1000) } catch (_: Exception) {}; continue }
                return null
            }
            if (r.first in 200..299) {
                val v = verdict(contentOf(r.second))
                if (v != "Vero" && v != "Falso") p.err = "réponse inexploitable : " + contentOf(r.second).take(40)
                return if (v == "Vero" || v == "Falso") v else null      // uniquement Vero / Falso
            }
            p.err = "HTTP " + r.first + " " + r.second.take(80).replace("\n", " ")
            if (r.first in 500..599 && retries < 1 && System.currentTimeMillis() + 2500 < until) { retries++; try { Thread.sleep(1200) } catch (_: Exception) {}; continue }      // serveur surchargé : on retente
            if (r.first == 400 && eff) { eff = false; attempt++; continue }
            if (r.first == 404 || r.first == 400) {
                val m = heal(prov)
                if (m != null && m != prov.model) { prov = Prov(prov.url, prov.key, m); attempt++; continue }
            }
            return null
        }
        return null
    }

    private fun post(p: Prov, user: String, eff: Boolean, sys: String = SYSTEM): Pair<Int, String> {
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
                .put(JSONObject().put("role", "user").put("content", user.take(4000)))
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
        if (r in setOf("vero", "true", "v", "si", "sì", "yes", "corretto", "esatto")) return "Vero"
        if (r in setOf("falso", "false", "f", "no", "errato", "sbagliato")) return "Falso"
        var k = -1
        if (Regex("^[1-8]$").matches(r)) k = r.toInt() - 1
        else if (Regex("^[a-f]$").matches(r)) k = "abcdef".indexOf(r)
        else if (NWORD.containsKey(r)) k = NWORD[r]!! - 1
        return if (k in 0 until NUM.size) NUM[k] else null
    }
}
