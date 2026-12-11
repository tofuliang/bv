package dev.aaa1115910.bv.viewmodel

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.aaa1115910.bv.BVApp
import dev.aaa1115910.bv.BuildConfig
import dev.aaa1115910.bv.dao.AppDatabase
import dev.aaa1115910.bv.entity.db.UserDB
import dev.aaa1115910.bv.repository.UserRepository
import dev.aaa1115910.bv.util.Prefs
import dev.aaa1115910.biliapi.repositories.UserRepository as UserApiRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.annotation.KoinViewModel

@KoinViewModel
class UserSwitchViewModel(
    private val userRepository: UserRepository,
    private val userApiRepository: UserApiRepository,
    private val db: AppDatabase = BVApp.getAppDatabase()
) : ViewModel() {
    companion object {
        // Account switches finish their Activity immediately, so the follow-list refresh must
        // outlive this ViewModel's scope. Process death cancels it with the process.
        private val followFetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private var followFetchJob: Job? = null
    }

    var loading by mutableStateOf(true)
    var currentUser by mutableStateOf(UserDB(-1, -1, "", "", ""))
    val userDbList = mutableStateListOf<UserDB>()

    fun updateData() {
        viewModelScope.launch(Dispatchers.IO) {
            updateUserDbList()
            withContext(Dispatchers.Main) { loading = false }
        }
    }

    suspend fun updateUserDbList() {
        withContext(Dispatchers.Main) {
            userDbList.clear()
            userDbList.addAll(db.userDao().getAll())
            currentUser = userDbList.find { it.uid == Prefs.uid } ?: UserDB(-1, -1, "", "", "")
        }
    }

    suspend fun switchUser(user: UserDB) {
        userRepository.setUser(user)
        if (!BuildConfig.RESTRICTED) return
        // The Restricted feed is whitelisted by the followed-UP list. Drop the previous
        // account's list immediately, then fetch the new account's list in the background.
        val apiRepository = userApiRepository
        followFetchJob?.cancel()
        followFetchJob = followFetchScope.launch {
            val uid = Prefs.uid
            Prefs.upperList = emptyList()
            try {
                val follows = apiRepository.getFollowedUsers(
                    mid = uid,
                    preferApiType = Prefs.apiType
                )
                // A newer switch or logout must win over a late response.
                if (Prefs.uid == uid) Prefs.upperList = follows.map { it.name }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Keep the empty list; the next profile refresh can retry.
            }
        }
    }

    suspend fun deleteUser(userDB: UserDB) {
        db.userDao().delete(userDB)
        updateUserDbList()
        if (userDbList.isNotEmpty()) {
            switchUser(userDbList.first())
        } else {
            userRepository.logout()
            if (BuildConfig.RESTRICTED) {
                withContext(Dispatchers.IO) { Prefs.upperList = emptyList() }
            }
        }
    }
}