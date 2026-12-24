/*
 * Gaten
 * Copyright (C) 2026 Anurag Raut
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.gaten.app.wanikani

import org.json.JSONObject

/**
 * Reading a whole collection from WaniKani, which answers a long list one page at a time (500
 * assignments, 1000 subjects) with the next page's address in `pages.next_url`.
 *
 * The rules, because a half-read list is worse than a failed one - a queue missing its second page
 * looks exactly like a queue that is simply short:
 *  - every page is asked for through [WaniKaniApi.getUrl], which holds `next_url` to the same
 *    allow-list as every other request (the API host, HTTPS, no credentials, redirects refused);
 *  - a read that would need more than [maxPages] pages, or that is sent round in a circle, fails -
 *    it never returns the pages it did get as if they were all of it;
 *  - one failing page fails the read.
 */

/** The most pages one collection read follows: 40 x 500 assignments is more than WaniKani has subjects. */
internal const val MAX_PAGES = 40

/** The most subject ids one `GET /subjects?ids=` request carries, so its answer stays well inside the body cap. */
internal const val SUBJECT_CHUNK = 100

/** What reading every page of one collection answered. */
internal sealed interface PagedRead {

    /** Every page of the collection, as the bodies WaniKani sent, in order. */
    data class Complete(val bodies: List<String>) : PagedRead

    /** 401 or 403: the user has to reconnect. */
    data object Unauthorized : PagedRead

    /** The collection could not be read to its end; [failure] says why. Nothing partial is returned. */
    data class Failed(val failure: WaniKaniFailure, val retryAfterSeconds: Long? = null) : PagedRead
}

/** Reads [path] with [query] and follows `pages.next_url` until the collection ends. */
internal suspend fun WaniKaniApi.getAllPages(
    path: String,
    query: List<Pair<String, String>>,
    token: String,
    maxPages: Int = MAX_PAGES
): PagedRead {
    val bodies = ArrayList<String>()
    val seen = HashSet<String>()
    var fetch = get(path, query, token)
    while (true) {
        when (fetch) {
            is WaniKaniFetch.Body -> bodies.add(fetch.text)
            WaniKaniFetch.Unauthorized -> return PagedRead.Unauthorized
            WaniKaniFetch.NotFound -> return PagedRead.Failed(WaniKaniFailure.SERVER)
            is WaniKaniFetch.Failed -> return PagedRead.Failed(fetch.failure, fetch.retryAfterSeconds)
        }
        val next = nextUrlOf(bodies.last()) ?: return PagedRead.Complete(bodies)
        // A circle of next_urls, or one more page than the cap allows, is a read that cannot be
        // trusted to be complete.
        if (!seen.add(next)) return PagedRead.Failed(WaniKaniFailure.MALFORMED)
        if (bodies.size >= maxPages) return PagedRead.Failed(WaniKaniFailure.TOO_LARGE)
        fetch = getUrl(next, token)
    }
}

/** What reading subjects chunk by chunk answered. */
internal sealed interface ChunkedRead<out T> {
    data class Complete<T>(val items: List<T>) : ChunkedRead<T>
    data object Unauthorized : ChunkedRead<Nothing>
    data class Failed(val failure: WaniKaniFailure, val retryAfterSeconds: Long? = null) : ChunkedRead<Nothing>
}

/**
 * Reads the subjects behind [ids], at most [SUBJECT_CHUNK] ids to a request, decoding every page of
 * every chunk with [decode]. A body [decode] cannot read fails the whole read as
 * [WaniKaniFailure.MALFORMED]: a chunk that came back unreadable is not a chunk of subjects that
 * happen not to exist.
 */
internal suspend fun <T> WaniKaniApi.getSubjectsInChunks(
    ids: List<Int>,
    token: String,
    decode: (String) -> List<T>?
): ChunkedRead<T> {
    val items = ArrayList<T>()
    for (chunk in ids.chunked(SUBJECT_CHUNK)) {
        when (val read = getAllPages("subjects", listOf("ids" to chunk.joinToString(",")), token)) {
            is PagedRead.Complete -> for (body in read.bodies) {
                items.addAll(decode(body) ?: return ChunkedRead.Failed(WaniKaniFailure.MALFORMED))
            }
            PagedRead.Unauthorized -> return ChunkedRead.Unauthorized
            is PagedRead.Failed -> return ChunkedRead.Failed(read.failure, read.retryAfterSeconds)
        }
    }
    return ChunkedRead.Complete(items)
}

/** The `pages.next_url` of a collection body, or null when it has none (or is not a collection). */
private fun nextUrlOf(body: String): String? = try {
    val pages = JSONObject(body).optJSONObject("pages")
    if (pages == null || pages.isNull("next_url")) null else pages.optString("next_url").takeIf { it.isNotEmpty() }
} catch (e: org.json.JSONException) {
    null
}
