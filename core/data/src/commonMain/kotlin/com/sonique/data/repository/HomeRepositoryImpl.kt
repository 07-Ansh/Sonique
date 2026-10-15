@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.sonique.data.repository

import com.sonique.data.parser.parseChart
import com.sonique.data.parser.parseGenreObject
import com.sonique.data.parser.parseMixedContent
import com.sonique.data.parser.parseMoodsMomentObject
import com.sonique.data.parser.parseNewRelease
import com.sonique.domain.data.model.home.CachedHomeData
import com.sonique.domain.data.model.home.HomeItem
import com.sonique.domain.data.model.home.chart.Chart
import com.sonique.domain.data.model.mood.Genre
import com.sonique.domain.data.model.mood.Mood
import com.sonique.domain.data.model.mood.MoodsMoment
import com.sonique.domain.data.model.mood.genre.GenreObject
import com.sonique.domain.data.model.mood.moodmoments.MoodsMomentObject
import com.sonique.domain.manager.DataStoreManager
import com.sonique.domain.repository.HomeRepository
import com.sonique.domain.utils.Resource
import com.sonique.kotlinytmusicscraper.YouTube
import com.sonique.logger.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString

private const val TAG = "HomeRepositoryImpl"
private const val CACHE_HOME_DATA_KEY = "cache_home_data_v2"
private const val HOME_CACHE_TTL_MS = 12 * 60 * 60 * 1000L // 12 hours

internal class HomeRepositoryImpl(
    private val dataStoreManager: DataStoreManager,
    private val youTube: YouTube,
) : HomeRepository {
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        encodeDefaults = true
    }

    override suspend fun getCachedHomeData(): CachedHomeData? =
        withContext(Dispatchers.IO) {
            runCatching {
                val cachedJson = dataStoreManager.getString(CACHE_HOME_DATA_KEY).first()
                if (!cachedJson.isNullOrEmpty()) {
                    json.decodeFromString<CachedHomeData>(cachedJson)
                } else {
                    null
                }
            }.onFailure {
                Logger.e(TAG, "Failed to deserialize cached home data: ${it::class.simpleName}")
            }.getOrNull()
        }

    override fun getHomeData(
        params: String?,
        viewString: String,
        songString: String,
        forceRefresh: Boolean,
    ): Flow<Resource<Pair<String?, List<HomeItem>>>> =
        flow {
            var cacheLoaded = false
            if (params == null) {
                val cached = getCachedHomeData()
                if (cached != null && cached.homeItems.isNotEmpty()) {
                    emit(Resource.Success(cached.continuation to cached.homeItems))
                    cacheLoaded = true
                    val currentTime = Clock.System.now().toEpochMilliseconds()
                    val isFresh = (currentTime - cached.timestamp) < HOME_CACHE_TTL_MS
                    if (isFresh && !forceRefresh) {
                        Logger.d(TAG, "Serving fresh home cache (age: ${(currentTime - cached.timestamp) / 1000 / 60}m), skipping network fetch")
                        return@flow
                    }
                    Logger.d(TAG, "Home cache is stale or forceRefresh requested (forceRefresh=$forceRefresh), fetching from network in background")
                }
            }

            runCatching {
                val limit = dataStoreManager.homeLimit.first()
                youTube
                    .customQuery(browseId = "FEmusic_home", params = params)
                    .onSuccess { result ->
                        if (result.contents
                                ?.singleColumnBrowseResultsRenderer
                                ?.tabs
                                ?.get(0)?.tabRenderer
                                ?.content
                                ?.sectionListRenderer
                                ?.contents
                                ?.get(0)?.musicCarouselShelfRenderer
                                ?.header
                                ?.musicCarouselShelfBasicHeaderRenderer
                                ?.strapline
                                ?.runs
                                ?.get(0)?.text != null
                        ) {
                            val accountName =
                                result.contents
                                    ?.singleColumnBrowseResultsRenderer
                                    ?.tabs
                                    ?.get(0)?.tabRenderer
                                    ?.content
                                    ?.sectionListRenderer
                                    ?.contents
                                    ?.get(0)?.musicCarouselShelfRenderer
                                    ?.header
                                    ?.musicCarouselShelfBasicHeaderRenderer
                                    ?.strapline
                                    ?.runs
                                    ?.get(0)?.text ?: ""
                            val accountThumbUrl =
                                result.contents
                                    ?.singleColumnBrowseResultsRenderer
                                    ?.tabs
                                    ?.get(0)?.tabRenderer
                                    ?.content
                                    ?.sectionListRenderer
                                    ?.contents
                                    ?.get(0)?.musicCarouselShelfRenderer
                                    ?.header
                                    ?.musicCarouselShelfBasicHeaderRenderer
                                    ?.thumbnail
                                    ?.musicThumbnailRenderer
                                    ?.thumbnail
                                    ?.thumbnails
                                    ?.get(0)?.url
                                    ?.replace("s88", "s352") ?: ""
                            if (accountName != "" && accountThumbUrl != "") {
                                dataStoreManager.putString("AccountName", accountName)
                                dataStoreManager.putString("AccountThumbUrl", accountThumbUrl)
                            }
                        }
                        val continueParam =
                            result.contents
                                ?.singleColumnBrowseResultsRenderer
                                ?.tabs
                                ?.get(0)?.tabRenderer
                                ?.content
                                ?.sectionListRenderer
                                ?.continuations
                                ?.get(0)?.nextContinuationData
                                ?.continuation
                        val data =
                            result.contents
                                ?.singleColumnBrowseResultsRenderer
                                ?.tabs
                                ?.get(0)?.tabRenderer
                                ?.content
                                ?.sectionListRenderer
                                ?.contents
                        val list: ArrayList<HomeItem> = arrayListOf()
                        list.addAll(
                            parseMixedContent(
                                data,
                                viewString,
                                songString,
                            ),
                        )
                        Logger.d("Repository", "List size: ${list.size}")
                        if (params == null && list.isNotEmpty()) {
                            runCatching {
                                val cachedData = CachedHomeData(
                                    homeItems = list.toList(),
                                    continuation = continueParam,
                                    timestamp = Clock.System.now().toEpochMilliseconds(),
                                )
                                val jsonString = json.encodeToString(cachedData)
                                dataStoreManager.putString(CACHE_HOME_DATA_KEY, jsonString)
                            }.onFailure {
                                Logger.e(TAG, "Failed to persist home cache: ${it::class.simpleName}")
                            }
                        }
                        emit(Resource.Success(continueParam to list.toList()))
                    }.onFailure { error ->
                        if (!cacheLoaded) {
                            emit(Resource.Error<Pair<String?, List<HomeItem>>>(error.message.toString()))
                        } else {
                            Logger.w(TAG, "Network refresh failed, keeping cached items: ${error::class.simpleName}")
                        }
                    }
            }
        }.flowOn(Dispatchers.IO)


    override fun getHomeDataContinue(
        continueParam: String,
        viewString: String,
        songString: String
    ): Flow<Resource<Pair<String?, List<HomeItem>>>> = flow {
        youTube
            .customQuery(browseId = "", continuation = continueParam)
            .onSuccess { response ->
                val newContinueParam =
                    response.continuationContents
                        ?.sectionListContinuation
                        ?.continuations
                        ?.get(
                            0,
                        )?.nextContinuationData
                        ?.continuation
                Logger.d("Repository", "continueParam: $continueParam")
                val dataContinue =
                    response.continuationContents?.sectionListContinuation?.contents
                val list =
                    parseMixedContent(
                        dataContinue,
                        viewString,
                        songString,
                    )
                emit(Resource.Success(newContinueParam to list))
            }.onFailure {
                emit(Resource.Error<Pair<String?, List<HomeItem>>>(it.message.toString()))
            }
    }.flowOn(Dispatchers.IO)

    override fun getNewRelease(
        newReleaseString: String,
        musicVideoString: String,
        forceRefresh: Boolean,
    ): Flow<Resource<List<HomeItem>>> =
        flow {
            youTube
                .newRelease()
                .onSuccess { result ->
                    emit(Resource.Success<List<HomeItem>>(parseNewRelease(result, newReleaseString, musicVideoString)))
                }.onFailure { error ->
                    emit(Resource.Error<List<HomeItem>>(error.message.toString()))
                }
        }.flowOn(Dispatchers.IO)

    override fun getChartData(countryCode: String, forceRefresh: Boolean): Flow<Resource<Chart>> =
        flow {
            var cacheLoaded = false
            if (!forceRefresh) {
                runCatching {
                    val cachedJson = dataStoreManager.getString("cache_chart_data").first()
                    if (!cachedJson.isNullOrEmpty()) {
                        val result = json.decodeFromString<com.sonique.kotlinytmusicscraper.models.response.BrowseResponse>(cachedJson)
                        val data =
                            result.contents
                                ?.singleColumnBrowseResultsRenderer
                                ?.tabs
                                ?.get(0)?.tabRenderer
                                ?.content
                                ?.sectionListRenderer
                        val chart = parseChart(data)
                        if (chart != null) {
                            emit(Resource.Success<Chart>(chart))
                            cacheLoaded = true
                        }
                    }
                }
            }

            if (!cacheLoaded || forceRefresh) {
                runCatching {
                    youTube
                        .customQuery("FEmusic_charts", country = countryCode)
                        .onSuccess { result ->
                            val data =
                                result.contents
                                    ?.singleColumnBrowseResultsRenderer
                                    ?.tabs
                                    ?.get(0)?.tabRenderer
                                    ?.content
                                    ?.sectionListRenderer
                            val chart = parseChart(data)
                            if (chart != null) {
                                runCatching {
                                    val jsonString = json.encodeToString(result)
                                    dataStoreManager.putString("cache_chart_data", jsonString)
                                }
                                emit(Resource.Success<Chart>(chart))
                            } else {
                                emit(Resource.Error<Chart>("Error"))
                            }
                        }.onFailure { error ->
                            emit(Resource.Error<Chart>(error.message.toString()))
                        }
                }
            }
        }.flowOn(Dispatchers.IO)

    override fun getMoodAndMomentsData(forceRefresh: Boolean): Flow<Resource<Mood>> =
        flow {
            runCatching {
                youTube
                    .moodAndGenres()
                    .onSuccess { result ->
                        val listMoodMoments: ArrayList<MoodsMoment> = arrayListOf()
                        val listGenre: ArrayList<Genre> = arrayListOf()
                        result[0].let { moodsmoment ->
                            for (item in moodsmoment.items) {
                                listMoodMoments.add(
                                    MoodsMoment(
                                        params = item.endpoint.params ?: "",
                                        title = item.title,
                                    ),
                                )
                            }
                        }
                        result[1].let { genres ->
                            for (item in genres.items) {
                                listGenre.add(
                                    Genre(
                                        params = item.endpoint.params ?: "",
                                        title = item.title,
                                    ),
                                )
                            }
                        }
                        emit(Resource.Success<Mood>(Mood(listGenre, listMoodMoments)))
                    }.onFailure { e ->
                        emit(Resource.Error<Mood>(e.message.toString()))
                    }
            }
        }.flowOn(Dispatchers.IO)

    override fun getMoodData(params: String): Flow<Resource<MoodsMomentObject>> =
        flow {
            runCatching {
                youTube
                    .customQuery(
                        browseId = "FEmusic_moods_and_genres_category",
                        params = params,
                    ).onSuccess { result ->
                        val data = parseMoodsMomentObject(result)
                        if (data != null) {
                            emit(Resource.Success<MoodsMomentObject>(data))
                        } else {
                            emit(Resource.Error<MoodsMomentObject>("Error"))
                        }
                    }.onFailure { e ->
                        emit(Resource.Error<MoodsMomentObject>(e.message.toString()))
                    }
            }
        }.flowOn(Dispatchers.IO)

    override fun getGenreData(params: String): Flow<Resource<GenreObject>> =
        flow {
            runCatching {
                youTube
                    .customQuery(
                        browseId = "FEmusic_moods_and_genres_category",
                        params = params,
                    ).onSuccess { result ->
                        val data = parseGenreObject(result)
                        if (data != null) {
                            emit(Resource.Success<GenreObject>(data))
                        } else {
                            emit(Resource.Error<GenreObject>("Error"))
                        }
                    }.onFailure { e ->
                        emit(Resource.Error<GenreObject>(e.message.toString()))
                    }
            }
        }.flowOn(Dispatchers.IO)
}

