package it.paolo.swosscout

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.ByteArrayInputStream
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val appContext = app.applicationContext
    private val userData = UserData(appContext)

    // --- dati
    var loading by mutableStateOf(true)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var totalPlayers by mutableStateOf(0)
        private set
    var countries by mutableStateOf<List<String>>(emptyList())
        private set
    var nationalities by mutableStateOf<List<String>>(emptyList())
        private set
    var clubs by mutableStateOf<List<ClubEntry>>(emptyList())
        private set
    var usingCustomCsv by mutableStateOf(false)
        private set
    var dataVersion by mutableStateOf("")
        private set
    var hasKeySkills by mutableStateOf(false)
        private set
    var importing by mutableStateOf(false)
        private set
    var importStatus by mutableStateOf<ImportStatus?>(null)
        private set

    // --- lista e filtri
    var filters by mutableStateOf(Filters())
        private set
    var results by mutableStateOf<List<Player>>(emptyList())
        private set
    var favorites by mutableStateOf<Set<String>>(emptySet())
        private set
    var overrides by mutableStateOf<Map<String, Int>>(emptyMap())
        private set

    // --- impostazioni
    var lang by mutableStateOf(Lang.fromCode(userData.loadLang()))
        private set
    var dark by mutableStateOf(userData.loadDark())
        private set

    // --- la mia squadra e confronto
    var myTeamKey by mutableStateOf<String?>(userData.loadTeam())
        private set
    var myPlayers by mutableStateOf<List<Player>>(emptyList())
        private set
    var compareMine by mutableStateOf<Player?>(null)
        private set
    var compareScout by mutableStateOf<Player?>(null)
        private set
    var otherTeamKey by mutableStateOf<String?>(null)
        private set
    var otherPlayers by mutableStateOf<List<Player>>(emptyList())
        private set

    private var all: List<Player> = emptyList()
    private var job: Job? = null

    val allPlayers: List<Player>
        get() = all

    init {
        favorites = userData.loadFavorites()
        overrides = userData.loadOverrides()
        loadData()
    }

    // ------------------------------------------------------------ caricamento dati

    private fun customFile() = File(appContext.filesDir, CUSTOM_FILE)

    private fun loadData() {
        viewModelScope.launch {
            try {
                val custom = customFile()
                var list: List<Player> = emptyList()
                var useCustom = false
                if (custom.exists()) {
                    list = withContext(Dispatchers.IO) {
                        try {
                            custom.inputStream().use { parseCsv(it) }
                        } catch (e: Exception) {
                            emptyList()
                        }
                    }
                    useCustom = list.isNotEmpty()
                    if (!useCustom) custom.delete()
                }
                val version: String
                if (useCustom) {
                    version = userData.loadDbVersion()
                } else {
                    list = withContext(Dispatchers.IO) {
                        appContext.assets.open("players.csv").use { parseCsv(it) }
                    }
                    version = withContext(Dispatchers.IO) {
                        try {
                            appContext.assets.open("db_version.txt").bufferedReader().use { it.readText().trim() }
                        } catch (e: Exception) {
                            ""
                        }
                    }
                }
                applyData(list, useCustom, version)
            } catch (e: Exception) {
                error = e.message ?: "Database error"
                loading = false
            }
        }
    }

    private suspend fun applyData(list: List<Player>, custom: Boolean, version: String) {
        val prepared = withContext(Dispatchers.Default) {
            Triple(
                list.map { it.country }.distinct().sorted(),
                list.map { it.nationality }.distinct().sorted(),
                list.map { ClubEntry("${it.country}|${it.club}", "${it.club} (${it.country})") }
                    .distinct()
                    .sortedBy { it.label }
            )
        }
        all = list
        totalPlayers = list.size
        countries = prepared.first
        nationalities = prepared.second
        clubs = prepared.third
        usingCustomCsv = custom
        dataVersion = version
        hasKeySkills = list.any { it.keySkills.isNotEmpty() }
        migrateUserData(list)
        loading = false
        recomputeTeam()
        compareMine = null
        compareScout = null
        refilter(0)
    }

    /**
     * Con un database diverso gli identificativi possono cambiare (es. "ENG|ARSENAL|..." diventa
     * "ENGLAND|ARSENAL|..."): ritrovo preferiti, valori modificati e squadra dal resto della chiave.
     */
    private fun migrateUserData(list: List<Player>) {
        val ids = HashSet<String>(list.size * 2)
        val bySuffix = HashMap<String, String>()
        for (p in list) {
            ids.add(p.id)
            val suffix = p.id.substringAfter('|')
            if (!bySuffix.containsKey(suffix)) bySuffix[suffix] = p.id
        }

        fun remap(key: String): String =
            if (key in ids) key else (bySuffix[key.substringAfter('|')] ?: key)

        val newFav = favorites.map { remap(it) }.toSet()
        if (newFav != favorites) {
            favorites = newFav
            userData.saveFavorites(newFav)
        }

        val newOv = HashMap<String, Int>()
        for ((k, v) in overrides) newOv[remap(k)] = v
        if (newOv != overrides) {
            overrides = newOv
            userData.saveOverrides(newOv)
        }

        val team = myTeamKey
        if (team != null && clubs.none { it.key == team }) {
            val clubName = team.substringAfter('|')
            val matches = clubs.filter { it.key.substringAfter('|') == clubName }
            if (matches.size == 1) {
                myTeamKey = matches[0].key
                userData.saveTeam(matches[0].key)
            }
        }
    }

    /** Carica un file scelto dall'utente (Excel .xlsx o CSV); se valido sostituisce il database. */
    fun importCsv(uri: Uri) {
        viewModelScope.launch {
            importing = true
            val result: Pair<List<Player>, String?>? = withContext(Dispatchers.IO) {
                try {
                    readUri(uri)
                } catch (e: Exception) {
                    null
                }
            }
            if (result == null) {
                importStatus = ImportStatus(false, 0)
            } else {
                applyData(result.first, true, result.second ?: "")
                importStatus = ImportStatus(true, result.first.size)
            }
            importing = false
        }
    }

    private fun readUri(uri: Uri): Pair<List<Player>, String?>? {
        val bytes = appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
        val isXlsx = bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()

        var players: List<Player> = emptyList()
        var version: String? = null
        if (isXlsx) {
            val tmp = File(appContext.cacheDir, "import.xlsx")
            try {
                tmp.writeBytes(bytes)
                val r = XlsxReader.read(tmp)
                players = r.players
                version = r.version
            } finally {
                tmp.delete()
            }
        } else {
            players = parseCsv(ByteArrayInputStream(bytes))
        }
        if (players.isEmpty()) return null

        // salvo una copia normalizzata (CSV): i prossimi avvii sono veloci
        customFile().writeText(playersToCsv(players))
        userData.saveDbVersion(version ?: "")
        return Pair(players, version)
    }

    /** Torna al database integrato nell'app. */
    fun resetCsv() {
        customFile().delete()
        userData.saveDbVersion("")
        loadData()
    }

    fun clearImportStatus() {
        importStatus = null
    }

    // ------------------------------------------------------------ filtri

    fun updateFilters(f: Filters) {
        filters = f
        refilter(120)
    }

    fun toggleFavorite(p: Player) {
        favorites = if (p.id in favorites) favorites - p.id else favorites + p.id
        userData.saveFavorites(favorites)
        if (filters.onlyFavorites) refilter(0)
    }

    /** Imposta un valore personalizzato (in migliaia); null o uguale all'originale = ripristina. */
    fun setCustomValue(p: Player, k: Int?) {
        overrides = if (k == null || k == p.valueK) overrides - p.id else overrides + (p.id to k)
        userData.saveOverrides(overrides)
        refilter(0)
    }

    fun valueOf(p: Player): Int = overrides[p.id] ?: p.valueK

    private fun refilter(delayMs: Long) {
        job?.cancel()
        job = viewModelScope.launch {
            if (delayMs > 0) delay(delayMs)
            val f = filters
            val fav = favorites
            val ov = overrides
            results = withContext(Dispatchers.Default) { applyFilters(all, f, fav, ov) }
        }
    }

    // ------------------------------------------------------------ impostazioni

    fun chooseLang(l: Lang) {
        lang = l
        userData.saveLang(l.code)
    }

    fun chooseDark(value: Boolean) {
        dark = value
        userData.saveDark(value)
    }

    // ------------------------------------------------------------ squadra e confronto

    fun chooseTeam(key: String?) {
        val changed = key != myTeamKey
        myTeamKey = key
        userData.saveTeam(key)
        recomputeTeam()
        if (changed) compareMine = null
    }

    fun teamLabel(): String = clubs.firstOrNull { it.key == myTeamKey }?.label ?: ""

    private fun recomputeTeam() {
        myPlayers = playersOf(myTeamKey)
        otherPlayers = playersOf(otherTeamKey)
    }

    private fun playersOf(key: String?): List<Player> {
        if (key == null) return emptyList()
        val country = key.substringBefore('|')
        val club = key.substringAfter('|')
        return all
            .filter { it.country == country && it.club == club }
            .sortedWith(
                compareBy<Player> { POSITIONS.indexOf(it.position) }.thenByDescending { it.total }
            )
    }

    /** Seconda squadra per il confronto tra squadre. */
    fun chooseOtherTeam(key: String?) {
        otherTeamKey = key
        otherPlayers = playersOf(key)
    }

    fun otherLabel(): String = clubs.firstOrNull { it.key == otherTeamKey }?.label ?: ""

    fun pickMine(p: Player) {
        compareMine = p
    }

    fun pickScout(p: Player) {
        compareScout = p
    }

    companion object {
        private const val CUSTOM_FILE = "players_custom.csv"
    }
}
