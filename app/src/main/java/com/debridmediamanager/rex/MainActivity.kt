package com.debridmediamanager.rex

import android.app.UiModeManager
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.material3.windowsizeclass.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull

val LocalTelevision = staticCompositionLocalOf { false }
/** Takes the notice bar's message away: every button press does, so an old answer never sits over the next page. */
val LocalDismissNotice = staticCompositionLocalOf<() -> Unit> { {} }
private val RexColors = darkColorScheme(primary = Color(0xFFFF8A65), onPrimary = Color(0xFF3B0D00),
    background = Color(0xFF131418), surface = Color(0xFF1C1E24), surfaceVariant = Color(0xFF2A2D35),
    onBackground = Color(0xFFE8E6E3), onSurface = Color(0xFFE8E6E3), secondary = Color(0xFFFFB59C),
    error = Color(0xFFFF8A80))

/** Runs a blocking job off the main thread and shows its answer, or its error, in the notice bar. */
typealias Work = (suspend () -> String) -> Unit

class MainActivity : ComponentActivity() {
    @OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Force-stopped by the system or a battery saver, rex comes back with nobody starting it: the
        // person who opens the app after that never pressed Stop.
        if (savedInstanceState == null && runtime.wanted && runtime.setupDone && !Status.rex.value.running) RexService.send(this)
        val television = (getSystemService(UI_MODE_SERVICE) as UiModeManager).currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        setContent {
            CompositionLocalProvider(LocalTelevision provides television) {
                MaterialTheme(colorScheme = RexColors) {
                    val window = calculateWindowSizeClass(this)
                    RexScreen(wide = television || window.widthSizeClass != WindowWidthSizeClass.Compact)
                }
            }
        }
    }
}

@Composable fun RexScreen(wide: Boolean) {
    val runtime = LocalContext.current.runtime
    var page by rememberSaveable { mutableStateOf(if (runtime.setupDone) "Status" else "Setup") }
    var notice by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val navigate: (String) -> Unit = { page = it; notice = "" }
    val work: Work = { job ->
        scope.launch {
            busy = true
            try { notice = withContext(Dispatchers.IO) { job() } }
            catch (e: Exception) { if (e is CancellationException) throw e; notice = e.message ?: "Something went wrong" }
            finally { busy = false }
        }
    }
    // Once per start: a code still waiting for someone to enter it goes back on screen.
    var resumed by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (resumed) return@LaunchedEffect
        val host = Status.addons.mapNotNull { it.host }.first()
        resumed = true
        if (page != "Setup") waitingSignIn(host, epochNow())?.let { openSignIn.value = it; navigate("Addons") }
    }
    val pages = listOf("Status", "Addons", "Settings", "Logs")
    BackHandler(page != "Status" && page != "Setup") { navigate("Status") }
    CompositionLocalProvider(LocalDismissNotice provides { notice = "" }) { Surface(Modifier.fillMaxSize()) {
        Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) {
            Row(Modifier.weight(1f)) {
                if (wide && page != "Setup") Column(Modifier.width(if (LocalTelevision.current) 210.dp else 170.dp)
                    .fillMaxHeight().background(Color(0xFF17181D)).verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("rex", color = MaterialTheme.colorScheme.primary, fontSize = 40.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(16.dp))
                    pages.forEach { title -> Action(if (page == title) "› $title" else title, modifier = Modifier.fillMaxWidth()) { navigate(title) } }
                }
                Column(Modifier.weight(1f)) {
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (notice.isNotEmpty()) Text(notice, Modifier.fillMaxWidth().background(Color(0xFF33261F)).padding(16.dp))
                    Box(Modifier.weight(1f)) { when (page) {
                        "Setup" -> SetupScreen(work, busy) { runtime.setupDone = true; navigate("Status") }
                        "Status" -> StatusScreen(work, busy, navigate)
                        "Addons" -> AddonsScreen(work, busy)
                        "Settings" -> SettingsScreen(work, busy)
                        "Logs" -> LogsScreen(work, busy)
                    } }
                }
            }
            if (!wide && page != "Setup") Row(Modifier.fillMaxWidth().padding(6.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                pages.forEach { title ->
                    TextButton(onClick = { navigate(title) }, contentPadding = PaddingValues(0.dp),
                        modifier = Modifier.weight(1f).height(52.dp),
                        colors = ButtonDefaults.textButtonColors(
                            containerColor = if (page == title) MaterialTheme.colorScheme.surfaceVariant else Color.Transparent,
                            contentColor = if (page == title) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)) {
                        Text(title, fontSize = 13.sp, maxLines = 1, fontWeight = if (page == title) FontWeight.Bold else FontWeight.Normal)
                    }
                }
            }
        }
    } }
}

@Composable fun StatusScreen(work: Work, busy: Boolean, navigate: (String) -> Unit) {
    val context = LocalContext.current
    val runtime = context.runtime
    val rex by Status.rex.collectAsStateWithLifecycle()
    val addons by Status.addons.collectAsStateWithLifecycle()
    ScrollPage {
        Title("Your media server", "For the Plex apps on this ${if (LocalTelevision.current) "TV" else "device"} and at home.")
        Panel {
            Text(rex.phase.uppercase(), color = MaterialTheme.colorScheme.primary, letterSpacing = 3.sp)
            if (rex.detail.isNotBlank()) Text(rex.detail, fontSize = 20.sp)
            if (rex.reachable) {
                Text("Name: ${rex.name.ifBlank { runtime.serverName }}")
                runtime.lanAddresses().forEach { Text("At home: http://$it:${runtime.port}", color = MaterialTheme.colorScheme.secondary) }
            }
            Buttons {
                Action("Start", !busy && !rex.running, primary = true) { RexService.send(context) }
                Action("Stop", rex.running) { RexService.send(context, RexService.STOP) }
                Action("Restart", rex.running) { RexService.send(context, RexService.RESTART) }
            }
        }
        PlexPanel()
        Panel {
            Text("Addons", style = MaterialTheme.typography.titleLarge)
            val host = addons.host
            if (host == null) Text(addons.detail.ifBlank { "Addons start with rex." })
            else if (host.addons.isEmpty()) Text("No addons yet.")
            else host.addons.forEach { AddonLine(it, host.addons) }
            Action("Manage addons") { navigate("Addons") }
        }
    }
}

@Composable fun AddonLine(addon: Addon, installed: List<Addon>) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(addon.name, fontWeight = FontWeight.SemiBold)
        Text(addonSummary(addon), color = MaterialTheme.colorScheme.onSurfaceVariant)
        val account = accountView(addon, epochNow())
        account.line?.let { Text(it, color = MaterialTheme.colorScheme.secondary) }
        (unmetNeed(addon, installed) ?: account.error ?: nothingOpened(addon))?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

/** What to say of an addon whose last sync worked but left every title held: rex shows none of
 * them, and "Ready" alone reads as if all were well. */
fun nothingOpened(addon: Addon): String? =
    if (addon.enabled && addon.state == "idle" && addon.items == 0L && addon.held > 0 && addon.lastSync != null)
        "None of its titles could be opened, so none are shown. Check its settings; its log says why."
    else null

fun addonSummary(addon: Addon): String = listOfNotNull(
    if (!addon.enabled) "Off" else when (addon.state) { "syncing" -> "Syncing"; "error" -> when (addon.errorKind) { "sign_in" -> "Sign in needed"; "update" -> "Needs an update"; else -> "Problem" }; else -> "Ready" },
    "${addon.items} ${if (addon.items == 1L) "title" else "titles"}",
    // Sent without a probe: rex holds them unshown until a later sync checks them.
    if (addon.held > 0) "${addon.held} not shown yet" else null,
    leftOut(addon.warnings),
    lastSync(addon)?.let { "synced $it" },
).joinToString(" · ")

/** `last_sync` is Unix seconds, or null before the first sync that worked. */
private fun lastSync(addon: Addon): String? = addon.lastSync?.takeIf { it > 0 }?.let(::ago)

/** Unix seconds as "just now" or "5 minutes ago". */
fun ago(seconds: Long): String =
    if (System.currentTimeMillis() - seconds * 1000 < 60_000) "just now"
    else android.text.format.DateUtils.getRelativeTimeSpanString(seconds * 1000).toString()

// The Plex sign-in that claims rex (again, once plex.tv signed it out), and the way into a Plex app once it is
// claimed. The sign-in runs on its own (PlexClaim), so it never holds the other buttons busy.
@Composable fun PlexPanel() {
    val context = LocalContext.current
    val runtime = context.runtime
    val rex by Status.rex.collectAsStateWithLifecycle()
    val signIn by PlexClaim.state.collectAsStateWithLifecycle()
    val television = LocalTelevision.current
    fun browse(url: String) = runCatching {
        context.applicationContext.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    if (!rex.reachable) return
    Panel {
        Text("Plex", style = MaterialTheme.typography.titleLarge)
        // A finished sign-in speaks for itself below; only one under way or failed needs saying.
        if (signIn.message.isNotBlank() && !signIn.signedIn)
            Text(signIn.message, color = if (signIn.waiting) Color.Unspecified else MaterialTheme.colorScheme.error)
        if (signIn.code.isNotBlank()) {
            Text("On any phone or computer, go to plex.tv/link and enter ${signIn.code}", fontSize = 22.sp)
            if (!television) Action("Open plex.tv/link") { browse("https://plex.tv/link") }
        }
        if (rex.needsSignIn) Text(if (rex.refused) "Plex signed this server out. Sign in again."
            else "Sign in once with your Plex account. rex then shows up in every Plex app signed in to it.")
        // One button for both, so a remote's focus stays on it when Sign in and Cancel swap.
        if (signIn.waiting || rex.needsSignIn) Action(if (signIn.waiting) "Cancel sign-in" else "Sign in to Plex", primary = !signIn.waiting) {
            if (signIn.waiting) PlexClaim.cancel()
            else PlexClaim.start(PlexSignIn(runtime), television) { withContext(Dispatchers.Main) { browse(it) } }
        } else {
            Text("Signed in. rex shows up in the Plex apps as ${rex.name.ifBlank { runtime.serverName }}.")
            val plex = remember { context.packageManager.getLaunchIntentForPackage("com.plexapp.android") }
            if (plex != null) Action("Open Plex", primary = true) { context.startActivity(plex) }
        }
    }
}

@Composable fun Action(label: String, enabled: Boolean = true, primary: Boolean = false, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val dismissNotice = LocalDismissNotice.current
    val onClick = { dismissNotice(); onClick() }
    if (LocalTelevision.current) {
        // The TV theme's own defaults draw the focused button dark on a dark page: on a remote,
        // where focus is the only pointer, it has to stand out.
        val colors = MaterialTheme.colorScheme
        androidx.tv.material3.Button(onClick = onClick, enabled = enabled, modifier = modifier.padding(vertical = 3.dp),
            colors = androidx.tv.material3.ButtonDefaults.colors(
                containerColor = colors.surfaceVariant, contentColor = colors.onSurface,
                focusedContainerColor = colors.primary, focusedContentColor = colors.onPrimary,
                pressedContainerColor = colors.primary, pressedContentColor = colors.onPrimary,
                disabledContainerColor = colors.surface, disabledContentColor = colors.onSurface.copy(alpha = 0.4f)),
            // A remote can land on a button that is off right now; it still has to show where focus is.
            border = androidx.tv.material3.ButtonDefaults.border(focusedDisabledBorder =
                androidx.tv.material3.Border(BorderStroke(2.dp, colors.primary)))) {
            androidx.tv.material3.Text(label, fontSize = 18.sp)
        }
    } else if (primary) Button(onClick = onClick, enabled = enabled, modifier = modifier) { Text(label) }
    else OutlinedButton(onClick = onClick, enabled = enabled, modifier = modifier) { Text(label) }
}

/** A row of buttons that wraps onto more rows when it is too wide, with room for a TV button's focus zoom. */
@OptIn(ExperimentalLayoutApi::class)
@Composable fun Buttons(content: @Composable RowScope.() -> Unit) {
    FlowRow(Modifier.padding(horizontal = 6.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) { content() }
}

@Composable fun Title(text: String, subtitle: String = "") {
    val size = if (LocalTelevision.current) 34.sp else 30.sp
    // Without its own line height a wrapped title inherits the body's and its lines overlap.
    Text(text, fontSize = size, lineHeight = size * 1.2f, fontWeight = FontWeight.SemiBold)
    if (subtitle.isNotEmpty()) Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 16.sp)
}

@Composable fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface, RoundedCornerShape(20.dp)).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
}

@Composable fun ScrollPage(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(20.dp), content = content)
}
