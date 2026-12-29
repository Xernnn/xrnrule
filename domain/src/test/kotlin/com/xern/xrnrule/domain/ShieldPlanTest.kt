package com.xern.xrnrule.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import kotlin.random.Random

/** The shield worked out for many targets at once ([BlockEngine.shieldPlan]), and what that costs. */
class ShieldPlanTest {
    private val engine = BlockEngine()
    private val wall = 1_796_029_200_000L

    private class Counting(private val wall: Long) : Clock {
        var asked = 0
        override fun nowMonotonicMs() = 100_000_000L.also { asked++ }
        override fun nowWallMs() = wall.also { asked++ }
        override fun zone(): ZoneId = ZoneId.of("UTC")
    }

    private val apps = (0 until 9).map { "com.example.app$it" }
    private val sites = listOf("a.example", "m.a.example", "a.example/shorts", "b.example", "c.example", "c.example/live", "d.example")

    private fun <T> Random.some(of: List<T>, atMost: Int = 4): Set<T> = of.shuffled(this).take(nextInt(atMost + 1)).toSet()

    private fun Random.schedule(): Schedule = when (nextInt(3)) {
        0 -> Schedule.ALWAYS
        1 -> Schedule((1..7).toSet(), TimeWindow(nextInt(1_440), nextInt(1_440)))
        else -> Schedule(some((1..7).toList(), 6), null)
    }

    /** A world of anything that decides who blocks what: every mode and state, caps, kinds, blocks on everything, unlocks, breaks, waits. */
    private fun world(r: Random): World {
        val today = Counting(wall).startOfLocalDayMs()
        val blocks = (0 until 2 + r.nextInt(6)).map { i ->
            val mode = BlockMode.entries.random(r)
            val everything = r.nextInt(6) == 0
            val block = Block(
                "b$i", "B$i", enabled = r.nextInt(8) > 0, targetPackages = r.some(apps), targetSites = r.some(sites),
                targetCategories = if (r.nextInt(3) == 0) r.some(listOf("game", "video"), 2) else emptySet(),
                exceptSites = if (r.nextInt(3) == 0) r.some(sites, 2) else emptySet(), exceptApps = if (everything) r.some(apps, 2) else emptySet(),
                trigger = Trigger(TriggerType.CHECKLIST, 1, TriggerUnit.ITEMS), mode = mode, everything = everything,
                enforcementTier = EnforcementTier.entries.random(r),
                state = if (mode == BlockMode.HABIT) BlockState.entries.random(r) else BlockState.ARMED,
                schedule = r.schedule(), blockedHours = if (r.nextInt(4) == 0) r.schedule() else null,
                dailyAllowanceMs = if (mode == BlockMode.ALLOWANCE || r.nextInt(3) == 0) 600_000 else 0,
                habitFirst = r.nextBoolean(), devices = Devices.entries.random(r), opensPerDay = r.nextInt(3), openWaitS = r.nextInt(2) * 10,
                watchSinceWall = if (r.nextInt(8) == 0) 1 else 0, perDevice = r.nextInt(4) == 0,
            )
            if (r.nextInt(3) > 0) block else block.copy(caps = listOf(TargetCap(300_000, apps = block.targetPackages.take(1).toSet(), sites = block.targetSites.take(1).toSet())))
        }
        fun ids(one: Int) = blocks.map { it.id }.filter { r.nextInt(one) == 0 }
        return World(
            blocks = blocks, deviceKind = listOf(DeviceKind.PHONE, DeviceKind.PHONE, DeviceKind.LAPTOP, null).random(r), deviceId = "this",
            categoryApps = mapOf("game" to setOf(apps[0], apps[7]), "video" to setOf(apps[1], apps[8]), Defaults.ALL_APPS to apps.toSet() + "com.example.other"),
            progress = blocks.associate { b ->
                val used = r.nextLong(700_000)
                b.id to HabitProgress(b.id, windowStart = today, lastUpdated = 0, limitUsedMs = used, opens = r.nextInt(4), targetMs = b.caps.flatMap { it.keys }.associateWith { used })
            },
            overrides = ids(6).associateWith { OverrideGrant(it, 100_000_000L, wall, 60_000) },
            lockdowns = ids(6).associateWith { Lockdown(it, 100_000_000L, wall, 60_000) },
            openRuns = ids(6).associateWith { OpenRun(wall, if (r.nextBoolean()) 100_005_000L else null) },
            pause = if (r.nextInt(5) == 0) Pause(100_000_000L, wall, 60_000) else null,
            callPkg = if (r.nextInt(5) == 0) apps.random(r) else null,
        )
    }

    @Test
    fun theShieldIsWhatEachTargetAskedByItselfGives() {
        var held = 0
        for (seed in 0 until 4_000) {
            val w = world(Random(seed))
            val clock = Counting(wall)
            val plan = engine.shieldPlan(w, clock)
            // A laptop app's window isn't closed for a wait (I53).
            val forApps = if (w.deviceKind == DeviceKind.LAPTOP) w.copy(openRuns = w.openRuns.mapValues { it.value.copy(waitUntilMonotonic = null) }) else w
            val blocked = w.blocks.flatMap { w.appTargets(it) }.toSet().filterTo(mutableSetOf()) { pkg ->
                pkg != w.callPkg && engine.blockers(forApps, w.blocks.filter { pkg in w.appTargets(it) }, clock, Target(pkg = pkg)).isNotEmpty()
            }
            assertEquals("seed $seed: apps", blocked, plan.blockedPackages)
            for (site in sites) {
                val asked = engine.blockersOf(w, null, site, clock).isNotEmpty()
                if (site in w.blocks.flatMap { it.targetSites }) assertEquals("seed $seed: $site", asked, site in plan.blockedSites)
            }
            held += plan.blockedPackages.size + plan.blockedSites.size
        }
        assertTrue("worlds with something to block", held > 4_000)
    }

    /** The days of a block, counting how often they are asked about. */
    private class Days(private val of: Set<Int> = (1..7).toSet()) : Set<Int> by of {
        var asked = 0
        override fun contains(element: Int) = of.contains(element).also { asked++ }
    }

    /** A dozen limits of [targets] apps and [targets] sites each. */
    private fun phone(targets: Int, days: Days = Days()) = World(
        blocks = (0 until 12).map { b ->
            Block(
                "b$b", "B$b", targetPackages = (0 until targets).map { "com.example.app$b.$it" }.toSet(), targetSites = (0 until targets).map { "site$b-$it.example" }.toSet(),
                trigger = Trigger(TriggerType.CHECKLIST, 1, TriggerUnit.ITEMS), mode = BlockMode.ALLOWANCE, dailyAllowanceMs = 600_000, schedule = Schedule(days, null),
            )
        },
        deviceKind = DeviceKind.PHONE,
    )

    @Test
    fun aBlockCostsTheSameForFourAppsAndForForty() {
        // Each app and each site was asked about by itself, the day, the hours and the use worked
        // out anew for it: a dozen blocks came to half a megabyte of garbage a second with the screen on.
        fun cost(targets: Int): Int = Days().also { engine.shieldPlan(phone(targets, it), Counting(wall)) }.asked
        assertTrue("the days are asked about at all", cost(4) > 0)
        assertEquals(cost(4), cost(40))
    }

    @Test
    fun oneSecondReadsTheClockOnce() {
        val clock = Counting(wall)
        val world = engine.reduce(phone(4), BlockEvent.BootOrColdStart, clock).world
        clock.asked = 0
        engine.reduce(world, BlockEvent.Tick, clock)
        assertEquals("the time, and the time since the start", 2, clock.asked)
    }
}
