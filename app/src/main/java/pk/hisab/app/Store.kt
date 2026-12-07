package pk.hisab.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * All farm records, kept in one JSON file on the phone.
 * partners, animals, expenses, history (what changed), removed (for undo), words (learned expense words).
 * Names and words are stored in Roman Urdu exactly as Ashfaq said them.
 */
class Store(private val ctx: Context) {
    private val file = File(ctx.filesDir, "hisab.json")
    private val backupDir = File(ctx.filesDir, "backups")
    private val data: JSONObject = load()

    private fun arr(k: String): JSONArray = data.getJSONArray(k)

    private fun load(): JSONObject {
        var d = readJson(file)
        if (d == null && file.exists()) {
            // never overwrite a damaged file: keep it, and fall back to the newest backup
            file.copyTo(File(ctx.filesDir, "hisab-damaged-${System.currentTimeMillis()}.json"), overwrite = true)
            val newest = backupDir.listFiles()?.sortedBy { it.name }?.lastOrNull()
            if (newest != null) d = readJson(newest)
        }
        val obj = d ?: JSONObject()
        for (k in listOf("partners", "animals", "expenses", "history", "removed", "words")) {
            if (!obj.has(k)) obj.put(k, JSONArray())
        }
        if (!obj.has("nextAnimal")) obj.put("nextAnimal", 1)
        if (!obj.has("nextExpense")) obj.put("nextExpense", 1)
        val w = obj.getJSONArray("words")
        if (w.length() == 0) for (x in DEFAULT_WORDS) w.put(x)
        return obj
    }

    private fun readJson(f: File): JSONObject? =
        try { if (f.exists()) JSONObject(f.readText()) else null } catch (e: Exception) { null }

    private fun save() {
        val tmp = File(ctx.filesDir, "hisab.json.tmp")
        tmp.writeText(data.toString())
        if (!tmp.renameTo(file)) { file.writeText(data.toString()); tmp.delete() }
        backupDir.mkdirs()
        File(backupDir, "hisab-${today()}.json").writeText(data.toString())
        val files = backupDir.listFiles()?.sortedBy { it.name } ?: return
        if (files.size > 14) files.take(files.size - 14).forEach { it.delete() }
    }

    fun exportText(): String = data.toString(2)

    // ---------- words ----------

    fun words(): List<String> {
        val w = arr("words")
        return (0 until w.length()).map { w.getString(it) }
    }

    private fun learnWord(word: String) {
        if (words().none { it.equals(word, ignoreCase = true) }) arr("words").put(word)
    }

    // ---------- history ----------

    private fun log(text: String) {
        val h = arr("history")
        h.put(JSONObject().put("time", System.currentTimeMillis()).put("date", today()).put("text", text))
        while (h.length() > 500) h.remove(0)
    }

    fun changesSince(time: Long): List<String> {
        val h = arr("history")
        val out = mutableListOf<String>()
        for (i in 0 until h.length()) {
            val e = h.getJSONObject(i)
            if (e.optLong("time") > time) out.add(e.optString("date") + ": " + e.optString("text"))
        }
        return out.takeLast(40)
    }

    private fun recentHistory(n: Int): JSONArray {
        val h = arr("history")
        val out = JSONArray()
        for (i in maxOf(0, h.length() - n) until h.length()) {
            val e = h.getJSONObject(i)
            out.put(e.optString("date") + ": " + e.optString("text"))
        }
        return out
    }

    // ---------- lookups ----------

    private fun findIndex(a: JSONArray, id: String): Int {
        for (i in 0 until a.length()) if (a.getJSONObject(i).optString("id") == id) return i
        return -1
    }

    private fun animal(id: String): JSONObject? {
        val i = findIndex(arr("animals"), id)
        return if (i >= 0) arr("animals").getJSONObject(i) else null
    }

    private fun ids(op: JSONObject): List<String> {
        val a = op.optJSONArray("ids") ?: return emptyList()
        return (0 until a.length()).map { a.optString(it).trim() }.filter { it.isNotEmpty() }.distinct()
    }

    private fun ensurePartner(name: String, phone: String, notes: String) {
        val p = arr("partners")
        for (i in 0 until p.length()) if (p.getJSONObject(i).optString("name").equals(name, ignoreCase = true)) return
        p.put(JSONObject().put("name", name).put("phone", phone).put("notes", notes))
    }

    private fun describe(idList: List<String>): String {
        val counts = mutableMapOf<String, Int>()
        for (id in idList) {
            val a = animal(id) ?: continue
            val key = a.optString("type") + " (partner " + a.optString("partner") + ")"
            counts[key] = (counts[key] ?: 0) + 1
        }
        return counts.entries.joinToString(", ") { "${it.value} ${it.key}" } + " [ids " + idList.joinToString(",") + "]"
    }

    // ---------- changes ----------

    fun isValid(op: JSONObject): Boolean {
        val animals = arr("animals")
        return when (op.optString("type")) {
            "add_partner" -> op.optString("name").isNotBlank()
            "add_animals" -> op.optString("animal").isNotBlank() && op.optInt("count", 1) in 1..500 && op.optLong("price_each", 0) >= 0
            "sell_animals" -> ids(op).isNotEmpty() && ids(op).all { animal(it)?.optString("status") == "with_partner" }
            "animals_died", "remove_animals" -> ids(op).isNotEmpty() && ids(op).all { findIndex(animals, it) >= 0 }
            "move_animals" -> ids(op).isNotEmpty() && op.optString("partner").isNotBlank() && ids(op).all { findIndex(animals, it) >= 0 }
            "add_expense" -> op.optString("category").isNotBlank() && op.optLong("amount", 0) > 0
            "remove_expense" -> findIndex(arr("expenses"), op.optString("id")) >= 0
            "restore_last" -> arr("removed").length() > 0
            else -> false
        }
    }

    /** Removals of large amounts are confirmed twice. */
    fun isBigRemoval(op: JSONObject): Boolean = when (op.optString("type")) {
        "remove_animals" -> ids(op).sumOf { animal(it)?.optLong("price") ?: 0L } >= BIG_AMOUNT
        "remove_expense" -> {
            val i = findIndex(arr("expenses"), op.optString("id"))
            i >= 0 && arr("expenses").getJSONObject(i).optLong("amount") >= BIG_AMOUNT
        }
        else -> false
    }

    /** Applies a change he has confirmed. Returns false if it could not be applied. */
    fun apply(op: JSONObject): Boolean {
        if (!isValid(op)) return false
        val date = op.optString("date").ifBlank { today() }
        when (op.optString("type")) {
            "add_partner" -> {
                val name = op.optString("name").trim()
                ensurePartner(name, op.optString("phone"), op.optString("notes"))
                log("New partner added: $name")
            }
            "add_animals" -> {
                val count = op.optInt("count", 1)
                val type = op.optString("animal").trim()
                val price = op.optLong("price_each", 0)
                val partner = op.optString("partner").trim()
                if (partner.isNotEmpty()) ensurePartner(partner, "", "")
                val made = mutableListOf<String>()
                repeat(count) {
                    val id = "J" + next("nextAnimal")
                    made.add(id)
                    arr("animals").put(
                        JSONObject().put("id", id).put("type", type).put("price", price)
                            .put("partner", partner).put("date", date).put("status", "with_partner")
                            .put("note", op.optString("note"))
                    )
                }
                log("Bought $count $type at $price rupees each (total ${price * count} rupees), looked after by partner $partner [ids ${made.joinToString(",")}]")
            }
            "sell_animals" -> {
                val list = ids(op)
                val each = op.optLong("sale_price_each", 0)
                val what = describe(list)
                for (id in list) animal(id)?.put("status", "sold")?.put("sale_price", each)?.put("sale_date", date)
                log("Sold $what at $each rupees each (total ${each * list.size} rupees)")
            }
            "animals_died" -> {
                val list = ids(op)
                val what = describe(list)
                for (id in list) animal(id)?.put("status", "died")?.put("died_date", date)
                log("Died: $what")
            }
            "move_animals" -> {
                val list = ids(op)
                val to = op.optString("partner").trim()
                ensurePartner(to, "", "")
                val what = describe(list)
                for (id in list) animal(id)?.put("partner", to)
                log("Moved $what to partner $to")
            }
            "remove_animals" -> {
                val list = ids(op)
                val what = describe(list)
                val items = JSONArray()
                for (id in list) {
                    val i = findIndex(arr("animals"), id)
                    if (i >= 0) { items.put(arr("animals").getJSONObject(i)); arr("animals").remove(i) }
                }
                arr("removed").put(JSONObject().put("kind", "animals").put("time", System.currentTimeMillis()).put("items", items))
                log("Removed record of $what")
            }
            "add_expense" -> {
                val category = op.optString("category").trim()
                val amount = op.optLong("amount")
                val partner = op.optString("partner").trim()
                if (partner.isNotEmpty()) ensurePartner(partner, "", "")
                learnWord(category)
                val id = "K" + next("nextExpense")
                arr("expenses").put(
                    JSONObject().put("id", id).put("date", date).put("category", category).put("amount", amount)
                        .put("partner", partner).put("animal_ids", op.optJSONArray("animal_ids") ?: JSONArray())
                        .put("note", op.optString("note"))
                )
                log("Expense $category: $amount rupees" + (if (partner.isNotEmpty()) " for partner $partner" else "") + " [id $id]")
            }
            "remove_expense" -> {
                val i = findIndex(arr("expenses"), op.optString("id"))
                val e = arr("expenses").getJSONObject(i)
                arr("expenses").remove(i)
                arr("removed").put(JSONObject().put("kind", "expenses").put("time", System.currentTimeMillis()).put("items", JSONArray().put(e)))
                log("Removed expense ${e.optString("category")} of ${e.optLong("amount")} rupees [id ${e.optString("id")}]")
            }
            "restore_last" -> {
                val r = arr("removed")
                val last = r.getJSONObject(r.length() - 1)
                r.remove(r.length() - 1)
                val target = if (last.optString("kind") == "animals") arr("animals") else arr("expenses")
                val items = last.getJSONArray("items")
                for (i in 0 until items.length()) target.put(items.getJSONObject(i))
                log("Brought back ${items.length()} removed ${last.optString("kind")} record(s)")
            }
            else -> return false
        }
        save()
        return true
    }

    private fun next(key: String): Int {
        val n = data.optInt(key, 1)
        data.put(key, n + 1)
        return n
    }

    // ---------- numbers worked out in code, so the AI never has to add up ----------

    private class Totals {
        var animalsNow = 0
        val byType = mutableMapOf<String, Int>()
        var purchaseAll = 0L
        var soldCount = 0
        var sales = 0L
        var costOfSold = 0L
        var diedCount = 0
        var costOfDied = 0L
        var expenses = 0L
        val expByCategory = mutableMapOf<String, Long>()

        fun profit() = sales - costOfSold - costOfDied - expenses

        fun toJson(): JSONObject {
            val p = profit()
            return JSONObject()
                .put("animals_now", animalsNow)
                .put("animals_now_by_type", JSONObject(byType as Map<*, *>))
                .put("money_spent_buying_animals", purchaseAll)
                .put("sold_count", soldCount)
                .put("sales_money", sales)
                .put("purchase_cost_of_sold_animals", costOfSold)
                .put("died_count", diedCount)
                .put("purchase_cost_of_died_animals", costOfDied)
                .put("expenses_total", expenses)
                .put("expenses_by_category", JSONObject(expByCategory as Map<*, *>))
                .put("profit_so_far", p)
                .put("half_share_each", p / 2)
        }
    }

    fun summary(): JSONObject {
        val all = Totals()
        val byPartner = linkedMapOf<String, Totals>()
        val p = arr("partners")
        for (i in 0 until p.length()) byPartner[p.getJSONObject(i).optString("name")] = Totals()
        fun forPartner(name: String) = byPartner.getOrPut(name.ifBlank { "(no partner)" }) { Totals() }

        val animals = arr("animals")
        for (i in 0 until animals.length()) {
            val a = animals.getJSONObject(i)
            val price = a.optLong("price")
            val type = a.optString("type")
            for (t in listOf(all, forPartner(a.optString("partner")))) {
                t.purchaseAll += price
                when (a.optString("status")) {
                    "sold" -> { t.soldCount++; t.sales += a.optLong("sale_price"); t.costOfSold += price }
                    "died" -> { t.diedCount++; t.costOfDied += price }
                    else -> { t.animalsNow++; t.byType[type] = (t.byType[type] ?: 0) + 1 }
                }
            }
        }
        val expenses = arr("expenses")
        for (i in 0 until expenses.length()) {
            val e = expenses.getJSONObject(i)
            val amount = e.optLong("amount")
            val cat = e.optString("category")
            val partner = e.optString("partner")
            val targets = if (partner.isBlank()) listOf(all) else listOf(all, forPartner(partner))
            for (t in targets) {
                t.expenses += amount
                t.expByCategory[cat] = (t.expByCategory[cat] ?: 0L) + amount
            }
        }
        val partners = JSONObject()
        for ((name, t) in byPartner) partners.put(name, t.toJson())
        return JSONObject()
            .put("whole_business", all.toJson())
            .put("by_partner", partners)
            .put("profit_rule", "profit_so_far = sales_money - purchase_cost_of_sold_animals - purchase_cost_of_died_animals - expenses_total; Ashfaq and the partner each get half")
    }

    fun dataForPrompt(): JSONObject = JSONObject()
        .put("partners", arr("partners"))
        .put("animals", arr("animals"))
        .put("expenses", arr("expenses"))
        .put("recent_changes", recentHistory(25))
        .put("can_bring_back_removed", arr("removed").length() > 0)

    companion object {
        const val BIG_AMOUNT = 50_000L
        val DEFAULT_WORDS = listOf("chara", "bhoosa", "wanda", "dawai", "doctor", "transport", "mazdoori", "kiraya")

        fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        fun dateOf(ms: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ms))
    }
}
