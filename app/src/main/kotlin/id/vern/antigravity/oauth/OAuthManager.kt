package id.vern.antigravity.oauth

import android.content.Context
import id.vern.antigravity.util.AppLogger
import java.io.File

/**
 * FORK (rombak 2026-12-02, berdasarkan ToS Antigravity 1 Des 2026 klausul 6):
 *
 * Objek ini TIDAK LAGI melakukan OAuth. Seluruh login, penukaran kode, refresh token,
 * dan penulisan file token dilakukan oleh binary resmi Google (`agy acp --login`,
 * lihat AuthDelegate). Aplikasi ini HANYA:
 *  - mengecek KEBERADAAN file token yang ditulis CLI resmi (tidak pernah membaca isinya),
 *  - menyimpan metadata profil (email/nama/foto) yang diberikan pengguna / terdeteksi
 *    dari output console CLI, di SharedPreferences,
 *  - mengelola direktori data CLI per akun (ANTIGRAVITY_APP_DATA_DIR) agar multi-akun
 *    tetap bisa jalan tanpa aplikasi pernah menyentuh token.
 *
 * Yang dihapus dari versi upstream KuatoDev: CLIENT_ID/CLIENT_SECRET yang di-hardcode,
 * startBrowserAuth (listener :8085 + PKCE buatan aplikasi), exchangeCodeForTokens,
 * exchangeCodeDirectly (termasuk impor JSON token mentah), refreshTokenIfNeeded,
 * getAccessToken, fetchUserInfo, saveTokenJson/writeRawTokenJson, parseProfileFromTokenJson,
 * syncCompanionStateFiles (file state palsu), dan semua pembacaan isi file token.
 */
object OAuthManager {

    private const val TAG = "OAuthManager"

    const val PREFS_NAME = "antigravity_prefs"
    const val KEY_USER_NAME = "ag_user_name"
    const val KEY_USER_PICTURE = "ag_user_picture"
    const val KEY_USER_EMAIL = "ag_user_email"
    const val KEY_LEGACY_PURGE_DONE = "ag_legacy_token_purge_done"

    const val TOKEN_DIR = ".gemini"
    const val CLI_TOKEN_FILE_NAME = "antigravity-oauth-token"
    const val JETSKI_TOKEN_FILE_NAME = "jetski-standalone-oauth-token"
    const val TOKEN_FILE_NAME = CLI_TOKEN_FILE_NAME
    const val DEFAULT_CLI_DATA_DIR_NAME = "antigravity-cli"
    const val ACTIVE_DATA_DIR_POINTER_NAME = "active-cli-data-dir"
    const val ACTIVE_HOME_DIR_POINTER_NAME = "active-cli-home-dir"

    @Volatile
    private var cachedHasToken: Boolean? = null

    fun invalidateCache() {
        cachedHasToken = null
    }

    /** Home dir yang dipakai sebagai HOME untuk CLI resmi. */
    fun homeDir(context: Context): File = File(context.filesDir, "home")

    fun defaultCliDataDir(context: Context): File =
        File(homeDir(context), "$TOKEN_DIR/$DEFAULT_CLI_DATA_DIR_NAME")

    /**
     * Direktori HOME efektif untuk menjalankan `agy` pada akun tertentu.
     * `agy` menyimpan token selalu relatif ke `$HOME/.gemini/antigravity-cli`,
     * sehingga akun selain default diisolasi ke `home/.accounts/<dataDirName>`.
     */
    fun cliHomeDirForDataDir(context: Context, dataDirName: String): File {
        val safe = dataDirName.takeIf { it.isNotBlank() } ?: DEFAULT_CLI_DATA_DIR_NAME
        return if (safe == DEFAULT_CLI_DATA_DIR_NAME) {
            homeDir(context)
        } else {
            File(homeDir(context), ".accounts/$safe")
        }
    }

    /** Direktori HOME efektif untuk akun yang sedang aktif. */
    fun activeCliHomeDir(context: Context): File {
        val name = AccountManager.getActiveAccountDataDir(context)
            ?: DEFAULT_CLI_DATA_DIR_NAME
        return cliHomeDirForDataDir(context, name)
    }

    fun cliDataDir(context: Context, dataDirName: String): File =
        File(cliHomeDirForDataDir(context, dataDirName), "$TOKEN_DIR/$DEFAULT_CLI_DATA_DIR_NAME")

    /** Direktori data CLI untuk akun yang sedang aktif (direktori default bila belum ada akun). */
    fun activeCliDataDir(context: Context): File {
        val name = AccountManager.getActiveAccountDataDir(context)
            ?: DEFAULT_CLI_DATA_DIR_NAME
        return cliDataDir(context, name)
    }

    /**
     * Lokasi file token yang ditulis CLI resmi untuk akun aktif.
     * Aplikasi hanya memakai path ini untuk cek keberadaan / hapus saat sign-out —
     * isinya TIDAK PERNAH dibaca.
     */
    fun tokenFile(context: Context): File =
        File(activeCliDataDir(context), CLI_TOKEN_FILE_NAME)

    fun tokenFileForDataDir(context: Context, dataDirName: String): File =
        File(cliDataDir(context, dataDirName), CLI_TOKEN_FILE_NAME)

    /** Cek keberadaan saja: true bila CLI resmi sudah menulis file token yang tidak kosong. */
    fun hasToken(context: Context): Boolean {
        cachedHasToken?.let { return it }
        val file = tokenFile(context)
        val result = file.isFile && file.length() > 0L
        cachedHasToken = result
        return result
    }

    fun hasTokenForDataDir(context: Context, dataDirName: String): Boolean {
        val file = tokenFileForDataDir(context, dataDirName)
        return file.isFile && file.length() > 0L
    }

    // ---- metadata profil (SharedPreferences saja; TIDAK PERNAH diturunkan dari file token) ----

    fun getUserEmail(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_USER_EMAIL, null)?.takeIf { it.isNotBlank() }
    }

    fun getUserName(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_USER_NAME, null)?.takeIf { it.isNotBlank() }
    }

    fun getUserPicture(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_USER_PICTURE, null)?.takeIf { it.isNotBlank() }
    }

    fun saveUserProfile(context: Context, email: String?, name: String?, picture: String?) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_USER_EMAIL, email)
            .putString(KEY_USER_NAME, name)
            .putString(KEY_USER_PICTURE, picture)
            .apply()
    }

    fun clearUserProfile(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .remove(KEY_USER_NAME).remove(KEY_USER_PICTURE).remove(KEY_USER_EMAIL)
            .apply()
    }

    // ---- pointer direktori aktif (dibaca skrip wrapper `agy` supaya perintah `agy` di
    //      terminal memakai direktori akun yang sama dengan aplikasi) ----

    fun activeDataDirPointerFile(context: Context): File =
        File(homeDir(context), "$TOKEN_DIR/$ACTIVE_DATA_DIR_POINTER_NAME")

    fun activeHomeDirPointerFile(context: Context): File =
        File(homeDir(context), "$TOKEN_DIR/$ACTIVE_HOME_DIR_POINTER_NAME")

    fun syncActiveDataDirPointer(context: Context) {
        try {
            val dir = activeCliDataDir(context)
            val pointer = activeDataDirPointerFile(context)
            pointer.parentFile?.mkdirs()
            val content = dir.absolutePath
            if (!pointer.isFile || pointer.readText(Charsets.UTF_8) != content) {
                pointer.writeText(content, Charsets.UTF_8)
                pointer.setReadable(true, false)
            }
            val cliHome = activeCliHomeDir(context)
            cliHome.mkdirs()
            val homePointer = activeHomeDirPointerFile(context)
            val homeContent = cliHome.absolutePath
            if (!homePointer.isFile || homePointer.readText(Charsets.UTF_8) != homeContent) {
                homePointer.writeText(homeContent, Charsets.UTF_8)
                homePointer.setReadable(true, false)
            }
        } catch (e: Exception) {}
    }

    /** Nama direktori baru untuk login akun tambahan (token akun lama tidak tertimpa). */
    fun generatePendingDataDirName(): String {
        val bytes = ByteArray(4)
        java.security.SecureRandom().nextBytes(bytes)
        val hex = bytes.joinToString("") { "%02x".format(it) }
        return "$DEFAULT_CLI_DATA_DIR_NAME-$hex"
    }

    // ---- sign-out / bersih-bersih (hapus lewat path saja, TIDAK PERNAH membaca isi) ----

    fun clearTokenForDataDir(context: Context, dataDirName: String): Boolean {
        invalidateCache()
        var ok = true
        val dir = cliDataDir(context, dataDirName)
        for (name in listOf(CLI_TOKEN_FILE_NAME, JETSKI_TOKEN_FILE_NAME)) {
            val target = File(dir, name)
            if (target.exists()) {
                try {
                    if (!target.delete()) {
                        target.writeText("")
                    }
                } catch (e: Exception) {
                    ok = false
                }
            }
        }
        return ok
    }

    fun clearToken(context: Context): Boolean {
        clearUserProfile(context)
        val activeDir = AccountManager.getActiveAccountDataDir(context)
            ?: DEFAULT_CLI_DATA_DIR_NAME
        val ok = clearTokenForDataDir(context, activeDir)
        AppLogger.d("Auth", "Cleared CLI token file for active account (path-only delete)")
        try {
            id.vern.antigravity.service.CloudCodeQuotaService.restartLocalLanguageServer(context)
        } catch (e: Exception) {}
        return ok
    }

    // ---- purge satu kali untuk salinan token yang dulu ditulis aplikasi (di luar direktori
    //      data CLI yang aktif). File token CLI yang aktif TIDAK disentuh. ----

    fun purgeLegacyTokenCopies(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_LEGACY_PURGE_DONE, false)) return
        try {
            val filesDir = context.filesDir
            val legacyFiles = listOf(
                File(filesDir, "$TOKEN_DIR/$CLI_TOKEN_FILE_NAME"),
                File(filesDir, "$TOKEN_DIR/$JETSKI_TOKEN_FILE_NAME"),
                File(filesDir, "$TOKEN_DIR/$DEFAULT_CLI_DATA_DIR_NAME/$CLI_TOKEN_FILE_NAME"),
                File(filesDir, "$TOKEN_DIR/$DEFAULT_CLI_DATA_DIR_NAME/$JETSKI_TOKEN_FILE_NAME"),
                File(filesDir, "$TOKEN_DIR/antigravity-app/$CLI_TOKEN_FILE_NAME"),
                File(filesDir, "$TOKEN_DIR/antigravity-app/$JETSKI_TOKEN_FILE_NAME"),
                File(homeDir(context), "$TOKEN_DIR/antigravity-app/$CLI_TOKEN_FILE_NAME"),
                File(homeDir(context), "$TOKEN_DIR/antigravity-app/$JETSKI_TOKEN_FILE_NAME")
            )
            var purged = 0
            for (f in legacyFiles) {
                try {
                    if (f.exists() && f.delete()) purged++
                } catch (e: Exception) {}
            }
            if (purged > 0) AppLogger.d("Auth", "Purged $purged legacy app-written token copies")
        } catch (e: Exception) {}
        prefs.edit().putBoolean(KEY_LEGACY_PURGE_DONE, true).apply()
    }
}
