package ru.rin.tv

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

sealed interface SearchState {
    object Idle : SearchState
    class Loading(val message: String, val progress: Float) : SearchState
    class Done(val results: List<Found>) : SearchState
    class Failed(val message: String) : SearchState
}

sealed interface MovieState {
    object Idle : MovieState
    class Loading(val message: String) : MovieState
    class Done(val outcome: MovieOutcome) : MovieState
    class Failed(val message: String) : MovieState
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("rintv", 0)
    private val library = Library(app)

    val themeIdx = MutableStateFlow(prefs.getInt("theme", 0).coerceIn(0, RinThemes.size - 1))
    val fontIdx = MutableStateFlow(prefs.getInt("font", 0).coerceIn(0, RinFonts.size - 1))

    val playlists = MutableStateFlow<List<LoadedPlaylist>>(emptyList())
    val search = MutableStateFlow<SearchState>(SearchState.Idle)
    val searchCategory = MutableStateFlow("tv")

    private var searchJob: Job? = null

    val movies = MutableStateFlow<MovieState>(MovieState.Idle)
    private var movieJob: Job? = null

    fun searchMovies(query: String) {
        if (query.isBlank()) return
        movieJob?.cancel()
        movieJob = viewModelScope.launch {
            movies.value = MovieState.Loading("Опрашиваю трекеры…")
            try {
                var out = withContext(Dispatchers.IO) { TorrentSearch.search(query) }
                val failed = out.sites.count { it.count == null }
                val bad = failed >= 2 || (out.results.isEmpty() && failed >= 1)
                if (bad && ProxyManager.mode == ProxyManager.Mode.AUTO && ProxyManager.active == null) {
                    AppLog.log("VPN", "Недоступно трекеров: $failed — включаю обход блокировок автоматически")
                    movies.value = MovieState.Loading("Часть трекеров недоступна — включаю обход блокировок…")
                    val ok = withContext(Dispatchers.IO) { ProxyManager.findAndActivate("трекеры не отвечают") }
                    if (ok) {
                        movies.value = MovieState.Loading("Повторяю поиск через прокси…")
                        val again = withContext(Dispatchers.IO) { TorrentSearch.search(query) }
                        if (again.results.size >= out.results.size) out = again
                    }
                }
                movies.value = if (out.sites.all { it.count == null }) {
                    MovieState.Failed("Ни один трекер не отвечает даже через обход блокировок. Откройте вкладку «Журнал» и отправьте его разработчику.")
                } else {
                    MovieState.Done(out)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.log("SEARCH", "Ошибка поиска: ${e.javaClass.simpleName} ${e.message}")
                movies.value = MovieState.Failed("Ошибка поиска: ${e.message ?: "неизвестная"}")
            }
        }
    }

    init {
        viewModelScope.launch(Dispatchers.IO) {
            playlists.value = library.loadAll()
        }
    }

    fun setTheme(i: Int) {
        themeIdx.value = i
        prefs.edit().putInt("theme", i).apply()
    }

    fun setFont(i: Int) {
        fontIdx.value = i
        prefs.edit().putInt("font", i).apply()
    }

    fun startSearch(query: String) {
        if (query.isBlank()) return
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            search.value = SearchState.Loading("Ищу плейлисты…", 0f)
            try {
                val out = withContext(Dispatchers.IO) {
                    Repository.search(query) { msg, p -> search.value = SearchState.Loading(msg, p) }
                }
                searchCategory.value = out.categoryId
                search.value = if (out.found.isEmpty()) {
                    SearchState.Failed("Рабочих плейлистов не найдено. Проверьте интернет или измените запрос.")
                } else {
                    SearchState.Done(out.found)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                search.value = SearchState.Failed("Ошибка поиска: ${e.message ?: "неизвестная"}")
            }
        }
    }

    fun install(f: Found) {
        val catId = searchCategory.value
        viewModelScope.launch(Dispatchers.IO) {
            val old = playlists.value.filter { it.meta.title == f.title && it.meta.source == f.source }
            old.forEach { library.deleteFile(it.meta.id) }
            val meta = InstalledPlaylist(
                UUID.randomUUID().toString().take(8), f.title, f.source, catId, f.channels.size
            )
            val loaded = LoadedPlaylist(meta, f.channels)
            val all = playlists.value.filterNot { it in old } + loaded
            library.saveAll(all, loaded)
            playlists.value = all
        }
    }

    fun remove(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            library.deleteFile(id)
            val all = playlists.value.filterNot { it.meta.id == id }
            library.saveAll(all, null)
            playlists.value = all
        }
    }
}
