package gallerybridge.app

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import gallerybridge.core.Albums
import gallerybridge.core.BridgeClient.State
import gallerybridge.core.Move
import gallerybridge.core.Plan
import gallerybridge.core.PlanStatus
import gallerybridge.core.RelayUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class Page(val label: String) {
    CONNECT("เชื่อมต่อ"),
    PLANS("แผน"),
    PRIVACY("ความเป็นส่วนตัว"),
}

private val LightColors = lightColorScheme(
    primary = Color(0xFF1F5F5B), onPrimary = Color.White,
    primaryContainer = Color(0xFFCDE7E1), onPrimaryContainer = Color(0xFF06302D),
    background = Color(0xFFF7FAF9), surface = Color(0xFFF7FAF9), surfaceVariant = Color(0xFFD5E0DD),
    surfaceContainerHighest = Color(0xFFE6EEEC),
)
private val DarkColors = darkColorScheme(
    primary = Color(0xFF8FC9BE), onPrimary = Color(0xFF06302D),
    primaryContainer = Color(0xFF1F5F5B), onPrimaryContainer = Color(0xFFCDE7E1),
    background = Color(0xFF0F1514), surface = Color(0xFF0F1514), surfaceVariant = Color(0xFF35403E),
    surfaceContainerHighest = Color(0xFF1C2523),
)

@Composable
fun MainScreen(
    app: BridgeApp,
    access: Access,
    page: Page,
    onPage: (Page) -> Unit,
    onGrantAccess: () -> Unit,
    onApply: (Plan) -> Unit,
    onUndo: (Plan) -> Unit,
) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors) {
        val plans by app.plans.collectAsState()
        val pending = plans.count { it.status == PlanStatus.PENDING }
        Scaffold { insets ->
            Column(Modifier.padding(insets).fillMaxSize()) {
                PrimaryTabRow(selectedTabIndex = page.ordinal) {
                    Page.entries.forEach {
                        val label = if (it == Page.PLANS && pending > 0) "${it.label} ($pending)" else it.label
                        Tab(selected = it == page, onClick = { onPage(it) }, text = { Text(label, maxLines = 1) })
                    }
                }
                if (access != Access.FULL) AccessCard(access, onGrantAccess)
                when (page) {
                    Page.CONNECT -> ConnectTab(app, access)
                    Page.PLANS -> PlansTab(app, plans, onApply, onUndo)
                    Page.PRIVACY -> PrivacyTab(app, access)
                }
            }
        }
    }
}

@Composable
private fun AccessCard(access: Access, onGrant: () -> Unit) {
    Section(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp)) {
        Text(
            if (access == Access.NONE) "แอปยังไม่มีสิทธิ์ดูรูปในเครื่อง" else "แอปเห็นรูปแค่บางส่วน จะจัดได้เฉพาะรูปเหล่านั้น",
            style = MaterialTheme.typography.titleMedium,
        )
        Button(onClick = onGrant) { Text(if (access == Access.NONE) "อนุญาตให้ดูรูป" else "เลือกสิทธิ์ใหม่") }
        Text("ถ้ากดแล้วไม่มีอะไรขึ้น ให้เปิดสิทธิ์ใน ตั้งค่า > แอป > Gallery Bridge", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ConnectTab(app: BridgeApp, access: Access) {
    val context = LocalContext.current
    val relayText by app.settings.relay.collectAsState()
    val pairing by app.settings.pairing.collectAsState()
    val state by app.connection.collectAsState()
    val relay = RelayUrl.parse(relayText)
    val on = state !is State.Stopped
    var confirmReset by remember { mutableStateOf(false) }

    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item {
            Section {
                SwitchRow(
                    title = "เปิดให้ Claude เชื่อมต่อ",
                    detail = describe(state),
                    checked = on,
                    enabled = on || (relay != null && access != Access.NONE),
                ) { if (it) BridgeService.start(context) else BridgeService.stop(context) }
            }
        }
        item {
            Section {
                Text("1. ที่อยู่ relay ของคุณ", style = MaterialTheme.typography.titleMedium)
                OutlinedTextField(
                    value = relayText,
                    onValueChange = app.settings::setRelay,
                    enabled = !on,
                    singleLine = true,
                    isError = relayText.isNotBlank() && relay == null,
                    placeholder = { Text("gallery-bridge-relay.ชื่อคุณ.workers.dev") },
                    supportingText = { if (relayText.isNotBlank() && relay == null) Text("ต้องเป็นที่อยู่แบบ https") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        if (relay != null) {
            item {
                Section {
                    Text("2. เพิ่ม custom connector ใน Claude", style = MaterialTheme.typography.titleMedium)
                    CopyField(context, "URL", RelayUrl.connectorUrl(relay), secret = false)
                    CopyField(context, "Header: Authorization", "Bearer ${pairing.claudeKey}", secret = true)
                    Text(
                        "ใครมีกุญแจนี้จะดูข้อมูลรูปของคุณได้ขณะเปิดการเชื่อมต่อ อย่าส่งให้คนอื่น",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(onClick = { confirmReset = true }) { Text("เปลี่ยนกุญแจ") }
                }
            }
        }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("เปลี่ยนกุญแจ?") },
            text = { Text("กุญแจเดิมจะใช้ไม่ได้ทันที คุณต้องลบ connector ใน Claude แล้วเพิ่มใหม่ด้วยกุญแจใหม่") },
            confirmButton = {
                TextButton(onClick = {
                    BridgeService.stop(context)
                    app.settings.resetPairing()
                    confirmReset = false
                }) { Text("เปลี่ยนกุญแจ") }
            },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("ยกเลิก") } },
        )
    }
}

private fun describe(state: State): String = when (state) {
    State.Connecting -> "กำลังเชื่อมต่อ…"
    State.Connected -> "เชื่อมต่อแล้ว"
    is State.Waiting -> "เชื่อมต่อไม่ได้ กำลังลองใหม่ (${state.problem})"
    is State.Stopped -> if (state.problem == null) "ปิดอยู่" else "ปิดแล้ว เพราะมีเครื่องอื่นใช้กุญแจเดียวกัน"
}

@Composable
private fun CopyField(context: Context, label: String, value: String, secret: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.labelMedium)
            SelectionContainer {
                Text(
                    if (secret) value.take(12) + "…" else value,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        OutlinedButton(onClick = { copy(context, label, value, secret) }) { Text("คัดลอก") }
    }
}

private fun copy(context: Context, label: String, value: String, secret: Boolean) {
    val clip = ClipData.newPlainText(label, value)
    if (secret) {
        // Keeps the key out of the clipboard preview Android shows on screen.
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}

@Composable
private fun PlansTab(app: BridgeApp, plans: List<Plan>, onApply: (Plan) -> Unit, onUndo: (Plan) -> Unit) {
    val running by app.running.collectAsState()
    if (plans.isEmpty()) {
        Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
            Text("ยังไม่มีแผน ลองบอก Claude ว่า \"ช่วยจัดรูปในมือถือให้หน่อย\"")
        }
        return
    }
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        items(plans, key = { it.id }) { plan ->
            PlanCard(app, plan, running, onApply, onUndo)
        }
    }
}

@Composable
private fun PlanCard(app: BridgeApp, plan: Plan, running: String?, onApply: (Plan) -> Unit, onUndo: (Plan) -> Unit) {
    Section {
        Text(plan.title, style = MaterialTheme.typography.titleMedium)
        if (plan.reason.isNotEmpty()) Text(plan.reason, style = MaterialTheme.typography.bodyMedium)
        Text(describe(plan), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)

        if (plan.status == PlanStatus.PENDING) {
            plan.moves.groupBy { it.toPath }.forEach { (toPath, moves) -> Destination(app, toPath, moves) }
        }
        plan.moves.mapNotNull { it.error }.distinct().take(3).forEach {
            Text("• $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }

        when {
            running == plan.id -> LinearProgressIndicator(Modifier.fillMaxWidth())
            plan.status == PlanStatus.PENDING -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onApply(plan) }, enabled = running == null) { Text("ย้าย ${plan.moves.size} รูป") }
                OutlinedButton(onClick = { app.reject(plan) }, enabled = running == null) { Text("ไม่เอา") }
            }
            plan.status == PlanStatus.APPLIED ->
                OutlinedButton(onClick = { onUndo(plan) }, enabled = running == null) { Text("ย้ายกลับที่เดิม") }
        }
    }
}

private fun describe(plan: Plan): String = when (plan.status) {
    PlanStatus.PENDING -> "รอคุณอนุมัติ"
    PlanStatus.REJECTED -> "ไม่อนุมัติ"
    PlanStatus.UNDONE -> "ย้ายกลับแล้ว"
    PlanStatus.APPLIED ->
        "ย้ายแล้ว ${plan.movedCount} รูป" + if (plan.failedCount > 0) " มีปัญหา ${plan.failedCount} รูป" else ""
}

/** Every photo is in the row, so the owner can check all of them before approving. */
@Composable
private fun Destination(app: BridgeApp, toPath: String, moves: List<Move>) {
    val from = moves.map { Albums.nameOf(it.fromPath) }.distinct()
    Text("${from.joinToString()} → ${Albums.nameOf(toPath)} (${moves.size} รูป)", style = MaterialTheme.typography.bodyMedium)
    LazyRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        items(moves, key = { it.photoId }) { move ->
            val image by produceState<ImageBitmap?>(null, move.photoId) {
                value = withContext(Dispatchers.IO) { app.gallery.bitmap(move.photoId, 192)?.asImageBitmap() }
            }
            Box(
                Modifier.size(80.dp).clip(RoundedCornerShape(4.dp)).background(MaterialTheme.colorScheme.surfaceVariant),
            ) {
                image?.let { Image(it, move.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            }
        }
    }
}

@Composable
private fun PrivacyTab(app: BridgeApp, access: Access) {
    val privacy by app.settings.privacy.collectAsState()
    val albums by produceState(emptyList<Pair<String, Int>>(), access) {
        value = withContext(Dispatchers.IO) {
            app.gallery.all().groupingBy { it.relativePath }.eachCount().toList().sortedByDescending { it.second }
        }
    }
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item {
            Section {
                SwitchRow(
                    title = "ให้ Claude ดูภาพย่อ",
                    detail = "จำเป็นถ้าอยากให้จัดตามเนื้อหา เช่น ใบเสร็จหรืออาหาร ภาพย่อที่ Claude ขอดูจะถูกส่งไปยัง Anthropic",
                    checked = privacy.allowThumbnails,
                ) { app.settings.setPrivacy(privacy.copy(allowThumbnails = it)) }
            }
        }
        item {
            Text("อัลบั้มที่ Claude เห็น", style = MaterialTheme.typography.titleMedium)
            Text("ปิดอัลบั้มที่เป็นส่วนตัว รวมถึงโฟลเดอร์ย่อยข้างใน", style = MaterialTheme.typography.bodyMedium)
        }
        items(albums, key = { it.first }) { (path, count) ->
            val parentBlocked = privacy.blockedAlbums.any { it != path && path.startsWith(it, ignoreCase = true) }
            SwitchRow(
                title = Albums.nameOf(path),
                detail = "$path · $count รูป",
                checked = privacy.allows(path),
                enabled = !parentBlocked,
            ) { visible ->
                val blocked = if (visible) privacy.blockedAlbums - path else privacy.blockedAlbums + path
                app.settings.setPrivacy(privacy.copy(blockedAlbums = blocked))
            }
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    detail: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().toggleable(checked, enabled, Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(detail, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun Section(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Card(modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}
