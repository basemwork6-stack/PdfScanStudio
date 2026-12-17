package com.bsm.scanner

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Offline extractive summary (Arabic and English): picks the most representative sentences
 * of the text, scored by how often their important words occur in the whole document.
 */
object Summarizer {
    private val AR_STOP = """
        في من على إلى الى عن مع هذا هذه ذلك تلك التي الذي الذين اللذان اللتان ما ماذا لماذا كيف أين متى هل
        و أو او ثم لكن بل لا لم لن قد كان كانت يكون تكون كل بعض أي اي غير بين عند عندما حيث إذا اذا إن ان أن
        هو هي هم هن أنا انا نحن أنت انت أنتم انتم له لها لهم به بها بهم فيه فيها منه منها عليه عليها إليه اليه
        كما أيضا ايضا حتى قبل بعد خلال تم يتم وقد وفي ومن وعلى وإلى والى وهو وهي وكان وأن وان التى الى
        يا ذو ذات لدى لدي لذلك ليس ليست مثل منذ نحو هنا هناك وهذا وهذه وذلك أما اما إلا الا سوف
    """.trim().split(Regex("\\s+")).toSet()

    private val EN_STOP = """
        a an the and or but if then else of to in on at by for with from into about as is are was were be been being
        this that these those it its they them their he she his her we our you your i me my not no so than too very
        can could will would shall should may might must do does did done has have had which who whom whose what when
        where why how all any both each few more most other some such only own same also just there here up down out
    """.trim().split(Regex("\\s+")).toSet()

    private val diacritics = Regex("[\\u064B-\\u0652\\u0640\\u0670]")

    private fun norm(w: String): String {
        var s = w.lowercase().replace(diacritics, "")
        s = s.replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا').replace('ة', 'ه').replace('ى', 'ي')
        // light Arabic prefix stripping (ال، وال، بال، كال، فال، لل)
        for (pre in listOf("وال", "بال", "كال", "فال", "لل", "ال")) if (s.startsWith(pre) && s.length - pre.length >= 3) { s = s.substring(pre.length); break }
        return s
    }

    private fun words(s: String): List<String> =
        Regex("[\\p{L}\\p{N}]+").findAll(s).map { it.value }.filter { it.length > 1 }.toList()

    /** Splits text into sentences; also treats short line breaks as ends of sentences. */
    fun sentences(text: String): List<String> {
        val clean = text.replace("\r", "")
            .replace(Regex("-\\n(?=\\p{Ll})"), "")       // hyphenated line breaks
            .replace(Regex("(?<![.!?؟:\\n])\\n(?!\\n)"), " ") // join wrapped lines
        val out = ArrayList<String>()
        for (part in clean.split(Regex("(?<=[.!?؟؛])\\s+|\\n+"))) {
            val t = part.trim()
            if (words(t).size >= 3) out += t
        }
        return out
    }

    /** Returns about [ratio] of the sentences (at least 3, at most [maxSentences]) in document order. */
    fun summarize(text: String, ratio: Float = 0.2f, maxSentences: Int = 12): List<String> {
        val sents = sentences(text)
        if (sents.size <= 3) return sents
        val tokens = sents.map { s -> words(s).map { norm(it) }.filter { it !in AR_STOP && it !in EN_STOP && norm(it) !in AR_STOP && it.length > 1 } }
        val tf = HashMap<String, Int>()
        val df = HashMap<String, Int>()
        for (t in tokens) {
            for (w in t) tf[w] = (tf[w] ?: 0) + 1
            for (w in t.toSet()) df[w] = (df[w] ?: 0) + 1
        }
        val n = sents.size.toDouble()
        val maxTf = max(1, tf.values.maxOrNull() ?: 1).toDouble()
        val scores = tokens.mapIndexed { i, t ->
            if (t.isEmpty()) return@mapIndexed 0.0
            var s = 0.0
            for (w in t.toSet()) {
                val f = (tf[w] ?: 0) / maxTf
                val idf = ln(1.0 + n / (df[w] ?: 1))
                if ((tf[w] ?: 0) > 1) s += f * idf
            }
            s /= sqrt(t.size.toDouble())
            // the opening sentences usually carry the topic
            if (i == 0) s *= 1.4 else if (i < 3) s *= 1.15
            val len = t.size
            if (len < 5) s *= 0.6 else if (len > 60) s *= 0.7
            s
        }
        val k = (sents.size * ratio).toInt().coerceIn(3, maxSentences)
        val picked = scores.indices.sortedByDescending { scores[it] }.take(k).sorted()
        return picked.map { sents[it] }
    }

    /** Most frequent keywords, for the summary header. */
    fun keywords(text: String, count: Int = 8): List<String> {
        val freq = HashMap<String, Pair<Int, String>>()
        for (w in words(text)) {
            val n = norm(w)
            if (n.length < 3 || n in AR_STOP || n in EN_STOP || w.lowercase() in EN_STOP || w.all { it.isDigit() }) continue
            val p = freq[n]
            freq[n] = Pair((p?.first ?: 0) + 1, p?.second ?: w)
        }
        return freq.values.filter { it.first > 1 }.sortedByDescending { it.first }.take(count).map { it.second }
    }

    /**
     * Turns summary sentences into short, clean points: long sentences are split at commas
     * (or every ~30 words when there is no punctuation) and repeated points are dropped.
     */
    fun points(sents: List<String>, maxWords: Int = 35): List<String> {
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        fun add(t: String) {
            val c = t.trim().trim('،', ',', ';', '؛', '-', '–', '•', '*').trim()
            if (words(c).size < 3) return
            val key = words(c).joinToString(" ") { norm(it) }
            if (seen.add(key)) out += c
        }
        for (raw in sents) {
            val s = raw.replace(Regex("\\s+"), " ").replace(Regex("^([•*\\-–]|\\d{1,2}[.)])\\s+"), "").trim()
            if (words(s).size <= maxWords) { add(s); continue }
            val parts = s.split(Regex("(?<=[،,;؛:])\\s+"))
            val cur = StringBuilder()
            for (part in parts) {
                if (cur.isNotEmpty() && words(cur.toString()).size + words(part).size > maxWords) { add(cur.toString()); cur.clear() }
                if (words(part).size > maxWords) {
                    val ws = part.split(' ')
                    ws.chunked(30).forEach { add(it.joinToString(" ")) }
                } else { if (cur.isNotEmpty()) cur.append(' '); cur.append(part) }
            }
            if (cur.isNotEmpty()) add(cur.toString())
        }
        return out
    }
}
