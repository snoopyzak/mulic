package com.metrolist.desktop.mulic

import com.metrolist.shared.BuildConfig
import com.metrolist.shared.mulic.MulicDriveRestClient
import com.metrolist.shared.network.sharedOkHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.Request
import java.awt.Desktop
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

@Serializable
private data class GoogleTokenResponseDto(
    @SerialName("access_token") val accessToken: String? = null,
    @SerialName("expires_in") val expiresIn: Long = 3_600L,
    @SerialName("refresh_token") val refreshToken: String? = null,
    val error: String? = null,
    @SerialName("error_description") val errorDescription: String? = null,
)

/**
 * Desktop OAuth 2.0 loopback flow with PKCE (S256) using a plain JDK [ServerSocket].
 * Does not depend on `jdk.httpserver`, which is excluded from the jlink runtime.
 */
internal object MulicDesktopDriveAuth {
    private const val AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"
    private const val TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
    private const val REVOKE_ENDPOINT = "https://oauth2.googleapis.com/revoke"
    private const val EMAIL_SCOPE = "https://www.googleapis.com/auth/userinfo.email"
    private const val CALLBACK_PATH = "/oauth2callback"
    private const val CALLBACK_TIMEOUT_MS = 180_000
    private const val REQUEST_TIMEOUT_MS = 2_000
    private const val SIGN_IN_TIMEOUT_MESSAGE = "Timed out waiting for Google sign-in in your browser."

    private val json = Json { ignoreUnknownKeys = true }
    private val client by lazy { sharedOkHttpClient.newBuilder().build() }
    private val random = SecureRandom()

    @Volatile
    private var cachedAccessToken: String? = null

    @Volatile
    private var accessTokenExpiryMs: Long = 0L

    private fun clientId(): String =
        BuildConfig.MULIC_DRIVE_DESKTOP_CLIENT_ID
            .ifBlank { System.getenv("MULIC_DRIVE_DESKTOP_CLIENT_ID").orEmpty() }
            .trim()

    private fun clientSecret(): String =
        BuildConfig.MULIC_DRIVE_DESKTOP_CLIENT_SECRET
            .ifBlank { System.getenv("MULIC_DRIVE_DESKTOP_CLIENT_SECRET").orEmpty() }
            .trim()

    fun isConfigured(): Boolean = clientId().isNotBlank() && clientSecret().isNotBlank()

    suspend fun signInWithBrowser(selectAccount: Boolean = false): String =
        withContext(Dispatchers.IO) {
            val id = clientId()
            val secret = clientSecret()
            if (id.isBlank() || secret.isBlank()) {
                throw IOException("Desktop Google Drive OAuth is not configured in this build.")
            }

            val verifier = randomUrlSafe(32)
            val challenge = sha256Base64Url(verifier)
            val state = randomUrlSafe(16)

            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { serverSocket ->
                serverSocket.soTimeout = CALLBACK_TIMEOUT_MS
                val redirectUri = "http://127.0.0.1:${serverSocket.localPort}$CALLBACK_PATH"
                val scope = "${MulicDriveRestClient.DRIVE_APPDATA_SCOPE} $EMAIL_SCOPE"
                val authUrl =
                    buildString {
                        append(AUTH_ENDPOINT)
                        append("?client_id=").append(urlEncode(id))
                        append("&redirect_uri=").append(urlEncode(redirectUri))
                        append("&response_type=code")
                        append("&scope=").append(urlEncode(scope))
                        append("&access_type=offline")
                        append("&prompt=").append(urlEncode(if (selectAccount) "select_account consent" else "consent"))
                        append("&state=").append(urlEncode(state))
                        append("&code_challenge=").append(urlEncode(challenge))
                        append("&code_challenge_method=S256")
                    }

                if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                    throw IOException("Could not open system browser for Google sign-in.")
                }
                Desktop.getDesktop().browse(URI(authUrl))

                val code = awaitAuthCode(serverSocket, expectedState = state)
                val tokenResponse =
                    exchangeToken(
                        FormBody
                            .Builder()
                            .add("client_id", id)
                            .add("client_secret", secret)
                            .add("code", code)
                            .add("code_verifier", verifier)
                            .add("grant_type", "authorization_code")
                            .add("redirect_uri", redirectUri)
                            .build(),
                    )
                val accessToken =
                    tokenResponse.accessToken?.takeIf(String::isNotBlank)
                        ?: throw IOException("Google did not return an access token.")
                val refreshToken =
                    tokenResponse.refreshToken?.takeIf(String::isNotBlank)
                        ?: (if (selectAccount) null else MulicDesktopDrivePrefs.refreshToken)
                        ?: throw IOException("Google did not return a refresh token. Please try connecting again.")

                cachedAccessToken = accessToken
                accessTokenExpiryMs = System.currentTimeMillis() + (tokenResponse.expiresIn - 60L).coerceAtLeast(30L) * 1_000L
                MulicDesktopDrivePrefs.refreshToken = refreshToken
                MulicDriveRestClient.fetchUserEmail(accessToken)
            }
        }

    suspend fun getValidAccessToken(forceRefresh: Boolean = false): String =
        withContext(Dispatchers.IO) {
            val existing = cachedAccessToken
            if (!forceRefresh && !existing.isNullOrBlank() && System.currentTimeMillis() < accessTokenExpiryMs) {
                return@withContext existing
            }
            val refreshToken =
                MulicDesktopDrivePrefs.refreshToken
                    ?: throw IOException("Google Drive session expired. Please reconnect your account.")
            val id = clientId()
            val secret = clientSecret()
            if (id.isBlank() || secret.isBlank()) {
                throw IOException("Desktop Google Drive OAuth is not configured in this build.")
            }
            val tokenResponse =
                exchangeToken(
                    FormBody
                        .Builder()
                        .add("client_id", id)
                        .add("client_secret", secret)
                        .add("refresh_token", refreshToken)
                        .add("grant_type", "refresh_token")
                        .build(),
                )
            val accessToken =
                tokenResponse.accessToken?.takeIf(String::isNotBlank)
                    ?: throw IOException("Google Drive token refresh failed. Please reconnect your account.")
            cachedAccessToken = accessToken
            accessTokenExpiryMs = System.currentTimeMillis() + (tokenResponse.expiresIn - 60L).coerceAtLeast(30L) * 1_000L
            accessToken
        }

    /** Forgets the account on this device and returns its token for [revoke]. */
    fun signOut(): String? {
        val token = MulicDesktopDrivePrefs.refreshToken ?: cachedAccessToken
        cachedAccessToken = null
        accessTokenExpiryMs = 0L
        MulicDesktopDrivePrefs.refreshToken = null
        return token
    }

    suspend fun revoke(token: String) {
        withContext(Dispatchers.IO) {
            runCatching {
                val request =
                    Request
                        .Builder()
                        .url(REVOKE_ENDPOINT)
                        .post(FormBody.Builder().add("token", token).build())
                        .build()
                client.newCall(request).execute().close()
            }
        }
    }

    private fun awaitAuthCode(
        serverSocket: ServerSocket,
        expectedState: String,
    ): String {
        val (socket, rawPath) = awaitCallback(serverSocket)
        socket.use { conn ->
            val query = rawPath.substringAfter("?", missingDelimiterValue = "")
            val params = parseQuery(query)
            val error = params["error"]
            val code = params["code"]
            val receivedState = params["state"]

            val (status, message) =
                when {
                    !error.isNullOrBlank() -> "400 Bad Request" to "Google sign-in was cancelled or denied ($error)."
                    receivedState != expectedState -> "400 Bad Request" to "Invalid OAuth state. Please try connecting again."
                    code.isNullOrBlank() -> "400 Bad Request" to "Missing authorization code."
                    else -> "200 OK" to "Connected to Mulic! You can close this browser tab."
                }
            val html =
                "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>Mulic</title></head>" +
                    "<body style=\"font-family:system-ui,sans-serif;background:#09090b;color:#fafafa;" +
                    "display:flex;align-items:center;justify-content:center;height:100vh;margin:0;\">" +
                    "<div style=\"text-align:center;padding:32px;border:1px solid #27272a;border-radius:16px;\">" +
                    "<h2 style=\"margin:0 0 8px;\">Mulic</h2><p style=\"color:#a1a1aa;margin:0;\">$message</p>" +
                    "</div></body></html>"
            val bodyBytes = html.toByteArray(Charsets.UTF_8)
            val response =
                "HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\n" +
                    "Content-Length: ${bodyBytes.size}\r\nConnection: close\r\n\r\n"
            val out = conn.getOutputStream()
            out.write(response.toByteArray(Charsets.US_ASCII))
            out.write(bodyBytes)
            out.flush()

            if (status != "200 OK") {
                throw IOException(message)
            }
            return code.orEmpty()
        }
    }

    /** Browsers may open idle connections or ask for a favicon first, so only the callback itself ends the wait. */
    internal fun awaitCallback(serverSocket: ServerSocket): Pair<Socket, String> {
        val deadline = System.nanoTime() + serverSocket.soTimeout * 1_000_000L
        while (true) {
            val remainingMs = ((deadline - System.nanoTime()) / 1_000_000L).toInt()
            if (remainingMs <= 0) throw IOException(SIGN_IN_TIMEOUT_MESSAGE)
            serverSocket.soTimeout = remainingMs
            val socket =
                try {
                    serverSocket.accept()
                } catch (e: SocketTimeoutException) {
                    throw IOException(SIGN_IN_TIMEOUT_MESSAGE, e)
                }
            val path =
                try {
                    socket.soTimeout = REQUEST_TIMEOUT_MS
                    BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                        .readLine()
                        ?.split(" ")
                        ?.getOrNull(1)
                } catch (_: IOException) {
                    null
                }
            if (path != null && path.substringBefore("?") == CALLBACK_PATH) return socket to path
            socket.use {
                if (path != null) {
                    runCatching {
                        it.getOutputStream().write(
                            "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII),
                        )
                    }
                }
            }
        }
    }

    private fun exchangeToken(body: FormBody): GoogleTokenResponseDto {
        val request =
            Request
                .Builder()
                .url(TOKEN_ENDPOINT)
                .post(body)
                .build()
        client.newCall(request).execute().use { response ->
            val raw = response.body.string()
            val parsed = runCatching { json.decodeFromString<GoogleTokenResponseDto>(raw) }.getOrNull()
            if (!response.isSuccessful) {
                val reason = parsed?.errorDescription ?: parsed?.error ?: "HTTP ${response.code}"
                throw IOException("Google OAuth token exchange failed: $reason")
            }
            return parsed ?: throw IOException("Google OAuth token response was unreadable.")
        }
    }

    private fun parseQuery(query: String): Map<String, String> =
        if (query.isBlank()) {
            emptyMap()
        } else {
            query.split("&").mapNotNull { part ->
                val idx = part.indexOf('=')
                if (idx <= 0) return@mapNotNull null
                val k = URLDecoder.decode(part.substring(0, idx), Charsets.UTF_8)
                val v = URLDecoder.decode(part.substring(idx + 1), Charsets.UTF_8)
                k to v
            }.toMap()
        }

    private fun randomUrlSafe(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun sha256Base64Url(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    private fun urlEncode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8)
}
