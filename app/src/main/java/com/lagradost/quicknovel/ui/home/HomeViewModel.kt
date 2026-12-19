package com.lagradost.quicknovel.ui.home

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import com.lagradost.quicknovel.*
import com.lagradost.quicknovel.BaseApplication.Companion.getKey
import com.lagradost.quicknovel.BaseApplication.Companion.getKeys
import com.lagradost.quicknovel.util.Apis
import com.lagradost.quicknovel.util.Apis.Companion.getApiProviderLangSettings
import com.lagradost.quicknovel.util.Coroutines.ioSafe
import com.lagradost.quicknovel.util.ResultCached

class HomeViewModel : ViewModel() {
    val homeApis: LiveData<List<MainAPI>> = androidx.lifecycle.MediatorLiveData<List<MainAPI>>().apply {
        addSource(Apis.apisLiveData) { apis ->
            value = filterHomeApis(apis)
        }
        // Also initialize with current value
        value = filterHomeApis(Apis.apis)
    }

    private fun filterHomeApis(apis: List<MainAPI>): List<MainAPI> {
        val withMainPage = apis.filter { it.hasMainPage }
        val langs = getApiProviderLangSettings()
        val filtered = if (langs.isEmpty()) withMainPage else withMainPage.filter { langs.contains(it.lang) }
        return filtered.ifEmpty { withMainPage }
    }

    val latestHistory: MutableLiveData<ResultCached?> = MutableLiveData(null)

    fun updateHistory() {
        ioSafe {
            val keys = getKeys(HISTORY_FOLDER) ?: return@ioSafe
            var latest: ResultCached? = null
            for (k in keys) {
                val res = getKey<ResultCached>(k) ?: continue
                if (latest == null || res.cachedTime > latest.cachedTime) {
                    latest = res
                }
            }
            latestHistory.postValue(latest)
        }
    }

    init {
        updateHistory()
    }
}