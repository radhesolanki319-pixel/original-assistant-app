package com.radhe.assistant.providers

import com.radhe.assistant.core.BoundedRead
import com.radhe.assistant.core.CrashRecorder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Har model company ka ek hi darwaza — agent ko farak nahi padta
 * peeche OpenAI-compatible hai, Anthropic hai ya Gemini.
 * Sab lazy bante hain; startup par kuch nahi khada hota.
 */
/**
 * Chipkaya model naam saaf: aas-paas ke quote/backtick
 * ("`gemini-2.5-flash`", "\"gpt-4o-mini\"") asal naam me
 * kabhi nahi hote, par chipkane me aa jate the aur har
 * jawab model-not-found 404 par atakta tha.
 */
fun cleanModelName(raw: String): String {
    var result = raw.trim()
    while (result.length >= 2 &&
        ((result.first() == '"' && result.last() == '"') ||
            (result.first() == '\'' && result.last() == '\'') ||
            (result.first() == '`' && result.last() == '`'))
    ) {
        result = result.substring(1, result.length - 1).trim()
    }
    return result
}

/**
 * Provider pate ke aage raasta jodo — query/fragment se
 * PEHLE. Pehle seedha peeche judta tha: pata
 * ".../v1?api-version=..." ho toh raasta query ke
 * peeche chala jata tha (".../v1?api-version=x/chat/
 * completions") aur har call galat jagah jati thi.
 * Poora endpoint chipka ho (".../chat/completions",
 * query samet bhi) toh dohra raasta nahi banta.
 * Stored pata kabhi badla/save nahi hota, sirf is
 * call ka pata banta hai.
 */
fun providerEndpoint(baseUrl: String, suffix: String): String {
    val trimmed = baseUrl.trim()
    val cut = listOf(
        trimmed.indexOf('?'), trimmed.indexOf('#')
    ).filter { it >= 0 }.minOrNull() ?: trimmed.length
    val path = trimmed.substring(0, cut).trimEnd('/')
    val tail = trimmed.substring(cut)
    val cleanSuffix = if (suffix.startsWith("/")) {
        suffix
    } else {
        "/$suffix"
    }
    return (if (path.endsWith(cleanSuffix)) {
        path
    } else {
        path + cleanSuffix
    }) + tail
}

/**
 * User ko asal me kuch dikha hai ya nahi. Sirf mood tag
 * ([mood:...]), sirf soch wala dabba (<think>...</think>,
 * band na ho toh aakhir tak soch hi hai) ya sirf khaali
 * jagah aayi ho toh jawab dikha hi nahi — beech-stream
 * quota/key galti par kata-note wala bulbula safal jawab
 * nahi banega, galti phenki jayegi taaki backup key /
 * dusra raasta chal sake. Adhura tag ([mood:khu, <thi)
 * bhi abhi bulbule me roka hota hai, woh bhi adrishya
 * hai. Asal dikha ek akshar bhi ho toh true — tab purana
 * bartav (kata-note, fallback nahi) bilkul waisa rahega,
 * dohra jawab kabhi nahi banta.
 */
fun hasVisibleText(raw: CharSequence): Boolean {
    // Pehle yeh paanch regex the; band-na-hua <think>
    // baar-baar aaye (loop me phansa model) toh
    // "<think>.*?</think>" har shuruaat se aakhir tak
    // khojta tha — 65k akshar par ek jaanch hi ~7
    // second (naapa hua), gate har tukde par jaanchta
    // tha, turn bina seema phans jata tha aur cancel
    // bhi usi thread par atka rehta tha. Neeche wale
    // seedhe scan wahi paanch kadam, wahi kram me
    // karte hain (mood, band soch, adhuri soch, phir
    // kone-wali soch ke wahi do kadam) — har kadam
    // ek-seedha samay, natija wahi.
    val start = raw.toString()
    if ('<' !in start && '[' !in start) {
        return start.isNotBlank()
    }
    var rest = stripMoodTags(start)
    rest = stripClosedThinkBlocks(rest, angle = true)
    rest = stripUnclosedThinkBlock(rest, angle = true)
    rest = stripClosedThinkBlocks(rest, angle = false)
    rest = stripUnclosedThinkBlock(rest, angle = false)
    // Aakhir me adhura tag: agent use bulbule me rokta hai
    // (mood wala 48, kone wala 16 akshar tak) — user ne
    // woh hissa dekha hi nahi.
    val bracket = rest.lastIndexOf('[')
    if (bracket >= 0) {
        val tail = rest.substring(bracket)
        if (tail.length <= 48 && Regex(
                """(?i)\[/?(m(o(o(d(:[^\]]*)?)?)?)?|""" +
                    """t(h(i(n(k(i(n(g)?)?)?)?)?)?)?|""" +
                    """r(e(a(s(o(n(i(n(g)?)?)?)?)?)?)?)?)?"""
            ).matches(tail)
        ) {
            rest = rest.substring(0, bracket)
        }
    }
    val angle = rest.lastIndexOf('<')
    if (angle >= 0) {
        val tail = rest.substring(angle)
        if (tail.length <= 16 && Regex(
                """(?i)</?(t(h(i(n(k(i(n(g)?)?)?)?)?)?)?|""" +
                    """r(e(a(s(o(n(i(n(g)?)?)?)?)?)?)?)?)?"""
            ).matches(tail)
        ) {
            rest = rest.substring(0, angle)
        }
    }
    return rest.isNotBlank()
}

/** [mood:...] tag hatao — band nishan 40 akshar ke
 *  andar hi; na mile toh woh shuruaat tag nahi hai. */
private fun stripMoodTags(s: String): String {
    if ('[' !in s) return s
    var out: StringBuilder? = null
    var copyFrom = 0
    var i = 0
    while (i < s.length) {
        if (s[i] == '[' &&
            s.regionMatches(i + 1, "mood:", 0, 5, true)
        ) {
            var j = i + 6
            var count = 0
            while (j < s.length && count <= 40 &&
                s[j] != ']'
            ) {
                j++
                count++
            }
            if (j < s.length && s[j] == ']' &&
                count <= 40
            ) {
                if (out == null) out = StringBuilder()
                out.append(s, copyFrom, i)
                i = j + 1
                copyFrom = i
                continue
            }
        }
        i++
    }
    val builder = out ?: return s
    builder.append(s, copyFrom, s.length)
    return builder.toString()
}

private class ThinkTagHit(
    val pos: Int,
    val name: String,
    val length: Int
)

private fun findThinkOpening(
    s: String,
    from: Int,
    angle: Boolean
): ThinkTagHit? {
    val open = if (angle) '<' else '['
    val close = if (angle) '>' else ']'
    val names = if (angle) {
        listOf("think", "thinking", "reasoning")
    } else {
        listOf("thinking", "reasoning")
    }
    var i = from
    while (i < s.length) {
        if (s[i] == open) {
            for (name in names) {
                val end = i + 1 + name.length
                if (end < s.length && s[end] == close &&
                    s.regionMatches(
                        i + 1, name, 0, name.length, true
                    )
                ) {
                    return ThinkTagHit(
                        i, name, name.length + 2
                    )
                }
            }
        }
        i++
    }
    return null
}

private fun findThinkClosing(
    s: String,
    from: Int,
    angle: Boolean,
    name: String
): ThinkTagHit? {
    val open = if (angle) '<' else '['
    val close = if (angle) '>' else ']'
    var i = from
    while (i < s.length) {
        if (s[i] == open && i + 1 < s.length &&
            s[i + 1] == '/'
        ) {
            val end = i + 2 + name.length
            if (end < s.length && s[end] == close &&
                s.regionMatches(
                    i + 2, name, 0, name.length, true
                )
            ) {
                return ThinkTagHit(
                    i, name, name.length + 3
                )
            }
        }
        i++
    }
    return null
}

/**
 * Band soch-dabbe hatao: shuruaat ke baad pehla wahi
 * band tag. Band tag na mile toh us naam ki baad wali
 * shuruaat bhi band nahi hogi (khoj ka hissa chhota
 * hi hota hai) — woh naam "mara" gin kar aage badho,
 * warna har shuruaat aakhir tak khojti aur chaukor
 * samay lagta. Dusre naam ke dabbe phir bhi hatenge,
 * jaise regex me hat-te the.
 */
private fun stripClosedThinkBlocks(
    s: String,
    angle: Boolean
): String {
    if ((if (angle) '<' else '[') !in s) return s
    var out: StringBuilder? = null
    var copyFrom = 0
    var i = 0
    val dead = mutableSetOf<String>()
    while (true) {
        val opening = findThinkOpening(s, i, angle)
            ?: break
        if (opening.name in dead) {
            i = opening.pos + opening.length
            continue
        }
        val closing = findThinkClosing(
            s, opening.pos + opening.length,
            angle, opening.name
        )
        if (closing == null) {
            dead.add(opening.name)
            i = opening.pos + opening.length
            continue
        }
        if (out == null) out = StringBuilder()
        out.append(s, copyFrom, opening.pos)
        i = closing.pos + closing.length
        copyFrom = i
    }
    val builder = out ?: return s
    builder.append(s, copyFrom, s.length)
    return builder.toString()
}

/** Band-na-hui soch aakhir tak soch hi hai. */
private fun stripUnclosedThinkBlock(
    s: String,
    angle: Boolean
): String {
    if ((if (angle) '<' else '[') !in s) return s
    val opening = findThinkOpening(s, 0, angle)
        ?: return s
    return s.substring(0, opening.pos)
}

/**
 * Adrishya shuruaat (sirf mood tag / band-na-hui soch /
 * khaali jagah) bulane wale tak tab tak nahi jati jab tak
 * asal dikhne wala text na aa jaye. Pehle har tukda seedha
 * aage jata tha aur "kuch aaya" gin liya jata tha — beech-
 * stream quota/key galti par backup key / dusra raasta
 * ruk jata tha (§267 main chat me theek hua, peeche wali
 * call aur Google-login 401-retry me bacha tha), aur
 * adhura <think> bulane wale ke jama text me reh kar
 * dobara koshish ka asal jawab bhi nigal leta tha.
 * Roka hua hissa nayi koshish se pehle saaf ho jata hai;
 * asal text dikhte hi poora roka hissa ek saath aage
 * jata hai aur uske baad har tukda seedha. Safal ant par
 * finish() bacha dikhne wala hissa bhej deta hai; sirf
 * adrishya bacha ho toh woh gir jata hai (bulane wala use
 * waise bhi saaf karke phenkta tha).
 */
class VisibleDeltaGate(
    private val onDelta: (String) -> Unit
) {
    private val held = StringBuilder()
    private var lastCheckedLength = 0

    /** Asal text bulane wale tak gaya kya — gaya ho toh
     *  dobara koshish kabhi nahi, dohra jawab nahi. */
    var forwarded: Boolean = false
        private set

    fun accept(piece: String) {
        if (forwarded) {
            onDelta(piece)
            return
        }
        if (piece.isEmpty()) return
        held.append(piece)
        // Lambi soch par har tukde par poora jama text
        // dobara jaanchna chaukor samay khata tha — tag
        // band hone ke nishan (] ya >) par bhi tabhi
        // jaancho jab pichli jaanch ke baad kuch badha
        // ho: code wali soch me har chhote tukde me
        // ] ya > hota hai, aur 262k roke text par har
        // tukde ki jaanch stream thread ko phansa deti
        // thi. Shuru ke chhote hisse par, badhne ki
        // seema paar hone par, ya kul seema par jaancho.
        // Beech me dikhne wala text aa bhi gaya ho toh
        // woh roka hi rehta hai: bulane wale ne dekha
        // nahi, isliye galti par dobara koshish ab bhi
        // surakshit hai, aur finish() use bhej deta hai.
        if (held.length <= SMALL_HELD_CHARS ||
            ((']' in piece || '>' in piece) &&
                held.length - lastCheckedLength >=
                TAG_CHECK_STEP_CHARS) ||
            held.length - lastCheckedLength >= CHECK_STEP_CHARS ||
            held.length > MAX_HELD_CHARS
        ) {
            lastCheckedLength = held.length
            if (held.length > MAX_HELD_CHARS ||
                hasVisibleText(held)
            ) {
                flush()
            }
        }
    }

    /** Nayi koshish se pehle roka adrishya hissa saaf. */
    fun resetHeld() {
        if (!forwarded) {
            held.setLength(0)
            lastCheckedLength = 0
        }
    }

    /** Safal ant: bacha dikhne wala hissa bhej do. */
    fun finish() {
        if (!forwarded && hasVisibleText(held)) flush()
    }

    private fun flush() {
        forwarded = true
        val text = held.toString()
        held.setLength(0)
        if (text.isNotEmpty()) onDelta(text)
    }

    private companion object {
        const val SMALL_HELD_CHARS = 8_192
        const val CHECK_STEP_CHARS = 1_024
        const val TAG_CHECK_STEP_CHARS = 256
        // Itni lambi adrishya soch par rok chhod do —
        // memory bandhi rahegi, fallback us haal me
        // pehle jaisa hi rukega.
        const val MAX_HELD_CHARS = 262_144
    }
}

/**
 * Tool schema hamesha type:object wala object bankar
 * jayega. Bahari (MCP/plugin) schema [], "x" ya
 * {"type":"string"} ho toh teeno provider poori maang
 * 400 kar dete the — ek kharab bahari tool = chat band.
 * Type ghayab ho par object ho toh type jod do; warna
 * khaali object schema (tool bina args chalega).
 *
 * Safai ab recursive hai: sirf upar wale khane nahi,
 * properties ke andar ke property, items, anyOf/
 * oneOf/allOf, $defs aadi ke andar ghusa kharab
 * aakar (properties me shabd, required me ank,
 * items me ank, type ajnabi aakar me) bhi poori
 * maang 400 kar deta tha. Sahi schema bilkul waisa
 * hi jayega — description, enum, default, format,
 * anyOf/oneOf/allOf, $defs aadi jo provider lete
 * hain, koi sahi khana nahi hatta. Kharab khana
 * hatta hai ya surakshit aakar me badal jata hai.
 * Gemini iske baad apni alag safai bhi karta hai
 * (additionalProperties/$defs/anyOf aadi uske liye
 * band hain) — yeh safai usse takrati nahi: jo
 * khane Gemini hatata hai woh yaha sahi aakar me
 * bache rehte hain, baaki provider unhe lete hain.
 */
fun objectToolSchema(
    json: Json,
    raw: String
): kotlinx.serialization.json.JsonElement {
    // Bahari schema hazaaron teh gehra ho sakta hai
    // (seema ke andar bhi) — parse/sanitize ki
    // recursion stack gira deti thi aur har turn
    // wahi marti thi. Teh seema se zyada ho toh
    // khaali object schema, jaise kharab schema par.
    if (jsonNestingDepth(raw, MAX_SCHEMA_DEPTH) >
        MAX_SCHEMA_DEPTH
    ) {
        return emptyObjectSchema()
    }
    val parsed = try {
        json.parseToJsonElement(raw)
    } catch (ignored: Throwable) {
        null
    }
    if (parsed !is JsonObject) return emptyObjectSchema()
    // Upar wala type asal me object se alag pakka
    // prakar ho ("string", ["string","null"]) toh
    // tool ke args object ban hi nahi sakte — khaali
    // object schema, pehle jaisa. Par type kharab
    // aakar me ho (ank, object, ajnabi shabd) aur
    // saath me properties hon toh poora schema
    // phenkne ke bajaye properties bacha lo: kharab
    // sirf type wala khana tha, baaki kaam ka hai.
    val topTypes = schemaTypeNames(parsed["type"])
    if (topTypes != null && topTypes.isNotEmpty() &&
        "object" !in topTypes
    ) {
        return emptyObjectSchema()
    }
    val clean = sanitizeSchemaObject(parsed, depth = 0)
    return buildJsonObject {
        put("type", "object")
        for ((key, value) in clean) {
            if (key != "type") put(key, value)
        }
        if ("properties" !in clean) {
            put("properties", buildJsonObject { })
        }
    }
}

private fun emptyObjectSchema(): JsonObject =
    buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject { })
    }

private const val MAX_SCHEMA_DEPTH = 64

// Schema teh ki apni seema: kachche JSON ki teh
// seema (upar) pehle hi recursion bandhti hai, yeh
// dusra jaal hai taaki safai kabhi stack na giraye.
// Seema se gehra hissa khaali schema ban jata hai —
// woh hissa bina bandish ke chalega, maang nahi
// giregi.
private const val MAX_SCHEMA_LEVELS = 32

private val SCHEMA_TYPES = setOf(
    "string", "number", "integer", "boolean",
    "object", "array", "null"
)

// Bahari schema me aam galat-naam: sahi prakar saaf
// samajh aata hai toh wahi rakho, phenko mat.
private val SCHEMA_TYPE_ALIASES = mapOf(
    "str" to "string", "text" to "string",
    "int" to "integer", "long" to "integer",
    "float" to "number", "double" to "number",
    "bool" to "boolean", "dict" to "object",
    "map" to "object", "list" to "array",
    "arr" to "array", "none" to "null"
)

/** Type wala khana saaf karke pakke prakar-naam;
 *  khana hi na ho ya aakar ajnabi ho toh null. */
private fun schemaTypeNames(
    value: kotlinx.serialization.json.JsonElement?
): List<String>? {
    fun mapped(entry: kotlinx.serialization.json.JsonElement):
        String? {
        val word = (entry as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.contentOrNull?.trim()?.lowercase()
            ?: return null
        return when {
            word in SCHEMA_TYPES -> word
            else -> SCHEMA_TYPE_ALIASES[word]
        }
    }
    return when (value) {
        null -> null
        is JsonArray -> value.mapNotNull { mapped(it) }
            .distinct()
        is JsonPrimitive -> mapped(value)?.let {
            listOf(it)
        }
        else -> null
    }
}

/** Type khana surakshit aakar me: pakka shabd waisa
 *  hi, suchi waisa hi (["string","null"] sahi hai,
 *  Gemini use nullable bana leta hai); kharab hisse
 *  hat-te hain, kuch na bache toh khana hi hatta hai
 *  (bina type = bina bandish, maang surakshit). */
private fun sanitizeTypeValue(
    value: kotlinx.serialization.json.JsonElement
): kotlinx.serialization.json.JsonElement? {
    val names = schemaTypeNames(value)
    if (names == null || names.isEmpty()) return null
    return if (value is JsonArray) {
        JsonArray(names.map { JsonPrimitive(it) })
    } else {
        JsonPrimitive(names.first())
    }
}

/**
 * Ek schema object ki recursive safai. Har jaana-
 * pehchana khana apne sahi aakar me jaanchta hai;
 * ajnabi/extension khana (x-... aadi) waisa hi
 * rehta hai — uske andar data ho sakta hai, schema
 * maan kar haath lagana sahi schema bigaad deta.
 * default/const/enum/examples bhi data hain: unke
 * andar "type":5 jaisa kuch ho toh woh mulya hai,
 * schema nahi, waisa hi jayega.
 */
private fun sanitizeSchemaObject(
    schema: JsonObject,
    depth: Int
): JsonObject {
    if (depth > MAX_SCHEMA_LEVELS) {
        return buildJsonObject { }
    }
    // Purana andaaz: exclusiveMinimum:true ka matlab
    // tha "minimum se bada"; naye provider waha ank
    // maangte hain aur bool dekh kar 400 dete hain.
    // Bool ho toh minimum wala ank wahi chala jata
    // hai aur minimum hatta hai — matlab wahi raha.
    val minimum = numericPrimitive(schema["minimum"])
    val maximum = numericPrimitive(schema["maximum"])
    val exclusiveMinBool =
        boolValue(schema["exclusiveMinimum"])
    val exclusiveMaxBool =
        boolValue(schema["exclusiveMaximum"])
    // "if" kharab/false ho toh then/else ka matlab
    // hi nahi banta; akela then reh jaye toh woh
    // bina shart bandish ban jata — teeno saath
    // hat-te hain.
    val ifUsable = isUsableSchemaShape(schema["if"])
    return buildJsonObject {
        for ((key, value) in schema) {
            when (key) {
                "type" -> sanitizeTypeValue(value)
                    ?.let { put(key, it) }
                // Naam -> schema wale khane. Kharab
                // mulya khaali schema ban jata hai,
                // naam nahi hatta: required/$ref usi
                // naam ko pakde ho sakte hain, naam
                // hat-te hi woh bhi 400 ban jata.
                "properties", "patternProperties",
                "\$defs", "definitions",
                "dependentSchemas" -> put(
                    key,
                    sanitizeSchemaMap(
                        value, depth,
                        regexKeys =
                            key == "patternProperties"
                    )
                )
                "items" -> {
                    if (value is JsonArray) {
                        // Purana tuple andaaz: items ki
                        // suchi naye provider nahi lete.
                        // Wahi baat prefixItems me keh
                        // do; jo provider use nahi
                        // samajhta woh use chhod dega,
                        // maang nahi giregi. Gemini
                        // prefixItems hata kar apna
                        // items jod leta hai.
                        if ("prefixItems" !in schema) {
                            val entries =
                                sanitizeSchemaList(
                                    value, depth
                                )
                            if (entries.isNotEmpty()) {
                                put(
                                    "prefixItems",
                                    JsonArray(entries)
                                )
                            }
                        }
                    } else {
                        schemaOrNull(value, depth)
                            ?.let { put(key, it) }
                    }
                }
                "prefixItems", "allOf", "anyOf",
                "oneOf" -> {
                    // Akela object suchi me lapet do;
                    // kharab hisse hat-te hain, kuch
                    // na bache toh khana hi hatta hai
                    // (khaali anyOf bhi 400 hai).
                    val entries = when (value) {
                        is JsonArray ->
                            sanitizeSchemaList(
                                value, depth
                            )
                        is JsonObject -> listOf(
                            sanitizeSchemaObject(
                                value, depth + 1
                            )
                        )
                        // allOf:false jaisa akela false
                        // hataya toh matlab ulta; deny
                        // hisse ke saath suchi banti hai.
                        else ->
                            if (boolValue(value) == false) {
                                listOf(denySchema())
                            } else {
                                emptyList()
                            }
                    }
                    if (entries.isNotEmpty()) {
                        put(key, JsonArray(entries))
                    }
                }
                // "not":false ka matlab hai "sab chalega"
                // — use khaali schema bana diya toh
                // matlab ulta ("kuch nahi chalega") ho
                // jata, isliye kharab/false not hatta
                // hai. "not":true khaali schema banta
                // hai, matlab wahi rehta hai.
                "not" -> {
                    if (boolValue(value) != false) {
                        schemaOrNull(value, depth)
                            ?.let { put(key, it) }
                    }
                }
                "if" -> {
                    if (ifUsable) {
                        schemaOrNull(value, depth)
                            ?.let { put(key, it) }
                    }
                }
                "then", "else" -> {
                    if ("if" !in schema || ifUsable) {
                        schemaOrNull(value, depth)
                            ?.let { put(key, it) }
                    }
                }
                "contains", "propertyNames",
                "contentSchema", "unevaluatedProperties",
                "unevaluatedItems" ->
                    schemaOrNull(value, depth)
                        ?.let { put(key, it) }
                // additionalProperties:false aam aur
                // pakka andaaz hai, bool waisa hi
                // jayega (Gemini use apni safai me
                // hata deta hai). Shabd/ank ho toh
                // khana hatta hai.
                "additionalProperties",
                "additionalItems" -> {
                    val flag = boolValue(value)
                    if (flag != null) {
                        put(key, flag)
                    } else {
                        schemaOrNull(value, depth)
                            ?.let { put(key, it) }
                    }
                }
                "required" -> {
                    val names = stringList(value)
                        .orEmpty()
                    if (names.isNotEmpty()) {
                        put(
                            key,
                            JsonArray(
                                names.map {
                                    JsonPrimitive(it)
                                }
                            )
                        )
                    }
                }
                "dependentRequired" -> {
                    if (value is JsonObject) {
                        putJsonObjectClean(key) {
                            for ((name, deps) in value) {
                                val names =
                                    stringList(deps)
                                if (names != null) {
                                    put(
                                        name,
                                        JsonArray(
                                            names.map {
                                                JsonPrimitive(it)
                                            }
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
                "dependencies" -> {
                    // Purana khana: mulya ya toh naam-
                    // suchi hai ya schema — dono
                    // apne aakar me saaf hote hain.
                    if (value is JsonObject) {
                        putJsonObjectClean(key) {
                            for ((name, dep) in value) {
                                val names =
                                    stringList(dep)
                                when {
                                    names != null -> put(
                                        name,
                                        JsonArray(
                                            names.map {
                                                JsonPrimitive(it)
                                            }
                                        )
                                    )
                                    dep is JsonObject ||
                                        boolValue(dep) !=
                                        null -> put(
                                        name,
                                        schemaOrEmpty(
                                            dep, depth
                                        )
                                    )
                                    else -> Unit
                                }
                            }
                        }
                    }
                }
                // enum data hai, andar haath nahi;
                // sirf aakar: suchi ho, khaali na
                // ho, dohra mulya ek baar. Akela
                // mulya suchi me lapet do.
                "enum" -> {
                    val entries = if (value is JsonArray) {
                        value.distinctBy {
                            it.toString()
                        }
                    } else {
                        listOf(value)
                    }
                    if (entries.isNotEmpty()) {
                        put(key, JsonArray(entries))
                    }
                }
                // Data wale khane waisi hi: inke
                // andar schema jaisa dikhne wala
                // hissa bhi mulya hi hai.
                "const", "default", "example" ->
                    put(key, value)
                "examples" -> put(
                    key,
                    if (value is JsonArray) {
                        value
                    } else {
                        JsonArray(listOf(value))
                    }
                )
                // Shabd wale khane: shabd na ho toh
                // hatta hai. format ka ajnabi shabd
                // ("uuid") bhi rehta hai — provider
                // use lete hain, Gemini apni safai
                // me ajnabi format hata deta hai.
                "title", "description", "format",
                "\$comment", "\$id", "\$anchor",
                "\$dynamicAnchor", "\$schema",
                "\$ref", "\$dynamicRef",
                "contentEncoding", "contentMediaType" -> {
                    val word = (value as? JsonPrimitive)
                        ?.takeIf { it.isString }
                        ?.contentOrNull
                    if (!word.isNullOrBlank() ||
                        (word != null && key != "format" &&
                            key != "\$ref" &&
                            key != "\$dynamicRef")
                    ) {
                        put(key, value)
                    }
                }
                // Pattern toota ho toh provider poori
                // maang gira deta hai; bandish chhod
                // dena surakshit hai, tool apni
                // jaanch khud karta hai.
                "pattern" -> {
                    val word = (value as? JsonPrimitive)
                        ?.takeIf { it.isString }
                        ?.contentOrNull
                    if (word != null &&
                        isValidRegex(word)
                    ) {
                        put(key, value)
                    }
                }
                "minimum" -> {
                    if (exclusiveMinBool != true) {
                        minimum?.let { put(key, it) }
                    }
                }
                "maximum" -> {
                    if (exclusiveMaxBool != true) {
                        maximum?.let { put(key, it) }
                    }
                }
                "exclusiveMinimum" -> {
                    val numeric =
                        numericPrimitive(value)
                    when {
                        numeric != null ->
                            put(key, numeric)
                        exclusiveMinBool == true &&
                            minimum != null ->
                            put(key, minimum)
                        else -> Unit
                    }
                }
                "exclusiveMaximum" -> {
                    val numeric =
                        numericPrimitive(value)
                    when {
                        numeric != null ->
                            put(key, numeric)
                        exclusiveMaxBool == true &&
                            maximum != null ->
                            put(key, maximum)
                        else -> Unit
                    }
                }
                "multipleOf" -> {
                    val numeric =
                        numericPrimitive(value)
                    val amount = numeric
                        ?.contentOrNull?.toDoubleOrNull()
                    if (numeric != null &&
                        amount != null && amount > 0
                    ) {
                        put(key, numeric)
                    }
                }
                // Ginati wale khane: ghata-ank ya
                // kata-ank provider nahi leta.
                "minLength", "maxLength", "minItems",
                "maxItems", "minProperties",
                "maxProperties", "minContains",
                "maxContains" -> {
                    nonNegativeInt(value)?.let {
                        put(key, it)
                    }
                }
                "uniqueItems", "readOnly", "writeOnly",
                "deprecated", "nullable" -> {
                    boolValue(value)?.let {
                        put(key, it)
                    }
                }
                "discriminator" -> {
                    // OpenAPI wala khana: propertyName
                    // shabd na ho toh poora khana
                    // kharab hai; mapping me sirf
                    // shabd-se-shabd jodi rehti hai.
                    val obj = value as? JsonObject
                    val propName = (obj?.get(
                        "propertyName"
                    ) as? JsonPrimitive)
                        ?.takeIf { it.isString }
                        ?.contentOrNull
                    if (obj != null &&
                        !propName.isNullOrBlank()
                    ) {
                        putJsonObjectClean(key) {
                            put("propertyName", propName)
                            val mapping = obj["mapping"]
                                as? JsonObject
                            if (mapping != null) {
                                putJsonObjectClean(
                                    "mapping"
                                ) {
                                    for ((from, to) in
                                        mapping) {
                                        if ((to as?
                                                JsonPrimitive)
                                                ?.isString ==
                                            true
                                        ) {
                                            put(from, to)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                "\$vocabulary" -> {
                    if (value is JsonObject) {
                        putJsonObjectClean(key) {
                            for ((name, flag) in value) {
                                boolValue(flag)?.let {
                                    put(name, it)
                                }
                            }
                        }
                    }
                }
                // Ajnabi/extension khana waisa hi —
                // sahi schema ka koi khana is safai
                // me chup-chaap nahi hatta.
                else -> put(key, value)
            }
        }
    }
}

/** buildJsonObject ke andar chhota object jodo. */
private fun kotlinx.serialization.json.JsonObjectBuilder
    .putJsonObjectClean(
        key: String,
        block: kotlinx.serialization.json
            .JsonObjectBuilder.() -> Unit
    ) {
    put(key, buildJsonObject(block))
}

/** Naam -> schema map ki safai. Map hi kharab ho
 *  (shabd/ank) toh khaali map; naam-suchi ho
 *  (properties:["a","b"]) toh har naam khaali
 *  schema ke saath. patternProperties ke naam
 *  regex hain — toota regex wala naam hatta hai,
 *  warna provider poori maang gira deta hai. */
private fun sanitizeSchemaMap(
    value: kotlinx.serialization.json.JsonElement,
    depth: Int,
    regexKeys: Boolean
): JsonObject {
    return when (value) {
        is JsonObject -> JsonObject(
            value.entries
                .filter { entry ->
                    !regexKeys ||
                        isValidRegex(entry.key)
                }
                .associate { entry ->
                    entry.key to schemaOrEmpty(
                        entry.value, depth
                    )
                }
        )
        is JsonArray -> JsonObject(
            value.mapNotNull { entry ->
                (entry as? JsonPrimitive)
                    ?.takeIf { it.isString }
                    ?.contentOrNull
            }.distinct().associateWith {
                buildJsonObject { }
            }
        )
        else -> buildJsonObject { }
    }
}

/** Schema-suchi (anyOf aadi) ki safai: kharab hisse
 *  hat-te hain. false hisse ka matlab "yeh raasta
 *  kabhi nahi" hai — use hataya toh allOf:[false]
 *  ya anyOf:[false] khaali hokar "sab chalega" ban
 *  jata (matlab ulta), aur prefixItems me jagah bhi
 *  sarak jati. Isliye false deny-schema banta hai,
 *  jagah par rehta hai. Prakar-naam wala shabd
 *  ("string") schema ban jata hai, true khaali
 *  schema. */
private fun sanitizeSchemaList(
    value: JsonArray,
    depth: Int
): List<kotlinx.serialization.json.JsonElement> =
    value.mapNotNull { entry ->
        when {
            entry is JsonObject ->
                sanitizeSchemaObject(entry, depth + 1)
            boolValue(entry) == true ->
                buildJsonObject { }
            boolValue(entry) == false ->
                denySchema()
            entry is JsonPrimitive && entry.isString ->
                schemaTypeNames(entry)?.firstOrNull()
                    ?.let { typeName ->
                        buildJsonObject {
                            put("type", typeName)
                        }
                    }
            else -> null
        }
    }

/** "Kuch nahi chalega" wala schema, object aakar
 *  me: bool false kuch provider nahi lete, par
 *  {"not":{}} har jagah wahi matlab deta hai.
 *  Gemini ki safai not/allOf/anyOf aadi allowlist
 *  se bahar rakh kar hata deti hai, isliye waha
 *  isse 400 nahi banta. */
private fun denySchema(): JsonObject =
    buildJsonObject {
        put("not", buildJsonObject { })
    }

/** Ek schema jagah (items, contains aadi) ki safai;
 *  aakar bilkul kharab ho toh null — bulane wala
 *  khana hata dega. Bool schema object ban jata hai
 *  (additionalProperties wala bool upar alag se
 *  bacha rehta hai, wahi pakka andaaz hai; baaki
 *  jagah bool schema kuch provider nahi lete):
 *  true khaali schema ("sab chalega"), false
 *  deny-schema ("kuch nahi chalega") — dono ko
 *  khaali banana false ka matlab ulta kar deta tha.
 *  Prakar-naam wala shabd schema ban jata hai. */
private fun schemaOrNull(
    value: kotlinx.serialization.json.JsonElement,
    depth: Int
): kotlinx.serialization.json.JsonElement? {
    return when {
        value is JsonObject ->
            sanitizeSchemaObject(value, depth + 1)
        boolValue(value) == true ->
            buildJsonObject { }
        boolValue(value) == false ->
            denySchema()
        value is JsonPrimitive && value.isString ->
            schemaTypeNames(value)?.firstOrNull()
                ?.let { typeName ->
                    buildJsonObject {
                        put("type", typeName)
                    }
                }
        else -> null
    }
}

private fun schemaOrEmpty(
    value: kotlinx.serialization.json.JsonElement,
    depth: Int
): kotlinx.serialization.json.JsonElement =
    schemaOrNull(value, depth) ?: buildJsonObject { }

/** "if" wala hissa schema ban sakta hai kya —
 *  false/kharab ho toh then/else bhi hat-te hain. */
private fun isUsableSchemaShape(
    value: kotlinx.serialization.json.JsonElement?
): Boolean = when {
    value is JsonObject -> true
    boolValue(value) == true -> true
    value is JsonPrimitive && value.isString ->
        schemaTypeNames(value)?.isNotEmpty() == true
    else -> false
}

/** Naam-suchi: suchi me sirf shabd, dohra ek baar;
 *  akela shabd ek-naam ki suchi. Aakar kharab ho
 *  toh null. */
private fun stringList(
    value: kotlinx.serialization.json.JsonElement
): List<String>? = when (value) {
    is JsonArray -> value.mapNotNull { entry ->
        (entry as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.contentOrNull
    }.distinct()
    is JsonPrimitive -> if (value.isString) {
        listOfNotNull(value.contentOrNull)
    } else {
        null
    }
    else -> null
}

/** Ank wala khana: asal ank waisa hi; shabd me
 *  chipka ank ("5") ank ban jata hai; baaki null. */
private fun numericPrimitive(
    value: kotlinx.serialization.json.JsonElement?
): JsonPrimitive? {
    val primitive = value as? JsonPrimitive ?: return null
    val word = primitive.contentOrNull ?: return null
    if (!primitive.isString) {
        val amount = word.toDoubleOrNull()
        return if (amount != null && amount.isFinite()) {
            primitive
        } else {
            null
        }
    }
    val trimmed = word.trim()
    trimmed.toLongOrNull()?.let {
        return JsonPrimitive(it)
    }
    val amount = trimmed.toDoubleOrNull()
    return if (amount != null && amount.isFinite()) {
        JsonPrimitive(amount)
    } else {
        null
    }
}

/** Ginati wala khana: ghata-na-ho, kata-na-ho ank
 *  hi chalega; "5"/5.0 bhi 5 ban jata hai. */
private fun nonNegativeInt(
    value: kotlinx.serialization.json.JsonElement
): Int? {
    val primitive = value as? JsonPrimitive ?: return null
    val amount = primitive.contentOrNull?.trim()
        ?.toDoubleOrNull() ?: return null
    if (!amount.isFinite() || amount < 0 ||
        amount > Int.MAX_VALUE ||
        amount != kotlin.math.floor(amount)
    ) {
        return null
    }
    return amount.toInt()
}

/** Haan/na wala khana: asal bool, ya chipka shabd
 *  "true"/"false"; baaki null. */
private fun boolValue(
    value: kotlinx.serialization.json.JsonElement?
): Boolean? {
    val primitive = value as? JsonPrimitive ?: return null
    return when (primitive.contentOrNull
        ?.trim()?.lowercase()) {
        "true" -> true
        "false" -> false
        else -> null
    }
}

/** Regex bandhta hai kya. Provider ka regex andaaz
 *  thoda alag ho sakta hai — jo yaha na bandhe woh
 *  bandish chhod dena maang girane se behtar hai. */
private fun isValidRegex(pattern: String): Boolean =
    try {
        java.util.regex.Pattern.compile(pattern)
        true
    } catch (ignored: Throwable) {
        false
    }

/** JSON teh ginati — string ke andar ke bandhi
 *  nishan nahi ginte. Seema paar hote hi ruk jata
 *  hai, poora schema scan nahi hota. */
// Stream/plain JSON teh ki seema: isse gehra
// jawab parse ki recursion stack gira sakta
// tha. Asal provider jawab isse kahin kam
// gehra hota hai.
internal const val MAX_JSON_DEPTH = 512

internal fun jsonNestingDepth(raw: String, limit: Int): Int {
    var depth = 0
    var deepest = 0
    var inString = false
    var escaped = false
    for (ch in raw) {
        if (inString) {
            when {
                escaped -> escaped = false
                ch == '\\' -> escaped = true
                ch == '"' -> inString = false
            }
            continue
        }
        when (ch) {
            '"' -> inString = true
            '{', '[' -> {
                depth++
                if (depth > deepest) {
                    deepest = depth
                    if (deepest > limit) {
                        return deepest
                    }
                }
            }
            '}', ']' -> if (depth > 0) depth--
        }
    }
    return deepest
}

/** §479: parse se pehle ek-line teh jaanch —
 *  login/catalog/SSE site isse chhoot gaye the;
 *  65KB me ~32k teh ban StackOverflow de sakti
 *  thi, catch(Throwable) par bharosa nahi. */
internal fun jsonTooDeep(raw: String): Boolean =
    jsonNestingDepth(raw, MAX_JSON_DEPTH) >
        MAX_JSON_DEPTH

/**
 * Server ke JSON ka aakar bharosemand nahi hai: string wale
 * khane me object/array aa jaye toh `jsonPrimitive` phenk
 * deta tha — woh ModelCallException nahi tha, isliye
 * retry/backup-key/wajah-wali line wala jaal bypass hokar
 * kachchi galti chat tak jati thi, aur saath aaya sahi
 * text/tool bhi kho jata tha. Ajnabi aakar = khaali maano,
 * baaki jawab aaram se aage badhe.
 */
fun kotlinx.serialization.json.JsonElement?.primitiveContent(): String? =
    (this as? JsonPrimitive)?.contentOrNull

fun kotlinx.serialization.json.JsonElement?.primitiveInt(): Int? =
    (this as? JsonPrimitive)?.intOrNull

/**
 * Ek hi jawab me do tool maangon ki id ek jaise aa jaye
 * (kuch proxy har maang ko "call_0" dete hain) toh agle
 * round me do tool_result ek hi id par jate the aur
 * server 400 deta tha — poora turn wahi atak jata tha.
 * Dohri id ko alag nishan do; badli hui id server ki
 * di hui nahi rehti (Gemini echo wala jaal).
 */
fun List<ToolCall>.withUniqueIds(): List<ToolCall> {
    // Server-id wala ek hi call dohra aaye (proxy
    // replay / terminal ke baad dohra chunk) toh woh
    // ek hi maang hai — pehle dusri ki id badal kar
    // dohra kaam pakka chal jata tha (bina-anumati
    // tool chup-chaap do baar). Bina server-id wale
    // ek-jaise call asal parallel ho sakte hain,
    // woh achhute rahenge.
    // Hadd-bada naam/id (server kachra) history/
    // tool-natije ko phulayega — seema paar maang
    // invalid nishan ke saath rahegi, chalegi nahi,
    // aur rakha roop kata hua hi hoga. Kata id
    // server ka diya nahi rehta.
    val capped = map { call ->
        if (call.name.length <= 256 &&
            call.id.length <= 512
        ) {
            call
        } else {
            call.copy(
                id = call.id.take(512),
                name = call.name.take(256),
                argumentsJson = "{}",
                argumentsValid = false,
                idFromServer = false
            )
        }
    }
    // Server id hi pehchan hai: wahi id alag
    // naam/args ke saath dohra aaye toh bhi woh
    // ek hi maang hai (proxy replay) — pehli
    // bachegi, dusri chalegi nahi. Pehle naam+
    // args alag hon toh dusri ki id badal kar
    // dohra kaam chal jata tha.
    val seenServerIds = mutableSetOf<String>()
    val deduped = capped.filter { call ->
        !call.idFromServer || seenServerIds.add(call.id)
    }
    val seen = mutableSetOf<String>()
    return deduped.mapIndexed { index, call ->
        if (seen.add(call.id)) {
            call
        } else {
            val base = call.id.take(500)
            var candidate = base + "_" + index
            var extra = 2
            while (!seen.add(candidate)) {
                candidate = base + "_" + index + "_" + extra++
            }
            call.copy(id = candidate, idFromServer = false)
        }
    }
}

/**
 * Ek koshish ka generation nishan, bulane wale ke
 * paas rehta hai: client ke andar ka StreamStallGuard
 * kataav (watchdog cancel) par bulane wale ko dikhta
 * hi nahi tha, isliye aux watchdog generation shuru
 * hone ke baad bhi agla raasta/chaabi chala deta tha
 * (dohra kharcha). [started]: server kaam shuru kar
 * chuka (2xx/asal event/soch/tool tukda). Samay-
 * nishan adrishya pragati (soch/tool) ka bhi hai,
 * taaki watchdog use pragati gine. Ping/keepalive
 * isme nahi aata.
 */
class GenerationSignal {
    val started = AtomicBoolean(false)
    val lastProgressNs = AtomicLong(System.nanoTime())

    fun markStarted() {
        started.set(true)
        lastProgressNs.set(System.nanoTime())
    }

    fun progressed() {
        markStarted()
    }
}

interface ModelClient {
    suspend fun streamChat(
        baseUrl: String,
        apiKey: String,
        model: String,
        messages: List<ChatMessage>,
        tools: List<ToolSpec> = emptyList(),
        // Koshish ka generation nishan (upar dekho);
        // null ho toh purana bartav.
        signal: GenerationSignal? = null,
        // Login raaste par: tijori me abhi stored
        // refresh token ka hash (khaali = login nahi
        // hai). Tasveer purani ho (logout/account
        // badal gaya ho) toh purana token POST/cache/
        // jawab me wapas nahi jayega. Null = jaanch
        // nahi (key wale raaste / taaza login).
        storedLoginHash: (() -> String)? = null,
        // Jawab ki adhiktam lambai (token); null =
        // seema bhejni hi nahi, purana bartav. Sirf
        // peeche wali chhoti (aux) call seema deti
        // hai, asal chat kabhi nahi (§413a).
        maxOutputTokens: Int? = null,
        onDelta: (String) -> Unit
    ): ChatResult
}

/**
 * Slow-drip jaal: readTimeout har tukde par taaza ho jata hai,
 * isliye server sirf keepalive/ping bhejta rahe toh stream
 * kabhi nahi rukti aur turn (agent taala samet) phansa rehta
 * hai. Do seemayein alag hain: khaamoshi-seema kisi bhi
 * event (ping/queued samet) se taaza hoti hai — lambi soch
 * ping ke sahare chalti rahegi, pehle woh 300s par katkar
 * dobara call (quota) kha jati thi. Kul seema (overall)
 * har haal me bandhti hai — ping/drip par stream bina
 * seema nahi phansegi.
 */
class StreamStallGuard(
    private val stallLimitMs: Long = STALL_LIMIT_MS,
    private val overallLimitMs: Long = OVERALL_LIMIT_MS,
    private val signal: GenerationSignal? = null
) {
    // Monotonic ghadi: phone ki ghadi peeche/aage set
    // ho toh wall-clock seema badh/ghat jati thi —
    // asal lambi soch kat sakti thi ya atki stream
    // bina seema chal sakti thi.
    private val startNs = System.nanoTime()
    private var lastAliveNs = startNs
    private var lastProgressNs = startNs

    /**
     * Server ne kaam shuru kar diya hai kya (asal event/
     * soch/tool tukda aaya) — sirf ping/keepalive isme
     * nahi ginna jata. Shuru hone ke baad asthaayi galti
     * par wahi maang dobara bhejna dohra kharcha hai,
     * isliye retry jaal yahi nishan padhta hai
     * (ModelFallback dekho).
     */
    var generationStarted: Boolean = false
        private set

    /** Koi bhi event aaya (ping/queued samet): server
     *  zinda hai, khaamoshi-seema taaza. Asal pragati
     *  nahi hai — lambi soch/queue ping ke sahare
     *  stall jaal me nahi phansegi, par kul seema
     *  (overall) use phir bhi bandhegi. */
    fun alive() {
        lastAliveNs = System.nanoTime()
    }

    /** Asal event aaya: kaam shuru, par jawab ka tukda
     *  abhi nahi (message_start/created/queued aadi). */
    fun markStarted() {
        alive()
        generationStarted = true
        signal?.markStarted()
    }

    fun progressed() {
        alive()
        lastProgressNs = lastAliveNs
        generationStarted = true
        signal?.progressed()
    }

    /** Kul seema paar: 1 akshar/299s wala drip bhi
     *  yahi rukega, chahe har tukda pragati lage. */
    fun overallExceeded(): Boolean =
        (System.nanoTime() - startNs) /
            1_000_000L > overallLimitMs

    fun stalled(): Boolean =
        overallExceeded() ||
            (System.nanoTime() - lastAliveNs) /
            1_000_000L > stallLimitMs

    companion object {
        const val STALL_LIMIT_MS = 300_000L

        // Ek stream ki kul seema (20 minute): asal
        // lambi soch ke liye badi, par drip/keepalive
        // par bina seema phansna band.
        const val OVERALL_LIMIT_MS = 1_200_000L
    }
}

/**
 * SSE data ek se zyada `data:` line me kata aa sakta hai
 * (SSE ka asal niyam hi hai) — pehle har line alag JSON
 * samajh kar parse hoti thi, kata hissa chup-chaap gir
 * jata tha aur jawab khaali/aadha lagta tha. Yeh stream
 * kata data jod kar ek line banata hai. Poora JSON ek hi
 * line me aaye toh turant aage jata hai (streaming me der
 * nahi); sirf kata hissa agle tukde ka intezaar karta hai.
 * Shuru ka BOM aur `data :` wala roop bhi saaf hota hai.
 * Saada (bina-stream) JSON linein waisi hi aage jati hain.
 */
class SseReassemblingInputStream(
    private val underlying: InputStream
) : InputStream() {
    private var current: ByteArrayInputStream? = null
    private val queued = ArrayDeque<String>()
    private var pendingData: StringBuilder? = null
    private var firstLine = true
    private var eof = false

    // Kata JSON poora hua ya nahi — incremental scanner.
    // Pehle har tukde par poora jama data copy + parse
    // hota tha: dushman server har tukda band-nishan
    // par khatm kare ({"x":" ke baad baar-baar }) toh
    // chaukor samay me thread phansa rehta tha. Ab
    // sirf naye akshar scan hote hain (kul O(n)), aur
    // pakki parse sirf ek baar, poora hone par.
    private var scanDepth = 0
    private var scanInString = false
    private var scanEscaped = false
    private var scanStarted = false
    private var scanPoisoned = false
    // Teh seema (MAX_JSON_DEPTH) paar: jama data
    // client tak jayega hi nahi — wahan parse
    // recursion stack gira sakti thi. Tukda
    // chup-chaap girta hai, stream aage chalti
    // hai (kharab tukde wala purana bartav).
    private var scanDropped = false

    // §478: phenke gaye (teh-seema paar) tukdo ki
    // kul ginati. Woh client tak jate hi nahi, isliye
    // client ki kul stream seema (MAX_STREAM_TOTAL)
    // unhe gin hi nahi pati thi — server baar-baar
    // gehre tukde bhej kar bina seema bandwidth/CPU
    // kha sakta tha, turn sirf ghadi par rukta tha.
    // Kul phenka data pending-seema se bada ho toh
    // wahi IOException jo bade pending par aata hai.
    private var droppedCharsTotal = 0L

    private fun resetScan() {
        scanDepth = 0
        scanInString = false
        scanEscaped = false
        scanStarted = false
        scanPoisoned = false
        scanDropped = false
    }

    /**
     * Naye tukde ke akshar scan karo. Poora JSON ban
     * gaya ho (depth wapas 0, string band, baad me
     * sirf khaali jagah) toh true — bulane wala ek
     * pakki parse karke bhejega. Depth 0 ke baad
     * asal akshar aaye toh koi jod valid JSON nahi
     * bana sakta: poisoned, fir kabhi reparse nahi
     * (blank/EOF par jama data waisa hi jayega,
     * client use chhod dega — purana bartav).
     */
    private fun scanPiece(piece: String): Boolean {
        if (scanPoisoned) return false
        for (ch in piece) {
            if (scanInString) {
                when {
                    scanEscaped -> scanEscaped = false
                    ch == '\\' -> scanEscaped = true
                    ch == '"' -> scanInString = false
                }
                continue
            }
            if (!scanStarted) {
                if (ch.isWhitespace()) continue
                scanStarted = true
            } else if (scanDepth == 0) {
                if (ch.isWhitespace()) continue
                scanPoisoned = true
                return false
            }
            when (ch) {
                '"' -> scanInString = true
                '{', '[' -> {
                    scanDepth++
                    if (scanDepth > MAX_JSON_DEPTH) {
                        scanPoisoned = true
                        scanDropped = true
                        return false
                    }
                }
                '}', ']' -> {
                    scanDepth--
                    if (scanDepth < 0) {
                        scanPoisoned = true
                        return false
                    }
                }
            }
        }
        return scanStarted && scanDepth == 0 &&
            !scanInString && !scanPoisoned
    }

    /**
     * Scanner poora bole toh ek pakki parse: safal
     * ho toh jama data bhej do, asafal ({]} jaisa
     * ulta bandhan) ho toh poisoned — aage ke tukde
     * judte rahenge par reparse kabhi nahi hoga.
     */
    private fun confirmAndFlush(): Boolean {
        val pending = pendingData ?: return false
        return try {
            Json.parseToJsonElement(
                pending.toString().trim()
            )
            flushPending()
            true
        } catch (ignored: Throwable) {
            scanPoisoned = true
            false
        }
    }

    /** Pehla tukda JSON-jaisa hai hi nahi toh seedha bhejo. */
    private fun isPlainData(data: String): Boolean {
        val trimmed = data.trim()
        return trimmed == "[DONE]" ||
            (!trimmed.startsWith("{") &&
                !trimmed.startsWith("["))
    }

    private fun emit(line: String) {
        queued.addLast(line)
    }

    private fun flushPending() {
        // Teh-seema paar wala tukda phenko, bhejo
        // mat (scanDropped dekho).
        if (scanDropped) {
            droppedCharsTotal +=
                pendingData?.length ?: 0
            pendingData = null
            resetScan()
            if (droppedCharsTotal >
                MAX_PENDING_DATA_CHARS
            ) {
                throw IOException(
                    "SSE data seema se bada hai " +
                        "($MAX_PENDING_DATA_CHARS akshar)"
                )
            }
            return
        }
        pendingData?.let {
            emit("data: " + it.toString())
        }
        pendingData = null
        resetScan()
    }

    /**
     * Ek kachchi line seema-band, deadline ke saath.
     * BoundedRead.line wahi aakar rakhta hai, par usme
     * samay ki seema nahi hai: server adhura data tukda
     * (ya bina newline ke byte) dheere-dheere bhejta
     * rahe toh har byte par readTimeout taaza ho jata
     * tha, taiyaar line kabhi banti hi nahi thi, aur
     * bulane wale ka StreamStallGuard jaanchne ka mauka
     * hi nahi pata tha — turn bina seema phansa rehta
     * tha. Deadline wahi hai jo khaamoshi par
     * readTimeout/stall guard deta hai, isliye asal
     * lambi soch par naya nuksan nahi.
     */
    private fun readRawLine(deadlineNs: Long): String? {
        val limit = BoundedRead.MAX_STREAM_LINE_BYTES
        val out = ByteArrayOutputStream(minOf(limit, 8192))
        // Kachche byte bhi gino: '\r' seema me gin ta
        // hi nahi tha — server sirf '\r' bheje toh
        // line kabhi banti hi nahi thi, cap kabhi
        // lagta hi nahi tha (BoundedRead wala jaal).
        var raw = 0
        while (true) {
            val b = underlying.read()
            if (System.nanoTime() > deadlineNs) {
                throw IOException(
                    "server jawab nahi de raha"
                )
            }
            if (b >= 0 && ++raw > limit + 1) {
                throw IOException(
                    "Stream line seema se badi hai"
                )
            }
            if (b < 0) {
                return if (out.size() == 0) {
                    null
                } else {
                    String(
                        out.toByteArray(),
                        StandardCharsets.UTF_8
                    )
                }
            }
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (out.size() >= limit) {
                    throw IOException(
                        "Stream line seema se badi hai"
                    )
                }
                out.write(b)
            }
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }

    /** Agli taiyaar line queue me dalo; false = EOF. */
    private fun fill(): Boolean {
        // Poori fill ki ek deadline: kata data kitne
        // bhi tukdo me aaye, taiyaar line seema ke andar
        // banni chahiye (upar readRawLine dekho).
        val deadlineNs = System.nanoTime() +
            StreamStallGuard.STALL_LIMIT_MS * 1_000_000L
        while (queued.isEmpty()) {
            if (eof) {
                flushPending()
                return queued.isNotEmpty()
            }
            val raw = readRawLine(deadlineNs)
            if (raw == null) {
                eof = true
                continue
            }
            var line = raw
            if (firstLine) {
                firstLine = false
                line = line.removePrefix("\uFEFF")
            }
            // §420: poora trim() kata-JSON tukde ka
            // arth-wala trailing space kha jata tha
            // ("hello " + "world" = "helloworld", tool
            // path bhi bigad sakta tha). Sirf aage ki
            // jagah hatao, peeche ka akshar bacha rahe.
            val trimmed = line.trimStart()
            val dataPayload = when {
                trimmed.startsWith("data:") ->
                    trimmed.removePrefix("data:")
                trimmed.startsWith("data :") ->
                    trimmed.removePrefix("data :")
                else -> null
            }
            if (dataPayload != null) {
                val piece = dataPayload.removePrefix(" ")
                val pending = pendingData
                if (pending == null) {
                    if (isPlainData(piece)) {
                        emit("data: " + piece)
                    } else {
                        pendingData = StringBuilder(piece)
                        resetScan()
                        val complete = scanPiece(piece)
                        if (complete) {
                            confirmAndFlush()
                        }
                        // Poora na ho aur seema paar ho
                        // toh wahi galti jo pehle aati thi.
                        val still = pendingData
                        if (still != null &&
                            still.length >
                            MAX_PENDING_DATA_CHARS
                        ) {
                            pendingData = null
                            resetScan()
                            throw IOException(
                                "SSE data seema se bada hai " +
                                    "($MAX_PENDING_DATA_CHARS akshar)"
                            )
                        }
                    }
                } else {
                    // Kata JSON jodo — beech me koi akshar
                    // nahi, warna string ke andar kata
                    // hissa kharab ho jata.
                    pending.append(piece)
                    // Jama kata data seema-band: kharab/
                    // dushman server adhure tukde bhejta
                    // rahe toh yeh bina seema badhta tha
                    // aur memory phul jati thi. Seema paar
                    // ho toh wahi IOException jo lambi
                    // stream line par aata hai — upar wala
                    // jaal use saaf galti bana dega.
                    if (pending.length > MAX_PENDING_DATA_CHARS) {
                        pendingData = null
                        resetScan()
                        throw IOException(
                            "SSE data seema se bada hai " +
                                "($MAX_PENDING_DATA_CHARS akshar)"
                        )
                    }
                    if (scanPiece(piece)) {
                        confirmAndFlush()
                    }
                }
            } else {
                // Blank/event/comment/plain line: kata data
                // pehle bahar, phir yeh line waisi hi.
                flushPending()
                emit(line)
            }
        }
        return true
    }

    override fun read(): Int {
        while (true) {
            current?.let {
                val b = it.read()
                if (b >= 0) return b
                current = null
            }
            if (!fill()) return -1
            val line = queued.removeFirst()
            current = ByteArrayInputStream(
                (line + "\n").toByteArray(StandardCharsets.UTF_8)
            )
        }
    }

    override fun close() {
        try { underlying.close() } catch (ignored: Throwable) {}
    }

    private companion object {
        /** Jama kata SSE data ki seema (akshar). Ek asal
         *  tukda isse kahin chhota hota hai; seema sirf
         *  bina-ruke adhure tukdo wali bheed rokne ke
         *  liye hai. */
        const val MAX_PENDING_DATA_CHARS = 2_000_000
    }
}

/**
 * Usage ginati ank me bhi aati hai, kabhi shabd ("123")
 * me bhi — dono padho, warna hisaab chup-chaap khaali
 * reh jata tha.
 */
fun usageInt(element: kotlinx.serialization.json.JsonElement?): Int? {
    val primitive = element as? JsonPrimitive ?: return null
    return primitive.contentOrNull?.trim()?.toIntOrNull()
}

/** Chaaro provider ke readUsage jo khane padhte hain. */
private val ERROR_USAGE_KEYS = setOf(
    "prompt_tokens", "input_tokens",
    "completion_tokens", "output_tokens",
    "total_tokens", "totalTokens",
    "cache_creation_input_tokens",
    "cache_read_input_tokens",
    "promptTokenCount", "candidatesTokenCount",
    "thoughtsTokenCount", "totalTokenCount"
)

/**
 * HTTP non-2xx error body me usage khane hon toh woh
 * object nikalo — server aam taur par waha usage
 * bhejta nahi, par kuch gateway/proxy bhej dete hain
 * aur woh asal kharcha hisaab se gum ho jata tha.
 *
 * Sirf pehchan wale khane (upar suchi) jinme asal
 * ginati (>= 0) ho, wahi object milta hai — ulti/
 * ajnabi aakar wali ginati khaali hai, bantwara
 * andaaz kabhi nahi banta (sirf kul ho toh
 * UsageLedger ka total_only raasta). Lapete roop
 * sab dekhe jate hain: root, {response:{...}}
 * (ChatGPT/Code Assist), {error:{...}} aur
 * {message:{...}} ke andar ka usage/usageMetadata.
 * Body SSE tukdo me aayi ho (data: line) toh woh
 * bhi. Ek call ke kai roop aa jayein toh bulane
 * wala apne readUsage se kram se lagata hai —
 * woh assignment hai, jod nahi, isliye dohra
 * khana do baar nahi judta.
 *
 * Parse fail/ajnabi aakar par khaali suchi: asal
 * HTTP galti waisi hi aage jayegi, yeh jaal use
 * kabhi nahi dhakta. Sirf ank niklte hain — body
 * ka koi shabd hisaab/log me nahi jata.
 */
internal fun errorBodyUsageObjects(
    raw: String
): List<JsonObject> {
    if (raw.isBlank()) return emptyList()
    // Gehra error-body parse stack na giraye.
    if (jsonNestingDepth(raw, MAX_JSON_DEPTH) >
        MAX_JSON_DEPTH
    ) {
        return emptyList()
    }
    return try {
        val json = Json { ignoreUnknownKeys = true }
        val roots = mutableListOf<JsonObject>()
        try {
            (json.parseToJsonElement(raw) as? JsonObject)
                ?.let { roots.add(it) }
        } catch (ignored: Throwable) {
            // Saada JSON nahi — neeche SSE data: linein.
        }
        if (roots.isEmpty()) {
            for (line in raw.lineSequence()) {
                val data = line.trim()
                    .removePrefix("data:").trim()
                if (data.isEmpty() || data == "[DONE]") {
                    continue
                }
                try {
                    (json.parseToJsonElement(data)
                        as? JsonObject)
                        ?.let { roots.add(it) }
                } catch (ignored: Throwable) {
                    // Ajnabi line chhodo, baaki dekho.
                }
            }
        }
        val found = mutableListOf<JsonObject>()
        fun addUsageOf(holder: JsonObject?) {
            if (holder == null) return
            (holder["usage"] as? JsonObject)
                ?.let { found.add(it) }
            (holder["usageMetadata"] as? JsonObject)
                ?.let { found.add(it) }
        }
        for (root in roots) {
            // Root par seedhe token khane hon toh woh
            // pehle; lapeta usage baad me aakar wahi
            // khana asal ginati se badal dega.
            found.add(root)
            addUsageOf(root)
            val response =
                root["response"] as? JsonObject
            addUsageOf(response)
            addUsageOf(root["error"] as? JsonObject)
            addUsageOf(
                response?.get("error") as? JsonObject
            )
            addUsageOf(root["message"] as? JsonObject)
        }
        found.filter { candidate ->
            ERROR_USAGE_KEYS.any { key ->
                (usageInt(candidate[key]) ?: -1) >= 0
            }
        }
    } catch (ignored: Throwable) {
        emptyList()
    }
}

/** Provider ka prakar — taar (wire) ka andaaz tay karta hai. */
enum class ProviderKind(val id: String, val label: String) {
    OPENAI_COMPAT("openai", "OpenAI-compatible"),
    ANTHROPIC("anthropic", "Anthropic (Claude)"),
    GEMINI("gemini", "Google Gemini"),
    // Google login wala raasta (Antigravity jaisa): key
    // nahi, user ke Google account login se Gemini.
    // Snapshot ke apiKey khane me refresh token aata hai
    // aur sirf GoogleLogin/GeminiClient use chhuta hai.
    GOOGLE_LOGIN("google-login", "Google login"),
    // ChatGPT login wala raasta (Rin wala andaaz): key
    // nahi, user ke ChatGPT account login se model.
    // Snapshot ke apiKey khane me refresh token aata hai
    // aur sirf ChatGptLogin/ChatGptClient use chhuta hai.
    CHATGPT_LOGIN("chatgpt-login", "ChatGPT login");

    companion object {
        fun fromId(id: String): ProviderKind? =
            entries.firstOrNull { it.id == id.trim().lowercase() }

        /**
         * URL se prakar pehchano — sirf tab jab user ne khud
         * prakar na chuna ho. Stored chunav hamesha jeetega.
         */
        fun detect(baseUrl: String): ProviderKind {
            // Sirf asal host dekho — raaste/query me "anthropic.com"
            // likha hone se (proxy pata, nakli sub-domain jaise
            // anthropic.com.evil.com) galat wire chun liya jata tha
            // aur chat bina wajah toot-ti thi.
            val host = hostOf(baseUrl)
            return when {
                host == "anthropic.com" ||
                    host.endsWith(".anthropic.com") -> ANTHROPIC
                host == "generativelanguage.googleapis.com" -> GEMINI
                else -> OPENAI_COMPAT
            }
        }

        private fun hostOf(baseUrl: String): String {
            val trimmed = baseUrl.trim().lowercase()
            val afterScheme = trimmed.substringAfter("://", trimmed)
            // userinfo (naam@) aur port/raasta/query hatao.
            val authority = afterScheme
                .substringBefore('/').substringBefore('?')
                .substringBefore('#').substringAfterLast('@')
            return authority.substringBefore(':').trimEnd('.')
        }
    }
}

/**
 * Server ki galti ka saar — sirf message nahi, wajah ke
 * code bhi. Pehle teeno client sirf `error.message` rakhte
 * the; asal pehchan wale code kat jate the:
 * Gemini ka `status`/`details[].reason`
 * (PERMISSION_DENIED, API_KEY_INVALID, RESOURCE_EXHAUSTED),
 * OpenAI ka `type`/`code` (insufficient_quota),
 * Anthropic ka `type` (overloaded_error, authentication_error).
 * Unhi code par aage ke jaal chalte hain — backup key,
 * dobara koshish, aur chat me wajah-wali line. Code sirf
 * surakshit aakar (akshar/ank/_.-) me, seema-band judte hain;
 * message bhi 300 akshar par kata rehta hai. Yeh saar chat
 * me seedha kabhi nahi jata — errorLine use saaf boli me
 * badal deta hai.
 */
object ProviderErrorText {

    private val json = Json { ignoreUnknownKeys = true }

    // Server ke apne shabdon me ghusa "retry-after:"
    // hamara tag nahi hai: use tod do, warna server
    // manchaaha rukne ka samay ghusa kar dobara
    // koshish rukwa/talwa sakta tha. Asal tag sirf
    // neeche wala hai, sandesh ke bilkul aakhir me.
    private fun neutraliseRetryAfter(text: String): String =
        text.replace(
            Regex("retry-after:", RegexOption.IGNORE_CASE),
            "retry-after :"
        )

    fun extract(raw: String): String {
        if (raw.isBlank()) return "koi wajah nahi mili"
        if (jsonNestingDepth(raw, MAX_JSON_DEPTH) >
            MAX_JSON_DEPTH
        ) {
            return neutraliseRetryAfter(
                scrubBareProviderKeys(
                    CrashRecorder.cleanMessage(raw)
                ).take(300)
            )
        }
        return try {
            val parsed = json.parseToJsonElement(raw).jsonObject
            // Google login (Code Assist) ka jawab lapeta
            // aata hai: {response:{error:{...}}} — andar
            // wala hi asal galti hai. Na kholo toh wajah
            // ke code aur RetryInfo.retryDelay dono kat
            // jate the aur rukne ka samay maane bina
            // dobara call quota aur jalati thi.
            val root = (parsed["response"] as? JsonObject)
                ?.takeIf { it["error"] != null } ?: parsed
            val error = root["error"]
            val errorObject = error as? JsonObject
            val message = (errorObject?.get("message")
                as? JsonPrimitive)?.contentOrNull
                ?: (error as? JsonPrimitive)?.contentOrNull
                ?: (root["message"] as? JsonPrimitive)
                    ?.contentOrNull
                ?: raw.take(300)
            val tags = mutableListOf<String>()
            fun tag(value: String?) {
                val clean = value?.trim().orEmpty()
                if (clean.length in 2..64 &&
                    clean.all {
                        it.isLetterOrDigit() || it == '_' ||
                            it == '-' || it == '.'
                    } && tags.size < 4
                ) {
                    // Tag wahi aakar rakhe jo aage ke jaal
                    // pehchante hain: beech-stream error me
                    // sirf ank-code ("429") aaye toh woh
                    // "[http 429]" bane — hasErrorTag use
                    // waisa hi padhta hai aur wajah-wali
                    // line bhi "http 429" pehchanti hai,
                    // pehle woh aam "jawab atak gaya" me
                    // girta tha. Anthropic/OpenAI ke
                    // api_error/server_error aur Google ke
                    // INTERNAL ka matlab wahi hai jo
                    // "internal error" nishan ka hai;
                    // model_not_found par bhi wahi baat.
                    val rendered = when {
                        clean.length == 3 &&
                            clean.all { it.isDigit() } &&
                            clean.toInt() in 100..599 ->
                            "http $clean"
                        clean.equals("api_error", true) ||
                            clean.equals("server_error", true) ||
                            clean.equals("internal_error", true) ||
                            clean.equals("internal", true) ->
                            "$clean internal error"
                        clean.equals("model_not_found", true) ->
                            "$clean model not found"
                        clean.equals(
                            "content_policy_violation", true
                        ) -> "$clean safety-block"
                        else -> clean
                    }
                    if (rendered !in tags) tags.add(rendered)
                }
            }
            for (source in listOfNotNull(errorObject, root)) {
                for (field in listOf("status", "type", "code", "reason")) {
                    tag(
                        (source[field] as? JsonPrimitive)
                            ?.contentOrNull
                    )
                }
            }
            // Gemini: asal reason details ke andar hota hai.
            var retryAfter: Int? = null
            (errorObject?.get("details") as? JsonArray)
                ?.forEach { detail ->
                    val detailObject = detail as? JsonObject
                    tag(
                        (detailObject?.get("reason")
                            as? JsonPrimitive)?.contentOrNull
                    )
                    // Gemini 429 me RetryInfo.retryDelay
                    // ("34s") batata hai kitna rukna hai —
                    // pehle woh kat jata tha aur 2-5 second
                    // me dobara call jaakar quota aur
                    // jaldi khatm hota tha.
                    if (retryAfter == null) {
                        retryAfter = parseRetryDelay(
                            (detailObject?.get("retryDelay")
                                as? JsonPrimitive)?.contentOrNull
                        )
                    }
                }
            if (retryAfter == null) {
                for (source in listOfNotNull(errorObject, root)) {
                    for (field in listOf(
                        "retry_after", "retryAfter", "retryDelay"
                    )) {
                        val value = (source[field]
                            as? JsonPrimitive)?.contentOrNull
                        retryAfter = parseRetryDelay(value)
                            ?: value?.trim()?.toDoubleOrNull()
                                ?.takeIf { it >= 0 }
                                ?.let {
                                    kotlin.math.ceil(it).toInt()
                                }
                        if (retryAfter != null) break
                    }
                    if (retryAfter != null) break
                }
            }
            // Server galti ke shabdon me key/token ghuma
            // kar wapas bhej sakta hai (tasveer/suchi
            // wale raaston par yeh jaal pehle se hai) —
            // saar ModelCallException me jata hai, waha
            // se wajah-wali line/crash report tak ja
            // sakta hai, isliye yahi rahasya-saaf karo.
            // Wajah ke code (api_key_invalid aadi) isse
            // kat-te nahi: jaal sirf mulya wala hissa
            // (bearer/key= ke baad) band karta hai.
            val base = neutraliseRetryAfter(
                scrubBareProviderKeys(
                    CrashRecorder.cleanMessage(message)
                ).take(300)
            )
            val withTags = if (tags.isEmpty()) {
                base
            } else {
                base + " [" + tags.joinToString(" ") + "]"
            }
            val cappedRetry = retryAfter?.coerceIn(0, 3600)
            if (cappedRetry == null) {
                withTags
            } else {
                withTags + " [retry-after:${cappedRetry}s]"
            }
        } catch (ignored: Throwable) {
            // JSON na bane toh kachcha jawab bhi waisa
            // hi nahi jayega — usi me ghumayi key ho
            // sakti hai.
            neutraliseRetryAfter(
                scrubBareProviderKeys(
                    CrashRecorder.cleanMessage(raw)
                ).take(300)
            )
        }
    }

    /** "34s" / "34.5s" roop ko poore second me (upar ki ore). */
    private fun parseRetryDelay(value: String?): Int? {
        val clean = value?.trim()?.lowercase() ?: return null
        if (!clean.endsWith("s")) return null
        val seconds = clean.removeSuffix("s").trim()
            .toDoubleOrNull() ?: return null
        if (seconds < 0) return null
        return kotlin.math.ceil(seconds).toInt()
    }
}

/**
 * Network galti ka sandesh rahasya-saaf: IOException ke
 * shabdon me pura pata (userinfo/query me key samet)
 * aa sakta hai, aur woh sandesh ModelCallException me
 * jakar wajah-wali line/crash report tak ja sakta
 * hai. Pehle teeno client aur GoogleLogin use kachcha
 * jod dete the.
 */
fun cleanNetworkError(error: Throwable): String =
    scrubBareProviderKeys(
        CrashRecorder.cleanMessage(
            error.message ?: error.javaClass.simpleName
        )
    ).ifBlank { error.javaClass.simpleName }

/**
 * Groq ki key (gsk_...) ka aakar aam scrub me nahi
 * hai: "sk-..." wala jaal use pakadta hi nahi (beech
 * me shabd-seema nahi banti), isliye server galti ke
 * shabdon me key ghuma kar bhej de toh woh waisi hi
 * wajah-wali line/crash report tak ja sakti thi.
 * Groq taiyaar profile me hai, isliye provider wale
 * har saaf-sandesh raaste par yeh jaal bhi lagega.
 */
internal fun scrubBareProviderKeys(text: String): String =
    text.replace(
        Regex("""\bgsk_[A-Za-z0-9]{20,}\b"""), "***"
    )

/**
 * Isi call ki asal key sandesh me ghum kar wapas aaye
 * toh use mitao. Aakar-wala jaal sirf jaane-pehchane
 * roop (sk-/AIza/gsk_) pakadta hai; apna provider
 * lagaya ho toh uski key ka aakar kuch bhi ho sakta
 * hai aur server galti ke shabdon me use ghuma sakta
 * hai — woh sandesh wajah-wali line/crash report/
 * tool-natije tak ja sakta tha. Sirf lambi key
 * mit-ti hai, chhota aam shabd sandesh nahi bigadega.
 */
internal fun scrubExactSecrets(
    text: String,
    secrets: List<String>
): String {
    var result = text
    for (secret in secrets) {
        result = scrubExactSecret(result, secret)
    }
    return result
}

internal fun scrubExactSecret(
    text: String,
    secret: String
): String {
    var result = text
    for (candidate in listOf(secret, secret.trim()).distinct()) {
        // §409: 8 se chhoti key hi chhooti hai —
        // 12 wali seema chhoti custom key ko server
        // galti me echo hone deti thi.
        if (candidate.length < 8) continue
        // Seedha roop hi nahi: server galti JSON me
        // lapet kar bheje toh key JSON-escaped roop
        // me aati hai (quote/backslash/control/
        // \\uXXXX), aur URL me ghumayi key percent-
        // encoded roop me — dono seedhi khoj se bach
        // jate the, phir extract/decode ke baad asal
        // key sandesh me khul jati thi.
        for (form in secretEchoForms(candidate)) {
            if (form.length >= 8) {
                result = result.replace(form, "***")
            }
        }
        // §409: galti-sandes 300 par kata ho toh key
        // ka aadha hissa bachta tha aur exact-match
        // use pakadta nahi tha. Pehle sirf ant wala
        // tukda kat-ta tha, par beech-stream galti
        // me ProviderErrorText kata sandes ke BAAD
        // wajah ke tag ("[invalid_request_error]"
        // aadi) jod deta hai — aadhi key tab ant me
        // hoti hi nahi aur waisi hi nikal jati thi.
        // Isliye key ke shuru ka 8+ akshar wala
        // tukda sandes me kahin bhi ho toh kato,
        // sabse lamba pehle (chhota pehle kata toh
        // bacha hua hissa phir bhi rahasya kholta).
        // 8 se chhota tukda nahi kat-ta: woh aam
        // shabd/ank ho sakta hai, sandes bigdega.
        var tail = minOf(candidate.length - 1, result.length)
        while (tail >= 8) {
            val fragment = candidate.take(tail)
            if (fragment in result) {
                result = result.replace(fragment, "***")
            }
            tail--
        }
    }
    return result
}

/** Ek rahasya ke woh roop jinme server use galti
 *  ke shabdon me ghuma sakta hai. */
private fun secretEchoForms(secret: String): List<String> {
    val forms = LinkedHashSet<String>()
    forms.add(secret)
    // JSON-escaped: quote/backslash/control ke
    // aam escape, aur har akshar \\uXXXX wala roop
    // (chhota/bada hex dono).
    val json = StringBuilder()
    val unicodeLower = StringBuilder()
    val unicodeUpper = StringBuilder()
    for (ch in secret) {
        when (ch) {
            '"' -> json.append("\\\"")
            '\\' -> json.append("\\\\")
            '\n' -> json.append("\\n")
            '\r' -> json.append("\\r")
            '\t' -> json.append("\\t")
            '\b' -> json.append("\\b")
            '\u000C' -> json.append("\\f")
            '/' -> json.append("\\/")
            else -> if (ch.code < 0x20) {
                json.append(
                    "\\u%04x".format(ch.code)
                )
            } else {
                json.append(ch)
            }
        }
        unicodeLower.append("\\u%04x".format(ch.code))
        unicodeUpper.append("\\u%04X".format(ch.code))
    }
    forms.add(json.toString())
    forms.add(unicodeLower.toString())
    forms.add(unicodeUpper.toString())
    // URL percent-encoded (UTF-8): jagah '+' wala
    // form roop aur %20 wala, chhota/bada hex.
    for (spaceForm in listOf("+", "%20")) {
        for (upper in listOf(true, false)) {
            val encoded = StringBuilder()
            for (byte in secret.toByteArray(
                StandardCharsets.UTF_8
            )) {
                val value = byte.toInt() and 0xFF
                val ch = value.toChar()
                when {
                    value < 128 &&
                        (ch.isLetterOrDigit() ||
                            ch in "-._~") ->
                        encoded.append(ch)
                    ch == ' ' -> encoded.append(spaceForm)
                    upper -> encoded.append(
                        "%%%02X".format(value)
                    )
                    else -> encoded.append(
                        "%%%02x".format(value)
                    )
                }
            }
            forms.add(encoded.toString())
        }
    }
    return forms.toList()
}

/**
 * Galti-preview seema-band + samay-band: slow-drip
 * server har tukde par readTimeout taaza karke
 * preview ko bina seema phansa sakta tha (stall
 * guard sirf 2xx stream par hai, callTimeout
 * generation ko maar dega isliye nahi lagta).
 * Sirf padhaiyon ke beech ghadi jaanchna kaafi
 * nahi tha: ek akeli padhai readTimeout (300s)
 * tak atak sakti thi. Ab asal deadline hai —
 * Okio source par deadline, aur [call] diya ho
 * toh samay par call cancel bhi. Seema paar ho
 * toh jo aaya wahi preview hai.
 */
internal fun boundedErrorPreview(
    body: okhttp3.ResponseBody?,
    maxBytes: Int,
    budgetMs: Long = 30_000L,
    call: okhttp3.Call? = null
): String {
    if (body == null || maxBytes <= 0) return ""
    val budget = budgetMs.coerceAtLeast(1L)
    val deadline = System.nanoTime() +
        budget * 1_000_000L
    try {
        body.source().timeout()
            .deadlineNanoTime(deadline)
    } catch (ignored: Throwable) {
    }
    val done = AtomicBoolean(false)
    val deadlineHit = AtomicBoolean(false)
    // Deadline par call cancel: atki hui blocking
    // padhai isi se kategi. Daemon thread hai,
    // kaam khatam hote hi interrupt ho jata hai.
    val watcher = if (call == null) {
        null
    } else {
        Thread {
            try {
                Thread.sleep(budget)
                if (!done.get()) {
                    deadlineHit.set(true)
                    try {
                        call.cancel()
                    } catch (ignored: Throwable) {
                    }
                }
            } catch (ignored: InterruptedException) {
            }
        }.apply {
            isDaemon = true
            name = "error-preview-deadline"
            start()
        }
    }
    try {
        val out = ByteArrayOutputStream(
            minOf(maxBytes, 8192)
        )
        val buffer = ByteArray(8192)
        val input = body.byteStream()
        while (out.size() < maxBytes) {
            if (System.nanoTime() >= deadline) break
            val want = minOf(
                buffer.size, maxBytes - out.size()
            )
            val read = try {
                input.read(buffer, 0, want)
            } catch (error: IOException) {
                // Deadline par cancel/timeout se kati
                // padhai: jo aaya wahi preview hai.
                // Dusri IO galti bulane wale ki hai.
                if (deadlineHit.get() ||
                    System.nanoTime() >= deadline
                ) {
                    break
                }
                throw error
            }
            if (read <= 0) break
            out.write(buffer, 0, read)
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    } finally {
        done.set(true)
        watcher?.interrupt()
    }
}

/**
 * Galti ke saar me rakha retry-after second me nikalo.
 * Server ne kitna rukne ko kaha hai, dobara-koshish wala
 * jaal usi se tay karta hai rukna hai ya nahi.
 */
fun retryAfterSeconds(message: String?): Int? {
    // Sirf aakhir wala apna tag: beech me server ke
    // shabdon me aaya "retry-after:999s" rukne ka
    // samay nahi banega (extract use todta bhi hai).
    val match = Regex(""" \[retry-after:(\d+)s\]$""")
        .find((message ?: "").lowercase()) ?: return null
    return match.groupValues[1].toIntOrNull()
        ?.coerceIn(0, 3600)
}

/**
 * HTTP galti ka saar ek jagah: redirect (3xx) alag wajah
 * hai — key suraksha ke liye redirect follow nahi hota,
 * isliye pata hi galat/purana hai, yeh saaf kehna hai.
 * Pehle 301/302 bhi aam "jawab atak gaya" me girta tha.
 * Retry-After header (second roop) saar me judta hai.
 * Location ka mulya kabhi nahi rakha jata (usme token
 * ho sakta hai).
 */
fun httpErrorMessage(
    code: Int,
    preview: String,
    retryAfterHeader: String?
): String {
    if (code in 300..399) {
        return "redirect: server pata badal raha hai " +
            "(HTTP $code)"
    }
    val base = "Server galti HTTP $code: " +
        ProviderErrorText.extract(preview)
    // Sirf aakhir wala tag ginna hai — beech wala
    // server ka shabd header wale samay ko nahi
    // rokega.
    if (Regex(""" \[retry-after:\d+s\]$""")
            .containsMatchIn(base)
    ) return base
    // Retry-After ke dono roop: second (29 / 29.5 / bada
    // ank) aur HTTP-date (RFC 9110, CDN/proxy bhej sakte
    // hain) — pehle date roop chup-chaap gir jata tha aur
    // dobara call server ke kahe samay se pehle jaati thi.
    val raw = retryAfterHeader?.trim().orEmpty()
    val seconds = raw.toDoubleOrNull()
        ?.takeIf { it >= 0 }
        ?.let { kotlin.math.ceil(it).toLong() }
        ?: try {
            val whenMs = java.time.ZonedDateTime.parse(
                raw,
                java.time.format.DateTimeFormatter
                    .RFC_1123_DATE_TIME
            ).toInstant().toEpochMilli()
            val diffMs = whenMs - System.currentTimeMillis()
            if (diffMs <= 0) 0L
            else (diffMs + 999) / 1000
        } catch (ignored: Throwable) {
            null
        }
    val capped = seconds?.coerceIn(0L, 3600L) ?: return base
    return base + " [retry-after:${capped}s]"
}

/** Taiyaar provider profile — Settings me ek tap me bharne ke liye. */
data class ProviderProfile(
    val name: String,
    val kind: ProviderKind,
    val baseUrl: String,
    val exampleModel: String
)

object ProviderProfiles {
    val all: List<ProviderProfile> = listOf(
        // §502: user ki apni FreeLLMAPI sabse pehle —
        // ek tap me pata+model bhar jayega, key user
        // khud Settings me daalega (key app me bake
        // nahi hoti, repo public hai).
        ProviderProfile(
            "FreeLLMAPI", ProviderKind.OPENAI_COMPAT,
            "https://freellmapi-backup.onrender.com/v1",
            "claude-sonnet-5.5"
        ),
        ProviderProfile(
            "OpenRouter", ProviderKind.OPENAI_COMPAT,
            "https://openrouter.ai/api/v1", "openrouter/auto"
        ),
        ProviderProfile(
            "OpenAI", ProviderKind.OPENAI_COMPAT,
            "https://api.openai.com/v1", "gpt-4o-mini"
        ),
        ProviderProfile(
            "Anthropic", ProviderKind.ANTHROPIC,
            "https://api.anthropic.com/v1", "claude-sonnet-4-5"
        ),
        ProviderProfile(
            "Google Gemini", ProviderKind.GEMINI,
            "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash"
        ),
        ProviderProfile(
            "Groq", ProviderKind.OPENAI_COMPAT,
            "https://api.groq.com/openai/v1", "llama-3.3-70b-versatile"
        )
    )
}
