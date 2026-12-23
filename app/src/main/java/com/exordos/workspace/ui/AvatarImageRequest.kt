package com.exordos.workspace.ui

import android.content.Context
import coil3.ImageLoader
import coil3.annotation.ExperimentalCoilApi
import coil3.SingletonImageLoader
import coil3.network.DeDupeConcurrentRequestStrategy
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.network.ktor3.KtorNetworkFetcherFactory
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import com.exordos.workspace.data.remote.workspaceHttpClient
import io.ktor.client.plugins.api.SendingRequest
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.util.AttributeKey
import com.exordos.workspace.data.UrnParser
import com.exordos.workspace.data.remote.AuthHeader
import java.net.URI

private data class AvatarCredentialScope(val origin: Triple<String, String, Int>?, val headerNames: Set<String>)
private val credentialScope = AttributeKey<AvatarCredentialScope>("AvatarCredentialScope")
internal val avatarCredentialBoundary = createClientPlugin("AvatarCredentialBoundary") {
    onRequest { request, _ ->
        request.attributes.put(credentialScope, AvatarCredentialScope(
            httpOrigin(request.url.buildString()), request.headers.names().toSet(),
        ))
    }
    // This hook runs for every redirect as well as the initial request. Ktor's default
    // redirect handling only removes Authorization on an authority change, not all
    // supplied credentials or a scheme change on the same host/port.
    on(SendingRequest) { request, _ ->
        val scope = request.attributes[credentialScope]
        if (scope.origin == null || scope.origin != httpOrigin(request.url.buildString())) {
            scope.headerNames.forEach { request.headers.remove(it) }
        }
    }
}

@Volatile private var sharedAvatarImageLoader: ImageLoader? = null

internal fun avatarImageLoader(context: Context): ImageLoader = sharedAvatarImageLoader
    ?: synchronized(credentialScope) {
        sharedAvatarImageLoader ?: createAvatarImageLoader(context).also { sharedAvatarImageLoader = it }
    }

@OptIn(ExperimentalCoilApi::class)
internal fun createAvatarImageLoader(context: Context): ImageLoader =
    SingletonImageLoader.get(context).newBuilder()
        .components {
            add(KtorNetworkFetcherFactory(httpClient = {
                workspaceHttpClient { install(avatarCredentialBoundary) }
            }, concurrentRequestStrategy = { DeDupeConcurrentRequestStrategy() }))
        }
        .build()

internal fun avatarImageRequest(
    context: Context,
    avatarUrn: String?,
    baseUrl: String,
    authHeaders: List<AuthHeader>,
    gravatarSizePx: Int? = null,
    memberOnly: Boolean = false,
    channelScope: String? = null,
): ImageRequest? {
    val reference = if (memberOnly) UrnParser.canonicalStreamAvatar(avatarUrn) ?: return null else avatarUrn
    val url = UrnParser.parseUrl(reference, baseUrl) ?: return null
    val namespace = UrnParser.namespace(reference)
    val workspaceImage = namespace == "image" && isWorkspaceImageOrigin(baseUrl, url)
    if (memberOnly && (!workspaceImage || authHeaders.isEmpty())) return null
    val imageUrl = if (namespace == "gravatar" && gravatarSizePx != null) {
        "$url&s=${gravatarSizePx.coerceIn(1, 2048)}"
    } else {
        url
    }
    return ImageRequest.Builder(context)
        .data(imageUrl)
        .apply {
            if (memberOnly && channelScope != null) {
                // A new picture gets a new file UUID. Never key the cache by a rotating token.
                val key = "$channelScope:$imageUrl"
                memoryCacheKey(key)
                diskCacheKey(key)
            } else if (memberOnly) {
                // No verified owner yet. Do not share an authenticated entry by URL alone.
                memoryCachePolicy(CachePolicy.DISABLED)
                diskCachePolicy(CachePolicy.DISABLED)
            }
            if (workspaceImage) {
                httpHeaders(NetworkHeaders.Builder().apply {
                    authHeaders.forEach { set(it.title, it.value) }
                }.build())
            }
        }
        .build()
}

/** Fail closed on malformed origins; scheme and effective port are part of the credential boundary. */
internal fun isWorkspaceImageOrigin(baseUrl: String, imageUrl: String): Boolean {
    val base = runCatching { URI(baseUrl) }.getOrNull() ?: return false
    if (base.rawQuery != null || base.rawFragment != null) return false
    val trusted = httpOrigin(baseUrl) ?: return false
    return trusted == httpOrigin(imageUrl)
}

private fun httpOrigin(value: String): Triple<String, String, Int>? {
    val uri = runCatching { URI(value) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme != "http" && scheme != "https") return null
    val host = uri.host?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    if (uri.rawUserInfo != null || uri.port < -1 || uri.port > 65535) return null
    val port = if (uri.port == -1) (if (scheme == "https") 443 else 80) else uri.port
    return Triple(scheme, host, port)
}
