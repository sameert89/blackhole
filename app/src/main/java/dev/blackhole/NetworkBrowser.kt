package dev.blackhole

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.*

@Composable
fun NetworkBrowser(onClose: () -> Unit, onAdd: (List<Uri>) -> Unit) {
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var profiles by remember { mutableStateOf<List<Server>>(emptyList()) }
    var current by remember { mutableStateOf<Server?>(null) }
    var folder by remember { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<NetworkItem>>(emptyList()) }
    var selected by remember { mutableStateOf(setOf<Uri>()) }
    var filter by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var domain by remember { mutableStateOf("") }
    var encrypted by remember { mutableStateOf(false) }
    var forgetting by remember { mutableStateOf<Server?>(null) }
    val scroll = rememberLazyListState()
    LaunchedEffect(Unit) { profiles = withContext(Dispatchers.IO) { Shares.list(ctx) } }

    fun browse(server: Server, path: String, save: Boolean = false) {
        if (loading) return
        problem = ""
        loading = true
        scope.launch {
            try {
                entries = withContext(Dispatchers.IO) {
                    NetworkDisk(server).use { it.list(path) }.also { if (save) Shares.remember(ctx, server) }
                }
                if (save) {
                    profiles = profiles + server
                    password = ""
                }
                current = server
                folder = path
                filter = ""
                scroll.scrollToItem(0)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                problem = "Blackhole could not open this folder. Check the server address, share name, sign-in details and SMB permissions."
            } finally { loading = false }
        }
    }

    fun up() {
        val profile = current
        if (loading || profile == null) onClose()
        else if (folder.isEmpty()) {
            current = null
            entries = emptyList()
            problem = ""
        } else browse(profile, folder.substringBeforeLast('\\', ""))
    }

    Dialog(onDismissRequest = { up() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding().padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (current != null) IconButton(onClick = { up() }, enabled = !loading) {
                        Icon(Icons.Rounded.ArrowBack, "Previous folder")
                    }
                    Box(Modifier.weight(1f)) { Title("Network storage") }
                    IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, "Close") }
                }
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (problem.isNotEmpty()) Text(problem, color = warning)
                val profile = current
                if (profile == null) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        profiles.forEach { saved ->
                            Row(Modifier.fillMaxWidth().clickable(enabled = !loading) { browse(saved, "") }
                                .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.Dns, null, tint = accent)
                                Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                                    Text(saved.label)
                                    Hint(saved.user)
                                }
                                IconButton(onClick = { forgetting = saved }, enabled = !loading) {
                                    Icon(Icons.Rounded.DeleteOutline, "Forget share")
                                }
                            }
                        }
                        Title("Connect to an SMB share")
                        OutlinedTextField(address, { address = it }, Modifier.fillMaxWidth(), singleLine = true,
                            label = { Text("Server and share") }, placeholder = { Text("smb://192.168.1.20/Videos") })
                        Hint("Enter a share or folder path. You can use a hostname or an IP address with an optional port.")
                        OutlinedTextField(user, { user = it }, Modifier.fillMaxWidth(), singleLine = true,
                            label = { Text("Username") })
                        OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth(), singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            visualTransformation = PasswordVisualTransformation(), label = { Text("Password") })
                        OutlinedTextField(domain, { domain = it }, Modifier.fillMaxWidth(), singleLine = true,
                            label = { Text("Domain (optional)") })
                        toggle("Require SMB 3 encryption", encrypted) { encrypted = it }
                        Hint("Blackhole requires signed connections. Use a trusted network or VPN. Sign-in details are stored on this phone using Android Keystore.")
                        Button(enabled = !loading && user.isNotBlank() && address.isNotBlank(), modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                try {
                                    val raw = address.trim().replace('\\', '/').removePrefix("smb://").trim('/')
                                    val parsed = Uri.parse("smb://$raw")
                                    require(parsed.userInfo == null && parsed.query == null && parsed.fragment == null)
                                    val parts = parsed.pathSegments
                                    require(parts.isNotEmpty() && parts.all(::segment))
                                    val server = Server(host = requireNotNull(parsed.host), port = parsed.port.takeIf { it != -1 } ?: 445,
                                        share = parts.first(), user = user.trim(), password = password,
                                        domain = domain.trim(), encrypted = encrypted)
                                    browse(server, parts.drop(1).joinToString("\\"), true)
                                } catch (_: Exception) {
                                    problem = "Enter an address such as smb://server/Videos and put your username in its own field."
                                }
                            }) { Text("Connect and save") }
                        Spacer(Modifier.height(10.dp))
                    }
                } else {
                    Text(profile.label + if (folder.isBlank()) "" else "/" + folder.replace('\\', '/'), color = accent)
                    OutlinedTextField(filter, { filter = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("Search this folder") },
                        trailingIcon = { IconButton(onClick = { browse(profile, folder) }, enabled = !loading) {
                            Icon(Icons.Rounded.Refresh, "Refresh")
                        } })
                    val visible = remember(entries, filter) { entries.filter { it.name.contains(filter, true) } }
                    fun uri(row: NetworkItem) = RemotePath(profile.id, childPath(folder, row.name), row.size, row.changed).uri
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = { selected = selected + visible.filterNot { it.folder }.map(::uri) }) {
                            Text("Select visible videos")
                        }
                        TextButton(onClick = { selected = emptySet() }) { Text("Clear all") }
                    }
                    if (visible.isEmpty() && !loading) Hint("No matching folders or videos are visible here.")
                    LazyColumn(state = scroll, modifier = Modifier.weight(1f)) {
                        items(visible, key = { it.name }) { item ->
                            val ref = uri(item)
                            Row(Modifier.fillMaxWidth().clickable(enabled = !loading) {
                                if (item.folder) browse(profile, ref.remote().path)
                                else selected = if (ref in selected) selected - ref else selected + ref
                            }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Icon(if (item.folder) Icons.Rounded.Folder else Icons.Rounded.VideoFile,
                                    null, tint = if (item.folder) accent else muted)
                                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                    Text(item.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    if (!item.folder) Hint(bytes(item.size))
                                }
                                if (!item.folder) Checkbox(ref in selected, null)
                            }
                        }
                    }
                }
                if (selected.isNotEmpty()) Button(onClick = { onAdd(selected.toList()) },
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) { Text("Add selected videos (${selected.size})") }
            }
        }
    }
    forgetting?.let { target ->
        Confirmation("Forget this share?", "Blackhole will remove its saved credentials. Files on the server will remain unchanged.",
            "Forget", { forgetting = null }) {
            if ((Queue.draft.value + Queue.clips.value.filter { it.active }).any {
                    it.uri.network && it.uri.remote().id == target.id }) {
                problem = "Remove this share’s selected videos and finish its queue before forgetting it."
            } else {
                Shares.forget(ctx, target.id)
                profiles = profiles - target
                selected = selected.filterNot { it.remote().id == target.id }.toSet()
            }
            forgetting = null
        }
    }
}
