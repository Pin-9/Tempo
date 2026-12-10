package me.avinas.tempo.ui.aimp

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.avinas.tempo.data.aimp.AimpImportService

@HiltViewModel
class AimpImportViewModel @Inject constructor(
    private val importService: AimpImportService,
) : ViewModel() {
    val importState = importService.importState

    init {
        importService.resetState()
    }

    fun importFile(uri: Uri) {
        if (importState.value is AimpImportService.ImportState.Reading ||
            importState.value is AimpImportService.ImportState.Importing
        ) return

        viewModelScope.launch {
            try {
                importService.importFromUri(uri)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // AimpImportService publishes a user-facing Error state.
            }
        }
    }

    fun resetState() {
        importService.resetState()
    }
}
