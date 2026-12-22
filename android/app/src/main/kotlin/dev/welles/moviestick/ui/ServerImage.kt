package dev.welles.moviestick.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import coil3.compose.SubcomposeAsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.CachePolicy
import coil3.request.ImageRequest

/** False while it is not known that the server is this home's: posters then come only from the cache, and the
 *  token is not sent. */
val LocalOnline = androidx.compose.runtime.compositionLocalOf { true }

/** A poster from the server (Jellyfin through its image cache), with the device token; the title if there is none. */
@Composable
fun ServerImage(url: String, token: String?, title: String, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val online = LocalOnline.current
    val request = remember(url, token, online) {
        ImageRequest.Builder(context)
            .data(url)
            .apply {
                if (online) httpHeaders(NetworkHeaders.Builder().apply { token?.let { set("Authorization", "Bearer $it") } }.build())
                else networkCachePolicy(CachePolicy.DISABLED)
            }
            .build()
    }
    SubcomposeAsyncImage(
        model = request,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = modifier,
        error = {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer), contentAlignment = Alignment.Center) {
                Text(title, Modifier.padding(12.dp), textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium)
            }
        },
    )
}
