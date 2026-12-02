package id.vern.antigravity.viewmodel

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import id.vern.antigravity.R
import id.vern.antigravity.oauth.StoredAccount
import id.vern.antigravity.oauth.AccountManager
import id.vern.antigravity.oauth.OAuthManager
import id.vern.antigravity.executor.EngineExecutor
import id.vern.antigravity.install.CoreUpdateManager
import id.vern.antigravity.service.AgyModelsService
import id.vern.antigravity.service.CoreServerService
import id.vern.antigravity.util.AppScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * FORK (rombak 2026-12-02): login TIDAK LAGI dilakukan aplikasi.
 *
 * Alur login baru — seluruh OAuth dikerjakan binary resmi Google:
 *  1. Tombol login menjalankan `agy acp --login` (lewat EngineExecutor.executeAgy,
 *     yang stdin-nya bisa ditulis aplikasi).
 *  2. CLI resmi mencetak URL auth di outputnya; aplikasi menangkap URL itu dan
 *     menampilkannya ke pengguna untuk dibuka di browser.
 *  3. Pengguna menempel kode otorisasi ke dialog; aplikasi HANYA meneruskan kode
 *     itu ke stdin proses CLI (sama seperti mengetik di terminal). CLI sendiri yang
 *     menukar kode jadi token dan menulis file token-nya.
 *  4. Aplikasi tidak pernah memegang client secret, tidak pernah menukar kode,
 *     dan tidak pernah membaca isi file token — hanya mengecek keberadaannya.
 *
 * Yang dihapus dari versi upstream: startBrowserAuth (PKCE + listener :8085 buatan
 * aplikasi), exchangeCodeDirectly (penukaran kode + impor JSON token mentah oleh
 * aplikasi), refreshTokenIfNeeded, dan fetchUserInfo.
 */
class AuthDelegate {
    companion object {
        private const val FALLBACK_CLI_EMAIL_LABEL = "Google Account (CLI)"
    }

    private val mutableUserEmail = MutableStateFlow<String?>(null)
    val userEmail: StateFlow<String?> = mutableUserEmail.asStateFlow()

    private val mutableUserName = MutableStateFlow("")
    val userName: StateFlow<String> = mutableUserName.asStateFlow()

    private val mutableUserPicture = MutableStateFlow<String?>(null)
    val userPicture: StateFlow<String?> = mutableUserPicture.asStateFlow()

    private val mutableAccounts = MutableStateFlow<List<StoredAccount>>(emptyList())
    val accounts: StateFlow<List<StoredAccount>> = mutableAccounts.asStateFlow()

    private val mutableActiveAccountId = MutableStateFlow<String?>(null)
    val activeAccountId: StateFlow<String?> = mutableActiveAccountId.asStateFlow()

    private val mutableIsAuthenticating = MutableStateFlow(false)
    val isAuthenticating: StateFlow<Boolean> = mutableIsAuthenticating.asStateFlow()

    private val mutableAuthError = MutableStateFlow<String?>(null)
    val authError: StateFlow<String?> = mutableAuthError.asStateFlow()

    private val mutableShowGoogleSignInDialog = MutableStateFlow(false)
    val showGoogleSignInDialog: StateFlow<Boolean> = mutableShowGoogleSignInDialog.asStateFlow()

    private val mutablePendingAuthUrl = MutableStateFlow<String?>(null)
    val pendingAuthUrl: StateFlow<String?> = mutablePendingAuthUrl.asStateFlow()

    /** Email yang terdeteksi dari output console CLI saat login (bukan dari file token). */
    private val mutableCliDetectedEmail = MutableStateFlow<String?>(null)
    val cliDetectedEmail: StateFlow<String?> = mutableCliDetectedEmail.asStateFlow()

    /** True selama proses login CLI (`agy acp --login`) masih hidup. */
    private val mutableIsCliLoginRunning = MutableStateFlow(false)
    val isCliLoginRunning: StateFlow<Boolean> = mutableIsCliLoginRunning.asStateFlow()

    @Volatile
    private var cliLoginJob: Job? = null
    private val loginStartLock = Any()
    @Volatile
    private var cliLoginCancelled = false
    @Volatile
    private var pendingLoginDataDir: String? = null
    @Volatile
    private var pendingLoginEmailHint: String? = null

    fun showGoogleSignInDialog() {
        mutableShowGoogleSignInDialog.value = true
    }

    fun dismissGoogleSignInDialog() {
        // Bila proses login CLI sedang berjalan, menutup dialog = membatalkan login.
        // (Bila dialog muncul saat turn agent berjalan, JANGAN matikan proses agent.)
        if (cliLoginJob?.isActive == true) {
            cancelCliLogin()
            return
        }
        mutableShowGoogleSignInDialog.value = false
    }

    private fun cancelCliLogin() {
        cliLoginCancelled = true
        try {
            EngineExecutor.stopLoginProcess()
        } catch (e: Exception) {}
        cliLoginJob?.cancel()
        cliLoginJob = null
        mutableIsCliLoginRunning.value = false
        mutableIsAuthenticating.value = false
        mutablePendingAuthUrl.value = null
        mutableShowGoogleSignInDialog.value = false
        pendingLoginDataDir = null
        pendingLoginEmailHint = null
    }

    fun setPendingAuthUrl(url: String?) {
        mutablePendingAuthUrl.value = url
    }

    fun refreshAuthState(
        context: Context,
        scope: CoroutineScope,
        onRefreshUserQuota: (Context) -> Unit
    ) {
        OAuthManager.purgeLegacyTokenCopies(context)
        AccountManager.importExistingLoginIfEmpty(context)
        OAuthManager.syncActiveDataDirPointer(context)
        val allAccounts = AccountManager.getAccounts(context)
        mutableAccounts.value = allAccounts
        mutableActiveAccountId.value = AccountManager.getActiveAccount(context)?.id
        val storedEmail = OAuthManager.getUserEmail(context)
        val email = storedEmail ?: if (OAuthManager.hasToken(context)) FALLBACK_CLI_EMAIL_LABEL else null
        mutableUserEmail.value = email
        val name = OAuthManager.getUserName(context) ?: when {
            email == FALLBACK_CLI_EMAIL_LABEL -> "Google User"
            email != null -> email.substringBefore("@").replace(".", " ").split(" ")
                .joinToString(" ") { word -> word.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() } }
            else -> ""
        }
        mutableUserName.value = name
        val pic = OAuthManager.getUserPicture(context)
        if (!pic.isNullOrBlank()) {
            mutableUserPicture.value = pic
        }

        onRefreshUserQuota(context)
        // CATATAN: tidak ada lagi refresh token / fetch userinfo oleh aplikasi —
        // token sepenuhnya milik CLI resmi; aplikasi hanya membaca metadata profil
        // dari SharedPreferences.
    }

    fun switchAccount(
        context: Context,
        accountId: String,
        scope: CoroutineScope,
        onAccountSwitched: () -> Unit
    ) {
        scope.launch {
            val success = AccountManager.switchAccount(context, accountId)
            if (success) {
                OAuthManager.invalidateCache()
                OAuthManager.syncActiveDataDirPointer(context)
                AgyModelsService.invalidateCache()
                val prefs = context.getSharedPreferences(AntigravityViewModel.PREFS_NAME, Context.MODE_PRIVATE)
                prefs.edit()
                    .remove(AntigravityViewModel.KEY_CLI_MODELS_FETCHED_AT)
                    .remove(AntigravityViewModel.KEY_CLI_MODELS_JSON)
                    .remove(AntigravityViewModel.KEY_SELECTED_MODEL_CLI_ID)
                    .apply()
                onAccountSwitched()
            }
        }
    }

    fun removeAccount(
        context: Context,
        accountId: String,
        scope: CoroutineScope,
        onAccountRemoved: () -> Unit
    ) {
        scope.launch {
            val removed = AccountManager.removeAccount(context, accountId)
            if (removed != null) {
                // Hapus file token milik akun yang dihapus (hapus lewat path saja).
                OAuthManager.clearTokenForDataDir(context, removed.dataDir)
                OAuthManager.invalidateCache()
                OAuthManager.syncActiveDataDirPointer(context)
                val currentActive = AccountManager.getActiveAccount(context)
                if (currentActive != null) {
                    AgyModelsService.invalidateCache()
                    val prefs = context.getSharedPreferences(AntigravityViewModel.PREFS_NAME, Context.MODE_PRIVATE)
                    prefs.edit()
                        .remove(AntigravityViewModel.KEY_CLI_MODELS_FETCHED_AT)
                        .remove(AntigravityViewModel.KEY_CLI_MODELS_JSON)
                        .remove(AntigravityViewModel.KEY_SELECTED_MODEL_CLI_ID)
                        .apply()
                }
                onAccountRemoved()
            }
        }
    }

    /**
     * Login lewat CLI resmi: menjalankan `agy acp --login` dan meneruskan outputnya.
     * [emailHint] adalah email yang diketik pengguna di dialog (metadata tampilan saja).
     *
     * PERBAIKAN LOGIN 2026-12-02 — dua penyebab mati-nya proses login saat pengguna
     * pindah ke browser sudah diperbaiki di sini:
     *  1. Job login jalan di [AppScope] (seumur proses aplikasi), BUKAN di viewModelScope
     *     yang terikat Activity: bila Activity dihancurkan sistem selagi pengguna
     *     authorize di browser, coroutine login tidak lagi dibatalkan — dan stdin
     *     proses CLI tidak lagi tertutup (yang membuat CLI mati "login cancelled").
     *  2. Proses login dicatat di slot khusus EngineExecutor (`isLogin = true`),
     *     terpisah dari slot turn agent / query model, jadi tidak bisa direbut
     *     atau dimatikan paksa oleh proses `agy` lain.
     *  Foreground service juga dipastikan jalan sebelum login dimulai, supaya
     *  proses aplikasi tetap hidup selama langkah browser.
     *  3. DIAGNOSIS 2026-12-02: CLI menulis SEMUA pesannya ke STDOUT (stderr
     *     selalu kosong) — pesan error kini menampilkan ekor stdout + info
     *     peluncuran, dan membedakan "CLI mati tanpa output" (kemungkinan gagal
     *     startup) dari "CLI sempat menulis output lalu mati".
     *  4. INSTRUMENTASI 2026-12-02: login dijalankan dengan flag
     *     `--cli_log_file` supaya CLI menulis log internalnya sendiri
     *     (glog: server.go/browser.go). Penyebab exit=2 tidak bisa direproduksi
     *     di VM (stdin EOF→1, pipe terbuka→menunggu, localhost rusak→menunggu,
     *     env app→menunggu, kode salah→1) — satu-satunya cara mengetahuinya
     *     adalah log internal CLI di HP. File log dibaca setelah login gagal
     *     dan ekornya masuk ke Logs aplikasi + pesan error dialog.
     */
    fun startGoogleSignIn(
        context: Context,
        emailHint: String? = null,
        onSuccess: (String?) -> Unit,
        onLog: (String, String, Boolean) -> Unit
    ) {
        synchronized(loginStartLock) {
            // Bila proses login CLI sudah berjalan, cukup tampilkan dialognya (cegah double-launch).
            if (cliLoginJob?.isActive == true || EngineExecutor.isLoginProcessRunning()) {
                mutableShowGoogleSignInDialog.value = true
                return
            }

            // Proses `agy` lain (mis. turn agent) sedang berjalan — stdin-nya milik proses itu.
            if (EngineExecutor.isAgyRunning()) {
                mutableAuthError.value = "Tunggu proses agent selesai dulu, lalu coba login lagi."
                mutableShowGoogleSignInDialog.value = true
                return
            }

            cliLoginCancelled = false
            pendingLoginEmailHint = emailHint?.trim()?.takeIf { it.isNotBlank() }

            // Foreground service menjaga proses aplikasi tetap hidup selama pengguna
            // authorize di browser (aplikasi ke background).
            try {
                CoreServerService.startService(context)
            } catch (e: Exception) {}

            // INSTRUMENTASI 2026-12-02: file log internal CLI untuk percobaan ini.
            // Dihapus dulu supaya tiap percobaan mulai dari file kosong — isi file
            // setelah login gagal PASTI berasal dari percobaan ini, bukan yang lama.
            val cliLogFile = File(context.filesDir, "agy-login.log")
            try { if (cliLogFile.exists()) cliLogFile.delete() } catch (_: Exception) {}

            mutableIsCliLoginRunning.value = true
            val job = AppScope.scope.launch {
                mutableIsAuthenticating.value = true
                mutableAuthError.value = null
                mutablePendingAuthUrl.value = null
                mutableCliDetectedEmail.value = null
                mutableShowGoogleSignInDialog.value = true
                onLog("Auth", "Starting official CLI login (agy acp --login)...", false)

                // Bila sudah ada akun yang login, login baru memakai direktori data CLI
                // yang baru supaya token akun lama tidak tertimpa. Bila belum ada login,
                // pakai direktori akun aktif (default) agar sesi lama tetap terbaca.
                val loginDataDir = if (OAuthManager.hasToken(context)) {
                    OAuthManager.generatePendingDataDirName()
                } else {
                    AccountManager.getActiveAccountDataDir(context)
                        ?: OAuthManager.DEFAULT_CLI_DATA_DIR_NAME
                }
                pendingLoginDataDir = loginDataDir

                val authUrlRegex = "(https://accounts\\.google\\.com/o/oauth2/auth\\S+)".toRegex()
                val emailRegex = "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}".toRegex()
                var urlWasSeen = false

                val exitCode = try {
                    EngineExecutor.executeAgy(
                        context = context,
                        args = listOf("acp", "--login", "--cli_log_file", cliLogFile.absolutePath),
                        appDataDirOverride = OAuthManager.cliDataDir(context, loginDataDir),
                        cliHomeDirOverride = OAuthManager.cliHomeDirForDataDir(context, loginDataDir),
                        isLogin = true,
                        onOutputLine = { line, isError ->
                            val trimmed = line.trim()
                            val match = authUrlRegex.find(trimmed)
                            if (match != null) {
                                urlWasSeen = true
                                mutablePendingAuthUrl.value = match.value
                                mutableShowGoogleSignInDialog.value = true
                            }
                            if (mutableCliDetectedEmail.value == null) {
                                emailRegex.find(trimmed)?.value?.let { found ->
                                    if (!found.endsWith("@googleusercontent.com", ignoreCase = true)) {
                                        mutableCliDetectedEmail.value = found
                                    }
                                }
                            }
                            onLog("Auth", line, isError)
                        }
                    )
                } catch (e: Exception) {
                    -1
                } finally {
                    mutableIsCliLoginRunning.value = false
                    if (cliLoginJob === coroutineContext[Job]) {
                        cliLoginJob = null
                    }
                }
                mutableIsAuthenticating.value = false

                if (cliLoginCancelled) {
                    pendingLoginDataDir = null
                    pendingLoginEmailHint = null
                    return@launch
                }

                // Sukses = CLI resmi menulis file token-nya sendiri (cek keberadaan saja).
                val loggedIn = OAuthManager.hasTokenForDataDir(context, loginDataDir)
                if (loggedIn) {
                    val detectedOrHint = mutableCliDetectedEmail.value ?: pendingLoginEmailHint
                    val fallbackLabel = if (loginDataDir == OAuthManager.DEFAULT_CLI_DATA_DIR_NAME) {
                        FALLBACK_CLI_EMAIL_LABEL
                    } else {
                        "Google Account (${loginDataDir.removePrefix("${OAuthManager.DEFAULT_CLI_DATA_DIR_NAME}-")})"
                    }
                    val displayEmail = detectedOrHint?.takeIf { it.isNotBlank() } ?: fallbackLabel
                    val name = detectedOrHint?.substringBefore("@")?.takeIf { it.isNotBlank() } ?: "Google User"
                    OAuthManager.saveUserProfile(context, displayEmail, name, null)
                    AccountManager.saveOrUpdateAccount(
                        context = context,
                        email = displayEmail,
                        name = name,
                        picture = null,
                        dataDir = loginDataDir,
                        makeActive = true
                    )
                    OAuthManager.invalidateCache()
                    OAuthManager.syncActiveDataDirPointer(context)
                    mutablePendingAuthUrl.value = null
                    mutableShowGoogleSignInDialog.value = false
                    onSuccess(displayEmail)
                } else {
                    // Proses login berhenti tanpa menulis token: tampilkan penyebab
                    // sebenarnya (exit code + ekor stdout/stderr CLI + ekor log
                    // internal CLI + versi CLI + info peluncuran), buka kembali dialog
                    // + Toast agar pengguna langsung melihat gagalnya di layar.
                    val info = EngineExecutor.getLoginExitInfo()
                    val cliLogTail = readCliLogTail(cliLogFile, 20)
                    val cliLogNote = when {
                        !cliLogFile.isFile -> "cli_log_file tidak terbentuk"
                        cliLogTail.isEmpty() -> "cli_log_file kosong"
                        else -> "cli_log ${cliLogTail.size} baris"
                    }
                    val cliVersion = try {
                        CoreUpdateManager.getCurrentVersion(context)
                    } catch (_: Exception) {
                        "?"
                    }
                    val detail = buildLoginFailureDetail(info, urlWasSeen, cliLogTail.takeLast(3))
                    val errText = "Proses login berhenti (exit=${info.exitCode ?: exitCode}): $detail. Tekan 'Start Official CLI Login' untuk memulai lagi."
                    mutableAuthError.value = errText
                    mutablePendingAuthUrl.value = null
                    mutableShowGoogleSignInDialog.value = true
                    onLog("Auth", "CLI login finished without writing a token (exit=$exitCode, recorded exit=${info.exitCode}, cliVersion=$cliVersion, urlSeen=$urlWasSeen, hadOutput=${info.hadOutput}, stdout: ${info.stdoutTail.ifBlank { "-" }}, stderr: ${info.stderrTail.ifBlank { "-" }}, cliLog: $cliLogNote: ${cliLogTail.joinToString(" | ").ifBlank { "-" }}, launch: ${info.launchInfo})", true)
                    withContext(Dispatchers.Main) {
                        Toast.makeText(context.applicationContext, errText, Toast.LENGTH_LONG).show()
                    }
                }
                pendingLoginDataDir = null
                pendingLoginEmailHint = null
            }
            cliLoginJob = job
        }
    }

    /**
     * Susun rincian kegagalan login untuk dialog.
     *
     * DIAGNOSIS 2026-12-02: CLI `agy acp --login` menulis SEMUA pesannya ke STDOUT
     * (stderr selalu kosong), jadi ekor stderr saja tidak pernah menunjukkan
     * penyebab. Ekor stdout ditampilkan dulu, lalu stderr; keduanya kosong berarti
     * CLI mati tanpa output sama sekali (kemungkinan gagal startup). URL auth
     * tidak pernah ditampilkan lengkap — hanya dicatat sempat tampil atau tidak.
     *
     * INSTRUMENTASI 2026-12-02: ekor log internal CLI (via --cli_log_file,
     * maks 3 baris terakhir) ditambahkan bila ada isinya — log inilah yang
     * menunjukkan sejauh mana CLI sampai sebelum mati (mis. berhenti tepat
     * setelah "starting OAuth flow").
     */
    private fun buildLoginFailureDetail(
        info: EngineExecutor.LoginExitInfo,
        urlSeen: Boolean,
        cliLogTail: List<String> = emptyList()
    ): String {
        val parts = listOf(info.stdoutTail, info.stderrTail).filter { it.isNotBlank() }
        val base = if (parts.isEmpty()) {
            "tidak ada keterangan — CLI mati tanpa output sama sekali (kemungkinan gagal startup)"
        } else {
            parts.joinToString(" | ")
        }
        val urlNote = if (urlSeen) "URL login sempat tampil" else "URL login tidak tampil"
        val logNote = if (cliLogTail.isNotEmpty()) {
            " Log CLI: ${cliLogTail.joinToString(" | ")}"
        } else {
            ""
        }
        return "$base ($urlNote)$logNote"
    }

    /**
     * INSTRUMENTASI 2026-12-02: baca ekor file log internal CLI.
     *
     * File ditulis CLI sendiri via flag --cli_log_file (format glog, mis.
     * "I1202 ... browser.go:56] consumerOAuth: starting OAuth flow"). Jika Go
     * runtime crash (SIGSYS/panic/fatal error), stack trace + dump register di
     * akhir file (~280 baris) akan menenggelamkan baris penyebab aslinya — jadi
     * bila ditemukan baris crash Go, ringkasan 3 baris (headline + PC + frame
     * pertama) ditempatkan di akhir agar selalu tampil di dialog maupun Logs.
     * URL auth disamarkan dan tiap baris dipotong ~120 karakter, sama seperti
     * sanitasi di EngineExecutor. Kembalikan list kosong bila file tidak ada/kosong —
     * pemanggil yang menulis keterangan eksplisitnya ("tidak terbentuk").
     */
    private fun readCliLogTail(file: File, maxLines: Int): List<String> {
        if (maxLines <= 0) return emptyList()
        return try {
            if (!file.isFile || file.length() == 0L) return emptyList()
            val urlPattern = Regex("https://accounts\\.google\\.com/o/oauth2/auth\\S*")
            val crashPattern = Regex("^(SIG[A-Z0-9]+:|fatal error:|panic:|runtime: )")
            val sanitized = file.readLines()
                .filter { it.isNotBlank() }
                .map { line ->
                    val redacted = urlPattern.replace(line, "[URL login]")
                    if (redacted.length > 120) redacted.take(120) + "…" else redacted
                }
            if (sanitized.isEmpty()) return emptyList()
            val crashIdx = sanitized.indexOfFirst { crashPattern.containsMatchIn(it) }
            if (crashIdx >= 0) {
                val crashWindow = minOf(3, maxLines)
                val preCrash = sanitized.subList(0, crashIdx)
                    .takeLast((maxLines - crashWindow).coerceAtLeast(0))
                val crashSummary = sanitized.subList(crashIdx, minOf(sanitized.size, crashIdx + crashWindow))
                preCrash + crashSummary
            } else {
                sanitized.takeLast(maxLines)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun onActivityResume(
        context: Context,
        scope: CoroutineScope,
        onCheckUpdates: (Context) -> Unit,
        onAccountChangeDetected: (String) -> Unit
    ) {
        onCheckUpdates(context)
        AccountManager.importExistingLoginIfEmpty(context)
        val email = OAuthManager.getUserEmail(context)
        if (email != null && email != mutableUserEmail.value) {
            mutableUserEmail.value = email
            onAccountChangeDetected(email)
        } else if (email != null) {
            if (mutableUserPicture.value.isNullOrBlank()) {
                val pic = OAuthManager.getUserPicture(context)
                if (!pic.isNullOrBlank()) {
                    mutableUserPicture.value = pic
                }
            }
        }
    }

    /**
     * Meneruskan kode otorisasi yang ditempel pengguna ke stdin proses CLI resmi
     * yang sedang berjalan (proses `agy acp --login` atau turn `agy acp` yang
     * meminta login). Aplikasi TIDAK menukar kode itu sendiri dan TIDAK menerima
     * JSON token tempelan — keduanya dihapus dari versi upstream.
     */
    fun exchangeManualAuthCode(
        context: Context,
        rawCodeOrToken: String,
        scope: CoroutineScope,
        onStdinSent: () -> Unit,
        onSuccess: (String?) -> Unit,
        onLog: (String, String, Boolean) -> Unit
    ) {
        var payload = rawCodeOrToken.trim().replace("\r", "").replace("\n", "")
        if (payload.isEmpty()) return

        if (payload.startsWith("{")) {
            mutableAuthError.value = "Tempel kode otorisasi dari browser, bukan JSON token."
            Toast.makeText(context, "Tempel kode otorisasi dari browser, bukan JSON token.", Toast.LENGTH_LONG).show()
            return
        }

        // Jika pengguna menempel teks tambahan di sekitar URL callback, ekstrak URL-nya saja;
        // selebihnya teruskan apa adanya (JANGAN URLDecoder.decode yang mengubah '+' jadi spasi),
        // karena `agy acp --login` menerima langsung kode mentah maupun URL penuh.
        val urlMatch = Regex("https?://\\S+").find(payload)
        if (urlMatch != null) {
            payload = urlMatch.value
        }

        // Satu-satunya jalur: teruskan kode ke stdin proses LOGIN resmi yang
        // sedang berjalan (slot khusus, bukan slot turn agent).
        val sent = EngineExecutor.writeToLoginStdin(payload)
        if (sent) {
            mutableShowGoogleSignInDialog.value = false
            mutablePendingAuthUrl.value = null
            val kind = if (payload.startsWith("http")) "url" else "code"
            onLog("Auth", "Submitted authorization input to the official CLI stdin (kind=$kind, len=${payload.length})", false)
            Toast.makeText(context, context.getString(R.string.auth_verifying_code), Toast.LENGTH_SHORT).show()
            onStdinSent()
            return
        }

        // Proses login sudah tidak ada: beri tahu penyebab sebenarnya (bila
        // tercatat) dan kembalikan dialog ke state awal supaya pengguna bisa
        // mulai login lagi — bukan jalan buntu.
        val info = EngineExecutor.getLoginExitInfo()
        val urlSeen = mutablePendingAuthUrl.value != null
        // Ekor log internal CLI hanya relevan bila login memang pernah jalan
        // (exit tercatat); bila tidak, file itu sisa percobaan lama.
        val cliLogTail = if (info.exitCode != null) {
            readCliLogTail(File(context.filesDir, "agy-login.log"), 20)
        } else {
            emptyList()
        }
        mutableIsCliLoginRunning.value = false
        mutablePendingAuthUrl.value = null
        mutableAuthError.value = if (info.exitCode != null) {
            "Proses login sudah berhenti (exit=${info.exitCode}): ${buildLoginFailureDetail(info, urlSeen, cliLogTail.takeLast(3))}. Tekan 'Start Official CLI Login' untuk memulai lagi."
        } else {
            "Tidak ada proses login CLI yang berjalan. Mulai login dulu."
        }
        onLog("Auth", "No CLI login process is running to receive the code (recorded exit=${info.exitCode}, urlSeen=$urlSeen, hadOutput=${info.hadOutput}, stdout: ${info.stdoutTail.ifBlank { "-" }}, stderr: ${info.stderrTail.ifBlank { "-" }}, cliLog: ${cliLogTail.joinToString(" | ").ifBlank { "-" }}, launch: ${info.launchInfo})", true)
        Toast.makeText(context, mutableAuthError.value, Toast.LENGTH_LONG).show()
    }

    fun signOutGoogle(
        context: Context,
        onSignedOut: () -> Unit,
        onLog: (String, String) -> Unit
    ) {
        val active = AccountManager.getActiveAccount(context)
        if (active != null) {
            val removed = AccountManager.removeAccount(context, active.id)
            if (removed != null) {
                OAuthManager.clearTokenForDataDir(context, removed.dataDir)
            }
        } else {
            OAuthManager.clearToken(context)
        }
        OAuthManager.clearUserProfile(context)
        OAuthManager.invalidateCache()
        OAuthManager.syncActiveDataDirPointer(context)
        mutableUserEmail.value = null
        mutableUserName.value = ""
        mutableUserPicture.value = null
        mutableActiveAccountId.value = null
        mutableAccounts.value = AccountManager.getAccounts(context)

        val prefs = context.getSharedPreferences(AntigravityViewModel.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .remove(AntigravityViewModel.KEY_SELECTED_MODEL)
            .remove(AntigravityViewModel.KEY_SELECTED_MODEL_CLI_ID)
            .remove(AntigravityViewModel.KEY_THINKING_BUDGET)
            .remove(AntigravityViewModel.KEY_CLI_MODELS_JSON)
            .remove(AntigravityViewModel.KEY_CLI_MODELS_FETCHED_AT)
            .remove(OAuthManager.KEY_USER_NAME)
            .remove(OAuthManager.KEY_USER_PICTURE)
            .remove(OAuthManager.KEY_USER_EMAIL)
            .apply()

        onSignedOut()
        onLog("Auth", "Signed out of Google account")
        Toast.makeText(context, context.getString(R.string.account_toast_signed_out), Toast.LENGTH_SHORT).show()
    }
}
