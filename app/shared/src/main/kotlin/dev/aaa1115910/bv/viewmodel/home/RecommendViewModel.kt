package dev.aaa1115910.bv.viewmodel.home

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.aaa1115910.biliapi.entity.home.RecommendPage
import dev.aaa1115910.biliapi.entity.ugc.UgcItem
import dev.aaa1115910.biliapi.repositories.RecommendVideoRepository
import dev.aaa1115910.biliapi.repositories.UserRepository
import dev.aaa1115910.bv.BVApp
import dev.aaa1115910.bv.BuildConfig
import dev.aaa1115910.bv.util.Prefs
import dev.aaa1115910.bv.util.addAllWithMainContext
import dev.aaa1115910.bv.util.fError
import dev.aaa1115910.bv.util.fInfo
import dev.aaa1115910.bv.util.toast
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.android.annotation.KoinViewModel

@KoinViewModel
class RecommendViewModel(
    private val recommendVideoRepository: RecommendVideoRepository,
    private val userRepository: UserRepository
) : ViewModel() {
    private val logger = KotlinLogging.logger {}
    val recommendVideoList = mutableStateListOf<UgcItem>()

    @Volatile
    private var upperList: Set<String> =
        runCatching { Prefs.upperList.toSet() }.getOrDefault(emptySet())

    @Volatile
    private var upperListLoaded = false

    private var nextPage = RecommendPage()
    private val loadMutex = Mutex()
    var refreshing by mutableStateOf(true)
    var loading by mutableStateOf(false)

    init {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                Prefs.upperListFlow.collect { followsList ->
                    val follows = followsList.toSet()
                    val changed = follows != upperList
                    upperList = follows
                    val shouldReload = BuildConfig.RESTRICTED && follows.isNotEmpty() &&
                            (recommendVideoList.isEmpty() || changed)
                    if (shouldReload) {
                        // Mark ready while holding the load lock so an on-screen loadMore cannot
                        // squeeze in a duplicate first request between the flag and the reload.
                        loadMutex.withLock {
                            upperListLoaded = true
                            reloadLocked()
                        }
                    } else {
                        if (BuildConfig.RESTRICTED && changed && follows.isEmpty()) {
                            // Logout or switching to an account with no follows: do not keep the
                            // previous account's restricted feed visible.
                            loadMutex.withLock { recommendVideoList.clear() }
                        }
                        upperListLoaded = true
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.fError { "Observe upper list failed: ${e.stackTraceToString()}" }
                // Fall back to the persisted list so Restricted is not blocked by a broken stream.
                val fallback = runCatching { Prefs.upperList.toSet() }.getOrDefault(emptySet())
                upperList = fallback
                if (BuildConfig.RESTRICTED && fallback.isNotEmpty() && recommendVideoList.isEmpty()) {
                    loadMutex.withLock {
                        upperListLoaded = true
                        reloadLocked()
                    }
                } else {
                    upperListLoaded = true
                }
            }
        }
    }

    suspend fun loadMore(
        beforeAppendData: () -> Unit = {}
    ) {
        if (BuildConfig.RESTRICTED && (!upperListLoaded || upperList.isEmpty())) return
        if (!loadMutex.tryLock()) return
        try {
            loadMoreBatch(beforeAppendData)
        } finally {
            loadMutex.unlock()
        }
    }

    suspend fun refresh() {
        if (BuildConfig.RESTRICTED && (!upperListLoaded || upperList.isEmpty())) return
        loadMutex.withLock {
            reloadLocked()
        }
    }

    private suspend fun reloadLocked() {
        clearData()
        try {
            loadMoreBatch()
        } finally {
            refreshing = false
        }
    }

    private suspend fun loadMoreBatch(beforeAppendData: () -> Unit = {}) {
        loading = true
        try {
            if (recommendVideoList.isEmpty()) {
                // first load data
                var loadCount = 0
                val maxLoadMoreCount = 30
                while (recommendVideoList.size < 24 && loadCount < maxLoadMoreCount) {
                    val emptyFun: () -> Unit = {}
                    if (!loadData(beforeAppendData = if (loadCount == 0) beforeAppendData else emptyFun)) break
                    if (loadCount != 0) logger.fInfo { "Load more recommend videos because items too less" }
                    loadCount++
                }
            } else {
                loadData(beforeAppendData = beforeAppendData)
            }
        } finally {
            loading = false
        }
    }

    private suspend fun loadData(
        beforeAppendData: () -> Unit
    ): Boolean {
        logger.fInfo { "Load more recommend videos" }
        return runCatching {
            val recommendData = recommendVideoRepository.getRecommendVideos(
                page = nextPage,
                preferApiType = Prefs.apiType
            )
            beforeAppendData()
            nextPage = recommendData.nextPage
            if (BuildConfig.RESTRICTED) {
                val filteredList = recommendData.items.filter {
                    upperList.contains(it.author)
                }
                recommendVideoList.addAll(filteredList)
            } else {
                recommendVideoList.addAllWithMainContext(recommendData.items)
            }
        }.onFailure {
            logger.fError { "Load recommend video list failed: ${it.stackTraceToString()}" }
            withContext(Dispatchers.Main) {
                "加载推荐视频失败: ${it.localizedMessage}".toast(BVApp.context)
            }
        }.isSuccess
    }

    fun clearData() {
        recommendVideoList.clear()
        resetPage()
    }

    fun resetPage() {
        nextPage = RecommendPage()
        refreshing = true
    }
}