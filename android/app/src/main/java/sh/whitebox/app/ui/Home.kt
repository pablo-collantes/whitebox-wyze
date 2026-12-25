// Cameras on this phone, as a list with each camera's newest picture or as a
// grid of them all live. With one camera the app opens straight past this
// (the iOS app's HomeView.swift and CameraGrid.swift).
package sh.whitebox.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DirectionsWalk
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.outlined.AddCircleOutline
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
import kotlinx.coroutines.delay
import sh.whitebox.app.R
import sh.whitebox.app.WhiteboxApp
import sh.whitebox.app.model.CameraSession
import sh.whitebox.app.model.CameraSession.Mode
import sh.whitebox.app.model.CameraSession.Status

private const val HOME_GRID = "homeGrid"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Home(app: WhiteboxApp) {
    val model = app.model
    var settingUp by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var pasting by remember { mutableStateOf(false) }
    var showPhotos by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showFeedback by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    // Every camera live at once, instead of the list.
    var grid by remember { mutableStateOf(model.prefs.getBoolean(HOME_GRID, false)) }
    val actions = remember { CameraActions() }
    Scaffold(
        containerColor = Color.Black,
        topBar = {
            LargeTopAppBar(
                title = { Text("Cameras", fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    Row {
                        IconButton(onClick = { showSettings = true }) { Icon(Icons.Outlined.Settings, "Settings") }
                        IconButton(onClick = { showFeedback = true }) { Icon(Icons.Outlined.BugReport, "Send Feedback") }
                    }
                },
                actions = {
                    IconButton(onClick = {
                        grid = !grid
                        model.prefs.edit { putBoolean(HOME_GRID, grid) }
                    }) {
                        if (grid) Icon(Icons.AutoMirrored.Outlined.ViewList, "Show as list") else Icon(Icons.Outlined.GridView, "Show all live")
                    }
                    IconButton(onClick = { showPhotos = true }) { Icon(Icons.Outlined.PhotoLibrary, "Photos") }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Filled.Add, "Add camera") }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem({ Text("Set Up a Camera") }, { menu = false; settingUp = true }, leadingIcon = { Icon(Icons.Outlined.AddCircleOutline, null) })
                            DropdownMenuItem({ Text("Scan Invite") }, { menu = false; scanning = true }, leadingIcon = { Icon(Icons.Outlined.QrCodeScanner, null) })
                            DropdownMenuItem({ Text("Paste Invite") }, { menu = false; pasting = true }, leadingIcon = { Icon(Icons.Outlined.ContentPaste, null) })
                        }
                    }
                },
                colors = TopAppBarDefaults.largeTopAppBarColors(containerColor = Color.Black),
            )
        },
    ) { pad ->
        Crossfade(grid, Modifier.padding(pad), label = "home") { showGrid ->
            if (showGrid) {
                CameraGrid(app, actions)
            } else {
                LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
                    item {
                        Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                            Column {
                                model.cameras.forEach { cam ->
                                    model.session(cam.id)?.let { s -> CameraRow(s, actions) { model.path = listOf(cam.id) } }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (settingUp) SetupSheet(app) { settingUp = false }
    if (scanning) ScanSheet(app) { scanning = false }
    if (pasting) PasteLinkSheet(app) { pasting = false }
    if (showPhotos) PhotosSheet(app) { showPhotos = false }
    if (showSettings) SettingsSheet(app) { showSettings = false }
    if (showFeedback) FeedbackSheet(app) { showFeedback = false }
    CameraManagement(app, actions)
}

/** Tap to open; long-press for rename and remove. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Modifier.cameraPress(onOpen: () -> Unit, onMenu: () -> Unit): Modifier {
    val haptics = LocalHapticFeedback.current
    return combinedClickable(onClickLabel = "Open", onLongClickLabel = "Rename or remove", onClick = onOpen, onLongClick = {
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        onMenu()
    })
}

@Composable
private fun CameraRow(session: CameraSession, actions: CameraActions, onClick: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.fillMaxWidth().cameraPress(onClick) { menu = true }.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LatestPicture(session, Modifier.size(112.dp, 63.dp).clip(RoundedCornerShape(8.dp)))
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(session.name, fontWeight = FontWeight.SemiBold, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(session.dotColor))
                    Spacer(Modifier.width(6.dp))
                    Text(session.statusText, color = Secondary, fontSize = 15.sp)
                }
                session.latestPicture?.second?.let { at ->
                    // Redrawn every 30 s, so "1 minute ago" moves on.
                    val now by produceState(System.currentTimeMillis()) {
                        while (true) {
                            delay(30_000)
                            value = System.currentTimeMillis()
                        }
                    }
                    Text(remember(at, now) { Fmt.relative(at) }, color = Tertiary, fontSize = 12.sp)
                }
            }
            if (session.pendingJoins.isNotEmpty()) {
                Capsule(Motion.copy(alpha = 0.2f)) {
                    Icon(Icons.Outlined.PersonAdd, "${session.pendingJoins.size} waiting for approval", tint = Motion, modifier = Modifier.size(14.dp))
                    Text("${session.pendingJoins.size}", color = Motion, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        CameraMenu(session.paired, actions, menu) { menu = false }
    }
}

/** The camera's newest picture (the last live frame seen here, or its
 *  newest recording thumbnail), asked for again every minute while shown. */
@Composable
fun LatestPicture(session: CameraSession, modifier: Modifier = Modifier) {
    LaunchedEffect(session.thumbnailsReady) {
        while (session.thumbnailsReady) {
            session.wantLatestThumb()
            delay(5_000)
            if (session.latestPicture != null) delay(55_000)
        }
    }
    Box(modifier.background(Fill), contentAlignment = Alignment.Center) {
        val p = session.latestPicture
        Crossfade(p?.first, label = "picture") { img ->
            if (img != null) {
                Image(img.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            } else {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Image(painterResource(R.drawable.ic_logo), null, colorFilter = ColorFilter.tint(Secondary), modifier = Modifier.height(22.dp))
                }
            }
        }
    }
}

/** Every camera live at once, muted. Tap one to open it. A tile streams only
 *  while it is on screen; until its video comes, it shows the newest picture. */
@Composable
private fun CameraGrid(app: WhiteboxApp, actions: CameraActions) {
    val model = app.model
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // One column for one camera; otherwise as many ~300 dp columns as fit, at least two.
        val columns = if (model.cameras.size <= 1) 1 else maxOf(2, (maxWidth / 300.dp).toInt())
        LazyVerticalGrid(
            GridCells.Fixed(columns), Modifier.fillMaxSize(), contentPadding = PaddingValues(8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(model.cameras, key = { it.id }) { cam ->
                model.session(cam.id)?.let { s -> CameraTile(s, actions) { model.path = listOf(cam.id) } }
            }
        }
    }
}

@Composable
private fun CameraTile(session: CameraSession, actions: CameraActions, onClick: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val privacy = session.state?.privacy == true
    val showsVideo = session.status == Status.LIVE && session.mode == Mode.LIVE && !privacy
    DisposableEffect(session) {
        session.setWantsStream(true, CameraSession.StreamOwner.GRID)
        onDispose { session.setWantsStream(false, CameraSession.StreamOwner.GRID) }
    }
    LaunchedEffect(showsVideo) {
        if (!showsVideo) return@LaunchedEffect
        delay(1_000)
        while (true) {
            session.keepLastFrame()
            delay(10_000)
        }
    }
    Box {
        Box(
            Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(10.dp))
                .cameraPress(onClick) { menu = true }
                .semantics(mergeDescendants = true) {
                    contentDescription = session.name
                    stateDescription = session.statusText
                },
            contentAlignment = Alignment.Center,
        ) {
            // The video surface sits under the window, so the picture is drawn
            // over it until the video comes.
            VideoView(session.peer, false, fill = true, Modifier.fillMaxSize())
            if (!showsVideo) LatestPicture(session, Modifier.fillMaxSize())
            when {
                privacy -> TileIcon { Icon(Icons.Filled.VisibilityOff, null, modifier = Modifier.size(20.dp)) }
                session.online == false -> TileIcon { Icon(Icons.Outlined.WifiOff, null, modifier = Modifier.size(20.dp)) }
                !showsVideo -> CircularProgressIndicator(Modifier.size(22.dp), color = Color.White, strokeWidth = 2.dp)
            }
            Column(Modifier.fillMaxSize().padding(6.dp)) {
                Row {
                    Spacer(Modifier.weight(1f))
                    AnimatedVisibility(session.motion, enter = scaleIn() + fadeIn(), exit = scaleOut() + fadeOut()) {
                        Box(Modifier.clip(CircleShape).background(Motion.copy(alpha = 0.9f)).padding(5.dp)) {
                            Icon(Icons.AutoMirrored.Filled.DirectionsWalk, "Motion", tint = Color.Black, modifier = Modifier.size(14.dp))
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                Row(
                    Modifier.clip(RoundedCornerShape(50)).background(Color.Black.copy(alpha = 0.5f)).padding(horizontal = 7.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(6.dp).clip(CircleShape).background(session.dotColor))
                    Spacer(Modifier.width(5.dp))
                    Text(session.name, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        CameraMenu(session.paired, actions, menu) { menu = false }
    }
}

@Composable
private fun TileIcon(content: @Composable () -> Unit) {
    Box(Modifier.clip(CircleShape).background(Color.Black.copy(alpha = 0.5f)).padding(10.dp)) { content() }
}
