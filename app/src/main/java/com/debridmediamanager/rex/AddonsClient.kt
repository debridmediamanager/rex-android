package com.debridmediamanager.rex

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/** The addon host's management API listens here, on loopback only. */
const val ADDONS_PORT = 32410

/**
 * The secret the running addon host demands on every call: a fresh one each time the app starts
 * the host, handed over in its environment only (never its arguments, which other apps can read).
 */
object AddonsToken {
    const val ENV = "REX_ADDONS_TOKEN"
    @Volatile var current: String? = null
        private set
    fun fresh(): String = ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }.also { current = it }
}

@Serializable data class HostStatus(val version: String = "", val rex: RexLink = RexLink(), val addons: List<Addon> = emptyList())
@Serializable data class RexLink(val url: String = "", val reachable: Boolean = false)
@Serializable data class Addon(
    val id: String, val name: String = id, val version: String = "", val description: String = "",
    val enabled: Boolean = true, val state: String = "idle", val items: Long = 0, val held: Long = 0,
    @SerialName("last_sync") val lastSync: Long? = null, val error: String? = null,
    /**
     * "would_remove" when rex refused the last sync for removing more than half of the titles;
     * "sign_in" when it isn't syncing because nobody is signed in (or the website signed it out);
     * "update" (host 0.9) when it needs an update from its repository before it syncs or signs in again.
     */
    @SerialName("error_kind") val errorKind: String? = null,
    val repo: String? = null, @SerialName("update_available") val updateAvailable: Boolean = false,
    /** The websites the installed copy can reach, and those the offered update could. */
    val hosts: List<String> = emptyList(), @SerialName("update_hosts") val updateHosts: List<String>? = null,
    /** `host:port` the person allowed by typing them into its `host` settings (host 0.7). */
    @SerialName("granted_hosts") val grantedHosts: List<String> = emptyList(),
    /** Labels of the `host` settings the offered update adds (host 0.7); null without an update. */
    @SerialName("update_host_settings") val updateHostSettings: List<String>? = null,
    /** Entries the last sync left out (host 0.6). */
    val warnings: Warnings = Warnings(),
    /** Null for an addon that needs no account, and from a host older than 0.3.0. */
    @SerialName("sign_in") val signIn: SignIn? = null,
    /** Other addons this one works through (host 0.5.0); empty from older hosts. */
    val requires: List<Requirement> = emptyList(),
)
/** How many entries the last sync left out, and the first few messages saying why. */
@Serializable data class Warnings(val count: Long = 0, val first: List<String> = emptyList())
/** One line of an addon's log, at Unix seconds. */
@Serializable data class AddonLogLine(val at: Long = 0, val line: String = "")
@Serializable private data class AddonLog(val lines: List<AddonLogLine> = emptyList())
/** The addon's account on its website. The host watches for the code itself; the app only reads this. */
@Serializable data class SignIn(
    val label: String? = null, val account: String? = null, val pending: PendingSignIn? = null, val error: String? = null,
    /**
     * "code" (none before host 0.5.0). Any other is a kind this host no longer has, such as 0.8's
     * "spotify", reported with `error_kind` "update"; it shows as a code.
     */
    val kind: String? = null,
)
/** A code to enter at [url] before [expiresAt] (Unix seconds). */
@Serializable data class PendingSignIn(val code: String = "", val url: String = "", @SerialName("expires_at") val expiresAt: Long)
/** Another addon this one needs, and why it isn't usable yet: "not installed", "disabled" or "sign in needed". */
@Serializable data class Requirement(val id: String, val ok: Boolean = true, val reason: String? = null)
/** A git repository addons are installed from. */
@Serializable data class Repo(
    val id: String, val url: String, val name: String = "", val description: String = "", val commit: String? = null,
    @SerialName("last_fetch") val lastFetch: Long? = null, val error: String? = null, val addons: JsonElement? = null,
) {
    /** How many addons it offers ("addons" may be the list or its count). */
    val addonCount: Int get() = (addons as? JsonArray)?.size ?: (addons as? JsonPrimitive)?.intOrNull ?: 0
    val displayName: String get() = name.ifBlank { id }

    val offers: List<RepoAddon> by lazy {
        (addons as? JsonArray).orEmpty().filterIsInstance<JsonObject>().map {
            json.decodeFromJsonElement(RepoAddon.serializer(), it)
        }
    }
}
/** An addon a repository offers, and whether this device has it. */
@Serializable data class RepoAddon(
    val id: String, val name: String = id, val version: String = "", val description: String = "",
    val hosts: List<String> = emptyList(), @SerialName("installed_version") val installedVersion: String? = null,
    @SerialName("update_available") val updateAvailable: Boolean = false,
    @SerialName("installed_hosts") val installedHosts: List<String>? = null,
    /** The repository the installed copy came from; null for the copy built into the app. */
    @SerialName("installed_repo") val installedRepo: String? = null,
    /** False when it needs a newer addon host than this app carries; installing it is refused. */
    val compatible: Boolean = true,
)
@Serializable data class ConfigField(
    val key: String, val label: String = key, val type: String = "text",
    val default: JsonElement? = null, val required: Boolean = false,
    /** A line to show with the field (host 0.6). */
    val help: String? = null,
    /** A `select`'s choices: show the label, send the value. */
    val options: List<SelectOption> = emptyList(),
)
@Serializable data class SelectOption(val value: String, val label: String = value)

/**
 * An addon's settings as its manifest declares them, with what is set now (secrets masked), and how
 * many of its titles the person deleted in a Plex app (rex keeps them out until they come back).
 */
data class AddonSettings(val name: String, val fields: List<ConfigField>, val values: Map<String, JsonElement>, val deleted: Long = 0,
    val hosts: List<String> = emptyList(), val grantedHosts: List<String> = emptyList())

class ApiFailure(val status: Int, message: String) : IOException(message)

private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
private val jsonType = "application/json".toMediaType()

/** The addon host's management API (rex-addons `--listen`). Every call blocks: run it off the main thread. */
class AddonsClient(
    base: String = "http://127.0.0.1:$ADDONS_PORT",
    private val http: OkHttpClient = OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build(),
    private val token: () -> String? = { AddonsToken.current },
) {
    private val base = base.toHttpUrl()
    // Adding and refreshing a repository both wait for the host to fetch it.
    private val patient by lazy { http.newBuilder().readTimeout(120, TimeUnit.SECONDS).build() }

    fun status(): HostStatus = json.decodeFromString(call("GET", url("api", "status")))

    fun addon(id: String): Addon = json.decodeFromString(call("GET", url("api", "addons", id)))
    /** Starts (or restarts) a sign-in; the answer carries the code in `sign_in.pending`. */
    fun signIn(id: String): Addon = json.decodeFromString(call("POST", url("api", "addons", id, "sign-in"), JsonObject(emptyMap())))
    /** Signs out, or drops a code nobody entered. */
    fun signOut(id: String): Addon = json.decodeFromString(call("DELETE", url("api", "addons", id, "sign-in")))

    fun settings(id: String): AddonSettings {
        val answer = json.parseToJsonElement(call("GET", url("api", "addons", id))).jsonObject
        // The manifest as installed declares the fields; "config" holds each one's value now
        // (saved or default, a saved secret masked).
        val manifest = answer["manifest"]?.jsonObject ?: JsonObject(emptyMap())
        return AddonSettings(
            (manifest["name"] as? JsonPrimitive)?.contentOrNull ?: id,
            (manifest["config"] as? JsonArray).orEmpty().map { json.decodeFromJsonElement(ConfigField.serializer(), it) },
            (answer["config"] as? JsonObject).orEmpty().filterValues { it !is JsonNull },
            (answer["deleted"] as? JsonPrimitive)?.longOrNull ?: 0,
            strings(answer["hosts"]), strings(answer["granted_hosts"]))
    }
    private fun strings(element: JsonElement?) = (element as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

    /** The addon's last [lines] log lines, oldest first, secrets masked by the host. */
    fun log(id: String, lines: Int = 300): List<AddonLogLine> =
        json.decodeFromString(AddonLog.serializer(), call("GET", url("api", "addons", id, "log").newBuilder().addQueryParameter("lines", "$lines").build())).lines
    /** Brings back the titles the person deleted in a Plex app, and syncs. */
    fun restore(id: String) { call("POST", url("api", "addons", id, "restore"), JsonObject(emptyMap())) }

    fun repos(): List<Repo> = json.decodeFromString(call("GET", url("api", "repos")))
    /** Adds a repository by its git link; the host answers why when it refuses one. */
    fun addRepo(link: String): Repo = json.decodeFromString(call("POST", url("api", "repos"), buildJsonObject { put("url", link) }, patient))
    /** Its installed addons stay, without further updates. */
    fun removeRepo(id: String) { call("DELETE", url("api", "repos", id)) }
    fun refreshRepo(id: String): Repo =
        json.decodeFromString(call("POST", url("api", "repos", id, "refresh"), JsonObject(emptyMap()), patient))
    fun repoAddons(id: String): List<RepoAddon> = json.decodeFromString(call("GET", url("api", "repos", id, "addons")))
    /** Installs an addon from a repository, or updates it when it is installed already. */
    fun install(repo: String, addon: String) {
        call("POST", url("api", "addons"), buildJsonObject { put("repo", repo); put("addon", addon) })
    }
    fun remove(id: String) { call("DELETE", url("api", "addons", id)) }
    fun configure(id: String, values: JsonObject) { call("PUT", url("api", "addons", id, "config"), values) }
    /** [force] lets the sync remove more than half of the addon's titles, which rex otherwise refuses. */
    fun sync(id: String, force: Boolean = false) {
        call("POST", url("api", "addons", id, "sync"), buildJsonObject { if (force) put("force", true) })
    }
    fun enable(id: String, enabled: Boolean) {
        call("POST", url("api", "addons", id, "enabled"), buildJsonObject { put("enabled", enabled) })
    }

    private fun url(vararg segments: String): HttpUrl =
        base.newBuilder().apply { segments.forEach(::addPathSegment) }.build()

    private fun call(method: String, url: HttpUrl, body: JsonObject? = null, http: OkHttpClient = this.http): String {
        val request = Request.Builder().url(url).method(method, body?.toString()?.toRequestBody(jsonType))
            .apply { token()?.let { header("Authorization", "Bearer $it") } }.build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                // The host says what went wrong in {"error": "..."}; anything else gets the status.
                val reason = runCatching { json.parseToJsonElement(text).jsonObject["error"]?.jsonPrimitive?.contentOrNull }.getOrNull()
                throw ApiFailure(response.code, reason ?: "The addon host answered ${response.code}")
            }
            return text
        }
    }
}

internal fun Addon.repositoryUpdate(repos: List<Repo>): RepoAddon? =
    repos.firstOrNull { it.id == repo }?.offers?.firstOrNull { it.id == id && it.updateAvailable }

internal fun AddonsClient.refreshNotice(repos: List<Repo>, success: String): String {
    val failures = repos.mapNotNull { repo ->
        // A failed fetch can still return HTTP 200 with an error on the repository.
        val reason = runCatching { refreshRepo(repo.id).error?.takeIf(String::isNotBlank) }
            .getOrElse { it.message ?: "The addon host didn't answer." }
        reason?.let { "Couldn't refresh ${repo.displayName} ($it)." }
    }
    return if (failures.isEmpty()) success else failures.joinToString("\n")
}

/**
 * What a person typed as a repository, as the https link the host clones: a short
 * `github.com/user/repo` or even `user/repo` (GitHub) saves typing it all with a remote.
 */
fun repoLink(typed: String): String? {
    val text = typed.trim().removeSuffix("/")
    if (text.isEmpty() || text.any(Char::isWhitespace)) return null
    return when {
        text.startsWith("https://") -> text
        text.contains("://") -> null
        text.split('/').let { it.size == 2 && '.' !in it[0] && it.all(String::isNotEmpty) } -> "https://github.com/$text"
        '.' in text.substringBefore('/') && '/' in text -> "https://$text"
        else -> null
    }
}
