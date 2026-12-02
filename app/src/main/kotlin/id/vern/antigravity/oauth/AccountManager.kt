package id.vern.antigravity.oauth

import android.content.Context
import id.vern.antigravity.data.SubscriptionTierType
import id.vern.antigravity.util.AppLogger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * FORK (rombak 2026-12-02): akun yang disimpan di sini HANYA metadata
 * (email/nama/foto/tier + nama direktori data CLI milik akun itu).
 *
 * Versi upstream menyimpan `tokenJson` lengkap per akun dan ganti akun dilakukan
 * dengan menulis ulang file token — pola itu dihapus total. Ganti akun sekarang
 * hanya mengganti direktori data CLI aktif (ANTIGRAVITY_APP_DATA_DIR); token tiap
 * akun hidup di direktorinya masing-masing dan hanya ditulis/dibaca CLI resmi.
 */
data class StoredAccount(
    val id: String,
    val email: String,
    val name: String,
    val picture: String? = null,
    val dataDir: String = OAuthManager.DEFAULT_CLI_DATA_DIR_NAME,
    val tier: String = "FREE",
    val lastUsedAt: Long = System.currentTimeMillis()
) {
    val tierType: SubscriptionTierType get() = when (tier.uppercase()) {
        "ULTRA" -> SubscriptionTierType.ULTRA
        "PRO" -> SubscriptionTierType.PRO
        "ENTERPRISE" -> SubscriptionTierType.ENTERPRISE
        else -> SubscriptionTierType.FREE
    }
}

object AccountManager {
    private const val ACCOUNTS_FILE_NAME = "accounts_store.json"
    const val PLACEHOLDER_ACCOUNT_ID = "default"
    private val lock = Any()

    private fun getStoreFile(context: Context): File {
        val dir = File(context.filesDir, ".gemini")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return File(dir, ACCOUNTS_FILE_NAME)
    }

    fun getAccounts(context: Context): List<StoredAccount> = synchronized(lock) {
        val file = getStoreFile(context)
        if (!file.isFile || file.length() == 0L) {
            return emptyList()
        }
        return try {
            val content = file.readText(Charsets.UTF_8)
            val root = JSONObject(content)
            val arr = root.optJSONArray("accounts") ?: return emptyList()
            val list = mutableListOf<StoredAccount>()
            var needsPersist = false
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val id = obj.optString("id")
                val email = obj.optString("email")
                val name = obj.optString("name")
                val picture = obj.optString("picture").takeIf { it.isNotBlank() }
                val dataDir = obj.optString("dataDir").takeIf { it.isNotBlank() }
                    ?: OAuthManager.DEFAULT_CLI_DATA_DIR_NAME
                val tier = obj.optString("tier", "FREE")
                val lastUsedAt = obj.optLong("lastUsedAt", System.currentTimeMillis())

                // Pembersihan satu kali: build lama menyimpan token JSON lengkap di
                // file ini. Nilainya TIDAK PERNAH dibaca lagi; buang saat load pertama.
                if (obj.has("tokenJson") && obj.optString("tokenJson").isNotBlank()) {
                    needsPersist = true
                }

                if (id.isNotBlank()) {
                    list.add(
                        StoredAccount(
                            id = id,
                            email = email,
                            name = name,
                            picture = picture,
                            dataDir = dataDir,
                            tier = tier,
                            lastUsedAt = lastUsedAt
                        )
                    )
                }
            }
            if (needsPersist) {
                val activeId = root.optString("activeAccountId").takeIf { it.isNotBlank() }
                persist(context, activeId, list)
                AppLogger.d("AccountManager", "Purged legacy token material from accounts store")
            }
            list.sortedByDescending { it.lastUsedAt }
        } catch (e: Exception) {
            AppLogger.e("AccountManager", "Error reading accounts: ${e.message}")
            emptyList()
        }
    }

    fun getActiveAccountId(context: Context): String? = synchronized(lock) {
        val file = getStoreFile(context)
        if (!file.isFile || file.length() == 0L) {
            return null
        }
        return try {
            val content = file.readText(Charsets.UTF_8)
            val root = JSONObject(content)
            root.optString("activeAccountId").takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        }
    }

    fun getActiveAccount(context: Context): StoredAccount? {
        val accounts = getAccounts(context)
        if (accounts.isEmpty()) return null
        val activeId = getActiveAccountId(context)
        return accounts.firstOrNull { it.id == activeId } ?: accounts.firstOrNull()
    }

    /** Nama direktori data CLI milik akun aktif (dipakai OAuthManager.activeCliDataDir). */
    fun getActiveAccountDataDir(context: Context): String? =
        getActiveAccount(context)?.dataDir

    private fun persist(context: Context, activeId: String?, accounts: List<StoredAccount>) {
        val file = getStoreFile(context)
        try {
            val root = JSONObject()
            root.put("activeAccountId", activeId ?: "")
            val arr = JSONArray()
            for (acc in accounts) {
                val obj = JSONObject()
                obj.put("id", acc.id)
                obj.put("email", acc.email)
                obj.put("name", acc.name)
                obj.put("picture", acc.picture ?: "")
                obj.put("dataDir", acc.dataDir)
                obj.put("tier", acc.tier)
                obj.put("lastUsedAt", acc.lastUsedAt)
                arr.put(obj)
            }
            root.put("accounts", arr)
            file.parentFile?.mkdirs()
            file.writeText(root.toString(2), Charsets.UTF_8)
            file.setReadable(true, false)
            file.setWritable(true, false)
        } catch (e: Exception) {
            AppLogger.e("AccountManager", "Failed to persist accounts: ${e.message}")
        }
    }

    fun saveOrUpdateAccount(
        context: Context,
        email: String,
        name: String,
        picture: String?,
        dataDir: String = OAuthManager.DEFAULT_CLI_DATA_DIR_NAME,
        tier: String? = null,
        makeActive: Boolean = true
    ): StoredAccount = synchronized(lock) {
        val current = getAccounts(context).toMutableList()
        // Cocokkan berdasarkan dataDir terlebih dahulu agar akun berbeda (walau tanpa
        // alamat email asli) tidak pernah menimpa akun lain. Fallback ke email asli atau
        // placeholder untuk direktori default.
        val index = current.indexOfFirst { it.dataDir == dataDir }
            .takeIf { it >= 0 }
            ?: if (email.contains("@")) {
                current.indexOfFirst { it.email.equals(email, ignoreCase = true) }
                    .takeIf { it >= 0 }
                    ?: current.indexOfFirst { it.id == PLACEHOLDER_ACCOUNT_ID && !it.email.contains("@") }
            } else if (dataDir == OAuthManager.DEFAULT_CLI_DATA_DIR_NAME) {
                current.indexOfFirst { it.id == PLACEHOLDER_ACCOUNT_ID }
            } else {
                -1
            }
        val now = System.currentTimeMillis()
        val existingTier = if (index >= 0) current[index].tier else "FREE"
        val resolvedTier = tier?.uppercase() ?: existingTier
        val finalName = if (name.isNotBlank()) name else if (index >= 0 && current[index].name.isNotBlank()) current[index].name else email.substringBefore("@").ifBlank { "Akun Google" }
        val finalPic = picture?.takeIf { it.isNotBlank() } ?: if (index >= 0) current[index].picture else null
        val finalDataDir = if (index >= 0 && dataDir == OAuthManager.DEFAULT_CLI_DATA_DIR_NAME && current[index].dataDir != OAuthManager.DEFAULT_CLI_DATA_DIR_NAME) {
            // Jangan menimpa direktori akun yang sudah punya direktori sendiri.
            current[index].dataDir
        } else {
            dataDir
        }
        val finalId = if (email.contains("@")) email else if (index >= 0) current[index].id else dataDir

        val stored = StoredAccount(
            id = finalId,
            email = email,
            name = finalName,
            picture = finalPic,
            dataDir = finalDataDir,
            tier = resolvedTier,
            lastUsedAt = now
        )

        if (index >= 0) {
            current[index] = stored
        } else {
            current.add(0, stored)
        }

        val activeId = if (makeActive) finalId else (getActiveAccountId(context) ?: finalId)
        persist(context, activeId, current)
        stored
    }

    fun updateAccountProfile(context: Context, email: String, name: String?, picture: String?) = synchronized(lock) {
        val current = getAccounts(context).toMutableList()
        val index = current.indexOfFirst { it.email.equals(email, ignoreCase = true) }
        if (index >= 0) {
            val item = current[index]
            val updated = item.copy(
                name = name?.takeIf { it.isNotBlank() } ?: item.name,
                picture = picture?.takeIf { it.isNotBlank() } ?: item.picture
            )
            current[index] = updated
            persist(context, getActiveAccountId(context), current)
        }
    }

    fun updateAccountTier(context: Context, email: String, tier: String) = synchronized(lock) {
        val current = getAccounts(context).toMutableList()
        val index = current.indexOfFirst { it.email.equals(email, ignoreCase = true) }
        if (index >= 0) {
            val item = current[index]
            val updated = item.copy(tier = tier.uppercase())
            current[index] = updated
            persist(context, getActiveAccountId(context), current)
            AppLogger.d("AccountManager", "Updated tier for ${item.email}: ${tier.uppercase()}")
        }
    }

    /**
     * Ganti akun aktif. HANYA mengganti penanda akun aktif + profil di prefs —
     * token TIDAK ditulis ulang. Semua pemanggilan CLI berikutnya memakai direktori
     * data milik akun yang baru aktif. Mengembalikan true bila akun ditemukan.
     */
    fun switchAccount(context: Context, accountId: String): Boolean = synchronized(lock) {
        val accounts = getAccounts(context)
        val target = accounts.firstOrNull { it.id.equals(accountId, ignoreCase = true) || it.email.equals(accountId, ignoreCase = true) }
            ?: return false

        val updatedList = accounts.map {
            if (it.id == target.id) it.copy(lastUsedAt = System.currentTimeMillis()) else it
        }
        persist(context, target.id, updatedList)

        val prefs = context.getSharedPreferences(OAuthManager.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(OAuthManager.KEY_USER_EMAIL, target.email)
            .putString(OAuthManager.KEY_USER_NAME, target.name)
            .putString(OAuthManager.KEY_USER_PICTURE, target.picture)
            .apply()

        AppLogger.d("AccountManager", "Switched active account to: ${target.email}")
        true
    }

    /**
     * Hapus akun dari daftar. Mengembalikan akun yang dihapus (pemanggil bertanggung
     * jawab menghapus file token di direktori data akun itu, bila perlu).
     */
    fun removeAccount(context: Context, accountId: String): StoredAccount? = synchronized(lock) {
        val accounts = getAccounts(context).toMutableList()
        val index = accounts.indexOfFirst { it.id.equals(accountId, ignoreCase = true) || it.email.equals(accountId, ignoreCase = true) }
        if (index < 0) return null

        val removed = accounts.removeAt(index)
        val currentActive = getActiveAccountId(context)
        val newActiveId = if (currentActive == removed.id || currentActive == removed.email) {
            accounts.firstOrNull()?.id
        } else {
            currentActive
        }

        persist(context, newActiveId, accounts)

        if (newActiveId != null) {
            val next = accounts.first { it.id == newActiveId }
            val prefs = context.getSharedPreferences(OAuthManager.PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putString(OAuthManager.KEY_USER_EMAIL, next.email)
                .putString(OAuthManager.KEY_USER_NAME, next.name)
                .putString(OAuthManager.KEY_USER_PICTURE, next.picture)
                .apply()
        } else {
            OAuthManager.clearUserProfile(context)
        }

        AppLogger.d("AccountManager", "Removed account: ${removed.email}")
        removed
    }

    /**
     * Bila CLI resmi sudah login (file token ada) tapi belum ada metadata akun
     * (mis. setelah upgrade dari build lama), buat satu entri metadata dari profil
     * yang tersimpan di prefs. Email bisa kosong bila belum diketahui — pengguna
     * dapat melengkapi lewat login ulang.
     */
    fun importExistingLoginIfEmpty(context: Context) {
        val accounts = getAccounts(context)
        if (accounts.isNotEmpty()) return
        if (!OAuthManager.hasToken(context)) return

        val email = OAuthManager.getUserEmail(context) ?: ""
        val name = OAuthManager.getUserName(context)
            ?: email.substringBefore("@").ifBlank { "Akun Google" }
        val picture = OAuthManager.getUserPicture(context)
        saveOrUpdateAccount(
            context = context,
            email = email,
            name = name,
            picture = picture,
            dataDir = OAuthManager.DEFAULT_CLI_DATA_DIR_NAME,
            tier = "FREE",
            makeActive = true
        )
        AppLogger.d("AccountManager", "Imported existing CLI login as account: ${email.ifBlank { "(email belum diketahui)" }}")
    }
}
