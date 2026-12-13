package com.goldsky.ssp.demovmc

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

enum class Art { CAN, SLIM_CAN, BOTTLE, BAG, BAR, CUP }
enum class Category { DRINK, SNACK }
enum class Lang { EN, FR, ZH }
enum class ReaderSide { RIGHT, BELOW, LEFT }

data class Product(
    val slot: Int,              // MDB item number; shown as a row letter + column, 11 = A1
    val en: String,
    val fr: String,
    val zh: String,
    val priceCents: Int,
    val art: Art,
    val category: Category,
    val color: Long,            // main colour
    val accent: Long,           // label / cap colour
    val label: String,          // short word printed on the pack
    val info: String,           // "355 mL · 140 kcal"
    val stock: Int,
    val capacity: Int = 8,
) {
    val code: String get() = "${'A' + (slot / 10 - 1).coerceAtLeast(0)}${slot % 10}"
    fun name(l: Lang) = when (l) { Lang.EN -> en; Lang.FR -> fr; Lang.ZH -> zh }
    val soldOut: Boolean get() = stock <= 0
}

data class Settings(
    /** Every sale asks the reader for $0.10 whatever the shelf price, and the screen says so. */
    val testPrice: Boolean = true,
    /** What the machine reports after the drop animation: dispensed (money kept) or failed (reader refunds). */
    val reportDispensed: Boolean = true,
    val readerSide: ReaderSide = ReaderSide.RIGHT,
    val lang: Lang = Lang.EN,
    val machineName: String = "GoldSky Market",
    val baud: Int = 9600,
    /** Empty = the USB adapter; "host:port" = the box over TCP (serial bridge, or the box simulator on an emulator). */
    val boxAddress: String = "",
    val attractAfterS: Int = 60,
)

/** Fictional brands only: a demo must not show anyone's real trademarks. */
fun defaultCatalog(): List<Product> = listOf(
    Product(11, "Classic Cola", "Cola classique", "经典可乐", 225, Art.CAN, Category.DRINK, 0xFFC8102E, 0xFFFFFFFF, "COLA", "355 mL · 140 kcal", 8),
    Product(12, "Lemon Fizz", "Pétillant citron", "柠檬汽水", 225, Art.CAN, Category.DRINK, 0xFFF4D03F, 0xFF1E8449, "LEMON", "355 mL · 120 kcal", 8),
    Product(13, "Spring Water", "Eau de source", "矿泉水", 175, Art.BOTTLE, Category.DRINK, 0xFF5DADE2, 0xFF1B4F72, "AQUA", "500 mL · 0 kcal", 8),
    Product(14, "Peach Iced Tea", "Thé glacé pêche", "蜜桃冰茶", 275, Art.BOTTLE, Category.DRINK, 0xFFE59866, 0xFF6E2C00, "TEA", "500 mL · 90 kcal", 6),
    Product(15, "Volt Energy", "Volt Énergie", "能量饮料", 350, Art.SLIM_CAN, Category.DRINK, 0xFF1D1D1D, 0xFF39FF14, "VOLT", "250 mL · 110 kcal", 6),
    Product(16, "Cold Brew", "Café infusé à froid", "冷萃咖啡", 375, Art.SLIM_CAN, Category.DRINK, 0xFF5D4037, 0xFFF5DEB3, "BREW", "250 mL · 60 kcal", 5),
    Product(21, "Sea Salt Chips", "Croustilles sel de mer", "海盐薯片", 200, Art.BAG, Category.SNACK, 0xFFF7DC6F, 0xFF1F618D, "SEA SALT", "40 g · 210 kcal", 8),
    Product(22, "Smoky BBQ Chips", "Croustilles BBQ", "烧烤薯片", 200, Art.BAG, Category.SNACK, 0xFFB03A2E, 0xFFF9E79F, "BBQ", "40 g · 200 kcal", 8),
    Product(23, "Dark Chocolate", "Chocolat noir", "黑巧克力", 250, Art.BAR, Category.SNACK, 0xFF4A2C2A, 0xFFD4AC0D, "CACAO 70", "45 g · 240 kcal", 7),
    Product(24, "Maple Granola Bar", "Barre granola érable", "枫糖燕麦棒", 225, Art.BAR, Category.SNACK, 0xFFCA8A3A, 0xFF7B241C, "MAPLE", "35 g · 150 kcal", 7),
    Product(25, "Fruit Gummies", "Jujubes aux fruits", "水果软糖", 225, Art.BAG, Category.SNACK, 0xFFE91E63, 0xFFFFEB3B, "GUMMY", "50 g · 160 kcal", 6),
    Product(26, "Instant Noodles", "Nouilles instantanées", "杯面", 300, Art.CUP, Category.SNACK, 0xFFF5F5F5, 0xFFD32F2F, "RAMEN", "64 g · 290 kcal", 5),
)

class Store(context: Context) {
    private val prefs = context.getSharedPreferences("demo_vmc", Context.MODE_PRIVATE)

    fun loadProducts(): List<Product> {
        val raw = prefs.getString("products", null) ?: return defaultCatalog()
        return runCatching {
            val a = JSONArray(raw)
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                Product(
                    slot = o.getInt("slot"), en = o.getString("en"), fr = o.getString("fr"), zh = o.getString("zh"),
                    priceCents = o.getInt("price"), art = Art.valueOf(o.getString("art")),
                    category = Category.valueOf(o.getString("cat")), color = o.getLong("color"),
                    accent = o.getLong("accent"), label = o.getString("label"), info = o.getString("info"),
                    stock = o.getInt("stock"), capacity = o.optInt("cap", 8),
                )
            }
        }.getOrElse { defaultCatalog() }
    }

    fun saveProducts(list: List<Product>) {
        val a = JSONArray()
        list.forEach { p ->
            a.put(JSONObject().apply {
                put("slot", p.slot); put("en", p.en); put("fr", p.fr); put("zh", p.zh); put("price", p.priceCents)
                put("art", p.art.name); put("cat", p.category.name); put("color", p.color); put("accent", p.accent)
                put("label", p.label); put("info", p.info); put("stock", p.stock); put("cap", p.capacity)
            })
        }
        prefs.edit().putString("products", a.toString()).apply()
    }

    fun loadSettings(): Settings {
        val d = Settings()
        return Settings(
            testPrice = prefs.getBoolean("testPrice", d.testPrice),
            reportDispensed = prefs.getBoolean("reportDispensed", d.reportDispensed),
            readerSide = runCatching { ReaderSide.valueOf(prefs.getString("readerSide", null)!!) }.getOrDefault(d.readerSide),
            lang = runCatching { Lang.valueOf(prefs.getString("lang", null)!!) }.getOrDefault(d.lang),
            machineName = prefs.getString("machineName", d.machineName)!!,
            baud = prefs.getInt("baud", d.baud),
            boxAddress = prefs.getString("boxAddress", d.boxAddress)!!,
            attractAfterS = prefs.getInt("attractAfterS", d.attractAfterS),
        )
    }

    fun saveSettings(s: Settings) {
        prefs.edit()
            .putBoolean("testPrice", s.testPrice).putBoolean("reportDispensed", s.reportDispensed)
            .putString("readerSide", s.readerSide.name).putString("lang", s.lang.name)
            .putString("machineName", s.machineName).putInt("baud", s.baud).putString("boxAddress", s.boxAddress).putInt("attractAfterS", s.attractAfterS)
            .apply()
    }
}

fun money(cents: Int) = "$" + "%d.%02d".format(cents / 100, cents % 100)
