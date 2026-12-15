package dev.blackhole

import android.content.Context
import android.net.Uri
import com.google.gson.Gson
import kotlinx.coroutines.flow.update

private data class Pending(val uri: String, val name: String, val source: Source, val config: Settings,
                           val overwrite: Boolean, val running: Boolean)

object Recovery {
    private val gson = Gson()
    private var restored = false

    @Synchronized fun save(context: Context) {
        val items = Queue.clips.value.filter { it.active }.map {
            Pending(it.uri.toString(), it.name, requireNotNull(it.source), it.config,
                it.overwrite, it.phase == Phase.RUNNING)
        }
        context.getSharedPreferences("jobs", Context.MODE_PRIVATE).edit()
            .putString("unfinished", gson.toJson(items)).commit()
    }

    @Synchronized fun restore(context: Context) {
        if (restored) return
        restored = true
        val prefs = context.getSharedPreferences("config", Context.MODE_PRIVATE)
        Queue.parallel.value = prefs.getInt("jobs", Queue.parallel.value).coerceIn(1, deviceCapacity.maximum)
        Queue.auto.value = prefs.getBoolean("auto", !prefs.contains("jobs"))
        Queue.targetCpu.value = prefs.getInt("targetCpu", 80).coerceIn(40, 95)
        val raw = context.getSharedPreferences("jobs", Context.MODE_PRIVATE).getString("unfinished", "[]")
        val items = runCatching { gson.fromJson(raw, Array<Pending>::class.java) }.getOrNull() ?: return
        Queue.clips.update { current ->
            current + items.filter { record -> current.none { it.uri.toString() == record.uri } }.map {
                val interrupted = it.overwrite && it.running
                Clip(Uri.parse(it.uri), it.name, it.source, config = it.config, overwrite = it.overwrite,
                    phase = if (interrupted) Phase.FAILED else Phase.WAITING,
                    status = if (interrupted) "Replacement was interrupted. Check Movies/Blackhole/Backups before trying again."
                        else "Waiting to resume")
            }
        }
    }
}
