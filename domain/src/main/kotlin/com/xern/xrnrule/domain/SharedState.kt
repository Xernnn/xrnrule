package com.xern.xrnrule.domain

import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * The part of a [World] every device shares through the sync server (contract §2.4): what is
 * configured, earned, open, locked down or paused, and how much of today's limits is used.
 *
 * Only wall-clock times cross devices. [of] zeroes every monotonic stamp and
 * [BlockEvent.SharedStateMerged] anchors them again on arrival, as a cold start does (I8).
 * Not shared here: habits and their entries (the habit server carries them, §2.5), a habit item's
 * `done` (each device works it out from its entries, I36), HABIT timer progress, the foreground,
 * the applied shield, an override waiting out its delay, the focus timer (I37), how long a
 * loosening from elsewhere has waited here (I57).
 */
@Serializable
data class SharedState(
    /** Block configs by id, in display order; `state` is always ARMED here and derived on arrival. */
    val blocks: Map<String, Block> = emptyMap(),
    /** Every checklist item by id; linked items never carry `done` (I27). */
    val items: Map<String, ChecklistItem> = emptyMap(),
    val credits: Map<String, EarnedCredit> = emptyMap(),
    val sessions: Map<String, UnlockSession> = emptyMap(),
    val lockdowns: Map<String, Lockdown> = emptyMap(),
    val pause: Pause? = null,
    val lastPauseEpochDay: Long? = null,
    val settings: Settings = Settings(),
    /** The local day [unlockLog] belongs to (I28). */
    val unlockEpochDay: Long = 0,
    val unlockLog: Map<String, Long> = emptyMap(),
    /** I9: the unlocks begun the day before, by the same keys; each device drops the older ones itself. */
    val eveningLog: Map<String, Long> = emptyMap(),
    /** ALLOWANCE use, block id -> device id -> that device's use today and its run in a row (I19, I32). */
    val allowance: Map<String, Map<String, AllowanceUse>> = emptyMap(),
    /** Minutes bought past blocks (I34). */
    val overrides: Map<String, OverrideGrant> = emptyMap(),
    /**
     * I33: those bought past per-device blocks, by block and device. Apart from [overrides], from
     * which an older xrnrule would throw them out: it doesn't read this one.
     */
    val deviceOverrides: Map<String, OverrideGrant> = emptyMap(),
    /** The local day [overrideLog] belongs to (I34). */
    val overrideEpochDay: Long = 0,
    val overrideLog: Map<String, Long> = emptyMap(),
    /** I40: emergency unlocks, every one ever. */
    val emergencyLog: Map<String, Long> = emptyMap(),
    /** I54: the time zone each device set itself, by device id; only the phone has one. */
    val zones: Map<String, DeviceZone> = emptyMap(),
    /** I62: when blocks were made easier in the last week. */
    val loosenLog: Map<String, Long> = emptyMap(),
    /** I65: what yesterday left of the limits that carry over, by block. */
    val carry: Map<String, CarryOver> = emptyMap(),
    /** I74: minutes saved for a weekend, "blockId@wall" -> ms, and what weekend unlocks took of them. */
    val bank: Map<String, Long> = emptyMap(),
    val bankUsed: Map<String, Long> = emptyMap(),
    /** I76: focus events and nights, by "kind:id". */
    val outside: Map<String, OutsideHours> = emptyMap(),
    /** Part of [allowance], set apart on the server only ([forServer]); empty on a device. */
    val moreUse: Map<String, Map<String, AllowanceUse>> = emptyMap(),
    /** Part of [lockdowns], set apart on the server only ([forServer]); empty on a device. */
    val holds: Map<String, Lockdown> = emptyMap(),
) {
    /**
     * This state as the server keeps it (§2.4): what an xrnrule before 0.12 throws out of [allowance]
     * and [lockdowns] goes in fields of its own, which such a device doesn't read. It counts no use
     * of a block with nothing but caps (I64) or a wind-down (I66), and knows no hold on a block that
     * isn't a LOCKDOWN one (I69): found in the old fields, it would take them out and a newer device
     * put them back, the two writing to each other for as long as both run.
     */
    private fun forServer(): SharedState {
        val (counted, more) = allowance.entries.partition { (id, _) -> blocks[id]?.let { !it.countsUse || it.hasOwnLimit } ?: true }
        val (locked, held) = lockdowns.entries.partition { (id, _) -> blocks[id]?.let { it.mode == BlockMode.LOCKDOWN } ?: true }
        return copy(
            allowance = counted.associate { it.toPair() },
            lockdowns = locked.associate { it.toPair() },
            moreUse = more.associate { it.toPair() },
            holds = held.associate { it.toPair() },
        )
    }

    /** [forServer] undone: how a device has it. A block in both (an older device gave it a limit) keeps each device's newer use. */
    private fun together(): SharedState {
        if (moreUse.isEmpty() && holds.isEmpty()) return this
        val newer = newerUse(Long.MAX_VALUE)
        return copy(
            allowance = allowance + moreUse.mapValues { (id, uses) ->
                val others = allowance[id].orEmpty()
                (others.keys + uses.keys).associateWith { listOfNotNull(others[it], uses[it]).maxWith(newer) }
            },
            lockdowns = lockdowns + holds.mapValues { (id, l) -> listOfNotNull(lockdowns[id], l).maxBy { it.startedAtWall + it.durationMs } },
            moreUse = emptyMap(),
            holds = emptyMap(),
        )
    }

    /**
     * This state without what moves while something is in use (ALLOWANCE use, I19; a self-paced
     * unlock's use, I41): a change to that alone isn't worth a sync round of its own.
     */
    fun withoutUse(): SharedState =
        copy(allowance = emptyMap(), sessions = sessions.mapValues { it.value.copy(usedMs = emptyMap()) })

    /** [BlockEdits.sane] for every block, and no credit or unlock of negative length: what the merge works on. */
    fun sane(): SharedState = copy(
        blocks = blocks.mapValues { BlockEdits.sane(it.value) },
        credits = credits.mapValues { (_, c) -> c.copy(amountMs = c.amountMs.coerceAtLeast(0)) },
        sessions = sessions.mapValues { (_, s) -> s.copy(durationMs = s.durationMs.coerceAtLeast(0)) },
    )

    companion object {

        /**
         * Which of two reports of one device's use of a block wins (§2.4): the later day, more use,
         * the later count. A day that hasn't begun by [nowWall] is from a clock that ran ahead (a
         * laptop booted from another system before NTP): it loses to any day that has, or it would
         * win every round until that day came, and the use counted today would never count.
         */
        fun newerUse(nowWall: Long): Comparator<AllowanceUse> =
            compareBy<AllowanceUse> { it.dayStartWall <= nowWall }
                .thenBy { it.dayStartWall }.thenBy { it.ms }.thenBy { it.opens }
                // I64, I66: these too only grow in a day, and go on past a limit that stops the rest.
                .thenBy { it.targets.values.sum() }.thenBy { it.windStartWall }.thenBy { it.windMs }
                .thenBy { it.finishedAtWall } // I72: set once a day, never back
                .thenBy { it.atWall }
                // What's left is no newer either way, but every device has to take the same one, or they write in turn for good.
                .thenBy { it.targets.toSortedMap().toString() }

        /** This device's own report of its use of [block]'s limit, with progress [p] (I19, I32, I44). */
        fun ownUse(world: World, block: Block, p: HabitProgress): AllowanceUse {
            val run = world.runs[p.blockId]
            return AllowanceUse(
                p.windowStart, p.limitUsed(block), run, run?.lastActiveWall ?: 0, p.opens,
                targets = p.targetMs.filterValues { it > 0 }, windStartWall = p.windStartWall, windMs = p.windMs,
                finishedAtWall = p.finishedAtWall,
            )
        }

        /** This device's view of the shared state. */
        fun of(world: World): SharedState {
            // Only of blocks there are, with a limit: a deleted block's reports would otherwise go back
            // and forth, each device keeping the other's and dropping its own (§2.4).
            val limited = world.blocks.filter { it.countsUse }.mapTo(HashSet()) { it.id }
            val allowance = world.otherAllowance.filterKeys { it in limited }.mapValues { it.value.toMutableMap() }.toMutableMap()
            if (world.deviceId.isNotEmpty()) {
                for (block in world.blocks) {
                    if (!block.countsUse) continue
                    val p = world.progress[block.id] ?: continue
                    // Even unused (§2.4): the merge never drops a device's entry, so only this
                    // device's newer day can replace an older copy of its use kept elsewhere.
                    allowance.getOrPut(block.id) { mutableMapOf() }[world.deviceId] = ownUse(world, block, p)
                }
            }
            return SharedState(
                blocks = world.blocks.associate { it.id to it.copy(state = BlockState.ARMED) },
                items = world.checklist.values.flatten().associate { item ->
                    item.id to when {
                        item.derived -> item.copy(done = false, doneAtMonotonic = null)
                        else -> item.copy(doneAtMonotonic = null)
                    }
                },
                // I55: what this phone holds goes on as it came, so it never deletes another device's real unlock.
                credits = (world.heldCredits + world.credits).mapValues { it.value.copy(earnedAtMonotonic = 0) },
                sessions = (world.heldSessions.mapValues { it.value.session } + world.sessions)
                    .mapValues { it.value.copy(startedAtMonotonic = 0, markMonotonic = null) },
                lockdowns = world.lockdowns.mapValues { it.value.copy(startedAtMonotonic = 0) },
                pause = world.pause?.copy(startedAtMonotonic = 0),
                lastPauseEpochDay = world.lastPauseEpochDay,
                settings = world.sharedSettings, // I57: a loosening waiting here goes on as it came
                unlockEpochDay = world.dailyUsageEpochDay,
                unlockLog = world.unlockLog,
                eveningLog = world.eveningLog,
                allowance = allowance,
                overrides = world.overrides.mapValues { it.value.copy(startedAtMonotonic = 0) },
                deviceOverrides = world.deviceOverrides.mapValues { it.value.copy(startedAtMonotonic = 0) },
                overrideEpochDay = world.overrideEpochDay,
                overrideLog = world.overrideLog,
                emergencyLog = world.emergencyLog,
                loosenLog = world.loosenLog,
                carry = world.carry.filterKeys { id -> world.block(id)?.carriesOver == true },
                zones = world.otherZones + listOfNotNull(world.ownZone?.takeIf { world.deviceId.isNotEmpty() }?.let { world.deviceId to it }),
                bank = world.bank,
                bankUsed = world.bankUsed,
                outside = world.outside,
            )
        }

        /**
         * I26: a three-way merge of [local] and [remote] against [base], the state both last
         * agreed on (null the first time: nothing can have been deleted yet). A key only one
         * side changed takes that side, deletion included; the table in contract §2.4 settles
         * keys both changed.
         */
        /**
         * I45: the base to merge against. A server whose version is behind the one [base] was
         * agreed at lost its state or came back from a backup: what's missing there wasn't deleted
         * by anyone, so the merge runs without a base and this device fills the server again.
         */
        fun baseFor(base: SharedState?, baseEtag: String?, remoteEtag: String): SharedState? {
            val agreed = baseEtag?.let(::versionOf)
            val now = versionOf(remoteEtag)
            return base.takeUnless { agreed != null && now != null && now < agreed }
        }

        /** I34: of two changes to one block's bought minutes, those that last longer. */
        private fun laterEnd(l: OverrideGrant?, r: OverrideGrant?): OverrideGrant? =
            listOfNotNull(l, r).maxByOrNull { it.startedAtWall + it.durationMs }

        private fun versionOf(etag: String): Long? = etag.filter(Char::isDigit).toLongOrNull()

        /** How devices write the shared state: every field, and fields they don't know left out on reading. */
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        /**
         * The server's copy ([text]) as this device reads it (§2.4). A device on an older xrnrule
         * writes back only the fields it knows, so a field missing from one of the copy's records
         * (a block, an item, the settings, a device's use...) was left out by a writer that didn't
         * know it and so changed nothing there: it is taken from [base], the state this device last
         * agreed on, or from [local] where the base hasn't that record. Read as its default, it
         * would come out of the merge as a change: a lock gone, a limit's opens back to none. A
         * record stamped with when it began (a session, a credit, a day's use) is another record
         * once the stamp differs, so it takes nothing from the old one. An entry missing from a map
         * (a block, a credit) is a deletion as ever.
         */
        fun fromServer(text: String, base: SharedState?, local: SharedState, json: Json = this.json): SharedState {
            val descriptor = serializer().descriptor
            val filled = keepUnsent(
                json.parseToJsonElement(text),
                descriptor,
                base?.let { json.encodeToJsonElement(serializer(), it.forServer()) },
                json.encodeToJsonElement(serializer(), local.forServer()),
            )
            return json.decodeFromJsonElement(serializer(), filled).together()
        }

        /** The server's copy ([text]) as it is, with what an older device left out of it missing: what a round compares its own with. */
        fun asSent(text: String, json: Json = this.json): SharedState = json.decodeFromString(serializer(), text).together()

        /** [state] as it's written to the server. */
        fun toServer(state: SharedState, json: Json = this.json): String = json.encodeToString(serializer(), state.forServer())

        /** What a record began at: one that differs there is another record (another unlock, another day). */
        private val STAMPS = listOf("startedAtWall", "earnedAtWall", "dayStartWall", "setAtWall")

        private fun keepUnsent(sent: JsonElement, descriptor: SerialDescriptor, base: JsonElement?, local: JsonElement?): JsonElement {
            val obj = sent as? JsonObject ?: return sent
            fun same(other: JsonElement?) = (other as? JsonObject)?.takeIf { o -> STAMPS.all { obj[it] == o[it] } }
            val baseObj = same(base)
            val localObj = same(local)
            return when (descriptor.kind) {
                StructureKind.CLASS -> JsonObject(
                    LinkedHashMap(obj).apply {
                        for (i in 0 until descriptor.elementsCount) {
                            val name = descriptor.getElementName(i)
                            val value = obj[name]
                            if (value == null) {
                                (baseObj?.get(name) ?: localObj?.get(name))?.let { put(name, it) }
                            } else {
                                put(name, keepUnsent(value, descriptor.getElementDescriptor(i), baseObj?.get(name), localObj?.get(name)))
                            }
                        }
                    },
                )
                StructureKind.MAP -> {
                    val entry = descriptor.getElementDescriptor(1)
                    JsonObject(obj.mapValues { (key, value) -> keepUnsent(value, entry, baseObj?.get(key), localObj?.get(key)) })
                }
                else -> sent
            }
        }

        /**
         * [nowWall]: this device's clock, which says what day it is for the use reports ([newerUse]) and whether a lock holds (I39).
         * [here]: which device this is. Only the phone loosens a HARDCORE block or raises the daily
         * unlock limit (§2.3), so such a change from the other side ([withoutPhoneOnlyChanges]) is refused.
         */
        fun merge(base: SharedState?, local: SharedState, remote: SharedState, nowWall: Long, here: DeviceKind? = null): SharedState {
            // Numbers below zero no form makes are read as what they mean first (§2.3), so a lock
            // judges them as such; and a stamp from the future as no later than just ahead (I39).
            val latest = nowWall + Defaults.FUTURE_STAMP_MS
            val b = (base ?: SharedState()).sane().stampedNoLaterThan(latest)
            var sentHere = local.sane().stampedNoLaterThan(latest)
            var sentThere = remote.sane().stampedNoLaterThan(latest)
            val emergencies = sentHere.emergencyLog + sentThere.emergencyLog
            val refused = if (here == DeviceKind.LAPTOP) refusedByPhone(b, sentThere, nowWall) else emptySet()
            // What the laptop made that opens a block the phone holds: before [strictestOf] puts the
            // two sides' rules together, or it would pass as the phone's own.
            fun SharedState.held() = blocks.values.filter { firm(it, nowWall) }.mapTo(mutableSetOf()) { it.id }
            when (here) {
                DeviceKind.PHONE -> sentThere = withoutOpenings(sentThere, b, b.held(), b)
                DeviceKind.LAPTOP -> sentHere = withoutOpenings(sentHere, b, sentThere.held(), sentThere)
                null -> Unit
            }
            for (id in (sentHere.blocks.keys intersect sentThere.blocks.keys) - refused) {
                val lock = keptLock(id, laterLock(sentThere.blocks.getValue(id).lock, sentHere.blocks.getValue(id).lock), b, sentHere, sentThere, emergencies, nowWall)
                if (lock == null || nowWall >= lock.untilWall) continue
                strictestOf(id, sentHere, sentThere)?.let { one ->
                    fun SharedState.with(): SharedState = blocks.getValue(id).let { own ->
                        copy(blocks = blocks + (id to one.copy(lock = own.lock, checklistEditedAtWall = own.checklistEditedAtWall)))
                    }
                    sentHere = sentHere.with()
                    sentThere = sentThere.with()
                }
                itemsOfBoth(id, sentHere, sentThere)?.let { (here, there, at) ->
                    fun SharedState.with(items: List<ChecklistItem>): SharedState = copy(
                        blocks = blocks + (id to blocks.getValue(id).copy(checklistEditedAtWall = at)),
                        items = this.items.filterValues { it.blockId != id } + items.associateBy { it.id },
                    )
                    sentHere = sentHere.with(here)
                    sentThere = sentThere.with(there)
                }
            }
            // A change a lock refuses never happened (I39): the merge goes on without it. First what
            // either side changed while the lock both knew of held, as nothing that side's own
            // check lets through can do that (the laptop's world.json and the server's copy can
            // be written by hand); then what one side changed unaware of a lock the other set.
            var l = withoutLockedChanges(sentHere, b, emergencies, nowWall)
            var r = withoutLockedChanges(sentThere, b, emergencies, nowWall, refused, openings = here != DeviceKind.LAPTOP)
            // What only the phone may do, it alone does: on the phone what came from elsewhere is
            // checked, on the laptop what is in its own world.json (its page never does it).
            when (here) {
                DeviceKind.PHONE -> r = withoutPhoneOnlyChanges(r, b, l, nowWall)
                DeviceKind.LAPTOP -> l = withoutPhoneOnlyChanges(l, b, r, nowWall)
                null -> Unit
            }
            for (id in l.blocks.keys intersect r.blocks.keys) {
                val lock = keptLock(id, laterLock(l.blocks.getValue(id).lock, r.blocks.getValue(id).lock), b, l, r, emergencies, nowWall)
                if (checklistRefused(id, b, made = l, lock)) {
                    l = withoutChecklistChange(l, b, id)
                } else if (checklistRefused(id, b, made = r, lock)) {
                    r = withoutChecklistChange(r, b, id)
                }
            }
            return mergeStates(b, l, r, nowWall, emergencies)
        }

        /**
         * I39: block [id], which a lock holds, as both sides have to have it when each side's is
         * looser than the other's in some way (edits made out of touch, and then the lock, or its
         * hours coming round, I60): the stricter of both in every rule ([BlockEdits.strictest]).
         * Either one whole is a loosening the other side refuses, and each pushed its own back at
         * the other until the lock ended. Null when they agree, or one is simply the stricter.
         */
        private fun strictestOf(id: String, here: SharedState, there: SharedState): Block? {
            val l = here.blocks.getValue(id).copy(lock = null)
            val r = there.blocks.getValue(id).copy(lock = null)
            if (!BlockEdits.loosens(l, r) || !BlockEdits.loosens(r, l)) return null
            // In one order on every device, so each makes the same block.
            val (later, earlier) = listOf(l, r).sortedWith(compareByDescending<Block> { it.editedAtWall }.thenBy { json.encodeToString(Block.serializer(), it) })
            return BlockEdits.strictest(later, earlier)
        }

        /**
         * As [strictestOf], for block [id]'s checklist: the items of both, each side's with its own
         * ticks, and when the later of the two was changed. Null when one is simply the stricter, or
         * both together would be looser than either.
         */
        private fun itemsOfBoth(id: String, here: SharedState, there: SharedState): Triple<List<ChecklistItem>, List<ChecklistItem>, Long>? {
            val l = here.itemsOf(id)
            val r = there.itemsOf(id)
            if (!itemsLoosen(l, r) || !itemsLoosen(r, l)) return null
            val laterHere = compareValuesBy(
                here to l, there to r,
                { it.first.blocks.getValue(id).checklistEditedAtWall },
                { (_, items) -> items.sortedBy { it.id }.joinToString { "${it.id} ${it.order} ${it.text}" } },
            ) >= 0
            val (later, earlier) = if (laterHere) l to r else r to l
            val known = later.mapTo(mutableSetOf()) { it.id }
            val all = (later.sortedWith(compareBy({ it.order }, { it.id })) + earlier.filter { it.id !in known }.sortedWith(compareBy({ it.order }, { it.id })))
                .mapIndexed { i, item -> item.copy(order = i) }
            if (itemsLoosen(l, all) || itemsLoosen(r, all)) return null
            fun ticked(own: List<ChecklistItem>): List<ChecklistItem> {
                val mine = own.associateBy { it.id }
                return all.map { item ->
                    mine[item.id]?.let { item.copy(done = it.done, doneAtMonotonic = it.doneAtMonotonic, spentEpochDay = it.spentEpochDay, spentAmount = it.spentAmount) } ?: item
                }
            }
            return Triple(ticked(l), ticked(r), maxOf(here.blocks.getValue(id).checklistEditedAtWall, there.blocks.getValue(id).checklistEditedAtWall))
        }

        /** I39: this state with no block, checklist or lock stamped later than [latest]; later ones are read as [latest]. */
        private fun SharedState.stampedNoLaterThan(latest: Long): SharedState = copy(
            blocks = blocks.mapValues { (_, block) ->
                block.copy(
                    editedAtWall = block.editedAtWall.coerceAtMost(latest),
                    checklistEditedAtWall = block.checklistEditedAtWall.coerceAtMost(latest),
                    lock = block.lock?.let { it.copy(setAtWall = it.setAtWall.coerceAtMost(latest)) },
                )
            },
        )

        /**
         * [side] without what it changed since [base], against the lock in [base] (one both sides
         * knew of) that holds at [nowWall] (I39): a block loosened ([BlockEdits.loosens], the lock
         * aside, which [keptLock] judges) or deleted is back as in [base], with this side's lock and
         * checklist stamp; a checklist loosened ([itemsLoosen]) is back as in [base], its ticks and
         * spending kept. Unless this side ended that lock with an emergency unlock (I40): what
         * followed went through its guard. But for what the phone [refused], and without [openings]
         * what opens a locked one ([withoutOpenings]).
         */
        private fun withoutLockedChanges(
            side: SharedState, base: SharedState, emergencies: Map<String, Long>, nowWall: Long,
            refused: Set<String> = emptySet(), openings: Boolean = true,
        ): SharedState {
            val holding = base.blocks.filter { (id, was) ->
                val held = was.lock?.takeIf { BlockEdits.locked(was, nowWall) } ?: return@filter false
                val ended = side.blocks[id]?.lock?.let { it.setAtWall >= held.setAtWall && emergency(id, it, emergencies) } == true
                !ended
            }.keys
            return withoutLooseningOf(side, base, holding, refused, openings)
        }

        /**
         * §2.3: [side] without what only the phone does, from a side that isn't the phone: a block
         * HARDCORE in [base] loosened, deleted, its checklist loosened, or opened by another block
         * (I6), all of which the phone asks its password for and the laptop's page sends to the
         * phone; and a higher daily unlock limit (I9), which only the phone sets. A lockdown that
         * isn't running and a block that only watches (I63) are free to change, there as on the
         * phone, unless the [other] side has it block again meanwhile. The laptop's world.json and
         * the server's copy can be written by hand; the phone's data can't.
         */
        private fun withoutPhoneOnlyChanges(side: SharedState, base: SharedState, other: SharedState, nowWall: Long): SharedState {
            fun running(id: String) = listOfNotNull(base.lockdowns[id], side.lockdowns[id]).any { it.startedAtWall + it.durationMs > nowWall }
            val hardcore = base.blocks.filter { (id, was) ->
                was.enforcementTier == EnforcementTier.HARDCORE && (was.watchSinceWall == 0L || other.blocks[id]?.watchSinceWall == 0L) &&
                    (was.mode != BlockMode.LOCKDOWN || running(id))
            }.keys
            val out = withoutLooseningOf(side, base, hardcore)
            val cap = base.settings.dailyCapMs
            return if (out.settings.dailyCapMs > cap) out.copy(settings = out.settings.copy(dailyCapMs = cap)) else out
        }

        /**
         * [side] without what it changed since [base] to make one of [held] easier: a block
         * loosened ([BlockEdits.loosens], the lock aside, which [keptLock] judges) or deleted is
         * back as in [base], with this side's lock and checklist stamp; a checklist loosened
         * ([itemsLoosen]) is back as in [base], its ticks and spending kept; and a block that
         * opens one of them ([withoutOpenings]) is refused.
         */
        private fun withoutLooseningOf(
            side: SharedState, base: SharedState, held: Set<String>,
            refused: Set<String> = emptySet(), openings: Boolean = true,
        ): SharedState {
            var out = side
            for (id in held - refused) {
                val was = base.blocks.getValue(id)
                val now = side.blocks[id]
                if (now == null || BlockEdits.loosens(was, now.copy(lock = was.lock))) {
                    val back = was.copy(lock = now?.lock ?: was.lock, checklistEditedAtWall = now?.checklistEditedAtWall ?: was.checklistEditedAtWall)
                    out = out.copy(blocks = out.blocks + (id to back))
                }
                if (itemsLoosen(base.itemsOf(id), out.itemsOf(id))) out = withoutChecklistChange(out, base, id)
            }
            return if (openings) withoutOpenings(out, base, held, base) else out
        }

        /**
         * I6, I39: [side] without a HABIT block it made, or changed, so that its unlock opens one of
         * [locked] (blocks locked in [base] that still hold): any UNLOCKED HABIT block opens its
         * targets for every HABIT block on them, so such a block is a way past the locked one. A new
         * one is gone, with its checklist; a changed one is back as in [base], with this side's lock
         * and, unless it was loosened too, this side's checklist. Both forms refuse such a save
         * ([BlockEdits.opens]); only a copy written by hand (the laptop's world.json, the server's
         * copy) can hold one.
         * [agreed]: where those blocks are read from.
         *
         * Or a device made it out of touch, before it heard of the lock. Then the phone decides, so
         * that the two don't undo each other until the lock ends: the laptop takes what the phone
         * sends, drops what the phone would refuse from itself, and where the phone did refuse one,
         * takes its word for it ([refusedByPhone]).
         */
        private fun withoutOpenings(side: SharedState, base: SharedState, locked: Set<String>, agreed: SharedState): SharedState {
            if (locked.isEmpty()) return side
            val others = World(blocks = agreed.blocks.values.toList())
            var out = side
            for ((id, now) in side.blocks) {
                val was = base.blocks[id]
                val itemsLoosened = was != null && itemsLoosen(base.itemsOf(id), side.itemsOf(id))
                val loosened = was != null && (itemsLoosened || BlockEdits.loosens(was, now.copy(lock = was.lock)))
                if (BlockEdits.opens(others, was, now, loosened).none { it.id in locked }) continue
                out = if (was == null) {
                    out.copy(blocks = out.blocks - id, items = out.items.filterValues { it.blockId != id })
                } else {
                    val back = out.copy(blocks = out.blocks + (id to was.copy(lock = now.lock, checklistEditedAtWall = now.checklistEditedAtWall)))
                    if (itemsLoosened) withoutChecklistChange(back, base, id) else back
                }
            }
            return out
        }

        /** Whether the phone keeps [block] from being made easier by the laptop: HARDCORE and not just watching (I63), or locked (I39). */
        private fun firm(block: Block, nowWall: Long): Boolean =
            BlockEdits.locked(block, nowWall) || (block.enforcementTier == EnforcementTier.HARDCORE && block.watchSinceWall == 0L)

        /**
         * The blocks of [base], as the laptop last sent them, that [remote] has otherwise, or not at
         * all, because the phone refused them: each opens one it holds ([withoutOpenings]). The
         * laptop lets them go even where they are locked. One taken off the server's copy by hand
         * comes back with the phone.
         */
        private fun refusedByPhone(base: SharedState, remote: SharedState, nowWall: Long): Set<String> {
            val there = World(blocks = remote.blocks.values.toList())
            return base.blocks.filter { (id, sent) ->
                val theirs = remote.blocks[id]
                val eased = theirs != null && (BlockEdits.loosens(theirs, sent.copy(lock = theirs.lock)) || itemsLoosen(remote.itemsOf(id), base.itemsOf(id)))
                BlockEdits.opens(there, theirs, sent, eased).any { firm(it, nowWall) }
            }.keys
        }

        /**
         * I40: whether [lock] is an emergency unlock of block [id]: ended as it was set, and logged
         * among the first [Defaults.EMERGENCY_UNLOCKS] in [emergencies] (by when, then by key).
         * An entry written into the log by hand is no sixth one.
         */
        private fun emergency(id: String, lock: BlockLock, emergencies: Map<String, Long>): Boolean =
            lock.untilWall == lock.setAtWall &&
                emergencies.entries.sortedWith(compareBy<Map.Entry<String, Long>> { it.value }.thenBy { it.key })
                    .take(Defaults.EMERGENCY_UNLOCKS).any { it.key == "$id@${lock.setAtWall}" }

        /**
         * I39: block [id]'s lock after the merge: [chosen] (by the table, §2.4), unless it ends before
         * the longest lock holding at [nowWall] in [base], [local] or [remote] and isn't an emergency
         * unlock set after that one (I40). Then that one stands: a lock made up as "set later" ends none.
         */
        private fun keptLock(
            id: String,
            chosen: BlockLock?,
            base: SharedState,
            local: SharedState,
            remote: SharedState,
            emergencies: Map<String, Long>,
            nowWall: Long,
        ): BlockLock? {
            val held = listOfNotNull(base.blocks[id]?.lock, local.blocks[id]?.lock, remote.blocks[id]?.lock)
                .filter { nowWall < it.untilWall }
                .maxByOrNull { it.untilWall } ?: return chosen
            return when {
                chosen != null && chosen.untilWall >= held.untilWall -> chosen
                chosen != null && chosen.setAtWall >= held.setAtWall && emergency(id, chosen, emergencies) -> chosen
                else -> held
            }
        }

        /**
         * Whether [made]'s change to block [id]'s checklist since [base] gives way (I39): made while
         * [lock] (the block's after the merge, [keptLock]) held, from the other side, whose device
         * hadn't heard of it (offline), and making the checklist easier ([itemsLoosen]: an item
         * gone, a habit item's day or a tag changed). Its device would have refused it, had it known.
         * An item carries no time of its own, and a removed one leaves nothing, so the block's
         * [Block.checklistEditedAtWall] says when it was made.
         */
        private fun checklistRefused(id: String, base: SharedState, made: SharedState, lock: BlockLock?): Boolean {
            val was = base.blocks[id] ?: return false
            val mine = made.blocks.getValue(id)
            val at = mine.checklistEditedAtWall
            if (at == was.checklistEditedAtWall) return false
            if (lock == null) return false
            val unheardOf = lock != mine.lock && lock.setAtWall <= at && at < lock.untilWall
            return unheardOf && itemsLoosen(base.itemsOf(id), made.itemsOf(id))
        }

        /**
         * [state] with block [id]'s checklist set up as in [base] again, stamp included: what that
         * side ticked or spent on the items still there stands, while items it added or removed
         * are back as they were.
         */
        private fun withoutChecklistChange(state: SharedState, base: SharedState, id: String): SharedState {
            val mine = state.items.filterValues { it.blockId == id }
            val asWas = base.items.filterValues { it.blockId == id }.mapValues { (itemId, was) ->
                mine[itemId]?.let { now ->
                    was.copy(done = now.done, doneAtMonotonic = now.doneAtMonotonic, spentEpochDay = now.spentEpochDay, spentAmount = now.spentAmount)
                } ?: was
            }
            val stamp = base.blocks.getValue(id).checklistEditedAtWall
            return state.copy(
                blocks = state.blocks.mapValues { (blockId, block) -> if (blockId == id) block.copy(checklistEditedAtWall = stamp) else block },
                items = state.items.filterValues { it.blockId != id } + asWas,
            )
        }

        private fun SharedState.itemsOf(blockId: String): List<ChecklistItem> = items.values.filter { it.blockId == blockId }

        private fun mergeStates(b: SharedState, local: SharedState, remote: SharedState, nowWall: Long, emergencies: Map<String, Long>): SharedState {
            val newer = newerUse(nowWall)
            val unlockSameDay = local.unlockEpochDay == remote.unlockEpochDay
            val overrideSameDay = local.overrideEpochDay == remote.overrideEpochDay
            fun <T> field(get: (Settings) -> T, resolve: (T, T) -> T): T =
                mergeValue(get(b.settings), get(local.settings), get(remote.settings), resolve)
            fun lockOf(id: String, chosen: BlockLock?) = keptLock(id, chosen, b, local, remote, emergencies, nowWall)
            return SharedState(
                blocks = mergeMaps(b.blocks, local.blocks, remote.blocks) { l, r ->
                    when {
                        l == null -> r // edited beats deleted: the stricter side
                        r == null -> l
                        r.editedAtWall >= l.editedAtWall -> laterEdit(r, l, lockOf(l.id, laterLock(r.lock, l.lock)))
                        else -> laterEdit(l, r, lockOf(l.id, laterLock(l.lock, r.lock)))
                    }
                }.mapValues { (id, block) -> block.copy(lock = lockOf(id, block.lock)) }, // a one-sided change too (I39)
                items = mergeMaps(b.items, local.items, remote.items) { l, r ->
                    when {
                        l == null -> r
                        r == null -> l
                        else -> {
                            // Text, order and link settings from whichever side changed them (remote if both).
                            val old = b.items[l.id]
                            val config = if (old != null && sameConfig(r, old)) l else r
                            val ls = l.spentEpochDay ?: Long.MIN_VALUE
                            val rs = r.spentEpochDay ?: Long.MIN_VALUE
                            config.copy(
                                done = l.done || r.done,
                                spentEpochDay = listOfNotNull(l.spentEpochDay, r.spentEpochDay).maxOrNull(),
                                spentAmount = when { // I36: the later day's, or the most spent that day
                                    ls == rs -> maxOf(l.spentAmount, r.spentAmount)
                                    ls > rs -> l.spentAmount
                                    else -> r.spentAmount
                                },
                            )
                        }
                    }
                },
                credits = mergeMaps(b.credits, local.credits, remote.credits) { l, r ->
                    when {
                        l == null || r == null -> null // spent or expired on one side
                        r.earnedAtWall < l.earnedAtWall -> r
                        else -> l
                    }
                },
                sessions = mergeSessions(b.sessions, local.sessions, remote.sessions),
                lockdowns = mergeMaps(b.lockdowns, local.lockdowns, remote.lockdowns) { l, r ->
                    when {
                        l == null -> r
                        r == null -> l
                        r.startedAtWall + r.durationMs > l.startedAtWall + l.durationMs -> r
                        else -> l
                    }
                },
                pause = mergeValue(b.pause, local.pause, remote.pause) { l, r ->
                    when {
                        l == null -> r
                        r == null -> l
                        r.startedAtWall < l.startedAtWall -> r // the first break of the day stands
                        else -> l
                    }
                },
                lastPauseEpochDay = listOfNotNull(local.lastPauseEpochDay, remote.lastPauseEpochDay).maxOrNull(),
                settings = Settings(
                    dailyCapMs = field(Settings::dailyCapMs) { l, r -> minOf(l, r) },
                    skewToleranceMs = field(Settings::skewToleranceMs) { l, r -> minOf(l, r) },
                    unlockWarningMs = field(Settings::unlockWarningMs) { l, r -> maxOf(l, r) },
                    // Both changed: the stricter side (I34).
                    overridePhrase = field(Settings::overridePhrase) { l, r -> if (r.length > l.length) r else l },
                    overrideWaitMs = field(Settings::overrideWaitMs) { l, r -> maxOf(l, r) },
                    overrideGrantMs = field(Settings::overrideGrantMs) { l, r -> minOf(l, r) },
                    overridesPerDay = field(Settings::overridesPerDay) { l, r -> minOf(l, r) },
                    showClock = field(Settings::showClock) { l, r -> l && r },
                    blockOtherBrowsers = field(Settings::blockOtherBrowsers) { l, r -> l || r }, // I49
                    loosenNextDay = field(Settings::loosenNextDay) { l, r -> l || r }, // I61
                ),
                unlockEpochDay = maxOf(local.unlockEpochDay, remote.unlockEpochDay),
                unlockLog = when { // I28: entries only ever get added during a day
                    unlockSameDay -> unionMax(local.unlockLog, remote.unlockLog)
                    local.unlockEpochDay > remote.unlockEpochDay -> local.unlockLog
                    else -> remote.unlockLog
                },
                // I9: a day one side has already left goes on the evening's; one that dropped an entry is believed.
                eveningLog = mergeMaps(b.eveningLog, local.eveningLog, remote.eveningLog) { l, r -> listOfNotNull(l, r).maxOrNull() }
                    .let { evening -> listOf(local, remote).minBy { it.unlockEpochDay }.takeIf { it.unlockEpochDay == maxOf(local.unlockEpochDay, remote.unlockEpochDay) - 1 }?.let { unionMax(evening, it.unlockLog) } ?: evening },
                allowance = (local.allowance.keys + remote.allowance.keys).associateWith { blockId ->
                    val l = local.allowance[blockId].orEmpty()
                    val r = remote.allowance[blockId].orEmpty()
                    withoutGoneDevices(
                        (l.keys + r.keys).associateWith { device ->
                            listOfNotNull(l[device], r[device]).maxWith(newer)
                        },
                        nowWall,
                    )
                },
                overrides = mergeMaps(b.overrides, local.overrides, remote.overrides, ::laterEnd),
                deviceOverrides = mergeMaps(b.deviceOverrides, local.deviceOverrides, remote.deviceOverrides, ::laterEnd), // I33
                overrideEpochDay = maxOf(local.overrideEpochDay, remote.overrideEpochDay),
                overrideLog = when { // I34: entries only ever get added during a day
                    overrideSameDay -> unionMax(local.overrideLog, remote.overrideLog)
                    local.overrideEpochDay > remote.overrideEpochDay -> local.overrideLog
                    else -> remote.overrideLog
                },
                emergencyLog = local.emergencyLog + remote.emergencyLog, // I40: only ever added to
                // I62: an entry never changes; one only a side lacks was dropped there for its age.
                loosenLog = mergeMaps(b.loosenLog, local.loosenLog, remote.loosenLog) { l, r -> l ?: r },
                carry = mergeCarry(local, remote, nowWall),
                // I54: each device writes only its own; never dropped, so a device off for a while keeps its zone.
                zones = (local.zones.keys + remote.zones.keys).associateWith { device ->
                    listOfNotNull(local.zones[device], remote.zones[device]).maxBy { it.atWall }
                },
                // I74: as the loosen log, an entry never changes; one only a side lacks was dropped there for its age.
                bank = mergeMaps(b.bank, local.bank, remote.bank) { l, r -> l ?: r },
                bankUsed = mergeMaps(b.bankUsed, local.bankUsed, remote.bankUsed) { l, r -> l ?: r },
                outside = mergeOutside(b.outside, local.outside, remote.outside, nowWall),
            )
        }

        /**
         * I76: by key, three ways; both changed, the earlier start and the later end; one side's
         * deletion against the other's change, the change. What [base] had begun by [nowWall] and
         * not ended stays, at least as long, whatever a side did: only a copy written by hand
         * (the laptop's world.json, the server's) takes such hours away.
         */
        private fun mergeOutside(
            base: Map<String, OutsideHours>,
            local: Map<String, OutsideHours>,
            remote: Map<String, OutsideHours>,
            nowWall: Long,
        ): Map<String, OutsideHours> {
            val merged = mergeMaps(base, local, remote) { l, r -> if (l == null) r else if (r == null) l else l.widest(r) }
            val begun = base.filterValues { it.on(nowWall) }
            return merged + begun.mapValues { (key, was) -> merged[key]?.widest(was) ?: was }
        }

        /**
         * I65: by block, what's left over for the later day, the less of the two for the same one: the
         * device that knew of more use. A day that can't have begun anywhere yet is a clock's that ran ahead.
         */
        private fun mergeCarry(local: SharedState, remote: SharedState, nowWall: Long): Map<String, CarryOver> {
            fun begun(c: CarryOver) = c.day * 86_400_000L <= nowWall + 14L * 3_600_000
            return (local.carry.keys + remote.carry.keys).mapNotNull { id ->
                listOfNotNull(local.carry[id], remote.carry[id]).filter(::begun)
                    .maxWithOrNull(compareBy<CarryOver> { it.day }.thenByDescending { it.ms })?.let { id to it }
            }.toMap()
        }

        /**
         * §2.4: a block's use reports without those of devices that are gone (an earlier install, a
         * new id), whose day is more than [Defaults.GONE_DEVICE_MS] behind the newest report's. A
         * device in use reports every day, even unused, so it's never that far behind; a gone
         * one's report counts for nothing, only today's do (I19). Judged by the reports alone (a
         * day that hasn't begun here isn't the newest), every device drops the same ones, and the
         * server's copy loses them for good instead of growing with every reinstall.
         */
        private fun withoutGoneDevices(rows: Map<String, AllowanceUse>, nowWall: Long): Map<String, AllowanceUse> {
            val newest = rows.values.filter { it.dayStartWall <= nowWall }.maxOfOrNull { it.dayStartWall } ?: return rows
            return rows.filterValues { it.dayStartWall >= newest - Defaults.GONE_DEVICE_MS }
        }

        /**
         * Of two edits of a block, the [later] one wins, with [lock], the one set last whichever it
         * is, unless it would end one that holds ([keptLock], I39). Unless that lock came from the
         * [earlier] side and held when [later] was made: its device hadn't heard of it yet
         * (offline), and an edit making the block easier is one the lock refuses, so [earlier]
         * stands. An edit made knowing the lock went through that device's own check, by its own
         * clock; an emergency unlock (I40) set a lock already ended.
         */
        private fun laterEdit(later: Block, earlier: Block, lock: BlockLock?): Block {
            val unheardOf = lock != null && lock != later.lock && lock.setAtWall <= later.editedAtWall && later.editedAtWall < lock.untilWall
            val refused = unheardOf && BlockEdits.loosens(earlier, later.copy(lock = earlier.lock))
            // The checklist merges on its own, so its stamp is the later of the two whichever settings win.
            val checklistAt = maxOf(later.checklistEditedAtWall, earlier.checklistEditedAtWall)
            return (if (refused) earlier else later).copy(lock = lock, checklistEditedAtWall = checklistAt)
        }

        private fun laterLock(a: BlockLock?, b: BlockLock?): BlockLock? = when {
            a == null -> b
            b == null -> a
            b.setAtWall >= a.setAtWall -> b
            else -> a
        }

        /** Equal apart from the tick and the spent day, which merge on their own. */
        private fun sameConfig(a: ChecklistItem, b: ChecklistItem): Boolean =
            a.copy(done = b.done, doneAtMonotonic = b.doneAtMonotonic, spentEpochDay = b.spentEpochDay, spentAmount = b.spentAmount) == b

        /** Per key: unchanged on one side takes the other; changed on both goes to [resolve]. */
        private fun <V> mergeMaps(
            base: Map<String, V>,
            local: Map<String, V>,
            remote: Map<String, V>,
            resolve: (local: V?, remote: V?) -> V?,
        ): Map<String, V> {
            val out = LinkedHashMap<String, V>()
            for (key in local.keys + remote.keys + base.keys) { // local order first: it's the display order here
                mergeValue(base[key], local[key], remote[key], resolve)?.let { out[key] = it }
            }
            return out
        }

        private fun <V> mergeValue(base: V, local: V, remote: V, resolve: (V, V) -> V): V = when {
            local == remote -> local
            local == base -> remote
            remote == base -> local
            else -> resolve(local, remote)
        }

        /**
         * Sessions (§2.4): the one that ends later; a new one over a removed one. The same session
         * on both sides takes each device's larger use (I41), and a change that is only use doesn't
         * hold up an end on the other side: a self-paced unlock used up on one device must not
         * come back from the other's copy (I26).
         */
        private fun mergeSessions(
            base: Map<String, UnlockSession>,
            local: Map<String, UnlockSession>,
            remote: Map<String, UnlockSession>,
        ): Map<String, UnlockSession> {
            fun onlyUse(side: UnlockSession?, was: UnlockSession?) = side != null && was != null && side.copy(usedMs = was.usedMs) == was
            val out = LinkedHashMap<String, UnlockSession>()
            for (key in local.keys + remote.keys + base.keys) {
                val was = base[key]
                val l = local[key]
                val r = remote[key]
                if ((l == null && onlyUse(r, was)) || (r == null && onlyUse(l, was))) continue
                mergeValue(was, l, r) { a, b ->
                    when {
                        a == null -> b
                        b == null -> a
                        a.key == b.key -> a.copy(usedMs = unionMax(a.usedMs, b.usedMs))
                        b.startedAtWall + b.durationMs > a.startedAtWall + a.durationMs -> b
                        else -> a
                    }
                }?.let { out[key] = it }
            }
            return out
        }

        private fun unionMax(a: Map<String, Long>, b: Map<String, Long>): Map<String, Long> =
            (a.keys + b.keys).associateWith { maxOf(a[it] ?: 0, b[it] ?: 0) }
    }
}
