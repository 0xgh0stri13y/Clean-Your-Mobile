package com.cleanyourmobile

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * A snapshot of the phone before anything changes, and the record of what was
 * changed.
 *
 * The shell tools write a whole session directory for this. The app writes the
 * same two things in miniature:
 *
 *   snapshot_before.json  what the phone looked like - every package, which
 *                         ones were already disabled, and which build it was
 *   restore_record.txt    undo commands persisted before each package change
 *
 * AGENTS.md rule 4: the record exists before the first change, not after the
 * last one, so a run that dies halfway still leaves something that works.
 */
class Backup(private val context: Context) {

    private val dir: File get() = context.filesDir
    val snapshotFile: File get() = File(dir, "snapshot_before.json")
    val recordFile: File get() = File(dir, "restore_record.txt")

    /** True once a baseline exists, so we never overwrite the original one. */
    fun hasSnapshot(): Boolean = snapshotFile.exists()

    /**
     * Record the phone as it is now. Called before the first change of a
     * session and never again, because the useful baseline is the untouched
     * one, not the state after the last run.
     */
    fun captureSnapshot(brand: Brand) {
        if (hasSnapshot()) return

        val pm = context.packageManager
        val installed = pm.getInstalledApplications(0)

        val all = JSONArray()
        val disabled = JSONArray()
        for (app in installed) {
            all.put(app.packageName)
            if (!app.enabled) disabled.put(app.packageName)
        }

        val payload = JSONObject().apply {
            put("taken", iso(Date()))
            put("device", JSONObject().apply {
                put("brand", Build.BRAND)
                put("manufacturer", Build.MANUFACTURER)
                put("model", Build.MODEL)
                put("device", Build.DEVICE)
                put("android", Build.VERSION.RELEASE)
                put("sdk", Build.VERSION.SDK_INT)
                put("build", Build.DISPLAY)
                put("security_patch", Build.VERSION.SECURITY_PATCH)
            })
            put("brand_profile", brand.key)
            put("counts", JSONObject().apply {
                put("installed", all.length())
                put("disabled", disabled.length())
            })
            put("packages", all)
            put("disabled", disabled)
        }
        snapshotFile.writeText(payload.toString(2))
    }

    fun startSession() {
        recordFile.appendText("# session " + iso(Date()) + System.lineSeparator())
    }

    /** Persist the undo before the command can change the phone. */
    fun recordDisabled(pkg: String) {
        appendRecord("pm enable --user 0 $pkg")
    }

    fun resolveRecord(pkg: String) {
        appendRecord("# resolved $pkg")
    }

    private fun appendRecord(line: String) {
        FileOutputStream(recordFile, true).use {
            it.write((line + nl).toByteArray(Charsets.UTF_8))
            it.fd.sync()
        }
    }

    fun recordUninstalled(pkg: String) {
        recordFile.appendText("cmd package install-existing " + pkg + System.lineSeparator())
    }

    private fun restoreCommands(): Map<String, String> {
        if (!recordFile.exists()) return emptyMap()
        val commands = linkedMapOf<String, String>()
        for (line in recordFile.readLines()) {
            val command = line.trim()
            val pkg = command.substringAfterLast(' ')
            if ((command == "pm enable --user 0 $pkg" ||
                    command == "cmd package install-existing $pkg") &&
                Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+").matches(pkg)
            ) {
                commands[pkg] = command
            } else if (command == "# resolved $pkg") {
                commands.remove(pkg)
            }
        }
        return commands
    }

    fun restoreCommand(pkg: String): String? = restoreCommands()[pkg]

    /**
     * Of the recorded packages, the ones that are genuinely still switched off.
     *
     * The record is append-only, so a package restored in an earlier session
     * stays in it. Reporting the raw record as "switched off" overstates what
     * is actually off - which in a backup file is the kind of wrong that makes
     * someone distrust the whole thing.
     */
    fun stillOff(): List<String> = stillOff(restoreCommands())

    private fun stillOff(commands: Map<String, String>): List<String> {
        val pm = context.packageManager
        return commands.keys.filter { pkg ->
            try {
                !pm.getApplicationInfo(pkg, 0).enabled
            } catch (e: PackageManager.NameNotFoundException) {
                // Uninstalled for this user counts as still off.
                true
            }
        }
    }

    /**
     * Everything needed to reproduce this on a computer, as one text file the
     * user can share or keep. Written to the app's own cache so it can be sent
     * with a share sheet without needing storage permission.
     */
    fun exportText(): File {
        val out = File(context.cacheDir, "cleanyourmobile-backup.txt")
        val sb = StringBuilder()
        sb.append("Clean Your Mobile - backup").append(nl)
        sb.append("Exported: ").append(iso(Date())).append(nl)
        sb.append("Device  : ").append(Build.BRAND).append(" ").append(Build.MODEL)
            .append(" (").append(Build.DEVICE).append(")").append(nl)
        sb.append("Android : ").append(Build.VERSION.RELEASE)
            .append(" / API ").append(Build.VERSION.SDK_INT).append(nl)
        sb.append("Build   : ").append(Build.DISPLAY).append(nl).append(nl)

        val commands = restoreCommands()
        val off = stillOff(commands)
        val restored = commands.keys - off.toSet()

        sb.append("Currently switched off by this app (").append(off.size).append("):").append(nl)
        if (off.isEmpty()) sb.append("  (none)").append(nl)
        for (p in off) sb.append("  ").append(p).append(nl)
        sb.append(nl)

        if (restored.isNotEmpty()) {
            sb.append("Switched off earlier, already restored (")
                .append(restored.size).append("):").append(nl)
            for (p in restored) sb.append("  ").append(p).append(nl)
            sb.append(nl)
        }

        if (off.isNotEmpty()) {
            sb.append("To undo from a computer over ADB:").append(nl)
            for (p in off) {
                sb.append("adb shell ").append(commands.getValue(p)).append(nl)
            }
            sb.append(nl)
            sb.append("Or in this app: Restore apps.").append(nl)
        }

        if (snapshotFile.exists()) {
            sb.append(nl).append("A full before-snapshot is stored at:").append(nl)
            sb.append("  ").append(snapshotFile.absolutePath).append(nl)
        }

        out.writeText(sb.toString())
        return out
    }

    private val nl = System.lineSeparator()

    private fun iso(d: Date): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(d)
}
