/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.auto.ui.screen.common

import android.content.Context
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.request.ImageRequest
import kotlinx.coroutines.suspendCancellableCoroutine
import net.ankio.auto.R
import net.ankio.auto.http.api.AssetsAPI
import net.ankio.auto.http.api.BookNameAPI
import net.ankio.auto.http.api.CategoryAPI
import net.ankio.auto.utils.BillTool
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import org.ezbook.server.constant.BillType
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 查询展示图标不能创建默认账本，也不能在账本查找失败时借用其他账本的同名分类。 */
internal suspend fun findCategoryIcon(name: String, bookId: String, type: String, bookName: String): String? {
    if (name.isBlank()) return null
    val id = when {
        bookId.isNotBlank() -> bookId
        bookName.isNotBlank() -> BookNameAPI.list(ensureDefault = false)
            .firstOrNull { it.name == bookName }?.remoteId ?: return null
        else -> ""
    }
    val (parent, child) = CategoryIconResolver.path(name)
    // 常见的单级分类只按名查一条。只有子分类同名时才需要按父级消歧。
    val exact = CategoryAPI.getByName(name, id, type)
        ?.takeIf { bookName.isBlank() || it.remoteBookId == id }
    if (exact != null && exact.remoteParentId == "-1") return exact.icon
    val direction = BillType.entries.find { it.name == type }
    if (child.isEmpty()) {
        if (direction != null && (exact != null || id.isEmpty() && bookName.isNotBlank())) {
            val root = CategoryAPI.list(id, direction, "-1").firstOrNull { it.name == name }
            if (root != null) return root.icon
        }
        return exact?.icon
    }
    val root = if (direction != null && (id.isNotEmpty() || bookName.isNotBlank())) {
        CategoryAPI.list(id, direction, "-1").firstOrNull { it.name == parent }
    } else {
        CategoryAPI.getByName(parent, id, type)
    } ?: return null
    return CategoryAPI.list(root.remoteBookId, root.type, root.remoteId).firstOrNull { it.name == child }?.icon
}

@Composable
fun CategoryIconByName(
    name: String,
    modifier: Modifier = Modifier.size(32.dp),
    bookId: String = "",
    type: String = "",
    billType: BillType? = null,
    tint: Color? = null,
    bookName: String = "",
) {
    val direction = type.ifBlank { billType?.let { BillTool.getType(it).name }.orEmpty() }
    key(name, bookId, direction, bookName) {
        val icon by produceState<String?>(null) {
            value = findCategoryIcon(name.trim(), bookId, direction, bookName)
        }
        CategoryUrlIcon(icon, modifier, name, billType, tint)
    }
}

@Composable
fun AssetIconByName(name: String, modifier: Modifier = Modifier.size(32.dp)) {
    val icon by produceState<String?>(null, name) {
        value = runCatching { AssetsAPI.getByName(name)?.icon }.getOrNull()
    }
    UrlIcon(icon, R.drawable.default_asset, modifier)
}

@Composable
fun UrlIcon(url: String?, fallback: Int, modifier: Modifier = Modifier.size(32.dp), tint: Color? = null, fallbackTint: Color? = null) {
    val p = painterResource(fallback)
    // 未成功加载远程图（无 URL / 加载中 / 失败）时显示的是默认图，按 fallbackTint 着色
    var loaded by androidx.compose.runtime.remember(url) { androidx.compose.runtime.mutableStateOf(false) }
    val effective = tint ?: fallbackTint.takeIf { !loaded }
    AsyncImage(
        model = url?.ifBlank { null }, contentDescription = null, modifier = modifier,
        placeholder = p, error = p, fallback = p, colorFilter = effective?.let { ColorFilter.tint(it) },
        onSuccess = { loaded = true }, onError = { loaded = false },
    )
}

// 当前依赖只有 Coil Compose。仅为分类的 HTTP(S) 图片补上抓取器，复用 Coil 的解码和内存缓存。
private val iconClient by lazy { OkHttpClient.Builder().callTimeout(10, TimeUnit.SECONDS).build() }
private const val MAX_ICON_BYTES = 2L * 1024 * 1024
private val iconFetcher = Fetcher.Factory<HttpUrl> { url, options, _ ->
    Fetcher {
        suspendCancellableCoroutine { result ->
            val call = iconClient.newCall(Request.Builder().url(url).build())
            result.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = result.resumeWithException(IOException())

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val image = response.use {
                            val body = it.body ?: throw IOException()
                            if (!it.isSuccessful || body.source().request(MAX_ICON_BYTES + 1)) throw IOException()
                            val source = ImageSource(Buffer().write(body.source().readByteString()), options.fileSystem)
                            SourceFetchResult(source, body.contentType()?.toString(), DataSource.NETWORK)
                        }
                        result.resume(image)
                    } catch (_: IOException) {
                        result.resumeWithException(IOException())
                    }
                }
            })
        }
    }
}

internal fun categoryImageRequest(context: Context, url: HttpUrl): ImageRequest =
    ImageRequest.Builder(context).data(url).memoryCacheKey(url.toString()).fetcherFactory(iconFetcher).build()

/** 彩绘和自定义图片始终保留原色，tint 仅保留调用兼容性。 */
@Suppress("UNUSED_PARAMETER")
@Composable
fun CategoryUrlIcon(
    url: String?,
    modifier: Modifier = Modifier.size(32.dp),
    name: String = "",
    billType: BillType? = null,
    tint: Color? = null,
) {
    val context = LocalContext.current
    val builtin = CategoryIconResolver.builtin(url)
    val fallback = when {
        builtin != null -> builtin.drawable
        name.isBlank() -> CategoryIconResolver.resolveByName(name, billType)
        else -> {
            val mappings by categoryIconMappings.collectAsStateWithLifecycle()
            remember(name, billType, mappings) {
                CategoryIconResolver.resolveWithMappings(name, mappings.sources(name), billType)
            }
        }
    }
    val painter = painterResource(fallback)
    val model = remember(url, context) {
        val value = url?.trim().orEmpty()
        when {
            value.startsWith("data:image/", true) || value.startsWith("content://") -> value
            else -> value.toHttpUrlOrNull()?.takeIf { it.username.isEmpty() && it.password.isEmpty() }
                ?.let { categoryImageRequest(context, it) }
        }
    }
    if (model == null) {
        Image(painter, contentDescription = null, modifier = modifier)
    } else {
        AsyncImage(
            model = model, contentDescription = null, modifier = modifier,
            placeholder = painter, error = painter, fallback = painter,
        )
    }
}
