/* Aide d'une IA gratuite POUR COMPRENDRE LA QUESTION, jamais pour y répondre.
   - Seule ta question part chez le fournisseur (Google, Groq…). Ta base de connaissances ne sort jamais du téléphone.
   - L'IA reformule dans la langue du cours ; ses reformulations sont REFUSÉES si elles changent un chiffre ou une négation.
   - La réponse est toujours trouvée et vérifiée par engine.js dans tes sources, citation à l'appui. */
(function (root) {
  "use strict";
  const E = () => (typeof module !== "undefined" && module.exports ? require("./engine.js") : root.Engine);

  const PRESETS = {
    gemini: { label: "Google AI Studio (Gemini)", url: "https://generativelanguage.googleapis.com/v1beta/openai", model: "gemini-flash-latest" },
    groq: { label: "Groq", url: "https://api.groq.com/openai/v1", model: "llama-3.3-70b-versatile" }
  };
  const Ia = { PRESETS, cfg: null, cfg2: null, cache: new Map(), last: "" };

  /* adresses connues : on remet la bonne, quoi qu'il y ait dans le champ (faute de frappe, ancienne valeur, « /chat/completions » en trop…) */
  const fixUrl = u => {
    u = String(u || "").trim();
    if (/generativelanguage\.googleapis\.com/i.test(u)) return PRESETS.gemini.url;
    if (/api\.groq\.com/i.test(u)) return PRESETS.groq.url;
    return u.replace(/\/chat\/completions\/?$/i, "");
  };
  const okCfg = c => (c && c.key && c.url && c.model ? Object.assign({}, c, { url: fixUrl(c.url), key: String(c.key).trim(), model: String(c.model).trim() }) : null);
  /* c = fournisseur principal, c2 = secours (facultatif) : on passe au secours si le principal échoue (quota, panne, délai) */
  Ia.configure = (c, c2) => { Ia.cfg = okCfg(c); Ia.cfg2 = okCfg(c2); if (!Ia.cfg && Ia.cfg2) { Ia.cfg = Ia.cfg2; Ia.cfg2 = null; } try { Ia.warm && Ia.warm(); } catch (e) {} };
  Ia.ready = () => !!Ia.cfg;

  const LANGNAME = { it: "italien", fr: "français", en: "anglais", ar: "arabe" };
  const systemPrompt = (lang, subject) => `Tu aides une application de révision (${subject || "examen"}). Tu ne réponds JAMAIS à la question.
Tu transformes la phrase dite à voix haute (souvent mal transcrite, familière, avec des mots à elle) en formulations claires, écrites en ${LANGNAME[lang] || "italien"}, avec le vocabulaire probable d'un cours ou d'un texte officiel.
Règles absolues : garde EXACTEMENT les mêmes chiffres, unités, comparaisons (plus de, moins de, au moins) et la même négation ou absence de négation. N'ajoute aucun fait. N'invente rien.
Réponds uniquement par un objet JSON :
{"genre":"affirmation"|"qcm"|"autre",
 "reformulations":["…","…"],            // 1 à 3 phrases déclaratives (pour une question, reformule-la en question claire)
 "qcm":{"question":"…","options":["…","…","…"]}   // seulement si la phrase contient des choix A, B, C : un texte par option, dans l'ordre, sans la lettre
}`;

  /* ---------- contrôle d'une reformulation (pur, testé) ---------- */
  const sameSet = (a, b) => a.length === b.length && a.every(x => b.includes(x));
  Ia.guard = function (original, rewrite) {
    const Eng = E();
    if (typeof rewrite !== "string" || rewrite.trim().length < 6 || rewrite.length > 400) return false;
    if (!sameSet(Eng.numsOf(original), Eng.numsOf(rewrite))) return false;   // un chiffre ajouté, perdu ou modifié
    if (Eng.hasNeg(original) !== Eng.hasNeg(rewrite)) return false;           // une négation ajoutée ou perdue
    return true;
  };

  /* QCM : même nombre d'options, mêmes chiffres dans chaque option, texte non vide */
  Ia.guardMcq = function (original, parsed, q) {
    const Eng = E();
    if (!q || !Array.isArray(q.options) || q.options.length < 2 || q.options.length > 6) return false;
    if (!q.options.every(o => typeof o === "string" && o.trim())) return false;
    if (!Ia.guard(original, String(q.question || "") + " " + q.options.join(" "))) return false; // chiffres/négations globaux
    if (parsed && parsed.opts.length === q.options.length)
      return parsed.opts.every((o, i) => sameSet(Eng.numsOf(o), Eng.numsOf(q.options[i])));
    return true;
  };

  const parseJson = txt => {
    const m = String(txt || "").replace(/```json|```/g, "").match(/\{[\s\S]*\}/);
    if (!m) return null;
    try { return JSON.parse(m[0]); } catch (e) { return null; }
  };

  const base = c => c.url.replace(/\/$/, "");
  const isGemC = c => !!c && /generativelanguage\.googleapis\.com/.test(c.url || "");
  /* Modèles Gemini de remplacement : lus dans la liste réelle du compte (jamais de nom deviné). Version 3 ou plus, stables
     (pas de preview, image, tts, live). Ordre : 2e flash le plus récent, flash-lite le plus récent, flash le plus récent, 3e flash. */
  Ia.pickAlts = function (ids, cur) {
    const full = [], lite = [];
    for (let id of ids) {
      id = String(id || "").replace(/^models\//, "");
      const m = id.match(/^gemini-(\d+(?:\.\d+)?)-flash(-lite)?$/);
      if (!m || parseFloat(m[1]) < 3) continue;
      (m[2] ? lite : full).push([parseFloat(m[1]), id]);
    }
    full.sort((a, b) => b[0] - a[0]); lite.sort((a, b) => b[0] - a[0]);
    const out = [];
    const add = (x) => { if (x && x[1] !== cur && !out.includes(x[1])) out.push(x[1]); };
    add(full[1]); add(lite[0]); add(full[0]); add(full[2]);
    return out;
  };
  Ia.warm = async function () {
    const c = Ia.cfg;
    if (!isGemC(c) || Ia._warming || (Ia._alts && Date.now() - Ia._altAt < 6 * 3600 * 1000)) return;
    Ia._warming = true;
    try {
      const ctrl = new AbortController(), tm = setTimeout(() => ctrl.abort(), 8000);
      const r = await fetch(base(c) + "/models", { headers: { Authorization: "Bearer " + c.key }, signal: ctrl.signal });
      clearTimeout(tm);
      if (r.ok) { const d = await r.json(); const alts = Ia.pickAlts((d.data || []).map(x => x.id), c.model); if (alts.length) { Ia._alts = alts; Ia._altAt = Date.now(); } }
    } catch (e) {} finally { Ia._warming = false; }
  };
  /* ---------- choix automatique du modèle ----------
     L'appli lit la liste des modèles que TA clé peut utiliser, ne garde que les modèles de texte, les classe
     (le plus récent et rapide d'abord) et les essaie l'un après l'autre. Le modèle qui marche est retenu. */
  const NOT_TEXT = /tts|orpheus|playai|canopy|image|imagen|live|embed|audio|vision|guard|safeguard|whisper|veo|aqa|robotics|computer-use|compound|moderation|translate/i;
  const TEXTY = /gemini|gemma|llama|gpt|qwen|mistral|deepseek|kimi|grok/i;
  const ver = id => { const m = id.match(/gemini-(\d+(?:\.\d+)?)-flash$/); return m ? parseFloat(m[1]) : -1; };
  const MAX_TRIES = 5;

  function rank(ids, hint) {
    ids = ids.filter(i => !NOT_TEXT.test(i) && TEXTY.test(i));
    const out = [], add = i => { if (i && !out.includes(i)) out.push(i); };
    if (hint && ids.includes(hint)) add(hint);
    ids.filter(i => /^gemini-flash-latest$/.test(i)).forEach(add);
    ids.filter(i => ver(i) > 0).sort((x, y) => ver(y) - ver(x)).forEach(add);
    for (const re of [/^llama-3\.3-70b/, /^llama-3\.1-8b/, /^openai\/gpt-oss-20b$/, /^openai\/gpt-oss-120b$/, /^qwen\//, /^gemini-.*flash/, /^gemma/, /^llama/, /^gemini/])
      ids.filter(i => re.test(i)).forEach(add);
    ids.forEach(add);
    return out;
  }
  Ia.rank = rank;

  async function listModels(c, signal) {
    const r = await fetch(base(c) + "/models", { headers: { Authorization: "Bearer " + c.key }, signal });
    if (!r.ok) return [];
    return ((await r.json()).data || []).map(x => String(x.id || "").replace(/^models\//, "")).filter(Boolean);
  }

  /* erreurs où changer de modèle peut aider (jamais pour une clé refusée : 401) */
  const modelProblem = (status, raw) =>
    status === 404 || status === 410 || status === 408 || status === 502 || status === 429 || status === 403 || status === 500 || status === 503 ||
    (status === 400 && /model/i.test(raw) && !/response_format|json_object|json mode/i.test(raw));

  async function call(c, body, signal) {
    /* chaque essai a son propre délai (9 s) : un modèle lent est sauté au lieu de bloquer tous les suivants */
    const send = async () => {
      const c2 = new AbortController(), tm = setTimeout(() => c2.abort(), 9000), fwd = () => c2.abort();
      if (signal) signal.addEventListener("abort", fwd);
      try {
        return await fetch(base(c) + "/chat/completions", {
          method: "POST", signal: c2.signal,
          headers: { "Content-Type": "application/json", Authorization: "Bearer " + c.key },
          body: JSON.stringify(body)
        });
      } catch (e) {
        if (signal && signal.aborted) throw e;                              // délai global dépassé : on s'arrête
        return { ok: false, status: 408, text: async () => "délai dépassé (" + body.model + ")" };
      } finally { clearTimeout(tm); if (signal) signal.removeEventListener("abort", fwd); }
    };
    const start = body.model, tried = [start];
    let r = await send(), raw = null;
    for (let n = 1; ; n++) {
      if (r.ok) {
        if (body.model !== start) { c.model = body.model; if (Ia.onHeal) try { Ia.onHeal(c, body.model, start); } catch (e) {} }
        return r.json();
      }
      if (raw === null) { try { raw = typeof r.text === "function" ? await r.text() : JSON.stringify(await r.json()); } catch (e) { raw = ""; } }
      let next = null;
      if (n < MAX_TRIES && !c.noHeal && modelProblem(r.status, raw)) {
        if (!c._ranked) c._ranked = rank(await listModels(c, signal).catch(() => []), (String(raw).match(/use models\/([\w.\-]+)/i) || [])[1]);
        next = c._ranked.find(i => !tried.includes(i)) || null;
      }
      if (!next) break;
      tried.push(next); body.model = next; r = await send(); raw = null;
    }
    let m = "";
    try { const j = JSON.parse(raw); m = (j.error && j.error.message) || (Array.isArray(j) && j[0] && j[0].error && j[0].error.message) || ""; } catch (e) {}
    if (!m && raw) m = String(raw).replace(/\s+/g, " ").slice(0, 120);
    const err = new Error(r.status + (m ? " " + m.slice(0, 160) : "") + " [" + base(c).replace(/^https?:\/\//, "").slice(0, 60) + " / " + tried.join(" → ") + "]");
    err.status = r.status; throw err;
  }

  async function attempt(c, text, o) {
    const ctrl = new AbortController(), timer = setTimeout(() => ctrl.abort(), o.timeout || 30000);
    try {
      const body = {
        model: c.model, temperature: 0, max_tokens: 700,
        messages: [{ role: "system", content: systemPrompt(o.lang, o.subject) }, { role: "user", content: text }],
        response_format: { type: "json_object" }
      };
      let data;
      try { data = await call(c, body, ctrl.signal); }
      catch (e) { if (e.status !== 400) throw e; delete body.response_format; data = await call(c, body, ctrl.signal); }
      const j = parseJson(data.choices && data.choices[0] && data.choices[0].message && data.choices[0].message.content);
      if (!j) throw new Error("réponse illisible");
      return j;
    } finally { clearTimeout(timer); }
  }

  /* -> { variants: [textes à essayer après l'original], kind, qcm, via } ou null (jamais d'exception) */
  Ia.understand = async function (text, o = {}) {
    if (!Ia.ready()) return null;
    const key = (o.lang || "") + "|" + text;
    if (Ia.cache.has(key)) return Ia.cache.get(key);
    const errs = []; let j = null, used = null;
    for (const c of [Ia.cfg, Ia.cfg2].filter(Boolean)) {
      try { j = await attempt(c, text, o); used = c; break; }
      catch (e) { errs.push((c.label || c.model) + " : " + (e.name === "AbortError" ? "délai dépassé" : e.message)); }
    }
    if (!j) { Ia.last = errs.join(" ; "); return null; }
    const out = { variants: [], kind: j.genre || "autre", rejected: 0, via: used.label || used.model };
    for (const r of (Array.isArray(j.reformulations) ? j.reformulations : []).slice(0, 3)) {
      if (Ia.guard(text, r)) out.variants.push(r.trim()); else out.rejected++;
    }
    const Eng = E();
    if (j.qcm && Ia.guardMcq(text, Eng.parseMcq(text), j.qcm)) {
      const L = "ABCDEF";
      out.variants.push(String(j.qcm.question || "").trim() + " " + j.qcm.options.map((x, i) => L[i] + " " + x.trim()).join(" "));
    } else if (j.qcm) out.rejected++;
    Ia.cache.set(key, out);
    Ia.last = errs.length ? "secours utilisé (" + errs[0] + ")" : "";
    return out;
  };


  /* ---------- l'IA LIT les passages de ta base et répond ; sa réponse est vérifiée avant d'être acceptée ----------
     Elle doit citer mot pour mot une phrase d'un passage ; chiffres et négations sont recontrôlés ici, pas par elle. */
  const answerPrompt = (lang, subject) => `Tu aides une application de révision (${subject || "examen"}). Tu réponds UNIQUEMENT à partir des passages numérotés fournis, jamais avec tes connaissances.
L'utilisateur donne soit une affirmation (réponse "vero" ou "falso"), soit un QCM avec des choix A, B, C (réponse = la lettre).
Si les passages ne permettent pas de trancher, s'ils se contredisent, ou si la phrase n'est ni une affirmation ni un QCM : réponds "incerto".
Réponds uniquement par un objet JSON : {"reponse":"vero"|"falso"|"A"|"B"|"C"|"D"|"E"|"F"|"incerto","passage":<numéro>,"citation":"phrase copiée MOT POUR MOT du passage"}
La citation doit exister telle quelle dans le passage. Langue des passages : ${LANGNAME[lang] || "italien"}.`;

  const overlap = (a, b) => { const B = new Set(b); const A = a.filter(x => x); return A.length ? A.filter(x => B.has(x)).length / A.length : 0; };

  /* -> { verdict: "yes"|"no"|indice|"unsure", p, quote } ou null si la réponse est refusée */
  Ia.checkAnswer = function (stmt, mcq, j, passages) {
    const Eng = E();
    if (!j || typeof j.reponse !== "string") return null;
    const r = j.reponse.trim().toLowerCase();
    if (r === "incerto" || r === "") return { verdict: "unsure" };
    const ps = passages[(parseInt(j.passage, 10) || 0) - 1];
    if (!ps || typeof j.citation !== "string") return null;
    const qn = Eng.norm(j.citation);
    if (qn.length < 15 || !Eng.norm(ps.text).includes(qn)) return null;           // citation inventée ou approximative
    const qt = Eng.toks(j.citation);
    if (mcq) {
      const i = "abcdef".indexOf(r);
      if (r.length !== 1 || i < 0 || i >= mcq.opts.length) return null;
      const o = mcq.opts[i];
      const ot = Eng.toks(o);
      if (!sameSet(Eng.numsOf(o), Eng.numsOf(j.citation).filter(n => Eng.numsOf(o).includes(n)))) return null; // chiffres de l'option absents de la citation
      if (overlap(ot, qt) < 0.5) return null;                                      // la citation ne parle pas de l'option choisie
      return { verdict: i, p: ps.p, quote: j.citation };
    }
    const yes = /^(vero|vrai|true|v)$/.test(r), no = /^(falso|faux|false|f)$/.test(r);
    if (!yes && !no) return null;
    if (overlap(Eng.toks(stmt), qt) < 0.5) return null;                            // la citation ne concerne pas l'affirmation
    if (yes) {
      const sn = Eng.numsOf(stmt), cn = Eng.numsOf(j.citation);
      if (sn.some(n => !cn.includes(n))) return null;                              // « vero » avec un chiffre absent de la citation
      if (Eng.hasNeg(stmt) !== Eng.hasNeg(j.citation)) return null;               // « vero » alors que la négation diffère
    }
    return { verdict: yes ? "yes" : "no", p: ps.p, quote: j.citation };
  };

  /* passages = [{ text, p }] ; mcq = résultat de parseMcq ou null -> résultat vérifié ou null (jamais d'exception) */
  Ia.answer = async function (text, passages, mcq, o = {}) {
    if (!Ia.ready() || !passages.length) return null;
    const Eng = E(), stmt = mcq ? mcq.q : Eng.stmtOf(text);
    const user = "Phrase de l'utilisateur : " + text + "\n\nPassages :\n" + passages.map((x, i) => (i + 1) + ". " + x.text.slice(0, 700)).join("\n");
    const errs = [];
    for (const c of [Ia.cfg, Ia.cfg2].filter(Boolean)) {
      const ctrl = new AbortController(), timer = setTimeout(() => ctrl.abort(), o.timeout || 30000);
      try {
        const body = { model: c.model, temperature: 0, max_tokens: 700,
          messages: [{ role: "system", content: answerPrompt(o.lang, o.subject) }, { role: "user", content: user }],
          response_format: { type: "json_object" } };
        let data;
        try { data = await call(c, body, ctrl.signal); }
        catch (e) { if (e.status !== 400) throw e; delete body.response_format; data = await call(c, body, ctrl.signal); }
        const j = parseJson(data.choices && data.choices[0] && data.choices[0].message && data.choices[0].message.content);
        if (!j) throw new Error("réponse illisible");
        const v = Ia.checkAnswer(stmt, mcq, j, passages);
        Ia.lastAns = errs.length ? "secours utilisé" : "";
        return v ? Object.assign(v, { via: c.label || c.model }) : { verdict: "unsure", refused: true };
      } catch (e) { errs.push((c.label || c.model) + " : " + (e.name === "AbortError" ? "délai dépassé" : e.message)); }
      finally { clearTimeout(timer); }
    }
    Ia.lastAns = errs.join(" ; ");
    return null;
  };

  /* Fusion avec la réponse du moteur. Le moteur garde la main : l'IA ne peut ni casser un désaccord entre sources,
     ni combler un trou « […] ». Désaccord moteur/IA -> on ne tranche pas. */
  const OVERRIDABLE = ["weak", "no-source", "empty", "number-missing"];
  Ia.combine = function (eng, ai, strict) {
    if (!ai || ai.verdict === "unsure" || !eng) return eng;
    if (eng.verdict !== "unsure") {
      if (String(eng.verdict) === String(ai.verdict)) return Object.assign({}, eng, { aiConfirm: ai.via });
      return { kind: eng.kind, verdict: "unsure", reason: "ai-conflict", options: eng.options,
        alts: [Object.assign({}, eng.passage, { says: eng.verdict }), Object.assign({}, ai.p, { says: ai.verdict, text: ai.quote })] };
    }
    if (!OVERRIDABLE.includes(eng.reason)) return eng;
    if (strict && (ai.p.rank || 1) < 2) return eng;
    return { kind: eng.kind, verdict: ai.verdict, conf: "moyenne", reason: "ia", options: eng.options,
      passage: Object.assign({}, ai.p, { text: ai.quote }), support: [], conflict: [], nSources: 1, alts: [], viaAI: ai.via };
  };


  /* ---------- l'IA répond SEULE, avec ses connaissances (la base ne sert que de secours) ---------- */
  const freePrompt = (subject) => `Tu es un instructeur expert de l'examen italien de la patente C (patente di guida categoria C) et de la CQC (carta di qualificazione del conducente, trasporto merci)${subject && !/^\\s*patente\\s*c/i.test(subject) ? " — base : " + subject : ""} (code de la route et réglementation italiens et européens en vigueur).
L'utilisateur parle à voix haute, souvent avec des mots à lui ou mal transcrits : comprends le sens. Réponds EN ITALIEN, de façon brève et précise.
Le texte vient de la reconnaissance vocale et peut contenir des mots mal reconnus (ex. « pizza » pour « larghezza », « john » pour « di un ») : remplace mentalement chaque mot incohérent par le mot italien le plus probable dans le contexte de la patente C, mais ne modifie JAMAIS un nombre, une unité ni une négation. Vocabulaire : « mezzo » = veicolo ; « mezzo lordo » ou « mezzo pesante » = veicolo pesante (camion). Pour toute valeur chiffrée (mètres, tonnes, km/h, heures, minutes), compare-la EXACTEMENT à la limite légale en vigueur : une valeur différente de la limite, même de peu, rend l'affirmation fausse. Références sûres (règlement CE 561/2006) : conduite journalière 9 h, portée à 10 h au maximum 2 fois par semaine ; conduite hebdomadaire max 56 h et 90 h sur deux semaines consécutives ; pause de 45 min après 4 h 30 de conduite (ou 15 min puis 30 min, dans cet ordre) ; repos journalier régulier = 11 h consécutives, ou fractionné en deux périodes dont la première dure au moins 3 h et la seconde au moins 9 h (donc 3 h + 8 h est FAUX) ; repos journalier réduit = 9 h minimum (3 fois au plus entre deux repos hebdomadaires) ; repos hebdomadaire régulier au moins 45 h, réduit au moins 24 h (compensation avant la fin de la 3e semaine suivante). Le titulaire d'une patente C peut conduire un véhicule de catégorie C attelé d'une remorque légère (750 kg au plus). Panneau d'interdiction de transit pour masse supérieure à X t : il vise la masse effective du véhicule ; il interdit un véhicule dont la masse effective dépasse X, pas un véhicule qui est égal ou inférieur à X. Quand l'énoncé donne des chiffres (motrice, remorque, essieu, charge), compare CHAQUE chiffre à la limite en lisant exactement ce que l'énoncé demande (véhicule isolé, essieu, complexe, masse complète ou tare) et ne réponds jamais par analogie avec une autre question : si un chiffre, un véhicule ou un mot change, la réponse peut changer. Même panneau, véhicules couplés : la limite vise la masse de CHAQUE véhicule pris séparément et non la somme du complexe ; pour un autotreno (motrice + remorque), compare la motrice à X puis la remorque à X : si aucune des deux ne dépasse X, le transit n'est pas interdit (ex. X = 7 t, motrice 6 t + remorque 3 t = pas interdit, même si le total fait 9 t) ; si l'une dépasse X, il est interdit. Ne généralise PAS cette règle aux autres panneaux ni aux autres questions : le panneau de LONGUEUR vise le véhicule ou le complexe entier (longueur totale), et le panneau de masse PAR ESSIEU vise l'essieu le plus chargé, pas la masse totale ; les limites de vitesse ou de masse d'un autotreno, d'un autoarticolato ou d'un complesso se jugent d'après la règle propre à chaque question. Même panneau : la limite se compare à la masse EFFECTIVE au moment du passage (véhicule + chargement + passagers), pas à la masse à pleine charge de la carte grise ; un énoncé qui dit que l'interdiction vaut selon la masse à pleine charge « sans tenir compte de la masse au moment du transit » est FAUX. Il vise tous les véhicules (autobus compris ; « soli » merci / marchandises seulement = FAUX) ; un autocarro dont la tare dépasse X ne passe pas ; t = tonnes (masse), jamais une longueur ; c'est une interdiction de TRANSIT, pas de dépassement ; sans panneau additionnel, elle vaut en permanence (pas d'horaire inventé). Les mots absolus (mai, sempre, tutti, completamente, solo) rendent souvent l'énoncé faux, sauf règle légale stricte ; un énoncé dont les chiffres, l'ordre des périodes ou la catégorie du véhicule sont inversés par rapport à la règle est FAUX. Un numéro placé AVANT l'énoncé (« domanda 12 », « n° 3 ») est le numéro de la question, PAS une réponse : ignore-le. Seuls les numéros qui précèdent les choix de réponse comptent.
Tu ne réponds QUE par "vero" ou "falso" : juge l'affirmation entendue. S'il y a des choix de réponse (1, 2, 3 ou A, B, C), ignore-les et juge seulement l'affirmation. "altro" seulement si le texte est incompréhensible ou inachevé.
Réponds uniquement par un objet JSON : {"verdetto":"vero"|"falso"|"altro","risposta":"UNE phrase courte en italien (15 mots maximum) : la raison avec les chiffres exacts"}
Si tu n'es pas sûr, mets "altro". N'invente jamais un chiffre ni un article de loi.`;

  /* verdict brut de l'IA -> "yes" | "no" | indice (0..5) | "other" */
  const NWORD = { uno: 1, una: 1, primo: 1, prima: 1, due: 2, secondo: 2, seconda: 2, tre: 3, terzo: 3, terza: 3, quattro: 4, quarto: 4, quarta: 4, cinque: 5, quinto: 5, sei: 6, sesto: 6, one: 1, two: 2, three: 3, four: 4, five: 5 };
  function parseVerdict(raw, mcq) {
    const r = String(raw == null ? "" : raw).trim().toLowerCase().replace(/[.!"'`«»]/g, "").replace(/^(risposta|answer|opzione|scelta|n°|numero)\s*/, "");
    if (/^(vero|true|v|si|sì|yes|corretto|esatto)$/.test(r)) return mcq ? "other" : "yes";     // un QCM n'accepte qu'un numéro
    if (/^(falso|false|f|no|errato|sbagliato)$/.test(r)) return mcq ? "other" : "no";
    let k = -1;
    if (/^[1-8]$/.test(r)) k = +r - 1;
    else if (/^[a-f]$/.test(r)) k = "abcdef".indexOf(r);
    else if (NWORD[r]) k = NWORD[r] - 1;
    if (k < 0) return "other";
    if (mcq && k >= mcq.opts.length) return "other";     // numéro hors des choix proposés : invalide
    return k;
  }
  const forcedPrompt = (n) => `Tu dois répondre avec UN SEUL choix, sans autre mot. Réponds uniquement par un objet JSON.
${n ? `La question est un QCM à ${n} choix : réponds {"verdetto":"<numéro du bon choix de 1 à ${n}>"}.` : `La question est une affirmation : réponds {"verdetto":"vero"} ou {"verdetto":"falso"}.`}
Réfléchis à la réglementation italienne et européenne en vigueur et choisis la réponse la plus probable ; ne réponds jamais "altro".`;

  /* -> { v: "yes"|"no"|indice|"other", text, via } ou null (jamais d'exception).
     Deux tentatives par fournisseur : réponse complète, puis réponse forcée si le verdict n'est pas exploitable. */
  Ia.free = async function (text, mcq, o = {}) {
    if (!Ia.ready()) return null;
    const provs = [Ia.cfg, Ia.cfg2].filter(Boolean);
    /* Gemini est la seule référence : s'il échoue (quota, surcharge, lenteur) on passe à un AUTRE modèle Gemini, jamais à une autre IA. */
    const isGem = isGemC;
    const chain = [isGem(provs[0]) ? { ...provs[0], noHeal: true } : provs[0]];     // noHeal : le choix du modèle est géré ici, sans changer le réglage enregistré
    if (isGem(provs[0])) { if (!Ia._alts) Ia.warm(); for (const m of (Ia._alts || [])) chain.push({ ...provs[0], model: m, noHeal: true, label: (provs[0].label || "Gemini") + " " + m }); }
    else for (let i = 1; i < provs.length; i++) chain.push(provs[i]);
    const STAGGER = o.stagger == null ? 9000 : o.stagger;
  const HEDGE = o.hedge == null ? 5000 : o.hedge;     // le 2e fournisseur est lancé en parallèle si le 1er n'a pas répondu après ce délai (ou plus tôt s'il échoue)
    const T0 = Date.now();
    const errs = [];
    let keep = null;
    /* un fournisseur : { res } (verdict exploitable ou « other ») ou lève une erreur */
    const one = async (c) => {
      const ctrl = new AbortController(), timer = setTimeout(() => ctrl.abort(), o.timeout || CAP_MS);
      try {
        const mk = (sys, extra) => ({ model: c.model, temperature: 0, max_tokens: 1024, reasoning_effort: (c === chain[0] || isGem(c)) ? "medium" : "low",   // Gemini (référence) réfléchit plus
          messages: [{ role: "system", content: sys }, { role: "user", content: text }], response_format: { type: "json_object" }, ...extra });
        const go = async (body) => {
          try { return await call(c, body, ctrl.signal); }
          catch (e) { if (e.status !== 400) throw e; delete body.response_format; delete body.reasoning_effort; return await call(c, body, ctrl.signal); }
        };
        const data = await go(mk(freePrompt(o.subject)));
        const j = parseJson(data.choices && data.choices[0] && data.choices[0].message && data.choices[0].message.content);
        const txt = j && typeof j.risposta === "string" ? j.risposta.trim() : "";
        if (!j) throw new Error("réponse illisible");
        let v = parseVerdict(j.verdetto, mcq);
        if (typeof v === "number") v = "other";      // seulement Vero / Falso : un numéro déclenche la relance forcée
        const UNCLEAR = /non (è|e) chiar|non chiara|frase completa|fornisci|specifica a cui|non (ho|riesco|posso)|impossibile (rispondere|determinare)|domanda incompleta|testo incompleto|troppo (breve|vago)/i;
        if (UNCLEAR.test(txt)) return { v: "other", text: "", via: c.label || c.model };   // l'IA dit elle-même qu'elle n'a pas compris : jamais de Vero/Falso inventé
        if (v === "other") {                       // verdict inexploitable (altro, numéro hors choix…) : on force un choix
          const d2 = await go(mk(forcedPrompt(mcq ? mcq.opts.length : 0)));
          const j2 = parseJson(d2.choices && d2.choices[0] && d2.choices[0].message && d2.choices[0].message.content);
          if (j2) v = parseVerdict(j2.verdetto, mcq);
        }
        if (typeof v === "number") v = "other";      // seulement Vero / Falso
        return { v, text: (txt || "").slice(0, 600), via: c.label || c.model };
      } finally { clearTimeout(timer); }
    };
    /* Éclair : les deux IA partent EN MÊME TEMPS. La première (Gemini) fait référence : si Groq répond d'abord, on laisse
       REF_MS à Gemini ; passé ce délai (ou si Gemini est en panne), on prend la réponse de Groq. */
    const CAP_MS = 15000;     // délai maximum accordé à Gemini (référence) avant de prendre la réponse du secours
    return await new Promise((resolve) => {
      let done = false, backup = null, timer = null, hedge = null, launched = 0, settled = 0, primaryDone = false;
      const finish = (r) => { if (done) return; done = true; clearTimeout(timer); clearInterval(hedge); Ia.lastFree = r && r.v !== "other" ? (errs.length ? "modèle Gemini de secours utilisé" : "") : errs.join(" ; "); resolve(r && r.v !== "other" ? r : keep); };
      const launch = () => {
        if (done || launched >= chain.length) return;
        const i = launched++, c = chain[i];
        one(c).then((res) => {
          if (done) return;
          if (res.v === "other") { keep = keep || res; errs.push((c.label || c.model) + " : verdict inexploitable"); return; }
          if (i === 0) return finish(res);                                   // la référence a répondu
          if (primaryDone) return finish(res);
          if (!backup) { backup = res; timer = setTimeout(() => finish(backup), Math.max(0, CAP_MS - (Date.now() - T0))); }
        }, (e) => { errs.push((c.label || c.model) + " : " + (e.name === "AbortError" ? "délai dépassé" : e.message)); })
          .then(() => {
            if (done) return;
            settled++;
            if (i === 0) { primaryDone = true; if (backup) return finish(backup); }
            if (settled >= chain.length) return finish(backup);
            if (settled >= launched && launched < chain.length) launch();       // un modèle a échoué : le suivant part tout de suite
          });
      };
      launch();
      if (isGem(chain[0])) hedge = setInterval(launch, STAGGER); else while (launched < chain.length) launch();
    });
  };
  Ia.parseVerdict = parseVerdict;

  async function testOne(c) {
    const ctrl = new AbortController(), timer = setTimeout(() => ctrl.abort(), 40000);
    const nm = c.label || c.model;
    try {
      await call(c, { model: c.model, max_tokens: 5, messages: [{ role: "user", content: "OK ?" }] }, ctrl.signal);
      return { ok: true, msg: nm + " : connexion réussie (modèle " + c.model + ")." };
    } catch (e) {
      let hint = "";
      try {
        const r = await fetch(c.url.replace(/\/$/, "") + "/models", { headers: { Authorization: "Bearer " + c.key }, signal: ctrl.signal });
        if (r.ok) {
          const ids = ((await r.json()).data || []).map(x => String(x.id || "").replace(/^models\//, "")).filter(Boolean);
          if (ids.length) hint = " Modèles proposés : " + ids.slice(0, 8).join(", ") + ".";
        }
      } catch (x) {}
      return { ok: false, msg: nm + " : échec : " + (e.name === "AbortError" ? "délai dépassé" : e.message) + "." + hint };
    } finally { clearTimeout(timer); }
  }
  /* test de chaque clé renseignée (principale puis secours) */
  Ia.test = async function () {
    if (!Ia.ready()) return { ok: false, msg: "Renseigne la clé, l'adresse et le modèle." };
    const rs = [];
    for (const c of [Ia.cfg, Ia.cfg2].filter(Boolean)) rs.push(await testOne(c));
    return { ok: rs.every(r => r.ok), msg: rs.map(r => r.msg).join(" — ") };
  };

  if (typeof module !== "undefined" && module.exports) module.exports = Ia; else root.Ia = Ia;
})(typeof self !== "undefined" ? self : this);
