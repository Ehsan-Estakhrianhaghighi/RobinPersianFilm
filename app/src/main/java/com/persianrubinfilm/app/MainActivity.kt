package com.persianrubinfilm.app

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.KeyEvent
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import android.view.View
import android.view.ViewGroup
import android.view.ViewParent
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import org.json.JSONArray
import org.json.JSONTokener
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancel
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.HttpURLConnection
import java.net.URL

private val background = Color(0xFF101015)
private val panel = Color(0xFF24242D)
private val accent = Color(0xFFE63B45)
private const val site = "https://farsiplex.com"
private const val farsilandSite = "https://farsiland.com"
private const val movieLandSite = "https://movieland.af"
private fun isMovieLandPage(url: String?): Boolean = try {
    val host = URI(url.orEmpty()).host?.lowercase()
    host == "movieland.af" || host == "www.movieland.af"
} catch (_: Exception) { false }
// Normalize the provider's optional locale prefix and trailing slash without
// treating a different series/movie slug as the same selection.
private fun movieLandPagePath(url: String?): String? = try {
    if (!isMovieLandPage(url)) null else URI(url.orEmpty()).path.orEmpty()
        .replace(Regex("^/(?:fa|en|ps)(?=/)"), "").trimEnd('/')
} catch (_: Exception) { null }

private fun isFarsiLandPage(url: String?): Boolean = try { URI(url.orEmpty()).host?.lowercase()?.let { it == "farsiland.com" || it == "www.farsiland.com" } == true } catch (_: Exception) { false }

// FarsiPlex streams are served from both CDN domains, e.g. pl.farsiland.buzz.
// Keep the exact signed URL issued for this title; never fabricate its token.
private fun isSupportedMediaHost(host: String): Boolean =
    host == "farsiplex.buzz" || host.endsWith(".farsiplex.buzz") ||
    host == "farsiland.buzz" || host.endsWith(".farsiland.buzz")

/** Highlight the currently focused native Media3 control, including its seek bar
 * and settings buttons, without substituting custom controls for Media3's.
 */
private fun installYellowMediaFocus(view: PlayerView) {
    val previous = mutableMapOf<View, Drawable?>()
    fun belongsToPlayer(child: View): Boolean {
        var parent: ViewParent? = child.parent
        while (parent != null) {
            if (parent === view) return true
            parent = parent.parent
        }
        return false
    }
    view.viewTreeObserver.addOnGlobalFocusChangeListener { oldView, newView ->
        if (oldView != null && previous.containsKey(oldView)) {
            oldView.foreground = previous.remove(oldView)
        }
        if (newView != null && newView !== view &&
            belongsToPlayer(newView) && !previous.containsKey(newView)) {
            previous[newView] = newView.foreground
            val density = view.resources.displayMetrics.density
            newView.foreground = GradientDrawable().apply {
                cornerRadius = 9f * density
                setColor(0x665C4B00)
                setStroke((3f * density).toInt().coerceAtLeast(2), 0xFFFFD600.toInt())
            }
        }
    }
}

private tailrec fun findMainActivity(context: Context): MainActivity? = when (context) {
    is MainActivity -> context
    is ContextWrapper -> if (context.baseContext === context) null else findMainActivity(context.baseContext)
    else -> null
}

private data class TitleItem(val title: String, val page: String, val poster: String?, val series: Boolean, val publishedAt: Long? = null, val catalogRank: Int = Int.MAX_VALUE)
private data class EpisodeItem(val name: String, val page: String, val season: Int, val number: Int, val metadataOnly: Boolean = false)
private data class MovieLandPlayRequest(val season: Int? = null, val episode: Int? = null)
private enum class Tab { Home, Movies, Series, History, Favorites }
private enum class CatalogOrder { Newest, Alphabetical }
private const val CATALOG_PAGE_SIZE = 50
private data class CatalogBatchResult(val status: String, val canContinue: Boolean)

// Normalize presentation differences when comparing titles from two providers.
// Keep the category in the key, so a movie and series with the same name coexist.
private fun titleIdentity(item: TitleItem): String =
    (if (item.series) "series:" else "movie:") +
    java.text.Normalizer.normalize(item.title, java.text.Normalizer.Form.NFKC)
        .lowercase(java.util.Locale.ROOT)
        .replace(Regex("""[\u064B-\u065F\u0670]"""), "")
        .replace('ي', 'ی').replace('ك', 'ک')
        .replace(Regex("""[^\p{L}\p{N}]"""), "")

private fun catalogNewest(items: List<TitleItem>): List<TitleItem> =
    items.sortedWith(compareByDescending<TitleItem> { it.publishedAt ?: Long.MIN_VALUE }
        .thenBy { it.catalogRank })

private fun displayCatalog(items: List<TitleItem>, order: CatalogOrder): List<TitleItem> =
    when (order) {
        CatalogOrder.Newest -> catalogNewest(items)
        CatalogOrder.Alphabetical -> items.sortedWith(
            compareBy<TitleItem> { it.title.lowercase(java.util.Locale.ROOT) }.thenBy { it.page })
    }

// Publication time when present; otherwise retain each site's feed order.
private fun catalogPublishedAt(link: Element): Long? {
    val container = link.closest("article,li,.item,.movie,.tvshow,.card,.poster,.owl-item")
    val date = (container?.selectFirst("time[datetime], [itemprop=datePublished][content]") 
        ?: link.selectFirst("time[datetime], [itemprop=datePublished][content]"))
        ?: return null
    val raw = date.attr("datetime").ifBlank { date.attr("content") }
    return try { java.time.Instant.parse(raw).epochSecond }
        catch (_: Exception) {
            try { java.time.LocalDate.parse(raw.take(10)).atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond() }
            catch (_: Exception) { null }
        }
}

private fun sameSite(url: String): Boolean = try {
    val uri = URI(url)
    uri.scheme == "https" && (uri.host == "farsiplex.com" || uri.host == "www.farsiplex.com" || uri.host == "farsiland.com" || uri.host == "www.farsiland.com")
} catch (_: Exception) { false }

private fun cleanImage(value: String?): String? = value?.trim()?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
private fun imageOf(anchor: Element, doc: Document): String? {
    val container = anchor.closest("article, li, .item, .movie, .tvshow, .card, .poster, .owl-item")
    val img = (container?.selectFirst("img") ?: anchor.selectFirst("img")
        ?: anchor.parent()?.selectFirst("img") ?: anchor.parent()?.parent()?.selectFirst("img"))
    val raw = img?.let {
        sequenceOf("data-src", "data-lazy-src", "data-original", "data-srcset", "srcset", "src")
            .mapNotNull { key -> cleanImage(it.attr(key)) }
            .firstOrNull()
    }?.substringBefore(",")?.trim()?.substringBefore(" ")
    return raw?.let { doc.location().let { base -> URI(base).resolve(it).toString() } }
}

private fun extractTitles(doc: Document, series: Boolean): List<TitleItem> {
    val type = if (series) "tvshow" else "movie"
    val result = linkedMapOf<String, TitleItem>()
    for (link in doc.select("a[href]")) {
        val url = link.absUrl("href").substringBefore('?').trimEnd('/') + "/"
        if (!sameSite(url) || !url.contains("/$type/") || url == "$site/$type/") continue
        val fromHeading = link.selectFirst("h2,h3,h4")?.text()
            ?: link.closest("h2,h3,h4")?.text()
        val title = (fromHeading ?: link.attr("title").ifBlank { link.text() }).trim()
            .ifBlank { link.selectFirst("img")?.attr("alt")?.trim().orEmpty() }
        val invalidTitles = setOf("genres", "genre", "all genres", "movies", "movie", "series", "tv shows", "tv show", "play", "view", "more", "watch", "home", "browse")
        val slug = url.removeSuffix("/").substringAfterLast('/').lowercase()
        if (title.isBlank() || title.length > 110 || title.lowercase() in invalidTitles || slug in invalidTitles) continue
        // A catalog entry needs a real title or poster, not a menu/navigation link.
        val hasTitleEvidence = fromHeading != null || link.selectFirst("img") != null ||
            link.closest("article, .item, .movie, .tvshow, .card, .poster, .owl-item") != null
        if (!hasTitleEvidence) continue
        val poster = imageOf(link, doc)
        val old = result[url]
        if (old == null || (old.poster == null && poster != null)) result[url] = TitleItem(title, url, poster, series, catalogPublishedAt(link), result.size)
    }
    return result.values.toList()
}

private suspend fun readPage(url: String): Document = withContext(Dispatchers.IO) {
    Jsoup.connect(url).userAgent("Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
        .timeout(20000).followRedirects(true).get()
}

private suspend fun readCatalog(series: Boolean): List<TitleItem> = withContext(Dispatchers.IO) {
    val base = "$site/${if (series) "tvshow" else "movie"}/"
    val found = linkedMapOf<String, TitleItem>()
    val pending = ArrayDeque<String>()
    val seen = mutableSetOf<String>()
    pending.add(base)
    // The site currently publishes these catalogs on a single page. Follow real pagination links if added.
    while (pending.isNotEmpty() && seen.size < 12) {
        val page = pending.removeFirst()
        if (!seen.add(page)) continue
        val doc = try { readPage(page) } catch (_: Exception) { continue }
        for (item in extractTitles(doc, series)) {
            val previous = found[item.page]
            if (previous == null || (previous.poster == null && item.poster != null)) found[item.page] = item
        }
        for (a in doc.select(".pagination a[href], .page-numbers[href], nav.pagination a[href]")) {
            val next = a.absUrl("href")
            if (sameSite(next) && next.startsWith(base) && next !in seen && next !in pending) pending.add(next)
        }
    }
    found.values.toList()
}

private fun extractFarsiLandTitles(doc: Document, series: Boolean): List<TitleItem> {
    val prefix = if (series) "/tvshows/" else "/movies/"
    val result = linkedMapOf<String, TitleItem>()
    for (link in doc.select("a[href]")) {
        val raw = link.absUrl("href")
        if (!isFarsiLandPage(raw)) continue
        val path = try { URI(raw).path.orEmpty() } catch (_: Exception) { continue }
        if (!path.startsWith(prefix) || path.trimEnd('/') == prefix.trimEnd('/')) continue
        val page = raw.substringBefore('?').substringBefore('#').trimEnd('/') + "/"
        val heading = link.selectFirst("h2,h3,h4")?.text() ?: link.closest("h2,h3,h4")?.text()
        val poster = imageOf(link, doc)
        val title = (heading ?: link.attr("title").ifBlank { link.text() })
            .ifBlank { link.selectFirst("img")?.attr("alt").orEmpty() }.trim()
        if (title.isBlank() || title.length > 110 || (poster == null && heading == null)) continue
        val existing = result[page]
        if (existing == null || (existing.poster == null && poster != null))
            result[page] = TitleItem(title, page, poster, series, catalogPublishedAt(link), result.size)
    }
    return result.values.toList()
}

private suspend fun readFarsiLandCatalog(series: Boolean): List<TitleItem> = withContext(Dispatchers.IO) {
    val catalog = if (series) "$farsilandSite/series-26/" else "$farsilandSite/iran-movie-2025/"
    val pages = ArrayDeque<String>()
    pages.add("$farsilandSite/home")
    pages.add(catalog)
    val seen = mutableSetOf<String>()
    val found = linkedMapOf<String, TitleItem>()
    while (pages.isNotEmpty() && seen.size < 5) {
        val url = pages.removeFirst()
        if (!seen.add(url)) continue
        val doc = try { readPage(url) } catch (_: Exception) { continue }
        extractFarsiLandTitles(doc, series).forEach { found[it.page] = it }
        if (url != "$farsilandSite/home") {
            for (link in doc.select(".pagination a[href], a.page-numbers[href], nav.pagination a[href]")) {
                val next = link.absUrl("href")
                if (isFarsiLandPage(next) && next.startsWith(catalog) && next !in seen && next !in pages)
                    pages.add(next)
            }
        }
    }
    found.values.toList()
}

/** MovieLand publishes separate movie and series detail URLs.
 * Parse the published HTML links only. The rest of MovieLand's player UI remains
 * its own responsibility; it must not pass through the FarsiPlex POST resolver.
 */
private fun extractMovieLandTitles(doc: Document, series: Boolean): List<TitleItem> {
    val prefix = if (series) "/series/" else "/movies/"
    val found = linkedMapOf<String, TitleItem>()
    for (a in doc.select("a[href]")) {
        val raw = a.absUrl("href")
        if (!isMovieLandPage(raw)) continue
        val path = try { URI(raw).path.orEmpty() } catch (_: Exception) { continue }
        if (!path.startsWith(prefix) || path.removeSuffix("/") == prefix.removeSuffix("/")) continue
        // Exclude category and navigation pages; only individual title slugs.
        if (path.removeSuffix("/").removePrefix(prefix).contains("/")) continue
        val page = raw.substringBefore('?').trimEnd('/') + "/"
        val heading = a.selectFirst("h2,h3,h4,h5")?.text()
            ?: a.closest("h2,h3,h4,h5")?.text()
        val poster = imageOf(a, doc)
        val title = (heading?.takeIf { it.isNotBlank() }
            ?: a.selectFirst("img[alt]")?.attr("alt")?.takeIf { it.isNotBlank() }
            ?: a.attr("title").takeIf { it.isNotBlank() }
            ?: a.text().substringBefore("محصول:"))
            .substringBefore("محصول:").trim()
            .replace(Regex("""\s+"""), " ")
        if (title.isBlank() || title.length > 110 ||
            title.lowercase() in setOf("movies", "series", "movie", "film", "view details")) continue
        val current = found[page]
        if (current == null || (current.poster == null && poster != null))
            found[page] = TitleItem(title, page, poster, series, catalogPublishedAt(a), found.size)
    }
    return found.values.toList()
}


private fun isMovieLandCatalogPage(url: String?, series: Boolean): Boolean = try {
    val root = if (series) "/series" else "/movies"
    val path = movieLandPagePath(url)
    URI(url.orEmpty()).scheme == "https" &&
        (path == root || path?.matches(Regex("$root/page/[0-9]+")) == true)
} catch (_: Exception) { false }

// Restrict discovery to published catalog/genre archives; never enqueue a detail,
// watch, sign-in or download URL. Queries other than numeric pagination and
// published MovieLand genre filters are ignored.
private fun catalogArchiveUrl(raw: String, series: Boolean): String? = try {
    val u = URI(raw)
    val host = u.host.orEmpty().lowercase().removePrefix("www.")
    val path = u.path.orEmpty().trimEnd('/')
    val query = u.rawQuery.orEmpty()
    val allowed = u.scheme == "https" && u.userInfo == null && u.port == -1 && when (host) {
        "movieland.af" -> isMovieLandCatalogPage(raw, series) &&
            query.split('&').filter { it.isNotBlank() }.all {
                it.matches(Regex("""(?:genres=[A-Za-z0-9_%+,-]+|page=[0-9]+)"""))
            }
        "farsiplex.com" -> (path.isBlank() ||
            path.matches(Regex("""/(?:${if (series) "tvshow" else "movie"})(?:/page/[0-9]+)?""")) ||
            path.matches(Regex("""/genres(?:/[^/]+(?:/page/[0-9]+)?)?"""))) &&
            (query.isBlank() || query.matches(Regex("""(?:page|paged)=[0-9]+""")))
        "farsiland.com" -> (path.isBlank() || path == "/home" ||
            path.matches(Regex(if (series) """/(?:series-26|iranian-series|tvshows)(?:/page/[0-9]+)?""" else """/(?:iran-movie-2025|old-iranian-movies|movies)(?:/page/[0-9]+)?""")) ||
            path.matches(Regex("""/genre(?:/[^/]+(?:/page/[0-9]+)?)?"""))) &&
            (query.isBlank() || query.matches(Regex("""(?:page|paged)=[0-9]+""")))
        else -> false
    }
    if (!allowed) null else URI("https", u.host, u.path.ifBlank { "/" }, u.query, null).toString()
} catch (_: Exception) { null }

private fun catalogArchiveKey(url: String): String = try {
    val u = URI(url)
    val host = u.host.orEmpty().lowercase().removePrefix("www.")
    val path = if (host == "movieland.af") movieLandPagePath(url).orEmpty() else u.path.orEmpty().trimEnd('/')
    val query = u.rawQuery.orEmpty().split('&').filter { it.isNotBlank() }.sorted().joinToString("&")
    "$host$path?$query"
} catch (_: Exception) { url }

// Traverse the public WordPress listing archives across batches, including older
// releases and genre archives. The MovieLand home page supplies genre routes to
// the rendered reader; no media or episode detail requests are made here.
private class PublishedArchiveReader(private val series: Boolean) {
    private val pending = ArrayDeque<String>()
    private val seen = mutableSetOf<String>()
    private val queued = mutableSetOf<String>()
    private val retries = mutableSetOf<String>()
    init { reset() }
    fun reset() {
        pending.clear(); seen.clear(); queued.clear(); retries.clear()
        enqueue("$site/${if (series) "tvshow" else "movie"}/")
        enqueue("$farsilandSite/${if (series) "series-26" else "iran-movie-2025"}/")
        enqueue("$farsilandSite/${if (series) "iranian-series" else "old-iranian-movies"}/")
        enqueue("$site/")
        enqueue("$farsilandSite/home")
        // The public home page links all movie and series genres.
        pending.addFirst("$movieLandSite/")
    }
    private fun enqueue(raw: String) {
        val url = catalogArchiveUrl(raw, series) ?: return
        val key = catalogArchiveKey(url)
        if (key !in seen && queued.add(key)) pending.addLast(url)
    }
    suspend fun loadMore(update: (List<TitleItem>) -> Unit, movieLandRoute: (String) -> Unit): CatalogBatchResult {
        val deadline = android.os.SystemClock.elapsedRealtime() + 15000L
        var pages = 0
        while (pending.isNotEmpty() && pages < 4 && android.os.SystemClock.elapsedRealtime() < deadline) {
            val url = pending.removeFirst()
            val key = catalogArchiveKey(url)
            if (!seen.add(key)) continue
            pages++
            val doc = try {
                withContext(Dispatchers.IO) {
                    Jsoup.connect(url)
                        .userAgent("Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
                        .timeout(8500).followRedirects(true).get()
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
              catch (_: Exception) {
                  // Retry a transient archive error once, without an endless loop.
                  if (retries.add(key)) { seen.remove(key); pending.addLast(url) }
                  continue
              }
            val links = doc.select("a[href]")
            val items = when {
                isMovieLandPage(url) -> extractMovieLandTitles(doc, series)
                isFarsiLandPage(url) -> extractFarsiLandTitles(doc, series)
                else -> extractTitles(doc, series)
            }
            if (items.isNotEmpty()) update(items)
            for (link in links) {
                val route = catalogArchiveUrl(link.absUrl("href"), series) ?: continue
                if (isMovieLandPage(route)) movieLandRoute(route) else enqueue(route)
            }
        }
        return CatalogBatchResult(
            if (pending.isNotEmpty()) "Finding more titles…" else "Published archives scanned.",
            pending.isNotEmpty()
        )
    }
}

private fun mergeMovieLandCatalog(previous: List<TitleItem>, incoming: List<TitleItem>): List<TitleItem> {
    val all = linkedMapOf<String, TitleItem>()
    previous.forEach { all[it.page] = it }
    incoming.forEach { item ->
        val existing = all[item.page]
        if (existing == null) all[item.page] = item.copy(catalogRank = all.size)
        else if (existing.poster == null && item.poster != null) all[item.page] = existing.copy(poster = item.poster)
    }
    return catalogNewest(all.values.toList())
}

// Extract only publicly displayed title metadata. Do not read media links or player state.
private fun movieLandCatalogProbe(series: Boolean): String {
    val section = if (series) "series" else "movies"
    return """
(function(){
  const prefix='/$section/';
  const isHost=u=>u.protocol==='https:'&&['movieland.af','www.movieland.af'].includes(u.hostname);
  const path=u=>u.pathname.replace(/^\/(?:fa|en|ps)(?=\/)/,'').replace(/\/+$/,'');
  const clean=s=>(s||'').replace(/\s+/g,' ').trim();
  const root=document.querySelector('main')||document.body;
  if(!root)return JSON.stringify({ready:false,items:[]});
  const items=new Map();
  for(const a of root.querySelectorAll('a[href]')){
    let u;try{u=new URL(a.getAttribute('href'),location.href);}catch(_){continue;}
    const p=path(u);
    if(!isHost(u)||!p.startsWith(prefix)||!p.slice(prefix.length)||p.slice(prefix.length).includes('/'))continue;
    const h=a.querySelector('h2,h3,h4,h5')||a.closest('h2,h3,h4,h5');
    const img=a.querySelector('img')||a.parentElement?.querySelector('img');
    const title=clean(h?.textContent||img?.getAttribute('alt')||a.getAttribute('title')||a.innerText).split('محصول:')[0].trim();
    if(!title||title.length>110||/^(movies|series|movie|film|view details)$/i.test(title))continue;
    let poster=null;
    const raw=img?.getAttribute('data-src')||img?.getAttribute('src')||img?.getAttribute('srcset')?.split(',')[0]?.trim().split(' ')[0];
    if(raw)try{const pic=new URL(raw,location.href);if(pic.protocol==='https:')poster=pic.href;}catch(_){}
    const page=u.origin+u.pathname.replace(/\/+$/,'')+'/';
    const old=items.get(page);
    if(!old||(!old.poster&&poster))items.set(page,{title,page,poster});
  }
  const routes=new Set();
  for(const a of document.querySelectorAll('a[href]')){
    try{
      const u=new URL(a.getAttribute('href'),location.href),p=path(u);
      if(isHost(u)&&(p==='/$section'||new RegExp('^/$section/page/[0-9]+$').test(p))&&
         (u.searchParams.has('genres')||u.searchParams.has('page')||p!=='/$section'))routes.add(u.href);
    }catch(_){}
  }
  return JSON.stringify({ready:document.readyState==='complete',items:Array.from(items.values()),routes:Array.from(routes)});
})()
""".trimIndent()
}

private fun movieLandCatalogAdvance(series: Boolean): String {
    val section = if (series) "series" else "movies"
    return """
(function(){
  if(document.readyState!=='complete')return 'waiting';
  const visible=e=>!!e&&e.getClientRects().length>0&&getComputedStyle(e).visibility!=='hidden'&&!e.disabled&&e.getAttribute('aria-disabled')!=='true';
  if(Array.from(document.querySelectorAll('[role=dialog],[aria-modal=true],dialog[open]')).some(visible))return 'manual';
  const scroller=document.scrollingElement||document.documentElement;
  const main=document.querySelector('main');
  const containers=[scroller,main,...(main?main.querySelectorAll('[class*=scroll],[class*=overflow]'):[])].filter(Boolean);
  const scrollable=containers.find(e=>e.scrollHeight-e.clientHeight-e.scrollTop>12&&
    (e===scroller||/auto|scroll/.test(getComputedStyle(e).overflowY)));
  if(scrollable){scrollable.scrollTop+=Math.max(240,scrollable.clientHeight*.85);return 'scroll';}
  const root=main||document.body;
  if(!root)return 'waiting';
  const validLink=e=>{
    if(e.tagName!=='A')return true;
    try {const u=new URL(e.getAttribute('href')||'',location.href);
      const p=u.pathname.replace(/^\/(?:fa|en|ps)(?=\/)/,'').replace(/\/+$/,'');
      return u.protocol==='https:'&&['movieland.af','www.movieland.af'].includes(u.hostname)&&
        (p==='/$section'||new RegExp('^/$section/page/[0-9]+$').test(p))&&u.href!==location.href;
    }catch(_){return false;}
  };
  const label=e=>(e.getAttribute('aria-label')||e.getAttribute('title')||e.textContent||'').replace(/\s+/g,' ').trim();
  const controls=Array.from(root.querySelectorAll('a[href],button,[role=button]')).filter(e=>visible(e)&&validLink(e)&&!e.closest('[role=dialog]'));
  const next=controls.find(e=>e.getAttribute('rel')==='next')||
    controls.find(e=>/^(next|next page|صفحه بعد|صفحه بعدی|بعدی|load more|show more|بارگذاری بیشتر|نمایش بیشتر|مشاهده بیشتر)$/i.test(label(e)));
  if(!next)return 'end';
  if(window.__robinCatalogLastControl===next &&
     Date.now()-(window.__robinCatalogLastClick||0)<2500)return 'waiting';
  window.__robinCatalogLastControl=next;window.__robinCatalogLastClick=Date.now();
  next.scrollIntoView({block:'center',behavior:'auto'});next.click();return 'advance';
})()
""".trimIndent()
}

private class MovieLandCatalogReader(private val context: Context, private val series: Boolean) {
    private var view: WebView? = null
    private val collected = linkedMapOf<String, TitleItem>()
    private val pendingRoutes = ArrayDeque<String>()
    private val knownRoutes = mutableSetOf<String>()
    private var finished = false
    private var lastSignature = ""
    private var lastProgress = 0L
    fun enqueueRoute(raw: String) {
        val url = catalogArchiveUrl(raw, series) ?: return
        if (!isMovieLandPage(url)) return
        if (knownRoutes.add(catalogArchiveKey(url))) {
            pendingRoutes.addLast(url)
            finished = false
        }
    }
    private fun nextRoute(web: WebView): Boolean {
        if (pendingRoutes.isEmpty()) { finished = true; return false }
        web.loadUrl(pendingRoutes.removeFirst())
        lastSignature = ""
        lastProgress = android.os.SystemClock.elapsedRealtime()
        return true
    }
    @SuppressLint("SetJavaScriptEnabled")
    private fun getView(): WebView {
        view?.let { return it }
        return WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.blockNetworkImage = true
            settings.mediaPlaybackRequiresUserGesture = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean =
                    request?.let { it.isForMainFrame && !isMovieLandCatalogPage(it.url.toString(), series) } ?: true
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val url = request?.url ?: return null
                    val host = url.host.orEmpty().lowercase()
                    val path = url.path.orEmpty().lowercase()
                    val accept = request.requestHeaders.entries.firstOrNull { it.key.equals("Accept", true) }?.value.orEmpty()
                    val media = Regex("""\.(?:m3u8|mpd|mp4|m4v|mkv|webm|ts|aac|m4s|mp3|ogg|wav)(?:$|/)""").containsMatchIn(path) ||
                        accept.contains("video/") || accept.contains("audio/") || accept.contains("mpegurl", true) || path.startsWith("/watch/")
                    if (media || url.scheme != "https" || (host != "movieland.af" && !host.endsWith(".movieland.af"))) {
                        return WebResourceResponse("text/plain", "UTF-8", java.io.ByteArrayInputStream(ByteArray(0)))
                    }
                    return null
                }
            }
            val w = context.resources.displayMetrics.widthPixels.coerceAtLeast(320)
            val h = context.resources.displayMetrics.heightPixels.coerceAtLeast(480)
            measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            layout(0, 0, w, h)
            val root = movieLandSite + if (series) "/series" else "/movies"
            knownRoutes.add(catalogArchiveKey(root))
            pendingRoutes.removeAll { catalogArchiveKey(it) == catalogArchiveKey(root) }
            lastProgress = android.os.SystemClock.elapsedRealtime()
            loadUrl(root)
            view = this
        }
    }
    suspend fun loadMore(update: (List<TitleItem>) -> Unit): CatalogBatchResult = withContext(Dispatchers.Main) {
        val web = getView()
        if (finished && !nextRoute(web)) return@withContext CatalogBatchResult("Catalog scan complete.", false)
        val initialCount = collected.size
        val deadline = android.os.SystemClock.elapsedRealtime() + 24000L
        var idle = 0
        var end = false
        var blocked = false
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            val raw = kotlinx.coroutines.withTimeoutOrNull(1800) { movieLandEvaluate(web, movieLandCatalogProbe(series)) }
            val result = try { raw?.let { JSONTokener(it).nextValue() as? String }?.let { org.json.JSONObject(it) } } catch (_: Exception) { null }
            val routes = result?.optJSONArray("routes")
            for (i in 0 until (routes?.length() ?: 0)) enqueueRoute(routes?.optString(i).orEmpty())
            val items = result?.optJSONArray("items")
            val before = collected.size
            for (i in 0 until (items?.length() ?: 0)) {
                val item = items?.optJSONObject(i) ?: continue
                val page = item.optString("page")
                val title = item.optString("title")
                val path = movieLandPagePath(page) ?: continue
                val prefix = if (series) "/series/" else "/movies/"
                if (!path.startsWith(prefix) || path.removePrefix(prefix).isBlank() || path.removePrefix(prefix).contains("/") || title.isBlank()) continue
                val poster = item.optString("poster").takeIf { it.startsWith("https://") }
                if (collected[page] == null || (collected[page]?.poster == null && poster != null))
                    collected[page] = TitleItem(title, page, poster, series, catalogRank = collected.size)
            }
            val signature = web.url.orEmpty() + ":" + (items?.length() ?: 0) + ":" + collected.size
            if (before != collected.size || lastSignature != signature) {
                if (before != collected.size) update(collected.values.toList())
                idle = 0
                lastSignature = signature
                lastProgress = android.os.SystemClock.elapsedRealtime()
            }
            if (result?.optBoolean("ready") != true || !isMovieLandCatalogPage(web.url, series)) {
                if (android.os.SystemClock.elapsedRealtime() - lastProgress > 12000L) {
                    if (!nextRoute(web)) { end = true; break }
                    idle = 0
                    delay(1000)
                } else delay(650)
                continue
            }
            val advance = kotlinx.coroutines.withTimeoutOrNull(1800) { movieLandEvaluate(web, movieLandCatalogAdvance(series)) }
                ?.let { JSONTokener(it).nextValue() as? String }
            when (advance) {
                "manual" -> {
                    blocked = true
                    if (!nextRoute(web)) { end = true; break }
                    idle = 0; delay(1000); continue
                }
                "end" -> idle++
                else -> idle = 0
            }
            if (idle >= 4 || android.os.SystemClock.elapsedRealtime() - lastProgress > 14000L) {
                if (!nextRoute(web)) { end = true; break }
                idle = 0
                delay(1000)
                continue
            }
            // Incremental batches leave the WebView at the last discovered scroll/page position.
            delay(if (advance == "advance") 1200 else 700)
        }
        update(collected.values.toList())
        val added = collected.size - initialCount
        val status = when {
            blocked -> "More titles are unavailable right now. Try again later."
            end && collected.isNotEmpty() -> if (added > 0) "More titles loaded." else "No additional titles found."
            collected.isEmpty() -> "No additional titles could be loaded. Try again."
            else -> if (added > 0) "More titles loaded. Select Load more to continue." else "No additional titles yet. Select Load more to try again."
        }
        // A category may contain only titles already found elsewhere. Keep going
        // through the actual published routes even when one batch adds no titles.
        CatalogBatchResult(status, !end || pendingRoutes.isNotEmpty())
    }
    fun close() {
        view?.let { it.stopLoading(); it.destroy() }
        view = null
        collected.clear()
        pendingRoutes.clear(); knownRoutes.clear()
        finished = false; lastSignature = ""; lastProgress = 0L
    }
}

private suspend fun readMovieLandCatalog(series: Boolean): List<TitleItem> = withContext(Dispatchers.IO) {
    val section = if (series) "series" else "movies"
    val base = "$movieLandSite/$section"
    // Collect a quick initial seed from real published pagination links. The
    // rendered catalog reader continues incrementally beyond that seed.
    val pages = ArrayDeque<String>()
    pages.add(base)
    val seenPages = mutableSetOf<String>()
    val titles = linkedMapOf<String, TitleItem>()
    while (pages.isNotEmpty() && seenPages.size < 9) {
        val url = pages.removeFirst()
        if (!seenPages.add(url)) continue
        val doc = try {
            Jsoup.connect(url)
                .userAgent("Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
                .timeout(12000).followRedirects(true).get()
        } catch (_: Exception) { continue }
        extractMovieLandTitles(doc, series).forEach { item ->
            val current = titles[item.page]
            if (current == null || (current.poster == null && item.poster != null))
                titles[item.page] = item
        }
        // Follow real pagination only; do not invent numbered API endpoints.
        for (a in doc.select("a[rel=next][href], .pagination a[href], a[aria-label=Next][href]")) {
            val next = a.absUrl("href")
            if (isMovieLandCatalogPage(next, series) &&
                next !in seenPages && next !in pages) pages.add(next)
        }
    }
    titles.values.toList()
}

private suspend fun readCombinedCatalog(series: Boolean): List<TitleItem> = withContext(Dispatchers.IO) {
    val plex = try { readCatalog(series) } catch (_: Exception) { emptyList() }
    val land = try { readFarsiLandCatalog(series) } catch (_: Exception) { emptyList() }
    val movieLand = try { readMovieLandCatalog(series) } catch (_: Exception) { emptyList() }
    // Keep all distinct title records internally. The app grid groups matching
    // movie/series names into one card without exposing provider identities.
    (plex + land + movieLand).distinctBy { it.page }.mapIndexed { index, item -> item.copy(catalogRank = index) }
        .let(::catalogNewest)
}

// The rendered MovieLand detail page contains season tabs and episode-number
// labels, while the initial server HTML contains loading skeletons. Read only
// those catalog labels; require the provider's normal UI for playback.
private val movieLandMetadataProbe = """
(function(){
  const root=document.querySelector('[data-sentry-component="SeriesInfoEpisodes"]');
  if(!root) return JSON.stringify({tabs:[],episodes:[],selected:0});
  const normalize=s=>s.replace(/[۰-۹٠-٩]/g,c=>String(c.charCodeAt(0)-(c.charCodeAt(0)>=1776?1776:1632)));
  const number=(text,pattern)=>{ const m=normalize(text||'').match(pattern);return m?Number(m[1]):0; };
  const tabs=Array.from(root.querySelectorAll('[role="tablist"] [role="tab"][aria-controls]'))
    .map(t=>({id:t.id, number:number(t.textContent,/(?:فصل|season)\s*(\d+)/i),
      selected:t.getAttribute('aria-selected')==='true', panel:t.getAttribute('aria-controls')}))
    .filter(t=>t.id&&t.number>0);
  const selected=tabs.find(t=>t.selected);
  const panel=selected?document.getElementById(selected.panel):null;
  const found=new Set();
  if(panel&&root.contains(panel)) for(const card of panel.querySelectorAll('[data-sentry-source-file="EpisodeCard.tsx"]')){
    for(const label of card.querySelectorAll('p')){
      const n=number(label.textContent,/^\s*(?:قسمت|episode)\s*(\d+)\s*$/i);
      if(n>0)found.add(n);
    }
  }
  return JSON.stringify({tabs:tabs.map(t=>({id:t.id,number:t.number})),selected:selected?selected.number:0,episodes:Array.from(found)});
})()
""".trimIndent()

private suspend fun movieLandEvaluate(view: WebView, script: String): String =
    kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
        view.evaluateJavascript(script) { result ->
            if (continuation.isActive) continuation.resume(result ?: "null")
        }
    }

private suspend fun movieLandProbe(view: WebView): org.json.JSONObject? = try {
    val raw = kotlinx.coroutines.withTimeoutOrNull(1500) { movieLandEvaluate(view, movieLandMetadataProbe) }
    raw?.let { JSONTokener(it).nextValue() as? String }?.let { org.json.JSONObject(it) }
} catch (cancelled: kotlinx.coroutines.CancellationException) {
    throw cancelled
} catch (_: Exception) { null }

@SuppressLint("SetJavaScriptEnabled")
private suspend fun readMovieLandRenderedEpisodes(context: Context, seriesUrl: String): List<EpisodeItem> =
    withContext(Dispatchers.Main) {
        val view = WebView(context)
        try {
            view.settings.javaScriptEnabled = true
            view.settings.domStorageEnabled = true
            view.settings.blockNetworkImage = true
            view.settings.mediaPlaybackRequiresUserGesture = true
            view.settings.allowFileAccess = false
            view.settings.allowContentAccess = false
            view.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val target = request?.url ?: return true
                    // The metadata reader never opens a player or unrelated page.
                    return request.isForMainFrame &&
                        (!isMovieLandPage(target.toString()) ||
                        !target.path.orEmpty().startsWith("/series/"))
                }
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val target = request?.url ?: return null
                    val host = target.host.orEmpty().lowercase()
                    val path = target.path.orEmpty().lowercase()
                    val accept = request.requestHeaders.entries.firstOrNull { it.key.equals("Accept", true) }?.value.orEmpty()
                    val media = Regex("""\.(?:m3u8|mpd|mp4|m4v|mkv|webm|ts|aac|m4s|mp3|ogg|wav)(?:$|/)""").containsMatchIn(path) ||
                        accept.contains("video/") || accept.contains("audio/") ||
                        accept.contains("mpegurl", true) || path.startsWith("/watch/")
                    // Restrict this background catalog reader to provider requests, and
                    // never load video or audio assets.
                    if (media || target.scheme != "https" || (host != "movieland.af" && !host.endsWith(".movieland.af"))) {
                        return WebResourceResponse("text/plain", "UTF-8", java.io.ByteArrayInputStream(ByteArray(0)))
                    }
                    return null
                }
            }
            val width = context.resources.displayMetrics.widthPixels.coerceAtLeast(320)
            val height = context.resources.displayMetrics.heightPixels.coerceAtLeast(480)
            view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, width, height)
            view.loadUrl(seriesUrl)
            val found = linkedMapOf<Pair<Int, Int>, EpisodeItem>()
            val deadline = android.os.SystemClock.elapsedRealtime() + 45000L
            // Wait for the hydrated episode list, not the skeleton placeholders.
            var first: org.json.JSONObject? = null
            val firstDeadline = android.os.SystemClock.elapsedRealtime() + 18000L
            while (android.os.SystemClock.elapsedRealtime() < firstDeadline) {
                val p = movieLandProbe(view)
                if (p != null && p.optInt("selected") > 0 && (p.optJSONArray("episodes")?.length() ?: 0) > 0) {
                    first = p
                    break
                }
                delay(500)
            }
            val initial = first ?: return@withContext emptyList<EpisodeItem>()
            fun addLabels(p: org.json.JSONObject) {
                val season = p.optInt("selected")
                val episodes = p.optJSONArray("episodes") ?: return
                for (i in 0 until episodes.length()) {
                    val number = episodes.optInt(i)
                    if (season > 0 && number > 0) found[season to number] =
                        EpisodeItem("Episode $number", seriesUrl, season, number, metadataOnly = true)
                }
            }
            addLabels(initial)
            val tabs = initial.optJSONArray("tabs") ?: JSONArray()
            for (i in 0 until tabs.length()) {
                if (android.os.SystemClock.elapsedRealtime() >= deadline) break
                val tab = tabs.optJSONObject(i) ?: continue
                val season = tab.optInt("number")
                val id = tab.optString("id")
                if (season <= 0 || id.isBlank() || season == initial.optInt("selected")) continue
                // Only change season tabs. Don't activate episode or watch links.
                val quotedId = org.json.JSONObject.quote(id)
                val click = """(function(){const root=document.querySelector('[data-sentry-component="SeriesInfoEpisodes"]');
                    const tab=document.getElementById($quotedId);
                    if(root&&tab&&root.contains(tab)&&tab.getAttribute('role')==='tab')tab.click();})()"""
                kotlinx.coroutines.withTimeoutOrNull(1500) { movieLandEvaluate(view, click) }
                val seasonDeadline = minOf(deadline, android.os.SystemClock.elapsedRealtime() + 7500L)
                while (android.os.SystemClock.elapsedRealtime() < seasonDeadline) {
                    val p = movieLandProbe(view)
                    if (p != null && p.optInt("selected") == season && (p.optJSONArray("episodes")?.length() ?: 0) > 0) {
                        addLabels(p)
                        break
                    }
                    delay(400)
                }
            }
            found.values.sortedWith(compareBy(EpisodeItem::season, EpisodeItem::number))
        } finally {
            view.stopLoading()
            view.destroy()
        }
    }

private suspend fun readEpisodes(seriesUrl: String): List<EpisodeItem> = withContext(Dispatchers.IO) {
    val doc = readPage(seriesUrl)
    val found = linkedMapOf<String, EpisodeItem>()
    for (a in doc.select(if (isFarsiLandPage(seriesUrl)) "a[href*=/episodes/]" else "a[href*=/episode/]")) {
        val url = a.absUrl("href").substringBefore('?').trimEnd('/') + "/"
        if (!sameSite(url) || url == "$site/episode/" || url == "$farsilandSite/episodes/") continue
        val context = (a.closest("li, article, .item, .episode, .episod, .seasons-episodes, .season")?.text()
            ?: a.parent()?.text() ?: a.text()).take(300)
        val nearby = "$context ${a.attr("title")} ${a.text()} ${url.trimEnd('/').substringAfterLast('/')}".lowercase()
        val combined = Regex("(?:season\\s*([0-9]+)|s([0-9]{1,2})\\s*e[0-9]+|([0-9]+)\\s*[-x]\\s*[0-9]+)")
            .find(nearby)
        val season = combined?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }?.toIntOrNull()
            ?: Regex("(?:season|se|s)\\s*0?([0-9]{1,2})", RegexOption.IGNORE_CASE).find(nearby)?.groupValues?.get(1)?.toIntOrNull()
            ?: 1
        val ep = Regex("(?:episode|ep|e)\\s*0*([0-9]+)", RegexOption.IGNORE_CASE).find(nearby)
            ?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("[0-9]+\\s*[-x]\\s*([0-9]+)").find(nearby)?.groupValues?.get(1)?.toIntOrNull()
            ?: 0
        if (ep == 0) continue
        found[url] = EpisodeItem("Episode $ep", url, season, ep)
    }
    found.values.sortedWith(compareBy(EpisodeItem::season, EpisodeItem::number))
}

/** Only use a final player address when the selected title publishes a link that
 * carries title-specific context (such as a query string). The generic HQ URL on
 * its own is NOT enough to identify the movie. For generic links the WebView follows
 * the site's actual Play element so its browser session can be initialized normally.
 * Required unlock dialogs remain entirely controlled by the provider. */
private suspend fun resolvePublishedPlaybackPage(titlePage: String): String = withContext(Dispatchers.IO) {
    if (!sameSite(titlePage)) return@withContext titlePage
    try {
        val doc = readPage(titlePage)
        val candidates = doc.select("a[href], iframe[src], [data-href], [data-url]").mapNotNull { node ->
            val link = when {
                node.tagName() == "iframe" -> node.absUrl("src")
                node.hasAttr("href") -> node.absUrl("href")
                node.hasAttr("data-href") -> URI(doc.location()).resolve(node.attr("data-href")).toString()
                node.hasAttr("data-url") -> URI(doc.location()).resolve(node.attr("data-url")).toString()
                else -> ""
            }
            if (!sameSite(link)) null else {
                val parsed = URI(link)
                val path = parsed.path.orEmpty().lowercase()
                val isPlayback = path.startsWith("/play-hq-player/") ||
                    path.startsWith("/play-quick-view/") ||
                    path.matches(Regex(".*/(watch|stream|play)(/.*)?"))
                // A generic /play-hq-player/ page may rely on JavaScript state. Do not
                // directly load it without clicking the title's actual link first.
                val carriesContext = !parsed.rawQuery.isNullOrEmpty() ||
                    path.removeSuffix("/").split('/').size > 2 ||
                    node.tagName() == "iframe"
                if (isPlayback && carriesContext && link != titlePage) link else null
            }
        }
        candidates.firstOrNull() ?: titlePage
    } catch (_: Exception) { titlePage }
}

private class FarsiStore(context: android.content.Context) {
    private val prefs = context.getSharedPreferences("robinpersianfilm", 0)
    fun favorites(): Set<String> = prefs.getStringSet("favorites", emptySet())?.toSet() ?: emptySet()
    fun watched(): Set<String> = prefs.getStringSet("watched", emptySet())?.toSet() ?: emptySet()
    fun favorite(id: String) { val s = favorites().toMutableSet(); if (!s.add(id)) s.remove(id); prefs.edit().putStringSet("favorites", s).apply() }
    fun mark(id: String) { prefs.edit().putStringSet("watched", watched() + id).apply() }
}

class MainActivity : ComponentActivity() {
    var remoteMediaHandler: ((Int) -> Boolean)? = null

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            if (remoteMediaHandler?.invoke(event.keyCode) == true) return true
        }
        return super.dispatchKeyEvent(event)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme(colorScheme = darkColorScheme(primary = accent, background = background, surface = panel)) { RobinApp() } }
    }
}

@Composable
private fun TvTextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    TextButton(onClick = onClick,
        modifier = modifier.onFocusChanged { focused = it.hasFocus }
            .border(if (focused) 3.dp else 0.dp,
                if (focused) Color(0xFFFFD600) else Color.Transparent, RoundedCornerShape(8.dp))
            .background(if (focused) Color(0xFF5C4B00) else Color.Transparent, RoundedCornerShape(8.dp)),
        content = content)
}

@Composable
private fun TvButton(
    onClick: () -> Unit,
    enabled: Boolean = true,
    outlined: Boolean = false,
    content: @Composable RowScope.() -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val modifier = Modifier.onFocusChanged { focused = it.hasFocus }
        .border(if (focused) 3.dp else 0.dp,
            if (focused) Color(0xFFFFD600) else Color.Transparent, RoundedCornerShape(8.dp))
        .background(if (focused) Color(0xFF5C4B00) else Color.Transparent, RoundedCornerShape(8.dp))
    if (outlined) OutlinedButton(onClick = onClick, enabled = enabled, modifier = modifier, content = content)
    else Button(onClick = onClick, enabled = enabled, modifier = modifier, content = content)
}

@Composable
private fun CatalogPageSelector(page: Int, pageCount: Int, total: Int, onPage: (Int) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val from = if (total == 0) 0 else (page - 1) * CATALOG_PAGE_SIZE + 1
    val through = minOf(page * CATALOG_PAGE_SIZE, total)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        TextButton(onClick = { onPage(page - 1) }, enabled = page > 1) { Text("‹ Prev") }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            TvTextButton(onClick = { menu = true }) {
                Text("Page $page / $pageCount", color = Color.White, fontSize = 14.sp)
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                for (number in 1..pageCount) {
                    DropdownMenuItem(
                        text = { Text("Page $number" + if (number == page) "  ✓" else "") },
                        onClick = { menu = false; onPage(number) }
                    )
                }
            }
        }
        TextButton(onClick = { onPage(page + 1) }, enabled = page < pageCount) { Text("Next ›") }
    }
    Text("$from–$through of $total titles", color = Color.LightGray, fontSize = 12.sp, modifier = Modifier.padding(bottom = 6.dp))
}

@Composable
private fun RobinApp() {
    val context = LocalContext.current
    val store = remember { FarsiStore(context) }
    val scope = rememberCoroutineScope()
    var tab by remember { mutableStateOf(Tab.Home) }
    var catalogOrder by remember { mutableStateOf(CatalogOrder.Newest) }
    var search by remember { mutableStateOf("") }
    var moviePage by remember { mutableIntStateOf(1) }
    var seriesPage by remember { mutableIntStateOf(1) }
    var searchPage by remember { mutableIntStateOf(1) }
    var movieCatalogCanContinue by remember { mutableStateOf(true) }
    var seriesCatalogCanContinue by remember { mutableStateOf(true) }
    var searchNextSeries by remember { mutableStateOf(false) }
    var catalogPagingBusy by remember { mutableStateOf(false) }
    var movieLandMovieStatus by remember { mutableStateOf("") }
    var movieLandSeriesStatus by remember { mutableStateOf("") }
    val movieLandMovieReader = remember(context) { MovieLandCatalogReader(context, false) }
    val movieLandSeriesReader = remember(context) { MovieLandCatalogReader(context, true) }
    val movieArchiveReader = remember { PublishedArchiveReader(false) }
    val seriesArchiveReader = remember { PublishedArchiveReader(true) }
    var movieArchiveMore by remember { mutableStateOf(true) }
    var seriesArchiveMore by remember { mutableStateOf(true) }
    var movieRenderedMore by remember { mutableStateOf(true) }
    var seriesRenderedMore by remember { mutableStateOf(true) }
    DisposableEffect(movieLandMovieReader, movieLandSeriesReader) {
        onDispose { movieLandMovieReader.close(); movieLandSeriesReader.close() }
    }
    var movies by remember { mutableStateOf<List<TitleItem>>(emptyList()) }
    var series by remember { mutableStateOf<List<TitleItem>>(emptyList()) }
    var selected by remember { mutableStateOf<TitleItem?>(null) }
    var chosenEpisode by remember { mutableStateOf<EpisodeItem?>(null) }
    var episodeList by remember { mutableStateOf<List<EpisodeItem>>(emptyList()) }
    var chosenSeason by remember { mutableIntStateOf(1) }
    var loadingEpisodes by remember { mutableStateOf(false) }
    var episodeLoadError by remember { mutableStateOf(false) }
    var episodeRetry by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }
    var playerUrl by remember { mutableStateOf<String?>(null) }
    var resolvingPlayer by remember { mutableStateOf(false) }
    var movieLandPlayRequest by remember { mutableStateOf<MovieLandPlayRequest?>(null) }
    fun closePlayer() { playerUrl = null; movieLandPlayRequest = null }
    fun closeDetails() { closePlayer(); selected = null; chosenEpisode = null; episodeList = emptyList(); loadingEpisodes = false; episodeLoadError = false }
    fun openPlayback(page: String, request: MovieLandPlayRequest? = if (isMovieLandPage(page)) MovieLandPlayRequest() else null) {
        if (isMovieLandPage(page)) {
            // Return to the same unified catalog tab, not the title or website.
            closeDetails()
            openMovieLandActivity(context, page, request ?: MovieLandPlayRequest())
            return
        }
        scope.launch {
            movieLandPlayRequest = request
            resolvingPlayer = true
            val destination = if (isFarsiLandPage(page) || isMovieLandPage(page)) page else resolvePublishedPlaybackPage(page)
            resolvingPlayer = false
            playerUrl = destination
        }
    }
    fun loadMoreMovieLand(forSeries: Boolean) {
        if (catalogPagingBusy || loading) return
        catalogPagingBusy = true
        scope.launch {
            val reader = if (forSeries) movieLandSeriesReader else movieLandMovieReader
            try {
                val archive = if (forSeries) seriesArchiveReader else movieArchiveReader
                val merge: (List<TitleItem>) -> Unit = { incoming ->
                    if (forSeries) series = mergeMovieLandCatalog(series, incoming)
                    else movies = mergeMovieLandCatalog(movies, incoming)
                }
                var renderedMore = if (forSeries) seriesRenderedMore else movieRenderedMore
                var archiveMore = if (forSeries) seriesArchiveMore else movieArchiveMore
                if (archiveMore) {
                    archiveMore = archive.loadMore(merge) { url ->
                        reader.enqueueRoute(url)
                        renderedMore = true
                    }.canContinue
                }
                if (renderedMore) renderedMore = reader.loadMore(merge).canContinue
                val more = archiveMore || renderedMore
                val status = if (more) "Scanning more categories…" else "Category scan finished. Refresh to retry or check for updates."
                if (forSeries) {
                    seriesArchiveMore = archiveMore; seriesRenderedMore = renderedMore
                    movieLandSeriesStatus = status; seriesCatalogCanContinue = more
                } else {
                    movieArchiveMore = archiveMore; movieRenderedMore = renderedMore
                    movieLandMovieStatus = status; movieCatalogCanContinue = more
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (forSeries) { movieLandSeriesStatus = "Could not load more titles. Try again."; seriesCatalogCanContinue = false }
                else { movieLandMovieStatus = "Could not load more titles. Try again."; movieCatalogCanContinue = false }
            } finally { catalogPagingBusy = false }
        }
    }
    var favorites by remember { mutableStateOf(store.favorites()) }
    var watched by remember { mutableStateOf(store.watched()) }
    BackHandler(playerUrl != null || selected != null) { closeDetails() }
    LaunchedEffect(Unit) {
        loading = true
        val m = try { readCombinedCatalog(false) } catch (_: Exception) { emptyList() }
        val s = try { readCombinedCatalog(true) } catch (_: Exception) { emptyList() }
        movies = m; series = s; loading = false
        if (m.isEmpty() && s.isEmpty()) message = "Could not load the catalog. Check your connection and try Refresh."
    }
    val searching = search.isNotBlank()
    LaunchedEffect(tab, loading, catalogPagingBusy, selected, playerUrl, searching, movieCatalogCanContinue, seriesCatalogCanContinue) {
        if (!loading && !catalogPagingBusy && selected == null && playerUrl == null) {
            // Enrich the unified tabs progressively without a visible source filter.
            when {
                (searching || tab == Tab.Home || tab == Tab.Movies || tab == Tab.Series) &&
                    (movieCatalogCanContinue || seriesCatalogCanContinue) -> {
                    // Alternate movie and series batches so neither is starved.
                    val forSeries = if (searchNextSeries) seriesCatalogCanContinue else !movieCatalogCanContinue
                    searchNextSeries = !forSeries
                    delay(350)
                    loadMoreMovieLand(forSeries)
                }
            }
        }
    }
    LaunchedEffect(selected?.page, episodeRetry) {
        val item = selected
        if (item != null && item.series) {
            loadingEpisodes = true
            episodeLoadError = false
            episodeList = emptyList()
            chosenEpisode = null
            try {
                episodeList = if (isMovieLandPage(item.page))
                    readMovieLandRenderedEpisodes(context, item.page) else readEpisodes(item.page)
                chosenSeason = episodeList.firstOrNull()?.season ?: 1
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                episodeLoadError = true
            } finally {
                loadingEpisodes = false
            }
        }
    }
    Column(Modifier.fillMaxSize().background(background).padding(horizontal = 14.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("RobinPersianFilm", color = accent, fontWeight = FontWeight.Bold, fontSize = 23.sp)
            Spacer(Modifier.weight(1f))
            if (playerUrl == null && selected == null) {
                var searchFocused by remember { mutableStateOf(false) }
                BasicTextField(value = search, onValueChange = { search = it; searchPage = 1 }, singleLine = true,
                    modifier = Modifier.widthIn(min = 110.dp, max = 230.dp)
                        .onFocusChanged { searchFocused = it.hasFocus }
                        .border(if (searchFocused) 2.dp else 0.dp,
                            if (searchFocused) Color(0xFFFFD600) else Color.Transparent, RoundedCornerShape(8.dp))
                        .background(panel, RoundedCornerShape(8.dp)).padding(10.dp),
                    textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 15.sp),
                    decorationBox = { inner -> Box { if (search.isEmpty()) Text("⌕ Search", color = Color.LightGray); inner() } })
            }
        }
        when {
            playerUrl != null -> {
                FarsiWebPlayer(url = playerUrl!!, onExit = { closeDetails() }, modifier = Modifier.fillMaxWidth().weight(1f), movieLandPlayRequest = movieLandPlayRequest)
            }
            selected != null -> {
                val item = selected!!
                val variants = remember(item.page, movies, series) {
                    (if (item.series) series else movies).filter { titleIdentity(it) == titleIdentity(item) }.distinctBy { it.page }
                }
                LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item { TvTextButton(onClick = { closeDetails() }) { Text("← Back") } }
                    item { Text(item.title, color = Color.White, fontSize = 27.sp, fontWeight = FontWeight.Bold) }
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            AsyncImage(model = ImageRequest.Builder(context).data(item.poster).crossfade(true).build(), contentDescription = item.title,
                                modifier = Modifier.size(width = 110.dp, height = 155.dp))
                            Column(Modifier.padding(start = 16.dp)) {
                                Text(if (item.series) "TV Series" else "Movie", color = Color.LightGray)
                                Text("Watch inside RobinPersianFilm.", color = Color.LightGray)
                                TvTextButton(onClick = { store.favorite(item.page); favorites = store.favorites() }) { Text(if (item.page in favorites) "♥ Saved" else "♡ My List") }
                            }
                        }
                    }
                    if (variants.size > 1) {
                        item {
                            TvTextButton(onClick = {
                                val index = variants.indexOfFirst { it.page == item.page }
                                selected = variants[(index + 1) % variants.size]
                                chosenEpisode = null
                                episodeList = emptyList()
                                loadingEpisodes = item.series
                                episodeLoadError = false
                            }) { Text("Try another playback option") }
                        }
                    }
                    if (item.series) {
                        if (loadingEpisodes) {
                            item { Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                Text("Loading episodes…", color = Color.LightGray)
                            } }
                        } else if (episodeList.isEmpty()) {
                            item { Text(if (episodeLoadError) "Could not load episodes. Check your connection and retry."
                                else "No episode records were found.", color = Color.LightGray) }
                            item { TvButton(onClick = { episodeRetry++ }) { Text("Retry episodes") } }
                        } else {
                            item { Text("Choose season", fontSize = 20.sp, fontWeight = FontWeight.Bold) }
                            item {
                                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    episodeList.map { it.season }.distinct().forEach { season ->
                                        if (season == chosenSeason) TvButton(onClick = { chosenSeason = season; chosenEpisode = null }) { Text("Season $season") }
                                        else TvButton(outlined = true, onClick = { chosenSeason = season; chosenEpisode = null }) { Text("Season $season") }
                                    }
                                }
                            }
                            items(episodeList.filter { it.season == chosenSeason }, key = { "${it.season}:${it.number}:${it.page}" }) { episode ->
                                var episodeFocused by remember { mutableStateOf(false) }
                                Row(Modifier.fillMaxWidth().onFocusChanged { episodeFocused = it.hasFocus }
                                    .border(if (episodeFocused) 2.dp else 0.dp,
                                        if (episodeFocused) Color(0xFFFFD600) else Color.Transparent, RoundedCornerShape(8.dp))
                                    .background(if (chosenEpisode == episode) panel else background, RoundedCornerShape(8.dp))
                                    .clickable { chosenEpisode = episode }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text("S${episode.season} · ${episode.name}", color = Color.White)
                                    Spacer(Modifier.weight(1f))
                                    if (chosenEpisode == episode) Text("✓", color = accent)
                                }
                            }
                            item { TvButton(onClick = {
                                chosenEpisode?.let {
                                    if (it.metadataOnly) openPlayback(item.page, MovieLandPlayRequest(it.season, it.number))
                                    else { store.mark(it.page); watched = store.watched(); openPlayback(it.page) }
                                }
                            }, enabled = chosenEpisode != null && !resolvingPlayer) {
                                Text(if (resolvingPlayer) "Opening player…" else "▶ Play selected episode")
                            } }
                        }
                    } else {
                        item { TvButton(onClick = { store.mark(item.page); watched = store.watched(); openPlayback(item.page) }, enabled = !resolvingPlayer) { Text(if (resolvingPlayer) "Opening player…" else "▶ Play movie") } }
                    }
                    item { Spacer(Modifier.height(24.dp)) }
                }
            }
            else -> {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Tab.entries.forEach { t ->
                        TvTextButton(onClick = { tab = t; if (searching) { search = ""; searchPage = 1 } }, modifier = Modifier.weight(1f)) {
                            Text(t.name, color = if (tab == t) accent else Color.LightGray, fontSize = 12.sp, maxLines = 1)
                        }
                    }
                }
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (message.isNotBlank()) Text(message, color = Color.Yellow)
                if (searching) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        if (catalogPagingBusy || loading || movieCatalogCanContinue || seriesCatalogCanContinue) {
                            LinearProgressIndicator(Modifier.weight(1f))
                            Spacer(Modifier.width(8.dp))
                            Text("Searching all categories…", fontSize = 12.sp, color = Color.LightGray)
                        } else {
                            Text("All loaded movies and series", color = Color.LightGray, fontSize = 12.sp, modifier = Modifier.weight(1f))
                            TvTextButton(onClick = {
                                val forSeries = searchNextSeries
                                searchNextSeries = !forSeries
                                loadMoreMovieLand(forSeries)
                            }) { Text("Search more") }
                        }
                    }
                } else if (tab == Tab.Movies || tab == Tab.Series) {
                    val forSeries = tab == Tab.Series
                    val catalogStatus = if (forSeries) movieLandSeriesStatus else movieLandMovieStatus
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        if (catalogPagingBusy || (if (forSeries) seriesCatalogCanContinue else movieCatalogCanContinue)) {
                            LinearProgressIndicator(Modifier.weight(1f))
                            Spacer(Modifier.width(8.dp))
                            Text("Scanning more categories…", fontSize = 12.sp, color = Color.LightGray)
                        }
                        else Text(catalogStatus, color = Color.LightGray, fontSize = 12.sp, maxLines = 2, modifier = Modifier.weight(1f))

                    }
                }
                val baseMovies = remember(movies) { movies.distinctBy(::titleIdentity) }
                val baseSeries = remember(series) { series.distinctBy(::titleIdentity) }
                // Search the complete in-memory catalog first, not the currently displayed page.
                val listed = remember(movies, series, tab, search, catalogOrder, watched, favorites) {
                    val candidates = if (searching) baseMovies + baseSeries else when (tab) {
                        Tab.Home -> (0 until maxOf(minOf(baseMovies.size, 12), minOf(baseSeries.size, 12))).flatMap { index ->
                            listOfNotNull(baseMovies.getOrNull(index), baseSeries.getOrNull(index))
                        }
                        Tab.Movies -> baseMovies
                        Tab.Series -> baseSeries
                        Tab.History -> (movies + series).filter { it.page in watched }.distinctBy(::titleIdentity)
                        Tab.Favorites -> (movies + series).filter { it.page in favorites }.distinctBy(::titleIdentity)
                    }
                    val matches = candidates.filter { !searching || it.title.contains(search.trim(), ignoreCase = true) }
                    if (searching || tab == Tab.Home || tab == Tab.Movies || tab == Tab.Series)
                        displayCatalog(matches, catalogOrder) else matches
                }
                val paged = searching || tab == Tab.Movies || tab == Tab.Series
                val pageCount = maxOf(1, (listed.size + CATALOG_PAGE_SIZE - 1) / CATALOG_PAGE_SIZE)
                val currentPage = (when {
                    searching -> searchPage
                    tab == Tab.Series -> seriesPage
                    else -> moviePage
                }).coerceIn(1, pageCount)
                val pageItems = remember(listed, currentPage, paged) {
                    if (paged) listed.drop((currentPage - 1) * CATALOG_PAGE_SIZE).take(CATALOG_PAGE_SIZE) else listed
                }
                fun changePage(number: Int) {
                    val valid = number.coerceIn(1, pageCount)
                    when {
                        searching -> searchPage = valid
                        tab == Tab.Series -> seriesPage = valid
                        else -> moviePage = valid
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("${if (searching) "Search" else tab.name} (${listed.size})", fontSize = 19.sp, fontWeight = FontWeight.Bold, color = Color.White)
                    Spacer(Modifier.weight(1f))
                    if (searching || tab == Tab.Home || tab == Tab.Movies || tab == Tab.Series) {
                        TvTextButton(onClick = {
                            catalogOrder = if (catalogOrder == CatalogOrder.Newest)
                                CatalogOrder.Alphabetical else CatalogOrder.Newest
                            moviePage = 1; seriesPage = 1; searchPage = 1
                        }) {
                            Text(if (catalogOrder == CatalogOrder.Newest) "Sort: Newest" else "Sort: A–Z")
                        }
                    }
                    TvTextButton(onClick = {
                        scope.launch {
                            if (catalogPagingBusy || loading) return@launch
                            loading = true
                            movieLandMovieReader.close(); movieLandSeriesReader.close()
                            movieArchiveReader.reset(); seriesArchiveReader.reset()
                            movieArchiveMore = true; seriesArchiveMore = true
                            movieRenderedMore = true; seriesRenderedMore = true
                            movieLandMovieStatus = ""; movieLandSeriesStatus = ""
                            movieCatalogCanContinue = true; seriesCatalogCanContinue = true
                            moviePage = 1; seriesPage = 1; searchPage = 1
                            movies = try { mergeMovieLandCatalog(readCombinedCatalog(false), movies.filter { isMovieLandPage(it.page) }) } catch (_: Exception) { movies }
                            series = try { mergeMovieLandCatalog(readCombinedCatalog(true), series.filter { isMovieLandPage(it.page) }) } catch (_: Exception) { series }
                            loading = false
                        }
                    }) { Text("Refresh") }
                }
                if (paged) CatalogPageSelector(currentPage, pageCount, listed.size, ::changePage)
                val gridState = rememberLazyGridState()
                LaunchedEffect(tab, searching, search, currentPage, catalogOrder) { if (pageItems.isNotEmpty()) gridState.scrollToItem(0) }
                if (listed.isEmpty() && !loading && !catalogPagingBusy) {
                    Text(if (searching) "No matching titles found." else "No titles available.", color = Color.LightGray, modifier = Modifier.padding(top = 20.dp))
                }
                LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 150.dp), state = gridState, modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(pageItems, key = { it.page }) { item ->
                        var cardFocused by remember { mutableStateOf(false) }
                        Column(Modifier
                            .onFocusChanged { cardFocused = it.hasFocus }
                            .border(if (cardFocused) 3.dp else 1.dp,
                                if (cardFocused) Color(0xFFFFD600) else panel, RoundedCornerShape(10.dp))
                            .background(panel, RoundedCornerShape(10.dp))
                            .clickable { selected = item; chosenEpisode = null; episodeList = emptyList(); loadingEpisodes = item.series; episodeLoadError = false }
                            .padding(8.dp)) {
                            if (item.poster != null) AsyncImage(model = ImageRequest.Builder(context).data(item.poster).crossfade(true).build(),
                                contentDescription = item.title, modifier = Modifier.fillMaxWidth().height(200.dp))
                            else Box(Modifier.fillMaxWidth().height(200.dp), contentAlignment = Alignment.Center) { Text("🎬", fontSize = 40.sp) }
                            Text(item.title, color = Color.White, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(if (item.series) "Series · Episodes" else "Movie · Play", color = accent, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}

/** Advance through FarsiPlex's preview *after normal site authorization*.
 * Both a title page and /play-quick-view/ are intermediate stages. V1.5
 * mistakenly stopped at /play-quick-view/, which is not the video player.
 * Click only first-party playback links / clearly identified media controls;
 * never click the ad-unlock dialog or an unrelated advertisement. */
private const val followFinalPlayerScript = """
(function(){
  var path=(location.pathname||'').toLowerCase();
  if(path.indexOf('/play-hq-player/')===0) return 'final';
  var quick=path.indexOf('/play-quick-view/')===0;
  var title=/^\/(movie|episode)\//.test(path);
  if(!quick && !title) return 'other';
  function visible(el){
    if(!el || !el.getBoundingClientRect) return false;
    var r=el.getBoundingClientRect(), s=getComputedStyle(el);
    return r.width>8 && r.height>8 && s.display!=='none' && s.visibility!=='hidden';
  }
  // Do not automate any gated advertising or content-access action.
  var blocks=[...document.querySelectorAll('[role=dialog],.modal,.modal-dialog,.popup,.unlock-modal,[class*=unlock]')];
  if(blocks.some(function(el){
    return visible(el) && /unlock more content|view a short ad|watch.{0,35}to unlock/i.test((el.textContent||'').slice(0,1300));
  })) return 'unlock-required';
  // Retry a first-party Play click once if WebView did not navigate.
  // Slower Android TV devices sometimes ignore a synthetic click. Never loop.
  var attempts=window.__robinAutoPreviewAttempts||0;
  if(attempts>=2) return 'navigation-stalled';
  if(window.__robinAutoPreviewAttempted &&
     Date.now()-(window.__robinAutoPreviewLastClick||0)<2500) return 'waiting-for-navigation';
  var blocked='[role=dialog],.modal,.popup,[class*=unlock],ins.adsbygoogle,.adsbygoogle,[class*=ad-banner]';
  function safe(el){return visible(el) && !el.closest(blocked);}
  function onSite(raw){
    try { var u=new URL(raw, location.href); return u.origin===location.origin && u.protocol==='https:'; }
    catch(e){return false;}
  }
  // Follow ORIGINAL elements to preserve FarsiPlex's selected-title/session context.
  var links=[...document.querySelectorAll('a[href],button[data-href],[data-url],[data-href]')].filter(safe);
  var linksToPlayer=links.filter(function(el){
    var raw=el.getAttribute('href')||el.getAttribute('data-href')||el.getAttribute('data-url')||'';
    if(!onSite(raw)) return false;
    var p=new URL(raw,location.href).pathname.toLowerCase();
    return quick ? p.indexOf('/play-hq-player/')===0 : /^\/play-(hq-player|quick-view)\/?$/.test(p);
  });
  if(linksToPlayer.length){
    linksToPlayer.sort(function(a,b){
      function score(el){var t=((el.textContent||'')+' '+(el.className||'')+' '+(el.getAttribute('aria-label')||'')).toLowerCase();
        return (/\b(play|watch|video)\b/.test(t)?3:0)+(el.closest('[class*=poster],[class*=player],[class*=video]')?2:0);}
      return score(b)-score(a);
    });
    window.__robinAutoPreviewAttempted=true;
    window.__robinAutoPreviewAttempts=attempts+1;
    window.__robinAutoPreviewLastClick=Date.now();
    linksToPlayer[0].click();
    return quick?'opening-final-player':'opening-playback-page';
  }
  // FarsiPlex's quick-view often has a big Play overlay on the poster, with
  // no readable text. Locate the overlay or the play icon's clickable parent.
  var selectors=[
    'a.play','a[class*=play]','a[class*=watch]','button[class*=play]','button[class*=watch]','[role=button][class*=play]',
    '[class*=play-overlay]','[class*=play-button]','[class*=play-btn]',
    '[class*=watch-button]','[class*=video-play]','[class*=player-play]',
    '[data-action*=play]','[aria-label*=Play]','[title*=Play]',
    '[onclick*=play]','[onclick*=Play]'
  ];
  var nodes=[...document.querySelectorAll(selectors.join(','))];
  // Include clickable parents of graphical (textless) Play symbols.
  document.querySelectorAll('.fa-play,[class*=icon-play],svg[class*=play],i[class*=play]').forEach(function(icon){
    var parent=icon.closest('a,button,[role=button],[onclick],[class*=play]');
    if(parent) nodes.push(parent);
  });
  var candidates=[...new Set(nodes)].filter(function(el){
    if(!safe(el)) return false;
    var href=el.getAttribute('href')||'';
    if(href && !onSite(href) && href!=='#' && href.indexOf('javascript:')!==0) return false;
    var t=((el.textContent||'')+' '+(el.className||'')+' '+(el.id||'')+' '+(el.getAttribute('aria-label')||'')).toLowerCase().slice(0,240);
    if(/advert|banner|sponsor|download|unlock|trailer|share/.test(t)) return false;
    return /\bplay\b|play-|play_|-play|_play|watch|video/.test(t) || !!el.querySelector('.fa-play,[class*=icon-play],svg[class*=play]');
  });
  candidates.sort(function(a,b){
    function score(el){
      var r=el.getBoundingClientRect(), t=((el.className||'')+' '+(el.getAttribute('aria-label')||'')).toLowerCase();
      return (el.closest('[class*=poster],[class*=preview],[class*=video],[class*=player],[class*=cover]')?8:0)
       +(/play/.test(t)?3:0)+(r.width>50&&r.width<500?2:0);
    }
    return score(b)-score(a);
  });
  if(candidates.length){
    window.__robinAutoPreviewAttempted=true;
    window.__robinAutoPreviewAttempts=attempts+1;
    window.__robinAutoPreviewLastClick=Date.now();
    candidates[0].click();
    return quick?'opening-final-from-preview':'opening-preview';
  }
  return quick?'preview-needs-tap':'title-needs-tap';
})();
"""

/** The user has requested playback. When FarsiPlex presents its REQUIRED
 *  access-ad dialog, try its first-party "View a short ad" control ONCE per
 *  newly presented dialog. A second, new dialog after changing player/quality
 *  is eligible for a new attempt; the old two-minute sessionStorage lockout
 *  prevented that. This NEVER marks an advertisement watched or bypasses the
 *  provider's access requirements. A scripted click may be rejected. */
private const val startRequiredAccessAdScript = """
(function(){
  if(!/^(www\.)?farsiplex\.com$/i.test(location.hostname)) return 'offsite';
  function visible(el){
    if(!el || !el.getBoundingClientRect) return false;
    var r=el.getBoundingClientRect(), cs=getComputedStyle(el);
    return r.width>6 && r.height>6 && cs.visibility!=='hidden' && cs.display!=='none';
  }
  function txt(el){return (el.innerText||el.textContent||'').replace(/\s+/g,' ').trim();}
  function eligibleRoot(el){
    if(!visible(el)) return false;
    var t=txt(el).toLowerCase();
    return t.includes('unlock more content') && t.includes('view a short ad') && t.length<1800;
  }
  // This can only see the FarsiPlex document, NOT protected cross-origin ad frames.
  var roots=[...document.querySelectorAll('[role="dialog"],[aria-modal="true"],.modal,.modal-dialog,.popup,.unlock-modal,[class*="unlock"],[id*="unlock"]')].filter(eligibleRoot);
  if(!roots.length){
    var headings=[...document.querySelectorAll('h1,h2,h3,h4,div,span,p,strong')].filter(function(el){
      return visible(el) && txt(el).toLowerCase()==='unlock more content';
    });
    for(var i=0;i<headings.length;i++){
      var el=headings[i];
      for(var depth=0;depth<6 && el;depth++,el=el.parentElement){
        if(eligibleRoot(el)){roots.push(el);break;}
      }
    }
  }
  var state=window.__robinAccessState;
  if(!state) state=window.__robinAccessState={root:null,shown:false,attempted:false,lastAttempt:0};
  // Some providers reuse the SAME popup element when changing Player/quality;
  // mark the old prompt finished when a genuine source selector is clicked.
  if(!window.__robinSourceChangeListener){
    window.__robinSourceChangeListener=true;
    document.addEventListener('click',function(event){
      var el=event.target && event.target.closest && event.target.closest('button,a,li,[role="button"],[role="tab"]');
      if(!el) return;
      var title=txt(el);
      if(!/^(?:Player\s*[1-9]|(?:360|480|720|1080|1440|2160)\s*p?)$/i.test(title)) return;
      if(el.closest('[role="dialog"],.modal,.modal-dialog,.popup,.unlock-modal')) return;
      var st=window.__robinAccessState;
      if(st){st.shown=false;st.root=null;st.attempted=false;}
    },true);
  }
  if(!roots.length){
    // The old prompt was dismissed. Allow another click if a NEW prompt appears.
    state.shown=false;
    state.root=null;
    state.attempted=false;
    return 'not-shown';
  }
  // Prefer the smallest actual dialog, rather than an outer page container.
  roots.sort(function(a,b){return txt(a).length-txt(b).length;});
  var root=roots[0], now=Date.now();
  if(!state.shown || state.root!==root){
    state.root=root;
    state.shown=true;
    state.attempted=false;
  }
  if(state.attempted){
    return now-state.lastAttempt<1400 ? 'click-pending' : 'still-visible';
  }
  // A freshly replaced DOM node may still represent the same offerwall.
  // This short safety interval avoids repeated accidental ad interactions.
  if(now-state.lastAttempt<5000) return 'cooldown';
  function actionable(el){return el.closest('button,a,[role="button"],[onclick],input[type="button"],[tabindex]');}
  var candidates=[...root.querySelectorAll('button,a,[role="button"],[onclick],label,span,div,p')].filter(function(el){
    if(!visible(el)) return false;
    var t=txt(el).toLowerCase();
    return t.includes('view a short ad') && t.length<160 &&
      !/withdraw money|transfer money|install extension|learn more|download now/.test(t);
  });
  candidates.sort(function(a,b){return txt(a).length-txt(b).length;});
  for(var j=0;j<candidates.length;j++){
    var el=candidates[j], button=actionable(el);
    if(!button){
      for(var cur=el, depth=0;depth<3 && cur && cur!==root;depth++,cur=cur.parentElement){
        if(cur.onclick || getComputedStyle(cur).cursor==='pointer'){button=cur;break;}
      }
    }
    // FarsiPlex sometimes attaches its click listener to a plain option card
    // without role=button/onclick. Clicking the short, exact option label lets
    // the browser bubble the event to that card; never click the whole dialog.
    if(!button && el!==root && typeof el.click==='function') button=el;
    if(!button || !root.contains(button) || !visible(button)) continue;
    var href=button.getAttribute('href')||'';
    if(href && href!=='#' && !href.startsWith('javascript:')){
      try{if(new URL(href,location.href).origin!==location.origin) continue;}
      catch(e){continue;}
    }
    state.attempted=true;
    state.lastAttempt=now;
    try{button.click();}catch(e){return 'manual-required';}
    // A click() returning does NOT mean the provider accepted it.
    return 'click-attempted';
  }
  return 'manual-required';
})();
"""

/** Hide obvious ad banners without touching FarsiPlex's legitimate "View a short ad" unlock dialog.
 * An unlock wall is access control, not a removable popup. */
/** Dismiss only an explicitly closable display-ad overlay in the first-party
 * document. Never click the ad itself or any provider access/unlock control.
 * Cross-origin frames and external Chrome tabs are deliberately not touched. */
private const val dismissClosableDisplayAdScript = """
(function(){
  if(!/^(www\.)?farsiplex\.com$/i.test(location.hostname)) return 'not-first-party';
  function visible(el){
    if(!el||!el.getBoundingClientRect)return false;
    var r=el.getBoundingClientRect(),s=getComputedStyle(el);
    return r.width>6&&r.height>6&&s.display!=='none'&&s.visibility!=='hidden';
  }
  function protectedAccess(el){
    for(var p=el,n=0;p&&n<7;n++,p=p.parentElement){
      var t=(p.innerText||p.textContent||'').toLowerCase().slice(0,2000);
      if(t.includes('unlock more content')&&t.includes('view a short ad'))return true;
      if(p===document.body)break;
    }
    return false;
  }
  function adContainer(el){
    for(var p=el,n=0;p&&n<5;n++,p=p.parentElement){
      if(p===document.body)break;
      var name=String(p.className||'')+' '+String(p.id||'')+' '+String(p.getAttribute('role')||'');
      var adMarker=/\b(advertisement|sponsored|ad-overlay|ad-popup|ad-modal|adsense|ad-container|ad-wrapper|google-auto-placed|interstitial)\b/i.test(name);
      var adIframe=!!p.querySelector('iframe[src*="doubleclick"],iframe[src*="googlesyndication"],ins.adsbygoogle,[data-ad-client]');
      if(adMarker||adIframe)return p;
    }
    return null;
  }
  var candidates=[...document.querySelectorAll('button,a,[role="button"],[aria-label],[title]')];
  for(var i=0;i<candidates.length;i++){
    var button=candidates[i];
    if(!visible(button)||protectedAccess(button))continue;
    var label=(button.getAttribute('aria-label')||button.getAttribute('title')||button.innerText||button.textContent||'').trim().toLowerCase();
    if(!/^(close|close ad|close advertisement|dismiss ad|×|✕|x)$/.test(label))continue;
    var wrapper=adContainer(button);
    if(!wrapper||!visible(wrapper)||protectedAccess(wrapper))continue;
    // The button must be in the ad overlay, not the player or page navigation.
    if(button.closest('[class*="player"],[id*="player"],video'))continue;
    if(wrapper.contains(document.querySelector('video')||document.createElement('video')))continue;
    button.click();
    return 'closed-display-ad';
  }
  return 'nothing-to-close';
})();
"""

private const val playerAdCleaner = """
(function(){
  if (window.__robinAdCleanerInstalled) {
    window.__robinCleanBanners(); return 'refreshed';
  }
  window.__robinAdCleanerInstalled=true;
  // Cosmetic filtering only. The 24-hour access dialog and actual player ads
  // must remain accessible so FarsiPlex can grant playback normally.
  var selectors=[
    'ins.adsbygoogle','.adsbygoogle','.google-auto-placed',
    '[id^="google_ads_iframe"]','[id^="google_ads_"]','[id^="aswift_"]',
    '[id^="div-gpt-ad"]','[id*="google-adsense-platform-ads-anchor"]',
    '[id*="google_adsense_anchor"]','[data-ad-client]','[data-ad-slot]',
    '[data-google-query-id]', '.ad-banner','.banner-ad','.advertisement',
    '.adsense','.ad-unit','.ad-slot','.ad-wrapper','.advertising-banner',
    '.ad-container','.sticky-ad','.floating-ad','.top-banner',
    '.bottom-banner','.ezoic-ad','.adthrive-ad'
  ].join(',');
  function shortText(el){return (el.textContent||'').replace(/\s+/g,' ').trim().slice(0,2000).toLowerCase();}
  function isUnlock(el){
    if(!el) return false;
    // Inspect the actual dialog content rather than treating every .popup as
    // protected; some banner ad wrappers also use that class.
    for(var p=el, n=0; p && n<7 && p!==document.body; p=p.parentElement,n++){
      if(!p.matches || !p.matches('[role="dialog"],[aria-modal="true"],.modal,.modal-dialog,.popup,[class*="unlock"],[id*="unlock"]')) continue;
      var t=shortText(p);
      if(t.indexOf('unlock more content')>=0 && t.indexOf('view a short ad')>=0) return true;
    }
    return false;
  }
  function ownsPlayer(el){
    if(!el || !el.querySelector) return false;
    var t=shortText(el);
    return (t.includes('player 1') && t.includes('player 2')) ||
      t.includes('video sources') || !!el.querySelector('video,[id*="jwplayer"],[class*="jwplayer"]');
  }
  function insidePlayer(el){
    return !!el.closest('video,[class*="jwplayer"],[id*="jwplayer"],[class*="video-player"],[id*="video-player"]');
  }
  function conceal(el){
    if(!el || el===document.body || el===document.documentElement || isUnlock(el) || insidePlayer(el) || ownsPlayer(el)) return false;
    el.setAttribute('data-robin-banner','hidden');
    el.style.setProperty('display','none','important');
    el.style.setProperty('height','0','important');
    el.style.setProperty('min-height','0','important');
    el.style.setProperty('margin','0','important');
    el.style.setProperty('padding','0','important');
    return true;
  }
  var style=document.createElement('style');
  style.id='robin-banner-style';
  style.textContent='[data-robin-banner="hidden"]{display:none!important;height:0!important;min-height:0!important;margin:0!important;padding:0!important;}';
  (document.head||document.documentElement).appendChild(style);
  function clean(){
    document.querySelectorAll(selectors).forEach(function(el){
      var parent=el.parentElement;
      if(!conceal(el)) return;
      // Collapse space reserved for a single ad, but never a container with
      // player tabs, source/quality choices, or the legitimate access prompt.
      for(var n=0;n<2 && parent && parent!==document.body;n++){
        if(ownsPlayer(parent)||isUnlock(parent)) break;
        var cls=((parent.className||'')+' '+(parent.id||'')).toLowerCase();
        var adWrapper=/adsbygoogle|ad-container|ad-wrapper|adsense|ad-slot|ad-unit|google|aswift|anchor-ad|banner-ad|top-banner|sticky-ad/.test(cls);
        var onlyHidden=Array.from(parent.children).every(function(child){
          return child.getAttribute('data-robin-banner')==='hidden' ||
            (child.matches && child.matches('script,style,noscript'));
        });
        if(!(adWrapper||onlyHidden) || shortText(parent).length>140) break;
        var next=parent.parentElement;
        conceal(parent);parent=next;
      }
    });
    // Advertising iframes often arrive only after the site has initialized.
    document.querySelectorAll('iframe[src],iframe[id]').forEach(function(frame){
      if(isUnlock(frame)||insidePlayer(frame)) return;
      var src=(frame.getAttribute('src')||'').toLowerCase();
      var id=(frame.id||'').toLowerCase();
      if(/doubleclick\.net|googlesyndication\.com|googleadservices\.com|adservice\.google/.test(src) ||
         /^google_ads_iframe|^aswift_/.test(id)) conceal(frame);
    });
  }
  window.__robinCleanBanners=clean;
  clean();
  var pending=false;
  new MutationObserver(function(){
    if(pending)return;pending=true;
    setTimeout(function(){pending=false;clean();},250);
  }).observe(document.documentElement,{childList:true,subtree:true});
  return 'installed';
})();
"""

/** Make the final FarsiPlex page a dedicated player surface, not a website inside
 * the player. We hide only site navigation / unrelated article content. The actual
 * video, its Player 1/2/3 tabs, quality links and required access dialog stay live.
 * FarsiPlex sometimes builds its header AFTER the document load, hence the observer. */
private const val compactPlaybackScript = """
(function(){
  if (window.__robinCompactPlayerInstalled) { window.__robinCleanPlayerPage(); return 'refreshed'; }
  window.__robinCompactPlayerInstalled = true;
  var style=document.createElement('style');
  style.id='robin-final-player-only';
  style.textContent=`
    /* Hide the FarsiPlex website chrome; NOT the app's Back button. */
    body > header, header[role="banner"], [role="banner"],
    #header, #site-header, #masthead, #navbar,
    .site-header, .main-header, .header-wrap, .header-area,
    .header-main, .header-inner, .mobile-header, .mobile-nav,
    .site-navigation, .main-navigation, .header-menu,
    .navbar, .navbar-header, .navigation-bar,
    .site-branding, .header-branding, .header-logo,
    .site-logo, .custom-logo-link, .logo-area, .logo-container,
    .menu-toggle, .nav-toggle, .search-toggle, .hamburger,
    .mobile-menu, .header-search, .header-menu,
    footer.site-footer, .site-footer, #colophon,
    .breadcrumbs, .breadcrumb, aside.widget-area, .sidebar {
      display:none!important; max-height:0!important; margin:0!important;
      padding:0!important; overflow:hidden!important;
    }
    [data-robin-site-chrome="hidden"], [data-robin-unrelated="hidden"] {
      display:none!important; max-height:0!important; margin:0!important;
      padding:0!important; overflow:hidden!important;
    }
    html,body { scroll-behavior:auto!important; }
    body { padding-top:0!important; }
  `;
  (document.head||document.documentElement).appendChild(style);
  var danger='[role="dialog"],[aria-modal="true"],.modal,.modal-dialog,.unlock-modal,[class*="unlock"],[id*="unlock"]';
  function containsPlayback(el){
    if (!el) return false;
    var text=(el.textContent||'').slice(0,9000);
    return /video sources|player\s*1\s*player\s*2/i.test(text) ||
      !!el.querySelector('video,[class*="jwplayer"],[id*="jwplayer"]');
  }
  function containsUnlock(el){
    if(!el) return false;
    if (el.matches(danger) || el.querySelector(danger)) return true;
    var text=(el.textContent||'').slice(0,1700);
    return /unlock more content/i.test(text) && /view a short ad/i.test(text);
  }
  function hide(el,kind){
    if(!el || el===document.body || el===document.documentElement || containsUnlock(el) || containsPlayback(el)) return false;
    el.setAttribute(kind==='article'?'data-robin-unrelated':'data-robin-site-chrome','hidden');
    return true;
  }
  function nearTop(el){
    var r=el.getBoundingClientRect();
    return r.width>0 && r.height>0 && r.top<450 && r.bottom> -10;
  }
  function looksLikeSiteBrand(el){
    var label=(el.getAttribute('alt')||'')+' '+(el.getAttribute('title')||'')+' '+
      (el.getAttribute('aria-label')||'')+' '+(el.textContent||'').slice(0,90);
    var cl=(String(el.className||'')+' '+(el.id||'')).toLowerCase();
    var src=(el.getAttribute('src')||'').toLowerCase();
    return /farsi\s*plex|فارسی\s*plex/i.test(label) ||
      (/(logo|branding)/.test(cl) && /(farsi|logo)/.test(src+' '+label.toLowerCase()));
  }
  function cleanNavigation(){
    /* The actual website sometimes uses a plain div for its top logo/menu/search
       rather than the standard WordPress header classes. Find that row. */
    var brands=document.querySelectorAll('img[alt],a[href], [class*="logo"],[class*="brand"], [id*="logo"]');
    for(var i=0;i<brands.length;i++){
      var logo=brands[i];
      if (!nearTop(logo) || !looksLikeSiteBrand(logo)) continue;
      var row=null, parent=logo;
      for(var step=0;step<5 && parent && parent!==document.body;step++,parent=parent.parentElement){
        var r=parent.getBoundingClientRect();
        if(r.height>15 && r.height<230 && r.width>=Math.min(window.innerWidth*0.65,320) &&
           r.top<450 && !containsPlayback(parent) && !containsUnlock(parent)) row=parent;
      }
      // If the site's toolbar has its own row, remove it as a unit; otherwise
      // at least remove the logo itself (without removing the video container).
      hide(row || logo,'chrome');
    }
    /* Sometimes the logo is a background image and has no alt/title.
       Hide the site-home link near the top, but never the player/quality row. */
    document.querySelectorAll('a[href],img[src],input[type="search"]').forEach(function(el){
      if(!nearTop(el))return;
      var raw=((el.getAttribute('href')||'')+' '+(el.getAttribute('src')||'')+' '+
        (el.getAttribute('alt')||'')+' '+(el.className||'')).toLowerCase();
      var siteHome=false;
      try{var u=new URL(el.getAttribute('href')||'#',location.href);
        siteHome=u.hostname===location.hostname && (u.pathname==='/'||u.pathname==='/explore/');}
      catch(e){}
      if(siteHome || /farsiplex.*logo|logo.*farsiplex|فارسی.*plex/.test(raw)){
        var parent=el.closest('a')||el;
        hide(parent,'chrome');
      }
    });
    /* Independently hide menu/search affordances when the logo isn't an image. */
    var triggers=document.querySelectorAll(
      '.menu-toggle,.search-toggle,.mobile-menu-toggle,.navbar-toggle,'+
      '.hamburger,.hamburger-menu,[aria-label*="menu" i],[aria-label*="search" i],'+
      '[class*="header-search"],[class*="header-menu"],'+
      'header form[role="search"], header input[type="search"]');
    for(var j=0;j<triggers.length;j++){
      var item=triggers[j];
      if(!nearTop(item)) continue;
      var container=item.closest('button,a,[role="button"]')||item;
      hide(container,'chrome');
    }
    document.querySelectorAll('header,nav,[role="banner"],.site-header,.main-header').forEach(function(n){
      var r=n.getBoundingClientRect();
      if(r.top<450 && r.height<260) hide(n,'chrome');
    });
  }
  function cleanArticles(){
    /* FarsiPlex currently appends an unrelated movie-list article below the
       real player/source list. Do not remove an article that owns the player. */
    document.querySelectorAll('h1,h2,h3,h4').forEach(function(heading){
      var title=(heading.textContent||'').trim();
      if(!/^the 15 best iranian movies of all time/i.test(title)) return;
      var section=heading.closest('article,.post,.blog-post,.entry-content,.post-content,.article-content');
      if(section && hide(section,'article')) return;
      // The site sometimes places this article in generic divs. Walk up to
      // the largest dedicated article container, stopping BEFORE the player.
      var candidate=heading, ancestor=heading.parentElement;
      for(var depth=0;depth<6 && ancestor && ancestor!==document.body;depth++,ancestor=ancestor.parentElement){
        if(containsPlayback(ancestor) || containsUnlock(ancestor)) break;
        if((ancestor.textContent||'').length>22000) break;
        candidate=ancestor;
      }
      hide(candidate,'article');
    });
  }
  var cleaning=false;
  window.__robinCleanPlayerPage=function(){
    if(cleaning) return;
    cleaning=true;
    try { cleanNavigation(); cleanArticles(); } finally { cleaning=false; }
  };
  window.__robinCleanPlayerPage();
  var scheduled=false, lastScan=Date.now();
  var observer=new MutationObserver(function(){
    if(scheduled) return;
    scheduled=true;
    // Player frameworks frequently modify the DOM. Throttle layout checks
    // to avoid unnecessary CPU use and video stuttering on Fire TV.
    var wait=Math.max(350,1500-(Date.now()-lastScan));
    setTimeout(function(){
      scheduled=false;lastScan=Date.now();window.__robinCleanPlayerPage();
    },wait);
  });
  observer.observe(document.documentElement,{childList:true,subtree:true});
  return 'installed';
})();
"""

/** On a legitimate, unlocked playback page, bring the real player/source section
 * into view rather than making the viewer search through the article. */
private fun focusAvailablePlayerScript(): String = """
(function(){
  if(window.__robinPlayerLocated) return 'located';
  function shown(el){
    if(!el || !el.getBoundingClientRect) return false;
    var r=el.getBoundingClientRect(), st=getComputedStyle(el);
    return r.width>50 && r.height>14 && st.display!=='none' && st.visibility!=='hidden';
  }
  // The first iframe on FarsiPlex can be a large advertisement. Never use a
  // generic iframe as the scroll target; prefer Player 1 or Video Sources.
  var choices=[...document.querySelectorAll('button,a,[role="tab"],li,div,span,h2,h3,h4')];
  var target=choices.find(function(el){
    var t=(el.textContent||'').trim().replace(/\s+/g,' ');
    return shown(el) && /^player\s*1$/i.test(t) && t.length<30;
  });
  if(!target) target=choices.find(function(el){
    return shown(el) && /^video sources$/i.test((el.textContent||'').trim());
  });
  if(!target) target=[...document.querySelectorAll('video,[class*="jwplayer"],[id*="jwplayer"]')].find(shown);
  if(!target) return 'waiting';
  window.__robinPlayerLocated=true;
  target.scrollIntoView({block:'start',behavior:'instant'});
  return 'located';
})();
"""

/** Restore ordinary page scrolling after the provider removes its access
 *  overlay. Some offerwalls leave overflow:hidden on html/body, and this
 *  prevents swiping to source/quality choices on phones and TVs. */
private const val restorePlayerScrollScript = """
(function(){
  function hasUnlock(){
    return [...document.querySelectorAll('[role="dialog"],[aria-modal="true"],.modal,.modal-dialog')].some(function(el){
      var r=el.getBoundingClientRect(),t=(el.textContent||'').toLowerCase();
      return r.width>50&&r.height>50&&t.includes('unlock more content')&&t.includes('view a short ad');
    });
  }
  if(hasUnlock()) return 'unlock-visible';
  [document.documentElement,document.body,...document.querySelectorAll('main,#content,.site-content,.content-area,[class*="scroll"],[class*="wrapper"]')].forEach(function(el){
    if(!el)return;
    var css=getComputedStyle(el);
    if(/hidden|clip/.test(css.overflowY) && el.scrollHeight>el.clientHeight+50)
      el.style.setProperty('overflow-y','auto','important');
    if(css.touchAction==='none')el.style.setProperty('touch-action','pan-y','important');
  });
  return 'scroll-ready';
})();
"""

/** Compact advertising that is outside the player and access dialog. In addition
 * to hiding the ad iframe, collapse its dedicated host wrapper, otherwise a
 * blank full-width banner continues to consume most of the phone viewport. */
private const val reduceFinalAdSpaceScript = """
(function(){
  if(!/\/play-hq-player\/?/.test(location.pathname))return 'other-page';
  if(!window.__robinAdSpaceInstalled){
    window.__robinAdSpaceInstalled=true;
    var css=document.createElement('style');
    css.textContent=`
      ins.adsbygoogle,.adsbygoogle,.google-auto-placed,
      [data-ad-client],[data-ad-slot],[data-google-query-id],
      [id^="google_ads_iframe"],[id^="aswift_"],
      [id*="google_adsense_anchor"],.ad-banner,.top-banner,
      [data-robin-adspace="hidden"]{
        display:none!important;visibility:hidden!important;
        height:0!important;min-height:0!important;max-height:0!important;
        margin:0!important;padding:0!important;overflow:hidden!important;
      }
    `;
    (document.head||document.documentElement).appendChild(css);
  }
  function isUnlock(el){
    for(var n=el,i=0;n&&i<6;i++,n=n.parentElement){
      if(!n.matches)continue;
      if(!n.matches('[role="dialog"],[aria-modal="true"],.modal,.popup,[class*="unlock"]'))continue;
      var t=(n.textContent||'').toLowerCase();
      if(t.includes('unlock more content')&&t.includes('view a short ad'))return true;
    }
    return false;
  }
  function hasControls(n){
    var text=(n.textContent||'').toLowerCase().slice(0,20000);
    return text.includes('video sources')||
      (text.includes('player 1')&&text.includes('player 2'))||
      !!n.querySelector('video,[id*="jwplayer"],[class*="jwplayer"]');
  }
  function collapse(n){
    if(!n||n===document.body||n===document.documentElement||isUnlock(n)||hasControls(n))return false;
    n.setAttribute('data-robin-adspace','hidden');return true;
  }
  var ads=[...document.querySelectorAll('ins.adsbygoogle,.adsbygoogle,.google-auto-placed,[data-ad-client],[data-ad-slot],[id^="google_ads_iframe"],[id^="aswift_"],iframe[src*="doubleclick"],iframe[src*="googlesyndication"],iframe[src*="googleadservices"],.ad-banner,.top-banner')];
  ads.forEach(function(ad){
    if(isUnlock(ad))return;
    var wrapper=ad;
    for(var i=0;i<4&&wrapper&&wrapper.parentElement;i++){
      var parent=wrapper.parentElement;
      if(parent===document.body||hasControls(parent)||isUnlock(parent))break;
      var children=[...parent.children].filter(function(ch){return !ch.matches('script,style,noscript');});
      var txt=(parent.textContent||'').trim();
      var pclass=String(parent.className||'')+' '+String(parent.id||'');
      var onlyAd=children.length<=2 && children.some(function(ch){return ch===wrapper||ch.contains(ad);}) && txt.length<100;
      if(!onlyAd && !/ad-|adsense|banner|google|advert|sponsor/i.test(pclass))break;
      wrapper=parent;
    }
    collapse(wrapper);
  });
  // Some top ad units arrive as plain iframes without adsbygoogle classes.
  // Only remove frames above the source tabs with clear advertising markers.
  var tabs=[...document.querySelectorAll('button,a,[role="tab"],li,div,span')].find(function(el){
    return (el.textContent||'').trim().toLowerCase()==='player 1' && el.getBoundingClientRect().width>30;
  });
  var tabTop=tabs?tabs.getBoundingClientRect().top:innerHeight;
  document.querySelectorAll('iframe').forEach(function(frame){
    if(isUnlock(frame))return;
    var r=frame.getBoundingClientRect();
    if(r.width<200||r.height<110||r.top>=tabTop)return;
    var id=(frame.id||'')+' '+(frame.className||'')+' '+(frame.getAttribute('title')||'')+' '+(frame.getAttribute('src')||'');
    var parent=frame.parentElement;
    var p=((parent&&parent.id)||'')+' '+((parent&&parent.className)||'');
    if(!/(advert|banner|adsense|adsbygoogle|googleads|googlesyndication|doubleclick|google_ads|aswift|adslot|ad-slot|sponsor|google-auto|adsystem)/i.test(id+' '+p))return;
    if(!collapse(parent))collapse(frame);
  });
  // A Google anchor sometimes reserves a fixed-height host outside its iframe.
  // The host can be collapsed, but never an unlock dialog or player wrapper.
  return 'cleaned:'+ads.length;
})();
"""

/** Find a real source option and scroll its ancestors, not just window. */
private const val scrollToVideoSourcesScript = """
(function(){
  var all=[...document.querySelectorAll('h1,h2,h3,h4,h5,button,a,li,span,div')];
  var target=all.find(function(el){
    var t=(el.textContent||'').trim().replace(/\s+/g,' ').toLowerCase();
    return t==='player 1';
  });
  if(!target)target=all.find(function(el){
    var t=(el.textContent||'').trim().replace(/\s+/g,' ').toLowerCase();
    return t==='video sources'||t==='480'||t==='480p';
  });
  if(!target)return 'not-found';
  // Avoid constantly pulling the page away from a user who is choosing a source.
  if(window.__robinAutoSourcesScrolled) return 'already-scrolled';
  window.__robinAutoSourcesScrolled=true;
  target.scrollIntoView({block:'start',behavior:'instant'});
  var r=target.getBoundingClientRect();
  if(r.top>innerHeight-70 || r.bottom<0){
    for(var p=target.parentElement;p;p=p.parentElement){
      if(p.scrollHeight>p.clientHeight+40){
        p.scrollTop+=(r.top-innerHeight/3);
      }
    }
  }
  return 'moved';
})();
"""

/** On the *final* FarsiPlex page, display the actual player section instead of
 * the site's preceding header/ad blocks. We don't navigate around the site's
 * access checks: while its offerwall is visible, leave the document alone.
 * This uses the three real player tabs as an anchor rather than guessing ad
 * class names. Re-run after dynamic insertions, without removing media nodes. */
private const val isolateFinalPlayerScript = """
(function(){
  if(location.pathname.indexOf('/play-hq-player')!==0 && !(location.hostname.endsWith('farsiland.com') && /^\/(episodes|movies)\//.test(location.pathname)) && location.hostname.indexOf('filmserial.')<0 && !['farsiland.buzz','www.farsiland.buzz'].includes(location.hostname))return 'other-page';
  function visible(el){
    if(!el||!el.getBoundingClientRect)return false;
    var r=el.getBoundingClientRect(),cs=getComputedStyle(el);
    return r.width>10&&r.height>8&&cs.display!=='none'&&cs.visibility!=='hidden';
  }
  function exact(s){
    return [...document.querySelectorAll('button,a,[role="tab"],[role="button"],li,span,div')]
      .find(function(n){return visible(n)&&(n.textContent||'').trim().toLowerCase()===s;});
  }
  var a=exact('player 1'),b=exact('player 2'),c=exact('player 3');
  if(!a||!b||!c)return 'tabs-loading';
  // Find the smallest container containing all three tabs, rather than
  // climbing to a page-wide container that also holds the advertisements.
  var group=a;
  while(group&&group!==document.body&&!(group.contains(b)&&group.contains(c)))
    group=group.parentElement;
  if(!group||group===document.body)return 'tabs-loading';
  function unlock(n){
    if(!n||!n.querySelectorAll)return false;
    var t=(n.textContent||'').toLowerCase();
    if(t.includes('unlock more content')&&t.includes('view a short ad'))return true;
    return [...n.querySelectorAll('[role="dialog"],[aria-modal="true"]')].some(function(d){
      var x=(d.textContent||'').toLowerCase();
      return visible(d)&&x.includes('unlock more content');
    });
  }
  // Keep any access prompt on-screen. Do not suppress provider access checks.
  if([...document.querySelectorAll('[role="dialog"],[aria-modal="true"],.modal,.modal-dialog,[class*="unlock"]')]
       .some(function(d){return visible(d)&&unlock(d);}))return 'unlock-visible';
  var style=document.getElementById('robin-player-layout');
  if(!style){
    style=document.createElement('style');style.id='robin-player-layout';
    style.textContent='[data-robin-hide-before-player="yes"]{display:none!important;height:0!important;min-height:0!important;max-height:0!important;overflow:hidden!important;margin:0!important;padding:0!important;} html,body{overflow-y:auto!important;scroll-behavior:auto!important;}';
    (document.head||document.documentElement).appendChild(style);
  }
  var hidden=0,child=group;
  while(child&&child.parentElement){
    var parent=child.parentElement;
    for(var sibling=parent.firstElementChild;sibling&&sibling!==child;sibling=sibling.nextElementSibling){
      if(unlock(sibling)||sibling.matches('script,style,link,noscript'))continue;
      // Only collapse preceding page chrome and advertisements, not a playing video.
      if(sibling.querySelector('video,[class*="jwplayer"],[id*="jwplayer"]'))continue;
      if(sibling.dataset.robinHideBeforePlayer!=='yes'){
        sibling.dataset.robinHideBeforePlayer='yes';hidden++;
      }
    }
    if(parent===document.body)break;
    child=parent;
  }
  // Some Google ad anchors are fixed overlays and aren't ordinary siblings.
  document.querySelectorAll('ins.adsbygoogle,.google-auto-placed,[id*="google_adsense_anchor"],[id^="aswift_"],[id^="google_ads_iframe"]').forEach(function(el){
    if(!unlock(el)&&!el.contains(group))el.dataset.robinHideBeforePlayer='yes';
  });
  var position=group.getBoundingClientRect().top+window.scrollY;
  window.scrollTo(0,Math.max(0,position-8));
  return 'player-first:'+hidden;
})();
"""

/** The WebView remains inside the app. We do NOT bypass FarsiPlex's 24-hour
 * ad unlock, copy signed streams, or circumvent access controls. The native controls
 * below only click player/quality controls actually present in the page's DOM.
 * Cross-origin iframe controls remain provider-managed. */
private fun findOptionsScript(): String = """
(function(){
 var players=[],quality=[];
 document.querySelectorAll('button,a,[role="tab"],[role="button"],li,span,div,p,strong,label,[class*="source"],[class*="quality"],[class*="server"]').forEach(function(n){
   if(n.children.length>8)return;
   var t=(n.textContent||'').trim().replace(/\s+/g,' ');
   if(t.length>55)return;
   var m=t.match(/^Player\s*([1-9])$/i);
   if(m&&!players.includes(m[1]))players.push(m[1]);
   var q=t.match(/^(360|480|720|1080|1440|2160)\s*p?$/i);
   if(q&&!quality.includes(q[1]))quality.push(q[1]);
 });
 players.sort(function(a,b){return +a-+b;});
 quality.sort(function(a,b){return +a-+b;});
 return players.join(',')+'|'+quality.join(',');
})();
"""

private fun selectOptionScript(kind: String, value: String): String {
    val safe = value.filter { it.isDigit() }
    val wanted = if (kind == "player") "Player $safe" else safe
    return """(function(){
      var wanted='${wanted}'.toLowerCase();
      var nodes=[...document.querySelectorAll('button,a,[role=tab],[role=button],li,span,div,p,strong,label,[class*="source"],[class*="quality"],[class*="server"]')];
      var matches=nodes.filter(function(el){
        var t=(el.textContent||'').trim().replace(/\s+/g,' ').toLowerCase();
        return t===wanted || (${if (kind == "quality") "true" else "false"} && t===wanted+'p');
      });
      if(!matches.length)return 'unavailable';
      matches.sort(function(a,b){return a.querySelectorAll('*').length-b.querySelectorAll('*').length;});
      var leaf=matches[0],control=leaf.closest('button,a,[role=tab],[role=button],li,[onclick],[class*="source-item"],[class*="quality-item"]')||leaf;
      if(control && typeof control.click==='function'){control.click();return 'selected';}
      return 'unavailable';
    })();"""
}

private data class NativeVideoSource(val label: String, val url: String, val quality: String)

/** Resolutions of the same media file share one source entry. */
private fun nativeSourceGroupKey(source: NativeVideoSource): String = try {
    val uri = URI(source.url)
    val basePath = uri.path.orEmpty().replace(
        Regex("""[.-](360|480|720|1080|1440|2160)(?=(?:\.[^./]+)*\.mp4$)""", RegexOption.IGNORE_CASE),
        "-quality"
    )
    "${uri.host}$basePath"
} catch (_: Exception) { source.url }


/** Check whether a filename-based quality variant is actually served for the
 * currently authorized request. The original signed URL is reused unchanged
 * except for the filename; invalid/expired signatures are rejected by the host.
 * No signatures are generated or access checks bypassed.
 */
private suspend fun probeAuthorizedQualityVariants(source: NativeVideoSource): List<NativeVideoSource> =
    withContext(Dispatchers.IO) {
        val uri = try { URI(source.url) } catch (_: Exception) { return@withContext emptyList() }
        val host = uri.host?.lowercase().orEmpty()
        if (uri.scheme != "https" || !isSupportedMediaHost(host))
            return@withContext emptyList()
        // Some FarsiPlex titles use 01.480.mp4; others use antik-480.mp4.
        // Preserve the original delimiter and signed query string.
        val match = Regex("""[.-](360|480|720|1080|1440|2160)(?=(?:\.[^./]+)*\.mp4$)""", RegexOption.IGNORE_CASE)
            .find(uri.path.orEmpty()) ?: return@withContext emptyList()
        val original = match.groupValues[1]
        val qualityRange = match.groups[1]?.range ?: return@withContext emptyList()
        // Only reasonable alternatives, not guesses at a provider's server list.
        val resolutions = listOf("480", "720", "1080").filter { it != original }
        resolutions.mapNotNull { quality ->
            val candidatePath = uri.path.replaceRange(qualityRange, quality)
            val checkUri = URI(uri.scheme, uri.rawAuthority, candidatePath, uri.rawQuery, null)
            val connection = try {
                (URL(checkUri.toASCIIString()).openConnection() as HttpURLConnection).apply {
                    // Some signed media servers do not implement HEAD consistently.
                    // A one-byte GET is the same approach used by streaming players.
                    requestMethod = "GET"
                    setRequestProperty("Range", "bytes=0-0")
                    connectTimeout = 3500
                    readTimeout = 3500
                    instanceFollowRedirects = false
                    setRequestProperty("Accept", "video/mp4")
                }
            } catch (_: Exception) { null }
            if (connection == null) return@mapNotNull null
            val accepted = try {
                val code = connection.responseCode
                val contentType = connection.contentType.orEmpty().lowercase()
                code in 200..206 && contentType.startsWith("video/")
            } catch (_: Exception) { false } finally { connection.disconnect() }
            if (accepted) NativeVideoSource("Verified $quality", checkUri.toASCIIString(), quality) else null
        }
    }

/** Only discover media URLs already exposed to the user's authorized browser page.
 * No token generation, ad-unlock circumvention or cross-origin iframe inspection.
 * Native playback is optional because some hosts require their embedded player. */
/** Follow FarsiLand's actual HTML POST forms; URLs and post IDs always
 * originate from the selected episode. Never reuse a saved signed link. */
private suspend fun resolveFarsiLandSignedStreams(episodeUrl: String): List<NativeVideoSource> =
    withContext(Dispatchers.IO) {
        if (!isFarsiLandPage(episodeUrl)) return@withContext emptyList()
        try {
            val cookies = mutableMapOf<String, String>()
            fun fetch(url: String, values: Map<String, String>? = null): Document {
                val host = URI(url).host?.lowercase().orEmpty()
                require(host == "farsiland.com" || host == "www.farsiland.com" ||
                    host == "farsiland.buzz" || host == "www.farsiland.buzz")
                val request = Jsoup.connect(url).userAgent(
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/120 Safari/537.36"
                ).referrer(episodeUrl).timeout(18000).followRedirects(true).cookies(cookies)
                    .ignoreHttpErrors(false)
                val response = if (values == null) request.execute()
                    else request.data(values).method(org.jsoup.Connection.Method.POST).execute()
                cookies.putAll(response.cookies())
                return response.parse()
            }
            fun formInputs(form: org.jsoup.nodes.Element): Map<String, String> =
                form.select("input[name]").associate { it.attr("name") to it.attr("value") }
            fun action(form: org.jsoup.nodes.Element, doc: Document): String =
                form.absUrl("action").ifBlank { doc.location() }

            val selectedPage = fetch(episodeUrl)
            // The real episode contains a watch form whose action points to redirect.php.
            val watch = selectedPage.select("form[action]").firstOrNull {
                it.absUrl("action").contains("farsiland.buzz/redirect.php")
            } ?: return@withContext emptyList()
            val redirect = fetch(action(watch, selectedPage), formInputs(watch))
            val jump = redirect.select("form[action]").firstOrNull {
                val host = runCatching { URI(it.absUrl("action")).host }.getOrNull().orEmpty()
                host == "farsiland.buzz" || host == "www.farsiland.buzz"
            } ?: return@withContext emptyList()
            val qualityPage = fetch(action(jump, redirect), formInputs(jump))
            val forms = qualityPage.select("form").mapNotNull { form ->
                val values = formInputs(form)
                val quality = values["q"]?.toIntOrNull()
                if (quality in listOf(480, 720, 1080) && values["postid"]?.isNotBlank() == true)
                    Triple(form, values, quality!!) else null
            }
            // Each quality is a separate published POST form, potentially with a
            // different signed token. Do not assume 480/720/1080 share one token.
            val results = mutableListOf<NativeVideoSource>()
            for ((form, values, requestedQuality) in forms.sortedByDescending { it.third }) {
                val player = try { fetch(action(form, qualityPage), values) }
                    catch (_: Exception) { continue }
                val html = player.html().replace("&amp;", "&")
                val media = Regex("""https://pl\.farsiland\.buzz/[^'"\s<>]+?\.mp4\?md5=[A-Za-z0-9_-]+""")
                    .find(html)?.value ?: continue
                val foundQuality = Regex("""[.-](480|720|1080)\.mp4""")
                    .find(media)?.groupValues?.get(1) ?: requestedQuality.toString()
                val candidate = NativeVideoSource("FarsiLand ${foundQuality}p", media, foundQuality)
                if (verifyPublishedMediaUrl(candidate.url) && results.none { it.url == candidate.url })
                    results.add(candidate)
            }
            results.sortedBy { it.quality.toIntOrNull() ?: 0 }
        } catch (_: Exception) { emptyList() }
    }

private suspend fun verifyPublishedMediaUrl(rawUrl: String): Boolean = withContext(Dispatchers.IO) {
    val uri = try { URI(rawUrl) } catch (_: Exception) { return@withContext false }
    val host = uri.host?.lowercase().orEmpty()
    if (uri.scheme != "https" || !isSupportedMediaHost(host))
        return@withContext false
    if (!Regex("""\.(mp4|m3u8|mpd)$""", RegexOption.IGNORE_CASE).containsMatchIn(uri.path.orEmpty()))
        return@withContext false
    val conn = try {
        (URL(rawUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Range", "bytes=0-0")
            connectTimeout = 3500
            readTimeout = 3500
            instanceFollowRedirects = false
        }
    } catch (_: Exception) { return@withContext false }
    try {
        val type = conn.contentType.orEmpty().lowercase()
        conn.responseCode in 200..206 &&
            (type.startsWith("video/") || type.startsWith("application/vnd.apple.mpegurl") ||
             type.startsWith("application/x-mpegurl") || type.startsWith("application/dash+xml") ||
             type.startsWith("application/octet-stream"))
    } catch (_: Exception) { false } finally { conn.disconnect() }
}

/** Activate only the visible final-player poster's actual Play control.
 * Never interact with ads or provider access dialogs; at most one click per
 * loaded player document. After the click, WebView observes the real media URL. */
/** Start the selected title through its own HTML5/JW Player, never an advert.
 * WebView is configured to allow media playback without another gesture.
 * Retry only if the player remains paused and no required-access dialog exists. */
/** FarsiLand routes through an episode poster, a FilmSerial quality menu,
 * and a second video poster. Follow only visible, player-related controls. */
private const val advanceFarsiLandPlaybackScript = """
(function(){
  var host=location.hostname.toLowerCase();
  var land=host==='farsiland.com'||host==='www.farsiland.com';
  var buzz=host==='farsiland.buzz'||host==='www.farsiland.buzz';
  var serial=host.indexOf('filmserial.')>=0 || buzz;
  if(!land&&!serial)return 'other-site';
  var now=Date.now();
  if(now-(window.__robinLastLandClick||0)<1800)return 'waiting';
  function visible(el){
    if(!el||!el.getBoundingClientRect)return false;
    var r=el.getBoundingClientRect(),s=getComputedStyle(el);
    return r.width>8&&r.height>8&&s.visibility!=='hidden'&&s.display!=='none';
  }
  function safe(el){
    if(!visible(el)||el.closest('header,nav,footer,ins.adsbygoogle,[class*="advert"],[class*="banner"],[class*="unlock"]'))return false;
    var t=(el.innerText||el.textContent||'').toLowerCase();
    return !/sign up|subscribe|open ad|advertis|unlock content/.test(t);
  }
  function activate(el,reason){
    if(!el||!safe(el))return null;
    // Do not repeatedly navigate from stale elements during slow page loads.
    window.__robinLastLandClick=Date.now();
    el.click();
    return reason;
  }
  if(serial){
    // A dynamic FarsiLand Buzz movie URL is part of the playback flow.
    // Never assume its slug matches the title or remains stable.
    var playing=document.querySelector('video');
    if(playing&&!playing.paused&&!playing.ended)return 'playing';
    var choices=[...document.querySelectorAll('a,button,[role="button"]')].filter(function(el){
      return safe(el)&&/(^|[^0-9])(480|720|1080)(p)?([^0-9]|$)/.test((el.textContent||'').trim()) &&
        (el.closest('main,[class*="quality"],[class*="player"],[class*="video"]')||el.tagName==='A');
    });
    choices.sort(function(a,b){
      function rank(n){var t=n.textContent||'';return /720/.test(t)?3:/1080/.test(t)?2:1;}
      return rank(b)-rank(a);
    });
    if(choices.length && !window.__robinLandQualitySelected){
      window.__robinLandQualitySelected=true;
      return activate(choices[0],'quality-selected');
    }
    return 'waiting-for-quality';
  }
  // FarsiLand's episode artwork is a clickable poster, not a video.
  // Prefer its actual linked wrapper before theme-specific play-icon classes.
  var video=document.querySelector('video');
  if(video&&video.currentSrc&&!video.paused)return 'playing';
  var posters=[...document.querySelectorAll('article img,.post img,.entry-content img,.poster img,.sheader img,main img,[class*="player"] img')];
  var clickable=[];
  posters.forEach(function(img){
    if(!visible(img))return;
    var box=img.getBoundingClientRect();
    if(box.width<160||box.height<90)return;
    var linked=img.closest('a[href],button,[role="button"],[onclick],[data-href],[data-url]');
    var center=document.elementFromPoint(
      Math.max(0,Math.min(innerWidth-1,box.left+box.width/2)),
      Math.max(0,Math.min(innerHeight-1,box.top+box.height/2)));
    var overlay=center&&center.closest('a[href],button,[role="button"],[onclick],[data-href],[data-url]');
    var target=(overlay&&safe(overlay)?overlay:linked&&safe(linked)?linked:null);
    if(target)clickable.push({node:target,area:box.width*box.height});
  });
  clickable.sort(function(a,b){return b.area-a.area;});
  if(clickable.length)return activate(clickable[0].node,'episode-poster-clicked');
  // Some FarsiLand themes put the play icon in a separate absolute overlay,
  // with no ancestor link on the actual image.
  var selectors='.play,.play-button,.playbtn,.play-icon,.btn-play,.icon-play,.fa-play,'+
    '[class*="play-icon"],[class*="play-button"],[class*="playbtn"],'+
    '[aria-label*="play" i],[title*="play" i],'+
    '.jw-display-icon-container,.jw-icon-display';
  var nodes=[...document.querySelectorAll(selectors)].filter(safe);
  nodes.sort(function(a,b){
    var x=a.getBoundingClientRect(),y=b.getBoundingClientRect();
    return y.width*y.height-x.width*x.height;
  });
  if(nodes.length)return activate(nodes[0].closest('a[href],button,[role="button"]')||nodes[0],'episode-overlay-clicked');
  return 'waiting-for-poster';
})();
"""

private const val startFinalPosterPlaybackScript = """
(function(){
  if(location.pathname.indexOf('/play-hq-player')!==0 && !(location.hostname.endsWith('farsiland.com') && /^\/(episodes|movies)\//.test(location.pathname)) && location.hostname.indexOf('filmserial.')<0 && !['farsiland.buzz','www.farsiland.buzz'].includes(location.hostname))return 'not-final';
  function visible(n){
    if(!n||!n.getBoundingClientRect)return false;
    var r=n.getBoundingClientRect(),style=getComputedStyle(n);
    return r.width>12&&r.height>12&&style.display!=='none'&&style.visibility!=='hidden';
  }
  function accessRequired(doc){
    return [...doc.querySelectorAll('[role="dialog"],[aria-modal="true"],.modal,.popup,[class*="unlock"]')]
      .some(function(n){
        var t=(n.innerText||n.textContent||'').toLowerCase();
        return visible(n)&&t.includes('unlock more content')&&t.includes('view a short ad');
      });
  }
  if(accessRequired(document))return 'access-required';
  var docs=[document];
  // Only same-origin embedded players are readable. Do not attempt to break
  // cross-origin frames or access conditions imposed by the provider.
  for(var depth=0;depth<2;depth++){
    var current=docs.slice();
    current.forEach(function(doc){
      [...doc.querySelectorAll('iframe')].forEach(function(frame){
        try{
          var child=frame.contentDocument;
          if(child&&child.body&&docs.indexOf(child)<0)docs.push(child);
        }catch(e){}
      });
    });
  }
  var items=[];
  docs.forEach(function(doc){
    if(accessRequired(doc))return;
    var videos=[...doc.querySelectorAll('video')];
    videos.forEach(function(video){
      if(!visible(video))return;
      if(video.closest('ins.adsbygoogle,[class*="advert"],[class*="banner"]'))return;
      var duration=isFinite(video.duration)?video.duration:0;
      var score=duration>60?100+duration/3600:0;
      score+=video.videoWidth>0?20:0;
      score+=video.readyState>0?10:0;
      var rect=video.getBoundingClientRect();
      score+=Math.min(25,rect.width*rect.height/10000);
      items.push({doc:doc,video:video,score:score});
    });
  });
  items.sort(function(a,b){return b.score-a.score;});
  var selected=items[0];
  var video=selected&&selected.video;
  if(video&&!video.paused&&!video.ended)return 'playing';
  var now=Date.now(),last=window.__robinPosterLastTry||0;
  var count=window.__robinPosterTryCount||0;
  if(count>=7)return 'max-tries';
  if(now-last<2500)return 'waiting-for-playback';
  if(!video&&!docs.some(function(doc){return !!doc.querySelector('.jwplayer,.vjs-player,.plyr');}))
    return 'player-not-ready';
  window.__robinPosterLastTry=now;
  window.__robinPosterTryCount=count+1;
  if(video){
    try{
      var result=video.play();
      if(result&&typeof result.catch==='function')result.catch(function(){});
      return 'html5-play-requested';
    }catch(e){}
  }
  for(var i=0;i<docs.length;i++){
    var doc=docs[i];
    if(accessRequired(doc))continue;
    try{
      var w=doc.defaultView;
      if(w&&typeof w.jwplayer==='function'){
        var jw=w.jwplayer();
        if(jw&&typeof jw.play==='function'){
          if(jw.getState&&jw.getState()==='playing')return 'playing';
          jw.play(true);return 'jw-play-requested';
        }
      }
    }catch(e){}
    var controls=doc.querySelectorAll('.jw-display-icon-container,.jw-icon-display,.jw-icon-playback,.vjs-big-play-button,.plyr__control--overlaid,button[aria-label*="Play"],[class*="play-overlay"]');
    for(var j=0;j<controls.length;j++){
      var n=controls[j];
      if(!visible(n)||n.closest('ins.adsbygoogle,[class*="advert"],[class*="unlock"]'))continue;
      var wrapper=n.closest('.jwplayer,.vjs-player,.plyr,[class*="video-player"],[class*="player-container"]');
      if(!wrapper)continue;
      n.click();return 'poster-play-clicked';
    }
  }
  return 'play-not-found';
})();
"""

private const val discoverNativeVideoScript = """
(function(){
  if(location.pathname.indexOf('/play-hq-player')!==0 && !(location.hostname.endsWith('farsiland.com') && /^\/(episodes|movies)\//.test(location.pathname)) && location.hostname.indexOf('filmserial.')<0 && !['farsiland.buzz','www.farsiland.buzz'].includes(location.hostname))return '[]';
  var docs=[document];
  for(var depth=0;depth<2;depth++){
    docs.slice().forEach(function(doc){
      [...doc.querySelectorAll('iframe')].forEach(function(frame){
        try{
          var child=frame.contentDocument;
          if(child&&child.body&&docs.indexOf(child)<0)docs.push(child);
        }catch(e){}
      });
    });
  }
  var found=[],seen={};
  var media=/\.(mp4|m3u8|mpd)(?:[?#]|$)/i;
  function register(url,node){
    if(!url||typeof url!=='string'||!media.test(url))return;
    if(node&&node.closest&&node.closest('ins.adsbygoogle,[class*="advert"],[class*="banner"]'))return;
    try{
      var u=new URL(url,node&&node.ownerDocument?node.ownerDocument.baseURI:location.href);
      if(u.protocol!=='https:'||seen[u.href])return;
      if(!/(^|\.)(?:farsiplex|farsiland)\.buzz$/i.test(u.hostname))return;
      seen[u.href]=true;
      var match=u.pathname.match(/(?:360|480|720|1080|1440|2160)(?=\D|$)/);
      found.push({label:'Video source '+(found.length+1),url:u.href,quality:match?match[0]:'Auto'});
    }catch(e){}
  }
  docs.forEach(function(doc){
    doc.querySelectorAll('video,video source,a[href],source[src]').forEach(function(node){
      register(node.currentSrc||node.getAttribute('src')||node.getAttribute('href'),node);
      if(node.tagName==='VIDEO')register(node.getAttribute('src'),node);
    });
    try{
      var w=doc.defaultView;
      if(w&&typeof w.jwplayer==='function'){
        var player=w.jwplayer(),item=player&&player.getPlaylistItem&&player.getPlaylistItem();
        if(item){
          register(item.file,doc.body);
          (item.sources||[]).forEach(function(source){register(source.file,doc.body);});
        }
      }
    }catch(e){}
    try{
      var performance=doc.defaultView.performance;
      performance.getEntriesByType('resource').forEach(function(entry){
        register(entry.name,doc.body);
      });
    }catch(e){}
  });
  return JSON.stringify(found.slice(0,24));
})();
"""

private fun isFarsiLandPlaybackPage(url: String?): Boolean = try {
    val parsed = URI(url.orEmpty())
    val host = parsed.host?.lowercase().orEmpty()
    parsed.scheme == "https" &&
        (host == "farsiland.buzz" || host == "www.farsiland.buzz") &&
        (parsed.path.orEmpty().startsWith("/movies/") || parsed.path.orEmpty().startsWith("/series/"))
} catch (_: Exception) { false }

private fun isFilmSerialPage(url: String?): Boolean = try {
    val host = URI(url.orEmpty()).host?.lowercase().orEmpty()
    host == "filmserial.com" || host.endsWith(".filmserial.com") || host == "filmserial.tv" || host.endsWith(".filmserial.tv")
} catch (_: Exception) { false }

private fun isFinalPlayerPage(url: String?): Boolean = try {
    val path = URI(url.orEmpty()).path?.lowercase().orEmpty().trimEnd('/')
    path == "/play-hq-player" || (isFarsiLandPage(url) && (path.startsWith("/episodes/") || path.startsWith("/movies/"))) || isFilmSerialPage(url) || isFarsiLandPlaybackPage(url)
} catch (_: Exception) { false }

// Forward one explicit in-app Play request to the provider's ordinary UI.
// This invokes an existing page control, not a playback URL, access endpoint,
// media manifest or player API. Never dismiss a provider confirmation.
private fun movieLandUiPlayScript(request: MovieLandPlayRequest): String {
    val season = request.season ?: 0
    val episode = request.episode ?: 0
    return """
(function(){
  const path=location.pathname.replace(/^\/(?:fa|en|ps)(?=\/)/,'');
  if(document.readyState!=='complete')return 'loading-document';
  if(location.protocol!=='https:'||!['movieland.af','www.movieland.af'].includes(location.hostname))return 'loading-document';
  if(path.startsWith('/watch/'))return 'player';
  const visible=e=>!!e&&e.getClientRects().length>0&&getComputedStyle(e).visibility!=='hidden'&&getComputedStyle(e).display!=='none';
  const enabled=e=>visible(e)&&!e.disabled&&e.getAttribute('aria-disabled')!=='true';
  const dialogs=Array.from(document.querySelectorAll('[role="dialog"],[role="alertdialog"],dialog[open],[aria-modal="true"]'));
  if(dialogs.some(visible))return 'manual';
  const norm=s=>(s||'').replace(/[۰-۹٠-٩]/g,c=>String(c.charCodeAt(0)-(c.charCodeAt(0)>=1776?1776:1632))).trim();
  const num=(s,p)=>{const m=norm(s).match(p);return m?Number(m[1]):0;};
  const firstPartyWatch=(e,type)=>{
    if(e.tagName!=='A')return false;
    try {const u=new URL(e.getAttribute('href')||'',location.href);
      return u.protocol==='https:'&&['movieland.af','www.movieland.af'].includes(u.hostname)&&u.pathname.replace(/^\/(?:fa|en|ps)(?=\/)/,'').startsWith('/watch/'+type+'/');
    } catch(_) {return false;}
  };
  if($episode>0){
    if(!path.startsWith('/series/'))return 'wrong-page';
    const root=document.querySelector('[data-sentry-component="SeriesInfoEpisodes"]');
    if(!root)return 'waiting-episodes';
    const tabs=Array.from(root.querySelectorAll('[role="tablist"] [role="tab"][aria-controls]'));
    const tab=tabs.find(t=>num(t.textContent,/(?:فصل|season)\s*(\d+)/i)===$season);
    if(!tab)return 'waiting-season';
    if(tab.getAttribute('aria-selected')!=='true'){
      if(!enabled(tab))return 'waiting';
      if(window.__robinRequestedSeason!==tab.id){
        window.__robinRequestedSeason=tab.id;tab.click();
      }
      return 'waiting';
    }
    const panel=document.getElementById(tab.getAttribute('aria-controls'));
    if(!panel||!root.contains(panel))return 'waiting';
    const cards=Array.from(panel.querySelectorAll('[data-sentry-source-file="EpisodeCard.tsx"]'));
    const card=cards.find(c=>Array.from(c.querySelectorAll('p')).some(p=>
      num(p.textContent,/^\s*(?:قسمت|episode)\s*(\d+)\s*$/i)===$episode));
    if(!card)return 'waiting-episode-card';
    // Wait until the real card's provider-owned Watch link exists and is laid out.
    // The page itself handles its link's permission checks and navigation.
    const links=Array.from(card.querySelectorAll('a[href]')).filter(a=>firstPartyWatch(a,'ep'));
    const link=links.find(a=>a.getAttribute('data-sentry-component')==='GuardedWatchLink')||links[0];
    if(!link)return 'waiting-watch-link';
    if(window.__robinWatchClicked)return 'clicked';
    if(window.__robinWatchTarget!==link){
      // On phone/TV the loaded card may be below the fold. Bring it into view
      // and give the provider's rendered control another layout cycle.
      window.__robinWatchTarget=link;
      card.scrollIntoView({block:'center',inline:'nearest',behavior:'auto'});
      return 'waiting-watch-layout';
    }
    if(!enabled(link)||getComputedStyle(link).pointerEvents==='none')return 'waiting-watch-layout';
    const bounds=link.getBoundingClientRect();
    if(bounds.width<=0||bounds.height<=0)return 'waiting-watch-layout';
    window.__robinWatchClicked=true;
    link.click();
    return 'clicked';
  }
  if(!path.startsWith('/movies/'))return 'wrong-page';
  // Select an ordinary Watch button/link, never Download, Trailer, unlock,
  // unrelated recommendation cards or arbitrary embedded video elements.
  const actions=Array.from(document.querySelectorAll('a[href],button,[role="button"]'));
  const label=e=>norm(e.innerText||e.textContent||e.getAttribute('aria-label')||e.getAttribute('title'));
  const watchActions=actions.filter(e=>enabled(e)&&
    /^(?:تماشا|تماشا آنلاین|تماشای آنلاین|پخش|watch|watch now|play|play movie)$/i.test(label(e)));
  const action=watchActions.find(e=>firstPartyWatch(e,'mo')) ||
    watchActions.find(e=>e.tagName==='BUTTON'&&e.closest('main')&&!e.closest('[role="dialog"]'));
  if(!action)return 'waiting';
  if(window.__robinWatchClicked)return 'clicked';
  window.__robinWatchClicked=true;
  action.click();
  return 'clicked';
})()
""".trimIndent()
}



private fun openMovieLandActivity(context: Context, page: String, request: MovieLandPlayRequest) {
    val intent = android.content.Intent(context, MovieLandPlaybackActivity::class.java)
        .putExtra("page", page)
        .putExtra("season", request.season ?: 0)
        .putExtra("episode", request.episode ?: 0)
    context.startActivity(intent)
}

// Only public, ordinary HTML media readiness. No media address or private
// player state is collected. Align a genuinely ready video before uncovering it.
private val movieLandVideoReadyProbe = """
(function(){
  const path=location.pathname.replace(/^\/(?:fa|en|ps)(?=\/)/,'');
  if(!path.startsWith('/watch/'))return JSON.stringify({watch:false,ready:false});
  const visible=e=>!!e&&e.getClientRects().length>0&&getComputedStyle(e).visibility!=='hidden'&&getComputedStyle(e).display!=='none';
  const dialog=Array.from(document.querySelectorAll('[role=dialog],[role=alertdialog],dialog[open],[aria-modal=true]')).some(visible);
  const list=Array.from(document.querySelectorAll('video'));
  const v=list.find(x=>!x.paused&&x.videoWidth>0)||list.find(x=>x.videoWidth>0)||list[0];
  if(!v)return JSON.stringify({watch:true,ready:false,dialog});
  const q=typeof v.getVideoPlaybackQuality==='function'?v.getVideoPlaybackQuality():null;
  const ready=v.videoWidth>0&&v.videoHeight>0&&(v.readyState>=2||(q&&q.totalVideoFrames>0));
  if(ready&&!dialog&&!window.__robinAlignedVideo){
    window.__robinAlignedVideo=true;
    const r=v.getBoundingClientRect();
    if(r.width>0&&r.height>0&&(r.top<0||r.bottom>window.innerHeight))
      v.scrollIntoView({block:'center',inline:'nearest',behavior:'auto'});
  }
  return JSON.stringify({watch:true,ready:!!ready,dialog,error:v.error?v.error.code:0});
})()
""".trimIndent()

// Keep the proven native WebView renderer. The loading cover is a normal
// Android sibling, never a software layer or a detached/hidden WebView.
class MovieLandPlaybackActivity : ComponentActivity() {
    private val work = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main.immediate)
    private var sessionJob: kotlinx.coroutines.Job? = null
    private lateinit var web: WebView
    private lateinit var root: FrameLayout
    private lateinit var cover: FrameLayout
    private lateinit var loadingText: android.widget.TextView
    private lateinit var spinner: android.widget.ProgressBar
    private lateinit var retry: android.widget.Button
    private var completedPage = ""
    private var fullHost: FrameLayout? = null
    private var fullCallback: WebChromeClient.CustomViewCallback? = null
    private var oldUiFlags = 0
    private var closing = false
    private var pictureReady = false
    private var enteredWatch = false
    private var watchLoadTime = 0L
    private var failed = false
    private lateinit var originalPage: String
    private lateinit var request: MovieLandPlayRequest

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        originalPage = intent.getStringExtra("page").orEmpty()
        if (!isMovieLandPage(originalPage) || !originalPage.startsWith("https://")) { finish(); return }
        request = MovieLandPlayRequest(intent.getIntExtra("season", 0).takeIf { it > 0 },
            intent.getIntExtra("episode", 0).takeIf { it > 0 })
        val px = resources.displayMetrics.density
        fun dp(n: Int) = (n * px).toInt()
        root = FrameLayout(this).apply { setBackgroundColor(android.graphics.Color.BLACK) }
        val column = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setBackgroundColor(0xFF101015.toInt())
        }
        val back = android.widget.Button(this).apply {
            text = "← Back to catalog"
            setOnClickListener { finishPlayback() }
        }
        column.addView(back, android.widget.LinearLayout.LayoutParams(-1, -2))
        val playerFrame = FrameLayout(this)
        cover = FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            isClickable = true
            isFocusable = true
        }
        val center = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setPadding(dp(24), dp(12), dp(24), dp(12))
        }
        spinner = android.widget.ProgressBar(this).apply { isIndeterminate = true }
        center.addView(spinner, android.widget.LinearLayout.LayoutParams(dp(44), dp(44)))
        loadingText = android.widget.TextView(this).apply {
            text = "Loading video…"
            textSize = 17f
            gravity = android.view.Gravity.CENTER
            setTextColor(android.graphics.Color.WHITE)
            setPadding(0, dp(16), 0, dp(8))
        }
        center.addView(loadingText, android.widget.LinearLayout.LayoutParams(-1, -2))
        retry = android.widget.Button(this).apply {
            text = "Try again"
            visibility = View.GONE
            setOnClickListener { startPlayback() }
        }
        center.addView(retry, android.widget.LinearLayout.LayoutParams(-2, -2))
        cover.addView(center, FrameLayout.LayoutParams(-1, -2, android.view.Gravity.CENTER))
        web = WebView(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            setLayerType(View.LAYER_TYPE_NONE, null)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.setSupportMultipleWindows(false)
            settings.javaScriptCanOpenWindowsAutomatically = false
            isFocusable = true
            isFocusableInTouchMode = true
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    completedPage = ""
                    if (closing || failed) return
                    val path = movieLandPagePath(url)
                    val watch = path?.startsWith("/watch/") == true
                    if (enteredWatch && path != null && !watch) {
                        finishPlayback()
                        return
                    }
                    if (watch) watchLoadTime = android.os.SystemClock.elapsedRealtime()
                    pictureReady = false
                    showLoading(if (watch) "Loading video…" else "Opening selected video…")
                }
                override fun onPageFinished(view: WebView?, url: String?) {
                    completedPage = url.orEmpty()
                }
                override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                    super.doUpdateVisitedHistory(view, url, isReload)
                    val path = movieLandPagePath(url)
                    // The embedded player's own Back control may change SPA history
                    // without a new page load. Close this Activity rather than show an error.
                    if (!closing && enteredWatch && path != null && !path.startsWith("/watch/")) finishPlayback()
                }
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val target = request?.url ?: return true
                    if (!request.isForMainFrame) return false
                    val targetPath = movieLandPagePath(target.toString())
                    if (target.scheme != "https" || targetPath == null) return true
                    if (targetPath.startsWith("/watch/")) return false
                    // The video page's ordinary Back control returns to a first-party
                    // detail/catalog page. Redirect that navigation to our native catalog.
                    if (enteredWatch) {
                        finishPlayback()
                        return true
                    }
                    return targetPath != movieLandPagePath(originalPage)
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (view == null || callback == null) return
                    if (closing || failed || fullHost != null || movieLandPagePath(web.url)?.startsWith("/watch/") != true) {
                        callback.onCustomViewHidden()
                        return
                    }
                    val host = FrameLayout(this@MovieLandPlaybackActivity).apply {
                        setBackgroundColor(android.graphics.Color.BLACK)
                    }
                    (view.parent as? ViewGroup)?.removeView(view)
                    host.addView(view, FrameLayout.LayoutParams(-1, -1))
                    root.addView(host, FrameLayout.LayoutParams(-1, -1))
                    fullHost = host
                    fullCallback = callback
                    pictureReady = true
                    cover.visibility = View.GONE
                    web.isFocusable = true
                    web.isFocusableInTouchMode = true
                    oldUiFlags = window.decorView.systemUiVisibility
                    window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    host.bringToFront()
                    view.requestLayout()
                    view.invalidate()
                }
                override fun onHideCustomView() { exitFullscreen(false) }
            }
        }
        playerFrame.addView(web, FrameLayout.LayoutParams(-1, -1))
        playerFrame.addView(cover, FrameLayout.LayoutParams(-1, -1))
        column.addView(playerFrame, android.widget.LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(column, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { finishPlayback() }
        })
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        startPlayback()
    }

    private fun showLoading(text: String) {
        if (closing || failed) return
        loadingText.text = text
        spinner.visibility = View.VISIBLE
        retry.visibility = View.GONE
        cover.visibility = View.VISIBLE
        cover.bringToFront()
        if (::web.isInitialized) { web.isFocusableInTouchMode = false; web.isFocusable = false }
        cover.requestFocus()
    }

    private fun showFailure(text: String) {
        if (closing) return
        failed = true
        pictureReady = false
        exitFullscreen(true)
        loadingText.text = text
        spinner.visibility = View.GONE
        retry.visibility = View.VISIBLE
        cover.visibility = View.VISIBLE
        cover.bringToFront()
        web.isFocusableInTouchMode = false
        web.isFocusable = false
        web.stopLoading()
        web.evaluateJavascript("(function(){document.querySelectorAll('video,audio').forEach(function(v){v.pause();});})()", null)
        web.onPause()
        retry.requestFocus()
    }

    private fun startPlayback() {
        sessionJob?.cancel()
        failed = false
        enteredWatch = false
        watchLoadTime = 0L
        pictureReady = false
        completedPage = ""
        showLoading("Opening selected video…")
        web.onResume()
        web.stopLoading()
        web.loadUrl(originalPage)
        sessionJob = work.launch {
            val script = movieLandUiPlayScript(request)
            val originalPath = movieLandPagePath(originalPage)
            val started = android.os.SystemClock.elapsedRealtime()
            var watchStarted: Long? = null
            var clicked = false
            var leftWatchAt: Long? = null
            try {
                while (!closing && !failed) {
                    val now = android.os.SystemClock.elapsedRealtime()
                    val path = movieLandPagePath(web.url)
                    val atWatch = path?.startsWith("/watch/") == true
                    if (atWatch) {
                        enteredWatch = true
                        leftWatchAt = null
                        if (watchStarted == null || watchLoadTime > (watchStarted ?: 0L)) watchStarted = maxOf(now, watchLoadTime)
                        if (!pictureReady && fullHost == null) {
                            val raw = kotlinx.coroutines.withTimeoutOrNull(1600) { movieLandEvaluate(web, movieLandVideoReadyProbe) }
                            val info = try { raw?.let { JSONTokener(it).nextValue() as? String }?.let { org.json.JSONObject(it) } }
                                catch (_: Exception) { null }
                            if (info?.optBoolean("dialog") == true) {
                                showFailure("This video requires a provider confirmation. Playback cannot start automatically.")
                                break
                            }
                            if (info?.optBoolean("watch") == true && info.optBoolean("ready")) {
                                pictureReady = true
                                cover.visibility = View.GONE
                                web.isFocusable = true
                                web.isFocusableInTouchMode = true
                                web.requestFocus()
                                web.invalidate()
                            } else if (now - (watchStarted ?: now) > 45000L) {
                                showFailure("The video did not start. Please try again.")
                                break
                            }
                        }
                        // Continue observing the top-level route, not the media.
                        delay(if (pictureReady) 500 else 350)
                        continue
                    }
                    if (enteredWatch) {
                        // Both the page Back button and SPA history exit playback.
                        // Allow a brief unknown URL during a legitimate reload.
                        if (path != null) {
                            finishPlayback()
                            break
                        }
                        if (leftWatchAt == null) leftWatchAt = now
                        if (now - (leftWatchAt ?: now) > 2000L) {
                            finishPlayback()
                            break
                        }
                        delay(250)
                        continue
                    }
                    if (now - started > 45000L) {
                        showFailure("The selected video could not be opened. Please try again.")
                        break
                    }
                    if (path == originalPath && movieLandPagePath(completedPage) == originalPath && !clicked) {
                        val raw = kotlinx.coroutines.withTimeoutOrNull(1600) { movieLandEvaluate(web, script) }
                        val result = raw?.let { JSONTokener(it).nextValue() as? String }
                        if (result == "manual") {
                            showFailure("This video requires a provider confirmation. Playback cannot start automatically.")
                            break
                        }
                        if (result == "clicked") {
                            clicked = true
                            loadingText.text = "Loading video…"
                        }
                    } else if (completedPage.isNotBlank() && path != originalPath && path == movieLandPagePath(completedPage)) {
                        showFailure("The selected video is unavailable. Please try again.")
                        break
                    }
                    delay(350)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { if (!closing) showFailure("Could not start playback. Please try again.") }
        }
    }

    private fun finishPlayback() {
        if (closing) return
        closing = true
        sessionJob?.cancel()
        if (::root.isInitialized) {
            root.addView(View(this).apply { setBackgroundColor(android.graphics.Color.BLACK) }, FrameLayout.LayoutParams(-1, -1))
        }
        if (::web.isInitialized) web.stopLoading()
        // Finish the entire player Activity even from fullscreen; never goBack() in web history.
        finish()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) finishPlayback()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun exitFullscreen(notifyProvider: Boolean) {
        val host = fullHost ?: return
        val callback = fullCallback
        fullHost = null; fullCallback = null
        host.removeAllViews()
        root.removeView(host)
        window.decorView.systemUiVisibility = oldUiFlags
        if (notifyProvider) callback?.onCustomViewHidden()
        web.requestLayout()
        web.invalidate()
    }
    override fun onResume() { super.onResume(); if (::web.isInitialized && !failed) web.onResume() }
    override fun onPause() { if (::web.isInitialized) web.onPause(); super.onPause() }
    override fun onDestroy() {
        work.cancel()
        if (::web.isInitialized) {
            exitFullscreen(true)
            web.stopLoading()
            (web.parent as? ViewGroup)?.removeView(web)
            web.destroy()
        }
        super.onDestroy()
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun FarsiWebPlayer(url: String, onExit: () -> Unit, modifier: Modifier = Modifier, movieLandPlayRequest: MovieLandPlayRequest? = null) {
    val context = LocalContext.current
    val movieLandSession = isMovieLandPage(url)
    var customView by remember { mutableStateOf<View?>(null) }
    var customCallback by remember { mutableStateOf<WebChromeClient.CustomViewCallback?>(null) }
    var movieLandFullscreenHost by remember { mutableStateOf<FrameLayout?>(null) }
    var previousWindowUiFlags by remember { mutableIntStateOf(0) }
    var movieLandPictureStatus by remember(url) { mutableStateOf("") }
    var availablePlayers by remember(url) { mutableStateOf<List<String>>(emptyList()) }
    var availableQualities by remember(url) { mutableStateOf<List<String>>(emptyList()) }
    var selectedPlayer by remember(url) { mutableStateOf("") }
    var selectedQuality by remember(url) { mutableStateOf("") }
    var nativeSources by remember(url) { mutableStateOf<List<NativeVideoSource>>(emptyList()) }
    var nativeChoice by remember(url) { mutableStateOf<NativeVideoSource?>(null) }
    var lastReadySource by remember(url) { mutableStateOf<NativeVideoSource?>(null) }
    var qualitySwitchPosition by remember(url) { mutableStateOf(0L) }
    var nativeFullscreen by remember(url) { mutableStateOf(false) }
    var nativeControlsVisible by remember(url) { mutableStateOf(false) }
    var nativePlayerView by remember(url) { mutableStateOf<PlayerView?>(null) }
    val fullscreenButtonRequester = remember(url) { FocusRequester() }
    val fullscreenForKeys by rememberUpdatedState(nativeFullscreen)
    val controlsForKeys by rememberUpdatedState(nativeControlsVisible)
    var pendingSourceChange by remember(url) { mutableStateOf(false) }
    var checkingQualityVariants by remember(url) { mutableStateOf(false) }
    var playerMessage by remember(url) { mutableStateOf("Opening the final player…") }
    val nativePlayer = remember(url) { ExoPlayer.Builder(context).build() }
    val activity = findMainActivity(context)
    fun revealNativeControls(pause: Boolean, focusProgress: Boolean = false) {
        if (pause) nativePlayer.pause()
        nativePlayerView?.showController()
        nativePlayerView?.post {
            val controlId = if (focusProgress) "exo_progress" else "exo_play_pause"
            val foundId = context.resources.getIdentifier(controlId, "id", context.packageName)
            val focus = if (foundId != 0) nativePlayerView?.findViewById<View>(foundId) else null
            focus?.requestFocus()
        }
    }
    val handleRemoteKey: (Int) -> Boolean = { code ->
        if (nativePlayer.currentMediaItem == null) false else when (code) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (nativePlayer.isPlaying) nativePlayer.pause() else nativePlayer.play()
                true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { nativePlayer.play(); true }
            KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP -> {
                nativePlayer.pause(); true
            }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_NEXT -> {
                nativePlayer.seekTo((nativePlayer.currentPosition + 15_000L)
                    .coerceAtMost(nativePlayer.duration.takeIf { it > 0 } ?: Long.MAX_VALUE))
                true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                nativePlayer.seekTo((nativePlayer.currentPosition - 10_000L).coerceAtLeast(0L))
                true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (!fullscreenForKeys || controlsForKeys) false
                else { revealNativeControls(pause = true); true }
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (!fullscreenForKeys || controlsForKeys) false
                else { revealNativeControls(pause = false, focusProgress = true); true }
            }
            else -> false
        }
    }
    SideEffect { activity?.remoteMediaHandler = handleRemoteKey }
    DisposableEffect(activity) {
        onDispose { activity?.remoteMediaHandler = null }
    }
    DisposableEffect(nativePlayer) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY && nativeChoice != null) {
                    lastReadySource = nativeChoice
                    playerMessage = "Playing ${nativeChoice?.quality}p"
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                val previous = lastReadySource
                if (previous != null && previous.url != nativeChoice?.url) {
                    nativeChoice = previous
                    playerMessage = "Selected quality unavailable; restored ${previous.quality}p"
                } else {
                    nativeChoice = null
                    playerMessage = "Native stream unavailable; returning to provider controls"
                }
            }
        }
        nativePlayer.addListener(listener)
        onDispose {
            nativePlayer.removeListener(listener)
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }
    DisposableEffect(nativePlayer) { onDispose { nativePlayer.release() } }
    LaunchedEffect(nativeChoice) {
        val choice = nativeChoice
        if (choice != null) {
            val seekTo = qualitySwitchPosition.coerceAtLeast(0L)
            nativePlayer.setMediaItem(MediaItem.fromUri(choice.url), seekTo)
            nativePlayer.prepare()
            nativePlayer.playWhenReady = true
        } else {
            nativePlayer.stop()
        }
    }
    var accessPromptActive by remember(url) { mutableStateOf(false) }
    // Cover every intermediate WebView page with an app-owned loading surface.
    // Revealing it on a timer was the cause of the unwanted preview flash.
    var showWebContent by remember(url) { mutableStateOf(false) }
    var movieLandOpening by remember(url, movieLandPlayRequest) { mutableStateOf(movieLandPlayRequest != null && isMovieLandPage(url)) }
    var manualContinuation by remember(url) { mutableStateOf(false) }
    var lastCompletedPage by remember(url) { mutableStateOf("") }
    // Discover the exact HTTPS media request that the legitimately loaded provider
    // player makes, including its original short-lived signature. Never infer or
    // manufacture tokens from filenames.
    fun registerObservedMedia(rawUrl: String, wasRequested: Boolean = true) {
        // Keep MovieLand playback and rendering in its own WebView throughout
        // the entire session, including temporary navigation states.
        if (movieLandSession) return
        val uri = try { URI(rawUrl) } catch (_: Exception) { return }
        val host = uri.host?.lowercase().orEmpty()
        val path = uri.path.orEmpty()
        if (uri.scheme != "https" ||
            !isSupportedMediaHost(host) ||
            !Regex("\\.(mp4|m3u8|mpd)$", RegexOption.IGNORE_CASE).containsMatchIn(path)
        ) return
        val quality = Regex("(360|480|720|1080|1440|2160)(?=\\D|$)").find(path)?.value ?: "Auto"
        val source = NativeVideoSource("Source ${nativeSources.size + 1}", rawUrl, quality)
        if (nativeSources.none { it.url == rawUrl }) {
            nativeSources = (nativeSources + source).takeLast(24)
        }
        if (wasRequested && (nativeChoice == null || pendingSourceChange)) {
            // Actual requested video is reliable even if the old ad flag remains set.
            accessPromptActive = false
            pendingSourceChange = false
            nativeChoice = nativeSources.firstOrNull { it.url == rawUrl } ?: source
            playerMessage = "Playing ${quality}p natively"
        }
    }
    // Resolve the selected FarsiLand episode through its documented POST
    // chain. This does not depend on a changing /movies/ slug or a Play tap.
    LaunchedEffect(url) {
        if (isFarsiLandPage(url) && (
            URI(url).path.orEmpty().startsWith("/episodes/") ||
            URI(url).path.orEmpty().startsWith("/movies/")
        )) {
            playerMessage = "Resolving FarsiLand stream…"
            val sources = resolveFarsiLandSignedStreams(url)
            if (sources.isNotEmpty()) {
                nativeSources = (nativeSources + sources).distinctBy { it.url }
                // A late resolver response must not revert a user's selection to 720p.
                if (nativeChoice == null) {
                    nativeChoice = sources.firstOrNull { it.quality == "720" } ?: sources.first()
                }
                accessPromptActive = false
                playerMessage = "Playing FarsiLand video natively"
            } else {
                playerMessage = "FarsiLand stream unavailable; trying website player"
            }
        }
    }
    // The final page can expose a signed source before requesting it.
    // Validate that exact published URL, then use the same native player.
    val discoveredCandidate = nativeSources.firstOrNull()?.url
    LaunchedEffect(discoveredCandidate, nativeChoice) {
        if (nativeChoice == null && discoveredCandidate != null &&
            verifyPublishedMediaUrl(discoveredCandidate)) {
            nativeChoice = nativeSources.firstOrNull { it.url == discoveredCandidate }
            accessPromptActive = false
            playerMessage = "Playing video in RobinPersianFilm"
        }
    }
    // Recheck only when a different primary signed stream is observed.
    // This confirms the existence and access status of alternate resolutions.
    val primarySourceUrl = nativeSources.firstOrNull()?.url
    LaunchedEffect(primarySourceUrl) {
        val primary = nativeSources.firstOrNull() ?: return@LaunchedEffect
        checkingQualityVariants = true
        try {
            val verified = probeAuthorizedQualityVariants(primary)
            if (verified.isNotEmpty()) {
                nativeSources = (nativeSources + verified)
                    .distinctBy { it.url }.takeLast(24)
            }
        } finally {
            checkingQualityVariants = false
        }
    }
    val web = remember(url) {
        WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            // Request the same desktop FarsiPlex layout seen in Chrome on a laptop.
            // Apply before the first load; keep JavaScript, cookies and normal
            // authorized source discovery untouched.
            if (movieLandSession) {
                // The real Android UA allows the provider to choose its Android
                // player layout rather than the desktop compatibility path.
                // Keep WebView in the Activity's normal hardware compositor.
                setLayerType(View.LAYER_TYPE_NONE, null)
                settings.loadWithOverviewMode = false
                settings.useWideViewPort = true
                settings.builtInZoomControls = false
            } else {
                settings.userAgentString =
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
                settings.loadWithOverviewMode = true
                settings.useWideViewPort = true
                settings.builtInZoomControls = true
            }
            settings.displayZoomControls = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            isFocusable = true
            isFocusableInTouchMode = true
            isVerticalScrollBarEnabled = true
            // On Fire Stick, the embedded web player may consume D-pad keys.
            // Scroll the *page* with Up/Down when not in provider full screen.
            setOnKeyListener { _, keyCode, event ->
                if (customView == null && event.action == KeyEvent.ACTION_DOWN &&
                    (keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_UP)) {
                    val direction = if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1
                    val pixels = (220 * resources.displayMetrics.density).toInt() * direction
                    evaluateJavascript("""(function(){
                      var amount=$pixels;
                      var root=document.scrollingElement||document.documentElement;
                      var candidates=[root,...document.querySelectorAll('main,[class*="content"],[class*="scroll"]')];
                      var target=candidates.find(function(el){
                        if(!el || !el.scrollHeight)return false;
                        var st=getComputedStyle(el);
                        return el.scrollHeight>el.clientHeight+50 &&
                          (el===root || /auto|scroll/.test(st.overflowY));
                      });
                      if(target)target.scrollTop+=amount;
                      else window.scrollBy(0,amount);
                      document.body&&document.body.scrollBy&&document.body.scrollBy(0,amount);
                    })();""", null)
                    true
                } else false
            }
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val observed = request?.url?.toString().orEmpty()
                    if (!movieLandSession && observed.isNotEmpty() && view != null) {
                        view.post { registerObservedMedia(observed) }
                    }
                    // Observe only; let Chromium handle the original request and
                    // provider access conditions without modifying the response.
                    return null
                }
                override fun onPageStarted(view: WebView?, pageUrl: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, pageUrl, favicon)
                    manualContinuation = false
                    lastCompletedPage = ""
                    // Switching source/quality often reloads the SAME final page.
                    // Do not put a blocking spinner over that real player.
                    if (movieLandSession) {
                        // Once the provider has entered its own watch page, never
                        // cover a playing video with the intermediate loading layer.
                        val watchPage = movieLandPagePath(pageUrl)?.startsWith("/watch/") == true
                        if (watchPage) movieLandOpening = false
                        showWebContent = watchPage || !movieLandOpening
                        movieLandPictureStatus = ""
                        playerMessage = if (watchPage) "MovieLand player" else "Loading MovieLand…"
                    } else if (isFinalPlayerPage(pageUrl)) {
                        // Wait for the final document to finish loading before revealing
                        // WebView. A slow TV should never show a transitional page.
                        showWebContent = false
                        playerMessage = "Loading video source…"
                    } else {
                        showWebContent = false
                        availablePlayers = emptyList()
                        availableQualities = emptyList()
                        playerMessage = "Opening the final player…"
                    }
                }
                override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                    super.onPageFinished(view, loadedUrl)
                    lastCompletedPage = loadedUrl.orEmpty()
                    val isFinal = isFinalPlayerPage(loadedUrl)
                    if (view == null) return
                    if (movieLandSession) {
                        val watchPage = movieLandPagePath(loadedUrl)?.startsWith("/watch/") == true
                        if (watchPage) movieLandOpening = false
                        showWebContent = watchPage || !movieLandOpening || !isMovieLandPage(loadedUrl)
                        manualContinuation = false
                        playerMessage = if (watchPage) "MovieLand player" else if (movieLandOpening) "Opening Watch…" else "Use MovieLand’s play and episode controls"
                        view.post { view.requestLayout(); view.invalidate() }
                        return
                    }
                    view.evaluateJavascript(dismissClosableDisplayAdScript, null)
                    if (isFinal) {
                        // Do NOT delay reaching the final player for cosmetic scripts.
                        showWebContent = true
                        manualContinuation = false
                        playerMessage = "Choose player or video quality"
                        if (!isFarsiLandPage(loadedUrl) && !isFilmSerialPage(loadedUrl) && !isFarsiLandPlaybackPage(loadedUrl)) {
                            view.evaluateJavascript(compactPlaybackScript, null)
                            view.evaluateJavascript(playerAdCleaner, null)
                            view.evaluateJavascript(reduceFinalAdSpaceScript, null)
                            view.evaluateJavascript(restorePlayerScrollScript, null)
                            view.evaluateJavascript(isolateFinalPlayerScript, null)
                        }
                    }
                    // Probe for the required access dialog promptly on EVERY page.
                    view.evaluateJavascript(startRequiredAccessAdScript) { raw ->
                        val status = raw.removeSurrounding("\"")
                        when (status) {
                            "click-attempted", "click-pending" -> {
                                accessPromptActive = true
                                showWebContent = true
                                manualContinuation = false
                                playerMessage = "Opening the required access ad, if accepted…"
                            }
                            "still-visible", "manual-required", "cooldown" -> {
                                accessPromptActive = true
                                showWebContent = true
                                manualContinuation = false
                                playerMessage = "Tap View a short ad if the prompt remains."
                            }
                            else -> {
                                if (status == "not-shown" && accessPromptActive) {
                                    accessPromptActive = false
                                    if (isFinal) playerMessage = "Choose player or video quality"
                                }
                                if (!isFinal) {
                                    // Continue without waiting for cosmetic ad filtering.
                                    view.evaluateJavascript(followFinalPlayerScript) { result ->
                                        if (result.removeSurrounding("\"") == "unlock-required") {
                                            showWebContent = true
                                            manualContinuation = false
                                            playerMessage = "FarsiPlex requires an access step"
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val target = request?.url ?: return false
                    val hostname = target.host?.lowercase() ?: return true
                    // Keep top-level redirects to unrelated advertising websites blocked.
                    return request.isForMainFrame && hostname != "farsiplex.com" && hostname != "www.farsiplex.com" && hostname != "farsiland.com" && hostname != "www.farsiland.com" && !isFilmSerialPage(target.toString()) && !isFarsiLandPlaybackPage(target.toString()) && hostname != "farsiland.buzz" && hostname != "www.farsiland.buzz" && hostname != "movieland.af" && hostname != "www.movieland.af"
                }
            }
            // In MovieLand, install fullscreen callbacks before the very first load.
            if (!movieLandSession) loadUrl(url)
        }
    }
    // An explicit app Play tap triggers the matching real provider button once.
    // The site retains its normal prompts, cookies, and player. If unavailable,
    // reveal the original page promptly so the user can continue manually.
    LaunchedEffect(web, movieLandPlayRequest) {
        val request = movieLandPlayRequest
        if (request != null && isMovieLandPage(url)) {
            val originalPath = movieLandPagePath(url)
            val script = movieLandUiPlayScript(request)
            val deadline = android.os.SystemClock.elapsedRealtime() + 35000L
            var outcome = "waiting-document"
            var watchClicked = false
            var clickDeadline = Long.MAX_VALUE
            try {
                while (android.os.SystemClock.elapsedRealtime() < deadline) {
                    val path = movieLandPagePath(web.url)
                    if (path?.startsWith("/watch/") == true) {
                        outcome = "player"
                        break
                    }
                    // The Android WebView URL can change before its JS document
                    // has finished loading. Do not treat that race as a failure.
                    val completedPath = movieLandPagePath(lastCompletedPage)
                    if (path == originalPath && completedPath == originalPath && path != null) {
                        val raw = kotlinx.coroutines.withTimeoutOrNull(2000) { movieLandEvaluate(web, script) }
                        val status = raw?.let { JSONTokener(it).nextValue() as? String }
                        if (status != null) outcome = status
                        if (status == "manual" || status == "player") break
                        if (status == "clicked" && !watchClicked) {
                            // The site's own link was clicked. Wait for actual routing,
                            // but reveal any confirmation, and never re-click the link.
                            watchClicked = true
                            clickDeadline = android.os.SystemClock.elapsedRealtime() + 4500L
                            showWebContent = true
                            playerMessage = "Opening the selected video…"
                        }
                        if (watchClicked && android.os.SystemClock.elapsedRealtime() >= clickDeadline) {
                            outcome = "no-navigation"
                            break
                        }
                    } else if (completedPath != null && completedPath != originalPath &&
                        path == completedPath) {
                        // Don't click a control on an unexpected title or sign-in page.
                        outcome = "different-page"
                        break
                    }
                    delay(450)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Fall back to the visible provider controls.
            } finally {
                movieLandOpening = false
                showWebContent = true
                playerMessage = when (outcome) {
                    "player" -> "MovieLand player"
                    "manual" -> "Complete the provider's confirmation to continue"
                    "no-navigation", "clicked" -> "The provider requires a tap on the selected episode or Watch button"
                    "different-page" -> "Complete the provider's page to continue"
                    "waiting-watch-link", "waiting-watch-layout" -> "Watch control not yet available — tap it when visible"
                    "waiting-season", "waiting-episode-card", "waiting-episodes" -> "Episode not ready — choose it in the provider"
                    else -> "MovieLand is still loading — use its Watch control when ready"
                }
            }
        }
    }
    // Check newly inserted offerwalls after page load, and keep moving through
    // information/preview pages until the real playback page appears. A new
    // offerwall (e.g., after a quality change) receives its own single attempt.
    LaunchedEffect(web) {
        // Never run another provider's page scripts on a MovieLand session,
        // even while WebView briefly reports about:blank during navigation.
        if (movieLandSession) return@LaunchedEffect
        while (true) {
            if (isMovieLandPage(web.url)) {
                // Do not run FarsiPlex auto-navigation/ad-cleaner scripts on MovieLand.
                delay(1400)
                continue
            }
            val atFinal = isFinalPlayerPage(web.url)
            // Close first-party display ads with an actual Close button; keep
            // required provider-access dialogs intact and interactable.
            web.evaluateJavascript(dismissClosableDisplayAdScript, null)
            web.evaluateJavascript(startRequiredAccessAdScript) { raw ->
                when (raw.removeSurrounding("\"")) {
                    "click-attempted", "click-pending" -> {
                        accessPromptActive = true
                        showWebContent = true
                        manualContinuation = false
                        playerMessage = "Opening the required access ad, if accepted…"
                    }
                    "still-visible", "manual-required", "cooldown" -> {
                        accessPromptActive = true
                        showWebContent = true
                        manualContinuation = false
                        playerMessage = "Tap View a short ad if FarsiPlex requires a real touch."
                    }
                    "not-shown" -> {
                        if (accessPromptActive) {
                            accessPromptActive = false
                            if (atFinal) playerMessage = "Choose player or video quality"
                        }
                        if (!atFinal) web.evaluateJavascript(followFinalPlayerScript) { result ->
                            val navigation = result.removeSurrounding("\"")
                            if (navigation == "unlock-required") {
                                // Do not cover a legitimate required-access dialog.
                                showWebContent = true
                                manualContinuation = false
                                playerMessage = "FarsiPlex requires an access step"
                            } else if (navigation == "navigation-stalled" ||
                                navigation == "preview-needs-tap" ||
                                navigation == "title-needs-tap") {
                                // The provider must receive a genuine tap/OK;
                                // keep the page accessible instead of spinning forever.
                                showWebContent = true
                                playerMessage = "Use the provider's Play control to continue"
                            }
                        }
                    }
                }
            }
            if (atFinal && lastCompletedPage.isNotBlank() && isFinalPlayerPage(lastCompletedPage)) {
                showWebContent = true
                manualContinuation = false
            }
            if (atFinal && showWebContent) {
                if (isFarsiLandPage(web.url) || isFilmSerialPage(web.url) || isFarsiLandPlaybackPage(web.url)) {
                    web.evaluateJavascript(advanceFarsiLandPlaybackScript, null)
                }
                // Request the movie through the provider's own Play control,
                // then capture the signed media request for native playback.
                if (nativeChoice == null) {
                    // Let the page itself check for a CURRENT access dialog.
                    // The older Compose flag may remain true after access ends.
                    web.evaluateJavascript(startFinalPosterPlaybackScript, null)
                }
                web.evaluateJavascript(restorePlayerScrollScript, null)
                web.evaluateJavascript(reduceFinalAdSpaceScript, null)
                web.evaluateJavascript(isolateFinalPlayerScript, null)
                web.evaluateJavascript(discoverNativeVideoScript) { raw ->
                    try {
                        val decoded = JSONTokener(raw).nextValue() as? String ?: "[]"
                        val array = JSONArray(decoded)
                        val fresh = (0 until array.length()).mapNotNull { idx ->
                            val obj = array.optJSONObject(idx) ?: return@mapNotNull null
                            val mediaUrl = obj.optString("url")
                            if (!mediaUrl.startsWith("https://")) return@mapNotNull null
                            NativeVideoSource(
                                obj.optString("label", "Video source"),
                                mediaUrl,
                                obj.optString("quality", "Auto")
                            )
                        }
                        fresh.forEach { registerObservedMedia(it.url, wasRequested = false) }
                    } catch (_: Exception) { /* Keep site player if source inspection fails. */ }
                }
                web.evaluateJavascript(findOptionsScript()) { raw ->
                    val decoded = raw.removeSurrounding("\"").replace("\\n", "")
                    val parts = decoded.split('|')
                    val players = parts.getOrNull(0)?.split(',')?.filter { it.matches(Regex("[1-9]")) }.orEmpty()
                    val qualities = parts.getOrNull(1)?.split(',')?.filter {
                        it in setOf("360", "480", "720", "1080", "1440", "2160")
                    }.orEmpty()
                    availablePlayers = players
                    availableQualities = qualities
                    if (players.isNotEmpty() || qualities.isNotEmpty()) {
                        // Do not overwrite a message about an outstanding unlock.
                        if (!accessPromptActive) {
                            playerMessage = "Choose a source or quality below"
                        }
                        web.evaluateJavascript(focusAvailablePlayerScript(), null)
                        web.evaluateJavascript(isolateFinalPlayerScript, null)
                    }
                }
            }
            // Faster discovery on intermediate pages; fewer probes once the
            // real player is visible (to avoid unnecessary TV WebView work).
            delay(if (atFinal) 1400L else 500L)
        }
    }
    // ExoPlayer and a hidden WebView must never play sound simultaneously.
    // Retain the authorized browser session for changing source/quality later.
    LaunchedEffect(nativeChoice, web) {
        if (nativeChoice != null) {
            web.evaluateJavascript(
                """(function(){document.querySelectorAll('video,audio').forEach(function(m){try{m.pause();m.muted=true;}catch(e){}});})();""",
                null
            )
            web.onPause()
        } else {
            web.onResume()
        }
    }
    fun chooseProviderOption(kind: String, value: String) {
        pendingSourceChange = true
        // The original provider page is retained solely for authorized option
        // selection. Resume it briefly to let the actual player make a new request.
        web.onResume()
        web.evaluateJavascript(
            """(function(){document.querySelectorAll('video,audio').forEach(function(m){try{m.muted=true;m.volume=0;}catch(e){}});})();""",
            null
        )
        web.evaluateJavascript(selectOptionScript(kind, value)) { raw ->
            if (!raw.contains("selected")) {
                pendingSourceChange = false
                playerMessage = "This ${kind} option is not accessible in the provider player"
                if (nativeChoice != null) web.onPause()
            } else {
                playerMessage = "Checking available ${kind} ${value} stream…"
            }
        }
    }
    // Provider-requested fullscreen video is hosted directly in the Activity,
    // not in a second Compose AndroidView layered over the existing WebView.
    // This avoids competing video surfaces on certain Android devices.
    fun closeProviderFullscreen(notifyProvider: Boolean) {
        val callback = customCallback
        val host = movieLandFullscreenHost
        customCallback = null
        customView = null
        movieLandFullscreenHost = null
        if (host != null) {
            host.removeAllViews()
            (host.parent as? ViewGroup)?.removeView(host)
            activity?.window?.decorView?.systemUiVisibility = previousWindowUiFlags
            web.visibility = View.VISIBLE
            web.requestLayout()
            web.invalidate()
        }
        if (notifyProvider) callback?.onCustomViewHidden()
    }
    DisposableEffect(web) {
        onDispose {
            if (movieLandSession && customView != null) closeProviderFullscreen(true)
            web.stopLoading(); web.onPause(); web.destroy()
        }
    }
    BackHandler(nativeFullscreen) {
        nativeFullscreen = false
        onExit()
    }
    LaunchedEffect(nativeFullscreen) {
        if (nativeFullscreen) {
            nativePlayerView?.hideController()
            nativeControlsVisible = false
        }
    }
    BackHandler(customView != null) {
        closeProviderFullscreen(true)
        onExit()
    }
    val providerChromeClient = remember(web) {
        object : WebChromeClient() {
            override fun onShowCustomView(view: View?, callback: WebChromeClient.CustomViewCallback?) {
                if (view == null || callback == null) return
                if (customView != null) { callback.onCustomViewHidden(); return }
                customView = view
                customCallback = callback
                if (movieLandSession) {
                    val content = activity?.findViewById<ViewGroup>(android.R.id.content)
                    if (content != null) {
                        val host = FrameLayout(context).apply {
                            setBackgroundColor(android.graphics.Color.BLACK)
                            isFocusable = true
                            isFocusableInTouchMode = true
                        }
                        (view.parent as? ViewGroup)?.removeView(view)
                        host.addView(view, FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                        content.addView(host, ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                        movieLandFullscreenHost = host
                        host.bringToFront()
                        web.visibility = View.INVISIBLE
                        activity?.window?.decorView?.let { decor ->
                            previousWindowUiFlags = decor.systemUiVisibility
                            decor.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
                                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        }
                        host.requestLayout()
                        host.requestFocus()
                        view.invalidate()
                    }
                }
            }
            override fun onHideCustomView() { closeProviderFullscreen(false) }
        }
    }
    LaunchedEffect(web, providerChromeClient) {
        web.webChromeClient = providerChromeClient
        if (movieLandSession) web.loadUrl(url)
    }
    // Probe dimensions/frame counts only. Do not inspect source addresses,
    // player internals, access mechanisms, or media requests.
    LaunchedEffect(web, movieLandSession) {
        if (!movieLandSession) return@LaunchedEffect
        var lastTime = -1.0
        var stagnantFrames = 0
        while (true) {
            if (movieLandPagePath(web.url)?.startsWith("/watch/") == true && customView == null) {
                val raw = kotlinx.coroutines.withTimeoutOrNull(1800) {
                    movieLandEvaluate(web, """
                        (function(){
                          const v=Array.from(document.querySelectorAll('video')).find(x=>!x.paused)||
                            document.querySelector('video');
                          if(!v)return JSON.stringify({found:false});
                          const q=typeof v.getVideoPlaybackQuality==='function'?v.getVideoPlaybackQuality():null;
                          return JSON.stringify({found:true,paused:v.paused,time:v.currentTime,
                            width:v.videoWidth,height:v.videoHeight,frames:q?q.totalVideoFrames:-1});
                        })()
                    """.trimIndent())
                }
                val info = try {
                    raw?.let { JSONTokener(it).nextValue() as? String }?.let { org.json.JSONObject(it) }
                } catch (_: Exception) { null }
                if (info?.optBoolean("found") == true && !info.optBoolean("paused")) {
                    val time = info.optDouble("time", 0.0)
                    val width = info.optInt("width")
                    val height = info.optInt("height")
                    val frames = info.optInt("frames", -1)
                    val noPicture = width <= 0 || height <= 0 || frames == 0
                    if (time > 3 && time > lastTime && noPicture) stagnantFrames++
                    else if (!noPicture) stagnantFrames = 0
                    lastTime = time
                    if (stagnantFrames >= 2) {
                        movieLandPictureStatus = "Audio only detected — try a different quality in the provider player."
                        web.requestLayout()
                        web.invalidate()
                    } else if (!noPicture) movieLandPictureStatus = ""
                }
            } else {
                lastTime = -1.0
                stagnantFrames = 0
                movieLandPictureStatus = ""
            }
            delay(1800)
        }
    }
    Box(modifier.background(Color.Black)) {
        Column(Modifier.fillMaxSize()) {
            if (!nativeFullscreen) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TvTextButton(onClick = onExit) { Text("← Back to details") }
                Spacer(Modifier.weight(1f))
                Text("RobinPersianFilm Player", fontSize = 14.sp, color = Color.LightGray)
            }
            if (customView == null && !nativeFullscreen) {
                if (nativeSources.isNotEmpty()) {
                    Text("Video options", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    val groupedSources = nativeSources.distinctBy { it.url }
                    // FarsiLand publishes each resolution through a separate POST form,
                    // so its URLs may not share a filename stem. Treat those as
                    // quality choices rather than separate media servers.
                    val farsiLandMovie = isFarsiLandPage(url) &&
                        URI(url).path.orEmpty().startsWith("/movies/")
                    val sourceGroups = if (farsiLandMovie)
                        mapOf("farsiland-movie" to groupedSources)
                    else groupedSources.groupBy(::nativeSourceGroupKey)
                    val activeGroup = if (farsiLandMovie) "farsiland-movie" else nativeChoice?.let(::nativeSourceGroupKey)
                    val displayedQualities = activeGroup?.let { sourceGroups[it] }
                        ?: sourceGroups.values.firstOrNull().orEmpty()
                    if (!farsiLandMovie) Text("Available sources", color = Color.LightGray, fontSize = 12.sp)
                    if (!farsiLandMovie) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                        sourceGroups.entries.forEachIndexed { index, entry ->
                            val candidate = entry.value.firstOrNull { it.quality == nativeChoice?.quality }
                                ?: entry.value.first()
                            TvTextButton(onClick = { nativeChoice = candidate }) {
                                val chosen = activeGroup == entry.key
                                Text("${if (chosen) "✓ " else ""}Source ${index + 1}",
                                    color = if (chosen) Color.White else accent)
                            }
                        }
                        availablePlayers.forEach { number ->
                            TvTextButton(onClick = { chooseProviderOption("player", number) }) {
                                Text("Player $number", color = accent)
                            }
                        }
                    }
                    Text("Quality", color = Color.LightGray, fontSize = 12.sp)
                    val qualityChoices = displayedQualities.distinctBy { it.quality }
                    val qualityRequesters = remember(qualityChoices.map { it.url }) {
                        qualityChoices.map { FocusRequester() }
                    }
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                        qualityChoices.forEachIndexed { index, candidate ->
                            val qualityLabel = if (candidate.quality == "Auto") "Auto" else "${candidate.quality}p"
                            TvTextButton(onClick = {
                                if (nativeChoice?.url != candidate.url) {
                                    qualitySwitchPosition = nativePlayer.currentPosition.coerceAtLeast(0L)
                                    nativeChoice = candidate
                                    playerMessage = "Switching to ${candidate.quality}p…"
                                }
                            }, modifier = Modifier
                                .focusRequester(qualityRequesters[index])
                                .onPreviewKeyEvent { keyEvent ->
                                    if (keyEvent.type != androidx.compose.ui.input.key.KeyEventType.KeyDown) false
                                    else when (keyEvent.key) {
                                        Key.DirectionLeft -> {
                                            if (index > 0) {
                                                qualityRequesters[index - 1].requestFocus()
                                                true
                                            } else false
                                        }
                                        Key.DirectionRight -> {
                                            if (index < qualityRequesters.lastIndex) {
                                                qualityRequesters[index + 1].requestFocus()
                                                true
                                            } else false
                                        }
                                        Key.DirectionDown -> {
                                            fullscreenButtonRequester.requestFocus()
                                            true
                                        }
                                        else -> false
                                    }
                                }) {
                                Text("${if (nativeChoice?.url == candidate.url) "✓ " else ""}$qualityLabel",
                                    color = if (nativeChoice?.url == candidate.url) Color.White else accent)
                            }
                        }
                        availableQualities.filter { quality -> displayedQualities.none { it.quality == quality } }.forEach { quality ->
                            TvTextButton(onClick = { chooseProviderOption("quality", quality) }) {
                                Text("${quality}p · check", color = accent)
                            }
                        }
                    }
                    if (checkingQualityVariants) {
                        Text("Checking whether 720p or 1080p is available for this episode…",
                            color = Color.LightGray, fontSize = 12.sp)
                    } else if (availableQualities.isEmpty() && displayedQualities.distinctBy { it.quality }.size == 1) {
                        Text("Only confirmed streams are playable directly; other website options must be requested.",
                            color = Color.LightGray, fontSize = 12.sp)
                    }
                    if (pendingSourceChange) Text(playerMessage, color = Color.LightGray, fontSize = 12.sp)
                    if (nativeChoice != null) {
                        TvTextButton(
                            onClick = { nativeFullscreen = true },
                            modifier = Modifier.focusRequester(fullscreenButtonRequester)
                                .onPreviewKeyEvent { keyEvent ->
                                    if (keyEvent.type == androidx.compose.ui.input.key.KeyEventType.KeyDown &&
                                        keyEvent.key == Key.DirectionUp && qualityRequesters.isNotEmpty()) {
                                        val selected = qualityChoices.indexOfFirst { it.url == nativeChoice?.url }
                                            .coerceAtLeast(0)
                                        qualityRequesters[selected].requestFocus()
                                        true
                                    } else false
                                }
                        ) {
                            Text("⛶ Full screen", color = Color.White)
                        }
                    }
                }
                if (nativeChoice == null && availablePlayers.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                        Text("Player:", color = Color.White, fontSize = 13.sp)
                        availablePlayers.forEach { number ->
                            TvTextButton(onClick = {
                                web.evaluateJavascript(selectOptionScript("player", number)) { result ->
                                    if (result.contains("selected")) { selectedPlayer = number; playerMessage = "Player $number selected" }
                                    else playerMessage = "Use the player's own source controls if they are inside an iframe"
                                }
                            }) { Text("${if (selectedPlayer == number) "✓ " else ""}Player $number") }
                        }
                    }
                }
                if (nativeChoice == null && availableQualities.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                        Text("Quality:", color = Color.White, fontSize = 13.sp)
                        availableQualities.forEach { number ->
                            TvTextButton(onClick = {
                                web.evaluateJavascript(selectOptionScript("quality", number)) { result ->
                                    if (result.contains("selected")) { selectedQuality = number; playerMessage = "$number quality selected" }
                                    else playerMessage = "This quality must be selected inside the video provider"
                                }
                            }) { Text("${if (selectedQuality == number) "✓ " else ""}${number}p") }
                        }
                    }
                }
                if (nativeChoice == null && playerMessage != "Choose player or video quality") {
                    Text(playerMessage, fontSize = 12.sp, color = Color.LightGray, maxLines = 2, modifier = Modifier.padding(bottom = 5.dp))
                }
                if (movieLandSession && movieLandPictureStatus.isNotBlank()) {
                    Text(movieLandPictureStatus, color = Color(0xFFFFD166), fontSize = 12.sp, maxLines = 2)
                }
            }
            Box(Modifier.fillMaxSize().weight(1f)) {
                if (nativeChoice != null) {
                    AndroidView(
                        factory = { ctx ->
                            PlayerView(ctx).apply {
                                player = nativePlayer
                                useController = true
                                controllerAutoShow = false
                                controllerShowTimeoutMs = 3500
                                controllerHideOnTouch = true
                                isFocusable = true
                                isFocusableInTouchMode = true
                                setFullscreenButtonClickListener { isFullscreen ->
                                    nativeFullscreen = isFullscreen
                                }
                                setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
                                    nativeControlsVisible = visibility == View.VISIBLE
                                })
                                installYellowMediaFocus(this)
                                nativePlayerView = this
                            }
                        },
                        update = { view ->
                            if (view.player !== nativePlayer) view.player = nativePlayer
                            view.useController = true
                            view.setFullscreenButtonState(nativeFullscreen)
                            view.controllerShowTimeoutMs = if (nativePlayer.isPlaying) 3500 else 0
                            view.setOnKeyListener { _, code, event ->
                                event.action == KeyEvent.ACTION_DOWN &&
                                    event.repeatCount == 0 && handleRemoteKey(code)
                            }
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    AndroidView(factory = { web }, modifier = Modifier.fillMaxSize())
                }
                // A transparent surface is only needed while the native controller is
                // hidden. When controls are visible, Media3 receives all taps and D-pad keys.
                if (nativeFullscreen && nativeChoice != null && !nativeControlsVisible) {
                    Box(Modifier.fillMaxSize().clickable {
                        revealNativeControls(pause = true)
                    })
                }
                if (!showWebContent && nativeChoice == null && customView == null) {
                    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            CircularProgressIndicator(color = accent)
                            Spacer(Modifier.height(12.dp))
                            Text("Opening the video player…", color = Color.White)
                            Text("Checking the selected video's playback page", color = Color.LightGray, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
        customView?.takeIf { movieLandFullscreenHost == null }?.let { view ->
            AndroidView(factory = { parent ->
                (view.parent as? ViewGroup)?.removeView(view)
                FrameLayout(parent).apply {
                    addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                }
            }, modifier = Modifier.fillMaxSize())
        }
    }
}
