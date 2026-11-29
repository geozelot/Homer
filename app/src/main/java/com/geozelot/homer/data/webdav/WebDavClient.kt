package com.geozelot.homer.data.webdav

import android.util.Xml
import com.geozelot.homer.data.auth.CredentialStore
import com.geozelot.homer.data.auth.NextcloudCredentials
import com.geozelot.homer.data.auth.WebDavKind
import com.geozelot.homer.data.runCatchingUnlessCancelled
import com.geozelot.homer.di.Authed
import java.net.URI
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xmlpull.v1.XmlPullParser

/**
 * Minimal Nextcloud WebDAV client: PROPFIND (directory listing) and ranged GET URL
 * construction. Uses the authenticated OkHttp client so Basic auth is injected.
 *
 * Paths passed in and returned are relative to the user's files root
 * (`/remote.php/dav/files/<user>/`). Streaming/seek during playback is handled later
 * by Media3's OkHttpDataSource, which honors HTTP Range on these same URLs.
 */
class WebDavClient @Inject constructor(
    @Authed private val client: OkHttpClient,
    private val credentialStore: CredentialStore,
) {
    /** Lists the immediate children of [relativePath] (plus the collection itself). */
    suspend fun propfind(relativePath: String, depth: Int = 1): List<DavResource> =
        withContext(Dispatchers.IO) {
            val credentials = credentialStore.awaitCredentials() ?: throw NotAuthenticatedException()
            val url = urlFor(credentials, relativePath)
            val body = PROPFIND_BODY.toRequestBody("application/xml; charset=utf-8".toMediaType())
            val request = Request.Builder()
                .url(url)
                .header("Depth", depth.toString())
                .method("PROPFIND", body)
                .build()

            client.newCall(request).execute().use { response ->
                if (response.code == 401) throw HttpStatusException(401, "Unauthorized (401) — app password may be revoked")
                if (response.code != 207) throw HttpStatusException(response.code, "PROPFIND failed: HTTP ${response.code}")
                val stream = response.body.byteStream()
                parseMultistatus(stream, credentials)
            }
        }

    /**
     * Downloads a small text file (e.g. the `.homer` manifest). Null if it doesn't exist.
     * Pass [credentials] to target a specific backend (e.g. the sync account for private
     * progress, which may differ from the library backend); null uses the library backend
     * and the shared auth interceptor.
     */
    suspend fun getText(relativePath: String, credentials: NextcloudCredentials? = null): DavFile? =
        when (val read = readText(relativePath, ifNoneMatch = null, credentials = credentials)) {
            is DavRead.Body -> DavFile(read.content, read.etag)
            DavRead.Absent -> null
            // Unreachable without an ifNoneMatch, but map it defensively rather than throwing.
            DavRead.NotModified -> null
        }

    /**
     * Conditional read: when [ifNoneMatch] is a previously-returned ETag the server answers `304`
     * with **no body** if nothing changed, and the caller keeps using the copy it already has.
     * This is what stops "download the whole document to discover it's identical", which is how a
     * sync of a few changed bytes used to cost a full manifest transfer every time.
     */
    suspend fun readText(
        relativePath: String,
        ifNoneMatch: String? = null,
        credentials: NextcloudCredentials? = null,
    ): DavRead = withContext(Dispatchers.IO) {
        val creds = credentials ?: credentialStore.awaitCredentials() ?: throw NotAuthenticatedException()
        val builder = Request.Builder()
            .url(urlFor(creds, relativePath))
            // Force an uncompressed response: gzip proxies (Apache mod_deflate) mangle the
            // ETag (append "-gzip" / mark it weak), which then fails every If-Match write.
            .header("Accept-Encoding", "identity")
            .get()
        ifNoneMatch?.let { builder.header("If-None-Match", it) }
        builder.applyAuth(credentials)
        client.newCall(builder.build()).execute().use { response ->
            when {
                response.code == 304 -> DavRead.NotModified
                response.code == 404 -> DavRead.Absent
                response.isSuccessful -> DavRead.Body(response.body.string(), response.header("ETag"))
                else -> throw HttpStatusException(response.code, "GET failed: HTTP ${response.code}")
            }
        }
    }

    /**
     * Whether [relativePath] exists, using a Depth-0 PROPFIND — a few hundred bytes. Existence used
     * to be tested by GETting the whole document, which meant a multi-megabyte catalog download to
     * answer a boolean on every app start.
     */
    suspend fun exists(relativePath: String, credentials: NextcloudCredentials? = null): Boolean {
        val creds = credentials ?: credentialStore.awaitCredentials() ?: return false
        return statusOf(relativePath, creds) == 207
    }

    /**
     * Uploads [content] to [relativePath]. When [ifMatch] is set, the write only succeeds if
     * the server's ETag still matches (optimistic concurrency) — otherwise [PreconditionFailedException].
     * [ifNoneMatch] = `"*"` is the mirror image, for creating a file only if nobody beat us to it.
     * Returns the new ETag if the server reported one.
     */
    suspend fun putText(
        relativePath: String,
        content: String,
        ifMatch: String? = null,
        credentials: NextcloudCredentials? = null,
        /** `"*"` makes the write conditional on the file NOT existing — a safe create. */
        ifNoneMatch: String? = null,
    ): String? =
        withContext(Dispatchers.IO) {
            val creds = credentials ?: credentialStore.awaitCredentials() ?: throw NotAuthenticatedException()
            val body = content.toRequestBody("application/json; charset=utf-8".toMediaType())
            val builder = Request.Builder().url(urlFor(creds, relativePath)).put(body)
            ifMatch?.let { builder.header("If-Match", it) }
            ifNoneMatch?.let { builder.header("If-None-Match", it) }
            builder.applyAuth(credentials)
            client.newCall(builder.build()).execute().use { response ->
                when {
                    response.code == 412 -> throw PreconditionFailedException()
                    response.isSuccessful -> response.header("ETag")
                    else -> throw HttpStatusException(response.code, "PUT failed: HTTP ${response.code}")
                }
            }
        }

    /**
     * Best-effort Nextcloud owner login of [relativePath] via the `oc:owner-id` DAV property
     * (Depth 0). Null if the server doesn't expose it or on any error — callers fall back to a
     * claim-based owner. Nextcloud-specific; other backends simply return null.
     */
    suspend fun fetchOwnerId(relativePath: String): String? = withContext(Dispatchers.IO) {
        val credentials = credentialStore.awaitCredentials() ?: return@withContext null
        try {
            val body = OWNER_PROPFIND_BODY.toRequestBody("application/xml; charset=utf-8".toMediaType())
            val request = Request.Builder()
                .url(urlFor(credentials, relativePath))
                .header("Depth", "0")
                .method("PROPFIND", body)
                .build()
            client.newCall(request).execute().use { response ->
                if (response.code != 207) {
                    // Log.d (stripped from release): the path names a library folder.
                    android.util.Log.d(TAG, "owner probe '$relativePath': HTTP ${response.code}")
                    return@use null
                }
                val text = response.body.string()
                // Match any namespace prefix: <oc:owner-id>login</oc:owner-id>.
                val owner = Regex("owner-id[^>]*>([^<]+)<").find(text)
                    ?.groupValues?.getOrNull(1)?.trim()?.ifBlank { null }
                // Log.d only (stripped from release): owner is an account name, and the raw body
                // can carry share metadata — neither should reach the release log.
                android.util.Log.d(TAG, if (owner != null) "owner-id resolved for '$relativePath'" else "owner-id absent for '$relativePath'")
                owner
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "owner probe failed", e)
            null
        }
    }

    /** Downloads a binary file (e.g. a cached cover). Null if it doesn't exist. */
    suspend fun getBytes(relativePath: String): ByteArray? = withContext(Dispatchers.IO) {
        val credentials = credentialStore.awaitCredentials() ?: throw NotAuthenticatedException()
        val request = Request.Builder()
            .url(urlFor(credentials, relativePath))
            .header("Accept-Encoding", "identity")
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            when {
                response.code == 404 -> null
                response.isSuccessful -> response.body.bytes()
                else -> throw HttpStatusException(response.code, "GET failed: HTTP ${response.code}")
            }
        }
    }

    /** Uploads binary [bytes] to [relativePath] (overwrites). */
    suspend fun putBytes(
        relativePath: String,
        bytes: ByteArray,
        contentType: String = "application/octet-stream",
    ): Unit = withContext(Dispatchers.IO) {
        val credentials = credentialStore.awaitCredentials() ?: throw NotAuthenticatedException()
        val body = bytes.toRequestBody(contentType.toMediaType())
        val request = Request.Builder().url(urlFor(credentials, relativePath)).put(body).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw HttpStatusException(response.code, "PUT failed: HTTP ${response.code}")
        }
    }

    /**
     * Whether this device can actually write into [dirPath] — established by writing.
     *
     * The obvious test is MKCOL on the directory, and it is wrong in the one case that matters.
     * [mkcol] treats `405 Method Not Allowed` as success, because for creating a directory
     * "it is already there" is the same outcome as "I made it" — but as a *permission* test 405
     * means only that the collection exists, and a server answers it before considering whether
     * the caller may write. So a read-only share of a library that already has its `.homer`
     * directory — which is every library with an index in it, the commonest thing there is —
     * reported itself as writable, and the device went on to promise publishing it could not do.
     *
     * A PUT is the honest question, because it is the thing being asked about. The MKCOL stays as
     * a first step: the probe file needs somewhere to go, and a refusal there is already an answer.
     * The file is zero bytes, hidden, inside Homer's own directory, and overwritten rather than
     * accumulated.
     */
    suspend fun canWrite(dirPath: String, credentials: NextcloudCredentials? = null): Boolean {
        val reachable = runCatchingUnlessCancelled { mkcol(dirPath, credentials) }.isSuccess
        if (!reachable) return false
        return runCatchingUnlessCancelled {
            putText("$dirPath/$WRITE_PROBE_FILE", "", credentials = credentials)
            true
        }.getOrDefault(false)
    }

    /** Creates a collection (directory); a no-op if it already exists. */
    suspend fun mkcol(relativePath: String, credentials: NextcloudCredentials? = null): Unit = withContext(Dispatchers.IO) {
        val creds = credentials ?: credentialStore.awaitCredentials() ?: throw NotAuthenticatedException()
        val builder = Request.Builder().url(urlFor(creds, relativePath)).method("MKCOL", null)
        builder.applyAuth(credentials)
        client.newCall(builder.build()).execute().use { response ->
            // 201 = created, 405 = already exists; both are fine.
            if (response.code != 201 && response.code != 405) {
                throw HttpStatusException(response.code, "MKCOL failed: HTTP ${response.code}")
            }
        }
    }

    /**
     * When [explicit] credentials are supplied, attach Basic auth inline so the request targets
     * that backend regardless of the library-scoped [com.geozelot.homer.data.auth.AuthInterceptor]
     * (which only knows the library host/identity). A null means "use the interceptor".
     */
    private fun Request.Builder.applyAuth(explicit: NextcloudCredentials?) {
        if (explicit != null) header("Authorization", Credentials.basic(explicit.loginName, explicit.appPassword, Charsets.UTF_8))
    }

    /**
     * The HTTP status of a Depth-0 PROPFIND on [relativePath] using [credentials], or 0 on a
     * network error. Used to validate a backend before saving it: 207 = reachable, 401 = missing/
     * wrong password, 404 = no such share/path.
     */
    suspend fun statusOf(relativePath: String, credentials: NextcloudCredentials): Int = withContext(Dispatchers.IO) {
        val body = PROPFIND_BODY.toRequestBody("application/xml; charset=utf-8".toMediaType())
        val builder = Request.Builder()
            .url(urlFor(credentials, relativePath))
            .header("Depth", "0")
            .method("PROPFIND", body)
        builder.applyAuth(credentials)
        runCatching { client.newCall(builder.build()).execute().use { it.code } }.getOrDefault(0)
    }

    /**
     * Absolute URL for [relativePath], correctly percent-encoded per segment. The dav base depends
     * on the credential kind: an account mounts at `remote.php/dav/files/<login>`, a public share at
     * `public.php/dav/files/<token>` (the share root). Both then append the relative path.
     */
    fun urlFor(credentials: NextcloudCredentials, relativePath: String): HttpUrl {
        val builder = credentials.serverUrl.toHttpUrl().newBuilder()
        when (credentials.kind) {
            WebDavKind.ACCOUNT -> builder.addPathSegments("remote.php/dav/files").addPathSegment(credentials.loginName)
            WebDavKind.SHARE -> builder.addPathSegments("public.php/dav/files").addPathSegment(credentials.loginName)
        }
        relativePath.split('/').filter { it.isNotEmpty() }.forEach { builder.addPathSegment(it) }
        return builder.build()
    }

    /**
     * Builds a file URL from a **library-root-relative** path by prepending [libraryRoot]
     * (the current account's mount path of the library). Empty segments are dropped, so a
     * blank root or stray slashes are harmless.
     */
    fun urlFor(credentials: NextcloudCredentials, libraryRoot: String, relativePath: String): HttpUrl =
        urlFor(credentials, "$libraryRoot/$relativePath")

    private fun parseMultistatus(
        stream: java.io.InputStream,
        credentials: NextcloudCredentials,
    ): List<DavResource> {
        val results = mutableListOf<DavResource>()
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(stream, null)

        var href: String? = null
        var isCollection = false
        var length: Long? = null
        var lastModified: Long? = null
        var contentType: String? = null
        var etag: String? = null

        // Per-propstat scratch, committed only when its status is 2xx.
        var propStatus = 0
        var tCollection = false
        var tLength: Long? = null
        var tLastModified: Long? = null
        var tContentType: String? = null
        var tEtag: String? = null

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "response" -> {
                        href = null; isCollection = false
                        length = null; lastModified = null; contentType = null; etag = null
                    }
                    "propstat" -> {
                        propStatus = 0; tCollection = false
                        tLength = null; tLastModified = null; tContentType = null; tEtag = null
                    }
                    "collection" -> tCollection = true
                    "href" -> href = parser.nextText().trim()
                    "getcontentlength" -> tLength = parser.nextText().trim().toLongOrNull()
                    "getlastmodified" -> tLastModified = parseHttpDate(parser.nextText().trim())
                    "getcontenttype" -> tContentType = parser.nextText().trim().ifEmpty { null }
                    "getetag" -> tEtag = parser.nextText().trim().trim('"').ifEmpty { null }
                    "status" -> propStatus = parseStatusCode(parser.nextText())
                }

                XmlPullParser.END_TAG -> when (parser.name) {
                    "propstat" -> if (propStatus in 200..299) {
                        if (tCollection) isCollection = true
                        tLength?.let { length = it }
                        tLastModified?.let { lastModified = it }
                        tContentType?.let { contentType = it }
                        tEtag?.let { etag = it }
                    }
                    "response" -> {
                        val relative = href?.let { relativePathFromHref(it, credentials) }
                        if (relative != null) {
                            results += DavResource(
                                path = relative,
                                isCollection = isCollection,
                                contentLength = length,
                                lastModifiedMs = lastModified,
                                contentType = contentType,
                                etag = etag,
                            )
                        }
                    }
                }
            }
            event = parser.next()
        }
        return results
    }

    companion object {
        /**
         * The file [canWrite] writes to find out whether it can.
         *
         * Named and fixed rather than random, so repeated probes overwrite one file instead of
         * leaving a trail of them in somebody else's folder.
         */
        private const val WRITE_PROBE_FILE = ".write-probe"

        private const val PROPFIND_BODY =
            """<?xml version="1.0" encoding="utf-8"?>""" +
                """<d:propfind xmlns:d="DAV:"><d:prop>""" +
                """<d:resourcetype/><d:getcontentlength/><d:getlastmodified/>""" +
                """<d:getcontenttype/><d:getetag/>""" +
                """</d:prop></d:propfind>"""

        private const val OWNER_PROPFIND_BODY =
            """<?xml version="1.0" encoding="utf-8"?>""" +
                """<d:propfind xmlns:d="DAV:" xmlns:oc="http://owncloud.org/ns">""" +
                """<d:prop><oc:owner-id/></d:prop></d:propfind>"""

        private const val TAG = "HomerDav"
        private const val FILES_MARKER = "/remote.php/dav/files/"
        private const val SHARE_MARKER = "/public.php/dav/files/"

        /**
         * Converts a (percent-encoded, server-absolute) href into a path relative to the files
         * root. The marker depends on the credential kind (account vs public share). Returns `null`
         * when the marker isn't present, or empty string for the files root itself.
         */
        fun relativePathFromHref(href: String, credentials: NextcloudCredentials): String? {
            val decoded = runCatching { URI(href).path }.getOrNull() ?: href
            val marker = if (credentials.kind == WebDavKind.SHARE) SHARE_MARKER else FILES_MARKER
            val idx = decoded.indexOf(marker)
            if (idx < 0) return null
            // Skip the marker and the account-login / share-token segment.
            val afterFiles = decoded.substring(idx + marker.length)
            val rel = afterFiles.substringAfter('/', missingDelimiterValue = "").trim('/')
            // A well-formed Nextcloud href never contains dot segments. Reject any that do so a
            // malicious/compromised server can't smuggle a `..` path that, once used as a download
            // relative path, would escape Homer's storage sandbox on write.
            if (rel.split('/').any { it == ".." || it == "." }) return null
            return rel
        }

        private fun parseStatusCode(status: String): Int =
            status.trim().split(' ').getOrNull(1)?.toIntOrNull() ?: 0

        /**
         * A `getlastmodified` value as epoch milliseconds, or null when it is not a date.
         *
         * RFC 1123 — "Mon, 06 Oct 2026 10:00:00 GMT" — which is what Nextcloud and every other
         * WebDAV server sends here. One formatter for the whole process: `DateTimeFormatter` is
         * immutable and thread-safe, where the `SimpleDateFormat` this replaces is neither and was
         * therefore built afresh for every resource of every listing, which on a crawl of a large
         * library is tens of thousands of them.
         *
         * "UTC" is accepted as well as "GMT". The RFC says GMT and the formatter holds it to that;
         * the old parser took any zone name, and a server that ever wrote UTC would otherwise lose
         * every modification time it reports.
         */
        internal fun parseHttpDate(value: String): Long? = try {
            val normalised = if (value.endsWith(" UTC")) value.dropLast(3) + "GMT" else value
            ZonedDateTime.parse(normalised, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            null
        }
    }
}
