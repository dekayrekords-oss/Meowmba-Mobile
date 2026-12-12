package com.example.meowmba.core.flow.watch

import android.content.ComponentName
import android.content.Context
import android.service.notification.NotificationListenerService
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.room.withTransaction
import com.example.meowmba.core.alerts.RoadAlertListener
import com.example.meowmba.core.backup.BackupPreferences
import com.example.meowmba.core.database.ImportanceLevel
import com.example.meowmba.core.database.MemoryType
import com.example.meowmba.core.database.MeowmbaDatabase
import com.example.meowmba.core.flow.FlowSettingsStore
import com.example.meowmba.core.flow.Intention
import com.example.meowmba.core.flow.PrefsLedgerStore
import com.example.meowmba.core.flow.SharedPreferencesKeyValue
import com.example.meowmba.core.flow.db.FlowEntityMapper
import com.example.meowmba.core.flow.sources.AppIntentions
import com.example.meowmba.core.flow.sources.CalendarSource
import com.example.meowmba.core.flow.sources.FlowNotificationHub
import com.example.meowmba.core.flow.sources.FlowUpdates
import com.example.meowmba.core.flow.watch.db.FlowWatchDatabase
import com.example.meowmba.core.flow.watch.db.RoomWatchStore
import com.example.meowmba.core.memory.MemoryRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.ZoneId

/**
 * Proactive Flow for the whole process. It does not need the Flow screen, an activity or the
 * view model, so it works with the UI closed:
 *
 * - Source events: [RoadAlertListener] (the notification listener Android keeps bound while
 *   access is granted) calls [onPosted] for each notification.
 * - Scheduled checks: [FlowCheckWorker] calls [runCheck] hourly and at each stored follow-up time.
 * - Opening the app only refreshes what is drawn; every entry is already saved by then.
 *
 * Evidence → [WatchEngine] decision → durable [FlowEntry] → notification under the user's
 * existing Flow limits. See docs/FLOW_WATCH.md.
 */
object FlowWatchCenter {
    const val TAG = "FlowWatch"

    /** Set by the Flow screen. An update that is already on screen needs no notification. */
    @Volatile var flowOnScreen: Boolean = false

    /** Test seam. */
    @Volatile var clock: () -> Long = System::currentTimeMillis

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** One pass over the stores at a time in this process; the database lease covers the rest. */
    private val runLock = Mutex()
    private val ingestLock = Mutex()
    @Volatile private var checking = false
    /** The follow-up time a job is already queued for, as far as this process knows. */
    @Volatile private var plannedFollowUp: Long? = -1L
    @Volatile private var built: Parts? = null

    class Parts(val store: RoomWatchStore, val engine: WatchEngine, val evidence: NotificationEvidence, val keep: KeepInMind,
        val notifier: FlowUpdateNotifier)

    data class CheckResult(val sourcesRead: Boolean, val retry: Boolean, val decisions: Int, val skipped: Boolean = false)

    fun parts(context: Context): Parts = built ?: synchronized(this) {
        built ?: run {
            val app = context.applicationContext
            val zone = ZoneId.systemDefault()
            val store = RoomWatchStore(FlowWatchDatabase.get(app))
            val kv = SharedPreferencesKeyValue(BackupPreferences.open(app, FlowSettingsStore.PREFS_NAME, Context.MODE_PRIVATE))
            val gate = FlowNotifyGate({ FlowSettingsStore(kv).load() }, PrefsLedgerStore(kv), { flowOnScreen }, zone)
            val engine = WatchEngine(store, zone, gate, interests = { interests(app) })
            Parts(store, engine, NotificationEvidence(ClaimExtractor(zone)), KeepInMind(RoomKeepStores { MeowmbaDatabase.getDatabase(app) }, store, engine), FlowUpdateNotifier(app))
                .also { p ->
                    built = p
                    scope.launch {
                        runCatching {
                            val all = store.watches()
                            activeWatches = all.filter { it.status == WatchStatus.ACTIVE }
                            pausedWatches = all.filter { it.status == WatchStatus.STOPPED && it.stoppedBy == null }
                        }
                    }
                }
        }
    }

    // ---- when things run -----------------------------------------------------------------------------

    /** Any process start (launch, boot, a service or a worker): make sure the schedule exists and catch up. */
    fun onProcessStart(context: Context) {
        runCatching {
            FlowCheckScheduler.ensurePeriodic(context)
            FlowCheckScheduler.runSoon(context, "process-start")
        }.onFailure { Log.w(TAG, "schedule failed: ${it.javaClass.simpleName}") }
    }

    // Take the mutex in callback order, including removals and reconnects. Each potentially
    // blocking lookup runs on IO so the listener never waits synchronously for Room.
    private fun enqueue(block: suspend () -> Unit) {
        scope.launch(Dispatchers.Main.immediate) {
            runCatching { ingestLock.withLock { kotlinx.coroutines.withContext(Dispatchers.IO) { block() } } }
                .onFailure { Log.w(TAG, "notification failed: ${it.javaClass.simpleName}") }
        }
    }

    fun reconcileActive(keys: Set<String>) = enqueue { FlowNotificationHub.reconcileActive(keys) }
    fun onRemoved(removed: FlowNotificationHub.Removed) = enqueue { FlowNotificationHub.post(removed) }

    fun onPosted(context: Context, posted: FlowNotificationHub.Posted) {
        val app = context.applicationContext
        if (posted.packageName == app.packageName) return
        enqueue { ingestLocked(app, posted, if (posted.seed) WatchEngine.TRIGGER_POLL else WatchEngine.TRIGGER_EVENT, live = true) }
    }

    suspend fun ingest(context: Context, posted: FlowNotificationHub.Posted, trigger: String): Outcome =
        ingestLock.withLock { ingestLocked(context, posted, trigger, live = false) }

    private suspend fun ingestLocked(context: Context, posted: FlowNotificationHub.Posted, trigger: String, live: Boolean): Outcome {
        if (FlowUpdates.isMeowPackage(posted.packageName)) {
            return Outcome(DecisionRecord(clock(), trigger, DecisionCategory.NO_ACTION, "meow-notification"))
        }
        val p = parts(context)
        val now = clock()
        val record = p.evidence.from(posted, now)
        if (live) {
            if (!p.engine.blocksPreparation(record)) {
                FlowNotificationHub.post(posted.copy(notice = record.appNotice()))
                com.example.meowmba.core.prepared.PreparedWorkCenter.consider(context, posted, record.appNotice(), now)
            } else {
                // An Android key can be reused for a different notice.
                FlowNotificationHub.activePosted().firstOrNull { it.notificationKey == posted.notificationKey }?.let {
                    FlowNotificationHub.post(FlowNotificationHub.Removed(it.packageName, it.sender, it.notificationKey, posted.at))
                }
            }
        }
        val outcome = p.engine.onEvidence(record, now, trigger, p.evidence.important(posted, record),
            announce = trigger == WatchEngine.TRIGGER_EVENT || now - posted.at < BACKLOG_MS)
        after(context, p, outcome)
        return outcome
    }

    /**
     * The scheduled check. Reads what the sources show now, then handles follow-ups that came due.
     * Bounded: one pass, no model, no network. Safe to repeat: every write is keyed.
     */
    suspend fun runCheck(context: Context, trigger: String): CheckResult = runLock.withLock {
        val app = context.applicationContext
        val p = parts(app)
        val now = clock()
        // A second process or a run that died mid-way: the lease expires on its own.
        val lease = p.store.kvGet(KEY_LEASE)?.toLongOrNull()
        if (lease != null && lease > now) return@withLock CheckResult(sourcesRead = false, retry = false, decisions = 0, skipped = true)
        p.store.kvPut(KEY_LEASE, (now + LEASE_MS).toString())
        checking = true
        var decisions = 0
        var retry = false
        var read = false
        try {
            val access = NotificationManagerCompat.getEnabledListenerPackages(app).contains(app.packageName)
            if (!access) {
                if (p.store.kvGet(KEY_LOST) == null) p.store.kvPut(KEY_LOST, now.toString())
                after(app, p, p.engine.sourceLost(FlowSourceKind.NOTIFICATION.id, FlowSourceKind.NOTIFICATION.label,
                    "Open Android Settings → Notifications → Device & app notifications and allow Meow, or use Flow → Adjust → Access.", now, trigger))
            } else {
                val active = activeNotifications(app)
                if (active == null) {
                    // Access is granted but Android has not bound the listener yet: temporary, so retry.
                    retry = true
                } else {
                    read = true
                    if (p.store.kvGet(KEY_LOST) != null) {
                        p.store.kvPut(KEY_LOST, null)
                        p.engine.sourceRecovered(FlowSourceKind.NOTIFICATION.id, now, trigger)
                    }
                    active.forEach { posted ->
                        val o = ingest(app, posted.copy(seed = true), WatchEngine.TRIGGER_POLL)
                        if (o.decision.category != DecisionCategory.NO_ACTION) decisions++
                    }
                }
            }
            pollCalendar(app, p, now).forEach { o -> after(app, p, o); if (o.decision.category != DecisionCategory.NO_ACTION) decisions++ }
            p.engine.onDue(now, trigger, checked = read).forEach { o ->
                after(app, p, o); if (o.decision.category != DecisionCategory.NO_ACTION) decisions++
            }
            // A notification decided before a crash is still owed.
            p.store.entries(50).filter { it.notify && it.notifiedAt == null && it.status == EntryStatus.NEW }.forEach { deliver(p, it) }
            repairKeepInMind(app, p)
            p.store.prune(now)
            p.store.kvPut(KEY_LAST_RUN, "$now|$trigger|read=$read|decisions=$decisions")
        } finally {
            // Re-planning the follow-up replaces the very job this may be running in, which cancels it. By now
            // the work is done, so finish the bookkeeping regardless.
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                checking = false
                p.store.kvPut(KEY_LEASE, null)
                scheduleNext(app, p)
            }
        }
        Log.i(TAG, "check trigger=$trigger read=$read decisions=$decisions retry=$retry")
        CheckResult(read, retry, decisions)
    }

    /** What the listener can see right now, or null when it is not connected. */
    private suspend fun activeNotifications(context: Context): List<FlowNotificationHub.Posted>? {
        RoadAlertListener.activeSnapshot()?.let { return it }
        runCatching { NotificationListenerService.requestRebind(ComponentName(context, RoadAlertListener::class.java)) }
        repeat(15) { delay(200); RoadAlertListener.activeSnapshot()?.let { return it } }
        return null
    }

    /** Calendar events are read only for things the user asked to be watched. */
    private suspend fun pollCalendar(context: Context, p: Parts, now: Long): List<Outcome> {
        val watched = p.store.watches().filter { it.status == WatchStatus.ACTIVE && it.origin != WatchOrigin.INFERRED && it.keywords.isNotEmpty() }
        if (watched.isEmpty()) return emptyList()
        val events = runCatching { CalendarSource(context, 7 * FollowUps.DAY).upcoming(now) }.getOrDefault(emptyList())
        return events.filter { it.startAt > now }.mapNotNull { event ->
            val words = WatchText.tokens(event.title).toSet()
            if (watched.none { w -> w.keywords.count { it in words } >= (if (w.keywords.size == 1) 1 else 2) }) null
            else ingestLock.withLock { p.engine.onEvidence(CalendarEvidence.from(event.eventId, event.title, event.startAt, now), now, WatchEngine.TRIGGER_POLL, false) }
        }
    }

    private suspend fun after(context: Context, p: Parts, outcome: Outcome) {
        val d = outcome.decision
        // Categories and ids only: never the source's words.
        if (d.category != DecisionCategory.NO_ACTION) Log.i(TAG, "decision=${d.category} reason=${d.reason} notify=${d.notify} trigger=${d.trigger}")
        outcome.entry?.takeIf { it.notify && it.notifiedAt == null }?.let { deliver(p, it) }
        // During a check the schedule is planned once, at the end.
        if (outcome.watch != null && !checking) scheduleNext(context, p)
    }

    private suspend fun deliver(p: Parts, entry: FlowEntry) {
        if (p.engine.isAppMuted(entry.appNotice())) return
        if (p.notifier.post(entry.groundedCopy())) p.store.putEntry((p.store.entry(entry.id) ?: entry).copy(notifiedAt = clock()))
    }

    /** The promise "I'll check again" becomes real work at a real time. */
    private suspend fun scheduleNext(context: Context, p: Parts) {
        val all = p.store.watches()
        val active = all.filter { it.status == WatchStatus.ACTIVE }
        activeWatches = active
        pausedWatches = all.filter { it.status == WatchStatus.STOPPED && it.stoppedBy == null }
        val next = active.mapNotNull { it.nextCheckAt }.minOrNull()
        // The same time again needs no new job; replacing it would only churn (and cancel a run in progress).
        if (next == plannedFollowUp) return
        runCatching { if (next != null) FlowCheckScheduler.followUpAt(context, next, clock()) else FlowCheckScheduler.cancelFollowUp(context) }
            .onSuccess { plannedFollowUp = next }
    }

    // ---- what Flow already knows about the user ------------------------------------------------------

    @Volatile private var interestCache: Pair<Long, List<Interest>>? = null

    /** Active goals, open Flow items and things the user explicitly asked Meow to remember. */
    private suspend fun interests(context: Context): List<Interest> {
        val now = clock()
        interestCache?.takeIf { now - it.first < 10 * FollowUps.MINUTE }?.let { return it.second }
        val db = MeowmbaDatabase.getDatabase(context)
        val list = runCatching {
            db.northStarDao().stars().map { Interest(it.title, it.title + " " + it.why) } +
                db.flowDao().openIntentions().filter { e -> AUTOMATIC_INTEREST_PREFIXES.none { e.id.startsWith(it) } }
                    .take(40).map { Interest(it.text, it.text) } +
                db.memoryDao().withTag("explicit", 40).map { Interest(it.content.take(60), it.content) }
        }.getOrDefault(emptyList())
        interestCache = now to list
        return list
    }

    fun forgetInterests() { interestCache = null }

    // ---- Keep in mind --------------------------------------------------------------------------------

    suspend fun keepInMind(context: Context, text: String, opId: String, memoryAllowed: Boolean): KeepInMind.Result {
        val p = parts(context)
        val result = p.keep.save(text, clock(), opId, memoryAllowed)
        forgetInterests()
        return result
    }

    private suspend fun repairKeepInMind(context: Context, p: Parts) {
        // Unknown pause state (storage locked): leave the operation pending instead of guessing.
        val paused = runCatching {
            com.example.meowmba.core.security.SecureStorageManager(context).getBooleanPreference("memory_paused", false)
        }.getOrNull() ?: return
        runCatching { p.keep.repair(memoryAllowed = !paused) }
    }


    // ---- what the user does ----------------------------------------------------------------------------

    fun entries(context: Context): Flow<List<FlowEntry>> =
        parts(context).store.observeEntries().map { entries -> entries.map(FlowEntry::groundedCopy) }

    suspend fun stopWatching(context: Context, watchId: String) {
        val p = parts(context)
        p.engine.stop(watchId, clock())
        scheduleNext(context.applicationContext, p)
    }

    suspend fun resumeWatching(context: Context, watchId: String): Outcome? {
        val p = parts(context)
        return p.engine.resume(watchId, clock()).also { scheduleNext(context.applicationContext, p) }
    }

    suspend fun resolved(context: Context, watchId: String) {
        val p = parts(context)
        p.engine.resolvedByUser(watchId, clock())
        scheduleNext(context.applicationContext, p)
    }

    suspend fun later(context: Context, entry: FlowEntry, forMs: Long = FollowUps.HOUR) {
        val p = parts(context)
        val now = clock()
        entry.watchId?.let { p.engine.snooze(it, now + forMs, now) }
            ?: p.store.putEntry(entry.copy(status = EntryStatus.DISMISSED, updatedAt = now))
        p.notifier.cancel(entry.id)
    }

    suspend fun dismiss(context: Context, entryId: String) {
        val p = parts(context)
        p.store.entry(entryId)?.let { p.store.putEntry(it.copy(status = EntryStatus.DISMISSED, updatedAt = clock())) }
        p.notifier.cancel(entryId)
    }

    suspend fun seen(context: Context, entryId: String) {
        val p = parts(context)
        p.store.entry(entryId)?.takeIf { it.status == EntryStatus.NEW }?.let { p.store.putEntry(it.copy(status = EntryStatus.SEEN, updatedAt = clock())) }
        p.notifier.cancel(entryId)
    }

    /** "Stop all <type> updates" / "Stop updates from <sender>", from an entry's details. */
    suspend fun muteTopic(context: Context, topic: Topic) {
        val p = parts(context)
        p.engine.muteTopic(topic, clock())
        scheduleNext(context.applicationContext, p)
    }

    suspend fun muteSender(context: Context, watch: Watch) {
        val p = parts(context)
        p.engine.muteSender(watch.entityKey, watch.entityName.ifBlank { watch.title }, clock())
        scheduleNext(context.applicationContext, p)
    }

    suspend fun muteApp(context: Context, notice: AppNotice) = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val p = parts(context)
        ingestLock.withLock {
            val now = clock()
            p.engine.muteApp(notice, now).forEach { p.notifier.cancel(it) }
            com.example.meowmba.core.prepared.PreparedWorkCenter.store(context).dismissNotice(notice.key)
            FlowNotificationHub.activePosted().filter { it.packageName == notice.packageName }.forEach {
                if (p.evidence.from(it, now).appNotice()?.key == notice.key)
                    FlowNotificationHub.post(FlowNotificationHub.Removed(it.packageName, it.sender, it.notificationKey, it.at))
            }
        }
        scheduleNext(context.applicationContext, p)
    }

    suspend fun restoreApp(context: Context, key: String) = parts(context).engine.restoreApp(key)

    suspend fun mutes(context: Context): List<Mute> = parts(context).engine.mutes()

    suspend fun unmuteAll(context: Context): Int {
        val p = parts(context)
        return p.engine.unmuteAll(clock()).also { scheduleNext(context.applicationContext, p) }
    }

    suspend fun sameThing(context: Context, watchId: String, otherId: String) { parts(context).engine.mergeInto(watchId, otherId, clock()) }
    suspend fun differentThing(context: Context, watchId: String) { parts(context).engine.markDistinct(watchId, clock()) }

    /** Active watches as of the last change, for a decision that cannot wait on the database. */
    @Volatile private var activeWatches: List<Watch> = emptyList()
    /** Paused watches (stopped directly, not muted) eligible for resume without losing context. */
    @Volatile private var pausedWatches: List<Watch> = emptyList()

    /**
     * Which watch "stop checking this" means, if any: the one the words name, or failing that
     * the one Meow most recently told the user about. Null when the phrase is not about a watch,
     * so ordinary commands ("stop watching the camera") are left to the normal chat pipeline.
     */
    fun stopTarget(text: String, now: Long = clock()): Watch? {
        if (!STOP_PHRASE.containsMatchIn(text)) return null
        val active = activeWatches
        if (active.isEmpty()) return null
        val words = WatchText.keywords(text).toSet()
        val named = active.map { w -> w to (WatchText.entityTokens(w.entityName) + w.keywords).count { it in words } }
            .filter { it.second > 0 }.maxByOrNull { it.second }?.first
        if (named != null) return named
        if (!STOP_THIS.containsMatchIn(text)) return null
        return active.filter { it.lastEntryId != null && now - it.updatedAt < FollowUps.DAY }.maxByOrNull { it.updatedAt }
    }

    /** Which paused watch "resume watching X" means, if any. */
    fun resumeTarget(text: String, now: Long = clock()): Watch? {
        if (!RESUME_PHRASE.containsMatchIn(text)) return null
        val paused = pausedWatches
        if (paused.isEmpty()) return null
        val words = WatchText.keywords(text).toSet()
        val named = paused.map { w -> w to (WatchText.entityTokens(w.entityName) + w.keywords + WatchText.keywords(w.title)).count { it in words } }
            .filter { it.second > 0 }.maxByOrNull { it.second }?.first
        if (named != null) return named
        if (!RESUME_THIS.containsMatchIn(text)) return null
        return paused.filter { now - it.updatedAt < FollowUps.DAY }.maxByOrNull { it.updatedAt }
    }

    /** One request ends the watch and its follow-ups. Returns what to say back. */
    suspend fun stopFromChat(context: Context, watch: Watch): String {
        stopWatching(context, watch.id)
        return "I'll stop checking ${watch.title}. I won't look at it again unless you ask."
    }

    /** Resumes a paused watch from Chat, restoring its saved context and follow-ups. */
    suspend fun resumeFromChat(context: Context, watch: Watch): String {
        resumeWatching(context, watch.id)
        return "Resumed watching ${watch.title}. I still have your saved context and will check for updates."
    }

    private val STOP_PHRASE = Regex("(?i)\\b(stop|pause|quit|don't|do not|no need to) (keep )?(checking|watching|tracking|monitoring|following)\\b")
    private val STOP_THIS = Regex("(?i)\\b(checking|watching|tracking|monitoring|following)( up)?( on)? (this|that|it)\\b\\W*$")
    private val RESUME_PHRASE = Regex("(?i)\\b(?:(resume|restart|unpause) (?:checking|watching|tracking|monitoring|following)|(?:start|keep) (?:checking|watching|tracking|monitoring|following) .* again|pick (?:back )?up (?:on )?)\\b")
    private val RESUME_THIS = Regex("(?i)\\b(?:checking|watching|tracking|monitoring|following)(?: up)?(?: on)? (?:this|that|it)(?: again)?\\b\\W*$")

    data class Bundle(val entry: FlowEntry?, val watch: Watch?, val related: List<FlowEntry>, val keep: KeepInMind.KeepOp? = null,
        val possibleSame: Watch? = null)

    suspend fun bundleForEntry(context: Context, entryId: String): Bundle? {
        val p = parts(context)
        val entry = p.store.entry(entryId)?.groundedCopy() ?: return null
        val watch = entry.watchId?.let { p.store.watch(it) }
        val related = watch?.let { p.store.entriesForWatch(it.id) }.orEmpty().filter { it.id != entry.id }
            .map(FlowEntry::groundedCopy)
        return Bundle(entry, watch, related, possibleSame = watch?.possibleSameAs?.let { p.store.watch(it) })
    }

    /** Proactive state attached to an existing Flow item (a "Keep in mind" save), if any. */
    suspend fun bundleForIntention(context: Context, intentionId: String, opId: String?): Bundle {
        val p = parts(context)
        val watch = opId?.let { p.store.watch("w-keep-$it") } ?: p.store.watches().firstOrNull { it.intentionId == intentionId }
        return Bundle(null, watch, watch?.let { p.store.entriesForWatch(it.id) }.orEmpty().map(FlowEntry::groundedCopy),
            opId?.let { p.keep.operation(it) })
    }

    suspend fun watches(context: Context): List<Watch> = parts(context).store.watches()

    /** Records one routine run in Flow. Never throws: a log entry must not break the routine. */
    suspend fun recordRoutineRun(context: Context, routineId: Long, name: String, said: String, ok: Boolean, next: String?) {
        runCatching {
            val store = parts(context).store
            store.insertEntryIfAbsent(RoutineRuns.entry(routineId, name, said, ok, clock(), next))
            RoutineRuns.overflow(store.entries(400)).forEach { store.putEntry(it.copy(status = EntryStatus.DISMISSED)) }
        }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
    }

    /** Entries to draw in the feed: not dismissed, and not from a matter the user asked to see later. */
    fun visible(entries: List<FlowEntry>, watches: List<Watch>, now: Long): List<FlowEntry> {
        val byId = watches.associateBy { it.id }
        return entries.filter { e ->
            if (e.status == EntryStatus.DISMISSED) return@filter false
            val w = e.watchId?.let(byId::get) ?: return@filter true
            if (w.status == WatchStatus.STOPPED) return@filter false
            val snoozed = w.snoozedUntil
            // Something more urgent than what was snoozed still shows.
            snoozed == null || snoozed <= now || (w.snoozedUrgency != null && e.urgency.ordinal > w.snoozedUrgency.ordinal)
        }
            // The latest word on a matter replaces the entries it superseded.
            .let { list -> val replaced = list.mapNotNull { it.supersedesId }.toSet(); list.filter { it.id !in replaced } }
            // One row per matter: its newest entry. The earlier ones are a tap away, under "Earlier and related".
            .let { list ->
                val newest = list.filter { it.watchId != null }.groupBy { it.watchId }.mapValues { (_, es) -> es.maxByOrNull { it.createdAt }?.id }
                list.filter { it.watchId == null || newest[it.watchId] == it.id }
            }
            .sortedWith(compareByDescending<FlowEntry> { it.urgency.ordinal }.thenByDescending { it.createdAt })
    }

    private val AUTOMATIC_INTEREST_PREFIXES = listOf(AppIntentions.SETUP, AppIntentions.MESSAGE, "pkg-")
    private const val KEY_LEASE = "run.lease"
    private const val KEY_LAST_RUN = "run.last"
    private const val KEY_LOST = "source.notification.lostAt"
    private const val LEASE_MS = 2 * 60_000L
    /** Older than this when first seen by a sweep: it goes into Flow without a second alert. */
    private const val BACKLOG_MS = 30 * 60_000L
}

/**
 * Both records of a "Keep in mind" save sit in the main database (`flow_intentions` and
 * `memories`), so one Room transaction covers them: either both rows exist or neither does.
 */
internal class RoomKeepStores(private val database: () -> MeowmbaDatabase) : KeepInMind.KeepStores {
    private val db get() = database()
    override suspend fun <T> atomically(block: suspend () -> T): T = db.withTransaction { block() }
    override suspend fun findIntention(id: String): Intention? = db.flowDao().findIntention(id)?.let(FlowEntityMapper::fromEntity)
    override suspend fun putIntention(intention: Intention) = db.flowDao().upsert(FlowEntityMapper.toEntity(intention, System.currentTimeMillis()))
    override suspend fun memoryForOp(opId: String): Long? = db.memoryDao().idForTag(KeepInMind.memoryTag(opId))
    override suspend fun putMemory(text: String, opId: String, intentionId: String): Long =
        MemoryRepository(db.messageDao(), db.memoryDao()).addMemory(content = text, type = MemoryType.SEMANTIC,
            importance = ImportanceLevel.HIGH, tags = listOf("explicit", "keep", KeepInMind.memoryTag(opId), KeepInMind.flowTag(intentionId)))
}
