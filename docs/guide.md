# How xrnrule works

A tour of the whole app as it is in phone 0.16.2, laptop 0.17.2 and browser extension 2.6.0. Names in
**bold** are what the screens say. The blocks in the examples are made up.

1. [The idea](#1-the-idea)
2. [Your first block](#2-your-first-block)
3. [What a block can ask for](#3-what-a-block-can-ask-for)
4. [What a block can cover](#4-what-a-block-can-cover)
5. [When you meet a block](#5-when-you-meet-a-block)
6. [Unlock time](#6-unlock-time)
7. [Changing a block](#7-changing-a-block)
8. [Locks and hardcore](#8-locks-and-hardcore)
9. [Phone and laptop together](#9-phone-and-laptop-together)
10. [Insights](#10-insights)
11. [Blocks worth copying](#11-blocks-worth-copying)
12. [When something looks wrong](#12-when-something-looks-wrong)

## 1. The idea

A **block** names some apps and websites and says when they are closed and what opens them. You
make it on the phone or the laptop, and it holds on both.

Four things explain most of what you'll see:

- **The strictest block wins.** If two blocks cover Reddit and one says no, Reddit is closed.
- **Making a block stricter is instant. Making it easier has to wait.**
- **Phone and laptop share the count.** Ten minutes on each is twenty minutes of the limit.
- **Turning xrnrule off is not a way through.** After a minute without it, the browser extension
  closes every site that has a rule.

![The laptop's page with nine blocks](screenshots/laptop-blocks.png)

A card shows what the block covers, how it stands now, a row for each thing it asks for, and
tomorrow's minutes or hours when they differ from today's ("Tomorrow 1 h · Mon 09:00–17:00"). The
padlock is its state, not a switch.

## 2. Your first block

Tap **New block** (the **+** on the laptop) and go down the page:

1. **What to block:** pick apps and type websites. Picking YouTube offers youtube.com too.
2. **Blocks on:** both devices, or only one.
3. **When it blocks:** **All the time**, **These hours**, or **For a while** (a lockdown).
4. **Daily limit** and **What opens it:** a limit, a habit, a timer, a task, or none of them.

Once you add a limit or a habit, step 3 becomes **Blocked hours**: times when the block is closed
whatever the limit or the habit says. A last row, "The rules count every day", sets the days the
limit and the habit apply at all.

Not sure yet? Turn on **Only watch**. The block counts what it would have stopped and stops
nothing. After a week its card says "Would have blocked 23×" and offers to start for real.

## 3. What a block can ask for

One block can have a limit, blocked hours and a habit together. Whichever says no wins.

### A limit

| Setting | What it does |
|---|---|
| **A limit a day** | So many minutes, back at midnight |
| **At most so long in a row** | Then a forced break, which nothing shortens |
| **At most so many opens a day** | Coming back within a minute is the same open |
| **A pause before it opens** | A few seconds to change your mind; leaving costs nothing |
| **Phone and laptop** | **Share one limit**, or **Each has its own** |

Under **More**:

| Setting | What it does |
|---|---|
| **Minutes for one app or site** | 10 for Reddit, inside 30 for all of social |
| **By weekday** | Other minutes on some days |
| **Less each week** | Say 5 minutes less a week, down to 15 |
| **Carry half of the rest over** | Leave 20 unused today, get 10 more tomorrow. It doesn't pile up |
| **Free channels** | Time on these YouTube channels isn't counted. Needs xrntube in the browser. When the limit is used up they close too |
| **Finish a video** | A video with only a few minutes left may end, once a day |

### Blocked hours

These close the block at set times, such as weekdays 09:00–17:00. Add as many times as you like;
one may run past midnight. A habit doesn't open blocked hours.

- **Wind down first** leaves a few free minutes in the first hour.
- **Focus events** also blocks during any event in a calendar called Focus, or with `#focus` in it.
  Deleting the event once it has begun doesn't open anything. This one needs xrnhub on your server.
- **Bedtime** blocks from bedtime until the alarm, as set in xrntool on the phone.

### Something to do first

| What | How it's done |
|---|---|
| **Linked habit** | Tick or log it here, in xrnloop or on the habits page. Any of them counts |
| **Focus session** | Run a timer habit on the full-screen timer |
| **Time in another app** | Minutes in, say, a reading app on the phone. They count by themselves |
| **Wait timer** | Sit on the block screen until it runs out |
| **Task** | A one-off line you hold to tick |
| **NFC tag** | Hold the phone to a tag stuck in another room |

With more than one, you need them all. If one is a timer, **To unlock** can be changed to "the timer,
or all the rest". An amount habit can have a price: with **Every** at 2,000 steps, 5,000 steps opens the block twice, and the third time
waits for 6,000.

With a habit *and* a daily limit, choose **What comes first**:

- **Limit first:** use the free minutes, then the habit opens it again.
- **Habit first:** closed until the habit is done, and the limit still applies on top.

### A lockdown

**For a while** closes everything in the block for the time you set. No habit, break or bought minutes
open it early. The **Lock down** Quick Settings tile starts every lockdown block at once.

On the laptop, `xrnrule focus 50` in a terminal closes every block that is on and covers
something on the laptop, for 50 minutes, and silences notifications.

## 4. What a block can cover

- **Phone apps**, by name or by **Kinds of app** (games, social, video, audio, news). A game
  installed tomorrow is covered too. Kinds work on the phone only.
- **Websites.** `youtube.com` covers all of it; `youtube.com/shorts` covers only Shorts.
- **Except:** leave `music.youtube.com` open under `youtube.com`.
- **Laptop apps**, picked on the laptop.
- **Everything** except a list. On the laptop this means every website, not desktop apps.

**Combine blocks** (the ⋮ menu on **Blocks**) makes several limits one, and each old limit stays as
minutes for its own part. **Copy** (hold the block's card on the phone, or its edit page on the
laptop) opens a new block with everything filled in from one you have.

A call always gets through: a blocked app that is ringing or in a call stays open for that call.

## 5. When you meet a block

<img src="screenshots/phone-block-screen.png" width="260" alt="The phone's block screen">

The screen says why, when it opens, and what's left to do. A block held by time is drawn: today's 24
hours with a mark at now (red holds it, grey is blocked, green is open), the days of the week it has
hours on, so many minutes in a row and the break after them, the day's limit, and the phone and the
laptop, joined by a line when they count together. The ways through:

| Way | Works on | Cost |
|---|---|---|
| **Do what it asks**, then **Open for…** | Blocks with a habit, timer or task | Unlock time ([6](#6-unlock-time)) |
| **Need it anyway? Take … more** | Limits and blocked hours, if the block has no habit | A 45-second wait and a typed sentence. Twice a day per block |
| **Take a break** | Every soft block, for 15 minutes | Once a day |
| **Close**, or **Leave this site** | Always | Nothing |

The wait, the sentence, the minutes and the times a day are yours to set in **Settings → Unlocks**.
Bought minutes don't get past a lockdown, a lock, a hardcore block or a forced break.

Two tiles by the way out show what's left today: cards in xrnlrn and habits in xrnloop, a tick once
there's nothing left. Each opens its app; neither unlocks anything by itself.

On the laptop a blocked app closes and a page opens in the browser saying why. A blocked site turns
into that page, and goes back to where you were once it's open.

## 6. Unlock time

Doing the habit *earns* an unlock. It starts when you press **Open for…**, and you have two hours to
press it, or until midnight. Ten minutes before a timer's or a task's unlock is lost, a notification
says so; one that habits alone earned stays earned that day. Pressing it spends the habit, so the
next unlock needs a new one.

- **Block again after** sets how long it lasts.
- **Timer** counts from the moment you open it. **Self paced** counts only while you use it, over
  the whole day.
- All unlocks together give at most 60 minutes a day, on both devices together. The limit is in
  **Settings → Unlocks**, and the card shows what an unlock would spend: "Today 15 → 30 / 60 min".
- With **Save for the weekend** on, **Save** keeps an earned unlock for Saturday or Sunday, up to an
  hour a weekend. **Open saved** spends it, inside that day's 60 minutes.

## 7. Changing a block

Stricter changes apply at once. These count as easier, so they wait: more minutes, fewer hours,
fewer apps, turning it off, deleting it, and easier rules for buying minutes.

- The wait is 1 minute. Easing the same block again within 7 days makes it 2, then 5, then 10.
  Leaving the page cancels it.
- **Settings → Unlocks → Making a block easier → From the next morning** makes such changes wait
  until 06:00 the next day instead.
- **Turning a block off**, with the switch on its card on either device, asks for how long. One left off for a week is asked about.

## 8. Locks and hardcore

A **lock** is for when you don't trust yourself later. Hold a block's card on the phone, or press
the padlock with a clock on the laptop, for 1, 7 or 30 days. The block's edit page goes up to a
year.

Until it ends, nothing can make that block easier, and bought minutes and the break don't work on
it. A habit that opens it still does, and you can still make it stricter.

- **Lock hours** lock a block at the same times every week.
- **Emergency unlock**, on the phone, ends a lock early. You have five in all, for both devices,
  and they never come back.

**Hardcore** puts a password on making a block easier, guards the phone's Settings, and stops the
app being uninstalled. It is set up on the phone, and only the phone can make such a block easier.
Give the password to somebody else, or it is only a longer wait.

## 9. Phone and laptop together

```
phone app  ⇄  your home server  ⇄  laptop service
    ↕                                    ↕
 Quetta + extension              Zen or Chromium + extension
```

Each device decides for itself with the same rules, so both keep blocking with no network. The
server passes changes between them, usually within seconds.

Websites are blocked by the browser extension, so it has to be in every browser you use:

- **Pair** it once on each device: laptop page → **Settings → Pairing**; phone →
  **Settings → Browser extension**. An extension that isn't paired blocks every site with a rule.
  A laptop browser that loses its pairing is paired again by itself, in a tab that opens; the phone
  has **Pair** on the block screen.
- Allow it in private windows, or they aren't covered.
- **Block other browsers** closes browsers that don't have it.

Around the edges: a notification with what's open, a faint **corner timer** in limited apps, a home
screen widget with the least time left, and the time left in the laptop's bar.

What it can't do: see pages opened inside another app, or stop you stopping the laptop service.
Blocked desktop apps then stay open, but websites close after a minute.

## 10. Insights

Pick today, 7, 30 or 90 days, and one device or all.

- **Blocked tries**, **Unlocked**, **Bought**, **Breaks**, **Habits:** each against the time before
  (not for 90 days: only 120 are kept).
- **Most tried** and **When:** what you reach for, and at what hour.
- **Screen time:** per app and site, on each device.
- **With a rule** and **Before · after:** whether a block changed anything.
- **By block:** tries, minutes and clean days in a row.
- **Suggested limits:** what takes the most time without a rule, and what took an hour or more on one
  day of the last week. Never a browser, a terminal or an editor.
- **Changes:** every time a rule was changed, on either device.

Screen time goes to your own server and nowhere else.

## 11. Blocks worth copying

| For | Set up |
|---|---|
| Social in the evening only | Apps and sites · limit 30 min · **Blocked hours** 00:00–18:00 |
| YouTube without the spiral | Limit 45 min · 15 in a row, then a 15 min break · **Finish a video** · except `music.youtube.com` |
| Games after a workout | **Games** kind · workout habit · **Habit first** · limit 60 min · **Save for the weekend** |
| Shorts, never | `youtube.com/shorts` · **All the time** · nothing opens it |
| Deep work | The distracting apps · **Focus events** on · then plan work as Focus events |
| Easing off slowly | Limit 60 min · **Less each week** 5, down to 15 |

A limit you can keep beats one you switch off. Start near what you use now and let **Less each
week** bring it down.

## 12. When something looks wrong

| You see | Do this |
|---|---|
| Nothing is blocked on the phone | **Settings → Permissions**: usage access, drawing over apps, autostart. Xiaomi turns autostart off at every install |
| Every site with a rule is closed | The extension can't reach xrnrule. Open the phone app, or run `systemctl --user status xrnrule-desktop` |
| "Not paired" | **Pair**, as in [part 9](#9-phone-and-laptop-together) |
| A browser keeps closing | Its extension is off, not allowed there, or missing |
| A limit is used up sooner than expected | The other device counts too, and so does sound from a tab behind |
| The habit is done but it won't open | Blocked hours or a limit are holding it, or today's unlock time is used up (until 04:00 the evening before still counts). The card says which |
| A change didn't apply | It is waiting for the morning, or the block is locked |

The exact rules, each with its tests, are in [domain-contract.md](domain-contract.md) (Vietnamese).
Setup, security and building are in the [README](../README.md).
