package ma.ennesaly.scanproduct

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer

data class Product(
    val name: String? = null,
    val brand: String? = null,
    val imageUrl: String? = null,
    val ingredients: String = "",
    val additives: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val allergens: List<String> = emptyList(),
    val traces: List<String> = emptyList(),
    val nutri: String? = null,
    val nova: Int? = null,
    val additivesN: Int = 0,
    val sugars: Double? = null,
    val salt: Double? = null,
    val labels: String? = null,
    val ingredientsN: Int = 0,
    val source: String = "",
    val mode: String = "food"
)

data class Hit(val name: String, val why: String, val level: Int, val source: String, val found: List<String>)

/** Sources de données : Open Food Facts, Open Beauty Facts, USDA FoodData Central, RappelConso. */
object Api {
    private fun get(url: String): String? {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 9000
        c.readTimeout = 9000
        c.setRequestProperty("User-Agent", "scanproduct-EN-NESALY/1.0 (Android)")
        try {
            val s = if (c.responseCode in 200..299) c.inputStream else c.errorStream
            return s?.bufferedReader()?.use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    private fun JSONObject.str(k: String): String? =
        if (isNull(k)) null else optString(k).trim().ifEmpty { null }

    private fun JSONObject.strList(k: String): List<String> {
        val a = optJSONArray(k) ?: return emptyList()
        return (0 until a.length()).map { a.optString(it) }
    }

    internal fun parse(p: JSONObject, mode: String, src: String): Product {
        val n = p.optJSONObject("nutriments")
        val ing = listOf("ingredients_text_fr", "ingredients_text", "ingredients_text_en")
            .mapNotNull { p.str(it) }.joinToString(" , ")
        val adds = p.strList("additives_tags")
        return Product(
            name = p.str("product_name_fr") ?: p.str("product_name"),
            brand = p.str("brands"),
            imageUrl = p.str("image_front_small_url") ?: p.str("image_url"),
            ingredients = ing,
            additives = adds,
            tags = adds + p.strList("ingredients_tags"),
            allergens = p.strList("allergens_tags"),
            traces = p.strList("traces_tags"),
            nutri = p.str("nutriscore_grade")?.uppercase()?.takeIf { it.length == 1 && it[0] in 'A'..'E' },
            nova = if (p.isNull("nova_group")) null else p.optInt("nova_group"),
            additivesN = p.optInt("additives_n"),
            sugars = if (n == null || n.isNull("sugars_100g")) null else n.optDouble("sugars_100g"),
            salt = if (n == null || n.isNull("salt_100g")) null else n.optDouble("salt_100g"),
            labels = p.str("labels"),
            ingredientsN = p.optInt("ingredients_n", p.optJSONArray("ingredients")?.length() ?: 0),
            source = src,
            mode = mode
        )
    }

    /** Résultat = (produit ou null, journal des sources : 0 = trouvé, 1 = aucun résultat, 2 = indisponible). */
    fun lookup(code: String, preferred: String): Pair<Product?, List<Pair<String, Int>>> {
        val log = mutableListOf<Pair<String, Int>>()
        val order = if (preferred == "food") listOf("food", "beauty") else listOf("beauty", "food")
        for (m in order) {
            val name = if (m == "food") "Open Food Facts" else "Open Beauty Facts"
            val host = if (m == "food") "world.openfoodfacts.org" else "world.openbeautyfacts.org"
            try {
                val txt = get("https://$host/api/v2/product/$code.json")
                val j = if (txt != null) JSONObject(txt) else null
                val p = if (j != null && j.optInt("status") == 1) j.optJSONObject("product") else null
                if (p != null) {
                    log.add(Pair(name, 0))
                    return Pair(parse(p, m, name), log)
                }
                log.add(Pair(name, 1))
            } catch (e: Exception) {
                log.add(Pair(name, 2))
            }
        }
        return Pair(null, log)
    }

    /** USDA FoodData Central (secours si Open Food Facts ne connaît pas le produit). */
    fun usda(code: String): Product? {
        val c0 = code.trimStart('0')
        val txt = get("https://api.nal.usda.gov/fdc/v1/foods/search?api_key=DEMO_KEY&dataType=Branded&pageSize=5&query=$c0") ?: return null
        val a = JSONObject(txt).optJSONArray("foods") ?: return null
        for (i in 0 until a.length()) {
            val f = a.getJSONObject(i)
            if (f.optString("gtinUpc").trimStart('0') == c0) {
                return Product(
                    name = f.str("description"), brand = f.str("brandOwner"),
                    ingredients = f.optString("ingredients"), source = "USDA FoodData Central"
                )
            }
        }
        return null
    }

    /** RappelConso (DGCCRF) : liste des motifs de rappel ; null = source indisponible. */
    fun recall(code: String): List<String>? {
        val c0 = code.filter { it.isDigit() }.trimStart('0')
        if (c0.isEmpty()) return emptyList()
        val base = "https://data.economie.gouv.fr/api/explore/v2.1/catalog/datasets/rappelconso-v2-gtin-trie/records?limit=5&where="
        for (w in listOf("search(\"$c0\")", "gtin=\"$c0\"")) {
            try {
                val txt = get(base + URLEncoder.encode(w, "UTF-8")) ?: continue
                val a = JSONObject(txt).optJSONArray("results") ?: continue
                val out = mutableListOf<String>()
                for (i in 0 until a.length()) {
                    val r = a.getJSONObject(i)
                    if (r.toString().contains(c0)) out.add(r.optString("motif_du_rappel"))
                }
                return out.take(2)
            } catch (e: Exception) {
                // essayer la formulation suivante
            }
        }
        return null
    }
}

/** Détection des substances préoccupantes (liste de référence dans assets/hazards.json). */
object Hazards {
    private class H(
        val re: Regex, val n: String, val na: String, val l: Int,
        val w: String, val wa: String, val s: String, val m: String, val g: Boolean
    )

    private var list: List<H> = emptyList()
    var allergens: Map<String, Pair<String, String>> = emptyMap()

    fun load(json: String) {
        if (list.isNotEmpty()) return
        val root = JSONObject(json)
        val a = root.getJSONArray("haz")
        list = (0 until a.length()).map {
            val o = a.getJSONObject(it)
            H(
                Regex("(^|[^a-z0-9])(" + o.getString("r") + ")(?![a-z0-9])", RegexOption.IGNORE_CASE),
                o.getString("n"), o.getString("na"), o.getInt("l"), o.getString("w"),
                o.getString("wa"), o.getString("s"), o.getString("m"), o.getBoolean("g")
            )
        }
        val al = root.getJSONObject("allergens")
        allergens = al.keys().asSequence().associateWith { k ->
            Pair(al.getJSONArray(k).getString(0), al.getJSONArray(k).getString(1))
        }
    }

    private fun norm(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").lowercase().replace('-', ' ')

    /** Retourne (substances détectées, true si la liste d'ingrédients est exploitable). */
    fun detect(p: Product, ar: Boolean): Pair<List<Hit>, Boolean> {
        val txt = norm(p.ingredients)
        val tags = norm(p.tags.joinToString(" , ") { it.substringAfter(':') })
        val hay = "$txt , $tags"
        val hits = list.filter { it.m.isEmpty() || it.m == p.mode }.mapNotNull { h ->
            val found = h.re.findAll(hay).map { it.groupValues[2] }.distinct().toList()
            if (found.isEmpty()) null
            else Hit(if (ar) h.na else h.n, if (ar) h.wa else h.w, h.l, h.s, if (h.g) found else emptyList())
        }.sortedByDescending { it.level }
        return Pair(hits, txt.trim().length > 3 || tags.trim().length > 3)
    }

    fun score(p: Product, hits: List<Hit>): Int {
        var s: Int
        if (p.mode == "food") {
            s = 50
            when (p.nutri) {
                "A" -> s += 40
                "B" -> s += 25
                "D" -> s -= 20
                "E" -> s -= 35
            }
            s -= p.additivesN * 5
            if (p.nova == 4) s -= 10
        } else {
            s = 80
            val lb = (p.labels ?: "").lowercase()
            if (lb.contains("bio") || lb.contains("cosmos")) s += 15
            s -= p.additivesN * 6
            if (p.ingredientsN > 25) s -= 15 else if (p.ingredientsN > 15) s -= 5
        }
        s -= hits.fold(0) { acc, h -> acc + (if (h.level == 3) 12 else if (h.level == 2) 6 else 2) }
        return s.coerceIn(0, 100)
    }

    fun srcLoc(s: String, ar: Boolean): String =
        if (!ar) s else s.replace("Règl. UE", "لائحة UE").replace(", annexe ", "، الملحق ")
            .replace("CIRC (IARC)", "IARC").replace("OMS/JECFA", "WHO/JECFA")
}
