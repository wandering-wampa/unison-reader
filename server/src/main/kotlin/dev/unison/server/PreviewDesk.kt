package dev.unison.server

import dev.unison.server.video.PreviewVideoBackend
import dev.unison.server.video.PreviewSaved
import dev.unison.server.video.VideoSummary
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import java.time.LocalDate
import java.time.Instant
import java.time.ZoneOffset
import java.time.DayOfWeek
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONArray

@Serializable private data class Ticket(
    val user: Long, val name: String, val upstream: Long, val card: DiscoveryCard, val created: Long,
    val episodeCounts: Map<Int,Int> = emptyMap(), val liveMovie: Boolean = false,
)
@Serializable private data class Interest(
    val user: Long, val card: DiscoveryCard, val available: Boolean, val episodes: List<String>,
    val release: String = "", val releaseNotified: Boolean = false,
)
@Serializable private data class Notice(val user: Long, val event: DiscoveryNotice)
@Serializable private data class Charge(val user: Long, val at: Long, val units: Int)
@Serializable private data class DeskState(
    val tickets: List<Ticket> = emptyList(), val interests: List<Interest> = emptyList(),
    val notices: List<Notice> = emptyList(),
    val charges: List<Charge> = emptyList(),
    val decisions: List<RequestDecision> = emptyList(),
    // Persist intent BEFORE the external POST. A missing receipt always needs human reconciliation.
    val dispatch: Dispatch? = null,
)

@Serializable private data class Dispatch(val ticket: Long, val key: String, val seasons: List<Int>, val receipt: Long? = null)

/** Preview-only. The server resolves every submitted identity, approval and playback link.
 * Keep the upstream account shared but track membership and notification baselines by Unison user. */
internal class PreviewDesk(
    private val source: AcquisitionBackend, data: File, private val video: PreviewVideoBackend,
    legacy: List<Entry> = emptyList(), private val now: () -> Long = System::currentTimeMillis,
    val lab: Boolean = System.getenv("UNISON_ACQUISITION_LAB") == "1",
    private val sandbox: Boolean = System.getenv("UNISON_HOUSEHOLD_SANDBOX") == "1",
    private val pilot: SeerrPilot? = null,
    private val movieReceiptsDir: File? = AccountMovies.defaultDir,
) {
    @Volatile var offlinePolicy: (Long) -> HouseholdPolicy? = { null }
    @Volatile var userCreated: (Long) -> Long? = { null }
    private val localTickets = sandbox || pilot != null || movieReceiptsDir != null
    private val file = File(data, "theater-activity.json")
    private val json = Json { ignoreUnknownKeys = true }
    private var state = if (file.isFile) json.decodeFromString<DeskState>(file.readText()) else DeskState(
        tickets = legacy.map { Ticket(it.user, "User " + it.user, it.id, it.card, 0) })
    private val seen = linkedMapOf<Pair<Long,String>,DiscoveryCard>()
    private val metadata = linkedMapOf<String,Pair<Long,DiscoveryDetails>>()
    private val statusCache = mutableMapOf<Long,Pair<Long,RequestStatus>>()
    private val scores = mutableMapOf<String,Pair<Double,String>>()
    private val catalog get() = video.catalog

    init {
        check(pilot == null || !sandbox && !lab)
        check(movieReceiptsDir == null || (!lab && pilot == null))
        check(state.dispatch == null || localTickets) { "Pilot data requires a local ticket desk" }
        if (state.charges.isEmpty() && state.tickets.isNotEmpty()) {
            state = state.copy(charges = state.tickets.filter { it.created > 0 }.map {
                Charge(it.user, it.created, maxOf(1, it.card.seasons.size))
            })
        }
        val seed = File(data, "discovery-ratings.json")
        if (seed.isFile) {
            val rows = JSONArray(seed.readText())
            for (i in 0 until rows.length()) {
                val o = rows.getJSONObject(i)
                scores[o.optString("kind") + ":tmdb:" + o.optString("tmdb_id")] =
                    o.optDouble("score", 0.0) to o.optString("rating")
            }
        }
    }

    private fun commit(next: DeskState) {
        if (next == state && file.exists()) return
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.outputStream().use {
            it.write(json.encodeToString(next).toByteArray())
            if (next.dispatch != state.dispatch) it.fd.sync()
        }
        Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        state = next
    }

    @Synchronized fun reset(user: Long) {
        seen.keys.removeIf { it.first == user }
        commit(state.copy(tickets = state.tickets.filterNot { it.user == user },
            interests = state.interests.filterNot { it.user == user }, notices = state.notices.filterNot { it.user == user }))
    }

    private fun key(kind: String, id: String): String {
        require(kind == "movie" || kind == "show")
        require(id.matches(Regex("[1-9][0-9]{0,11}")))
        return "$kind:tmdb:$id"
    }

    private fun local(item: VideoSummary): DiscoveryCard {
        val numeric = Regex("([0-9]+(?:[.][0-9]+)?)/10").find(item.rating)?.groupValues?.get(1)?.toDoubleOrNull()
        return DiscoveryCard(item.kind, item.id.substringAfterLast(':'), item.title, item.year, item.summary,
            item.poster.orEmpty(), item.backdrop.orEmpty(), "available", playId = item.id, genres = item.genres,
            score = numeric ?: 0.0, rating = item.rating.substringBefore(" · ").takeUnless { it.endsWith("/10") }.orEmpty())
    }

    private fun remember(user: Long, card: DiscoveryCard) {
        seen.remove(user to card.key)
        seen[user to card.key] = card
        if (seen.size > 4000) seen.remove(seen.keys.first())
    }

    private fun known(user: Long, key: String) = catalog.titles[key]?.let(::local) ?: seen[user to key]
        ?: state.interests.find { it.user == user && it.card.key == key }?.card
        ?: state.tickets.find { it.user == user && it.card.key == key }?.card

    // Prefer the current local rating, then the latest verified metadata. Old subscriptions
    // and previously seen cards never override a newer classification.
    private fun allowed(policy: HouseholdPolicy, card: DiscoveryCard): Boolean {
        if (!policy.restricted) return true
        if (card.key in catalog.titles) return catalog.allowed(card.key, policy)
        val rating = scores[card.key]?.second ?: card.rating
        return policy.allows(card.kind, card.tmdb, rating)
    }

    private fun checkTitle(policy: HouseholdPolicy, card: DiscoveryCard) {
        if (!allowed(policy, card)) throw Forbidden("Title unavailable")
    }

    @Synchronized fun artAllowed(uid: Long, ref: String, policy: HouseholdPolicy): Boolean {
        if (catalog.allowedArt(ref, policy)) return true
        return seen.any { (owner, card) ->
            owner.first == uid && (card.poster == ref || card.backdrop == ref ||
                metadata[card.key]?.second?.cast.orEmpty().any { it.photo == ref }) && allowed(policy, card)
        }
    }

    // A cached file can disappear while its reference is still in the export. Only
    // look up metadata for the same, currently visible title, never a client-supplied id.
    fun replacementPoster(ref: String, policy: HouseholdPolicy): String? {
        val snapshot = catalog
        val item = snapshot.titles.values.singleOrNull { it.poster == ref } ?: return null
        if (!snapshot.allowed(item.id, policy)) return null
        val fresh = lookup(item.kind, item.id.substringAfterLast(':')).card.poster
        return Regex("/api/video/acquisition/image/w342/([a-zA-Z0-9_-]{1,80}[.]jpg)")
            .matchEntire(fresh)?.groupValues?.get(1)
    }

    private fun status(id: Long, force: Boolean = false): RequestStatus {
        if (id < 0) {
            state.tickets.firstOrNull { it.upstream == id && it.liveMovie }?.let {
                // Once an un-dispatched liveMovie ticket is persisted as failed in theater-activity.json,
                // keep it failed unless a receipt exists, matching dispatch.py (which skips non-pending tickets).
                if (it.card.status == "failed" && !AccountMovies.hasReceipt(id, it.created, movieReceiptsDir)) {
                    return RequestStatus("failed")
                }
                return RequestStatus(
                    AccountMovies.status(
                        it.user,
                        id,
                        it.created,
                        it.card.tmdb,
                        dir = movieReceiptsDir,
                        policy = offlinePolicy(it.user),
                        userCreated = userCreated(it.user),
                        now = now(),
                    ),
                )
            }
            val sent = state.dispatch
            if (sent != null && sent.ticket == id) {
                val remote = pilot
                if (sent.receipt == null || remote == null || sent.key != remote.key || sent.seasons != remote.scope)
                    return RequestStatus("review")
                val cached = statusCache[id]
                if (!force && cached != null && now() - cached.first < 15000) return cached.second
                val result = runCatching { remote.status(sent.receipt) }.getOrDefault(RequestStatus("review"))
                statusCache[id] = now() to result
                return result
            }
            val decision = state.decisions.lastOrNull { it.id == id.toString() }
            return RequestStatus(when (decision?.approve) {
                true -> "approved"
                false -> "declined"
                null -> "pending"
            })
        }
        // The isolated copy preserves old cards exactly as they were. Positive IDs
        // belong to the other lab and cannot receive local subscribers or votes.
        if (localTickets) return RequestStatus(state.tickets.first { it.upstream == id }.card.status)
        val cached = statusCache[id]
        if (!force && cached != null && now() - cached.first < 4000) return cached.second
        val result = source.status(id)
        statusCache[id] = now() to result
        return result
    }

    private fun active(t: Ticket) = (!localTickets || t.upstream < 0) &&
        status(t.upstream).status !in setOf("declined","failed","withdrawn")
    private fun ownSeasons(id: String) = catalog.seasons(id).associate { it.seasonNum to it.episodeCount }
    private fun available(id: String, ticket: Ticket?): Boolean {
        val seasons = ticket?.card?.seasons.orEmpty()
        if (id !in catalog.titles) return false
        if (seasons.isEmpty()) return true
        val existing = ownSeasons(id)
        val expected = metadata[id]?.second?.seasons.orEmpty().associate { it.number to it.episodeCount }
        return seasons.all { (existing[it] ?: 0) >= maxOf(1, expected[it] ?: 0, ticket?.episodeCounts?.get(it) ?: 0) }
    }

    private fun decorate(uid: Long, raw: DiscoveryCard, explicit: Ticket? = null): DiscoveryCard {
        val id = raw.key
        remember(uid, raw)
        val mine = state.interests.find { it.user == uid && it.card.key == id }?.card
        val ticket = explicit ?: state.tickets.lastOrNull { it.user == uid && it.card.key == id && status(it.upstream).status != "withdrawn" }
        val info = ticket?.let { status(it.upstream) }
        val scopes = ticket?.card?.seasons.orEmpty()
        val playable = ticket?.card?.fourK != true && available(id, ticket)
        val rating = scores[id]
        return raw.copy(
            status = when {
                playable -> "available"
                info == null || info.status == "withdrawn" -> "missing"
                else -> info.status
            }, progress = if (playable) -1 else info?.progress ?: -1, playId = if (playable) id else "",
            requestId = ticket?.upstream?.toString().orEmpty(), seasons = scopes, fourK = ticket?.card?.fourK == true,
            score = raw.score.takeIf { it > 0 } ?: rating?.first ?: 0.0,
            rating = raw.rating.ifBlank { rating?.second.orEmpty() },
            saved = if (id in catalog.titles) video.profiles.saved(uid, id).saved else mine?.saved == true,
            following = mine?.following == true,
        )
    }

    fun browse(uid: Long, kind: String, row: String, query: String, policy: HouseholdPolicy = HouseholdPolicy()): List<DiscoveryCard> {
        require(kind in listOf("all","movie","show") && row in listOf("library","trending","popular","upcoming","personal"))
        require(query.length <= 150)
        val kinds = if (kind == "all") listOf("movie","show") else listOf(kind)
        val matches = if (query.isNotBlank() || row == "library") catalog.titles.values
            .filter { it.kind in kinds && it.title.contains(query, true) }.sortedBy { it.title.lowercase() }.map(::local) else emptyList()
        val personal = if (row == "personal" && query.isBlank()) video.profiles.browse(uid, "", policy) else null
        val favorites = personal?.profile?.favoriteGenres.orEmpty()
        val weights = (personal?.let { it.myList + it.continueWatching + it.titles.filter { title -> title.watched } })
            .orEmpty().flatMap { it.genres }.groupingBy { it }.eachCount()
        val hidden = personal?.dismissed.orEmpty()
        var failures = 0
        val remote = if (row == "library") emptyList() else kinds.flatMap { type ->
            try {
                if (personal == null) source.discover(type, row, query)
                else {
                    val top = (favorites + weights.keys.sortedByDescending { weights[it] }).firstOrNull()
                    val genre = top?.let { runCatching { source.genre(type, it) }.getOrDefault(emptyList()) }.orEmpty()
                    (genre + source.discover(type, "popular", "") + source.discover(type, "trending", ""))
                        .filter { it.key !in catalog.titles && it.key !in hidden }
                        .sortedByDescending { it.genres.sumOf { g -> (weights[g] ?: 0) + if (g in favorites) 10 else 0 } }
                }
            } catch (e: Exception) {
                if (++failures == kinds.size && matches.isEmpty()) throw e
                emptyList()
            }
        }
        return synchronized(this) {
            (matches + remote).distinctBy { it.key }.mapNotNull {
                val card = catalog.titles[it.key]?.let(::local) ?: it
                if (!allowed(policy, card)) return@mapNotNull null
                decorate(uid, card)
            }
        }
    }

    private fun lookup(kind: String, id: String): DiscoveryDetails {
        val key = key(kind, id)
        synchronized(this) { metadata[key]?.let { if (now() - it.first < 900_000) return it.second } }
        val details = source.details(kind, id)
        require(details.card.key == key)
        synchronized(this) {
            metadata[key] = now() to details
            scores[key] = details.card.score to details.card.rating
            if (metadata.size > 180) metadata.remove(metadata.keys.first())
        }
        return details
    }

    fun details(user: Long, kind: String, id: String, policy: HouseholdPolicy = HouseholdPolicy()): DiscoveryDetails {
        val raw = lookup(kind, id)
        return synchronized(this) {
            checkTitle(policy, raw.card)
            val seasons = ownSeasons(raw.card.key)
            val tickets = state.tickets.filter { it.card.key == raw.card.key && it.user == user && active(it) }
            raw.copy(card = decorate(user, raw.card), seasons = raw.seasons.map { season ->
                season.copy(owned = (seasons[season.number] ?: 0) >= maxOf(1, season.episodeCount),
                    requested = tickets.any { it.card.seasons.isEmpty() || season.number in it.card.seasons })
            }, similar = raw.similar.filter { allowed(policy, it) }.map { decorate(user, it) })
        }
    }

    private fun weekStart(time: Long): Long {
        val day = Instant.ofEpochMilli(time).atZone(ZoneOffset.UTC).toLocalDate()
        return day.with(DayOfWeek.MONDAY).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    }

    @Synchronized fun weeklyUsage(): Map<Long, Int> {
        val start = weekStart(now())
        return state.charges.filter { it.at >= start }.groupBy { it.user }.mapValues { (_, charges) -> charges.sumOf { it.units } }
    }

    private fun used(uid: Long, start: Long = weekStart(now())) =
        state.charges.filter { it.user == uid && it.at >= start }.sumOf { it.units }

    // Serialize check-and-submit. A shared upstream ticket can have multiple local subscribers.
    @Synchronized fun request(uid: Long, name: String, kind: String, id: String, seasons: List<Int>,
        policy: HouseholdPolicy = HouseholdPolicy(), fourK: Boolean = false,
    ): DiscoveryCard {
        if (lab) require(kind == "movie" && id == "775" && seasons.isEmpty() && !fourK) { "Only the local playback test is available" }
        val key = key(kind, id)
        val card = requireNotNull(known(uid, key))
        require(seasons.size <= 100 && seasons.all { it in 1..10000 } && (kind == "show" || seasons.isEmpty()))
        val scope = seasons.distinct().sorted()
        if (pilot != null && (uid != pilot.requester || key != pilot.key || scope != pilot.scope || fourK))
            throw Forbidden("Outside the approved pilot scope")
        val permitted = when {
            kind == "movie" -> policy.movies
            scope.isEmpty() -> policy.shows
            else -> policy.seasons
        }
        if (!permitted || (fourK && (!policy.fourK || !sandbox))) throw Forbidden("Request type unavailable")
        checkTitle(policy, card)
        if (!fourK && scope.isEmpty() && key in catalog.titles) return decorate(uid, card)
        if (scope.isNotEmpty()) {
            val valid = details(uid, kind, id, policy).seasons
            require(scope.all { n -> valid.any { it.number == n && !it.owned } })
        }
        val live = AccountMovies.allowed(uid, policy, kind, fourK, scope, userCreated(uid), movieReceiptsDir)
        val existing = state.tickets.filter { it.card.key == key && it.card.fourK == fourK && active(it) &&
            (it.user == uid || (!live && !it.liveMovie)) }
        val owner = existing.firstOrNull { it.card.seasons.isEmpty() || (scope.isNotEmpty() && it.card.seasons.containsAll(scope)) }
        if (owner == null) require(existing.none { scope.isEmpty() || it.card.seasons.any(scope::contains) }) {
            "Some seasons have already been requested. Choose only the missing seasons."
        }
        if (!localTickets && owner == null && scope.isEmpty() && source.library().any { it.key == key && it.status == "available" })
            return card.copy(status = "available", playId = "")
        val previous = existing.firstOrNull { it.user == uid && it.upstream == owner?.upstream }
        val combined = if (previous?.card?.seasons?.isEmpty() == true || scope.isEmpty()) emptyList()
            else (previous?.card?.seasons.orEmpty() + scope).distinct().sorted()
        if (previous != null && combined == previous.card.seasons) return decorate(uid, card, previous)

        if (pilot != null && state.dispatch != null) throw Forbidden("Pilot already submitted")
        // One unit per movie, full series or newly subscribed season. Declines and
        // personal history resets never refund the allowance. Retrying an un-dispatched
        // revoked liveMovie ticket within the same week does not double-charge quota.
        val at = now()
        val start = weekStart(at)
        val unDispatchedRevokedRetry = scope.isEmpty() && state.tickets.any {
            it.user == uid && it.card.key == key && it.card.fourK == fourK &&
                it.liveMovie && it.created >= start &&
                status(it.upstream).status == "failed" &&
                !AccountMovies.hasReceipt(it.upstream, it.created, movieReceiptsDir)
        }
        val units = if (unDispatchedRevokedRetry) 0 else if (scope.isEmpty()) 1 else combined.size - previous?.card?.seasons.orEmpty().size
        if (units > 0 && policy.weekly >= 0 && units > policy.weekly - used(uid, start)) throw Forbidden("Weekly request limit reached")
        val upstream = when {
            owner != null -> owner.upstream
            localTickets -> minOf(0L, state.tickets.minOfOrNull { it.upstream } ?: 0L,
                state.decisions.minOfOrNull { it.id.toLong() } ?: 0L) - 1
            else -> source.submit(kind, id, scope).also { require(it > 0) }
        }
        val counts = metadata[key]?.second?.seasons.orEmpty().filter { it.number in combined }
            .associate { it.number to it.episodeCount }
        val ticket = Ticket(uid, name, upstream, card.copy(seasons = combined, status = "pending", fourK = fourK),
            previous?.created ?: at, previous?.episodeCounts.orEmpty() + counts, live)
        val nextCharges = if (units > 0) state.charges.filter { it.at >= start } + Charge(uid, at, units) else state.charges.filter { it.at >= start }
        commit(state.copy(tickets = state.tickets.filterNot { it.user == uid && it.upstream == upstream } + ticket,
            charges = nextCharges))
        statusCache.remove(upstream)
        return decorate(uid, card, ticket)
    }

    @Synchronized fun requests(uid: Long, policy: HouseholdPolicy = HouseholdPolicy()): List<DiscoveryCard> =
        state.tickets.asReversed().filter { it.user == uid && allowed(policy, it.card) && status(it.upstream).status != "withdrawn" }
            .map { decorate(uid, it.card, it) }

    private fun requireApprover(policy: HouseholdPolicy) {
        if (!policy.approve || policy.kids) throw Forbidden("Approval permission required")
    }

    @Synchronized fun review(policy: HouseholdPolicy): QueueResponse {
        requireApprover(policy)
        val tickets = state.tickets.groupBy { it.upstream }
        val decisions = state.decisions.filter { decision ->
            !policy.restricted || tickets[decision.id.toLong()]?.all { allowed(policy, it.card) } == true
        }
        return QueueResponse(queue(policy), decisions.asReversed().take(100))
    }

    private fun queue(policy: HouseholdPolicy): List<ApprovalRow> =
        state.tickets.groupBy { it.upstream }.mapNotNull { (id, group) ->
            if (pilot != null && (state.dispatch != null || group.size != 1 || group.first().let {
                    it.user != pilot.requester || it.card.key != pilot.key || it.card.seasons != pilot.scope || it.card.fourK
                })) return@mapNotNull null
            if (group.any { it.liveMovie } || (localTickets && id > 0) || group.any { !allowed(policy, it.card) } || state.decisions.any { it.id == id.toString() } ||
                status(id).status != "pending") return@mapNotNull null
            val first = group.first()
            val scopes = if (group.any { it.card.seasons.isEmpty() }) emptyList() else group.flatMap { it.card.seasons }.distinct().sorted()
            ApprovalRow(id.toString(), first.card.copy(requestId = id.toString(), status = "pending", seasons = scopes),
                group.map { it.name }.distinct(), first.created)
        }

    @Synchronized fun decide(id: String, approve: Boolean, actor: Long, policy: HouseholdPolicy, sendToSeerr: Boolean = false): DiscoveryCard {
        requireApprover(policy)
        val ticket = requireNotNull(state.tickets.firstOrNull { it.upstream.toString() == id })
        state.tickets.filter { it.upstream == ticket.upstream }.forEach { checkTitle(policy, it.card) }
        if (pilot != null && actor != pilot.reviewer) throw Forbidden("Pilot reviewer required")
        if (ticket.liveMovie) throw Forbidden("Managed by movie service")
        if (localTickets && ticket.upstream >= 0) throw Forbidden("Historical request is read only")
        require(state.decisions.none { it.id == id })
        if (lab) require(ticket.card.key == "movie:tmdb:775" && ticket.card.seasons.isEmpty() && !ticket.card.fourK)
        require(status(ticket.upstream, true).status == "pending")
        if (sendToSeerr != (pilot != null && approve)) throw Forbidden("Refresh approval mode before proceeding")
        if (pilot != null && approve) {
            val group = state.tickets.filter { it.upstream == ticket.upstream }
            if (actor != pilot.reviewer || ticket.upstream >= 0 || group.size != 1 ||
                ticket.user != pilot.requester || ticket.card.key != pilot.key ||
                ticket.card.seasons != pilot.scope || ticket.card.fourK || state.dispatch != null)
                throw Forbidden("Outside the approved pilot scope")
            val current = offlinePolicy(ticket.user) ?: throw Forbidden("Requester no longer available")
            checkTitle(current, ticket.card)
            if (current.kids || current.weekly == 0 || !when {
                    ticket.card.kind == "movie" -> current.movies
                    ticket.card.seasons.isEmpty() -> current.shows
                    else -> current.seasons
                }) throw Forbidden("Request permission changed")
            check(!available(ticket.card.key, ticket)) { "Already available" }
            val intent = Dispatch(ticket.upstream, ticket.card.key, ticket.card.seasons)
            commit(state.copy(dispatch = intent, decisions = state.decisions + RequestDecision(actor, id, true, now())))
            // Neither restart nor repeated approval may replay a POST after an ambiguous response.
            val receipt = runCatching(pilot::submit).getOrNull()
            if (receipt != null) commit(state.copy(dispatch = intent.copy(receipt = receipt)))
            statusCache.remove(ticket.upstream)
            return decorate(actor, ticket.card, ticket)
        }
        if (ticket.upstream > 0) {
            source.decide(ticket.upstream, approve)
        }
        commit(state.copy(decisions = state.decisions + RequestDecision(actor, id, approve, now())))
        statusCache.remove(ticket.upstream)
        return decorate(actor, ticket.card, ticket)
    }

    private fun episodeIds(id: String) = catalog.series[id].orEmpty().map { it.id }
    private fun released(date: String) = runCatching { !LocalDate.parse(date).isAfter(LocalDate.now()) }.getOrDefault(false)

    @Synchronized fun interest(uid: Long, patch: TitleInterest, policy: HouseholdPolicy = HouseholdPolicy()): DiscoveryCard {
        val key = key(patch.kind, patch.tmdb)
        require(patch.saved != null || patch.following != null)
        val sourceCard = requireNotNull(known(uid, key))
        checkTitle(policy, sourceCard)
        val prior = state.interests.firstOrNull { it.user == uid && it.card.key == key }
        val local = key in catalog.titles
        val follow = patch.following ?: prior?.card?.following ?: false
        val release = if (follow && !local) lookup(patch.kind, patch.tmdb).release else prior?.release.orEmpty()
        checkTitle(policy, sourceCard)
        if (local && patch.saved != null) video.profiles.saved(uid, key, PreviewSaved(patch.saved))
        val saved = !local && (patch.saved ?: prior?.card?.saved ?: false)
        val entry = sourceCard.copy(saved = saved, following = follow)
        val previous = state.interests.filterNot { it.user == uid && it.card.key == key }
        val updated = Interest(uid, entry, local, episodeIds(key), release, released(release))
        commit(state.copy(interests = if (saved || follow) previous + updated else previous))
        return decorate(uid, entry)
    }

    /** Reconcile offline subscribers too. A scan must never submit, approve or poll a request. */
    @Synchronized fun arrivals() {
        val users = (state.interests.map { it.user } + state.tickets.map { it.user }).distinct()
        for (uid in users) {
            val policy = offlinePolicy(uid) ?: continue
            reconcile(uid, localOnly = true, policy = policy)
        }
    }

    @Synchronized fun activity(uid: Long, policy: HouseholdPolicy): DiscoveryActivity {
        reconcile(uid, localOnly = false, policy = policy)
        val cards = state.interests.filter { it.user == uid && allowed(policy, it.card) }.asReversed().map { decorate(uid,it.card) }
        val alerts = state.notices.filter { it.user == uid && allowed(policy, it.event.card) }.map { it.event.copy(card = decorate(uid,it.event.card)) }
        val canReview = policy.approve && !policy.kids && (pilot == null || pilot.reviewer == uid)
        return DiscoveryActivity(canReview, cards.filter { it.saved && it.playId.isBlank() },
            alerts.map { it.card }.filter { it.playId.isNotEmpty() }.distinctBy { it.key }.take(20),
            cards.filter { it.following }, alerts, video.revision, lab,
            RequestPermissions(policy.movies, policy.shows, policy.seasons, policy.fourK && sandbox,
                canReview, policy.weekly, used(uid)), pilot != null)
    }

    private fun reconcile(uid: Long, localOnly: Boolean, policy: HouseholdPolicy) {
        val events = state.notices.filter { it.user == uid }.toMutableList()
        fun notify(text: String, card: DiscoveryCard) {
            events.add(0, Notice(uid, DiscoveryNotice(UUID.randomUUID().toString(), text, card)))
        }
        val interests = state.interests.map { sub ->
            if (sub.user != uid || !allowed(policy, sub.card)) return@map sub
            val card = sub.card
            val available = card.key in catalog.titles
            val episodes = episodeIds(card.key)
            val additions = episodes.toSet() - sub.episodes.toSet()
            val release = released(sub.release)
            if (available && !sub.available) {
                notify(card.title + " is ready to watch", card)
                if (card.saved) video.profiles.saved(uid, card.key, PreviewSaved(true))
            } else if (card.following && additions.isNotEmpty()) {
                notify(card.title + " · " + additions.size + if (additions.size == 1) " new episode" else " new episodes", card)
            } else if (card.following && release && !sub.releaseNotified && !available) {
                notify(card.title + " has reached its release date", card)
            }
            sub.copy(available = available, episodes = episodes, releaseNotified = release, card = if (available) card.copy(saved = false) else card)
        }
        val tickets = state.tickets.map { t ->
            if (t.user != uid || !allowed(policy, t.card)) return@map t
            val current = when {
                !t.card.fourK && available(t.card.key,t) -> "available"
                localOnly -> t.card.status
                else -> runCatching { status(t.upstream).status }.getOrDefault(t.card.status)
            }
            if (current != t.card.status) {
                if (current == "available" && events.none { it.event.card.key == t.card.key && it.event.text.endsWith("ready to watch") })
                    notify(t.card.title + " is ready to watch", t.card)
                if (current == "declined") notify(t.card.title + " · request declined", t.card)
                if (current == "review") notify(t.card.title + " · request needs review", t.card)
                if (current == "failed") notify(t.card.title + " · request failed", t.card)
                if (current == "approved") notify(t.card.title + " · request approved", t.card)
            }
            t.copy(card = t.card.copy(status = current))
        }
        val mine = events.take(80)
        val notices = if (mine == state.notices.filter { it.user == uid }) state.notices else state.notices.filterNot { it.user == uid } + mine
        commit(state.copy(tickets = tickets, interests = interests, notices = notices))
    }

    @Synchronized fun markRead(uid: Long, id: String, policy: HouseholdPolicy = HouseholdPolicy()): DiscoveryNotice {
        val notice = requireNotNull(state.notices.firstOrNull { it.user == uid && it.event.id == id })
        checkTitle(policy, notice.event.card)
        val updated = notice.event.copy(read = true)
        commit(state.copy(notices = state.notices.map { if (it === notice) Notice(uid, updated) else it }))
        return updated
    }
}
