package com.xeno.kernelsu.manager

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream

/**
 * XENO KERNELSU MANAGER — ULTIMATE EDITION
 *
 * Real functionality only. Nothing here fakes root:
 *  - Root is tested with an actual `su -c id` call.
 *  - KernelSU is detected from /data/adb/ksu, the ksud binary and module dirs.
 *  - Modules are listed from module.prop files under /data/adb/modules via root shell and
 *    managed with the documented ksud CLI:
 *      ksud module install <zip> | enable <id> | disable <id> |
 *      uninstall <id> | restore <id> | list
 *  - Superuser grants are read (best effort) from the binary allowlist
 *    /data/adb/ksu/.allowlist. Changing grants has no documented ksud CLI,
 *    so the app says so honestly and can open the official KernelSU Manager.
 *  - No boot image is ever patched or flashed by this app.
 */
class MainActivity : Activity() {

    // ---------- palette ----------
    private val bg = Color.parseColor("#000000")
    private val cardBg = Color.parseColor("#0A1220")
    private val cardStroke = Color.parseColor("#123A5E")
    private val neon = Color.parseColor("#00D4FF")
    private val blue = Color.parseColor("#2979FF")
    private val textMain = Color.parseColor("#EAF6FF")
    private val textDim = Color.parseColor("#8FB8D8")
    private val green = Color.parseColor("#00E676")
    private val red = Color.parseColor("#FF5252")
    private val amber = Color.parseColor("#FFC400")
    private val gold = Color.parseColor("#FFD54F")

    private lateinit var prefs: SharedPreferences
    private lateinit var content: LinearLayout
    private lateinit var statusLine: TextView
    private val navButtons = mutableListOf<Button>()
    private var page = "dashboard"

    // ---------- detected state (real values only) ----------
    private var checking = false
    private var rootGranted: Boolean? = null
    private var rootIdOutput = ""
    private var ksuDirExists: Boolean? = null
    private var ksudPath = ""
    private var ksudVersion = ""
    private var ksuModuleCount: Int? = null
    private var selinux = ""
    private var kernelRelease = ""
    private var kernelVersionFull = ""
    private var allowlistPackages: List<String>? = null
    private var lastLog = ""

    private data class ModuleInfo(
        val id: String, val name: String, val version: String,
        val author: String, val description: String,
        val disabled: Boolean, val removeMarked: Boolean, val updatePending: Boolean
    )
    private var modules: List<ModuleInfo>? = null
    private var modulesError = ""

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ---------- shell ----------
    private data class ShellResult(val code: Int, val out: String)

    private fun shell(command: String, root: Boolean, timeoutSec: Long = 30): ShellResult {
        return try {
            val pb = if (root) ProcessBuilder("su", "-c", command)
                     else ProcessBuilder("/system/bin/sh", "-c", command)
            pb.redirectErrorStream(true)
            val p = pb.start()
            val sb = StringBuilder()
            val reader = Thread {
                try {
                    p.inputStream.bufferedReader().forEachLine { sb.append(it).append('\n') }
                } catch (_: Exception) {}
            }
            reader.start()
            val finished = p.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)
            if (!finished) {
                p.destroyForcibly()
                reader.join(1000)
                ShellResult(-99, sb.toString() + "\n[timed out after ${timeoutSec}s]")
            } else {
                reader.join(2000)
                ShellResult(p.exitValue(), sb.toString())
            }
        } catch (e: Exception) {
            ShellResult(-1, "Error: ${e.message}")
        }
    }

    private fun async(work: () -> Unit, done: () -> Unit) {
        Thread {
            try { work() } catch (_: Exception) {}
            runOnUiThread { try { done() } catch (_: Exception) {} }
        }.start()
    }

    // ---------- detection ----------
    private fun refreshStatus(requestRoot: Boolean) {
        if (checking) return
        checking = true
        statusLine.text = "Checking device…"
        async({
            // Non-root facts first (always real, always available)
            kernelVersionFull = try { File("/proc/version").readText().trim() } catch (_: Exception) { "" }
            kernelRelease = System.getProperty("os.version") ?: ""
            if (kernelRelease.isBlank()) {
                val u = shell("uname -r", false, 5)
                if (u.code == 0) kernelRelease = u.out.trim()
            }
            val se = shell("getenforce 2>/dev/null; cat /sys/fs/selinux/enforce 2>/dev/null", false, 5)
            selinux = se.out.trim().lines().firstOrNull { it.isNotBlank() }?.trim() ?: ""
            if (selinux == "1") selinux = "Enforcing"
            if (selinux == "0") selinux = "Permissive"

            if (!requestRoot) return@async

            // One root call gathers everything, so the user approves su once.
            val script = """
                echo XENO_ID=${'$'}(id 2>/dev/null)
                if [ -d /data/adb/ksu ]; then echo XENO_KSU_DIR=1; else echo XENO_KSU_DIR=0; fi
                for p in /data/adb/ksu/bin/ksud /data/adb/ksud ${'$'}(command -v ksud 2>/dev/null); do
                  if [ -n "${'$'}p" ] && [ -x "${'$'}p" ]; then echo XENO_KSUD=${'$'}p; break; fi
                done
                ls /data/adb/ksu 2>/dev/null | sed 's/^/XENO_KSU_FILE=/'
                ls -d /data/adb/modules/*/ 2>/dev/null | wc -l | sed 's/^/XENO_MODULES=/'
            """.trimIndent()
            val r = shell(script, true, 60)
            val lines = r.out.lines()
            val idLine = lines.firstOrNull { it.startsWith("XENO_ID=") }?.removePrefix("XENO_ID=") ?: ""
            rootGranted = idLine.contains("uid=0")
            rootIdOutput = if (idLine.isNotBlank()) idLine else r.out.trim().take(300)
            ksuDirExists = lines.any { it == "XENO_KSU_DIR=1" }
            ksudPath = lines.firstOrNull { it.startsWith("XENO_KSUD=") }?.removePrefix("XENO_KSUD=")?.trim() ?: ""
            ksuModuleCount = lines.firstOrNull { it.startsWith("XENO_MODULES=") }
                ?.removePrefix("XENO_MODULES=")?.trim()?.toIntOrNull()

            if (rootGranted == true && ksudPath.isNotBlank()) {
                val v = shell("$ksudPath --version 2>&1; $ksudPath -V 2>&1", true, 20)
                ksudVersion = v.out.trim().lines().firstOrNull { it.isNotBlank() }?.trim() ?: ""
            }
        }, {
            checking = false
            statusLine.text = statusSummary()
            render()
        })
    }

    private fun statusSummary(): String = when {
        checking -> "Checking device…"
        rootGranted == true && ksuDirExists == true -> "● KernelSU root active"
        rootGranted == true -> "● Root active (KernelSU dir not found)"
        rootGranted == false -> "● Root not granted to this app"
        else -> "Tap Refresh to test root access"
    }

    private fun loadModules() {
        modulesError = ""
        async({
            if (rootGranted != true) {
                // Still try: su may be granted on this call.
            }
            val script = """
                for d in /data/adb/modules/*/; do
                  [ -d "${'$'}d" ] || continue
                  echo "===DIR:${'$'}d"
                  cat "${'$'}d/module.prop" 2>/dev/null
                  [ -f "${'$'}d/disable" ] && echo "xeno_disabled=1"
                  [ -f "${'$'}d/remove" ] && echo "xeno_remove=1"
                  [ -f "${'$'}d/update" ] && echo "xeno_update=1"
                done
                echo "===END"
            """.trimIndent()
            val r = shell(script, true, 60)
            if (!r.out.contains("===END")) {
                modules = null
                modulesError = "Could not read /data/adb/modules (root denied or no modules dir).\n" +
                    r.out.trim().take(400)
                return@async
            }
            val list = mutableListOf<ModuleInfo>()
            var cur = mutableMapOf<String, String>()
            var dirName = ""
            fun flush() {
                if (dirName.isNotBlank()) {
                    list.add(ModuleInfo(
                        id = cur["id"] ?: dirName,
                        name = cur["name"] ?: dirName,
                        version = cur["version"] ?: "?",
                        author = cur["author"] ?: "?",
                        description = cur["description"] ?: "",
                        disabled = cur["xeno_disabled"] == "1",
                        removeMarked = cur["xeno_remove"] == "1",
                        updatePending = cur["xeno_update"] == "1"
                    ))
                }
            }
            for (line in r.out.lines()) {
                when {
                    line.startsWith("===DIR:") -> {
                        flush(); cur = mutableMapOf()
                        dirName = line.removePrefix("===DIR:").trim().trimEnd('/').substringAfterLast('/')
                    }
                    line == "===END" -> flush()
                    line.contains('=') -> {
                        val k = line.substringBefore('=').trim()
                        val v = line.substringAfter('=').trim()
                        if (k.isNotEmpty()) cur[k] = v
                    }
                }
            }
            modules = list
            ksuModuleCount = list.size
        }, { render() })
    }

    private fun loadAllowlist() {
        async({
            // /data/adb/ksu/.allowlist is a binary file (magic 0x7f4b5355)
            // holding app profiles; package names are stored as plain strings.
            val cmd = "grep -aoE '[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+' " +
                "/data/adb/ksu/.allowlist 2>/dev/null | sort -u"
            val r = shell(cmd, true, 30)
            allowlistPackages = r.out.lines().map { it.trim() }
                .filter { it.contains('.') && !it.startsWith("XENO") }
                .distinct()
        }, { render() })
    }

    private fun ksudCmd(args: String, title: String) {
        val ksud = ksudPath.ifBlank { "/data/adb/ksu/bin/ksud" }
        statusLine.text = "$title…"
        async({
            val r = shell("$ksud $args 2>&1", true, 120)
            lastLog = "$ ksud $args\n(exit ${r.code})\n${r.out.trim()}"
        }, {
            statusLine.text = statusSummary()
            loadModules()
            showLog(title)
        })
    }

    private fun showLog(title: String) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(lastLog.ifBlank { "(no output)" })
            .setPositiveButton("OK", null)
            .show()
    }

    // ---------- UI helpers ----------
    private fun card(): LinearLayout {
        val l = LinearLayout(this)
        l.orientation = LinearLayout.VERTICAL
        val d = GradientDrawable()
        d.cornerRadius = dp(16).toFloat()
        d.setColor(cardBg)
        d.setStroke(dp(1), cardStroke)
        l.background = d
        l.setPadding(dp(16), dp(14), dp(16), dp(14))
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.setMargins(0, 0, 0, dp(12))
        l.layoutParams = lp
        return l
    }

    private fun title(text: String, size: Float = 17f, color: Int = neon): TextView {
        val t = TextView(this)
        t.text = text; t.textSize = size; t.setTextColor(color)
        t.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        t.setPadding(0, 0, 0, dp(6))
        return t
    }

    private fun body(text: String, color: Int = textMain, size: Float = 14f): TextView {
        val t = TextView(this)
        t.text = text; t.textSize = size; t.setTextColor(color)
        t.setLineSpacing(dp(2).toFloat(), 1f)
        return t
    }

    private fun row(label: String, value: String, valueColor: Int = textMain): LinearLayout {
        val l = LinearLayout(this)
        l.orientation = LinearLayout.HORIZONTAL
        l.setPadding(0, dp(3), 0, dp(3))
        val a = body(label, textDim, 13.5f)
        a.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        val b = body(value, valueColor, 13.5f)
        b.gravity = Gravity.END
        b.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f)
        l.addView(a); l.addView(b)
        return l
    }

    private fun actionButton(text: String, primary: Boolean = false, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = text
        b.isAllCaps = false
        b.textSize = 14f
        b.setTextColor(if (primary) Color.BLACK else neon)
        val d = GradientDrawable()
        d.cornerRadius = dp(12).toFloat()
        if (primary) {
            d.colors = intArrayOf(neon, blue)
            d.orientation = GradientDrawable.Orientation.LEFT_RIGHT
        } else {
            d.setColor(Color.parseColor("#0D1B2E"))
            d.setStroke(dp(1), neon)
        }
        b.background = d
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(48))
        lp.setMargins(0, dp(6), 0, dp(2))
        b.layoutParams = lp
        b.setOnClickListener { onClick() }
        return b
    }

    private fun smallButton(text: String, color: Int = neon, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = text; b.isAllCaps = false; b.textSize = 13f
        b.setTextColor(color)
        val d = GradientDrawable()
        d.cornerRadius = dp(10).toFloat()
        d.setColor(Color.parseColor("#0D1B2E"))
        d.setStroke(dp(1), color)
        b.background = d
        val lp = LinearLayout.LayoutParams(0, dp(44), 1f)
        lp.setMargins(dp(3), dp(6), dp(3), 0)
        b.layoutParams = lp
        b.setOnClickListener { onClick() }
        return b
    }

    private fun confirm(titleText: String, message: String, okText: String, action: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(titleText)
            .setMessage(message)
            .setPositiveButton(okText) { _, _ -> action() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- pages ----------
    private fun yesNo(v: Boolean?): Pair<String, Int> = when (v) {
        true -> "Yes" to green
        false -> "No" to red
        null -> "Not checked" to amber
    }

    private fun pageDashboard() {
        val c = card()
        c.addView(title("ROOT STATUS"))
        val (ksuTxt, ksuCol) = yesNo(ksuDirExists)
        val (rootTxt, rootCol) = yesNo(rootGranted)
        c.addView(row("KernelSU installed (/data/adb/ksu)", ksuTxt, ksuCol))
        c.addView(row("Root granted to this app", rootTxt, rootCol))
        c.addView(row("ksud binary", ksudPath.ifBlank { "Not found / not checked" }))
        c.addView(row("KernelSU version", ksudVersion.ifBlank { "Unknown" }))
        c.addView(row("Installed modules",
            ksuModuleCount?.toString() ?: "Not checked"))
        if (rootIdOutput.isNotBlank()) {
            c.addView(body("\nsu -c id → $rootIdOutput", textDim, 12.5f))
        }
        c.addView(actionButton("↻  Refresh / test root access", true) { refreshStatus(true) })
        content.addView(c)

        val d = card()
        d.addView(title("DEVICE"))
        d.addView(row("Manufacturer", Build.MANUFACTURER ?: "?"))
        d.addView(row("Model", "${Build.MODEL} (${Build.DEVICE})"))
        d.addView(row("Android", "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"))
        d.addView(row("CPU architecture", Build.SUPPORTED_ABIS.firstOrNull() ?: "?"))
        d.addView(row("Kernel release", kernelRelease.ifBlank { "Unknown" }))
        d.addView(row("SELinux", selinux.ifBlank { "Unknown" },
            if (selinux == "Enforcing") green else amber))
        d.addView(row("Manager version", "XENO KernelSU Manager 1.0 (Ultimate)"))
        content.addView(d)

        val note = card()
        note.addView(title("HONEST NOTE", 15f, gold))
        note.addView(body(
            "This app never fakes root. Every value above is read from your " +
            "device. If root is denied, approve this app in your KernelSU " +
            "Manager (Superuser tab), then tap Refresh.\n\n" +
            "On temporary / jailbreak-mode KernelSU (LKM), root disappears " +
            "after reboot until you load it again — that is expected.", textDim))
        content.addView(note)
    }

    private fun pageSuperuser() {
        val c = card()
        c.addView(title("SUPERUSER"))
        c.addView(body(
            "Apps below were read from KernelSU's allowlist file " +
            "(/data/adb/ksu/.allowlist) through a root shell. Package names " +
            "are stored as plain strings in that binary file, so this list " +
            "is best-effort and may include profile keys.\n\n" +
            "Changing grants (allow / deny) has no documented ksud command — " +
            "the official KernelSU Manager does it through a kernel " +
            "interface. This app will not fake it.", textDim))
        c.addView(actionButton("↻  Load allowlist (root)", true) { loadAllowlist() })
        c.addView(actionButton("Open official KernelSU Manager") {
            val i = packageManager.getLaunchIntentForPackage("me.weishu.kernelsu")
            if (i != null) startActivity(i)
            else Toast.makeText(this,
                "Official KernelSU Manager (me.weishu.kernelsu) not found",
                Toast.LENGTH_LONG).show()
        })
        content.addView(c)

        val pkgs = allowlistPackages
        if (pkgs != null) {
            val list = card()
            list.addView(title("ALLOWLIST ENTRIES (${pkgs.size})"))
            if (pkgs.isEmpty()) {
                list.addView(body(
                    "No package names could be read. Root may be denied, or " +
                    "this KernelSU build stores profiles differently.", amber))
            } else {
                for (p in pkgs) {
                    val label = try {
                        val ai = packageManager.getApplicationInfo(p, 0)
                        packageManager.getApplicationLabel(ai).toString()
                    } catch (_: Exception) { "" }
                    list.addView(row(if (label.isNotBlank()) label else p, p, green))
                }
            }
            content.addView(list)
        }

        val hist = card()
        hist.addView(title("PERMISSION HISTORY", 15f))
        hist.addView(body(
            "KernelSU does not expose a readable grant/deny history file to " +
            "other apps, so no history is shown here rather than inventing one.",
            textDim))
        content.addView(hist)
    }

    private fun pageModules() {
        val c = card()
        c.addView(title("MODULES"))
        c.addView(body(
            "Read from /data/adb/modules/*/module.prop via root shell. " +
            "Enable / disable / remove use the documented ksud CLI. " +
            "Changes usually apply after reboot.", textDim))
        c.addView(actionButton("↻  Load modules (root)", true) { loadModules() })
        c.addView(actionButton("＋  Install module ZIP…") { pickModuleZip() })
        content.addView(c)

        if (modulesError.isNotBlank()) {
            val e = card()
            e.addView(body(modulesError, red))
            content.addView(e)
        }

        val mods = modules
        if (mods != null) {
            if (mods.isEmpty()) {
                val e = card()
                e.addView(body("No modules installed in /data/adb/modules.", textDim))
                content.addView(e)
            }
            for (m in mods) {
                val mc = card()
                val state = when {
                    m.removeMarked -> "REMOVE ON REBOOT" to red
                    m.disabled -> "DISABLED" to amber
                    else -> "ENABLED" to green
                }
                mc.addView(title(m.name, 16f))
                mc.addView(row("ID", m.id))
                mc.addView(row("Version", m.version))
                mc.addView(row("Author", m.author))
                mc.addView(row("State", state.first, state.second))
                if (m.updatePending) mc.addView(row("Update", "Pending reboot", amber))
                if (m.description.isNotBlank())
                    mc.addView(body("\n${m.description}", textDim, 13f))

                val btnRow = LinearLayout(this)
                btnRow.orientation = LinearLayout.HORIZONTAL
                if (m.removeMarked) {
                    btnRow.addView(smallButton("Restore") {
                        confirm("Restore module",
                            "Undo removal mark for '${m.id}'?", "Restore") {
                            ksudCmd("module restore ${m.id}", "Restore ${m.id}")
                        }
                    })
                } else if (m.disabled) {
                    btnRow.addView(smallButton("Enable", green) {
                        ksudCmd("module enable ${m.id}", "Enable ${m.id}")
                    })
                } else {
                    btnRow.addView(smallButton("Disable", amber) {
                        confirm("Disable module",
                            "Disable '${m.id}'? It stops loading after reboot.",
                            "Disable") {
                            ksudCmd("module disable ${m.id}", "Disable ${m.id}")
                        }
                    })
                }
                if (!m.removeMarked) {
                    btnRow.addView(smallButton("Remove", red) {
                        confirm("Remove module",
                            "Mark '${m.id}' for removal on next reboot?\n\n" +
                            "Only do this if you are sure — a bad removal can " +
                            "break things the module was providing.", "Remove") {
                            ksudCmd("module uninstall ${m.id}", "Remove ${m.id}")
                        }
                    })
                }
                mc.addView(btnRow)
                content.addView(mc)
            }
        }

        if (lastLog.isNotBlank()) {
            val log = card()
            log.addView(title("LAST KSUD LOG", 15f))
            log.addView(body(lastLog, textDim, 12.5f))
            content.addView(log)
        }
    }

    private fun pageKernel() {
        val c = card()
        c.addView(title("KERNEL INFORMATION"))
        c.addView(row("Kernel release", kernelRelease.ifBlank { "Unknown" }))
        c.addView(row("Architecture", Build.SUPPORTED_ABIS.joinToString(", ")))
        c.addView(row("SELinux", selinux.ifBlank { "Unknown" },
            if (selinux == "Enforcing") green else amber))
        val (rootTxt, rootCol) = yesNo(rootGranted)
        c.addView(row("Root access", rootTxt, rootCol))
        val (ksuTxt, ksuCol) = yesNo(ksuDirExists)
        c.addView(row("KernelSU present", ksuTxt, ksuCol))
        c.addView(row("KernelSU version", ksudVersion.ifBlank { "Unknown" }))
        if (kernelVersionFull.isNotBlank()) {
            c.addView(body("\n/proc/version:\n$kernelVersionFull", textDim, 12.5f))
        }
        c.addView(actionButton("↻  Refresh", true) { refreshStatus(true) })
        content.addView(c)

        val compat = card()
        compat.addView(title("COMPATIBILITY", 15f))
        compat.addView(body(
            "KernelSU needs a supported kernel: GKI kernels (Android 12+, " +
            "kernel 5.10+) can use the official GKI / LKM builds; older or " +
            "non-GKI kernels need KernelSU integrated into the kernel source " +
            "by the device maintainer.\n\n" +
            "Your kernel release above decides which path applies. This app " +
            "cannot root an unsupported device and will never claim to.",
            textDim))
        content.addView(compat)
    }

    private fun pageInstall() {
        val c = card()
        c.addView(title("INSTALLATION CENTER"))
        val (ksuTxt, ksuCol) = yesNo(ksuDirExists)
        c.addView(row("KernelSU detected on this device", ksuTxt, ksuCol))
        c.addView(row("Device", "${Build.MANUFACTURER} ${Build.MODEL}"))
        c.addView(row("Kernel", kernelRelease.ifBlank { "Unknown" }))
        c.addView(actionButton("Official KernelSU documentation", true) {
            startActivity(Intent(Intent.ACTION_VIEW,
                Uri.parse("https://github.com/tiann/KernelSU")))
        })
        content.addView(c)

        val guide = card()
        guide.addView(title("HOW INSTALLATION WORKS", 15f))
        guide.addView(body(
            "1. Check compatibility first: GKI device (Android 12+, kernel " +
            "5.10+) or a kernel with KernelSU already integrated.\n\n" +
            "2. Boot image patching: the official KernelSU Manager patches " +
            "your stock boot / init_boot image with the KernelSU LKM, " +
            "producing a new image file. Patching only creates a file — " +
            "nothing is flashed automatically.\n\n" +
            "3. Flashing the patched image is done by you, usually with " +
            "fastboot, with an unlocked bootloader. Unlocking wipes data " +
            "on most devices.\n\n" +
            "4. After boot, open the official Manager and confirm root, " +
            "then grant apps in its Superuser tab.\n\n" +
            "This app never patches or flashes boot images silently — " +
            "that step stays manual and visible.", textDim))
        content.addView(guide)

        val rec = card()
        rec.addView(title("RECOVERY / BOOTLOOP", 15f, gold))
        rec.addView(body(
            "• Bad module: KernelSU has a safe mode — press Volume Down " +
            "repeatedly during boot to disable all modules.\n" +
            "• Keep your stock boot / init_boot image backed up so you can " +
            "flash it back with fastboot.\n" +
            "• Temporary (jailbreak / LKM) root vanishes on reboot — " +
            "re-load it the same way you did before; your data is untouched.\n" +
            "• Unsupported device: if there is no GKI kernel and no " +
            "maintainer build, KernelSU cannot be installed by any app.",
            textDim))
        content.addView(rec)
    }

    private fun pageSettings() {
        val c = card()
        c.addView(title("SETTINGS"))

        val notifRow = LinearLayout(this)
        notifRow.orientation = LinearLayout.HORIZONTAL
        notifRow.gravity = Gravity.CENTER_VERTICAL
        val notifLabel = body("Status notifications", textMain)
        notifLabel.layoutParams =
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        val notifSwitch = Switch(this)
        notifSwitch.isChecked = prefs.getBoolean("notifications", true)
        notifSwitch.setOnCheckedChangeListener { _, v ->
            prefs.edit().putBoolean("notifications", v).apply()
            Toast.makeText(this,
                if (v) "Notifications on" else "Notifications off",
                Toast.LENGTH_SHORT).show()
        }
        notifRow.addView(notifLabel); notifRow.addView(notifSwitch)
        c.addView(notifRow)

        val warnRow = LinearLayout(this)
        warnRow.orientation = LinearLayout.HORIZONTAL
        warnRow.gravity = Gravity.CENTER_VERTICAL
        val warnLabel = body("Warn before module install", textMain)
        warnLabel.layoutParams =
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        val warnSwitch = Switch(this)
        warnSwitch.isChecked = prefs.getBoolean("install_warning", true)
        warnSwitch.setOnCheckedChangeListener { _, v ->
            prefs.edit().putBoolean("install_warning", v).apply()
        }
        warnRow.addView(warnLabel); warnRow.addView(warnSwitch)
        c.addView(warnRow)

        c.addView(actionButton("↻  Refresh root status", true) { refreshStatus(true) })
        content.addView(c)

        val about = card()
        about.addView(title("ABOUT", 15f))
        about.addView(body(
            "XENO KERNELSU MANAGER — ULTIMATE EDITION\n" +
            "Version 1.0 (versionCode 1)\n" +
            "Package: com.xeno.kernelsu.manager\n" +
            "Brand: XENO Technology\n\n" +
            "A real root-management companion for KernelSU devices. It " +
            "detects KernelSU, tests root with su, lists and manages " +
            "modules through the documented ksud CLI, and reads the " +
            "superuser allowlist. Grant changes and boot patching stay " +
            "with the official KernelSU Manager — nothing is faked, " +
            "hidden, or flashed silently.\n\n" +
            "KernelSU is an open-source project by tiann:\n" +
            "https://github.com/tiann/KernelSU", textDim))
        content.addView(about)
    }

    // ---------- module ZIP install ----------
    private fun pickModuleZip() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.type = "application/zip"
        i.addCategory(Intent.CATEGORY_OPENABLE)
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(i, 1001)
        } catch (_: Exception) {
            Toast.makeText(this, "No file picker available", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 1001 || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        var name = "module.zip"
        try {
            contentResolver.query(uri, null, null, null, null)?.use { cur ->
                val idx = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cur.moveToFirst()) name = cur.getString(idx) ?: name
            }
        } catch (_: Exception) {}

        val warn = prefs.getBoolean("install_warning", true)
        val message =
            "Install module ZIP:\n$name\n\n" +
            "⚠ Modules run with full root at boot. Only install modules " +
            "from sources you trust — a malicious or incompatible module " +
            "can bootloop your phone.\n\n" +
            "Installation runs: ksud module install <zip>\n" +
            "A reboot is usually required afterwards."
        if (warn) {
            confirm("Install module?", message, "Install") { installZip(uri, name) }
        } else {
            installZip(uri, name)
        }
    }

    private fun installZip(uri: Uri, name: String) {
        statusLine.text = "Installing $name…"
        async({
            val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
            val dest = File(cacheDir, safeName)
            try {
                contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(dest).use { out -> input.copyTo(out) }
                }
            } catch (e: Exception) {
                lastLog = "Could not copy ZIP: ${e.message}"
                return@async
            }
            val ksud = ksudPath.ifBlank { "/data/adb/ksu/bin/ksud" }
            // ksud runs as root; give it a world-readable path copy.
            val r = shell(
                "cp '${dest.absolutePath}' /data/local/tmp/xeno_module.zip && " +
                "chmod 644 /data/local/tmp/xeno_module.zip && " +
                "$ksud module install /data/local/tmp/xeno_module.zip 2>&1; " +
                "echo XENO_EXIT=\$?",
                true, 300)
            lastLog = "$ ksud module install $name\n${r.out.trim()}"
            dest.delete()
        }, {
            statusLine.text = statusSummary()
            loadModules()
            showLog("Module install log")
        })
    }

    // ---------- shell UI ----------
    private fun render() {
        content.removeAllViews()
        when (page) {
            "dashboard" -> pageDashboard()
            "superuser" -> pageSuperuser()
            "modules" -> pageModules()
            "kernel" -> pageKernel()
            "install" -> pageInstall()
            "settings" -> pageSettings()
        }
        val pages = listOf("dashboard", "superuser", "modules", "kernel", "install", "settings")
        navButtons.forEachIndexed { idx, b ->
            val active = pages[idx] == page
            b.setTextColor(if (active) Color.BLACK else neon)
            val d = GradientDrawable()
            d.cornerRadius = dp(10).toFloat()
            if (active) {
                d.colors = intArrayOf(neon, blue)
                d.orientation = GradientDrawable.Orientation.LEFT_RIGHT
            } else {
                d.setColor(Color.parseColor("#0A1220"))
                d.setStroke(dp(1), cardStroke)
            }
            b.background = d
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("xeno_kernelsu", MODE_PRIVATE)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(bg)

        // Header
        val header = LinearLayout(this)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        header.setPadding(dp(16), dp(14), dp(16), dp(8))
        val logo = ImageView(this)
        try {
            val resId = resources.getIdentifier("xeno_logo", "drawable", packageName)
            if (resId != 0) logo.setImageResource(resId)
        } catch (_: Exception) {}
        logo.layoutParams = LinearLayout.LayoutParams(dp(52), dp(52))
        header.addView(logo)
        val headerText = LinearLayout(this)
        headerText.orientation = LinearLayout.VERTICAL
        headerText.setPadding(dp(12), 0, 0, 0)
        val appTitle = title("XENO KERNELSU MANAGER", 18f)
        appTitle.setPadding(0, 0, 0, 0)
        headerText.addView(appTitle)
        headerText.addView(body("ULTIMATE EDITION • XENO Technology", gold, 12f))
        statusLine = body("Tap Refresh to test root access", textDim, 12.5f)
        headerText.addView(statusLine)
        header.addView(headerText)
        root.addView(header)

        // Content
        val scroll = ScrollView(this)
        scroll.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        content = LinearLayout(this)
        content.orientation = LinearLayout.VERTICAL
        content.setPadding(dp(16), dp(8), dp(16), dp(16))
        scroll.addView(content)
        root.addView(scroll)

        // Bottom nav
        val nav = LinearLayout(this)
        nav.orientation = LinearLayout.HORIZONTAL
        nav.setPadding(dp(8), dp(6), dp(8), dp(10))
        nav.setBackgroundColor(Color.parseColor("#050A14"))
        val tabs = listOf(
            "🏠 Home" to "dashboard",
            "👑 Super" to "superuser",
            "🧩 Modules" to "modules",
            "⚙ Kernel" to "kernel",
            "⬇ Install" to "install",
            "☰ More" to "settings"
        )
        for ((label, key) in tabs) {
            val b = Button(this)
            b.text = label; b.isAllCaps = false; b.textSize = 11.5f
            b.layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
                .apply { setMargins(dp(2), 0, dp(2), 0) }
            b.setOnClickListener {
                page = key
                render()
                if (key == "modules" && modules == null) loadModules()
                if (key == "superuser" && allowlistPackages == null) loadAllowlist()
            }
            navButtons.add(b)
            nav.addView(b)
        }
        root.addView(nav)

        setContentView(root)
        render()
        refreshStatus(false) // device facts only; root test is user-triggered
    }
}
