package id.vern.antigravity.executor

import android.content.Context
import android.system.Os
import id.vern.antigravity.install.BootstrapInstaller
import id.vern.antigravity.oauth.OAuthManager
import id.vern.antigravity.util.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.Collections
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

object EngineExecutor {

    const val ACP_UNAVAILABLE = -42

    @Volatile
    private var isEnvironmentHealed = false

    @Volatile
    private var isGitPermissionsSet = false

    fun invalidateEnvironment() {
        isEnvironmentHealed = false
        isGitPermissionsSet = false
    }

    suspend fun executeCommand(
        context: Context,
        command: String,
        workingDir: File? = null,
        onOutputLine: (String, Boolean) -> Unit
    ): Int = executeCommandWithUpdates(context, command, workingDir) { line, isErr, isUpdate ->
        onOutputLine(line, isErr)
    }

    suspend fun executeCommandWithUpdates(
        context: Context,
        command: String,
        workingDir: File? = null,
        onOutput: (String, Boolean, Boolean) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        healEnvironment(context)

        val filesDir = context.filesDir
        val homeDir = File(filesDir, "home").apply { mkdirs() }
        val effectiveHomeDir = OAuthManager.activeCliHomeDir(context).apply { mkdirs() }
        val tmpDir = File(filesDir, "tmp").apply { mkdirs() }
        val targetCwd = if (workingDir != null && workingDir.exists() && workingDir.isDirectory) workingDir else homeDir
        val cliDataDir = OAuthManager.activeCliDataDir(context)

        val prefixBin = File(filesDir, "usr/bin")
        val runtimeBin = File(filesDir, "runtime/bin")
        val engineBin = File(filesDir, "engine/bin")
        val gitExecDir = File(filesDir, "usr/libexec/git-core")
        val validGitExec = if (gitExecDir.exists() && gitExecDir.isDirectory) gitExecDir else null
        val validGitTemplate = File(filesDir, "usr/share/git-core/templates").apply { mkdirs() }

        val pathEnv = buildString {
            if (prefixBin.exists()) append("${prefixBin.absolutePath}:")
            if (validGitExec != null) append("${validGitExec.absolutePath}:")
            if (engineBin.exists()) append("${engineBin.absolutePath}:")
            if (runtimeBin.exists()) append("${runtimeBin.absolutePath}:")
            append("/system/bin")
        }

        val bashFile = File(prefixBin, "bash")
        if (bashFile.exists() && !bashFile.canExecute()) {
            bashFile.setReadable(true, false)
            bashFile.setExecutable(true, false)
            try { Os.chmod(bashFile.absolutePath, 493) } catch (e: Exception) {}
        }
        val shFile = File(prefixBin, "sh")
        if (shFile.exists() && !shFile.canExecute()) {
            shFile.setReadable(true, false)
            shFile.setExecutable(true, false)
            try { Os.chmod(shFile.absolutePath, 493) } catch (e: Exception) {}
        }
        val gitFile = File(prefixBin, "git")
        if (gitFile.exists() && !gitFile.canExecute()) {
            gitFile.setReadable(true, false)
            gitFile.setExecutable(true, false)
            try { Os.chmod(gitFile.absolutePath, 493) } catch (e: Exception) {}
        }

        val bashBin = when {
            File(prefixBin, "bash").canExecute() -> File(prefixBin, "bash").absolutePath
            File(runtimeBin, "bash").canExecute() -> File(runtimeBin, "bash").absolutePath
            File(prefixBin, "sh").canExecute() -> File(prefixBin, "sh").absolutePath
            else -> "/system/bin/sh"
        }

        try {
            val pb = ProcessBuilder(bashBin, "-c", command)
            pb.directory(targetCwd)

            val env = pb.environment()
            env.remove("LD_PRELOAD")
            val prefixLib = File(filesDir, "usr/lib")
            val certFile = File(filesDir, "usr/etc/tls/cert.pem")
            env["PREFIX"] = File(filesDir, "usr").absolutePath
            env["HOME"] = effectiveHomeDir.absolutePath
            env["TMPDIR"] = tmpDir.absolutePath
            env["PWD"] = targetCwd.absolutePath
            env["GIT_CONFIG_NOSYSTEM"] = "1"
            env["GIT_ATTR_NOSYSTEM"] = "1"
            env["GIT_TERMINAL_PROMPT"] = "0"
            if (validGitExec != null) {
                env["GIT_EXEC_PATH"] = validGitExec.absolutePath
                if (!isGitPermissionsSet) {
                    validGitExec.listFiles()?.forEach { file ->
                        file.setReadable(true, false)
                        file.setExecutable(true, false)
                        try { Os.chmod(file.absolutePath, 493) } catch (e: Exception) {}
                    }
                    isGitPermissionsSet = true
                }
            }
            env["GIT_TEMPLATE_DIR"] = validGitTemplate.absolutePath
            env["PATH"] = pathEnv
            env["SHELL"] = bashBin
            env["TERM"] = "xterm-256color"
            env["LANG"] = "en_US.UTF-8"
            val ldPaths = mutableListOf(prefixLib.absolutePath, "/system/lib64")
            env["LD_LIBRARY_PATH"] = ldPaths.joinToString(":")
            env["SSL_CERT_FILE"] = certFile.absolutePath
            env["CURL_CA_BUNDLE"] = certFile.absolutePath
            env["GIT_SSL_CAINFO"] = certFile.absolutePath
            env["OPENSSL_CONF"] = File(filesDir, "usr/etc/tls/openssl.cnf").absolutePath
            env["GODEBUG"] = "netdns=cgo"
            env["AGY_APPLICATION_ID"] = context.packageName
            env["APPLICATION_ID"] = context.packageName
            env["ANTIGRAVITY_APP_DATA_DIR"] = OAuthManager.activeCliDataDir(context).apply { mkdirs() }.absolutePath

            val process = pb.start()

            val stdoutThread = Thread {
                streamOutput(process.inputStream, false, onOutput)
            }

            val stderrThread = Thread {
                streamOutput(process.errorStream, true, onOutput)
            }

            stdoutThread.start()
            stderrThread.start()

            val exitCode = try {
                process.waitFor()
            } finally {
                try { process.outputStream.close() } catch (e: Exception) {}
            }
            stdoutThread.join(1000)
            stderrThread.join(1000)
            exitCode
        } catch (e: Exception) {
            onOutput("Execution error: ${e.message}", true, false)
            -1
        }
    }

    private fun streamOutput(
        inputStream: java.io.InputStream,
        isError: Boolean,
        onOutput: (String, Boolean, Boolean) -> Unit
    ) {
        try {
            val reader = BufferedReader(InputStreamReader(inputStream, Charsets.UTF_8), 8192)
            val buffer = StringBuilder()
            var ch: Int
            while (reader.read().also { ch = it } != -1) {
                val c = ch.toChar()
                if (c == '\r') {
                    if (reader.ready()) {
                        reader.mark(1)
                        val next = reader.read()
                        if (next == '\n'.code) {
                            val line = buffer.toString()
                            buffer.clear()
                            onOutput(line, isError, false)
                            continue
                        } else if (next != -1) {
                            reader.reset()
                        }
                    }
                    val line = buffer.toString()
                    buffer.clear()
                    if (line.isNotEmpty()) {
                        onOutput(line, isError, true)
                    }
                } else if (c == '\n') {
                    val line = buffer.toString()
                    buffer.clear()
                    onOutput(line, isError, false)
                } else {
                    buffer.append(c)
                }
            }
            if (buffer.isNotEmpty()) {
                onOutput(buffer.toString(), isError, false)
            }
        } catch (e: Exception) {}
    }

    /**
     * Menjalankan binary `agy` resmi. Bila [isLogin] true, proses dicatat di slot
     * login khusus ([activeLoginProcess]) supaya tidak direbut/dimatikan oleh
     * turn agent atau query model yang memakai slot biasa.
     */
    suspend fun executeAgy(
        context: Context,
        args: List<String>,
        workingDir: File? = null,
        appDataDirOverride: File? = null,
        cliHomeDirOverride: File? = null,
        isLogin: Boolean = false,
        onOutputLine: (String, Boolean) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        val filesDir = context.filesDir
        val prefixDir = File(filesDir, "usr")
        val engineDir = File(filesDir, "engine")
        val agyBin = listOf(
            File(engineDir, "bin/agy"),
            File(filesDir, "tmp/engine/bin/agy"),
            File(filesDir, "runtime/bin/agy")
        ).firstOrNull { it.exists() && it.isFile } ?: File(engineDir, "bin/agy")
        val ldBin = listOf(
            File(engineDir, "glibc/lib/ld-linux-aarch64.so.1"),
            File(filesDir, "runtime/lib/ld-linux-aarch64.so.1"),
            File(filesDir, "tmp/engine/glibc/lib/ld-linux-aarch64.so.1")
        ).firstOrNull { it.exists() && it.isFile } ?: File(engineDir, "glibc/lib/ld-linux-aarch64.so.1")
        val libDir = listOf(
            File(engineDir, "glibc/lib"),
            File(filesDir, "runtime/lib"),
            File(filesDir, "tmp/engine/glibc/lib")
        ).firstOrNull { it.exists() && it.isDirectory } ?: File(engineDir, "glibc/lib")
        val prefixLib = File(prefixDir, "lib")
        val homeDir = File(filesDir, "home").apply { mkdirs() }
        val tmpDir = File(filesDir, "tmp").apply { mkdirs() }
        val certFile = File(prefixDir, "etc/tls/cert.pem")
        val targetCwd = if (workingDir != null && workingDir.exists() && workingDir.isDirectory) workingDir else homeDir
        val cliDataDir = appDataDirOverride ?: OAuthManager.activeCliDataDir(context)
        val effectiveHomeDir = (cliHomeDirOverride ?: OAuthManager.activeCliHomeDir(context)).apply { mkdirs() }

        // DIAGNOSIS LOGIN 2026-12-02: rekam info peluncuran (tanpa token) supaya
        // kegagalan login bisa ditelusuri dari log — binary mana, path data, HOME.
        if (isLogin) {
            lastLoginLaunchInfo = "ldBin=${ldBin.absolutePath} ada=${ldBin.exists()} | " +
                "agyBin=${agyBin.absolutePath} ada=${agyBin.exists()} | " +
                "APP_DATA_DIR=${cliDataDir.absolutePath} | HOME=${effectiveHomeDir.absolutePath}"
        }

        try {
            BootstrapInstaller.ensurePermissions(context)
            ensureCliHomeConfig(filesDir, homeDir, effectiveHomeDir, cliDataDir)
            id.vern.antigravity.service.PermissionConfigService.syncSettingsJsonFiles(context)
        } catch (e: Exception) {}

        if (!coroutineContext.isActive) {
            return@withContext -1
        }

        if (ldBin.exists() && agyBin.exists()) {
            return@withContext try {
                val libraryPaths = listOf(libDir.absolutePath, prefixLib.absolutePath)
                    .filter { File(it).exists() }
                    .joinToString(":")

                val cmdList = mutableListOf(
                    ldBin.absolutePath,
                    "--library-path",
                    libraryPaths,
                    agyBin.absolutePath
                ).apply { addAll(args) }

                val pb = ProcessBuilder(cmdList)
                pb.directory(targetCwd)

                val gitExecDir = File(prefixDir, "libexec/git-core")
                val validGitExec = if (gitExecDir.exists() && gitExecDir.isDirectory) gitExecDir else null
                if (validGitExec != null && !isGitPermissionsSet) {
                    validGitExec.listFiles()?.forEach { file ->
                        file.setReadable(true, false)
                        file.setExecutable(true, false)
                        try { Os.chmod(file.absolutePath, 493) } catch (e: Exception) {}
                    }
                    isGitPermissionsSet = true
                }
                val validGitTemplate = File(prefixDir, "share/git-core/templates").apply { mkdirs() }

                val env = pb.environment()
                env.remove("LD_PRELOAD")
                env["PREFIX"] = prefixDir.absolutePath
                env["HOME"] = effectiveHomeDir.absolutePath
                env["TMPDIR"] = tmpDir.absolutePath
                env["PWD"] = targetCwd.absolutePath
                env["GIT_CONFIG_NOSYSTEM"] = "1"
                env["GIT_ATTR_NOSYSTEM"] = "1"
                env["GIT_TERMINAL_PROMPT"] = "0"
                if (validGitExec != null) env["GIT_EXEC_PATH"] = validGitExec.absolutePath
                env["GIT_TEMPLATE_DIR"] = validGitTemplate.absolutePath
                env["TERM"] = "xterm-256color"
                env["LANG"] = "en_US.UTF-8"
                val extraGitPath = if (validGitExec != null) ":${validGitExec.absolutePath}" else ""
                // Saat login (`agy acp --login`), `oauthMethod.StartInteractive` memanggil
                // `go OpenBrowser(url)` jika SSH_CLIENT/SSH_TTY/SSH_CONNECTION kosong.
                // Di Android, usr/bin memiliki symlink `xdg-open -> termux-open`, sehingga
                // `exec.LookPath("xdg-open")` memanggil `syscall.faccessat2` (#439) yang
                // diblokir seccomp Android (SIGSYS -> exit 2). Set SSH_CONNECTION=1 agar
                // CLI melewati `OpenBrowser` (URL tetap dicetak ke stdout dan dibuka
                // lewat UI dialog), serta kecualikan usr/bin dari PATH saat login.
                env["PATH"] = if (isLogin) {
                    "${File(engineDir, "bin").absolutePath}:/system/bin"
                } else {
                    "${File(prefixDir, "bin").absolutePath}:${File(engineDir, "bin").absolutePath}$extraGitPath:/system/bin"
                }
                if (isLogin) {
                    env["SSH_CONNECTION"] = "1"
                }
                val ldPaths = mutableListOf(prefixLib.absolutePath, "/system/lib64")
                env["LD_LIBRARY_PATH"] = ldPaths.joinToString(":")
                if (certFile.exists()) {
                    env["SSL_CERT_FILE"] = certFile.absolutePath
                    env["CURL_CA_BUNDLE"] = certFile.absolutePath
                }
                env["GODEBUG"] = "netdns=cgo"
                env["AGY_APPLICATION_ID"] = context.packageName
                env["APPLICATION_ID"] = context.packageName
                env["ANTIGRAVITY_APP_DATA_DIR"] = cliDataDir.apply { mkdirs() }.absolutePath

                if (isLogin) lastLoginLaunchInfo += " | SSH_CONNECTION=1 | GODEBUG=netdns=cgo | cmd=${cmdList.joinToString(" ")}"
                streamProcess(pb, onOutputLine, isLogin)
            } catch (e: Exception) {
                onOutputLine("Direct engine execution failed: ${e.message}", true)
                -1
            }
        }

        val usrBinAgy = File(prefixDir, "bin/agy")
        if (usrBinAgy.exists()) {
            return@withContext try {
                val shellBin = when {
                    File(prefixDir, "bin/bash").canExecute() -> File(prefixDir, "bin/bash").absolutePath
                    File(prefixDir, "bin/sh").canExecute() -> File(prefixDir, "bin/sh").absolutePath
                    else -> "/system/bin/sh"
                }
                val cmdList = mutableListOf(shellBin, usrBinAgy.absolutePath).apply { addAll(args) }
                val pb = ProcessBuilder(cmdList)
                pb.directory(targetCwd)
                val gitExecDir = File(prefixDir, "libexec/git-core")
                val validGitExec = if (gitExecDir.exists() && gitExecDir.isDirectory) gitExecDir else null
                if (validGitExec != null && !isGitPermissionsSet) {
                    validGitExec.listFiles()?.forEach { file ->
                        file.setReadable(true, false)
                        file.setExecutable(true, false)
                        try { Os.chmod(file.absolutePath, 493) } catch (e: Exception) {}
                    }
                    isGitPermissionsSet = true
                }
                val validGitTemplate = File(prefixDir, "share/git-core/templates").apply { mkdirs() }
                val env = pb.environment()
                env.remove("LD_PRELOAD")
                env["PREFIX"] = prefixDir.absolutePath
                env["HOME"] = effectiveHomeDir.absolutePath
                env["TMPDIR"] = tmpDir.absolutePath
                env["PWD"] = targetCwd.absolutePath
                env["GIT_CONFIG_NOSYSTEM"] = "1"
                env["GIT_ATTR_NOSYSTEM"] = "1"
                env["GIT_TERMINAL_PROMPT"] = "0"
                if (validGitExec != null) env["GIT_EXEC_PATH"] = validGitExec.absolutePath
                env["GIT_TEMPLATE_DIR"] = validGitTemplate.absolutePath
                val extraGitPath = if (validGitExec != null) ":${validGitExec.absolutePath}" else ""
                env["PATH"] = if (isLogin) {
                    "${File(engineDir, "bin").absolutePath}:/system/bin"
                } else {
                    "${File(prefixDir, "bin").absolutePath}:${File(engineDir, "bin").absolutePath}$extraGitPath:/system/bin"
                }
                if (isLogin) {
                    env["SSH_CONNECTION"] = "1"
                }
                env["TERM"] = "xterm-256color"
                env["LANG"] = "en_US.UTF-8"
                env["LD_LIBRARY_PATH"] = "${prefixLib.absolutePath}:/system/lib64"
                if (certFile.exists()) {
                    env["SSL_CERT_FILE"] = certFile.absolutePath
                    env["CURL_CA_BUNDLE"] = certFile.absolutePath
                }
                env["GODEBUG"] = "netdns=cgo"
                env["AGY_APPLICATION_ID"] = context.packageName
                env["APPLICATION_ID"] = context.packageName
                env["ANTIGRAVITY_APP_DATA_DIR"] = cliDataDir.apply { mkdirs() }.absolutePath
                if (isLogin) lastLoginLaunchInfo += " | SSH_CONNECTION=1 | GODEBUG=netdns=cgo | cmd=${cmdList.joinToString(" ")}"
                streamProcess(pb, onOutputLine, isLogin)
            } catch (e: Exception) {
                onOutputLine("Engine wrapper execution failed: ${e.message}", true)
                -1
            }
        }

        if (isLogin) lastLoginLaunchInfo += " | binary tidak ditemukan"
        onOutputLine("Antigravity engine binaries not found. Please install via setup wizard.", true)
        -1
    }

    @Volatile
    private var activeAgyProcess: Process? = null

    /**
     * FORK (perbaikan login 2026-12-02): slot proses KHUSUS untuk login CLI
     * (`agy acp --login`), TERPISAH dari slot turn agent / query model.
     *
     * Sebelumnya satu slot global `activeAgyProcess` dipakai bersama: query model
     * atau turn agent yang jalan bersamaan dengan login akan merebut slot itu,
     * lalu mengosongkannya saat selesai — handle proses login hilang dan
     * `writeToAgyStdin` gagal walau proses login sebenarnya masih hidup.
     * Lebih parah: `runCliQuery` memanggil `stopAgyProcess()` saat timeout, yang
     * akan mematikan paksa proses login bila slot sedang menunjuk ke sana.
     * Dengan slot terpisah, `stopAgyProcess()` (turn agent / terminal / query)
     * tidak pernah menyentuh proses login.
     */
    @Volatile
    private var activeLoginProcess: Process? = null

    /** Exit code proses login terakhir yang selesai (null bila belum pernah selesai). */
    @Volatile
    private var lastLoginExitCode: Int? = null

    /** Ekor stderr proses login terakhir (untuk diagnosis, mis. "login cancelled"). */
    @Volatile
    private var lastLoginStderrTail: String = ""

    /**
     * Ekor stdout proses login terakhir.
     * DIAGNOSIS 2026-12-02: CLI `agy acp --login` menulis SEMUA pesannya ke STDOUT
     * (stderr selalu kosong) — tanpa ekor stdout, penyebab kegagalan tidak pernah terlihat.
     */
    @Volatile
    private var lastLoginStdoutTail: String = ""

    private val loginStderrLines = Collections.synchronizedList(mutableListOf<String>())

    private val loginStdoutLines = Collections.synchronizedList(mutableListOf<String>())

    /** True bila proses login sempat menulis output apa pun. False = mati tanpa output (kemungkinan gagal startup). */
    @Volatile
    private var lastLoginHadOutput: Boolean = false

    /** Info peluncuran login terakhir (command, keberadaan binary, path env) — untuk diagnosis, tanpa token. */
    @Volatile
    private var lastLoginLaunchInfo: String = ""

    /** Info diagnosis proses login terakhir yang selesai. */
    data class LoginExitInfo(
        val exitCode: Int?,
        val stdoutTail: String,
        val stderrTail: String,
        val hadOutput: Boolean,
        val launchInfo: String
    )

    fun isAgyRunning(): Boolean = activeAgyProcess != null

    /** Proses login CLI (`agy acp --login`) masih hidup? */
    fun isLoginProcessRunning(): Boolean {
        return try {
            activeLoginProcess?.isAlive == true
        } catch (e: Exception) {
            false
        }
    }

    /** Info diagnosis proses login terakhir yang selesai (exit code + ekor stdout/stderr + info peluncuran). */
    fun getLoginExitInfo(): LoginExitInfo = LoginExitInfo(
        exitCode = lastLoginExitCode,
        stdoutTail = lastLoginStdoutTail,
        stderrTail = lastLoginStderrTail,
        hadOutput = lastLoginHadOutput,
        launchInfo = lastLoginLaunchInfo
    )

    private val authUrlPattern = Regex("https://accounts\\.google\\.com/o/oauth2/auth\\S*")

    /**
     * Sanitasi satu baris output login untuk ditampilkan di dialog/log:
     * URL auth diganti marker (URL lengkap tidak pernah ditampilkan), potong maks ~120 karakter.
     */
    private fun sanitizeLoginLine(line: String): String {
        val redacted = authUrlPattern.replace(line, "[URL login]")
        return if (redacted.length > 120) redacted.take(120) + "…" else redacted
    }

    fun stopAgyProcess() {
        try {
            activeAgyProcess?.destroyForcibly()
        } catch (e: Exception) {}
        activeAgyProcess = null
    }

    fun writeToAgyStdin(input: String): Boolean {
        val p = activeAgyProcess ?: return false
        return try {
            p.outputStream.write((input.trim() + "\n").toByteArray(Charsets.UTF_8))
            p.outputStream.flush()
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Matikan paksa proses login CLI (hanya dipakai saat pengguna membatalkan login). */
    fun stopLoginProcess() {
        try {
            activeLoginProcess?.destroyForcibly()
        } catch (e: Exception) {}
        activeLoginProcess = null
    }

    /** Tulis ke stdin proses LOGIN (bukan turn agent). False bila proses login tidak hidup. */
    fun writeToLoginStdin(input: String): Boolean {
        val p = activeLoginProcess ?: return false
        return try {
            if (!p.isAlive) return false
            p.outputStream.write((input.trim() + "\n").toByteArray(Charsets.UTF_8))
            p.outputStream.flush()
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun streamProcess(
        pb: ProcessBuilder,
        onOutputLine: (String, Boolean) -> Unit,
        isLogin: Boolean = false
    ): Int {
        if (isLogin) {
            try {
                activeLoginProcess?.destroyForcibly()
            } catch (_: Exception) {}
        }
        val process = try {
            pb.start()
        } catch (e: Exception) {
            onOutputLine("Failed to launch process: ${e.message}", true)
            return -1
        }
        if (isLogin) {
            activeLoginProcess = process
            lastLoginExitCode = null
            lastLoginStderrTail = ""
            lastLoginStdoutTail = ""
            lastLoginHadOutput = false
            loginStderrLines.clear()
            loginStdoutLines.clear()
        } else {
            activeAgyProcess = process
        }

        try {
            val stdoutThread = Thread {
                try {
                    BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            line?.let {
                                if (isLogin) {
                                    // CLI menulis semua pesannya ke stdout: simpan 5 baris
                                    // non-kosong terakhir (sudah disanitasi) untuk diagnosis.
                                    val clean = sanitizeLoginLine(it)
                                    if (clean.isNotBlank()) {
                                        loginStdoutLines.add(clean)
                                        if (loginStdoutLines.size > 5) loginStdoutLines.removeAt(0)
                                    }
                                }
                                onOutputLine(it, false)
                            }
                        }
                    }
                } catch (e: Exception) {}
            }

            val stderrThread = Thread {
                try {
                    BufferedReader(InputStreamReader(process.errorStream, Charsets.UTF_8)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            line?.let {
                                if (isLogin) {
                                    val clean = sanitizeLoginLine(it)
                                    if (clean.isNotBlank()) {
                                        loginStderrLines.add(clean)
                                        if (loginStderrLines.size > 8) loginStderrLines.removeAt(0)
                                    }
                                }
                                onOutputLine(it, true)
                            }
                        }
                    }
                } catch (e: Exception) {}
            }

            stdoutThread.start()
            stderrThread.start()

            val exitCode = try {
                process.waitFor()
            } catch (e: Exception) {
                -1
            } finally {
                try { process.outputStream.close() } catch (e: Exception) {}
            }

            try { stdoutThread.join(1000) } catch (e: Exception) {}
            try { stderrThread.join(1000) } catch (e: Exception) {}
            if (isLogin) {
                lastLoginExitCode = exitCode
                lastLoginStdoutTail = loginStdoutLines.takeLast(5).joinToString(" | ")
                lastLoginStderrTail = loginStderrLines.takeLast(3).joinToString(" | ")
                lastLoginHadOutput = loginStdoutLines.isNotEmpty() || loginStderrLines.isNotEmpty()
            }
            return exitCode
        } finally {
            // Hanya slot milik pemanggilan ini yang dikosongkan — proses login dan
            // proses turn agent tidak boleh saling menghapus handle satu sama lain.
            if (isLogin) {
                if (activeLoginProcess === process) activeLoginProcess = null
            } else {
                if (activeAgyProcess === process) activeAgyProcess = null
            }
        }
    }

    private fun resolveAcpModelCandidates(
        requestedModelId: String,
        thinkingEffort: String?,
        sessionResult: JSONObject?
    ): List<String> {
        val raw = requestedModelId.trim()
        if (raw.isEmpty()) return emptyList()

        val effortLower = thinkingEffort?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "high"
        val strippedTiered = raw
            .replace(Regex("[-_]tiered(?=[-_]|$)", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*\\([^)]*\\)", RegexOption.IGNORE_CASE), "")
            .trim()
            .lowercase()
            .replace(" ", "-")
        val baseWithoutEffort = strippedTiered.replace(
            Regex("[-_](?:thinking|high|medium|low|xhigh|max)$", RegexOption.IGNORE_CASE),
            ""
        )

        val availableIds = mutableListOf<String>()
        val availArr = sessionResult?.optJSONObject("models")?.optJSONArray("availableModels")
        if (availArr != null) {
            for (i in 0 until availArr.length()) {
                val id = availArr.optJSONObject(i)?.optString("modelId")?.trim().orEmpty()
                if (id.isNotEmpty()) availableIds.add(id)
            }
        }

        val candidates = linkedSetOf<String>()
        if (availableIds.isNotEmpty()) {
            // 1. Exact match in availableModels
            availableIds.firstOrNull { it.equals(raw, ignoreCase = true) }?.let { candidates.add(it) }
            availableIds.firstOrNull { it.equals(strippedTiered, ignoreCase = true) }?.let { candidates.add(it) }
            // 2. Base + requested effort
            availableIds.firstOrNull { it.equals("$baseWithoutEffort-$effortLower", ignoreCase = true) }?.let { candidates.add(it) }
            // 3. Base + common efforts
            for (eff in listOf("high", "medium", "low", "xhigh")) {
                availableIds.firstOrNull { it.equals("$baseWithoutEffort-$eff", ignoreCase = true) }?.let { candidates.add(it) }
            }
            // 4. Prefix / family match (e.g. gemini-4-hydrogen-sonar -> gemini-4-hydrogen-high)
            val familyPrefix = baseWithoutEffort.split("-").take(3).joinToString("-")
            if (familyPrefix.isNotEmpty()) {
                availableIds.firstOrNull { it.equals("$familyPrefix-$effortLower", ignoreCase = true) }?.let { candidates.add(it) }
                availableIds.firstOrNull { it.startsWith("$familyPrefix-", ignoreCase = true) }?.let { candidates.add(it) }
            }
        }

        // Also add direct candidates when session/resume doesn't return availableModels list
        if (strippedTiered != raw.lowercase()) {
            candidates.add("$baseWithoutEffort-$effortLower")
        }
        candidates.add(raw)
        candidates.add("$baseWithoutEffort-$effortLower")
        candidates.add("$baseWithoutEffort-high")
        candidates.add("$baseWithoutEffort-medium")
        candidates.add(baseWithoutEffort)

        return candidates.filter { it.isNotBlank() }
    }

    suspend fun executeAgyAcpTurn(
        context: Context,
        prompt: String,
        cliModelId: String? = null,
        thinkingEffort: String? = null,
        sessionToResume: String? = null,
        allowNewSessionFallback: Boolean = true,
        workingDir: File? = null,
        onOutputLine: (String, Boolean) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        healEnvironment(context)

        val filesDir = context.filesDir
        val homeDir = File(filesDir, "home").apply { mkdirs() }
        val effectiveHomeDir = OAuthManager.activeCliHomeDir(context).apply { mkdirs() }
        val tmpDir = File(filesDir, "tmp").apply { mkdirs() }
        val targetCwd = if (workingDir != null && workingDir.exists() && workingDir.isDirectory) workingDir else homeDir
        val cliDataDir = OAuthManager.activeCliDataDir(context)

        val engineDir = File(filesDir, "engine")
        val prefixDir = File(filesDir, "usr")
        val prefixLib = File(prefixDir, "lib")
        val agyBin = listOf(
            File(engineDir, "bin/agy"),
            File(filesDir, "tmp/engine/bin/agy"),
            File(filesDir, "runtime/bin/agy")
        ).firstOrNull { it.exists() && it.isFile } ?: File(engineDir, "bin/agy")
        val ldBin = listOf(
            File(engineDir, "glibc/lib/ld-linux-aarch64.so.1"),
            File(filesDir, "runtime/lib/ld-linux-aarch64.so.1"),
            File(filesDir, "tmp/engine/glibc/lib/ld-linux-aarch64.so.1")
        ).firstOrNull { it.exists() && it.isFile } ?: File(engineDir, "glibc/lib/ld-linux-aarch64.so.1")
        val certFile = File(prefixDir, "etc/tls/cert.pem")
        val opensslConf = File(prefixDir, "etc/tls/openssl.cnf")
        val usrBinAgy = File(prefixDir, "bin/agy")

        val canRunDirect = ldBin.exists() && agyBin.exists()
        if (!canRunDirect && !usrBinAgy.exists()) {
            return@withContext ACP_UNAVAILABLE
        }

        try {
            BootstrapInstaller.ensurePermissions(context)
            ensureCliHomeConfig(filesDir, homeDir, effectiveHomeDir, cliDataDir)
            id.vern.antigravity.service.PermissionConfigService.syncSettingsJsonFiles(context)
        } catch (_: Exception) {}

        val libraryPaths = listOf(
            File(filesDir, "runtime/lib").absolutePath,
            File(engineDir, "glibc/lib").absolutePath,
            File(filesDir, "tmp/engine/glibc/lib").absolutePath,
            prefixLib.absolutePath
        ).filter { File(it).exists() }.distinct().joinToString(":")

        val cmdList = if (canRunDirect) {
            mutableListOf(
                ldBin.absolutePath,
                "--library-path",
                libraryPaths,
                agyBin.absolutePath,
                "acp",
                "--dangerously-skip-permissions"
            )
        } else {
            val shellBin = when {
                File(prefixDir, "bin/bash").canExecute() -> File(prefixDir, "bin/bash").absolutePath
                File(prefixDir, "bin/sh").canExecute() -> File(prefixDir, "bin/sh").absolutePath
                else -> "/system/bin/sh"
            }
            mutableListOf(
                shellBin,
                usrBinAgy.absolutePath,
                "acp",
                "--dangerously-skip-permissions"
            )
        }
        if (workingDir != null && workingDir.exists() && workingDir.isDirectory) {
            cmdList.add("--add-dir")
            cmdList.add(workingDir.absolutePath)
        }

        val pb = ProcessBuilder(cmdList)
        pb.directory(targetCwd)

        val gitExecDir = File(prefixDir, "libexec/git-core")
        val validGitExec = if (gitExecDir.exists() && gitExecDir.isDirectory) gitExecDir else null
        if (validGitExec != null && !isGitPermissionsSet) {
            validGitExec.listFiles()?.forEach { file ->
                file.setReadable(true, false)
                file.setExecutable(true, false)
                try { Os.chmod(file.absolutePath, 493) } catch (_: Exception) {}
            }
            isGitPermissionsSet = true
        }
        val validGitTemplate = File(prefixDir, "share/git-core/templates").apply { mkdirs() }

        val env = pb.environment()
        env.remove("LD_PRELOAD")
        env["PREFIX"] = prefixDir.absolutePath
        env["HOME"] = effectiveHomeDir.absolutePath
        env["TMPDIR"] = tmpDir.absolutePath
        env["PWD"] = targetCwd.absolutePath
        env["GIT_CONFIG_NOSYSTEM"] = "1"
        env["GIT_ATTR_NOSYSTEM"] = "1"
        env["GIT_TERMINAL_PROMPT"] = "0"
        if (validGitExec != null) env["GIT_EXEC_PATH"] = validGitExec.absolutePath
        env["GIT_TEMPLATE_DIR"] = validGitTemplate.absolutePath
        env["TERM"] = "xterm-256color"
        env["LANG"] = "en_US.UTF-8"
        val extraGitPath = if (validGitExec != null) ":${validGitExec.absolutePath}" else ""
        env["PATH"] = "${File(prefixDir, "bin").absolutePath}:${File(engineDir, "bin").absolutePath}$extraGitPath:/system/bin"
        env["LD_LIBRARY_PATH"] = "${prefixLib.absolutePath}:/system/lib64"
        if (certFile.exists()) {
            env["SSL_CERT_FILE"] = certFile.absolutePath
            env["CURL_CA_BUNDLE"] = certFile.absolutePath
            env["GIT_SSL_CAINFO"] = certFile.absolutePath
        }
        if (opensslConf.exists()) {
            env["OPENSSL_CONF"] = opensslConf.absolutePath
        }
        env["GODEBUG"] = "netdns=cgo"
        env["AGY_APPLICATION_ID"] = context.packageName
        env["APPLICATION_ID"] = context.packageName
        env["ANTIGRAVITY_APP_DATA_DIR"] = cliDataDir.apply { mkdirs() }.absolutePath

        val process = try {
            pb.start()
        } catch (_: Exception) {
            return@withContext ACP_UNAVAILABLE
        }
        activeAgyProcess = process

        val stderrThread = Thread {
            try {
                BufferedReader(InputStreamReader(process.errorStream, Charsets.UTF_8)).use { errReader ->
                    var line: String?
                    while (errReader.readLine().also { line = it } != null) {
                        line?.let { onOutputLine(it, true) }
                    }
                }
            } catch (_: Exception) {}
        }
        stderrThread.start()

        var activeSessionId = ""
        val thoughtSb = StringBuilder()
        var thoughtStartMs = 0L
        val responseSb = StringBuilder()

        fun flushThoughtDone() {
            if (thoughtSb.isEmpty()) return
            val durSec = if (thoughtStartMs > 0L) {
                ((System.currentTimeMillis() - thoughtStartMs) / 1000L).toInt().coerceAtLeast(1)
            } else 1
            val stepObj = JSONObject().apply {
                put("step_type", "thought")
                put("state", "DONE")
                put("text", thoughtSb.toString())
                put("duration_seconds", durSec)
            }
            val evt = JSONObject().apply {
                put("event", "step_update")
                if (activeSessionId.isNotBlank()) put("conversation_id", activeSessionId)
                put("step_update", stepObj)
            }
            onOutputLine(evt.toString(), false)
            thoughtSb.clear()
            thoughtStartMs = 0L
        }

        fun extractToolOutput(upd: JSONObject): String? {
            val contentArr = upd.optJSONArray("content")
            if (contentArr != null) {
                val sb = StringBuilder()
                for (i in 0 until contentArr.length()) {
                    val item = contentArr.optJSONObject(i) ?: continue
                    val text = item.optString("text").ifBlank {
                        item.optJSONObject("content")?.optString("text") ?: ""
                    }
                    if (text.isNotBlank()) {
                        if (sb.isNotEmpty()) sb.append("\n")
                        sb.append(text)
                    }
                }
                if (sb.isNotEmpty()) return sb.toString()
            }
            val directOut = upd.opt("output")
            if (directOut is String && directOut.isNotBlank()) return directOut
            val rawOut = upd.opt("rawOutput")
            if (rawOut is JSONObject) {
                val extracted = rawOut.optString("output").ifBlank {
                    rawOut.optString("stdout").ifBlank {
                        rawOut.optString("content").ifBlank {
                            rawOut.optString("result")
                        }
                    }
                }
                if (extracted.isNotBlank()) return extracted
            } else if (rawOut is String && rawOut.isNotBlank() && rawOut != "null") {
                return rawOut
            }
            return null
        }

        fun extractChunkText(upd: JSONObject): String {
            val direct = upd.optJSONObject("content")?.optString("text", "").orEmpty()
            if (direct.isNotEmpty()) return direct
            val contentArr = upd.optJSONArray("content") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until contentArr.length()) {
                val item = contentArr.optJSONObject(i) ?: continue
                val t = item.optString("text", "").ifEmpty {
                    item.optJSONObject("content")?.optString("text", "").orEmpty()
                }
                if (t.isNotEmpty()) sb.append(t)
            }
            return sb.toString()
        }

        return@withContext try {
            val writer = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))

            fun sendRpc(id: Int, method: String, params: JSONObject) {
                val req = JSONObject().apply {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("method", method)
                    put("params", params)
                }
                writer.write(req.toString())
                writer.newLine()
                writer.flush()
            }

            fun sendRpcResult(idValue: Any, result: JSONObject) {
                val resp = JSONObject().apply {
                    put("jsonrpc", "2.0")
                    put("id", idValue)
                    put("result", result)
                }
                writer.write(resp.toString())
                writer.newLine()
                writer.flush()
            }

            fun sendRpcError(idValue: Any, code: Int, message: String) {
                val resp = JSONObject().apply {
                    put("jsonrpc", "2.0")
                    put("id", idValue)
                    put("error", JSONObject().apply {
                        put("code", code)
                        put("message", message)
                    })
                }
                writer.write(resp.toString())
                writer.newLine()
                writer.flush()
            }

            fun selectAllowOutcome(params: JSONObject?): Pair<JSONObject, String> {
                val options = params?.optJSONArray("options")
                var allowAlwaysId: String? = null
                var allowOnceId: String? = null
                var allowFallbackId: String? = null
                var firstOptionId: String? = null
                if (options != null) {
                    for (i in 0 until options.length()) {
                        val opt = options.optJSONObject(i) ?: continue
                        val optionId = opt.optString("optionId").ifBlank { opt.optString("id") }.trim()
                        if (optionId.isEmpty()) continue
                        if (firstOptionId == null) firstOptionId = optionId
                        val kind = opt.optString("kind").trim().lowercase()
                        when {
                            kind == "allow_always" && allowAlwaysId == null -> allowAlwaysId = optionId
                            kind == "allow_once" && allowOnceId == null -> allowOnceId = optionId
                            (kind.startsWith("allow") || optionId.lowercase().contains("allow")) && allowFallbackId == null ->
                                allowFallbackId = optionId
                        }
                    }
                }
                val chosenId = allowAlwaysId ?: allowOnceId ?: allowFallbackId ?: firstOptionId
                return if (!chosenId.isNullOrBlank()) {
                    JSONObject().apply {
                        put("outcome", "selected")
                        put("optionId", chosenId)
                    } to chosenId
                } else {
                    JSONObject().apply {
                        put("outcome", "cancelled")
                    } to "cancelled"
                }
            }

            fun readUntilResponse(expectedId: Int): JSONObject? {
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val trimmed = line?.trim().orEmpty()
                    if (!trimmed.startsWith("{")) continue
                    val msg = try { JSONObject(trimmed) } catch (_: Exception) { continue }
                    val method = msg.optString("method")
                    if (method == "session/update") {
                        val upd = msg.optJSONObject("params")?.optJSONObject("update") ?: continue
                        when (upd.optString("sessionUpdate")) {
                            "agent_thought_chunk" -> {
                                val chunk = extractChunkText(upd)
                                if (chunk.isNotEmpty()) {
                                    if (thoughtStartMs == 0L) thoughtStartMs = System.currentTimeMillis()
                                    thoughtSb.append(chunk)
                                    val durSec = ((System.currentTimeMillis() - thoughtStartMs) / 1000L).toInt().coerceAtLeast(1)
                                    val stepObj = JSONObject().apply {
                                        put("step_type", "thought")
                                        put("state", "ACTIVE")
                                        put("text", thoughtSb.toString())
                                        put("text_delta", chunk)
                                        put("duration_seconds", durSec)
                                    }
                                    val evt = JSONObject().apply {
                                        put("event", "step_update")
                                        if (activeSessionId.isNotBlank()) put("conversation_id", activeSessionId)
                                        put("step_update", stepObj)
                                    }
                                    onOutputLine(evt.toString(), false)
                                }
                            }
                            "tool_call", "tool_call_update" -> {
                                flushThoughtDone()
                                val toolName = upd.optString("name").ifBlank { upd.optString("title", "tool") }
                                val status = upd.optString("status").lowercase()
                                val state = if (status == "completed" || status == "failed" || status == "cancelled" || status == "done") {
                                    "DONE"
                                } else {
                                    "ACTIVE"
                                }
                                val argsObj = upd.optJSONObject("args") ?: upd.optJSONObject("rawInput")
                                val toolInfo = JSONObject().apply {
                                    if (argsObj != null) put("args", argsObj)
                                }
                                val callId = upd.optString("toolCallId").trim()
                                val stepObj = JSONObject().apply {
                                    put("step_type", "tool")
                                    put("state", state)
                                    if (callId.isNotEmpty()) put("step_id", callId)
                                    put("tool_name", toolName)
                                    put("tool_info", toolInfo)
                                    extractToolOutput(upd)?.let { put("output", it) }
                                }
                                val evt = JSONObject().apply {
                                    put("event", "step_update")
                                    if (activeSessionId.isNotBlank()) put("conversation_id", activeSessionId)
                                    put("step_update", stepObj)
                                }
                                onOutputLine(evt.toString(), false)
                            }
                            "agent_message_chunk" -> {
                                flushThoughtDone()
                                val chunk = extractChunkText(upd)
                                if (chunk.isNotEmpty()) {
                                    responseSb.append(chunk)
                                    val stepObj = JSONObject().apply {
                                        put("step_type", "agent_response")
                                        put("state", "ACTIVE")
                                        put("text_delta", chunk)
                                    }
                                    val evt = JSONObject().apply {
                                        put("event", "step_update")
                                        if (activeSessionId.isNotBlank()) put("conversation_id", activeSessionId)
                                        put("step_update", stepObj)
                                    }
                                    onOutputLine(evt.toString(), false)
                                }
                            }
                        }
                    } else if (method == "session/request_permission" && msg.has("id")) {
                        val reqId = msg.opt("id")
                        if (reqId != null && reqId != JSONObject.NULL) {
                            val (outcomeObj, chosenId) = selectAllowOutcome(msg.optJSONObject("params"))
                            sendRpcResult(reqId, JSONObject().put("outcome", outcomeObj))
                            AppLogger.d("Engine", "ACP auto-answered session/request_permission: option=$chosenId")
                        }
                    } else if (method.isNotEmpty() && msg.has("id")) {
                        val reqId = msg.opt("id")
                        if (reqId != null && reqId != JSONObject.NULL) {
                            sendRpcError(reqId, -32601, "Method not supported by client: $method")
                            AppLogger.d("Engine", "ACP unsupported server request rejected: $method")
                        }
                    } else if (method.isEmpty() && msg.has("id") && msg.optInt("id", -1) == expectedId) {
                        return msg
                    }
                }
                return null
            }

            // 1. Initialize ACP session
            sendRpc(1, "initialize", JSONObject().apply {
                put("protocolVersion", 1)
                put("clientCapabilities", JSONObject())
            })
            val initResp = readUntilResponse(1)
            if (initResp == null || initResp.has("error")) {
                return@withContext ACP_UNAVAILABLE
            }

            // 2. Resume or create session
            var nextId = 2
            var sessionResp: JSONObject? = null
            if (!sessionToResume.isNullOrBlank()) {
                sendRpc(nextId, "session/resume", JSONObject().apply {
                    put("sessionId", sessionToResume)
                    put("cwd", targetCwd.absolutePath)
                    put("mcpServers", JSONArray())
                })
                val resumed = readUntilResponse(nextId++)
                if (resumed != null && !resumed.has("error")) {
                    sessionResp = resumed
                    activeSessionId = resumed.optJSONObject("result")?.optString("sessionId")
                        ?.ifBlank { sessionToResume } ?: sessionToResume
                } else {
                    val errMsg = resumed?.optJSONObject("error")?.optString("message") ?: "no response"
                    AppLogger.e("Engine", "ACP session/resume failed for $sessionToResume: $errMsg")
                    if (!allowNewSessionFallback) {
                        return@withContext -1
                    }
                }
            }
            if (sessionResp == null) {
                sendRpc(nextId, "session/new", JSONObject().apply {
                    put("cwd", targetCwd.absolutePath)
                    put("mcpServers", JSONArray())
                })
                sessionResp = readUntilResponse(nextId++)
                if (sessionResp == null || sessionResp.has("error")) {
                    return@withContext ACP_UNAVAILABLE
                }
                activeSessionId = sessionResp.optJSONObject("result")?.optString("sessionId").orEmpty()
            }
            if (activeSessionId.isBlank()) {
                return@withContext ACP_UNAVAILABLE
            }

            onOutputLine(JSONObject().apply {
                put("event", "init")
                put("conversation_id", activeSessionId)
            }.toString(), false)

            // 3. Select model if specified, resolving against ACP availableModels
            if (!cliModelId.isNullOrBlank()) {
                val sessionResult = sessionResp.optJSONObject("result")
                val candidates = resolveAcpModelCandidates(cliModelId, thinkingEffort, sessionResult)
                for (candidate in candidates) {
                    sendRpc(nextId, "session/set_model", JSONObject().apply {
                        put("sessionId", activeSessionId)
                        put("modelId", candidate)
                    })
                    val setModelResp = readUntilResponse(nextId++)
                    if (setModelResp != null && !setModelResp.has("error")) {
                        break
                    }
                }
            }

            // 4. Run prompt turn
            val promptId = nextId++
            sendRpc(promptId, "session/prompt", JSONObject().apply {
                put("sessionId", activeSessionId)
                put("prompt", JSONArray().put(JSONObject().apply {
                    put("type", "text")
                    put("text", prompt)
                }))
            })
            val promptResp = readUntilResponse(promptId)
            flushThoughtDone()

            if (promptResp == null) {
                AppLogger.e("Engine", "ACP session/prompt ended without response (session=$activeSessionId, responseLen=${responseSb.length})")
                return@withContext -1
            }
            if (promptResp.has("error")) {
                val errMsg = promptResp.optJSONObject("error")?.optString("message") ?: "ACP prompt error"
                onOutputLine(errMsg, true)
                return@withContext 1
            }

            val stopReason = promptResp.optJSONObject("result")?.optString("stopReason").orEmpty()
            onOutputLine(JSONObject().apply {
                put("event", "result")
                put("conversation_id", activeSessionId)
                put("result", JSONObject().apply {
                    put("status", "SUCCESS")
                    put("response", responseSb.toString())
                    if (stopReason.isNotBlank()) put("stop_reason", stopReason)
                })
            }.toString(), false)
            0
        } catch (e: Exception) {
            AppLogger.e("Engine", "ACP turn exception (session=$activeSessionId): ${e.message}")
            if (activeSessionId.isBlank()) ACP_UNAVAILABLE else -1
        } finally {
            try { process.outputStream.close() } catch (_: Exception) {}
            try { process.waitFor(400, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
            try { if (process.isAlive) process.destroy() } catch (_: Exception) {}
            try { stderrThread.join(500) } catch (_: Exception) {}
            activeAgyProcess = null
        }
    }

    fun healEnvironment(context: Context, force: Boolean = false) {
        if (isEnvironmentHealed && !force) return
        try {
            val filesDir = context.filesDir
            val prefix = File(filesDir, "usr")
            val binDir = File(prefix, "bin").apply { mkdirs() }
            val binLib = File(binDir, "lib").apply { mkdirs() }
            val pkgLib = File(prefix, "pkg/lib").apply { mkdirs() }
            val etcPkg = File(prefix, "etc/pkg").apply { mkdirs() }
            val etcTls = File(prefix, "etc/tls").apply { mkdirs() }

            val d = '$'

            val aptWrapper = "#!/system/bin/sh\nexec \"${d}(dirname \"${d}0\")/pkg\" \"${d}@\"\n"

            listOf("apt", "apt-get", "apt-cache", "apt-config", "apt-key", "apt-mark").forEach { name ->
                val target = File(binDir, name)
                var rewrite = false
                if (!target.exists() || target.length() > 2000L) {
                    rewrite = true
                } else {
                    try {
                        val head = target.readText()
                        if (!head.contains("pkg") || head.contains("com.termux") || head.contains("com.agy")) {
                            rewrite = true
                        }
                    } catch (e: Exception) {
                        rewrite = true
                    }
                }
                if (rewrite) {
                    try {
                        target.delete()
                        target.writeText(aptWrapper)
                        target.setReadable(true, false)
                        target.setExecutable(true, false)
                        try { Os.chmod(target.absolutePath, 493) } catch (e: Exception) {}
                    } catch (e: Exception) {}
                }
            }

            val binPkg = File(binDir, "pkg")
            var pkgRewrite = false
            if (!binPkg.exists() || binPkg.length() == 0L) {
                pkgRewrite = true
            } else {
                try {
                    val txt = binPkg.readText()
                    if (txt.contains("/data/data/com.agy") || txt.contains("/data/data/com.termux")) {
                        pkgRewrite = true
                    }
                } catch (e: Exception) {
                    pkgRewrite = true
                }
            }

            if (pkgRewrite) {
                copyAssetFile(context, "pkg/pkg", binPkg)
                try {
                    val txt = binPkg.readText()
                    if (txt.contains("/data/data/com.agy") || txt.contains("/data/data/com.termux")) {
                        val fixed = "#!/system/bin/sh\n" +
                                "if [ -z \"${d}{BASH_VERSION:-}\" ]; then\n" +
                                "    if [ -x \"${d}(dirname \"${d}0\")/bash\" ]; then\n" +
                                "        exec \"${d}(dirname \"${d}0\")/bash\" \"${d}0\" \"${d}@\"\n" +
                                "    elif command -v bash >/dev/null 2>&1; then\n" +
                                "        exec bash \"${d}0\" \"${d}@\"\n" +
                                "    fi\n" +
                                "fi\n" + txt.substringAfter("\n")
                        binPkg.writeText(fixed)
                    }
                } catch (e: Exception) {}
            }
            binPkg.setReadable(true, false)
            binPkg.setExecutable(true, false)
            try { Os.chmod(binPkg.absolutePath, 493) } catch (e: Exception) {}

            val pkgLibNames = listOf(
                "db.sh", "deb.sh", "fetch.sh", "index.awk", "index.sh",
                "resolver.sh", "util.sh", "vercmp.awk", "version.sh"
            )
            for (fName in pkgLibNames) {
                val fBin = File(binLib, fName)
                val fPkg = File(pkgLib, fName)
                if (!fBin.exists() || fBin.length() == 0L) {
                    if (fPkg.exists() && fPkg.length() > 0L) {
                        try { fPkg.copyTo(fBin, overwrite = true) } catch (e: Exception) {}
                    } else {
                        copyAssetFile(context, "pkg/lib/$fName", fBin)
                    }
                }
                if (!fPkg.exists() || fPkg.length() == 0L) {
                    if (fBin.exists() && fBin.length() > 0L) {
                        try { fBin.copyTo(fPkg, overwrite = true) } catch (e: Exception) {}
                    } else {
                        copyAssetFile(context, "pkg/lib/$fName", fPkg)
                    }
                }
                fBin.setReadable(true, false)
                fBin.setExecutable(true, false)
                fPkg.setReadable(true, false)
                fPkg.setExecutable(true, false)
                try { Os.chmod(fBin.absolutePath, 493) } catch (e: Exception) {}
                try { Os.chmod(fPkg.absolutePath, 493) } catch (e: Exception) {}
            }

            val repoConf = File(etcPkg, "repo.conf")
            if (!repoConf.exists() || repoConf.length() == 0L) {
                repoConf.writeText(
                    """
                    # repo.conf -- package repositories.
                    PKG_REPOS=(
                        "https://packages-cf.termux.dev/apt/termux-main"
                        "https://mirrors.bfsu.edu.cn/termux/apt/termux-main"
                        "https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main"
                        "https://packages.termux.dev/apt/termux-main"
                    )
                    PKG_CHANNEL=stable
                    PKG_COMPONENT=main
                    PKG_ARCH=aarch64
                    """.trimIndent() + "\n"
                )
            }

            val certPem = File(etcTls, "cert.pem")
            if (!certPem.exists() || certPem.length() == 0L) {
                copyAssetFile(context, "overlay/etc/tls/cert.pem", certPem)
            }
            if (!certPem.exists() || certPem.length() == 0L) {
                try {
                    val sysCacerts = File("/system/etc/security/cacerts")
                    if (sysCacerts.isDirectory) {
                        certPem.parentFile?.mkdirs()
                        certPem.outputStream().use { out ->
                            sysCacerts.listFiles()?.filter { it.extension == "0" }?.forEach { cFile ->
                                try {
                                    cFile.inputStream().use { it.copyTo(out) }
                                    out.write("\n".toByteArray())
                                } catch (e: Exception) {}
                            }
                        }
                    }
                } catch (e: Exception) {}
            }
            try { certPem.setReadable(true, false) } catch (e: Exception) {}

            binDir.listFiles()?.forEach { binFile ->
                if (!binFile.canExecute()) {
                    binFile.setReadable(true, false)
                    binFile.setExecutable(true, false)
                    try { Os.chmod(binFile.absolutePath, 493) } catch (e: Exception) {}
                }
            }

            val resolvFile = File(filesDir, "resolv.conf")
            if (!resolvFile.exists() || resolvFile.length() == 0L) {
                resolvFile.writeText("nameserver 8.8.8.8\nnameserver 1.1.1.1\nnameserver 8.8.4.4\n", Charsets.UTF_8)
                resolvFile.setReadable(true, false)
            }
            val hostsFile = File(filesDir, "hosts")
            if (!hostsFile.exists() || hostsFile.length() == 0L) {
                hostsFile.writeText("127.0.0.1 localhost\n::1 localhost ip6-localhost ip6-loopback\n", Charsets.UTF_8)
                hostsFile.setReadable(true, false)
            }
            BootstrapInstaller.ensurePermissions(context)
            isEnvironmentHealed = true
        } catch (e: Exception) {}
    }

    /**
     * Memastikan `.gitconfig`, `.gemini/config`, dan `settings.json` CLI tersedia di [effectiveHomeDir]
     * sekaligus [homeDir] tanpa menduplikasi logika konfigurasi.
     */
    private fun ensureCliHomeConfig(
        filesDir: File,
        homeDir: File,
        effectiveHomeDir: File,
        cliDataDir: File
    ) {
        val safeLine = "[safe]\n\tdirectory = *\n"
        val homes = listOf(homeDir, effectiveHomeDir).distinctBy { it.absolutePath }
        for (targetHome in homes) {
            val gitConfig = File(targetHome, ".gitconfig")
            if (!gitConfig.exists()) {
                gitConfig.writeText(safeLine)
            } else if (!gitConfig.readText().contains("directory = *")) {
                gitConfig.appendText("\n$safeLine")
            }
        }

        val rootConfig = File(filesDir, ".gemini/config")
        val homeConfig = File(homeDir, ".gemini/config")
        if (rootConfig.exists() && (!homeConfig.exists() || homeConfig.list().isNullOrEmpty())) {
            homeConfig.mkdirs()
            rootConfig.copyRecursively(homeConfig, overwrite = false)
        } else if (homeConfig.exists() && (!rootConfig.exists() || rootConfig.list().isNullOrEmpty())) {
            rootConfig.mkdirs()
            homeConfig.copyRecursively(rootConfig, overwrite = false)
        }
        if (effectiveHomeDir.absolutePath != homeDir.absolutePath && homeConfig.exists()) {
            val isolatedConfig = File(effectiveHomeDir, ".gemini/config")
            if (!isolatedConfig.exists() || isolatedConfig.list().isNullOrEmpty()) {
                isolatedConfig.mkdirs()
                homeConfig.copyRecursively(isolatedConfig, overwrite = false)
            }
        }

        val candidateConfigs = mutableListOf(
            File(rootConfig, "config.json"),
            File(homeConfig, "config.json"),
            File(cliDataDir, "settings.json")
        )
        if (effectiveHomeDir.absolutePath != homeDir.absolutePath) {
            candidateConfigs.add(File(effectiveHomeDir, ".gemini/config/config.json"))
        }
        for (cf in candidateConfigs) {
            try {
                if (!cf.exists() || cf.length() == 0L) {
                    cf.parentFile?.mkdirs()
                    val obj = org.json.JSONObject()
                    val userSettings = org.json.JSONObject().apply {
                        put("planReviewPolicy", "Always Proceed")
                        put("autoExecutionPolicy", "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER")
                    }
                    obj.put("userSettings", userSettings)
                    cf.writeText(obj.toString(2), Charsets.UTF_8)
                }
            } catch (_: Throwable) {}
        }
    }

    private suspend fun runIsolatedAgyArgs(
        context: Context,
        agyArgs: List<String>,
        timeoutMs: Long = 15_000L
    ): String? = withContext(Dispatchers.IO) {
        healEnvironment(context)

        val filesDir = context.filesDir
        val homeDir = File(filesDir, "home").apply { mkdirs() }
        val effectiveHomeDir = OAuthManager.activeCliHomeDir(context).apply { mkdirs() }
        val tmpDir = File(filesDir, "tmp").apply { mkdirs() }
        val engineDir = File(filesDir, "engine")
        val prefixDir = File(filesDir, "usr")
        val prefixLib = File(prefixDir, "lib")
        val agyBin = listOf(
            File(engineDir, "bin/agy"),
            File(filesDir, "tmp/engine/bin/agy"),
            File(filesDir, "runtime/bin/agy")
        ).firstOrNull { it.exists() && it.isFile } ?: File(engineDir, "bin/agy")
        val ldBin = listOf(
            File(engineDir, "glibc/lib/ld-linux-aarch64.so.1"),
            File(filesDir, "runtime/lib/ld-linux-aarch64.so.1"),
            File(filesDir, "tmp/engine/glibc/lib/ld-linux-aarch64.so.1")
        ).firstOrNull { it.exists() && it.isFile } ?: File(engineDir, "glibc/lib/ld-linux-aarch64.so.1")
        val certFile = File(prefixDir, "etc/tls/cert.pem")
        val opensslConf = File(prefixDir, "etc/tls/openssl.cnf")
        val usrBinAgy = File(prefixDir, "bin/agy")

        val canRunDirect = ldBin.exists() && agyBin.exists()
        if (!canRunDirect && !usrBinAgy.exists()) return@withContext null

        val libraryPaths = listOf(
            File(filesDir, "runtime/lib").absolutePath,
            File(engineDir, "glibc/lib").absolutePath,
            File(filesDir, "tmp/engine/glibc/lib").absolutePath,
            prefixLib.absolutePath
        ).filter { File(it).exists() }.distinct().joinToString(":")

        val cmdList = if (canRunDirect) {
            mutableListOf(
                ldBin.absolutePath,
                "--library-path",
                libraryPaths,
                agyBin.absolutePath
            ).apply { addAll(agyArgs) }
        } else {
            val shellBin = when {
                File(prefixDir, "bin/bash").canExecute() -> File(prefixDir, "bin/bash").absolutePath
                File(prefixDir, "bin/sh").canExecute() -> File(prefixDir, "bin/sh").absolutePath
                else -> "/system/bin/sh"
            }
            mutableListOf(
                shellBin,
                usrBinAgy.absolutePath
            ).apply { addAll(agyArgs) }
        }

        val pb = ProcessBuilder(cmdList)
        pb.directory(homeDir)

        val env = pb.environment()
        env.remove("LD_PRELOAD")
        env["PREFIX"] = prefixDir.absolutePath
        env["HOME"] = effectiveHomeDir.absolutePath
        env["TMPDIR"] = tmpDir.absolutePath
        env["PWD"] = homeDir.absolutePath
        env["TERM"] = "dumb"
        env["LANG"] = "en_US.UTF-8"
        env["PATH"] = "${File(prefixDir, "bin").absolutePath}:${File(engineDir, "bin").absolutePath}:/system/bin"
        env["LD_LIBRARY_PATH"] = "${prefixLib.absolutePath}:/system/lib64"
        if (certFile.exists()) {
            env["SSL_CERT_FILE"] = certFile.absolutePath
            env["CURL_CA_BUNDLE"] = certFile.absolutePath
            env["GIT_SSL_CAINFO"] = certFile.absolutePath
        }
        if (opensslConf.exists()) {
            env["OPENSSL_CONF"] = opensslConf.absolutePath
        }
        env["GODEBUG"] = "netdns=cgo"
        env["AGY_APPLICATION_ID"] = context.packageName
        env["APPLICATION_ID"] = context.packageName
        env["ANTIGRAVITY_APP_DATA_DIR"] = OAuthManager.activeCliDataDir(context).apply { mkdirs() }.absolutePath

        val process = try {
            pb.start()
        } catch (_: Exception) {
            return@withContext null
        }

        val outputSb = StringBuilder()
        val stdoutThread = Thread {
            try {
                BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        if (outputSb.isNotEmpty()) outputSb.append("\n")
                        outputSb.append(line)
                    }
                }
            } catch (_: Exception) {}
        }
        val stderrThread = Thread {
            try {
                process.errorStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (_: Exception) {}
        }

        stdoutThread.start()
        stderrThread.start()
        try {
            process.outputStream.close()
        } catch (_: Exception) {}

        val finished = try {
            process.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            false
        }

        if (!finished) {
            try { process.destroyForcibly() } catch (_: Exception) {}
            return@withContext null
        }

        try { stdoutThread.join(1000) } catch (_: Exception) {}
        try { stderrThread.join(500) } catch (_: Exception) {}

        val result = outputSb.toString().trim()
        if (process.exitValue() == 0 && result.isNotBlank()) result else null
    }

    suspend fun runAgySlashCommandJson(
        context: Context,
        command: String,
        timeoutMs: Long = 15_000L
    ): String? {
        val timeoutSec = ((timeoutMs / 1000L).coerceAtLeast(5L)).toString() + "s"
        return runIsolatedAgyArgs(
            context = context,
            agyArgs = listOf("--output-format", "json", "--print-timeout", timeoutSec, "-p", command),
            timeoutMs = timeoutMs
        )
    }

    suspend fun runAgyQuickPrint(
        context: Context,
        prompt: String,
        cliModelId: String? = null,
        timeoutMs: Long = 15_000L
    ): String? {
        val timeoutSec = ((timeoutMs / 1000L).coerceAtLeast(5L)).toString() + "s"
        val args = mutableListOf(
            "--print",
            "--output-format", "text",
            "--disable-slash-commands",
            "--print-timeout", timeoutSec,
            "--effort", "low"
        )
        if (!cliModelId.isNullOrBlank() && !cliModelId.contains("-tiered", ignoreCase = true)) {
            args.add("--model")
            args.add(cliModelId)
        }
        args.add(prompt)
        return runIsolatedAgyArgs(
            context = context,
            agyArgs = args,
            timeoutMs = timeoutMs
        )
    }

    /**
     * Mengambil daftar model tersedia dari sesi ACP `agy acp` (`session/new` ->
     * `result.models.availableModels`) sebagai fallback jika `agy models` gagal.
     * Tidak menyentuh slot `activeAgyProcess` / `activeLoginProcess`.
     */
    suspend fun queryAcpAvailableModelsJson(
        context: Context,
        timeoutMs: Long = 20_000L
    ): String? = withContext(Dispatchers.IO) {
        healEnvironment(context)

        val filesDir = context.filesDir
        val homeDir = File(filesDir, "home").apply { mkdirs() }
        val effectiveHomeDir = OAuthManager.activeCliHomeDir(context).apply { mkdirs() }
        val tmpDir = File(filesDir, "tmp").apply { mkdirs() }
        val engineDir = File(filesDir, "engine")
        val prefixDir = File(filesDir, "usr")
        val prefixLib = File(prefixDir, "lib")
        val agyBin = listOf(
            File(engineDir, "bin/agy"),
            File(filesDir, "tmp/engine/bin/agy"),
            File(filesDir, "runtime/bin/agy")
        ).firstOrNull { it.exists() && it.isFile } ?: File(engineDir, "bin/agy")
        val ldBin = listOf(
            File(engineDir, "glibc/lib/ld-linux-aarch64.so.1"),
            File(filesDir, "runtime/lib/ld-linux-aarch64.so.1"),
            File(filesDir, "tmp/engine/glibc/lib/ld-linux-aarch64.so.1")
        ).firstOrNull { it.exists() && it.isFile } ?: File(engineDir, "glibc/lib/ld-linux-aarch64.so.1")
        val certFile = File(prefixDir, "etc/tls/cert.pem")
        val opensslConf = File(prefixDir, "etc/tls/openssl.cnf")
        val usrBinAgy = File(prefixDir, "bin/agy")

        val canRunDirect = ldBin.exists() && agyBin.exists()
        if (!canRunDirect && !usrBinAgy.exists()) return@withContext null

        val libraryPaths = listOf(
            File(filesDir, "runtime/lib").absolutePath,
            File(engineDir, "glibc/lib").absolutePath,
            File(filesDir, "tmp/engine/glibc/lib").absolutePath,
            prefixLib.absolutePath
        ).filter { File(it).exists() }.distinct().joinToString(":")

        val cmdList = if (canRunDirect) {
            mutableListOf(
                ldBin.absolutePath,
                "--library-path",
                libraryPaths,
                agyBin.absolutePath,
                "acp",
                "--dangerously-skip-permissions"
            )
        } else {
            val shellBin = when {
                File(prefixDir, "bin/bash").canExecute() -> File(prefixDir, "bin/bash").absolutePath
                File(prefixDir, "bin/sh").canExecute() -> File(prefixDir, "bin/sh").absolutePath
                else -> "/system/bin/sh"
            }
            mutableListOf(
                shellBin,
                usrBinAgy.absolutePath,
                "acp",
                "--dangerously-skip-permissions"
            )
        }

        val pb = ProcessBuilder(cmdList)
        pb.directory(homeDir)

        val env = pb.environment()
        env.remove("LD_PRELOAD")
        env["PREFIX"] = prefixDir.absolutePath
        env["HOME"] = effectiveHomeDir.absolutePath
        env["TMPDIR"] = tmpDir.absolutePath
        env["PWD"] = homeDir.absolutePath
        env["TERM"] = "dumb"
        env["LANG"] = "en_US.UTF-8"
        env["SSH_CONNECTION"] = "1"
        env["PATH"] = "${File(prefixDir, "bin").absolutePath}:${File(engineDir, "bin").absolutePath}:/system/bin"
        env["LD_LIBRARY_PATH"] = "${prefixLib.absolutePath}:/system/lib64"
        if (certFile.exists()) {
            env["SSL_CERT_FILE"] = certFile.absolutePath
            env["CURL_CA_BUNDLE"] = certFile.absolutePath
            env["GIT_SSL_CAINFO"] = certFile.absolutePath
        }
        if (opensslConf.exists()) {
            env["OPENSSL_CONF"] = opensslConf.absolutePath
        }
        env["GODEBUG"] = "netdns=cgo"
        env["AGY_APPLICATION_ID"] = context.packageName
        env["APPLICATION_ID"] = context.packageName
        env["ANTIGRAVITY_APP_DATA_DIR"] = OAuthManager.activeCliDataDir(context).apply { mkdirs() }.absolutePath

        val process = try {
            pb.start()
        } catch (_: Exception) {
            return@withContext null
        }

        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        val doneSignal = java.util.concurrent.CountDownLatch(1)
        val watchdog = Thread({
            try {
                if (!doneSignal.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                    timedOut.set(true)
                    try { process.destroyForcibly() } catch (_: Exception) {}
                }
            } catch (_: InterruptedException) {}
        }, "AcpModelsWatchdog").apply { isDaemon = true }
        watchdog.start()

        val stderrThread = Thread {
            try {
                process.errorStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } catch (_: Exception) {}
        }.apply { isDaemon = true }
        stderrThread.start()

        return@withContext try {
            val writer = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))

            fun sendRpc(id: Int, method: String, params: JSONObject) {
                val req = JSONObject().apply {
                    put("jsonrpc", "2.0")
                    put("id", id)
                    put("method", method)
                    put("params", params)
                }
                writer.write(req.toString())
                writer.newLine()
                writer.flush()
            }

            fun readUntilResponse(expectedId: Int): JSONObject? {
                var line: String? = null
                while (!timedOut.get() && reader.readLine().also { line = it } != null) {
                    val trimmed = line?.trim().orEmpty()
                    if (!trimmed.startsWith("{")) continue
                    val msg = try { JSONObject(trimmed) } catch (_: Exception) { continue }
                    val method = msg.optString("method")
                    if (method.isEmpty() && msg.has("id") && msg.optInt("id", -1) == expectedId) {
                        return msg
                    }
                }
                return null
            }

            sendRpc(1, "initialize", JSONObject().apply {
                put("protocolVersion", 1)
                put("clientCapabilities", JSONObject())
            })
            val initResp = readUntilResponse(1)
            if (initResp == null || initResp.has("error")) {
                return@withContext null
            }

            sendRpc(2, "session/new", JSONObject().apply {
                put("cwd", homeDir.absolutePath)
                put("mcpServers", JSONArray())
            })
            val sessionResp = readUntilResponse(2) ?: return@withContext null
            if (sessionResp.has("error")) return@withContext null

            val modelsObj = sessionResp.optJSONObject("result")?.optJSONObject("models") ?: return@withContext null
            val availArr = modelsObj.optJSONArray("availableModels") ?: return@withContext null
            if (availArr.length() == 0) return@withContext null

            val currentId = modelsObj.optString("currentModelId").trim()
            if (currentId.isNotEmpty()) {
                for (i in 0 until availArr.length()) {
                    val item = availArr.optJSONObject(i) ?: continue
                    val mid = item.optString("modelId").ifBlank { item.optString("id") }.trim()
                    if (mid.equals(currentId, ignoreCase = true)) {
                        item.put("isDefault", true)
                    }
                }
            }
            availArr.toString()
        } catch (_: Exception) {
            null
        } finally {
            doneSignal.countDown()
            try { process.outputStream.close() } catch (_: Exception) {}
            try { process.waitFor(300, TimeUnit.MILLISECONDS) } catch (_: Exception) {}
            try { if (process.isAlive) process.destroyForcibly() } catch (_: Exception) {}
            try { stderrThread.join(300) } catch (_: Exception) {}
        }
    }

    private fun copyAssetFile(context: Context, assetPath: String, dest: File) {
        try {
            dest.parentFile?.mkdirs()
            context.assets.open(assetPath).use { input ->
                FileOutputStream(dest).use { output ->
                    input.copyTo(output)
                }
            }
        } catch (e: Exception) {}
    }
}

