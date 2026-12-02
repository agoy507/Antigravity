package id.vern.antigravity.service

import android.content.Context
import android.util.Log
import id.vern.antigravity.data.AvailableModelInfo
import id.vern.antigravity.data.CodeAssistTier
import id.vern.antigravity.data.ModelAvailability
import id.vern.antigravity.data.QuotaBucket
import id.vern.antigravity.data.QuotaGroup
import id.vern.antigravity.data.UserQuotaSummary
import id.vern.antigravity.executor.EngineExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStreamWriter
import java.net.ConnectException
import java.net.Socket
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.time.Duration
import java.time.Instant
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedTrustManager

object CloudCodeQuotaService {
    private const val TAG = "CloudCodeQuota"
    // FORK (rombak 2026-12-02): pemanggilan langsung ke API internal Cloud Code
    // dengan Bearer token aplikasi DIHAPUS total (CLOUDCODE_API_BASES, QUOTA_PATH,
    // MODELS_PATH, TIER_PATH, makePostRequest*). Kuota hanya diperoleh lewat dua
    // jalur resmi yang tidak memakai token aplikasi: (1) `agy` CLI /usage,
    // (2) Language Server lokal di loopback. Bila keduanya gagal, kuota tidak
    // tampil (null) — bukan alasan untuk memakai token.
    //
    // CATATAN KEAMANAN (temuan lama, di luar lingkup rombak): cachedSslContext di
    // bawah masih trust-all-certificates, tapi kini HANYA dipakai untuk HTTPS ke
    // Language Server lokal di 127.0.0.1 (self-signed, loopback saja).

    private val cachedSslContext: SSLContext? by lazy {
        try {
            val trustAllCerts = arrayOf<TrustManager>(object : X509ExtendedTrustManager() {
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {}
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {}
            })
            SSLContext.getInstance("TLS").apply {
                init(null, trustAllCerts, SecureRandom())
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun persistEndpoint(port: Int, csrf: String, context: Context? = null) {
        try {
            val json = JSONObject().apply {
                put("port", port)
                put("csrf_token", csrf)
            }.toString()

            val files = mutableListOf<File>()
            if (context != null) {
                files.add(File(context.filesDir, ".antigravity_endpoint"))
                files.add(File(context.filesDir, ".gemini/.antigravity_endpoint"))
            }

            for (f in files) {
                try {
                    f.parentFile?.mkdirs()
                    f.writeText(json, Charsets.UTF_8)
                } catch (e: Exception) {}
            }
        } catch (e: Exception) {}
    }

    private fun findCurlBinary(context: Context? = null): String {
        val candidates = mutableListOf<String>()
        if (context != null) {
            candidates.add(File(context.filesDir, "usr/bin/curl").absolutePath)
            candidates.add(File(context.filesDir, "bin/curl").absolutePath)
            val parent = context.filesDir.parentFile
            if (parent != null) {
                candidates.add(File(parent, "files/usr/bin/curl").absolutePath)
            }
        }
        val prefix = System.getenv("PREFIX")
        if (!prefix.isNullOrBlank()) {
            candidates.add("$prefix/bin/curl")
        }
        candidates.add("/system/bin/curl")
        candidates.add("/vendor/bin/curl")
        candidates.add("curl")
        return candidates.firstOrNull {
            if (it == "curl") true else File(it).canExecute()
        } ?: "curl"
    }

    private fun createCurlProcessBuilder(context: Context?, vararg command: String): ProcessBuilder {
        val pb = ProcessBuilder(*command).redirectErrorStream(true)
        val env = pb.environment()
        env.remove("LD_PRELOAD")
        if (context != null) {
            val prefix = File(context.filesDir, "usr")
            val prefixLib = File(prefix, "lib")
            if (prefixLib.isDirectory) {
                env["PREFIX"] = prefix.absolutePath
                env["LD_LIBRARY_PATH"] = "${prefixLib.absolutePath}:/system/lib64"
            }
            val certFile = File(prefix, "etc/tls/cert.pem")
            if (certFile.isFile) {
                env["SSL_CERT_FILE"] = certFile.absolutePath
                env["CURL_CA_BUNDLE"] = certFile.absolutePath
            }
            val opensslConf = File(prefix, "etc/tls/openssl.cnf")
            if (opensslConf.isFile) {
                env["OPENSSL_CONF"] = opensslConf.absolutePath
            }
        }
        return pb
    }

    private fun fetchCsrfTokenFromPort(port: Int, context: Context? = null): String? {
        val schemes = listOf("https", "http")
        var connectionRefused = false
        for (scheme in schemes) {
            try {
                val sc = cachedSslContext
                val allHostsValid = HostnameVerifier { hostname, session -> true }

                val url = URL("$scheme://127.0.0.1:$port/")
                val conn = url.openConnection()
                if (conn is HttpsURLConnection && sc != null) {
                    conn.sslSocketFactory = sc.socketFactory
                    conn.hostnameVerifier = allHostsValid
                }
                conn.connectTimeout = 2500
                conn.readTimeout = 2500
                conn.setRequestProperty("User-Agent", "antigravity")
                val html = conn.inputStream.bufferedReader().use { it.readText() }
                val tokenRegex = Regex("""\"?csrfToken\"?\s*:\s*\"([^\"]+)\"""")
                val altRegex = Regex("""\"?csrf_token\"?\s*:\s*\"([^\"]+)\"""")
                val token = tokenRegex.find(html)?.groupValues?.get(1)
                    ?: altRegex.find(html)?.groupValues?.get(1)
                if (!token.isNullOrBlank()) {
                    Log.i(TAG, "Discovered live CSRF token from $scheme://127.0.0.1:$port/: $token")
                    return token
                }
            } catch (e: ConnectException) {
                connectionRefused = true
                break
            } catch (e: Exception) {}
        }

        if (connectionRefused) {
            return null
        }

        try {
            val curlBin = findCurlBinary(context)
            val process = createCurlProcessBuilder(
                context,
                curlBin, "-k", "-s", "--max-time", "3",
                "https://127.0.0.1:$port/"
            ).start()
            val html = process.inputStream.bufferedReader().use { it.readText() }
            process.waitFor()
            val tokenRegex = Regex("""\"?csrfToken\"?\s*:\s*\"([^\"]+)\"""")
            val altRegex = Regex("""\"?csrf_token\"?\s*:\s*\"([^\"]+)\"""")
            val token = tokenRegex.find(html)?.groupValues?.get(1)
                ?: altRegex.find(html)?.groupValues?.get(1)
            if (!token.isNullOrBlank()) {
                Log.i(TAG, "Discovered live CSRF token via curl from port $port: $token")
                return token
            }
        } catch (e: Exception) {}

        return null
    }

    private fun getCandidateEndpoints(context: Context? = null): List<Pair<Int, String>> {
        val list = mutableListOf<Pair<Int, String>>()

        val candidatePorts = listOf(45157, 45158, 45159, 45160)
        for (port in candidatePorts) {
            val liveToken = fetchCsrfTokenFromPort(port, context)
            if (!liveToken.isNullOrBlank()) {
                list.add(Pair(port, liveToken))
                persistEndpoint(port, liveToken, context)
                break
            }
        }

        val candidateFiles = mutableListOf<File>()
        if (context != null) {
            candidateFiles.add(File(context.filesDir, ".antigravity_endpoint"))
            candidateFiles.add(File(context.filesDir, ".gemini/.antigravity_endpoint"))
        }

        for (f in candidateFiles) {
            try {
                if (f.isFile && f.canRead()) {
                    val content = f.readText(Charsets.UTF_8).trim()
                    val obj = JSONObject(content)
                    val port = obj.optInt("port", 45157)
                    val csrf = obj.optString("csrf_token", "")
                    if (csrf.isNotBlank()) {
                        list.add(Pair(port, csrf))
                    }
                }
            } catch (e: Exception) {}
        }

        return list.distinct()
    }

    private fun sanitizeResetTime(resetTime: String?): String? {
        val trimmed = resetTime?.trim()?.takeIf { it.isNotBlank() } ?: return null
        if (trimmed.startsWith("1970-") || trimmed.startsWith("0001-") || trimmed.equals("None", ignoreCase = true)) {
            return null
        }
        return try {
            val target = Instant.parse(trimmed)
            if (target.epochSecond <= 86400L) null else trimmed
        } catch (_: Exception) {
            null
        }
    }

    fun formatResetCountdown(resetTime: String?): String {
        val validReset = sanitizeResetTime(resetTime) ?: return "<1 minute"
        return try {
            val target = Instant.parse(validReset)
            val now = Instant.now()
            val diffMs = Duration.between(now, target).toMillis()
            if (diffMs <= 0) return "<1 minute"
            val totalMins = diffMs / 60000
            val days = totalMins / 1440
            val hours = (totalMins % 1440) / 60
            val mins = totalMins % 60
            when {
                days > 0 && hours > 0 -> "$days days, $hours hours"
                days > 0 -> "$days days"
                hours > 0 && mins > 0 -> "$hours hours, $mins minutes"
                hours > 0 -> "$hours hours"
                mins > 0 -> "$mins minutes"
                else -> "<1 minute"
            }
        } catch (e: Exception) {
            "<1 minute"
        }
    }

    fun formatSubtext(resetTime: String?): String? {
        val validReset = sanitizeResetTime(resetTime) ?: return null
        return try {
            val target = Instant.parse(validReset)
            val now = Instant.now()
            val diffMs = Duration.between(now, target).toMillis()
            if (diffMs <= 0) return "Resets in <1m"
            val totalMins = diffMs / 60000
            val days = totalMins / 1440
            val hours = (totalMins % 1440) / 60
            val mins = totalMins % 60
            val str = when {
                days > 0 && hours > 0 -> "${days}d ${hours}h"
                days > 0 -> "${days}d"
                hours > 0 && mins > 0 -> "${hours}h ${mins}m"
                hours > 0 -> "${hours}h"
                mins > 0 -> "${mins}m"
                else -> "<1m"
            }
            "Resets in $str"
        } catch (e: Exception) {
            null
        }
    }

    private fun queryLocalEndpointViaCurl(port: Int, csrf: String, rpcPath: String = "RetrieveUserQuotaSummary", requestBody: String = "{}", context: Context? = null): String? {
        return try {
            val curlBin = findCurlBinary(context)
            val process = createCurlProcessBuilder(
                context,
                curlBin,
                "-k", "-s",
                "--max-time", "5",
                "-X", "POST",
                "-H", "Content-Type: application/json",
                "-H", "x-codeium-csrf-token: $csrf",
                "-H", "Connect-Protocol-Version: 1",
                "-d", requestBody,
                "https://127.0.0.1:$port/exa.language_server_pb.LanguageServerService/$rpcPath"
            ).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val exitCode = process.waitFor()
            if (exitCode == 0 && output.isNotBlank() && (output.contains("\"groups\"") || output.contains("\"models\""))) {
                Log.i(TAG, "curl query succeeded for local server port $port ($rpcPath)")
                output
            } else {
                Log.w(TAG, "curl query failed (exit $exitCode, path $rpcPath): $output")
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "curl query execution error: ${e.message}")
            null
        }
    }

    private fun orderedModelIds(mResp: JSONObject, modelsMap: JSONObject?): List<String> {
        val ids = mutableListOf<String>()
        val sorts = mResp.optJSONArray("agentModelSorts")
        if (sorts != null) {
            for (i in 0 until sorts.length()) {
                val groups = sorts.optJSONObject(i)?.optJSONArray("groups")
                if (groups != null) {
                    for (j in 0 until groups.length()) {
                        val mArr = groups.optJSONObject(j)?.optJSONArray("modelIds")
                        if (mArr != null) {
                            for (k in 0 until mArr.length()) {
                                val id = mArr.optString(k)
                                if (id.isNotBlank() && !ids.contains(id)) ids.add(id)
                            }
                        }
                    }
                }
            }
        }
        if (modelsMap != null) {
            val it = modelsMap.keys()
            while (it.hasNext()) {
                val k = it.next()
                if (!ids.contains(k)) ids.add(k)
            }
        }
        return ids
    }

    private val EFFORT_TITLE_REGEX = Regex("\\s*\\((High|Medium|Low|XHigh|Max|Thinking|Default)\\)", RegexOption.IGNORE_CASE)

    private fun modelTitle(mObj: JSONObject?, key: String): String {
        val t = mObj?.optString("title")?.ifBlank { null }
            ?: mObj?.optString("label")?.ifBlank { null }
            ?: mObj?.optString("name")?.ifBlank { null }
        if (!t.isNullOrBlank() && !t.equals("None", ignoreCase = true) && !t.contains("-tiered", ignoreCase = true) && !t.startsWith("gemini-", ignoreCase = true) && !AgyModelsService.hasVersionMismatch(key, t)) {
            return AgyModelsService.cleanDisplayName(t)
        }
        val d = mObj?.optString("displayName")?.ifBlank { null }
        if (!d.isNullOrBlank() && !d.equals("None", ignoreCase = true) && !d.contains("-tiered", ignoreCase = true) && !d.startsWith("gemini-", ignoreCase = true) && !AgyModelsService.hasVersionMismatch(key, d)) {
            return AgyModelsService.cleanDisplayName(d)
        }
        return AgyModelsService.displayNameForId(key)
    }

    private fun modelProviderName(mObj: JSONObject?): String = when (mObj?.optString("modelProvider")) {
        "MODEL_PROVIDER_ANTHROPIC" -> "Anthropic"
        "MODEL_PROVIDER_OPENAI" -> "OpenAI"
        else -> "Google"
    }

    private val COMMON_GROUP_WORDS = setOf("and", "or", "models", "model", "quota", "group", "the", "for", "limits", "limit")

    private fun groupMatchScore(modelId: String, modelTitle: String, modelProvider: String, groupName: String, groupDesc: String): Int {
        if (groupDesc.isNotBlank()) {
            val cleanDesc = groupDesc.lowercase()
            if (modelTitle.isNotBlank() && cleanDesc.contains(modelTitle.lowercase())) return 100
            if (modelId.isNotBlank() && cleanDesc.contains(modelId.lowercase())) return 100
        }

        val mWords = (modelTitle.lowercase() + " " + modelId.lowercase())
            .split(Regex("[^a-zA-Z0-9.]+"))
            .filter { it.isNotBlank() }
            .toSet()

        val gWords = groupName.lowercase()
            .split(Regex("[^a-zA-Z0-9.]+"))
            .filter { it.isNotBlank() && it !in COMMON_GROUP_WORDS }
            .toSet()

        val provMatch = modelProvider.isNotBlank() && groupName.contains(modelProvider, ignoreCase = true)
        val overlap = mWords.intersect(gWords)
        if (overlap.isEmpty() && !provMatch) return 0

        val distinctiveGWords = gWords - setOf("gemini", "google")
        if (distinctiveGWords.isNotEmpty()) {
            if ((distinctiveGWords.intersect(mWords)).isEmpty()) {
                return 0
            }
        }

        var score = overlap.size * 10
        if (provMatch) score += 5
        return score
    }

    private fun buildPickerModels(orderedIds: List<String>, modelsMap: JSONObject?): List<CliModel> {
        val picker = mutableListOf<CliModel>()
        val seen = HashSet<String>()
        for (id in orderedIds) {
            if (id.isBlank() || !seen.add(id)) continue
            val mObj = modelsMap?.optJSONObject(id)
            val title = if (mObj != null) modelTitle(mObj, id) else id
            if (!AgyModelsService.isRealAiModel(id, title)) continue
            val tag = mObj?.optString("tagTitle", "") ?: ""
            if (tag.equals("Unavailable", ignoreCase = true)) continue
            val model = AgyModelsService.cliModelFromBackendEntry(id, mObj)
            if (model != null && AgyModelsService.isRealAiModel(model.cliId, model.displayName)) picker.add(model)
        }
        return picker
    }

    private fun parseQuotaSummaryResponse(
        respStr: String,
        modelsRespStr: String? = null,
        tier: CodeAssistTier? = null,
        modelsFetchFailed: Boolean = false,
        context: Context? = null
    ): UserQuotaSummary? {
        return try {
            val root = JSONObject(respStr)
            val json = if (root.has("response")) root.getJSONObject("response") else root

            val modelsRoot = if (!modelsRespStr.isNullOrBlank()) {
                try { JSONObject(modelsRespStr) } catch (e: Exception) { null }
            } else null
            val modelsRespObj = modelsRoot?.let { if (it.has("response")) it.getJSONObject("response") else it }
            val modelsMap = modelsRespObj?.optJSONObject("models")
            val orderedIds = if (modelsRespObj != null) orderedModelIds(modelsRespObj, modelsMap) else emptyList()

            val decodedCliModels = context?.let { ctx ->
                val prefsJson = ctx.getSharedPreferences("antigravity_prefs", Context.MODE_PRIVATE)
                    .getString("ag_cli_models_json", null).orEmpty()
                AgyModelsService.decodeCliModels(prefsJson)
            } ?: emptyList()

            // 1. Parse raw groups from server
            data class RawParsedGroup(
                val displayName: String,
                val rawDescription: String,
                val buckets: List<QuotaBucket>,
                val matchedModelIds: MutableSet<String> = mutableSetOf(),
                val matchedSharedTitles: MutableList<String> = mutableListOf()
            )

            val parsedGroups = mutableListOf<RawParsedGroup>()
            if (json.has("groups")) {
                val groupsArr = json.getJSONArray("groups")
                for (i in 0 until groupsArr.length()) {
                    val gObj = groupsArr.getJSONObject(i)
                    val gName = gObj.optString("displayName", "Model Quota")
                    val rawDesc = gObj.optString("description", "")

                    val bucketsList = mutableListOf<QuotaBucket>()
                    if (gObj.has("buckets")) {
                        val bArr = gObj.getJSONArray("buckets")
                        for (j in 0 until bArr.length()) {
                            val bObj = bArr.getJSONObject(j)
                            val bId = bObj.optString("bucketId", "bucket-$j")
                            val bName = bObj.optString("displayName", "Limit Remaining")
                            val bWin = bObj.optString("window", "")
                            val bReset = if (bObj.has("resetTime")) sanitizeResetTime(bObj.optString("resetTime")) else null
                            val bDesc = bObj.optString("description", "")
                            val bRem = if (bObj.has("remainingFraction")) bObj.optDouble("remainingFraction", 0.0)
                                else if (bReset != null) 0.0 else 0.0
                            val bDis = bObj.optBoolean("disabled", false)
                            val bSub = formatSubtext(bReset)

                            bucketsList.add(
                                QuotaBucket(
                                    bucketId = bId,
                                    displayName = bName,
                                    window = bWin,
                                    resetTime = bReset,
                                    description = bDesc,
                                    remainingFraction = bRem,
                                    disabled = bDis,
                                    subtext = bSub
                                )
                            )
                        }
                    }

                    parsedGroups.add(RawParsedGroup(displayName = gName, rawDescription = rawDesc, buckets = bucketsList))
                }
            }

            // 2. Associate each model to its best server group
            val assignedModelIds = mutableSetOf<String>()

            fun associateModel(id: String, title: String, provider: String) {
                if (parsedGroups.isEmpty()) return
                var bestGroup: RawParsedGroup? = null
                var bestScore = 0
                for (group in parsedGroups) {
                    val score = groupMatchScore(id, title, provider, group.displayName, group.rawDescription)
                    if (score > bestScore) {
                        bestScore = score
                        bestGroup = group
                    }
                }
                if (bestGroup != null && bestScore > 0) {
                    bestGroup.matchedModelIds.add(id)
                    assignedModelIds.add(id)
                    val cleanT = title.replace(EFFORT_TITLE_REGEX, "").trim()
                    if (cleanT.isNotBlank() && !bestGroup.matchedSharedTitles.contains(cleanT)) {
                        bestGroup.matchedSharedTitles.add(cleanT)
                    }
                }
            }

            if (modelsMap != null) {
                for (id in orderedIds) {
                    if (id.endsWith("-disabled", ignoreCase = true)) continue
                    if (id.startsWith("tab_") || id.startsWith("chat_") || id.contains("embedding")) continue
                    val mObj = modelsMap.optJSONObject(id) ?: continue
                    val title = modelTitle(mObj, id)
                    val prov = modelProviderName(mObj)
                    associateModel(id, title, prov)
                }
            }

            for (cli in decodedCliModels) {
                val prov = cli.provider.ifBlank { AgyModelsService.providerForDisplayName(cli.displayName).ifBlank { "Google" } }
                associateModel(cli.cliId, cli.displayName, prov)
            }

            // 3. Handle unassigned models that have quotaInfo (e.g. Free-tier Gemini models where server only returned 3P group)
            val unassignedModelsWithQuota = mutableListOf<Triple<String, String, JSONObject>>()
            if (modelsMap != null) {
                for (id in orderedIds) {
                    if (id in assignedModelIds) continue
                    if (id.endsWith("-disabled", ignoreCase = true)) continue
                    if (id.startsWith("tab_") || id.startsWith("chat_") || id.contains("embedding")) continue
                    val mObj = modelsMap.optJSONObject(id) ?: continue
                    val title = modelTitle(mObj, id)
                    if (!AgyModelsService.isRealAiModel(id, title)) continue
                    val qi = mObj.optJSONObject("quotaInfo")
                    if (qi != null) {
                        unassignedModelsWithQuota.add(Triple(id, title, mObj))
                    }
                }
            }

            val finalGroupsList = mutableListOf<QuotaGroup>()

            // If there are unassigned models with quotaInfo, dynamically group them by provider (5h window only, matching per-model quotaInfo)
            if (unassignedModelsWithQuota.isNotEmpty()) {
                val byProvider = unassignedModelsWithQuota.groupBy { modelProviderName(it.third) }
                for ((prov, list) in byProvider) {
                    val groupDisplayName = if (prov.equals("Google", ignoreCase = true)) "Gemini Models" else "$prov Models"
                    val groupModelIds = list.map { it.first }.toSet()
                    val groupSharedTitles = list.map { it.second.replace(EFFORT_TITLE_REGEX, "").trim() }.filter { it.isNotBlank() }.distinct()

                    var minRem: Double? = null
                    var minReset: String? = null
                    for (item in list) {
                        val qi = item.third.optJSONObject("quotaInfo") ?: continue
                        val rt = if (qi.has("resetTime")) sanitizeResetTime(qi.optString("resetTime")) else null
                        val rem = when {
                            qi.has("remainingFraction") -> qi.optDouble("remainingFraction")
                            rt != null -> 0.0
                            else -> null
                        }
                        if (rem != null && (minRem == null || rem < minRem!!)) {
                            minRem = rem
                        }
                        if (rt != null && minReset == null) {
                            minReset = rt
                        }
                    }

                    if (minRem != null || minReset != null) {
                        val fraction = minRem ?: 0.0
                        val reset = minReset

                        val syntheticBuckets = listOf(
                            QuotaBucket(
                                bucketId = "${prov.lowercase()}-5h",
                                displayName = "Five Hour Limit Remaining",
                                window = "5h",
                                resetTime = reset,
                                description = if (!reset.isNullOrBlank()) {
                                    "You have used some of your 5-hour limit, it will fully refresh in ${formatResetCountdown(reset)}."
                                } else {
                                    "Resets in 5 hours"
                                },
                                remainingFraction = fraction,
                                disabled = false,
                                subtext = formatSubtext(reset)
                            )
                        )

                        finalGroupsList.add(
                            QuotaGroup(
                                displayName = groupDisplayName,
                                description = "Models within this group: ${groupSharedTitles.joinToString(", ")}",
                                sharedModels = groupSharedTitles,
                                buckets = syntheticBuckets,
                                modelIds = groupModelIds
                            )
                        )
                    }
                }
            }

            // Add server groups
            for (pg in parsedGroups) {
                val desc = if (pg.rawDescription.isNotBlank()) pg.rawDescription
                    else if (pg.matchedSharedTitles.isNotEmpty()) "Models within this group: ${pg.matchedSharedTitles.joinToString(", ")}"
                    else ""

                finalGroupsList.add(
                    QuotaGroup(
                        displayName = pg.displayName,
                        description = desc,
                        sharedModels = pg.matchedSharedTitles,
                        buckets = pg.buckets,
                        modelIds = pg.matchedModelIds
                    )
                )
            }

            // 4. Build picker models
            val pickerModels: List<CliModel> = if (modelsMap != null) {
                buildPickerModels(orderedIds, modelsMap)
            } else {
                if (modelsFetchFailed) {
                    Log.w(TAG, "Model list could not be fetched; no models are listed")
                }
                emptyList()
            }

            // 5. Build availableModels using server group associations & per-model quotaInfo
            val availableModels = mutableListOf<AvailableModelInfo>()
            val seenIds = HashSet<String>()

            if (modelsMap != null) {
                for (k in orderedIds) {
                    if (k.isBlank() || !seenIds.add(k)) continue
                    val mObj = modelsMap.optJSONObject(k) ?: continue
                    val title = modelTitle(mObj, k)
                    if (!AgyModelsService.isRealAiModel(k, title)) continue
                    val tag = mObj.optString("tagTitle", "")
                    val prov = modelProviderName(mObj)

                    val ownerGroup = finalGroupsList.firstOrNull { it.modelIds.contains(k) }
                        ?: finalGroupsList.firstOrNull { group ->
                            group.sharedModels.any { shared ->
                                AvailableModelInfo.normalizeForMatch(shared) == AvailableModelInfo.normalizeForMatch(title)
                            }
                        }

                    val qi = mObj.optJSONObject("quotaInfo")
                    val qiReset = qi?.optString("resetTime")?.takeIf { it.isNotBlank() }
                    val qiRem = when {
                        qi != null && qi.has("remainingFraction") -> qi.optDouble("remainingFraction")
                        qi != null && qiReset != null -> 0.0
                        else -> null
                    }

                    val rem = qiRem ?: ownerGroup?.buckets?.firstOrNull()?.remainingFraction
                    val resetT = qiReset ?: ownerGroup?.buckets?.firstOrNull()?.resetTime

                    availableModels.add(
                        AvailableModelInfo(
                            modelId = k,
                            displayName = title,
                            provider = prov,
                            remainingFraction = rem,
                            resetTime = resetT,
                            availability = if (tag.equals("Unavailable", ignoreCase = true)) ModelAvailability.UNAVAILABLE else ModelAvailability.AVAILABLE,
                            groupName = ownerGroup?.displayName
                        )
                    )
                }
            }

            for (cli in decodedCliModels) {
                if (cli.cliId.isBlank() || !seenIds.add(cli.cliId)) continue
                if (!AgyModelsService.isRealAiModel(cli.cliId, cli.displayName)) continue
                val prov = cli.provider.ifBlank { AgyModelsService.providerForDisplayName(cli.displayName).ifBlank { "Google" } }

                val ownerGroup = finalGroupsList.firstOrNull { it.modelIds.contains(cli.cliId) }
                    ?: finalGroupsList.firstOrNull { group ->
                        group.sharedModels.any { shared ->
                            AvailableModelInfo.normalizeForMatch(shared) == AvailableModelInfo.normalizeForMatch(cli.displayName)
                        }
                    }

                val rem = ownerGroup?.buckets?.firstOrNull()?.remainingFraction
                val resetT = ownerGroup?.buckets?.firstOrNull()?.resetTime

                availableModels.add(
                    AvailableModelInfo(
                        modelId = cli.cliId,
                        displayName = cli.label.ifBlank { cli.displayName },
                        provider = prov,
                        remainingFraction = rem,
                        resetTime = resetT,
                        availability = ModelAvailability.AVAILABLE,
                        groupName = ownerGroup?.displayName
                    )
                )
            }

            val summaryDesc = if (json.has("description")) json.optString("description") else null
            if (finalGroupsList.isNotEmpty()) {
                UserQuotaSummary(
                    groups = finalGroupsList,
                    availableModels = availableModels,
                    description = summaryDesc,
                    modelsFetchFailed = modelsFetchFailed,
                    pickerModels = pickerModels
                )
            } else {
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse quota response: ${e.message}", e)
            null
        }
    }

    private suspend fun fetchFromLocalLanguageServer(context: Context? = null, tier: CodeAssistTier? = null): UserQuotaSummary? {
        val candidates = getCandidateEndpoints(context)
        for ((port, initialCsrf) in candidates) {
            var activeCsrf = initialCsrf
            var respStr: String? = null
            var modelsRespStr: String? = null

            val sc = cachedSslContext
            val allHostsValid = HostnameVerifier { hostname, session -> true }

            try {
                if (sc != null) {
                    val url = URL("https://127.0.0.1:$port/exa.language_server_pb.LanguageServerService/RetrieveUserQuotaSummary")
                    val conn = url.openConnection() as HttpsURLConnection
                    conn.sslSocketFactory = sc.socketFactory
                    conn.hostnameVerifier = allHostsValid
                    conn.requestMethod = "POST"
                    conn.doOutput = true
                    conn.connectTimeout = 4000
                    conn.readTimeout = 4000
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.setRequestProperty("x-codeium-csrf-token", activeCsrf)
                    conn.setRequestProperty("Connect-Protocol-Version", "1")

                    OutputStreamWriter(conn.outputStream).use { it.write("{}"); it.flush() }

                    val code = conn.responseCode
                    if (code in 200..299) {
                        respStr = conn.inputStream.bufferedReader().use { it.readText() }
                    } else {
                        Log.w(TAG, "Local server candidate $port HTTP response: $code")
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Local server candidate $port HttpsURLConnection failed: ${e.message}")
            }

            if (respStr.isNullOrBlank() || !respStr.contains("\"groups\"")) {
                respStr = queryLocalEndpointViaCurl(port, activeCsrf, "RetrieveUserQuotaSummary", "{}", context)
            }

            if (respStr.isNullOrBlank() || !respStr.contains("\"groups\"")) {
                val liveCsrf = fetchCsrfTokenFromPort(port, context)
                if (!liveCsrf.isNullOrBlank() && liveCsrf != activeCsrf) {
                    activeCsrf = liveCsrf
                    persistEndpoint(port, liveCsrf, context)
                    respStr = queryLocalEndpointViaCurl(port, activeCsrf, "RetrieveUserQuotaSummary", "{}", context)
                }
            }

            if (!respStr.isNullOrBlank() && respStr.contains("\"groups\"")) {
                try {
                    if (sc != null) {
                        val urlM = URL("https://127.0.0.1:$port/exa.language_server_pb.LanguageServerService/GetAvailableModels")
                        val connM = urlM.openConnection() as HttpsURLConnection
                        connM.sslSocketFactory = sc.socketFactory
                        connM.hostnameVerifier = allHostsValid
                        connM.requestMethod = "POST"
                        connM.doOutput = true
                        connM.connectTimeout = 4000
                        connM.readTimeout = 4000
                        connM.setRequestProperty("Content-Type", "application/json")
                        connM.setRequestProperty("x-codeium-csrf-token", activeCsrf)
                        connM.setRequestProperty("Connect-Protocol-Version", "1")

                        OutputStreamWriter(connM.outputStream).use { it.write("{\"forceRefresh\": true}"); it.flush() }

                        val codeM = connM.responseCode
                        if (codeM in 200..299) {
                            modelsRespStr = connM.inputStream.bufferedReader().use { it.readText() }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Local server candidate $port GetAvailableModels failed: ${e.message}")
                }

                if (modelsRespStr.isNullOrBlank()) {
                    modelsRespStr = queryLocalEndpointViaCurl(port, activeCsrf, "GetAvailableModels", "{\"forceRefresh\": true}", context)
                }

                var modelsFetchFailed = false
                if (modelsRespStr.isNullOrBlank()) {
                    // FORK: tidak ada lagi fallback ke API Cloud Code langsung dengan
                    // Bearer token. Daftar model diperoleh lewat CLI (AgyModelsService).
                    modelsFetchFailed = true
                    Log.w(TAG, "Local server candidate $port: model list could not be fetched from local GetAvailableModels (direct Cloud Code API fallback removed)")
                }

                val summary = parseQuotaSummaryResponse(respStr, modelsRespStr, tier, modelsFetchFailed, context)
                if (summary != null && summary.groups.isNotEmpty()) {
                    Log.i(TAG, "Successfully loaded live quota from local server on port $port (${summary.groups.size} groups, models: ${summary.availableModels.size})")
                    persistEndpoint(port, activeCsrf, context)
                    return summary
                }
            }
        }
        return null
    }

    // FORK (rombak 2026-12-02): makePostRequestWithFallback / makePostRequest
    // (POST ke API Cloud Code dengan Bearer token) DIHAPUS bersama seluruh
    // pemakaiannya.

    fun restartLocalLanguageServer(context: Context? = null) {
        val candidates = getCandidateEndpoints(context)
        for ((port, csrf) in candidates) {
            try {
                val sc = cachedSslContext ?: continue
                val url = URL("https://127.0.0.1:$port/exa.language_server_pb.LanguageServerService/Restart")
                val conn = url.openConnection() as HttpsURLConnection
                conn.sslSocketFactory = sc.socketFactory
                conn.hostnameVerifier = HostnameVerifier { hostname, session -> true }
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("x-codeium-csrf-token", csrf)
                conn.setRequestProperty("Connect-Protocol-Version", "1")
                OutputStreamWriter(conn.outputStream).use { it.write("{}"); it.flush() }
                val code = conn.responseCode
                Log.i(TAG, "Notified LanguageServer on port $port to restart (HTTP $code)")
            } catch (e: Exception) {

            }
        }
    }

    internal fun convertAgyUsageJsonToQuotaSummary(raw: String): String? {
        return try {
            val jsonStart = raw.indexOf('{')
            if (jsonStart < 0) return null
            val root = JSONObject(raw.substring(jsonStart).trim())
            val data = root.optJSONObject("command")?.optJSONObject("data")
                ?: root.optJSONObject("data")
                ?: root
            val srcGroups = data.optJSONArray("groups") ?: return null
            if (srcGroups.length() == 0) return null

            val outGroups = JSONArray()
            for (i in 0 until srcGroups.length()) {
                val g = srcGroups.optJSONObject(i) ?: continue
                val gName = g.optString("name").ifBlank { g.optString("displayName", "Model Quota") }
                val gDesc = g.optString("description", "")
                val srcBuckets = g.optJSONArray("buckets") ?: JSONArray()
                val outBuckets = JSONArray()
                for (j in 0 until srcBuckets.length()) {
                    val b = srcBuckets.optJSONObject(j) ?: continue
                    val bId = b.optString("id").ifBlank { b.optString("bucketId", "bucket-$j") }
                    val bName = b.optString("name").ifBlank { b.optString("displayName", "Limit Remaining") }
                    val bWin = b.optString("window", "")
                    val bDesc = b.optString("description", "")
                    val rawReset = b.optString("reset_time").ifBlank { b.optString("resetTime", "") }
                    val bReset = sanitizeResetTime(rawReset)
                    val bRem = when {
                        b.has("remaining_fraction") -> b.optDouble("remaining_fraction", 0.0)
                        b.has("remainingFraction") -> b.optDouble("remainingFraction", 0.0)
                        bReset != null -> 0.0
                        else -> 0.0
                    }
                    val bDis = b.optBoolean("disabled", false)

                    val outB = JSONObject().apply {
                        put("bucketId", bId)
                        put("displayName", bName)
                        if (bWin.isNotBlank()) put("window", bWin)
                        if (bDesc.isNotBlank()) put("description", bDesc)
                        if (bReset != null) put("resetTime", bReset)
                        put("remainingFraction", bRem)
                        if (bDis) put("disabled", true)
                    }
                    outBuckets.put(outB)
                }

                val outG = JSONObject().apply {
                    put("displayName", gName)
                    if (gDesc.isNotBlank()) put("description", gDesc)
                    put("buckets", outBuckets)
                }
                outGroups.put(outG)
            }

            if (outGroups.length() == 0) return null
            JSONObject().apply {
                put("groups", outGroups)
                val desc = data.optString("description", "")
                if (desc.isNotBlank()) put("description", desc)
            }.toString()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse agy /usage JSON: ${e.message}")
            null
        }
    }

    private suspend fun fetchFromAgyCliUsage(context: Context, tier: CodeAssistTier? = null): UserQuotaSummary? {
        return try {
            val raw = EngineExecutor.runAgySlashCommandJson(context, "/usage", timeoutMs = 15_000L)
                ?: return null
            val normalizedQuotaJson = convertAgyUsageJsonToQuotaSummary(raw) ?: return null

            // FORK: tidak ada lagi pengambilan daftar model lewat API Cloud Code
            // dengan Bearer token. Model diperoleh lewat CLI (AgyModelsService).
            val modelsRespStr: String? = null

            val summary = parseQuotaSummaryResponse(
                respStr = normalizedQuotaJson,
                modelsRespStr = modelsRespStr,
                tier = tier,
                modelsFetchFailed = modelsRespStr == null,
                context = context
            )
            if (summary != null && summary.groups.isNotEmpty()) {
                Log.i(TAG, "Successfully loaded live quota from agy CLI /usage (${summary.groups.size} groups)")
                summary
            } else {
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load live quota from agy CLI /usage: ${e.message}")
            null
        }
    }

    suspend fun fetchQuotaSummary(context: Context, preloadedTier: CodeAssistTier? = null): UserQuotaSummary? = withContext(Dispatchers.IO) {
        val tier = preloadedTier ?: fetchCodeAssistTier(context)

        val cliSummary = fetchFromAgyCliUsage(context, tier)
        if (cliSummary != null && cliSummary.groups.isNotEmpty()) {
            Log.i(TAG, "Priority 1: Successfully retrieved live quota from agy CLI /usage (${cliSummary.groups.size} groups)")
            return@withContext cliSummary
        }

        val localSummary = fetchFromLocalLanguageServer(context, tier)
        if (localSummary != null && localSummary.groups.isNotEmpty()) {
            Log.i(TAG, "Priority 2: Successfully retrieved live quota from local Language Server (${localSummary.groups.size} groups)")
            return@withContext localSummary
        }

        // FORK (rombak 2026-12-02): prioritas 3 (API Cloud Code langsung dengan
        // Bearer token) DIHAPUS. Bila CLI /usage dan Language Server lokal gagal,
        // kuota dilaporkan tidak tersedia.
        null
    }

    /**
     * FORK (rombak 2026-12-02): tier (PRO/ULTRA/dll) dulu diambil lewat API
     * Cloud Code `loadCodeAssist` dengan Bearer token — jalur itu dihapus, jadi
     * fungsi ini selalu mengembalikan null (tier tidak diketahui). UI sudah
     * menangani tier null sebagai "tidak diketahui".
     */
    suspend fun fetchCodeAssistTier(context: Context): CodeAssistTier? {
        Log.i(TAG, "fetchCodeAssistTier: direct Cloud Code API removed by fork; tier unknown")
        return null
    }
}
