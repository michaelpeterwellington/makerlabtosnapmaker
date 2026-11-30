package com.u1bridge.app

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.u1bridge.app.capture.MakerWorldBrowser
import com.u1bridge.app.jobs.DisplayState
import com.u1bridge.app.ui.MainViewModel
import com.u1bridge.app.ui.Tab
import com.u1bridge.app.ui.screens.BrowseScreen
import com.u1bridge.app.ui.screens.JobDetailScreen
import com.u1bridge.app.ui.screens.JobSheet
import com.u1bridge.app.ui.screens.JobsScreen
import com.u1bridge.app.ui.screens.PrinterScreen
import com.u1bridge.app.ui.screens.SettingsScreen
import com.u1bridge.app.ui.theme.U1Theme

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    private val browser by lazy {
        val graph = (application as U1App).graph
        MakerWorldBrowser(
            activity = this,
            baseClient = graph.http,
            repo = graph.repo,
            scope = lifecycleScope,
            onImported = { localId, msg -> vm.openJob(localId); vm.toast(msg) },
            onMessage = { vm.toast(it) },
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) handleIntent(intent)
        setContent { U1Theme { App(vm, browser) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onStop() {
        super.onStop()
        browser.flushCookies()
    }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        val data = intent.data
        when {
            intent.action == Intent.ACTION_VIEW && data?.scheme == "u1bridge" && data.host == "job" ->
                data.pathSegments.firstOrNull()?.let(vm::openJobByAnyId)
            intent.action == Intent.ACTION_VIEW && data != null && (data.scheme == "content" || data.scheme == "file") ->
                vm.importUri(data)
            intent.action == Intent.ACTION_SEND ->
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let(vm::importUri)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun App(vm: MainViewModel, browser: MakerWorldBrowser) {
    val jobs by vm.jobs.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val printer by vm.printer.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var sheet by remember { mutableStateOf(JobSheet.NONE) }
    var menu by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { vm.messages.collect { snackbar.showSnackbar(it) } }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        if (!settings.isConfigured) vm.tab = Tab.SETTINGS
    }

    val openJob = vm.openJobId?.let { id -> jobs.firstOrNull { it.localId == id } }
    LaunchedEffect(vm.openJobId, openJob == null) { if (vm.openJobId != null && openJob == null) vm.closeJob() }

    BackHandler(enabled = openJob != null) { sheet = JobSheet.NONE; vm.closeJob() }
    BackHandler(enabled = openJob == null && vm.tab == Tab.BROWSE) {
        if (browser.webView.canGoBack()) browser.webView.goBack() else vm.tab = Tab.JOBS
    }
    BackHandler(enabled = openJob == null && (vm.tab == Tab.PRINTER || vm.tab == Tab.SETTINGS)) { vm.tab = Tab.JOBS }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(openJob?.name ?: vm.tab.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    if (openJob != null) IconButton(onClick = { sheet = JobSheet.NONE; vm.closeJob() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    when {
                        openJob != null -> Box {
                            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "More") }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(text = { Text("Details & log") }, onClick = { menu = false; sheet = JobSheet.LOG })
                                if (openJob.localFilePath != null && openJob.display !in setOf(DisplayState.UPLOADING, DisplayState.STARTING, DisplayState.PRINTING)) {
                                    DropdownMenuItem(text = { Text("Slice again") }, onClick = { menu = false; vm.sliceAgain(openJob.localId) })
                                }
                                openJob.modelUrl?.let { url ->
                                    DropdownMenuItem(text = { Text("Open model page") }, onClick = {
                                        menu = false; vm.closeJob(); vm.tab = Tab.BROWSE; browser.webView.loadUrl(url)
                                    })
                                }
                                if (openJob.display != DisplayState.PRINTING) {
                                    DropdownMenuItem(text = { Text("Delete job") }, onClick = { menu = false; vm.deleteJob(openJob.localId) })
                                }
                            }
                        }
                        vm.tab == Tab.JOBS -> IconButton(onClick = { vm.refreshAll() }) { Icon(Icons.Default.Refresh, contentDescription = "Refresh") }
                        vm.tab == Tab.PRINTER -> IconButton(onClick = { vm.refreshPrinter(announce = true) }) {
                            Icon(Icons.Default.Refresh, contentDescription = "Refresh printer")
                        }
                        vm.tab == Tab.BROWSE -> IconButton(onClick = { browser.webView.reload() }) { Icon(Icons.Default.Refresh, contentDescription = "Reload page") }
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach { t ->
                    NavigationBarItem(
                        selected = vm.tab == t && openJob == null,
                        onClick = { sheet = JobSheet.NONE; vm.closeJob(); vm.tab = t },
                        icon = {
                            when (t) {
                                Tab.JOBS -> Icon(Icons.AutoMirrored.Filled.List, null)
                                Tab.BROWSE -> Icon(painterResource(R.drawable.ic_browse), null)
                                Tab.PRINTER -> Icon(painterResource(R.drawable.ic_printer), null)
                                Tab.SETTINGS -> Icon(Icons.Default.Settings, null)
                            }
                        },
                        label = { Text(if (t == Tab.BROWSE) "Browse" else t.title) },
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(Modifier.fillMaxSize()) {
            when {
                openJob != null -> JobDetailScreen(vm, openJob, settings, padding, sheet) { sheet = it }
                vm.tab == Tab.JOBS -> JobsScreen(vm, jobs, padding)
                vm.tab == Tab.BROWSE -> BrowseScreen(browser, padding)
                vm.tab == Tab.PRINTER -> PrinterScreen(vm, printer, settings, jobs, padding)
                vm.tab == Tab.SETTINGS -> SettingsScreen(vm, settings, padding)
            }
        }
    }
}
