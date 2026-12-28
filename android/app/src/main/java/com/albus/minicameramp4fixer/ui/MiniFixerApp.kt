package com.albus.minicameramp4fixer.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.albus.minicameramp4fixer.R
import com.albus.minicameramp4fixer.core.AppState
import com.albus.minicameramp4fixer.core.CameraImport
import com.albus.minicameramp4fixer.core.ImportStep
import com.albus.minicameramp4fixer.core.ConversionSettings
import com.albus.minicameramp4fixer.core.StorageHelper
import com.albus.minicameramp4fixer.core.UiMessage
import com.albus.minicameramp4fixer.ui.theme.isDarkTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun lowBatteryInfo(context: Context): Pair<Boolean, Int> {
    return try {
        val manager = context.getSystemService(BatteryManager::class.java) ?: return false to 100
        val level = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val status = manager.getIntProperty(BatteryManager.BATTERY_PROPERTY_STATUS)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        (!charging && level in 0..15) to level
    } catch (_: Exception) {
        false to 100
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MiniFixerApp(activity: ComponentActivity) {
    val context = LocalContext.current
    var tab by rememberSaveable { mutableStateOf(0) }
    var showModeSheet by remember { mutableStateOf(false) }
    var showEngineDialog by remember { mutableStateOf(false) }
    var lowBatteryLevel by remember { mutableStateOf<Int?>(null) }
    var deleteConfirmStage by remember { mutableStateOf(0) }
    var inspectItemId by remember { mutableStateOf<Long?>(null) }
    var showSummary by remember { mutableStateOf(false) }
    var showImport by rememberSaveable { mutableStateOf(false) }
    // USB birimi görünmez bağlanabildiği için yayın beklenmez; ekran açıkken kısa aralıkla bakılır.
    LaunchedEffect(Unit) {
        activity.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                CameraImport.refresh(context)
                delay(1500)
            }
        }
    }
    val snackbarHostState = remember { SnackbarHostState() }
    val snackbarScope = rememberCoroutineScope()
    val settings = AppState.settingsState

    // Bildirim tıklamasıyla istenen sekmeyi bir kez tüket (ekran döndürmede tekrar zorlamaz).
    LaunchedEffect(AppState.requestedTab) {
        val requested = AppState.requestedTab
        if (requested != null) {
            AppState.consumeRequestedTab()
            tab = requested.coerceIn(0, 2)
            showImport = false
        }
    }

    val pickVideosLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) AppState.addFromUris(context, uris)
    }
    val pickSourceFolderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            val readGranted = try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                true
            } catch (_: SecurityException) {
                false
            } catch (_: Exception) {
                false
            }
            AppState.addFromTree(context, uri)
            if (!readGranted) {
                AppState.showMessage(UiMessage(R.string.msg_source_folder_permission_denied))
            }
        }
    }
    // Tek, ortak çıktı klasörü seçici (Ayarlar + Kuyruk aynı başlatıcıyı kullanır).
    val pickOutputFolderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            val readWriteGranted = try {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                true
            } catch (_: SecurityException) {
                false
            } catch (_: Exception) {
                false
            }
            try {
                AppState.setOutputTree(context, uri)
            } catch (_: Exception) {
                AppState.showMessage(UiMessage(R.string.msg_output_folder_permission_lost))
            }
            if (!readWriteGranted) {
                AppState.showMessage(UiMessage(R.string.msg_output_folder_permission_denied))
            }
        }
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* reddedilse de servis çalışır */ }
    val writePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) AppState.startConversion(context)
    }

    val launchSourcePicker: () -> Unit = {
        try {
            pickSourceFolderLauncher.launch(null)
        } catch (_: ActivityNotFoundException) {
            AppState.showMessage(UiMessage(R.string.msg_open_folder_failed))
        } catch (_: Exception) {
            AppState.showMessage(UiMessage(R.string.msg_open_folder_failed))
        }
    }
    val launchOutputPicker: () -> Unit = {
        try {
            pickOutputFolderLauncher.launch(null)
        } catch (_: ActivityNotFoundException) {
            AppState.showMessage(UiMessage(R.string.msg_open_folder_failed))
        } catch (_: Exception) {
            AppState.showMessage(UiMessage(R.string.msg_open_folder_failed))
        }
    }

    fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            // İzin reddedilse de dönüştürme foreground serviste çalışmaya devam eder.
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun launchWithPermissions() {
        askNotificationPermission()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            writePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            AppState.startConversion(context)
        }
    }

    val proceedStart: () -> Unit = {
        val (low, level) = lowBatteryInfo(context)
        if (low) lowBatteryLevel = level else launchWithPermissions()
    }

    val requestStart: () -> Unit = {
        if (!AppState.engineAvailable) {
            showEngineDialog = true
        } else if (CameraImport.isBusy) {
            AppState.showMessage(UiMessage(R.string.import_wait))
        } else if (!AppState.isRunning && AppState.hasWork()) {
            if (AppState.settingsState.deleteOriginalAfterVerify) {
                deleteConfirmStage = 1
            } else {
                proceedStart()
            }
        }
    }

    LaunchedEffect(AppState.snackbar) {
        val message = AppState.snackbar ?: return@LaunchedEffect
        val text = context.getString(message.resId, *message.args.toTypedArray())
        // Mesaj tüketilince bu etki yeniden başlar; gösterim ayrı işte sürmezse mesaj hemen kapanır.
        snackbarScope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(text)
        }
        AppState.consumeMessage()
    }

    LaunchedEffect(AppState.summary, AppState.isRunning) {
        if (AppState.summary != null && !AppState.isRunning) showSummary = true
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.app_name),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(Modifier.height(2.dp))
                        val engineRes = engineShortLabelRes(settings)
                        val engineTone = when {
                            !AppState.engineAvailable -> BadgeTone.ERROR
                            engineRes == R.string.engine_mediacodec -> BadgeTone.SUCCESS
                            else -> BadgeTone.PRIMARY
                        }
                        MkBadge(stringResource(engineRes), engineTone)
                    }
                },
                actions = {
                    val dark = isDarkTheme(settings.themeMode, isSystemInDarkTheme())
                    IconButton(onClick = {
                        val next = if (dark) ConversionSettings.THEME_LIGHT else ConversionSettings.THEME_DARK
                        AppState.updateSettings(context) { it.copy(themeMode = next) }
                    }) {
                        Icon(
                            imageVector = if (dark) MkIcons.Sun else MkIcons.Moon,
                            contentDescription = stringResource(R.string.theme_toggle)
                        )
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { tab = 0; showImport = false },
                    icon = { Icon(MkIcons.Queue, contentDescription = null) },
                    label = { Text(stringResource(R.string.tab_queue)) }
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { tab = 1; showImport = false },
                    icon = { Icon(MkIcons.Tune, contentDescription = null) },
                    label = { Text(stringResource(R.string.tab_settings)) }
                )
                NavigationBarItem(
                    selected = tab == 2,
                    onClick = { tab = 2; showImport = false },
                    icon = { Icon(MkIcons.Console, contentDescription = null) },
                    label = { Text(stringResource(R.string.tab_log)) }
                )
            }
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            if (showImport) CameraImportScreen(
                onClose = {
                    showImport = false
                    tab = 0
                },
                onStartConversion = requestStart
            ) else when (tab) {
                0 -> QueueScreen(
                    onPickVideos = { pickVideosLauncher.launch(arrayOf("video/*", "application/octet-stream")) },
                    onPickFolder = launchSourcePicker,
                    onImportCamera = {
                        // Biten eski aktarımın sonucu yeniden açılışta gösterilmez.
                        if (CameraImport.step == ImportStep.DONE) CameraImport.reset()
                        askNotificationPermission()
                        showImport = true
                    },
                    onShowModeSheet = { if (!AppState.isRunning) showModeSheet = true },
                    onPickOutputFolder = launchOutputPicker,
                    onInspect = { id -> inspectItemId = id },
                    onStart = requestStart,
                    onStop = { AppState.cancelConversion(context) }
                )
                1 -> SettingsScreen(
                    activity = activity,
                    onShowModeSheet = { showModeSheet = true },
                    onPickOutputFolder = launchOutputPicker
                )
                else -> LogScreen()
            }
        }
    }

    if (showModeSheet) {
        ModePickerSheet(onDismiss = { showModeSheet = false })
    }

    if (showEngineDialog) {
        AlertDialog(
            onDismissRequest = { showEngineDialog = false },
            title = { Text(stringResource(R.string.engine_missing_title)) },
            text = { Text(stringResource(R.string.engine_missing_message)) },
            confirmButton = {
                TextButton(onClick = { showEngineDialog = false }) {
                    Text(stringResource(R.string.ok))
                }
            }
        )
    }

    lowBatteryLevel?.let { level ->
        AlertDialog(
            onDismissRequest = { lowBatteryLevel = null },
            title = { Text(stringResource(R.string.low_battery_title)) },
            text = { Text(stringResource(R.string.low_battery_message, level)) },
            confirmButton = {
                TextButton(onClick = {
                    lowBatteryLevel = null
                    launchWithPermissions()
                }) {
                    Text(stringResource(R.string.continue_btn))
                }
            },
            dismissButton = {
                TextButton(onClick = { lowBatteryLevel = null }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    if (deleteConfirmStage == 1) {
        AlertDialog(
            onDismissRequest = { deleteConfirmStage = 0 },
            title = { Text(stringResource(R.string.delete_original_warning_title)) },
            text = { Text(stringResource(R.string.delete_original_warning_message)) },
            confirmButton = {
                TextButton(onClick = { deleteConfirmStage = 2 }) {
                    Text(stringResource(R.string.continue_btn))
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteConfirmStage = 0 }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    } else if (deleteConfirmStage == 2) {
        AlertDialog(
            onDismissRequest = { deleteConfirmStage = 0 },
            title = { Text(stringResource(R.string.delete_original_confirm_title)) },
            text = { Text(stringResource(R.string.delete_original_confirm_message)) },
            confirmButton = {
                TextButton(onClick = {
                    deleteConfirmStage = 0
                    proceedStart()
                }) {
                    Text(
                        text = stringResource(R.string.btn_delete_original_confirm),
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteConfirmStage = 0 }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    inspectItemId?.let { id ->
        val item = AppState.queue.firstOrNull { it.id == id }
        if (item != null) {
            InspectorDialog(item = item, onDismiss = { inspectItemId = null })
        }
    }

    if (showSummary) {
        val summary = AppState.summary
        if (summary != null) {
            CompletionSummaryDialog(
                summary = summary,
                onOpenFolder = {
                    // Klasör açılamazsa yol doğrudan Toast ile gösterilir (dialog arkasındaki snackbar görünmez).
                    StorageHelper.openOutputFolder(context)
                    showSummary = false
                },
                onShareAll = {
                    StorageHelper.shareOutputs(context, summary.outputRefs)
                    showSummary = false
                },
                onDismiss = { showSummary = false }
            )
        }
    }
}
