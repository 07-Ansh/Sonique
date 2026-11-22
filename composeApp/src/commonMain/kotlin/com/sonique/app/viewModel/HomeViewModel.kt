package com.sonique.app.viewModel

import androidx.lifecycle.viewModelScope
import com.sonique.common.SELECTED_LANGUAGE
import com.sonique.common.SUPPORTED_LANGUAGE
import com.sonique.domain.data.entities.SongEntity
import com.sonique.domain.data.model.home.HomeItem
import com.sonique.domain.data.model.home.Content
import com.sonique.domain.data.model.home.chart.Chart
import com.sonique.domain.data.model.mood.Mood
import com.sonique.domain.manager.DataStoreManager
import com.sonique.domain.manager.DataStoreManager.Values.TRUE
import com.sonique.domain.repository.HomeRepository
import com.sonique.domain.utils.Resource
import com.sonique.logger.Logger
import com.sonique.app.viewModel.base.BaseViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import sonique.composeapp.generated.resources.Res
import sonique.composeapp.generated.resources.music_video
import sonique.composeapp.generated.resources.new_release
import sonique.composeapp.generated.resources.song
import sonique.composeapp.generated.resources.view_count
import com.sonique.domain.repository.SongRepository
import com.sonique.domain.data.model.searchResult.songs.Album
import com.sonique.domain.data.model.searchResult.songs.Artist
import com.sonique.domain.data.model.searchResult.songs.Thumbnail

class HomeViewModel(
    private val dataStoreManager: DataStoreManager,
    private val homeRepository: HomeRepository,
    private val songRepository: SongRepository,
) : BaseViewModel() {
    private val _homeItemList: MutableStateFlow<List<HomeItem>> =
        MutableStateFlow(cachedHomeItemList ?: listOf())
    val homeItemList: StateFlow<List<HomeItem>> = _homeItemList

    private val _speedDialData: MutableStateFlow<HomeItem?> = MutableStateFlow(cachedSpeedDialData)
    val speedDialData: StateFlow<HomeItem?> = _speedDialData

    private var _homeListState = MutableStateFlow<ListState>(if (cachedHomeItemList != null) ListState.IDLE else ListState.LOADING)
    val homeListState: StateFlow<ListState> = _homeListState

    private var _continuation = MutableStateFlow<String?>(cachedContinuation)
    val continuation: StateFlow<String?> = _continuation

    private val _exploreMoodItem: MutableStateFlow<Mood?> = MutableStateFlow(cachedExploreMoodItem)
    val exploreMoodItem: StateFlow<Mood?> = _exploreMoodItem
    private val _accountInfo: MutableStateFlow<Pair<String?, String?>?> = MutableStateFlow(null)
    val accountInfo: StateFlow<Pair<String?, String?>?> = _accountInfo

    private var homeJob: Job? = null

    val showSnackBarErrorState = MutableSharedFlow<String>()

    private val _chart: MutableStateFlow<Chart?> = MutableStateFlow(cachedChart)
    val chart: StateFlow<Chart?> = _chart
    private val _newRelease: MutableStateFlow<List<HomeItem>> = MutableStateFlow(cachedNewRelease ?: arrayListOf())
    val newRelease: StateFlow<List<HomeItem>> = _newRelease
    var regionCodeChart: MutableStateFlow<String?> = MutableStateFlow(null)

    val loading = MutableStateFlow<Boolean>(cachedHomeItemList == null)
    val isRefreshing = MutableStateFlow<Boolean>(false)
    val loadingChart = MutableStateFlow<Boolean>(cachedChart == null)
    private var regionCode: String = ""
    private var language: String = ""

    private val _songEntity: MutableStateFlow<SongEntity?> = MutableStateFlow(null)
    val songEntity: StateFlow<SongEntity?> = _songEntity

    private var _params: MutableStateFlow<String?> = MutableStateFlow(cachedParams)
    val params: StateFlow<String?> = _params

     
    private val _showLogInAlert: MutableStateFlow<Boolean> = MutableStateFlow(false)
    val showLogInAlert: StateFlow<Boolean> = _showLogInAlert

    private val _isError = MutableStateFlow(false)
    val isError: StateFlow<Boolean> = _isError

    val dataSyncId =
        dataStoreManager
            .dataSyncId
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "")

    init {
        _speedDialData.value = cachedSpeedDialData
        if (!cachedHomeItemList.isNullOrEmpty()) {
            _homeItemList.value = cachedHomeItemList!!
            if (_speedDialData.value == null) {
                viewModelScope.launch {
                    populateSpeedDialData(cachedHomeItemList!!)
                }
            }
            _continuation.value = cachedContinuation
            _homeListState.value = if (cachedContinuation.isNullOrEmpty()) ListState.PAGINATION_EXHAUST else ListState.IDLE
            loading.value = false
        } else {
            viewModelScope.launch {
                val cached = homeRepository.getCachedHomeData()
                if (cached != null && cached.homeItems.isNotEmpty()) {
                    cachedHomeItemList = cached.homeItems
                    cachedContinuation = cached.continuation
                    _homeItemList.value = cached.homeItems
                    populateSpeedDialData(cached.homeItems)
                    _continuation.value = cached.continuation
                    _homeListState.value = if (cached.continuation.isNullOrEmpty()) ListState.PAGINATION_EXHAUST else ListState.IDLE
                    loading.value = false
                } else {
                    populateSpeedDialData(emptyList(), forceLocalFallback = true)
                }
            }
        }

        viewModelScope.launch {
            combine(
                dataStoreManager.cookie,
                dataStoreManager.shouldShowLogInRequiredAlert
            ) { cookie, showAlert ->
                cookie.isEmpty() && showAlert == DataStoreManager.Values.TRUE
            }.collect { shouldShow ->
                _showLogInAlert.update { shouldShow }
            }
        }
        homeJob = Job()
        viewModelScope.launch {
            regionCodeChart.value = dataStoreManager.chartKey.first()
            language = dataStoreManager.getString(SELECTED_LANGUAGE).first()
                ?: SUPPORTED_LANGUAGE.codes.first()

            getHomeItemList(params.value, forceRefresh = false)

            launch {
                dataStoreManager.location.distinctUntilChanged().drop(1).collect {
                    regionCode = it
                    getHomeItemList(params.value, forceRefresh = true)
                }
            }

            launch {
                dataStoreManager.language.distinctUntilChanged().drop(1).collect {
                    language = it
                    getHomeItemList(params.value, forceRefresh = true)
                }
            }

            launch {
                dataStoreManager.cookie.distinctUntilChanged().drop(1).collect { cookie ->
                    if (cookie.isNotEmpty()) {
                        Logger.w(tag, "Cookie changed, refreshing home")
                        _accountInfo.emit(
                            Pair(
                                dataStoreManager.getString("AccountName").first(),
                                dataStoreManager.getString("AccountThumbUrl").first(),
                            ),
                        )
                        getHomeItemList(params.value, forceRefresh = true)
                    }
                }
            }

            launch {
                params.drop(1).collectLatest {
                    getHomeItemList(it, forceRefresh = true)
                }
            }
        }
    }

    fun doneShowLogInAlert(neverShowAgain: Boolean = false) {
        viewModelScope.launch {
            _showLogInAlert.update { false }
            if (neverShowAgain) {
                dataStoreManager.setShouldShowLogInRequiredAlert(false)
            }
        }
    }

    fun getHomeItemList(params: String? = null, forceRefresh: Boolean = false) {
        if (_homeItemList.value.isEmpty()) {
            loading.value = true
            _homeListState.value = ListState.LOADING
        }
        if (forceRefresh) {
            isRefreshing.value = true
        }
        homeJob?.cancel()
        homeJob =
            viewModelScope.launch {
                try {
                    language =
                        dataStoreManager.getString(SELECTED_LANGUAGE).first()
                            ?: SUPPORTED_LANGUAGE.codes.first()
                    regionCode = dataStoreManager.location.first() ?: ""

                    // Fetch secondary endpoints in parallel without blocking the primary home feed
                    launch {
                        homeRepository.getMoodAndMomentsData(forceRefresh = forceRefresh).collect { mood ->
                            if (mood is Resource.Success) {
                                _exploreMoodItem.value = mood.data
                                cachedExploreMoodItem = mood.data
                            }
                        }
                    }
                    launch {
                        homeRepository.getChartData(dataStoreManager.chartKey.first(), forceRefresh = forceRefresh).collect { chartResult ->
                            if (chartResult is Resource.Success) {
                                _chart.value = chartResult.data
                                cachedChart = chartResult.data
                            }
                        }
                    }
                    launch {
                        homeRepository.getNewRelease(
                            getString(Res.string.new_release),
                            getString(Res.string.music_video),
                            forceRefresh = forceRefresh,
                        ).collect { newReleaseResult ->
                            if (newReleaseResult is Resource.Success) {
                                _newRelease.value = newReleaseResult.data ?: arrayListOf()
                                cachedNewRelease = newReleaseResult.data
                            }
                        }
                    }

                    // Primary home feed
                    homeRepository.getHomeData(
                        params,
                        getString(Res.string.view_count),
                        getString(Res.string.song),
                        forceRefresh = forceRefresh,
                    ).collect { home ->
                        when (home) {
                            is Resource.Success -> {
                                _isError.value = false
                                _continuation.value = home.data?.first
                                val list = home.data?.second ?: listOf()
                                _homeItemList.value = list
                                if (params == null) {
                                    populateSpeedDialData(list)
                                } else {
                                    if (_speedDialData.value == null || _speedDialData.value?.contents?.isEmpty() == true) {
                                        populateSpeedDialData(list, forceLocalFallback = true)
                                    }
                                }

                                cachedHomeItemList = list
                                cachedContinuation = home.data?.first
                                cachedParams = params
                            }

                            is Resource.Error -> {
                                if (_homeItemList.value.isEmpty()) {
                                    _isError.value = true
                                    _continuation.value = null
                                    _homeItemList.value = listOf()
                                    if (_speedDialData.value == null) {
                                        populateSpeedDialData(emptyList(), forceLocalFallback = true)
                                    }
                                    showSnackBarErrorState.emit(home.message ?: "Unknown error")
                                }
                                Logger.w("HomeViewModel", "getHomeItemList Error: ${home::class.simpleName}")
                            }
                        }
                        if (_continuation.value.isNullOrEmpty()) {
                            _homeListState.value = ListState.PAGINATION_EXHAUST
                        } else {
                            _homeListState.value = ListState.IDLE
                        }
                        loading.value = false
                        isRefreshing.value = false
                    }
                } finally {
                    loading.value = false
                    isRefreshing.value = false
                }
            }
    }

    fun getContinueHomeItem(
        continuation: String?,
    ) {
        viewModelScope.launch {
            if (continuation.isNullOrEmpty()) {
                _homeListState.value = ListState.PAGINATION_EXHAUST
                return@launch
            } else {
                log("Get more home item with continuation: $continuation")
                _homeListState.value = ListState.PAGINATING
                homeRepository.getHomeDataContinue(
                    continuation,
                    getString(Res.string.view_count),
                    getString(Res.string.song),
                ).collect { home ->
                    when (home) {
                        is Resource.Success -> {
                            _continuation.value = home.data?.first
                            val newItems = home.data?.second ?: listOf()
                            _homeItemList.update { it + newItems }
                            if (home.data?.first.isNullOrEmpty()) {
                                _homeListState.value = ListState.PAGINATION_EXHAUST
                            } else {
                                _homeListState.value = ListState.IDLE
                            }
                        }

                        is Resource.Error -> {
                            _continuation.value = null
                            Logger.w(tag, "getContinueHomeItem: ${home::class.simpleName}")
                            showSnackBarErrorState.emit(home.message ?: "Unknown error")
                            _homeListState.value = ListState.PAGINATION_EXHAUST
                        }
                    }
                }
            }
        }
    }

    fun exploreChart(region: String) {
        viewModelScope.launch {
            loadingChart.value = true
            homeRepository
                .getChartData(
                    region,
                ).collect { values ->
                    regionCodeChart.value = region
                    dataStoreManager.setChartKey(region)
                    when (values) {
                        is Resource.Success -> {
                            _chart.value = values.data
                        }

                        else -> {
                            _chart.value = null
                        }
                    }
                    loadingChart.value = false
                }
        }
    }

    fun setParams(params: String?) {
        _params.value = params
    }

    private fun calculateSpeedDialData(homeData: List<HomeItem>): HomeItem? {
        if (homeData.isEmpty()) return null
        
        val priorityKeywords = listOf("listen again")
        val generalKeywords = listOf(
            "quick picks", "albums for you", "your daily discover",
            "long listens", "from your library", "featured playlists for you"
        )
        val priorityContents = mutableListOf<Content>()
        val generalContents = mutableListOf<Content>()

        homeData.forEach { section ->
            val titleLower = section.title.lowercase()
            val subtitleLower = section.subtitle?.lowercase() ?: ""
            
            val contents = section.contents.filterNotNull().filter { it.videoId != null && it.videoId != "" }
            if (priorityKeywords.any { it in titleLower || it in subtitleLower }) {
                priorityContents.addAll(contents)
            } else if (generalKeywords.any { it in titleLower || it in subtitleLower }) {
                generalContents.addAll(contents)
            }
        }

        val distinctPriority = priorityContents.distinctBy { it.title }.shuffled()
        val remainingGeneral = generalContents.filter { gen -> distinctPriority.none { pri -> pri.title == gen.title } }.distinctBy { it.title }.shuffled()
        // Prioritize Listen Again items at the very beginning
        val combined = (distinctPriority + remainingGeneral)
        val targetSize = 54
        val finalList = combined.toMutableList()
        if (finalList.size < targetSize) {
            val allOtherContents = homeData.flatMap { it.contents }
                .filterNotNull()
                .filter { it.videoId != null && it.videoId != "" }
                .filter { other -> combined.none { c -> c.title == other.title } }
                .distinctBy { it.title }
                .shuffled()
            finalList.addAll(allOtherContents)
        }

        val finalContents = finalList.distinctBy { it.title }.take(targetSize)

        if (finalContents.isEmpty()) return null
        return HomeItem(
            title = "Continue Listening",
            contents = finalContents
        )
    }

    private fun SongEntity.toContent(): Content? {
        if (videoId.isEmpty()) return null
        return Content(
            album = albumName?.let { Album(name = it, id = albumId ?: "") },
            artists = artistName?.map { Artist(name = it, id = "") } ?: emptyList(),
            description = null,
            isExplicit = isExplicit,
            playlistId = null,
            browseId = null,
            thumbnails = listOfNotNull(thumbnails?.takeIf { it.isNotBlank() }?.let { Thumbnail(url = it, width = 0, height = 0) }),
            title = title,
            videoId = videoId,
            views = null,
            durationSeconds = durationSeconds
        )
    }

    private suspend fun populateSpeedDialData(homeData: List<HomeItem>, forceLocalFallback: Boolean = false) {
        val extracted = calculateSpeedDialData(homeData)
        val targetSize = 54
        val contents: MutableList<Content> = extracted?.contents?.filterNotNull()?.toMutableList() ?: mutableListOf()

        // Supplement from local Room database when remote items are sparse or missing
        if (contents.size < 18 || forceLocalFallback) {
            runCatching {
                val recentSongs = songRepository.getRecentSong(limit = 30, offset = 0)
                val localContents = recentSongs.mapNotNull { it.toContent() }
                for (local in localContents) {
                    if (contents.size >= targetSize) break
                    val localVideoId = local.videoId
                    if (localVideoId != null && contents.none { it.videoId == localVideoId }) {
                        contents.add(local)
                    }
                }
            }
        }

        if (contents.isNotEmpty()) {
            val updated = HomeItem(
                title = "Continue Listening",
                contents = contents.distinctBy { it.videoId ?: it.title }.take(targetSize)
            )
            _speedDialData.value = updated
            cachedSpeedDialData = updated
        } else if (_speedDialData.value == null && cachedSpeedDialData != null) {
            _speedDialData.value = cachedSpeedDialData
        }
    }

    fun playAll(item: HomeItem) {
        item.playAllEndpoint?.let { playFromEndpoint(it, item.title) }
    }

    override fun onCleared() {
        super.onCleared()
        homeJob?.cancel()
    }

    companion object {
        private var cachedSpeedDialData: HomeItem? = null
        private var cachedHomeItemList: List<HomeItem>? = null
        private var cachedChart: Chart? = null
        private var cachedNewRelease: List<HomeItem>? = null
        private var cachedExploreMoodItem: Mood? = null
        private var cachedContinuation: String? = null
        private var cachedParams: String? = null
         
        const val HOME_PARAMS_RELAX = "ggM8SgQIBxADSgQIBRABSgQICRABSgQIChABSgQIDRABSgQICBABSgQIBBABSgQIDhABSgQIAxABSgQIBhAB"
        const val HOME_PARAMS_SLEEP = "ggM8SgQIBxABSgQIBRADSgQICRABSgQIChABSgQIDRABSgQICBABSgQIBBABSgQIDhABSgQIAxABSgQIBhAB"
        const val HOME_PARAMS_ENERGIZE = "ggM8SgQIBxABSgQIBRABSgQICRADSgQIChABSgQIDRABSgQICBABSgQIBBABSgQIDhABSgQIAxABSgQIBhAB"
        const val HOME_PARAMS_SAD = "ggM8SgQIBxABSgQIBRABSgQICRABSgQIChADSgQIDRABSgQICBABSgQIBBABSgQIDhABSgQIAxABSgQIBhAB"
        const val HOME_PARAMS_ROMANCE = "ggM8SgQIBxABSgQIBRABSgQICRABSgQIChABSgQIDRADSgQICBABSgQIBBABSgQIDhABSgQIAxABSgQIBhAB"
        const val HOME_PARAMS_FEEL_GOOD = "ggM8SgQIBxABSgQIBRABSgQICRABSgQIChABSgQIDRABSgQICBADSgQIBBABSgQIDhABSgQIAxABSgQIBhAB"
        const val HOME_PARAMS_WORKOUT = "ggM8SgQIBxABSgQIBRABSgQICRABSgQIChABSgQIDRABSgQICBABSgQIBBADSgQIDhABSgQIAxABSgQIBhAB"
        const val HOME_PARAMS_PARTY = "ggM8SgQIBxABSgQIBRABSgQICRABSgQIChABSgQIDRABSgQICBABSgQIBBABSgQIDhADSgQIAxABSgQIBhAB"
        const val HOME_PARAMS_COMMUTE = "ggM8SgQIBxABSgQIBRABSgQICRABSgQIChABSgQIDRABSgQICBABSgQIBBABSgQIDhABSgQIAxADSgQIBhAB"
        const val HOME_PARAMS_FOCUS = "ggM8SgQIBxABSgQIBRABSgQICRABSgQIChABSgQIDRABSgQICBABSgQIBBABSgQIDhABSgQIAxABSgQIBhAD"
    }
}

