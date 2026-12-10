package me.avinas.tempo.ui.aimp

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import android.net.Uri
import me.avinas.tempo.R
import me.avinas.tempo.data.aimp.AimpImportService
import me.avinas.tempo.ui.components.DeepOceanBackground
import me.avinas.tempo.ui.components.GlassCard
import me.avinas.tempo.ui.details.formatListeningTime
import me.avinas.tempo.ui.theme.TextPrimary
import me.avinas.tempo.ui.theme.TextSecondary
import me.avinas.tempo.ui.theme.TextTertiary
import me.avinas.tempo.ui.theme.TempoPrimary

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AimpImportScreen(
    onNavigateBack: () -> Unit,
    viewModel: AimpImportViewModel = hiltViewModel(),
) {
    val state by viewModel.importState.collectAsState()
    val context = LocalContext.current
    var selectedUri by rememberSaveable { mutableStateOf<Uri?>(null) }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        selectedUri = uri
    }

    DeepOceanBackground {
        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                TopAppBar(
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Default.MusicNote,
                                contentDescription = null,
                                tint = TempoPrimary,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.settings_import_aimp),
                                color = TextPrimary,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(
                            onClick = {
                                if (state is AimpImportService.ImportState.Completed ||
                                    state is AimpImportService.ImportState.Error
                                ) {
                                    viewModel.resetState()
                                }
                                onNavigateBack()
                            },
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.settings_back),
                                tint = TextPrimary,
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                )
            },
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(Modifier.height(16.dp))
                when (val current = state) {
                    AimpImportService.ImportState.Idle -> {
                        GlassCard(contentPadding = androidx.compose.foundation.layout.PaddingValues(20.dp)) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Icon(
                                    Icons.Default.FileOpen,
                                    contentDescription = null,
                                    tint = TempoPrimary,
                                    modifier = Modifier.height(48.dp),
                                )
                                Spacer(Modifier.height(14.dp))
                                Text(
                                    text = stringResource(R.string.aimp_import_intro_title),
                                    color = TextPrimary,
                                    fontWeight = FontWeight.Bold,
                                    textAlign = TextAlign.Center,
                                )
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = stringResource(R.string.aimp_import_intro_desc),
                                    color = TextSecondary,
                                    textAlign = TextAlign.Center,
                                )
                                Spacer(Modifier.height(18.dp))
                                Button(
                                    onClick = { picker.launch(arrayOf("*/*")) },
                                    modifier = Modifier.fillMaxWidth(),
                                    colors = ButtonDefaults.buttonColors(containerColor = TempoPrimary),
                                ) {
                                    Icon(Icons.Default.FileOpen, contentDescription = null)
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.aimp_import_select_file))
                                }
                                if (selectedUri != null) {
                                    Spacer(Modifier.height(12.dp))
                                    Text(
                                        text = selectedUri?.lastPathSegment?.substringAfterLast('/') ?: "MusicLibrary.db",
                                        color = TextSecondary,
                                        textAlign = TextAlign.Center,
                                    )
                                    Spacer(Modifier.height(8.dp))
                                    Button(
                                        onClick = { selectedUri?.let(viewModel::importFile) },
                                        modifier = Modifier.fillMaxWidth(),
                                        colors = ButtonDefaults.buttonColors(containerColor = TempoPrimary),
                                    ) {
                                        Text(stringResource(R.string.aimp_import_start))
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(16.dp))
                        GlassCard(contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp)) {
                            Row(verticalAlignment = Alignment.Top) {
                                Icon(
                                    Icons.Default.Info,
                                    contentDescription = null,
                                    tint = TempoPrimary,
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.aimp_import_estimation_note),
                                    color = TextSecondary,
                                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }

                    is AimpImportService.ImportState.Reading,
                    is AimpImportService.ImportState.Importing -> {
                        GlassCard(contentPadding = androidx.compose.foundation.layout.PaddingValues(24.dp)) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                CircularProgressIndicator(color = TempoPrimary)
                                Spacer(Modifier.height(16.dp))
                                Text(
                                    text = stringResource(R.string.aimp_import_working),
                                    color = TextPrimary,
                                    fontWeight = FontWeight.Bold,
                                )
                                Spacer(Modifier.height(8.dp))
                                val progressText = when (current) {
                                    is AimpImportService.ImportState.Reading ->
                                        stringResource(R.string.aimp_import_reading, current.fileName)
                                    is AimpImportService.ImportState.Importing ->
                                        stringResource(
                                            R.string.aimp_import_progress,
                                            current.current,
                                            current.total,
                                            current.tracksCreated,
                                            current.eventsCreated,
                                        )
                                    else -> ""
                                }
                                Text(
                                    text = progressText,
                                    color = TextSecondary,
                                    textAlign = TextAlign.Center,
                                )
                                Spacer(Modifier.height(16.dp))
                                LinearProgressIndicator(
                                    progress = {
                                        when (current) {
                                            is AimpImportService.ImportState.Importing ->
                                                (current.current.toFloat() / current.total.coerceAtLeast(1)).coerceIn(0f, 1f)
                                            else -> 0.05f
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    color = TempoPrimary,
                                )
                            }
                        }
                    }

                    is AimpImportService.ImportState.Completed -> {
                        GlassCard(contentPadding = androidx.compose.foundation.layout.PaddingValues(24.dp)) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Icon(
                                    Icons.Default.CheckCircle,
                                    contentDescription = null,
                                    tint = Color(0xFF27AE60),
                                    modifier = Modifier.height(48.dp),
                                )
                                Spacer(Modifier.height(12.dp))
                                Text(
                                    text = stringResource(R.string.aimp_import_complete),
                                    color = TextPrimary,
                                    fontWeight = FontWeight.Bold,
                                )
                                Spacer(Modifier.height(12.dp))
                                val result = current.result
                                val summary = buildList {
                                    add(context.getString(R.string.aimp_import_tracks_found, result.tracksFound))
                                    add(context.getString(R.string.aimp_import_new_tracks, result.newTracks))
                                    add(context.getString(R.string.aimp_import_history_rows, result.historyRowsFound))
                                    add(context.getString(R.string.aimp_import_events_created, result.eventsCreated))
                                    add(context.getString(
                                        R.string.aimp_import_max_time,
                                        formatListeningTime(result.estimatedMaxListeningTimeMs),
                                    ))
                                    add(context.getString(R.string.aimp_import_duplicates, result.duplicatesSkipped))
                                    if (result.unmatchedHistoryRows > 0) {
                                        add(context.getString(R.string.aimp_import_unmatched, result.unmatchedHistoryRows))
                                    }
                                    if (result.invalidTimestampRows > 0) {
                                        add(context.getString(R.string.aimp_import_invalid_dates, result.invalidTimestampRows))
                                    }
                                    if (result.undatedPlayCount > 0L) {
                                        add(context.getString(R.string.aimp_import_undated, result.undatedPlayCount))
                                    }
                                    if (result.historyRowsNotCountedAsPlays > 0L) {
                                        add(context.getString(
                                            R.string.aimp_import_history_not_counted,
                                            result.historyRowsNotCountedAsPlays,
                                        ))
                                    }
                                }
                                Text(
                                    text = summary.joinToString("\n"),
                                    color = TextSecondary,
                                    textAlign = TextAlign.Center,
                                )
                                Spacer(Modifier.height(12.dp))
                                Text(
                                    text = stringResource(R.string.aimp_import_estimation_note),
                                    color = TextTertiary,
                                    style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                                    textAlign = TextAlign.Center,
                                )
                                Spacer(Modifier.height(20.dp))
                                Button(
                                    onClick = {
                                        viewModel.resetState()
                                        selectedUri = null
                                        onNavigateBack()
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    colors = ButtonDefaults.buttonColors(containerColor = TempoPrimary),
                                ) {
                                    Text(stringResource(R.string.aimp_import_done))
                                }
                            }
                        }
                    }

                    is AimpImportService.ImportState.Error -> {
                        GlassCard(contentPadding = androidx.compose.foundation.layout.PaddingValues(24.dp)) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Icon(
                                    Icons.Default.Error,
                                    contentDescription = null,
                                    tint = androidx.compose.material3.MaterialTheme.colorScheme.error,
                                    modifier = Modifier.height(48.dp),
                                )
                                Spacer(Modifier.height(12.dp))
                                Text(
                                    text = stringResource(R.string.aimp_import_failed),
                                    color = TextPrimary,
                                    fontWeight = FontWeight.Bold,
                                )
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = current.message,
                                    color = TextSecondary,
                                    textAlign = TextAlign.Center,
                                )
                                Spacer(Modifier.height(16.dp))
                                Button(
                                    onClick = {
                                        viewModel.resetState()
                                        selectedUri = null
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    colors = ButtonDefaults.buttonColors(containerColor = TempoPrimary),
                                ) {
                                    Text(stringResource(R.string.aimp_import_try_again))
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(32.dp))
            }
        }
    }
}
