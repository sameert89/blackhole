package dev.blackhole

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext

fun Settings.folderLabel() = if (folder.isBlank()) "Movies/Blackhole" else
    DocumentsContract.getTreeDocumentId(Uri.parse(folder)).substringAfter(':')

@Composable
fun Output(config: Settings, example: String, replace: Boolean, network: Boolean, local: Boolean, set: (Boolean) -> Unit) {
    val ctx = LocalContext.current
    fun change(value: Settings) {
        Queue.settings.value = value
        ctx.getSharedPreferences("config", Context.MODE_PRIVATE).edit()
            .putBoolean("besideSource", value.besideSource).putString("folder", value.folder).putString("pattern", value.pattern).apply()
    }
    val choose = rememberLauncherForActivityResult(OpenDocumentTree()) { uri ->
        if (uri != null) {
            try {
                ctx.contentResolver.takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                change(config.copy(folder = uri.toString()))
            } catch (_: SecurityException) {
                Toast.makeText(ctx, "Choose a folder with write access.", Toast.LENGTH_LONG).show()
            }
        }
    }
    Panel {
        Title("Output")
        toggle("Replace originals", replace, set)
        if (replace) Hint("Blackhole replaces writable MP4 files. Other files use the copy settings below.")
        else Hint("Blackhole saves a new MP4 and keeps your original.")
        if (network) {
            if (replace) Hint("For SMB videos, Blackhole writes to the original network folder. The share must allow uploads and renames.")
            else {
                toggle("Save SMB copies beside originals", config.besideSource) { change(config.copy(besideSource = it)) }
                Hint(if (config.besideSource) "Each SMB copy goes back to its source folder."
                    else "Blackhole saves SMB copies to the folder below. Use this for read-only shares.")
            }
        }
        if (local || !network || (!replace && !config.besideSource)) {
        Text(config.folderLabel())
        Row {
            FilledTonalButton(onClick = { choose.launch(config.folder.takeIf { it.isNotEmpty() }?.let(Uri::parse)) }) {
                Text("Choose folder")
            }
            if (config.folder.isNotBlank()) TextButton(onClick = { change(config.copy(folder = "")) }) {
                Text("Use default")
            }
        }
        }
        OutlinedTextField(config.pattern, { change(config.copy(pattern = it.take(90))) },
            label = { Text("Filename pattern") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        Hint("Use {name}, {preset} or {codec}. Android adds a number if a name is taken.")
        Text(config.filename(example), color = accent)
    }
}
