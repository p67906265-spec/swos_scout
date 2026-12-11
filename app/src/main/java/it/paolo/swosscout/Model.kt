package it.paolo.swosscout

import java.io.InputStream
import java.util.Locale

/** Abilità SWOS nell'ordine delle colonne del database: PA VE HE TA CO SP FI. */
val SKILL_CODES = listOf('P', 'V', 'H', 'T', 'C', 'S', 'F')
val SKILL_NAME_RES = listOf(
    R.string.skill_p, R.string.skill_v, R.string.skill_h, R.string.skill_t,
    R.string.skill_c, R.string.skill_s, R.string.skill_f
)

/** Ruoli nell'ordine in cui compaiono tra i filtri. */
val POSITIONS = listOf("G", "RB", "D", "LB", "RW", "M", "LW", "A")

const val SIGNATURE = "Paolo Free 1.0"

/** Valore massimo (indicativo) dell'abilità portiere, usato per le barre. */
const val GK_MAX = 40

const val TYPE_CLUB = "CLUB"
const val TYPE_NATIONAL = "NATIONAL"

enum class Lang(val code: String, val label: String) {
    IT("it", "Italiano"),
    EN("en", "English"),
    FR("fr", "Français"),
    DE("de", "Deutsch");

    companion object {
        fun fromCode(code: String): Lang = values().firstOrNull { it.code == code } ?: IT
    }
}

class Player(
    val country: String,
    val club: String,
    val number: Int,
    val name: String,
    val position: String,
    val skills: IntArray,
    val gk: Int,
    val keySkills: String,
    val valueK: Int,
    val stars: Double,
    val nationality: String,
    val type: String,
    val total: Int
) {
    val nameLower: String = name.lowercase()
    val clubLower: String = club.lowercase()

    /** Chiave stabile del giocatore, usata per preferiti e valori modificati. */
    val id: String = "$country|$club|$number|$name"
}

data class ClubEntry(val key: String, val label: String)

data class ImportStatus(val ok: Boolean, val count: Int)

enum class SortField(val labelRes: Int) {
    NAME(R.string.sort_name),
    VALUE(R.string.sort_value),
    TOTAL(R.string.sort_total),
    STARS(R.string.sort_stars),
    GK(R.string.skill_gk),
    P(R.string.skill_p),
    V(R.string.skill_v),
    H(R.string.skill_h),
    T(R.string.skill_t),
    C(R.string.skill_c),
    S(R.string.skill_s),
    F(R.string.skill_f)
}

data class Filters(
    val query: String = "",
    val club: String = "",
    val country: String? = null,
    val nationality: String? = null,
    val type: String? = null,
    val positions: Set<String> = emptySet(),
    val keySkills: Set<Char> = emptySet(),
    val skillRanges: List<IntRange> = List(7) { 0..7 },
    val gkMin: String = "",
    val gkMax: String = "",
    val minStars: Int = 0,
    val valueMin: String = "",
    val valueMax: String = "",
    val sortBy: SortField = SortField.VALUE,
    val sortDesc: Boolean = true,
    val onlyFavorites: Boolean = false
) {
    /** Numero di filtri attivi (la ricerca per nome e l'ordinamento non contano). */
    fun activeCount(): Int = listOf(
        club.isNotBlank(),
        country != null,
        nationality != null,
        type != null,
        positions.isNotEmpty(),
        keySkills.isNotEmpty(),
        skillRanges.any { it != 0..7 },
        gkMin.isNotBlank() || gkMax.isNotBlank(),
        minStars > 0,
        valueMin.isNotBlank() || valueMax.isNotBlank()
    ).count { it }
}

// ------------------------------------------------------------------ lettura tabelle

/**
 * Trasforma righe di tabella (da CSV o da foglio Excel) in giocatori.
 * Cerca le colonne per nome e accetta sia il formato del foglio SWOS
 * (no, name, pos, nat, PA, VE, HE, TA, CO, SP, FI, GK, TOT, value, stars, team, league, type)
 * sia il vecchio CSV (number, player, position, P, V, H, T, C, S, F, key_skills, value_k, club, country, nationality).
 * Le righe prima dell'intestazione vengono ignorate.
 */
class PlayerTableBuilder {
    private var idx: Map<String, Int>? = null
    val players = ArrayList<Player>(65000)

    fun accept(cols: List<String>) {
        val map = idx
        if (map == null) {
            val lower = HashMap<String, Int>()
            cols.forEachIndexed { i, h ->
                val key = h.trim().removePrefix("\uFEFF").lowercase()
                if (!lower.containsKey(key)) lower[key] = i
            }
            val hasName = lower.containsKey("name") || lower.containsKey("player")
            val hasPos = lower.containsKey("pos") || lower.containsKey("position")
            if (hasName && hasPos) idx = lower
            return
        }

        fun col(vararg names: String): String {
            for (n in names) {
                val i = map[n] ?: continue
                return if (i < cols.size) cols[i].trim() else ""
            }
            return ""
        }

        fun num(vararg names: String): Int = col(*names).toDoubleOrNull()?.toInt() ?: 0

        val name = col("name", "player")
        if (name.isEmpty()) return
        val skills = intArrayOf(
            num("pa", "p"), num("ve", "v"), num("he", "h"), num("ta", "t"),
            num("co", "c"), num("sp", "s"), num("fi", "f")
        )
        val gk = num("gk")
        val total = col("tot").toDoubleOrNull()?.toInt() ?: (skills.sum() + gk)
        val valueK = if (map.containsKey("value_k")) {
            num("value_k")
        } else {
            val units = col("value").toDoubleOrNull() ?: 0.0
            Math.round(units / 1000.0).toInt()
        }
        val type = col("type").uppercase().ifEmpty { TYPE_CLUB }

        players.add(
            Player(
                country = col("league", "country"),
                club = col("team", "club"),
                number = num("no", "number"),
                name = name,
                position = col("pos", "position"),
                skills = skills,
                gk = gk,
                keySkills = col("key_skills"),
                valueK = valueK,
                stars = col("stars").toDoubleOrNull() ?: 0.0,
                nationality = col("nat", "nationality"),
                type = type,
                total = total
            )
        )
    }
}

private fun parseLine(line: String, delim: Char): List<String> {
    if (!line.contains('"')) return line.split(delim)
    val res = ArrayList<String>()
    val sb = StringBuilder()
    var inQuotes = false
    var i = 0
    while (i < line.length) {
        val ch = line[i]
        if (ch == '"') {
            if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                sb.append('"')
                i++
            } else {
                inQuotes = !inQuotes
            }
        } else if (ch == delim && !inQuotes) {
            res.add(sb.toString())
            sb.setLength(0)
        } else {
            sb.append(ch)
        }
        i++
    }
    res.add(sb.toString())
    return res
}

/** Legge un CSV con intestazione (separatore virgola o punto e virgola). */
fun parseCsv(input: InputStream): List<Player> {
    val builder = PlayerTableBuilder()
    input.bufferedReader(Charsets.UTF_8).useLines { lines ->
        var delim = ','
        var first = true
        for (raw in lines) {
            if (raw.isBlank()) continue
            if (first) {
                delim = if (raw.count { it == ';' } > raw.count { it == ',' }) ';' else ','
                first = false
            }
            builder.accept(parseLine(raw, delim))
        }
    }
    return builder.players
}

private fun csvText(s: String): String =
    if (s.any { it == ',' || it == '"' || it == ';' || it == '\n' }) "\"" + s.replace("\"", "\"\"") + "\"" else s

/** Scrive i giocatori in un CSV normalizzato, rileggibile con [parseCsv] (cache dei file caricati). */
fun playersToCsv(list: List<Player>): String {
    val sb = StringBuilder(list.size * 90 + 100)
    sb.append("no,name,pos,nat,PA,VE,HE,TA,CO,SP,FI,GK,TOT,value,stars,team,league,type,key_skills\n")
    for (p in list) {
        sb.append(p.number).append(',')
            .append(csvText(p.name)).append(',')
            .append(csvText(p.position)).append(',')
            .append(csvText(p.nationality))
        for (s in p.skills) sb.append(',').append(s)
        sb.append(',').append(p.gk)
            .append(',').append(p.total)
            .append(',').append(p.valueK * 1000L)
            .append(',').append(if (p.stars % 1.0 == 0.0) p.stars.toInt().toString() else p.stars.toString())
            .append(',').append(csvText(p.club))
            .append(',').append(csvText(p.country))
            .append(',').append(csvText(p.type))
            .append(',').append(csvText(p.keySkills))
            .append('\n')
    }
    return sb.toString()
}

// ------------------------------------------------------------------ filtri

fun applyFilters(
    all: List<Player>,
    f: Filters,
    favorites: Set<String> = emptySet(),
    overrides: Map<String, Int> = emptyMap()
): List<Player> {
    val q = f.query.trim().lowercase()
    val club = f.club.trim().lowercase()
    val vMin = f.valueMin.trim().toIntOrNull()
    val vMax = f.valueMax.trim().toIntOrNull()
    val gMin = f.gkMin.trim().toIntOrNull()
    val gMax = f.gkMax.trim().toIntOrNull()

    val filtered = all.filter { pl ->
        val value = overrides[pl.id] ?: pl.valueK
        (!f.onlyFavorites || pl.id in favorites) &&
            (q.isEmpty() || pl.nameLower.contains(q)) &&
            (club.isEmpty() || pl.clubLower.contains(club)) &&
            (f.country == null || pl.country == f.country) &&
            (f.nationality == null || pl.nationality == f.nationality) &&
            (f.type == null || pl.type == f.type) &&
            (f.positions.isEmpty() || pl.position in f.positions) &&
            (f.minStars == 0 || pl.stars >= f.minStars) &&
            f.keySkills.all { it in pl.keySkills } &&
            (0 until 7).all { i -> pl.skills[i] in f.skillRanges[i] } &&
            (gMin == null || pl.gk >= gMin) &&
            (gMax == null || pl.gk <= gMax) &&
            (vMin == null || value >= vMin) &&
            (vMax == null || value <= vMax)
    }

    val cmp: Comparator<Player> = when (f.sortBy) {
        SortField.NAME -> compareBy<Player> { it.nameLower }
        SortField.VALUE -> compareBy<Player> { overrides[it.id] ?: it.valueK }.thenBy { it.nameLower }
        SortField.TOTAL -> compareBy<Player> { it.total }.thenBy { it.nameLower }
        SortField.STARS -> compareBy<Player> { it.stars }.thenBy { it.nameLower }
        SortField.GK -> compareBy<Player> { it.gk }.thenBy { it.nameLower }
        SortField.P -> compareBy<Player> { it.skills[0] }.thenBy { it.nameLower }
        SortField.V -> compareBy<Player> { it.skills[1] }.thenBy { it.nameLower }
        SortField.H -> compareBy<Player> { it.skills[2] }.thenBy { it.nameLower }
        SortField.T -> compareBy<Player> { it.skills[3] }.thenBy { it.nameLower }
        SortField.C -> compareBy<Player> { it.skills[4] }.thenBy { it.nameLower }
        SortField.S -> compareBy<Player> { it.skills[5] }.thenBy { it.nameLower }
        SortField.F -> compareBy<Player> { it.skills[6] }.thenBy { it.nameLower }
    }
    val sorted = filtered.sortedWith(cmp)
    return if (f.sortDesc) sorted.asReversed() else sorted
}

fun formatValue(k: Int): String =
    if (k >= 1000) {
        val txt = if (k % 1000 == 0) "${k / 1000}" else String.format(Locale.ITALY, "%.1f", k / 1000.0)
        "$txt M"
    } else {
        "$k K"
    }

fun fmt1(x: Double): String = String.format(Locale.ITALY, "%.1f", x)

/**
 * Statistiche di una squadra. Le medie sulle 7 abilità escludono i portieri;
 * per i portieri si usa la media dell'abilità GK.
 */
class TeamStats(
    val count: Int,
    val totalValue: Int,
    val skillAvg: DoubleArray,
    val totalAvg: Double,
    val gkAvg: Double,
    val roleCount: Map<String, Int>,
    val roleAvg: Map<String, Double>
)

fun teamStats(players: List<Player>, valueOf: (Player) -> Int): TeamStats {
    val outfield = players.filter { it.position != "G" }
    val keepers = players.filter { it.position == "G" }
    val skillAvg = DoubleArray(7) { i ->
        if (outfield.isEmpty()) 0.0 else outfield.sumOf { it.skills[i] }.toDouble() / outfield.size
    }
    val totalAvg = if (outfield.isEmpty()) 0.0 else outfield.sumOf { it.total }.toDouble() / outfield.size
    val gkAvg = if (keepers.isEmpty()) 0.0 else keepers.sumOf { it.gk }.toDouble() / keepers.size
    val roleCount = POSITIONS.associateWith { pos -> players.count { it.position == pos } }
    val roleAvg = POSITIONS.associateWith { pos ->
        val list = players.filter { it.position == pos }
        if (list.isEmpty()) 0.0
        else if (pos == "G") list.sumOf { it.gk }.toDouble() / list.size
        else list.sumOf { it.total }.toDouble() / list.size
    }
    return TeamStats(players.size, players.sumOf { valueOf(it) }, skillAvg, totalAvg, gkAvg, roleCount, roleAvg)
}
