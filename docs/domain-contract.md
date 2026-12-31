# Domain Contract — xrnrule (Android, formerly Habit First)

Trạng thái: **v1 draft**, chốt ở Phase 0. Đây là nguồn sự thật cho hành vi máy trạng thái.
Mọi thay đổi hành vi phải sửa file này *trước*, rồi mới sửa code.

Module hiện thực: `:domain` (Kotlin thuần, JVM, **không** phụ thuộc Android). Tất cả bất biến
dưới đây phải có unit test tương ứng trong `:domain/src/test`.

---

## 1. Từ vựng

| Thuật ngữ | Nghĩa |
|---|---|
| **Block** | Một luật: "các app đích này bị chặn cho tới khi điều kiện habit đạt". `targetPackages` là một **Set** — một Block có thể phủ nhiều app cùng lúc (block nhiều app bằng một luật); mọi test thành viên (shield, accrual) đều là OR trên tập này. |
| **Target** | (Các) app bị chặn — nhận diện qua `packageName` hoặc `category` — và/hoặc (các) website trong `targetSites`. |
| **Website target** | Một tên miền trong `block.targetSites`, đã chuẩn hóa (chữ thường, bỏ scheme/path/port, bỏ `www.`). Host `h` khớp target `t` ⟺ `h == t` hoặc `h` kết thúc bằng `"." + t` (chặn `youtube.com` thì chặn luôn `m.youtube.com`). Host đang mở được lớp Android đọc từ thanh địa chỉ của trình duyệt foreground. |
| **BlockMode** | Cách một Block quyết định có đang chặn hay không: `HABIT` (máy trạng thái §2 — mặc định), `ALLOWANCE` (hạn mức dùng mỗi ngày), `SCHEDULE` (chặn theo lịch), `LOCKDOWN` (chặn một khoảng thời gian tính từ lúc bắt đầu). Xem §2.2. |
| **Lockdown** | Một lần chặn `LOCKDOWN` đang chạy: `{startedAtMonotonic, startedAtWall, durationMs}`, lưu ở `World.lockdowns`. |
| **Trigger** | Điều kiện để ARMED → EARNED. Một trong: `TIMER`, `CHECKLIST`, `COMBINED` (TIMER + CHECKLIST cùng lúc). (`COUNT` cũ đã bỏ: không có gì đếm được nó; habit đếm được giờ là habit item trong CHECKLIST, I36.) |
| **CombineMode** | Chỉ dùng khi `trigger.type == COMBINED`: `AND` (cần cả hai) hoặc `OR` (cần một trong hai). |
| **Habit app** | `trigger.habitPackages` — app(s) nơi đồng hồ TIMER đếm giờ. Rỗng (mặc định) nghĩa là "đếm giờ trong chính app Target"; nếu khác rỗng, đếm giờ trong (các) app này thay vì Target — cho phép habit "mở app khác N phút để unlock app bị chặn". |
| **ChecklistItem** | Một mục to-do thuộc một Block (chỉ dùng khi `trigger.type` là `CHECKLIST` hoặc `COMBINED`). |
| **Habit** | Một habit có tên trong **danh sách habit duy nhất** (`World.habits`), dùng chung giữa các thiết bị qua **habit server** (§2.5), không qua `SharedState`; nhiều block cùng trỏ tới một habit được. Mô hình là của Loop Habit Tracker (xrnloop, bản fork Loop, vẫn là app theo dõi habit riêng) cộng thêm đồng hồ và icon: `kind` `CHECK` (Loop: yes/no), `COUNT` (Loop: số, có `unit`), `TIMER` (Loop: số, đơn vị phút, đếm bằng đồng hồ tập trung, I37); `goal` (số, xem *Lượng*), `targetType` `AT_LEAST`/`AT_MOST` (habit số), `freqNum`/`freqDen` (`CHECK`: `freqNum` lần trong `freqDen` ngày; habit số: `goal` cho mỗi `freqDen` ngày), `color` (chỉ số bảng màu Loop 0–19), `icon`, `question`, `description`, `archived`, `position`, `reminder`. |
| **Lượng** | Theo cách mã hóa của Loop: số nguyên **phần nghìn** đơn vị của habit (20 cái = 20 000). Đơn vị của `TIMER` là phút: 1 phút = 1000, nên `ms` của đồng hồ = `ms / 60`. |
| **Ngày habit** | Ngày mà habit được ghi: ngày local của `now_wall`, lùi một ngày khi giờ local nhỏ hơn `habitDayStartHour` (`World.habitDayStartHour`, 0–23, lấy từ habit server: Loop "kéo dài ngày qua nửa đêm" = 3), như xrnloop trên điện thoại và trên server. Theo giờ trên đồng hồ, không phải bấy nhiêu giờ thật: ngày đổi giờ mùa hè vẫn sang lúc 3 giờ. Tick lúc 1 giờ sáng khi giờ bắt đầu là 3 thuộc về hôm trước. Chỉ habit dùng ngày này; block, hạn mức, lịch vẫn theo nửa đêm. |
| **Habit entry** | `World.habitEntries["habitId@epochDay"]` (ngày habit) = `HabitEntry(value, notes, mtime, seq, dirty, baseValue)`, giữ **toàn bộ** lịch sử. `value` theo Loop: habit `CHECK` có `UNKNOWN=-1`, `NO=0`, `YES_AUTO=1` (Loop tự điền, không bao giờ lưu), `YES_MANUAL=2`, `SKIP=3`; habit số là lượng. `seq`, `dirty`, `baseValue`: sổ sách đồng bộ (I38). |
| **Habit item** | `ChecklistItem` có `habitId != null`: block cần habit đó. `linkedDay` chọn ngày habit nào được tính: `TODAY` (mặc định) hoặc `YESTERDAY` (habit thường tick cuối ngày). `countsGoal` (habit `CHECK` không hằng ngày, kiểu "3 lần/tuần"): tính cả ngày Loop tự điền vì đã đạt mục tiêu. Xong khi habit có đủ **một phần mở khóa** trong ngày đó mà block này chưa tiêu (I23, I24, I36). User không tick tay được. *Linked item* cũ (`externalHabitId`, khi habit còn nằm ở xrnloop) được đổi thành habit item cùng id (I23). |
| **Tag item** | `ChecklistItem` có `tag != null`: block cần điện thoại đọc một thẻ NFC (`Tags.id`: 8 byte đầu SHA-256 của UID, không lưu UID). Chạm tay không tick được, đọc đúng thẻ thì tick (I43). Như mục thường, `done` của nó được chia sẻ, nên quét bằng điện thoại cũng mở được block ở laptop. Chỉ điện thoại đọc được thẻ, nên ở điện thoại tag item chỉ xong khi chính nó đọc: tick từ máy khác bỏ tick được, không tick được (I55). |
| **Focus run** | `World.focus`: đồng hồ tập trung đang chạy (hoặc đang dừng) cho một habit `TIMER`. Chỉ ở máy này (I37). |
| **Credit** | Quyền mở khóa đã kiếm được, có hạn dùng (TTL). |
| **Pause** | Giờ nghỉ ngắn (mặc định 15 phút, tối đa một lần mỗi ngày local) gỡ chặn mọi block `SOFT` không phải `LOCKDOWN` (I25). |
| **Unlock session** | Khoảng thời gian shield tắt sau khi redeem credit. |
| **Shield** | Cơ chế chặn thực tế (overlay). "Shield ON" = target bị chặn. |
| **Monotonic clock** | `SystemClock.elapsedRealtime()` — không nhảy khi user chỉnh giờ. |
| **Wall clock** | `System.currentTimeMillis()` — giờ hệ thống, user chỉnh được. |
| **Desktop app target** | `block.targetDesktopApps`: id app trên laptop (tên file `.desktop` mà KWin báo, vd `steam`). Laptop coi chúng như điện thoại coi `targetPackages`, và chỉ xét chúng, không xét `targetPackages` (I29); điện thoại không xét chúng. |
| **Shared state** | Phần `World` mà các thiết bị (điện thoại, laptop) dùng chung qua server đồng bộ: `SharedState`, xem §2.4. |

---

## 2. Máy trạng thái

Ba trạng thái: `ARMED`, `EARNED`, `UNLOCKED`. Một Block luôn ở đúng một trạng thái.

```
ARMED    ──[triggerMet]──────────────▶ EARNED
EARNED   ──[creditExpired|dayRollover|userReset|habitUndone]──▶ ARMED
EARNED   ──[redeem]────────────────────▶ UNLOCKED
UNLOCKED ──[timeUp|tamper]─────────────▶ ARMED
```

Không có transition nào khác. Cụ thể: **không** có UNLOCKED → EARNED, **không** có
EARNED → EARNED, **không** có ARMED → UNLOCKED. (Ngoại lệ duy nhất là *nhận* trạng thái từ
thiết bị khác, §2.4: máy này thấy block mở vì máy kia đã redeem — I27.)

### 2.1 Điều kiện transition

| Transition | Guard | Side effect (theo thứ tự) |
|---|---|---|
| `ARMED → EARNED` | `triggerMet(progress, trigger)` == true | 1. persist state=EARNED + tạo `EarnedCredit`  2. shield vẫn ON (no-op) |
| `EARNED → ARMED` | `now_monotonic ≥ credit.expiresAtMonotonic` **hoặc** ngày local đổi so với `progress.windowStart` **hoặc** user bấm "hủy" **hoặc** `habitUndone` (I36: habit item đã xong ở máy này không còn đủ lượng và trigger không còn đạt) | 1. persist state=ARMED  2. **reset `HabitProgress` về 0**  3. **reset mọi `ChecklistItem.done = false`**  4. xóa `EarnedCredit`  5. shield vẫn ON |
| `EARNED → UNLOCKED` | user bấm "Redeem" **và** `committed + credit.amountMs ≤ dailyCapMs` (I9: đã dùng hôm nay + session đang mở) | 1. persist state=UNLOCKED + `UnlockSession{startedAtMonotonic=now_mono, startedAtWall=now_wall, durationMs=credit.amountMs}` + tiêu một phần mở khóa của mọi habit item đủ lượng (I24)  2. xóa `EarnedCredit`  3. **gỡ shield** (OFF) |
| `UNLOCKED → ARMED` | `elapsedMonotonic ≥ session.durationMs` (timeUp) **hoặc** `tamperDetected` (I3); session `selfPaced` thì thay bằng: thời gian **dùng** `Σ session.usedMs ≥ durationMs` **hoặc** đã sang ngày mới (I41) | 1. persist state=ARMED  2. cộng thời gian đã dùng vào `dailyUnlockUsedMs`  3. reset `HabitProgress` + `ChecklistItem.done` (như EARNED→ARMED)  4. **áp lại shield** (ON) |

`triggerMet`:

```
fun triggerMet(progress, trigger, checklist): Boolean = when (trigger.type) {
    TIMER     -> progress.accumulatedMs >= trigger.requiredAmount
    CHECKLIST -> {
        val need = if (trigger.requiredAmount == -1L) checklist.size.toLong()
                   else trigger.requiredAmount
        checklist.count { it.done } >= need && checklist.isNotEmpty()
    }
    COMBINED  -> {
        val timerMet     = progress.accumulatedMs >= trigger.requiredAmount
        val checklistMet = checklist.isNotEmpty() && checklist.all { it.done } // luôn "hết sạch", không có ngưỡng riêng
        when (trigger.combineMode) {
            AND -> timerMet && checklistMet
            OR  -> timerMet || checklistMet
        }
    }
}
```

`COMBINED` dùng chung `requiredAmount`/`unit` của trigger làm ngưỡng cho **nửa TIMER**; nửa
CHECKLIST của nó luôn nghĩa là "mọi mục đã tick" (không có ngưỡng từng phần riêng — UI hiện tại
cũng chưa bao giờ tạo CHECKLIST với ngưỡng từng phần, nên đây không phải một giới hạn thực tế).

Đồng hồ TIMER (cho cả `TIMER` lẫn `COMBINED`) đếm giờ theo `trigger.habitPackages` nếu khác
rỗng, nếu không thì đếm theo target của block (`targetPackages` + `targetSites`) — xem I16, I18.

### 2.2 Chế độ chặn (`BlockMode`)

Máy trạng thái ở trên chỉ áp dụng cho `mode == HABIT`. Ba chế độ còn lại **không có đường
mở khóa**: block luôn ở `ARMED`, trigger/checklist/credit bị bỏ qua, và engine không bao giờ
chuyển trạng thái cho chúng. "Đang chặn" của từng chế độ, khi block chỉ có một luật (nhiều luật:
xem I44 ngay dưới bảng):

| Mode | Đang chặn khi | Tham số |
|---|---|---|
| `HABIT` | `enabled && state != UNLOCKED && scheduleActive` (như cũ, I5) | trigger, reward, schedule |
| `ALLOWANCE` | `enabled && scheduleActive && (đang nghỉ bắt buộc (I32) \|\| (dailyAllowanceMs > 0 && không có override (I34) && usedToday ≥ dailyAllowanceMs))` (I19) | `dailyAllowanceMs` (0 = không có hạn mức ngày), `sessionMs`/`sessionBreakMs` (I32), `perDevice` (I33) |
| `SCHEDULE` | `enabled && scheduleActive && không có override (I34)` — lịch (ngày + khung giờ, có thể vắt qua nửa đêm, có thể nhiều khung, I30) chính là khoảng chặn (I20) | `schedule` |
| `LOCKDOWN` | `enabled && lockdownRemaining > 0` (I21) | `lockdownMs` |

Gộp nhiều block cùng phủ một target: xem I22. Một block có thể chừa ra vài host con của site nó
chặn (`exceptSites`, I31).

**Nhiều luật trên một block** (I44). Một block giữ được cùng lúc ba luật, luật nào cũng tùy chọn:

- **Giờ chặn** (`Block.blockedHours`, null = không có; dùng cho `HABIT` và `ALLOWANCE`): trong các
  giờ đó block chặn hẳn. Block `SCHEDULE` không dùng trường này: `schedule` của nó đã là giờ chặn.
- **Hạn mức** (`dailyAllowanceMs`, `sessionMs`/`sessionBreakMs`, `perDevice`, I19, I32, I33):
  block `ALLOWANCE` luôn có; block `HABIT` có khi được đặt (`Block.hasLimit`).
- **Habit** (`mode == HABIT`): máy trạng thái ở trên.

`mode` vẫn nói block có gì: có habit là `HABIT`, không habit mà có hạn mức là `ALLOWANCE`, chỉ có
giờ là `SCHEDULE`. `LOCKDOWN` đứng riêng, không ghép với luật nào. Ở block `HABIT`/`ALLOWANCE`,
`schedule` vẫn là lúc habit và hạn mức có hiệu lực; **giờ chặn không phụ thuộc `schedule`**.

Luật nào chặn thì block chặn. Habit chỉ mở được phần của habit:

| Luật | Chặn khi | Habit mở được? | Phút mua (I34)? |
|---|---|---|---|
| Giờ chặn | đang trong giờ chặn | không | được, nếu block mua được |
| Nghỉ bắt buộc (I32) | đang nghỉ | không | không |
| Hạn mức ngày | đã dùng ≥ `dailyAllowanceMs` | xem thứ tự dưới đây | được, nếu block mua được |
| Habit | `state != UNLOCKED` | có | không |

Trong lúc luật của chính block đang giữ chặt (giờ chặn, nghỉ bắt buộc, hạn mức ở habit trước), `Redeem`
bị từ chối (`RejectReason.HELD`) và credit giữ nguyên: mở lúc đó chỉ đốt phút và tốn `dailyCapMs` mà
không mở được gì.

Block `HABIT` có hạn mức ngày thì **thứ tự** chọn được theo từng block (`Block.habitFirst`):

- **Hạn mức trước** (`false`, mặc định): phút miễn phí đi trước. Chưa dùng hết thì block không đòi
  habit. Dùng hết thì block chặn, và habit mở lại được `reward.unlockDurationMs`.
- **Habit trước** (`true`): chặn tới khi xong habit, như block `HABIT` thường, và hạn mức giữ
  ở trên: dùng hết rồi thì habit cũng không mở được nữa.
- Không có hạn mức ngày (chỉ có luật liên tục) thì không có gì để "hết": tính như habit trước.

Block `HABIT` không mua phút được (I34), kể cả khi có hạn mức hay giờ chặn. Block `ALLOWANCE` có
giờ chặn mua được: phút mua mở cả giờ chặn lẫn hạn mức ngày, không mở nghỉ bắt buộc. Pause (I25)
nhấc mọi luật của block như trước.

`progress.accumulatedMs` của block `HABIT` là timer của habit, nên hạn mức của nó đếm riêng ở
`progress.limitUsedMs`; về `ARMED` không xóa số này, chỉ qua ngày mới xóa (I13). `HabitProgress`
đọc qua `limitUsed(block)`. Đổi mode thì số chuyển theo (`forMode`), cả khi nhận từ máy khác.
Timer không có `habitPackages` trên block có hạn mức chỉ đếm khi target đang bị chặn (I4): đang
dùng phút miễn phí không phải là đang chờ.

**Đang có hiệu lực** (`Block.inForce`): `enabled` và không phải chỉ theo dõi (I63). Mọi chỗ ở trên viết
`enabled` đều nghĩa là `inForce`: block tắt hay chỉ theo dõi không chặn gì, nhưng vẫn đếm phút dùng.

**Luật xét theo target** (I64). Một block có thể đặt thêm trần phút cho từng nhóm target của nó
(`Block.caps`). Trần là một phần của hạn mức: hết trần thì chỉ các target của nhóm đó bị chặn, các target
khác của block vẫn mở. Nên mọi câu hỏi "cái gì chặn cái này" (`blockers`, `blockReason`, `BlockTexts.back`)
nhận thêm `Target(pkg, site)`; không có target thì chỉ xét luật của cả block.

**Thiết bị** (`Block.devices`, I42): `BOTH` (mặc định), `PHONE` hay `LAPTOP`. Mỗi máy biết nó là
gì (`World.deviceKind`, của riêng máy, không chung; null = dữ liệu cũ, mọi block đều áp dụng). Ở máy
mà block không áp dụng, block **không chặn gì** ở đó (cả "đang chặn" ở bảng trên lẫn I22) và không
tính giờ ở đó (ALLOWANCE, I41, và timer HABIT đếm trên chính target). Riêng timer HABIT đếm trong app
khác (`habitPackages`, I16) vẫn đếm ở bất kỳ máy nào có app đó: credit là chung (§2.4), nên dùng app
học trên điện thoại vẫn mở được một block chỉ của laptop. Block vẫn được đồng bộ, hiện ra và mở khóa
được từ máy kia.

### 2.3 Sửa block: nới lỏng cần "guard"

Ngoài sự kiện, user còn sửa cấu hình block (lớp app gọi `WorldStore.edit`). Sửa nào làm block
**dễ vượt qua hơn** là *nới lỏng* và phải qua guard trước khi áp dụng: chờ đếm ngược (mặc định
60 giây, rời màn hình là hủy) với block `SOFT`, hoặc nhập mật khẩu hardcore với block
`HARDCORE`. Sửa chỉ làm chặt hơn thì áp dụng ngay. `BlockEdits.loosens(old, new)` là định nghĩa
chuẩn (bỏ target, giảm timer, giảm số mục `CHECKLIST` cần (`requiredAmount`; `-1`, mọi mục, là
nhiều nhất), `AND → OR`, đổi habit app, tăng thời gian mở khóa / TTL / hạn mức (kể cả đổi mode
sang một mode không có hạn mức, `hasLimit`, dù các số hạn mức còn ghi trên block),
giảm độ dài lockdown, đổi lịch để hở ra một phút nào trong tuần trước đó bị chặn (`Hours.week`), `HARDCORE → SOFT`, đổi mode hay loại trigger). Ngoài ra cũng
là nới lỏng: xóa block, xóa một mục checklist, đổi habit mà habit item đòi (sang habit khác, hay
bỏ habit thành mục tick tay), đổi `linkedDay`/`countsGoal` của habit item,
tăng `dailyCapMs`, và bắt đầu Pause (I25). Với nhiều luật (I44): bỏ giờ chặn, hay đổi mà hở ra (kể cả
`schedule` của `SCHEDULE`), bỏ habit, thêm habit vào block có hạn mức theo thứ tự hạn mức trước
(thêm một đường vượt hạn mức), thêm hạn mức ngày vào block `HABIT` theo thứ tự hạn mức trước
(thêm phút miễn phí), và `habitFirst` từ `true` về `false`. Thêm giờ chặn, hay thêm hạn mức hoặc
habit vào block chỉ có giờ, thì chặt hơn. Với habit (`BlockEdits.habitLoosens`, chỉ khi có block
dùng nó): phần mở khóa (I36) nhỏ đi, đổi `kind`, hay tần suất `freqNum/freqDen` của habit `CHECK`
thấp đi (Loop tự điền nhiều ngày hơn). Xóa habit **không** nới lỏng: habit item của nó ở lại và
không bao giờ xong nữa (I36), muốn bỏ thì sửa block. Sửa habit ở xrnloop hay web app (§2.5) không
qua guard: đó là app theo dõi của chính user. Với các luật mới: thêm một `exceptSites`, tắt hay
tăng `sessionMs`, giảm `sessionBreakMs`, chuyển `perDevice` sang `true` (mỗi máy có nguyên hạn
mức), chuyển `selfPaced` sang `true` (mở khóa trải ra cả ngày, I41), bớt một thiết bị khỏi
`devices` (`BOTH → PHONE/LAPTOP`, `PHONE ↔ LAPTOP`; I42), đổi thẻ của tag item hay bỏ thẻ khỏi nó (I43), bỏ một khung lịch, hay đổi nó mà hở ra (I30). Ở Settings: cụm từ override ngắn hơn, giảm
`overrideWaitMs`, tăng `overrideGrantMs` hay `overridesPerDay` (`BlockEdits.settingsLoosen`); máy
kia nhận nó cũng chờ 60 s của mình (I57). Lúc áp sau khi chờ, chỉ những gì form đã đổi
(`BlockEdits.settingsRebased`): thứ máy kia siết trong lúc chờ ở lại. Ngoại lệ duy nhất: lockdown **không đang chạy** thì
sửa/xóa tự do (`BlockEdits.guardNeeded`). Test: `BlockEditsTest`.

**Sửa ở laptop** (từ 0.16.0). Trang laptop bật, tắt và sửa block như điện thoại: công tắc trên thẻ (I58;
tắt là nới lỏng, chờ như mọi nới lỏng, bật thì ngay), app và loại app của điện thoại, thêm hay bỏ habit, timer
hay hạn mức (`BlockForms.Form.shape`; kiểu block đi theo luật nó có, I44), và lúc nào luật được tính
(`rulesOn`). Mọi thay đổi vẫn xét bằng `BlockEdits.loosens`, `itemsLoosen` và `opens`. Vẫn chỉ ở điện thoại:
quét thẻ NFC (I43), hardcore, mở khóa khẩn cấp (I40).

**Chép block.** Form của block mới điền sẵn từ một block đang có (`BlockDraft.copying`; laptop:
`BlockForms.copy`). Bản chép là block riêng, id và checklist mới, `ARMED`, chưa tick gì; block gốc
không đổi. Lưu nó đi đúng đường của block mới: một block `HABIT` chung target với block gốc là
nới lỏng block gốc (I6), nên phải qua guard của block đó và khóa của nó từ chối. Khóa (I39) không đi
theo; giờ khóa lặp lại (I60) chỉ đi theo ở laptop, nơi form hiện nó. Hạn mức đang giảm dần đi tiếp
từ mức hôm nay (I65). Trigger "N mục bất kỳ" cũ thành mọi mục.

**Luật từ 0.12.0.** Cũng là nới lỏng: tắt block hay để nó tắt lâu hơn (`offUntilWall` muộn hơn, hay bỏ
ngày quay lại; I58), chuyển sang chỉ theo dõi (I63), bỏ hay đổi giờ khóa lặp lại (`lockHours`, I60; so như
giờ chặn), bỏ một trần, tăng phút của nó hay tách nhóm của nó (I64), tăng phút của một ngày trong tuần, bỏ hay
làm chậm việc giảm dần, bật mang phút sang hôm sau (I65), tăng phút nghỉ dần (I66), bỏ một loại app (I67).
Thêm trần, thêm giảm dần, thêm giờ khóa lặp lại thì chặt hơn. Hạn mức theo ngày được so ở cả bảy ngày trong
tuần, tại ngày mà lần giảm dần muộn hơn bắt đầu và ở mức cuối của nó, nên sửa số phút giữa lúc đang giảm không
thành lối vòng (`Block.limitOn`).

**Chờ dài dần** (I62). Độ dài của guard 60 s không còn cố định: `BlockEdits.loosenWaitMs`.

**Để sáng mai** (I61). Bật `Settings.loosenNextDay` thì mọi sửa nới lỏng đợi tới 06:00 hôm sau thay vì chờ
trước màn hình.

**Mở block khác** (I6). Block `HABIT` nào `UNLOCKED` cũng mở target cho mọi block `HABIT` phủ nó,
nên một block `HABIT` phủ chung target với một block `HABIT` khác là thêm một đường qua block kia.
Vậy **nới lỏng block kia** là: tạo block đó (cả nhập từ file sao lưu), thêm cho nó một target của
block kia hay một thiết bị (I42), hoặc nới lỏng nó (cấu hình, checklist, habit nó dùng) khi đã phủ
chung. Sửa đó qua guard của block kia như mọi sửa nới lỏng (chờ, mật khẩu hardcore), và bị **từ
chối** khi block kia đang khóa (I39). Phủ chung là hai block **gọi tên giống nhau**: cùng một app (cùng loại: package điện thoại hay app laptop, I29),
cùng một loại app (I67), hay một site nằm trên hoặc dưới một site của block kia. `BlockEdits.opens`, và lúc chặn là `World.opensFor`. Test: `BlockEditsTest.aHabitBlockOnAnothersTargetIsAWayPastIt`.

**Số dưới 0.** Không form nào tạo số âm, nhưng chúng đến được qua máy khác, bản cũ hơn hay bản sửa
tay trên server. Khi đọc world, file sao lưu và khi trộn (§2.4, trước mọi so sánh), hạn mức ngày,
số lần mở, độ dài lockdown, độ dài mở khóa (cả `amountMs` của credit và `durationMs` của session)
và timer chờ (`requiredAmount` của `TIMER`/`COMBINED`) dưới 0 được đọc thành 0, đúng nghĩa
`BlockEdits.loosens` đọc chúng: không có hạn mức (bỏ hạn mức là nới lỏng, khóa từ chối), mở khóa,
lockdown hay timer dài 0 (`BlockEdits.sane`). `-1` của `CHECKLIST` vẫn là "mọi mục". Test:
`SharedStateTest.aNumberBelowZeroFromElsewhereIsReadAsWhatItMeans`.

**Khóa có hạn** (I39): `block.lock = BlockLock(untilWall, setAtWall)`. Khi `now_wall < untilWall`
block **đang khóa** (`BlockEdits.locked`): mọi sửa nới lỏng **cấu hình của nó** (sửa block hay
checklist của nó, tắt, xóa, sửa nới lỏng một habit mà habit item của nó dùng) bị **từ chối**,
không chờ hay mật khẩu nào mở được. Sửa chặt hơn vẫn được. Khóa cũng chặn hai lối tắt (I50): Pause
(I25) không nhấc block đang khóa và override (I34) không mua được, kể cả Pause đang chạy hay phút
đã mua từ trước khi khóa. Làm habit vẫn mở block như cũ, và Settings chung (`dailyCapMs`, override,
`blockOtherBrowsers`) vẫn qua guard thường (§2.4: `dailyCapMs` chỉ điện thoại tăng được; I50: tắt
`blockOtherBrowsers` không thả site của block đang khóa). Đặt hay kéo dài khóa là chặt hơn, nên áp ngay không chờ: hộp thoại khóa và menu của thẻ block ở điện thoại (1, 7, 30 ngày, `BlockEdits.LOCK_DAYS`), nút khóa ở trang laptop (`POST /api/lock`, chỉ 1, 7, 30 ngày, theo đồng hồ đã bỏ chỉnh tay) đều đi qua `BlockEdits.lockFor`, trả `null` (từ chối) khi khóa mới không kết thúc muộn hơn khóa đang có; `untilWall` nhỏ
đi là nới lỏng, và lúc đang khóa chỉ làm được bằng **mở khẩn cấp** (I40). `lock` không bao giờ về
null: hết hạn thì ở lại (đã qua), không chặn gì. Đồng hồ là wall của mỗi máy, đã bỏ chỉnh tay
(ClockGuard, ở cả điện thoại lẫn laptop, I54); laptop từ chối sửa nới lỏng block đang khóa theo đồng hồ đó.
Một lần lưu được xét so với block và checklist **như đang lưu lúc bấm lưu**, không như lúc mở trang
sửa (`BlockDraft.onto`): máy khác khóa hay sửa chặt hơn trong lúc trang còn mở thì giá trị cũ của
trang là nới lỏng, và những gì trang không hiện (khóa, app laptop) giữ như đang lưu. Cũng vậy lúc xác nhận sau 60 s chờ ở laptop: khóa (I39) và `HARDCORE` được xét lại theo block lúc đó, và sửa app/site của block chỉ áp phần nó bỏ và thêm lên block lúc đó, nên site máy kia thêm trong lúc chờ ở lại.

### 2.4 Nhiều thiết bị: trạng thái chung

Điện thoại và laptop dùng chung một trạng thái qua server đồng bộ (`xrnrule-sync`, chỉ là kho
tài liệu JSON có phiên bản, không có logic). Một lần redeem mở block trên **mọi** thiết bị tới
cùng một thời điểm; hạn mức mở khóa mỗi ngày, Pause và lockdown cũng là chung.

**Phần chung** (`SharedState.of(world)`): cấu hình block (bỏ `state`), mọi `ChecklistItem`,
credit, session, lockdown, `pause`, `lastPauseEpochDay`, `settings`, nhật ký mở khóa hôm nay
(`unlockLog`, I28), lượng ALLOWANCE đã dùng hôm nay và lượt dùng liên tục của từng thiết bị
(I19, I32), override đang chạy và nhật ký override hôm nay (I34), nhật ký mở khẩn cấp
(`emergencyLog`, I40), múi giờ mỗi máy tự đặt (`zones`, I54), phút để dành cho cuối tuần
(`bank`, `bankUsed`, I74), giờ Focus và giờ ngủ (`outside`, I76). Chỉ thời gian
**wall** đi qua máy khác: mọi mốc monotonic bị đặt 0 khi chiếu và được neo lại khi nhận (như I8).
**Không** chung qua đây: habit và habit entry (đi qua habit server, §2.5), `done` của habit item
(mỗi máy tự suy từ entry của nó, I36; `spentEpochDay`/`spentAmount` thì chung), tiến độ timer
HABIT, foreground, `appliedShield`, override đang chờ (`pendingOverride`), focus run (`focus`, I37),
nới lỏng settings từ máy khác đang chờ ở đây (`seenSettings`, I57; `settings` chiếu đi là bản như đã đến),
sửa nới lỏng đang đợi tới sáng mai (`pendingEdits`, `pendingSettings`, I61), app thuộc từng loại ở điện thoại này (`categoryApps`, I67),
app đang gọi (`callPkg`, I68), lần gần nhất một block chỉ theo dõi đáng lẽ đã chặn (`wouldRuns`, I63),
kênh và video ở trang trước mặt và lần xem nốt đang chạy (`foregroundChannels`, `video`, `finishing`,
I71, I72; lần đã cho trong ngày thì chung, qua allowance).

**Một vòng đồng bộ:** đọc bản của server → `SharedStateMerged(base, remote)` → engine trộn **ba
chiều** bản chiếu hiện tại với `remote`, so với `base` (bản hai bên đã thống nhất lần trước; null ở
lần đầu) → đẩy kết quả lên kèm `If-Match`; bị 412 thì làm lại. Khóa chỉ một bên đổi so với `base`
lấy bên đó (kể cả xóa — nên credit đã dùng ở máy kia không sống lại, I26). Hai bên đổi khác nhau:

| Khóa | Bên thắng |
|---|---|
| session | kết thúc muộn hơn; một bên xóa, bên kia thay bằng cái mới → cái mới; cùng một session (cùng `startedAtWall`) → `usedMs` lấy max theo từng thiết bị (I41) |
| credit | kiếm sớm hơn; một bên xóa (đã dùng / hết hạn) → xóa |
| lockdown | kết thúc muộn hơn; một bên xóa → bên còn |
| pause | bắt đầu sớm hơn; một bên null → bên còn; `lastPauseEpochDay` lấy lớn hơn |
| block | `editedAtWall` muộn hơn; sửa vs xóa → giữ bản sửa (chặt hơn). Bản muộn hơn mà nới lỏng (`BlockEdits.loosens`), làm lúc khóa của bên kia đang giữ (`setAtWall ≤ editedAtWall < untilWall`) mà máy sửa chưa biết khóa đó (offline) → bị từ chối như lúc sửa có khóa, bản bên kia đứng (I39). `checklistEditedAtWall` lấy muộn hơn, bản nào thắng cũng vậy: checklist trộn riêng. **Hai bản mà mỗi bản đều nới lỏng bản kia** ở một chỗ nào đó, khi một khóa đang giữ: cả hai máy làm ra cùng một block, lấy ở từng luật bên chặt hơn (`BlockEdits.strictest`; checklist: mọi mục của cả hai), vì lấy trọn bản nào cũng là một lần nới lỏng bên kia từ chối, và hai máy đẩy qua đẩy lại tới khi khóa hết. Khác loại block thì không ghép được, giữ như cũ |
| checklist item | cấu hình theo bên đổi (remote nếu cả hai); `done` = OR; `spentEpochDay` = max; `spentAmount` theo `spentEpochDay` lớn hơn, cùng ngày → max; sửa vs xóa → giữ. Một bên đổi checklist của một block (thêm, bỏ hay sửa mục, không phải tick: `Block.checklistEditedAtWall`, đóng dấu lúc sửa, `BlockEdits.stamped`) theo cách nới lỏng so với `base` (`itemsLoosen`), lúc khóa của bên kia đang giữ mà máy đó chưa biết (như hàng block) → thay đổi đó bị từ chối: checklist của block về như `base`, mục bị xóa quay lại, còn tick và phần đã tiêu của bên đó trên các mục vẫn tính (I39). Mục không có mốc giờ riêng, và mục đã xóa không để lại gì, nên mốc là của block |
| settings | từng trường: `dailyCapMs`, `skewToleranceMs`, `overrideGrantMs`, `overridesPerDay` lấy nhỏ hơn; `unlockWarningMs`, `overrideWaitMs` lấy lớn hơn; `overridePhrase` lấy cái dài hơn; `showClock` lấy `false` |
| `unlockLog` | ngày lớn hơn thắng cả; cùng ngày → hợp, mỗi khóa lấy max |
| allowance (mọi block `hasLimit`, I44) | theo (block, thiết bị): ngày mới hơn; cùng ngày → `ms` lớn hơn, rồi `atWall` muộn hơn (bản ghi mang theo lượt liên tục, I32). Ngày chưa bắt đầu theo đồng hồ máy đang trộn (`dayStartWall > now_wall`: đồng hồ máy kia chạy trước) thua mọi ngày đã bắt đầu |
| override | kết thúc muộn hơn; một bên xóa → bên còn (như lockdown) |
| `overrideLog` | như `unlockLog`: ngày lớn hơn thắng; cùng ngày → hợp |
| `settings.blockOtherBrowsers` | OR: bên chặt hơn (I49). Mọi settings: kết quả trộn nới lỏng thì chờ 60 s ở máy nhận (I57) |
| `block.lock` | trộn riêng, bất kể bản block nào thắng: `setAtWall` muộn hơn (đặt khóa và mở khẩn cấp đều đóng dấu lúc làm) (I39); nhưng khóa thắng mà kết thúc sớm hơn một khóa đang giữ (ở `base` hay một bên) thì phải là lần mở khẩn cấp thật, không thì khóa đang giữ đứng (xem dưới bảng) |
| `emergencyLog` | hợp, không bao giờ bớt (I40) |
| `loosenLog` | theo khóa, ba chiều: mục không bao giờ đổi, chỉ thêm, hay bị máy nào cũng bỏ khi quá 7 ngày (I62) |
| `carry` | theo block: ngày lớn hơn (ngày chưa bắt đầu ở đây thua); cùng ngày → số nhỏ hơn (I65). Block đã mất hay không còn mang phút sang thì bỏ |
| allowance, phần mới | bản ghi mang theo phút từng target (`targets`, I64) và phút nghỉ dần (`windStartWall`, `windMs`, I66). Bằng `ms` và số lần mở thì so tiếp tổng `targets`, rồi lần nghỉ dần muộn hơn, rồi `windMs`: các số này chỉ tăng trong ngày, nên hai máy luôn chọn cùng một bản và các vòng dừng lại. Target mở ra mà chưa tốn phút nào (0 ms) không được chiếu; hai bản vẫn bằng nhau mọi số mà khác `targets` thì lấy theo thứ tự chữ của `targets`, để máy nào cũng chọn cùng một bản |
| `zones` | theo thiết bị: `atWall` muộn hơn; không bao giờ bớt, nên máy mất world lấy lại múi giờ của nó (I54) |
| allowance, lần xem nốt | bằng mọi số trên thì `finishedAtWall` muộn hơn (I72), trước `atWall` |
| `bank`, `bankUsed` | theo khóa, ba chiều: mục không bao giờ đổi, chỉ thêm, hay bị máy nào cũng bỏ khi quá `BANK_KEEP_MS` (I74) |
| `outside` | theo khóa, ba chiều; hai bên đổi → bắt đầu sớm hơn, kết thúc muộn hơn; một bên xóa, bên kia đổi → bản đổi. Mục của `base` đang chạy theo đồng hồ máy đang trộn không bị bỏ hay rút ngắn, kể cả khi chỉ một bên đổi (I76) |

**Khóa giữ cả thay đổi một bên** (I39). Dữ liệu của laptop và bản trên server sửa tay được (dừng
daemon, sửa `world.json` rồi chạy lại; hay `curl` với mật khẩu đồng bộ), còn dữ liệu của điện thoại
thì không, nên điện thoại là nơi giữ lời hứa của khóa. Vì vậy một thay đổi **chỉ một bên** làm cũng
được xét, ở mọi máy và cả hai chiều, như hàng block ở bảng trên xét thay đổi hai bên:

- Block mà khóa trong `base` (khóa hai bên đã cùng biết) còn giữ theo đồng hồ máy đang trộn
  (`BlockEdits.locked`): bản của một bên đã đổi mà nới lỏng nó (`BlockEdits.loosens`, so cấu hình,
  khóa xét riêng ở dưới), hay xóa nó, bị từ chối: block về như `base` (giữ khóa và
  `checklistEditedAtWall` của bên đó). Checklist của nó cũng vậy: bên đó đổi checklist theo cách nới
  lỏng (`itemsLoosen`, cả xóa block) thì checklist về như `base`, còn tick và phần đã tiêu vẫn tính
  (như hàng checklist item). Bản của bên kia đứng, và máy này đẩy lại kết quả.
- Mở block khác (I6, §2.3) cũng vậy: một block `HABIT` mà một bên tạo, hay đổi (cấu hình hay
  checklist), so với `base` để unlock của nó mở thêm target của một block `HABIT` đang khóa như trên
  (`BlockEdits.opens`, so với các block của `base`) bị từ chối: block mới bị bỏ cùng checklist của
  nó, block đã có về như `base` (giữ khóa của bên đó; checklist về như `base` chỉ khi nó bị nới
  lỏng). Hai form đều từ chối lần lưu đó; chỉ bản sửa tay mới có nó, hay một máy làm nó lúc mất
  liên lạc, trước khi biết block kia bị khóa.
- Khi đó **điện thoại quyết định**, để hai máy không sửa qua sửa lại nhau tới hết khóa. Laptop nhận
  block mở block khác từ server (điện thoại đã cho qua; bản sửa tay thì vòng sau của điện thoại trả
  lại). Nó tự bỏ thứ của nó mà điện thoại sẽ từ chối (mở một block đang khóa, hay `HARDCORE` đang
  chặn, trong bản của server), và khi điện thoại đã từ chối thì nhận bản của điện thoại, kể cả khi
  block bị từ chối đó đang khóa (`refusedByPhone`). Điện thoại xét phần này trước khi ghép luật hai
  bên (`strictestOf`), kẻo thứ bị từ chối lọt qua như của chính nó.
- Chỉ **điện thoại** nới lỏng được block `HARDCORE` (nó hỏi mật khẩu; trang laptop gửi việc đó sang
  điện thoại) và tăng `dailyCapMs` (chỉ điện thoại có chỗ đặt nó). Nên bên không phải điện thoại (ở
  điện thoại: bản của server; ở laptop: bản của chính nó, `world.json`, cả lúc khởi động; theo
  `World.deviceKind`) mà nới lỏng, xóa, nới lỏng checklist hay mở qua block khác (I6) một block
  `HARDCORE` trong `base` thì bị từ chối như với khóa ở trên, và `dailyCapMs` lớn hơn của `base` về
  như `base`. Lockdown không đang chạy, và block chỉ theo dõi (I63), thì sửa tự do, như ở cả hai form;
  trừ khi trong lúc đó bên kia đã cho block ấy chặn lại. Laptop vẫn nhận các thay đổi
  này từ server: điện thoại đã làm, hay là bản sửa tay trên server mà vòng sau của điện thoại trả lại.
- Trừ khi bên đó đã **mở khẩn cấp** khóa ấy (I40): khóa của nó có `untilWall == setAtWall`,
  `setAtWall` không sớm hơn khóa đang giữ, và `emergencyLog` có `"blockId@setAtWall"` trong
  `Defaults.EMERGENCY_UNLOCKS` mục đầu của nó (theo giờ, rồi theo khóa): thêm mục vào nhật ký không
  tạo thêm lần mở nào. Sau lần mở đó mọi sửa đã qua guard ở máy đó.
- Khóa, bất kể bản block nào thắng: khóa kết quả (theo bảng) mà kết thúc sớm hơn khóa đang giữ dài
  nhất trong `base`, bản này và bản kia, và không phải lần mở khẩn cấp như trên, thì khóa đang giữ
  đứng. Vậy hai khóa đặt lúc offline thì khóa dài hơn thắng, và một khóa "đặt sau" bịa ra không bỏ được
  khóa thật. Hàng block (bản muộn hơn mà nới lỏng, lúc khóa của bên kia đang giữ) xét theo khóa này.
- Mốc giờ từ tương lai không thắng: trước khi trộn, `editedAtWall`, `checklistEditedAtWall` và
  `lock.setAtWall` (ở `base` và hai bên) lớn hơn `now_wall + Defaults.FUTURE_STAMP_MS` (2 phút) được
  đọc thành mốc đó.

Laptop còn xét điều này lúc khởi động, trước khi chặn gì: world đọc từ đĩa được trộn với
`shared-base.json` như một vòng mà server không đổi gì (`SharedStateMerged(base, base)`), nên sửa
`world.json` lúc daemon dừng không qua được khóa, kể cả khi không có mạng. Settings chung cũng vậy:
sửa nới lỏng (`BlockEdits.settingsLoosen`) trong `world.json` lúc daemon dừng đã bỏ qua 60 s chờ của
trang, nên về như `base` (`BlockEdits.settingsNoLooserThan`); sửa trên trang lúc không mạng mà chưa
gửi thì mất theo. Lần nới lỏng từ máy khác đang chờ ở đây (I57) lấy từ `shared-base.json`. Test:
`SharedStateTest.locks_*`, `SharedStateTest.hardcore_onlyThePhoneLoosensAHardcoreBlockOrRaisesTheDailyLimit`,
`i39_aOneSidedLooseningByTheLaptopOrTheServerIsRefused`.

Bản ghi allowance chỉ được thêm, không bị xóa khi trộn (trừ bản ghi của một máy đã đi, xem dưới), nên máy chủ của bản ghi phải tự thay nó: mỗi
máy **luôn** chiếu bản ghi của chính nó cho mọi block `hasLimit` có `progress`, kể cả khi chưa dùng
(0 ms), để ngày mới của nó thắng bản của hôm trước mà máy kia còn giữ. Khi nhận, bản ghi của chính
máy này trên server mà "lớn hơn" bản của nó (cùng thứ tự như bảng trên: ngày, `ms`, `atWall`; ví dụ
dữ liệu máy này bị mất) thì được nhận vào `progress` và `runs` của nó, trừ bản của một ngày chưa bắt
đầu ở đây (đồng hồ máy này từng chạy trước). Hai điều này để hai máy luôn
thống nhất được: không bao giờ có một bản ghi mà một máy cứ thêm lại và máy kia cứ bỏ đi, đẩy qua
lại mãi (đã xảy ra ngày 2026-11-05 với bản ghi 0 ms của laptop; và với bản ghi "ngày mai" của một
laptop khởi động với đồng hồ nhanh 11 giờ, thắng mọi vòng tới tận ngày đó, nên phần đã dùng hôm nay
không bao giờ được tính).
Chỉ chiếu bản ghi của những block còn có và có hạn mức: bản ghi của một block đã xóa (hay đã bỏ hạn
mức) thì không máy nào chiếu nữa, kể cả bản của máy khác, nên nó rời server sau một lần ghi. Trước
đó mỗi máy giữ bản của máy kia mà bỏ bản của chính nó, và hai máy ghi qua lại mỗi phút (thấy ngày
2026-12-12). Test: `SharedStateTest.allowance_aDeletedBlocksReportsGoAndTheDevicesSettle`,
`allowance_reportsOfABlockGoneBeforeThisDeviceCameAreDroppedToo`.

**Bản trên server tách những gì xrnrule trước 0.12 vứt đi** (`SharedState.toServer`, `asSent`, `fromServer`).
Máy cũ không đếm phút của một block chỉ có hạn mức riêng từng target (I64) hay phút nghỉ dần (I66), và
không biết giữ một block không phải `LOCKDOWN` (I69): thấy chúng trong `allowance` và `lockdowns` thì nó
bỏ ra và ghi lại, máy mới thêm vào, hai máy ghi qua lại chừng nào cả hai còn chạy. Vì vậy trên server các
bản ghi đó nằm ở `moreUse` và `holds`, hai field máy cũ không đọc; máy mới gộp lại khi đọc, nên trong máy
(`World`, phép trộn, `base`) vẫn chỉ có một `allowance` và một `lockdowns`. Block có ở cả hai chỗ (máy cũ vừa
cho nó hạn mức) thì theo từng thiết bị lấy bản mới hơn. Trang trạng thái, server và hub đọc cả hai chỗ.
Luật mới nào làm máy cũ bỏ đi thứ nó vẫn biết đọc cũng phải đi theo cách này. Test:
`RulesThatStayTest.anOlderDeviceAndANewerOneStopWritingToEachOther`, `useInBothPlacesKeepsEachDevicesNewer`.

**Máy đã đi** (cài lại, id mới): bản ghi của một máy mà ngày (`dayStartWall`) sau ngày mới nhất của
block đó quá 30 ngày (`Defaults.GONE_DEVICE_MS`) thì bỏ khi trộn. Ngày mới nhất chỉ tính trong những
ngày đã bắt đầu theo đồng hồ máy đang trộn, như bảng trên. Máy còn dùng thì ngày nào cũng chiếu bản ghi
của nó (kể cả 0 ms), nên không bao giờ sau xa thế; bản ghi đã bỏ cũng không còn tính gì: chỉ ngày hôm nay
mới tính (I19), lượt liên tục và nghỉ bắt buộc của nó đã qua lâu. Xét theo chính các bản ghi, nên mọi
máy bỏ như nhau và không đẩy qua lại. Test: `SharedStateTest.allowance_aGone*`.

Cũng vậy với `unlockLog` và `overrideLog`: khi nhận, ngày của bản đã trộn mà chưa bắt đầu ở đây
(`unlockEpochDay`/`overrideEpochDay` lớn hơn hôm nay theo đồng hồ máy này) thì máy này giữ ngày và
log của nó, và đẩy lại bản đó. Không thế thì bản "ngày mai" rỗng của một máy chạy trước xóa các lần
mở khóa và override của hôm nay, tức là hạn mức ngày (I9) và số override mỗi ngày (I34) được đặt lại.
Test: `i28_aDayThatHasNotBegunDoesNotForgetTodaysUnlocks`.

Nhận kết quả (I27): credit/session/lockdown/pause mới được neo monotonic theo wall; `state` của
block suy ra lại (có session → `UNLOCKED`, có credit → `EARNED`, không → `ARMED`; mode khác HABIT
luôn `ARMED`); rời EARNED/UNLOCKED theo cách này thì reset như I10; vào `UNLOCKED` theo cách này thì habit item mà máy đã redeem đã tiêu
(`spentEpochDay`/`spentAmount` đổi qua lần trộn) **không** tiêu thêm, còn item nó không tiêu (có thể
nó chưa có entry mới) thì tiêu ở đây như redeem (I24), để một lần tick không trả cho hai lần mở. Sau đó sweep chạy như mọi sự kiện. Test: `SharedStateTest` (bảng trên), I26–I28.

**Điện thoại kiểm lại cái đã kiếm ở máy khác (I55).** Khóa giữ cấu hình, không giữ cái đã kiếm:
credit, session hay tick của tag item viết tay vào `world.json` hay bản trên server mở được block
đang khóa nếu điện thoại cứ nhận. Nên ở điện thoại, credit hay session máy khác làm ra chỉ mở block
**được canh** (`HARDCORE`, đang khóa, hay unlock của nó mở một block như vậy, I6) khi chính điện thoại
chứng được bằng timer, lần đọc thẻ và entry habit của nó; không chứng được thì nó **giữ**: chiếu lên
server y như đến, nên không bao giờ xóa unlock thật của laptop, mà không mở gì ở đây. Unlock redeem ở
laptop mang theo các phần habit nó đã tiêu (`UnlockSession.paid`) để điện thoại so với entry của
mình. Chi tiết ở I55. Laptop vẫn tin bản nó nhận: `world.json` của nó sửa tay được như mọi thứ nó có
thể đem so. Cập nhật laptop trước (để unlock của nó mang `paid`), rồi điện thoại.

**Server lùi lại (I45).** Mỗi lần ghi, `version` của server tăng; base của thiết bị nhớ etag lúc đồng
ý. Một server trả `version` **nhỏ hơn** etag của base (mất `state.json` → `0`, hoặc khôi phục từ bản
sao lưu cũ) không phải là "máy kia đã xóa hết": base bị bỏ và lần trộn chạy như thiết bị chưa từng
đồng bộ (`SharedState.baseFor`), nên block mới hơn server được giữ lại rồi ghi lên, server tự đầy lại.
Giới hạn đã biết: thứ đã xóa sau bản sao lưu sẽ quay lại (chặt hơn, giống §2.5). Server **không bao
giờ** trả tài liệu rỗng thay cho file không đọc được: `state.json` hỏng → 503 và thiết bị giữ nguyên;
chỉ file thật sự chưa có mới là version 0. Server giữ 14 bản sao theo ngày trong `backups/` cạnh
`state.json`; xóa file hỏng thì các thiết bị tự ghi lại, khỏi cần khôi phục tay.

**Thiết bị mất world.** Base chỉ có nghĩa bên cạnh world đã đồng ý với nó. World của máy này không
còn hay không đọc được (hỏng, hay bản app cũ hơn không đọc nổi) thì máy không xóa gì cả: lúc nạp,
trước mọi lần ghi, base bị bỏ theo, và lần trộn đầu chạy như thiết bị chưa từng đồng bộ, nên mọi
block trên server quay về máy này. Không vậy thì vòng đầu coi mọi block thiếu ở đây là đã xóa, cả
block đang khóa (I39), rồi xóa chúng ở mọi máy. Laptop thì giữ base (`world.json` của nó xóa tay
được): lúc khởi động, trước khi chặn gì, nó nhận base như lần đồng bộ đầu (`SharedStateMerged(null,
base)`), nên mọi block hai bên đã đồng ý quay về ngay, cả khi không có mạng, và không gì bị coi là
đã xóa. Xóa cả hai file thì như cài mới.

**Thiết bị chạy bản cũ hơn.** Thiết bị đọc bản của server bỏ qua trường nó không biết rồi ghi lại cả
tài liệu, nên máy chạy xrnrule cũ hơn ghi lại mà thiếu các trường mới. Một bản ghi trong bản của
server (block, mục checklist, `settings`, lượt dùng của một máy...) thiếu trường nào thì người ghi
không biết trường đó, nên không đổi nó: `SharedState.fromServer` lấy trường đó từ base, base không có
bản ghi ấy thì từ bản của máy này. Đọc thành giá trị mặc định thì lần trộn coi đó là sửa: mất khóa
(I39), giới hạn số lần mở về 0 (I52). Bản ghi có mốc bắt đầu (`startedAtWall`, `earnedAtWall`,
`dayStartWall`, `setAtWall`) mà mốc khác thì là bản ghi khác, không lấy gì từ bản cũ. Mục thiếu trong
một map vẫn là đã xóa. Bản của server thiếu những gì máy này biết thì máy ghi lại.

### 2.5 Habit server: danh sách habit chung

Habit và entry đi qua **habit server** (`xrnloop-sync`, trước là server của xrnloop), không qua
`xrnrule-sync`: mỗi habit và mỗi (habit, ngày) là một bản ghi riêng có `mtime` và `seq` của server,
và người viết sau thắng theo từng bản ghi. xrnloop và web app habit cũng ghi
vào đây theo cách đó. xrnrule thì ghi kèm `baseSeq` (bản nó dựa vào): server chỉ nhận nếu đó vẫn
là bản đang lưu, không thì trả bản mới hơn để trộn lại (I38). Server giữ các trường mà người viết
không gửi (`icon`, `timer` mà xrnloop không biết).

**Một vòng:** đọc các bản ghi mới hơn `World.habitSyncSeq` (theo trang) → `HabitServerPulled` (engine
trộn từng bản ghi, I38) → đẩy mọi bản ghi `dirty` kèm `baseSeq` → `HabitServerPushed` (bản được
nhận thì sạch, bản bị từ chối thì trộn lại) → còn `dirty` thì đẩy lại (có giới hạn số lần). Lớp
ngoài chọn lúc chạy; engine chỉ nhận hai sự kiện đó. Ngày gửi lên là ngày habit (`YYYY-MM-DD`).

**Server lùi lại** (khôi phục từ bản sao lưu): server có một `epoch` (số ngẫu nhiên, lưu cùng dữ liệu).
Máy gửi kèm `epoch` nó biết; máy nào đã đọc quá `seq` của server (`since > seq`) mà vẫn cùng `epoch` thì
server đổi `epoch` mới, nên **mọi** máy đều biết, kể cả máy mà `seq` server đã vượt lại (do máy khác gửi
lại bản bị mất). `World.habitServerEpoch` khác `epoch` server trả (hoặc server không có epoch mà trả `seq`
nhỏ hơn số máy này đã đọc) → lớp ngoài
đọc lại **toàn bộ** từ 0 rồi gửi một `HabitServerPulled(full = true)` với mọi bản ghi; engine trộn
như thường, trừ: bản ghi sạch mà máy này đã thấy ở `seq` lớn hơn bản server giờ có (server mất bản đó
khi khôi phục) → giữ bản ở máy này, `dirty`, `seq` = của server (để đẩy lại thắng), và bản ghi máy này
có mà server không có → `dirty`, `seq = 0` (đẩy lại); tombstone mà server không có habit → bỏ. Rồi
`habitSyncSeq = seq` của server (có thể nhỏ hơn trước). Giới hạn đã biết: habit xóa sau bản sao lưu
mà server đã nhận lệnh xóa thì hiện lại (máy không giữ tombstone đã gửi); xóa lại là xong. **Mất file entry ở máy này** (hỏng, bị xóa):
`habitSyncSeq = 0`, đọc lại hết.

---

## 3. Bất biến (mỗi cái = 1 test)

| # | Bất biến | Test skeleton |
|---|---|---|
| **I1** | `EarnedCredit.expiresAtWall == earnedAtWall + creditTtlMs` (mặc định 2h; dùng wall clock để sống qua reboot, mono chỉ để soát tamper như I3). Ở EARNED, khi `now_wall ≥ expiresAtWall` → engine tick đưa về ARMED. | `earn → advance clock 2h → tick → assert ARMED` |
| **I2** | Countdown UNLOCKED tính bằng `now_mono - session.startedAtMonotonic`, **không** dùng wall clock. | `redeem → giữ nguyên mono, đẩy wall +10h → tick → vẫn UNLOCKED` |
| **I3** | Nếu `(now_wall - session.startedAtWall) < (now_mono - session.startedAtMonotonic) - SKEW_TOLERANCE_MS` → tamper → UNLOCKED → ARMED ngay. `SKEW_TOLERANCE_MS = 5_000`. | `redeem → wall lùi 1h, mono +1phút → tick → ARMED, reason=TAMPER` |
| **I4** | `HabitProgress.accumulatedMs` chỉ tăng khi `foregroundPackage ∈ countedPackages` (= `trigger.habitPackages` nếu khác rỗng, không thì `block.targetPackages` — xem I16) **và** timer đang chạy (riêng `habitPackages` khác rỗng thì không cần bấm chạy, I16), block đang ARMED. Shield đang hiện vẫn được cộng: TIMER không có `habitPackages` chính là "chờ N phút trước màn chặn". Khi app đếm giờ rời foreground → ngừng cộng. | `feed foreground events: target 10s, other 10s, target 10s → accumulated == 20s` |
| **I5** | Trong lúc ARMED (kể cả khi timer đang chạy / đang tick to-do) `shieldState(block) == ON`. | `mọi trạng thái ARMED/EARNED → shieldOn == true; chỉ UNLOCKED → false` |
| **I6** | `isAppUnlocked(pkg) == blocks.any { pkg ∈ it.targets && it.state == UNLOCKED }`. Một block `UNLOCKED` mở target cho block `HABIT` khác khi hai block gọi tên nó giống nhau (cùng app, cùng loại app, hay cùng phủ site đó: `World.opensFor`, I67). Vậy block `HABIT` mới (hay sửa) phủ chung target với block khác là nới lỏng block kia (§2.3, `BlockEdits.opens`). Với site: mỗi domain được hỏi ở mọi block phủ nó, nên unlock của block trên cả site cũng mở trang con hay subdomain mà block `HABIT` khác nêu, và unlock của block trên trang con mở đúng trang đó dù block kia phủ cả site (thành ngoại lệ trong `ShieldPlan`), không mở phần còn lại. Block chặn theo giờ hay hạn mức thì không đổi. | `2 block cùng phủ pkg, 1 UNLOCKED 1 ARMED → isAppUnlocked == true` `i6_anUnlockOpensASiteAndItsOwnPageAlike`, `i46_thePlanAndTheBlockersAgreeOnNestedSites`. |
| **I7** | Engine không bao giờ trả về "shield changed" trước khi `PersistPort.save()` được gọi cho state mới. Áp dụng cho **cả tick/untick ChecklistItem**. | test dùng fake `PersistPort` ghi lại thứ tự call; assert save trước shield-callback |
| **I8** | `rebuild(fromStorage)` tái tạo đúng trạng thái + tính lại credit/session theo mono hiện tại; `shieldPlan()` được gọi *trước* khi phát signal "UI ready". | `persist EARNED gần hết hạn → rebuild sau 2h1phút → ARMED` |
| **I9** | `redeem` bị từ chối nếu `committed + amount > dailyCapMs` (mặc định 60 phút), với `committed = usedToday + Σ durationMs` của mọi session **đang mở** (mỗi session đang mở giữ chỗ trọn độ dài của nó, kể cả session tự điều tiết I41: không thế thì mở nhiều block cùng lúc sẽ vượt hạn mức), (ở điện thoại cả session từ máy khác nó đang giữ, I55), và `usedToday = dailyUnlockUsedMs + Σ unlockLog` của ngày `dailyUsageEpochDay` (0 nếu là ngày khác; `dailyUnlockUsedMs` chỉ còn cho dữ liệu cũ, xem I28). **Trước 04:00 giờ local** (`Defaults.EVENING_ENDS_HOUR`), `committed` cộng thêm các lần mở khóa **bắt đầu hôm qua** (`World.eveningLog`, cùng khóa với `unlockLog`, chia sẻ giữa các máy, mỗi máy tự bỏ những lần cũ hơn): nửa đêm nằm giữa một buổi tối, nên hạn mức dùng hết lúc 23 giờ không được đầy lại lúc 0 giờ. Lần mở sau nửa đêm vẫn tính cho cả ngày mới. Block ở lại EARNED. | `dailyUsed=58phút, credit=5phút, cap=60 → redeem → vẫn EARNED, reason=CAP_REACHED`; `i09_openUnlocksCountTowardCap`: ba block 30 phút, cap 60, mở hai cái → cái thứ ba bị từ chối |
| **I10** | Bất kỳ transition nào về ARMED → `HabitProgress` reset (0 / windowStart=today) **và** mọi `ChecklistItem.done=false`, `doneAtMonotonic=null`. | `checklist 3/3 done → EARNED → creditExpired → ARMED → assert 0/3 done` |
| **I11** | CHECKLIST đủ ngưỡng ⟺ `doneCount ≥ (requiredAmount==-1 ? size : requiredAmount)` và `size > 0`. Checklist rỗng không bao giờ đủ ngưỡng. | bảng: (size,req,done)→expected; gồm ca size=0 |
| **I12** | `toggleItem(itemId, done)` khi block ở EARNED hoặc UNLOCKED là **no-op** (không đổi state, không đổi `done`). Chỉ có tác dụng ở ARMED. (Habit item không toggle được; bỏ tick habit ở EARNED thì xem I36.) | `EARNED → toggleItem(false) → item vẫn done, state vẫn EARNED` |
| **I13** | `windowStart` của `HabitProgress` là **đầu ngày local** (00:00 theo `ZoneId` thiết bị). "Day rollover" so sánh `localDate(now_wall) != localDate(windowStart)`. Block nào cũng có `HabitProgress`: block chưa có (mới tạo, hay nhận từ máy khác) được sweep tạo cho, `windowStart` = hôm nay, không thì tick của nó không bao giờ qua ngày. Sang ngày mới khi block đang `UNLOCKED`: unlock chạy tiếp, nhưng phần đếm của hạn mức (phút, lượt mở, phút từng target) bắt đầu lại cho ngày mới, nên dùng sau nửa đêm tính vào ngày mới. | `windowStart = hôm qua 23:59 → tick lúc 00:01 hôm nay → ARMED + reset` `i13_useAfterMidnightInAnUnlockIsTheNewDays`. |
| **I14** | Nếu `trigger.type == CHECKLIST` mà block **không có** ChecklistItem nào → block coi như **không hợp lệ để ARMED-đủ-ngưỡng**; UI phải chặn tạo block kiểu này. Engine: `triggerMet` trả false. | `checklist rỗng → triggerMet == false mãi mãi` |
| **I15** | `trigger.type == COMBINED`: `triggerMet` theo `combineMode` — `AND` cần `timerMet && checklistMet`, `OR` cần `timerMet \|\| checklistMet`, bất kể thứ tự hoàn thành (tick checklist trước hay chạy hết timer trước đều được). Cả hai đường dẫn hoàn thành (toggle checklist item, timer tick) đều phải gọi `triggerMet` theo cùng công thức này. | `i15_combinedAndRequiresBoth`: chỉ xong checklist hoặc chỉ xong timer → vẫn ARMED; xong cả hai (theo bất kỳ thứ tự nào) → EARNED. `i15_combinedOrRequiresEither`: xong một trong hai → EARNED ngay. |
| **I16** | Khi `trigger.habitPackages` khác rỗng, timer đếm giờ theo tập này thay vì `block.targetPackages` — app Target vẫn bị chặn như thường, nhưng ở trong Target **không** cộng giờ; phải ở trong một app thuộc `habitPackages` mới cộng. Không cần bấm Bắt đầu (từ 0.15.1): mở app đó là đã đếm; trước đây quên bấm thì học 15 phút không được phút nào. Khi `habitPackages` rỗng, hành vi quay về đếm giờ trong `targetPackages` (tương thích ngược). | `i16_habitPackagesOverridesTargetForAccrual`: habitPackages={"com.habit"}, ở trong target 10s → accumulated==0; chuyển sang com.habit 10s → accumulated==10s. `i16_emptyHabitPackagesFallsBackToTarget`: habitPackages rỗng → hành vi y hệt TIMER cũ. |
| **I17** | `block.targetPackages` (và `trigger.habitPackages`) có thể chứa nhiều hơn một package; mọi test thành viên (shield, accrual) là OR trên tập — ở trong *bất kỳ* app nào trong tập đều tính. | `targetPackages={"a","b"}` → cả hai đều bị chặn cùng lúc bởi một block; foreground chuyển a→b→a cộng dồn giờ ở cả hai. |
| **I18** | Website target: `ShieldPlan.blockedSites` chứa các tên miền target đang bị chặn (tính như package, theo I6/I22). Foreground "ở trong target" ⟺ `foregroundPkg ∈ targetPackages` **hoặc** `foregroundSite` khớp (theo luật hậu tố ở §1) một phần tử của `targetSites`. Mọi accrual dùng đúng phép thử này. | `i18_siteTargetBlocksAndMatchesSubdomains`: block site `youtube.com` → `blockedSites` chứa nó; `m.youtube.com` khớp, `notyoutube.com` không khớp. `i18_timerAccruesOnTargetSite`: TIMER chặn `youtube.com`, foreground là trình duyệt ở `m.youtube.com` 10s → accumulated == 10s; cùng trình duyệt ở site khác → không cộng. |
| **I19** | `ALLOWANCE`: thời gian foreground trong target được cộng vào `progress.accumulatedMs` của ngày local hiện tại, **chỉ khi target đó không đang bị chặn** (không trừ hạn mức khi đang nhìn shield), và không vượt quá `dailyAllowanceMs`. Đang chặn ⟺ đã dùng ≥ hạn mức, với "đã dùng" = phần của máy này **cộng** phần các thiết bị khác đã báo cho cùng ngày (`otherAllowance`, §2.4). Qua ngày mới (I13) → về 0, hết chặn. | `i19_allowanceBlocksOnceUsedUp`: hạn mức 10 phút, ở target 9 phút → chưa chặn; thêm 2 phút → chặn, accumulated == 10 phút. `i19_allowanceResetsAtDayRollover`. `i19_allowanceCountsOtherDevices`: máy khác đã dùng 7 phút hôm nay, máy này 4 phút → chặn; phần của hôm qua không tính. `i19_aStaleUseOfThisDeviceSettles`: bản ghi hôm qua của laptop còn ở điện thoại, laptop sang ngày mới chưa dùng → sau vài vòng không máy nào còn phải ghi. `i19_thisDevicesUseComesBackFromTheServer`: laptop mất tiến độ hôm nay → nhận lại phần đã dùng từ server, rồi hai bên ngừng ghi. |
| **I20** | `SCHEDULE`: đang chặn ⟺ `scheduleActive` (ngày trong `activeDays` và giờ trong `activeWindow`; window có `start > end` là vắt qua nửa đêm). Window vắt qua nửa đêm **thuộc về ngày nó bắt đầu**: phần sau 00:00 xét ngày hôm trước có trong `activeDays` không. Không có cách mở khóa; chỉ thời gian trôi. | `i20_scheduleBlocksOnlyInsideWindow`: window 09:00–17:00 → 08:59 không chặn, 09:00 chặn, 17:00 hết chặn; window 22:00–06:00 chặn lúc 23:00 và 05:00. `i20_overnightWindowBelongsToItsStartDay`: chỉ Thứ Sáu 23:00–07:00 → chặn Thứ Bảy 02:00, không chặn Thứ Sáu 02:00. |
| **I21** | `LOCKDOWN`: `StartLockdown` tạo `Lockdown{startedAtMonotonic=now_mono, startedAtWall=now_wall, durationMs=block.lockdownMs}` (no-op nếu đang chạy). Còn lại = `durationMs − (now_mono − startedAtMonotonic)` — chỉnh **wall** clock không rút ngắn được. Hết giờ → sweep xóa Lockdown, hết chặn. Rebuild (I8) re-anchor `startedAtMonotonic` từ delta wall như UnlockSession. | `i21_lockdownIgnoresWallClockAndEnds`: start 1h → đẩy wall +5h, mono +1 phút → vẫn chặn; mono tới 1h → hết chặn, Lockdown bị xóa. |
| **I22** | Gộp: target bị chặn ⟺ có block `ALLOWANCE`/`SCHEDULE`/`LOCKDOWN` phủ nó **đang chặn**, **hoặc** (có block `HABIT` phủ nó, không cái nào `UNLOCKED`, và ít nhất một cái `enabled && scheduleActive`). Unlock của HABIT **không** gỡ được chặn của các mode kia. I6 vẫn đúng cho phần HABIT. | `i22_habitUnlockDoesNotLiftStrictBlock`: cùng target, HABIT ở UNLOCKED + SCHEDULE đang trong giờ → vẫn chặn; ngoài giờ → không chặn. |
| **I23** | Habit item (`habitId != null`): `ToggleChecklistItem` trên nó là **no-op**. Ngày của item `d` = ngày habit hôm nay (`TODAY`) hoặc hôm qua (`YESTERDAY`). Lượng của item trong ngày `d`: habit `CHECK` → 1 nếu entry ngày `d` là `YES_MANUAL`, hoặc `countsGoal` và luật tự điền của Loop (`LoopRules.computeEntries`, chỉ với `freqNum/freqDen < 1`) cho `YES_AUTO` ở ngày `d`; không thì 0 (`SKIP` = 0). Habit số `AT_LEAST` → `max(0, value)` cộng phần đang chạy của focus run nếu run thuộc ngày `d` (I37). `AT_MOST` → không bao giờ xong. Sweep đổi linked item cũ (`externalHabitId`) thành habit item: `habitId = externalHabitId`, giữ `linkedDay`, `countsGoal`, `spentEpochDay` (`spentAmount = 1` nếu có). | `i23_manualToggleIgnoredOnHabitItem`, `i23_yesterdayItemCountsYesterdaysTick`, `i23_goalItemCountsAutomaticTicks`, `i23_dayStartsAtTheTrackersHour`, `i23_linkedItemsBecomeHabitItems`. |
| **I24** | Redeem (`EARNED → UNLOCKED`) tiêu đúng **một phần mở khóa** `u` (I36) của mọi habit item có `available ≥ u`, tính từ entry chứ không theo `done` (block nhận `EARNED` từ máy khác chưa từng được tính item ở máy này): `spentAmount = spentOn(d) + u`, `spentEpochDay = d` (ngày của item, I23); phần dư tính cho lần sau. Ghi lúc redeem chứ **không** lúc earn: credit hết hạn (I1) hoặc user hủy khi chưa dùng thì chưa tiêu gì, kiếm lại được ngay. Về ARMED (I10) giữ `spentEpochDay`/`spentAmount`. Sang ngày habit mới thì kiếm lại được; tick buổi tối không trả lại lần nữa sau nửa đêm nếu ngày habit chưa sang. "Xong hôm nay" (`usedToday`): số item còn trả được hôm nay (mọi item trừ dấu tick đã tiêu) ít hơn số trigger cần; không bao giờ khi timer một mình còn mở được (`COMBINED`+`OR`). | `i24_checkOpensEachBlockOncePerDay`, `i24_expiredCreditDoesNotSpend`, `i24_nextDayCanEarnAgain`, `i24_eveningTickDoesNotPayAgainAfterMidnight`, `i24_yesterdayItemSpendsYesterdaysTick`, `i24_redeemSpendsOneUnitAndKeepsTheRest`, `i24_oneSpentCheckAmongAllNeededIsDoneForToday`, `i24_minutesInItsAppsCanStillOpenIt_soItIsNotDoneForToday`. |
| **I25** | `StartPause(durationMs)` tạo `Pause{startedAtMonotonic, startedAtWall, durationMs}` và ghi `lastPauseEpochDay = today`; no-op nếu đang nghỉ hoặc hôm nay đã nghỉ. Trong lúc nghỉ, các block `SOFT` không phải `LOCKDOWN` coi như không chặn (bỏ khỏi phép gộp I22); block `HARDCORE`, lockdown và block đang khóa (I50) vẫn chặn. Còn lại = `durationMs − (now_mono − startedAtMonotonic)` như I21; hết giờ → sweep xóa `Pause`; `EndPause` xóa ngay. Rebuild (I8) re-anchor như Lockdown. Accrual ALLOWANCE vẫn cộng lúc nghỉ (đó là dùng thật). | `i25_pauseLiftsSoftBlocksOnly`, `i25_pauseEndsAndIsOncePerDay`, `i25_pauseSurvivesRebootViaWallDelta`. |
| **I26** | `SharedStateMerged(base, remote)` trộn ba chiều (§2.4): khóa chỉ một bên đổi so với `base` lấy giá trị bên đó, kể cả khi bên đó **xóa** khóa; hai bên đổi khác nhau → theo bảng §2.4. Credit đã dùng hay hết hạn ở một máy không bao giờ sống lại vì máy kia chưa biết. | `i26_creditUsedElsewhereIsNotResurrected`: base có credit, remote đã redeem (bỏ credit, thêm session) → máy này UNLOCKED, không còn credit. `i26_offlineDoubleRedeemKeepsLaterSession`. `i26_sessionEndedElsewhereEndsHere` (vd máy kia phát hiện tamper). |
| **I27** | Nhận trạng thái chung: mốc monotonic mới = `now_mono − (now_wall − startedAtWall)` (không báo tamper giả: mốc ở tương lai tới `CLOCK_LEAD_MS` = 60 s, đồng hồ máy kia chạy nhanh, giữ nguyên phần âm; xa hơn thì coi là bây giờ); `state` suy từ session/credit; rời EARNED/UNLOCKED → reset như I10; vào UNLOCKED → habit item mà máy đã redeem đã tiêu thì giữ đúng phần đó, item nó không tiêu thì tiêu ở đây như redeem (I24); `done` của habit item **không bao giờ** lấy từ máy khác. Ở điện thoại, credit và session của block được canh chỉ được nhận khi điện thoại chứng được (I55). | `i27_adoptedSessionRunsOutOnTime`, `i27_anUnlockFromAClockALittleAheadIsNotTamper`, `i27_adoptedUnlockSpendsHereWhatTheRedeemerDidNot`, `i27_habitItemDoneIsNeverShared`. |
| **I28** | Thời gian mở khóa đã dùng hôm nay là `unlockLog`: session kết thúc (hết giờ hay tamper) ghi `unlockLog["blockId@startedAtWall"] = consumed`, nên hai máy cùng kết thúc một session chung chỉ tính **một lần**. Qua ngày mới thì xóa. | `i28_sharedSessionCountsOnceTowardCap`: hai máy đều kết thúc session 5 phút → trộn → `usedToday == 5 phút`. |
| **I29** | `block.targetDesktopApps` là target như `targetPackages`, nhưng mỗi máy chỉ xét loại của nó (`World.appTargets`): điện thoại `targetPackages`, laptop `targetDesktopApps`, dữ liệu cũ (không có `deviceKind`) cả hai. Ở máy đó: nằm trong `blockedPackages`, foreground khớp thì bị chặn, ALLOWANCE/timer cộng giờ; và bỏ một desktop app là nới lỏng (§2.3). Vì một id có thể là cả hai (`org.mozilla.firefox`: Firefox Android và Firefox Flatpak), chặn một bên không bao giờ chặn bên kia; và hai block chỉ phủ chung một app (I6) khi chung app cùng loại. | `i29_desktopAppTargetsActLikePackages`, `i29_aPhonePackageAndALaptopAppOfTheSameIdAreApart`. |
| **I30** | `Schedule.moreWindows`: thêm khung giờ, mỗi khung có ngày riêng. `scheduleActive` ⟺ khung chính (`activeDays` + `activeWindow`) **hoặc** bất kỳ khung nào trong `moreWindows` đang active, mỗi khung theo luật I20 (vắt qua nửa đêm thuộc về ngày bắt đầu). | `i30_anyScheduleWindowCounts`: 00:00–14:00 mọi ngày + 18:00–22:00 mọi ngày → chặn 10:00 và 19:00, không chặn 15:00 và 23:00. |
| **I31** | `block.exceptSites`: host khớp (luật hậu tố §1) một phần tử của `exceptSites` thì block đó **không phủ** host đó: không chặn, không cộng giờ, kể cả khi host cũng khớp `targetSites`. `ShieldPlan.siteExceptions[domain]` = phần chung của các `exceptSites` của mọi block đang chặn domain đó (`Sites.common`: chỗ hai mục gặp nhau, như `m.a.com` và `a.com/live` gặp ở `m.a.com/live`, không phải giao hai tập chữ); `covers(site)` ⟺ có domain chặn khớp site mà không exception nào của domain đó khớp. | `i31_exceptedHostIsNeitherBlockedNorCounted`: ALLOWANCE `youtube.com` trừ `music.youtube.com` đã hết hạn mức → `m.youtube.com` bị chặn, `music.youtube.com` không; ở `music.youtube.com` 5 phút không cộng giờ. |
| **I32** | Luật liên tục (`ALLOWANCE`, `sessionMs > 0`): mỗi máy giữ `RunUse(ms, lastActiveWall, breakUntilWall)` trong `runs`. Accrual (cùng điều kiện như I19): nếu `now_wall − lastActiveWall ≥ sessionBreakMs` thì `ms` về 0 trước khi cộng (nghỉ đủ lâu = đã nghỉ, kể cả nghỉ tự nguyện); cộng delta; `lastActiveWall = now_wall`. "Liên tục đã dùng" = `ms` của máy này + (nếu không `perDevice`) `ms` của máy khác có `now_wall − lastActiveWall < sessionBreakMs`. Khi ≥ `sessionMs` → `breakUntilWall = now_wall + sessionBreakMs`. Block chặn khi `now_wall < breakUntilWall` của máy này, hoặc của máy khác nếu không `perDevice`. Override (I34) **không** gỡ được lúc nghỉ bắt buộc. `dailyAllowanceMs = 0` ⟺ không có hạn mức ngày, chỉ có luật liên tục. | `i32_rowRuleForcesABreak`: 15 phút liên tục / nghỉ 15 → phút 15 bị chặn, 15 phút sau mở lại với lượt mới. `i32_restingLongEnoughStartsAFreshRow`. `i32_rowCountsAcrossDevices`. |
| **I33** | `block.perDevice`: hạn mức ngày (I19) và luật liên tục (I32) chỉ tính phần của máy này; nghỉ bắt buộc của máy khác không chặn ở đây; override (I34) chỉ mở trên máy đã mua (`OverrideGrant.deviceId`). Mặc định `false`: các máy dùng chung. Phút mua của block `perDevice` giữ riêng từng máy ở `deviceOverrides["blockId@deviceId"]`, không ở `overrides`: hai máy cùng mua thì mỗi máy giữ phần của mình. Bản cũ hơn không đọc trường này và ghi lại trạng thái thiếu nó, `SharedState.fromServer` bù lại. | `i33_perDeviceLimitIgnoresOtherDevices`. `i33_bothDevicesKeepTheMinutesTheyBought`. |
| **I34** | Override (mua thêm phút): `BeginOverride(blockIds)` chỉ nhận khi **mọi** block đang chặn target là `SOFT`, mode `ALLOWANCE`/`SCHEDULE`, không đang nghỉ bắt buộc (I32), không đang khóa (I50), và còn lượt hôm nay (`overridesPerDay` mỗi block, đếm qua `overrideLog` chung); ghi `pendingOverride` (chỉ ở máy này). `ClaimOverride(phrase)` nhận khi đã chờ ≥ `overrideWaitMs` theo monotonic và chưa quá `overrideWaitMs + 10 phút`, cụm từ khớp `overridePhrase` (bỏ dấu, không phân biệt hoa thường, gộp khoảng trắng), và điều kiện trên vẫn đúng; tạo `OverrideGrant` cho từng block (`durationMs = overrideGrantMs`, đếm monotonic như lockdown, re-anchor như I8/I27) và ghi `overrideLog["blockId@startedAtWall"]`. Lúc grant còn, block coi như không chặn (trừ nghỉ bắt buộc). Qua ngày mới `overrideLog` về rỗng. | `i34_overrideNeedsTheWaitAndThePhrase`, `i34_overrideLiftsLimitButNotABreak`, `i34_overridesPerDayAreShared`, `i34_habitOrLockdownIsNotOverridable`. |

| **I35** | Ghi habit (ngày habit, §1). `LogHabit(habitId, amount)`: habit không có → no-op. Habit số: entry hôm nay = `max(0, value cũ + amount)` (chưa có hay `UNKNOWN` = 0). Habit `CHECK`: `amount > 0` → `YES_MANUAL`, `amount < 0` → `NO`. `SetHabitEntry(habitId, epochDay, value, notes)`: đặt entry của một ngày bất kỳ `≤` hôm nay (habit `CHECK`: `NO`/`YES_MANUAL`/`SKIP`/`UNKNOWN`; habit số: `≥ 0`). `notes` null (tick hay đặt lượng, không nói gì về ghi chú) → giữ ghi chú của ngày đó, không bao giờ ghi đè bằng rỗng. Không đổi gì (cùng `value` và `notes`) → no-op. Mọi lần ghi ở máy này: `mtime = now_wall`, `dirty = true`, và lần ghi đầu tiên kể từ lần đồng bộ trước giữ `baseValue` = giá trị trước đó (I38). Không bao giờ tỉa: lịch sử là của biểu đồ. | `i35_logAddsToTodaysEntry`, `i35_checkLogsYesOrNo`, `i35_undoNeverGoesBelowZero`, `i35_setEntryEditsAPastDay`, `i35_settingAnEntryKeepsItsNote`, `i35_writesAreMarkedForSync`. |
| **I36** | Phần mở khóa `u` của habit: `CHECK` → 1; habit số `AT_LEAST` → `⌈goal / freqDen⌉` (ít nhất 1); `AT_MOST` → không mở. Sau mọi sự kiện (sau sweep), với mọi block `HABIT` đang `ARMED`, mỗi habit item có `available = lượng(d) − spentOn(d)` (I23) và `done = habit còn && available ≥ u`; rồi kiểm `triggerMet` (I11/I15) → `EARNED`. Habit bị xóa → item ở lại và không bao giờ xong. Vậy habit `CHECK` mở mỗi block một lần mỗi ngày; habit số thì làm thêm một `u` nữa để mở lại. Ghi ở máy kia (qua habit server, I38) cũng làm block ở đây `EARNED`. Ở `EARNED` cũng tính lại `done` của habit item; habit item **đã xong ở máy này** mà không còn đủ lượng (bỏ tick, bớt lượng, ở đâu cũng vậy) và trigger không còn đạt → về `ARMED` như user hủy (I10), rồi tính lại habit item. Không vậy thì bỏ tick xong vẫn mở được, mà không tiêu gì (I24), rồi tick lại kiếm thêm lần nữa. Chỉ khi chính máy này thấy item từ xong thành chưa xong: block nhận `EARNED` từ máy khác lúc entry ở đây chưa tới thì không bị lấy lại. | `i36_habitItemEarnsWhenGoalMet`, `i36_weeklyGoalOpensPerDaysShare`, `i36_atMostHabitNeverOpens`, `i36_deletedHabitKeepsTheBlockClosed`, `i36_adoptedUnlockDoesNotSpendAgain`, `i36_otherDevicesWritesCount`, `i36_untickAfterEarnTakesTheEarnBack`, `i36_untickDoesNotTakeBackWhatOtherItemsStillEarn`, `i36_adoptedEarnIsNotTakenBackBeforeTheEntriesArrive`. |
| **I37** | Focus run (chỉ habit `TIMER`, chỉ ở máy này): `StartFocus(habitId)` — run của habit khác đang có thì fold rồi bỏ; run của cùng habit đang dừng thì chạy tiếp; đang chạy thì no-op. Đang chạy: `FocusRun{habitId, epochDay = ngày habit, startedAtMonotonic=now_mono, startedAtWall=now_wall, running=true}`; phần đang chạy = `(now_mono − startedAtMonotonic) / 60` phần nghìn phút (monotonic: chỉnh giờ không ăn gian được). **Fold** = ghi phần đang chạy vào entry ngày `epochDay` của run như `LogHabit` (I35) rồi dời `startedAtMonotonic` tới đúng phần đã ghi (phần lẻ dưới 60 ms ở lại). `PauseFocus(breakMs)`: fold, `running=false`; `breakMs > 0` → `resumeAtWall = now_wall + breakMs`, sweep tự chạy lại khi tới giờ. `EndFocus`: fold rồi xóa run. Sweep: run đang chạy mà `epochDay` khác ngày habit → fold vào ngày của nó, đoạn mới thuộc ngày mới. Rebuild (I8) re-anchor `startedAtMonotonic` từ delta wall như session. Phần đang chạy tính vào lượng (I23), nên block có thể `EARNED` giữa lúc chạy. | `i37_focusCountsMonotonicAndFoldsOnPause`, `i37_focusEarnsWhileRunning`, `i37_breakResumesByItself`, `i37_focusSurvivesReboot`, `i37_focusAcrossMidnightFoldsIntoItsDay`, `i37_onlyTimerHabitsFocus`. |
| **I38** | Trộn với habit server (§2.5). `HabitServerPulled(habits, entries, seq, dayStartHour)`: mỗi bản ghi entry — ở máy này không có hay không `dirty` → lấy bản server (`dirty = false`). `dirty` và habit là số → `value = max(0, server + (local − baseValue))` (phần đã thêm ở máy này cộng lên bản mới; `baseValue` null = 0), `baseValue = server`, `notes` theo `mtime` muộn hơn, vẫn `dirty`. `dirty` và `CHECK` → `mtime` muộn hơn thắng (máy này thắng thì vẫn `dirty`, `baseValue = server`). Mọi trường hợp: `seq = seq server`. Habit: như entry `CHECK`, `editedAtWall` so với `mtime`; server báo xóa → bỏ habit (trừ khi máy này đã sửa sau đó); habit xóa ở máy này (`habitTombstones`) mà server đã có bản sửa mới hơn bản nó dựa vào → sửa thắng xóa, habit trở lại. Rồi `habitSyncSeq = seq`, `habitDayStartHour = dayStartHour`. `HabitServerPushed(sent, accepted, rejected)`: bản được nhận mà ở máy này **chưa đổi** từ lúc gửi → `dirty = false`, `baseValue = null`, `seq` mới (tombstone thì bỏ); đã đổi tiếp → giữ `dirty`, `seq` mới, `baseValue = giá trị đã gửi`. Bản bị từ chối → trộn như `HabitServerPulled`. `habitServerEpoch = epoch` khi server có. `full = true` (server lùi lại, §2.5): bản sạch mà máy này đã thấy ở `seq` lớn hơn → giữ bản này, `dirty`; bản server không có → `dirty`, `seq = 0`; tombstone server không có → bỏ; `habitSyncSeq = seq` (không lấy max). Entry có ngày không phải ngày (`YYYY-MM-DD` hỏng) → bỏ bản ghi đó, phần còn lại vẫn trộn. | `i38_serverRecordsAreTakenWhenNothingChangedHere`, `i38_amountsAddedOnTwoDevicesAddUp`, `i38_laterCheckWins`, `i38_pushCleansOnlyWhatWasSent`, `i38_rejectedWriteIsRebased`, `i38_editBeatsDelete`, `i38_dayStartHourComesFromTheServer`, `i38_restoredServerGetsBackWhatItLost`, `i38_aRecordWithADateThatIsntOneIsLeftOut`. |
| **I39** | Khóa có hạn (§2.3): `BlockEdits.locked(block, nowWall)` = `lock != null && nowWall < lock.untilWall`. `BlockEdits.loosens` coi `lock.untilWall` nhỏ đi (kể cả bỏ khóa) là nới lỏng. `BlockEdits.lockedBy(world, blocks, nowWall)` = khóa đang chạy dài nhất trong các block đó, hay null. Trộn (§2.4): `lock` lấy theo `setAtWall` muộn hơn (null cũ nhất), độc lập với bản block thắng, trừ khi nó kết thúc sớm hơn một khóa đang giữ mà không phải lần mở khẩn cấp thật (I40); thay đổi chỉ một bên làm mà nới lỏng block đang khóa trong `base` bị từ chối như thay đổi hai bên, và mốc giờ quá `now_wall + 2 phút` bị đọc thành mốc đó (§2.4, "Khóa giữ cả thay đổi một bên"). | `i39_lockMergesByWhenItWasSet`, `i39_devicesEditedApartSettleWhateverWasLockedMeanwhile`, `i39_aCopyWrittenByHandEasesNothingThePhoneHolds`, `i39_aOneSidedLooseningByTheLaptopOrTheServerIsRefused` (+ `BlockEditsTest`: rút ngắn khóa là nới lỏng, `locked` theo đồng hồ, `lockingFromTheCardOnlyTightens`; `SharedStateTest.locks_*`; `LocalServerTest.i39_aBlockLocksFromItsCardForADayAWeekOrAMonthAndOnlyLonger`). |
| **I40** | Mở khẩn cấp: `BlockEdits.emergencyUnlock(world, blockId, nowWall)` trả `null` (từ chối) nếu block không đang khóa hay `emergencyLog` đã có `Defaults.EMERGENCY_UNLOCKS` (5) mục; không thì đặt `lock = BlockLock(nowWall, nowWall)` và thêm `emergencyLog["blockId@nowWall"] = nowWall`. 5 lần cho mọi block, mọi thiết bị, không hồi lại; `emergencyLog` chung (§2.4, hợp). | `i40_fiveEmergencyUnlocksInAll`, `i40_emergencyLogIsShared`. |
| **I41** | Mở khóa tự điều tiết (`Block.selfPaced`, chỉ HABIT; "Self paced" của Habits First): redeem tạo session `selfPaced = true`, và thời gian của nó chỉ trôi khi **đang dùng**: mỗi lần tích lũy (như I19), nếu foreground là target của block (I18) và không bị block khác chặn, `delta` monotonic từ mốc `markMonotonic` được cộng vào `session.usedMs[deviceId]`. `markMonotonic` là của máy này: đặt `now_mono` lúc redeem và lúc nhận một session mới từ máy khác; bỏ (null) khi chiếu (§2.4) và khi neo lại (I8), không có mốc thì lần tích lũy đó chỉ đặt mốc. Hết khi `Σ usedMs ≥ durationMs` **hoặc** khi sang ngày mới (`startedAtWall` trước đầu ngày hôm nay); `consumed = min(Σ usedMs, durationMs)` vào `unlockLog` (I28). Không kiểm tamper I3 (wall không dùng để đếm). Cảnh báo sắp hết khi lượt dùng còn lại ≤ `unlockWarningMs`. Trộn (§2.4): cùng session ở hai bên → `usedMs` lấy max theo từng thiết bị, nên thời gian dùng ở hai máy cộng lại. Đổi `false → true` là nới lỏng (§2.3). | `i41_selfPacedCountsOnlyUse`, `i41_selfPacedEndsWhenUsedUp`, `i41_selfPacedEndsWithTheDay`, `i41_selfPacedSurvivesARebootWithoutCountingIt`, `i41_selfPacedUseAddsUpAcrossDevices` (dùng xong ở một máy thì máy kia không mở lại), `i41_turningSelfPacedOnLoosens`. |
| **I42** | `World.appliesHere(block)` = `block.devices.include(deviceKind)`: `deviceKind == null` (dữ liệu cũ), `devices == BOTH`, hoặc `devices` khớp `deviceKind`. Block không áp dụng ở máy này: `isBlocking == false`, không nằm trong `blockers` (I22) nên không vào `ShieldPlan`, `timeLeft` bỏ qua nó, và không tích lũy ALLOWANCE (I19), lượt dùng I41 hay timer HABIT đếm trên target (I4); timer HABIT có `habitPackages` (I16) vẫn đếm. `BlockEdits.loosens`: `devices` mới không phủ hết thiết bị của cái cũ là nới lỏng. | `i42_laptopOnlyBlockDoesNothingOnThePhone`, `i42_phoneOnlyBlockStillBlocksThePhone`, `i42_aHabitAppElsewhereStillEarnsIt`, `i42_aTargetTimerOnlyCountsWhereTheBlockHolds`, `i42_droppingADeviceLoosens`. |
| **I43** | Tag item (`tag != null`): `ToggleChecklistItem(done = true)` trên nó là **no-op**; bỏ tick (`done = false`) thì được (khó hơn, không nới lỏng). `TagScanned(tag)`: với mọi block `HABIT` đang `ARMED`, mọi tag item chưa xong có `tag` đó → `done = true`; rồi kiểm `triggerMet` (I11/I15) → `EARNED`. Block ở trạng thái khác không đổi. Ở điện thoại `done` của tag item chỉ đến từ `TagScanned` của chính nó, không bao giờ từ máy khác (I55). App đăng ký đọc thẻ (`TECH_DISCOVERED`), nên chạm thẻ ở đâu (kể cả lúc shield đang hiện) cũng tính, không cần mở app. Lưu thẻ: đọc hai lần cùng `Tags.id` (thẻ ngân hàng, hộ chiếu đổi UID mỗi lần đọc). | `i43_aTagItemTicksOnlyFromItsTag`, `i43_oneScanTicksEveryBlockWaitingForIt`, `i43_aDifferentTagLoosens`. |
| **I44** | Một block giữ được giờ chặn, hạn mức và habit cùng lúc (§2.2); luật nào chặn thì block chặn, và `blockers` (I22) tính phần của habit riêng: phần giữ chặt (giờ chặn, nghỉ bắt buộc, hạn mức ở habit trước) không có block `HABIT` nào mở được, phần đòi habit thì theo I6. `Redeem` bị từ chối khi luật của chính block đang giữ chặt. Block gộp chặn y như hai block nó thay thế. `Redeem` (và mở phút đã để dành, I74) cũng bị từ chối, `RejectReason.OPEN`, khi block không đòi habit ở đâu cả: ngoài schedule, đang Pause, hay hạn mức trước mà còn phút. Credit vẫn còn. Block chỉ giữ ở máy khác xét theo những gì máy này biết. | `i44_blockedHoursAddToALimit`, `i44_aMergedBlockBlocksLikeTheTwoItReplaces`, `i44_aHabitNeverOpensBlockedHours`, `i44_nothingIsCashedInWhileItsBlockIsHeld`, `i44_limitFirstGivesTheFreeMinutesThenTheHabitOpensIt`, `i44_habitFirstBlocksUntilTheHabitAndTheLimitHolds`, `i44_aRowRuleAloneActsLikeHabitFirst`, `i44_aForcedBreakHoldsThroughAnUnlock`, `i44_theLimitAndTheHabitTimerCountApart`, `i44_goingBackToArmedKeepsTheLimitUse`, `i44_theLimitsCountIsOnlyBookkeeping`, `i44_aWaitTimerDoesNotCountDuringFreeMinutes`, `i44_boughtMinutesLiftHoursAndLimit`, `i44_aLimitOnAHabitBlockIsShared`, `i44_changingModeMovesTheCount`. `i44_anUnlockIsNotSpentWhileNothingIsShut`, `i44_aBlockOfTheOtherDevicesCanStillBeOpenedFromHere`. |
| **I45** | Server có `version` nhỏ hơn etag của base là đã lùi lại (mất dữ liệu, hay khôi phục bản cũ): base bị bỏ, không block nào mất, và thiết bị ghi lại đầy đủ (§2.4). Test: `i45_*` |
| **I46** | Mục tiêu website có thể kèm đường dẫn: `youtube.com/shorts` chặn `youtube.com/shorts` và mọi thứ dưới nó, không chặn `youtube.com/shortsfoo` hay phần còn lại của site; ngoại lệ cũng vậy (`youtube.com/watch`). Trang báo về `host/đường dẫn` (`Sites.normalizeTarget`); thời gian theo site vẫn theo host. Test: `i46_*`, `SitesTest` |
| **I47** | Một trang đang phát tiếng mà không ở trước mặt (tab nền, cửa sổ khác, màn hình tắt) báo qua `BackgroundChanged`: thời gian đó tính vào hạn mức và phiên tự chọn nhịp (I41) của block che nó, một lần dù cả trang trước mặt cũng thuộc block đó; **không** tính cho timer chờ (I4), không có khi trang đang bị chặn. `World.backgroundSites` là của thiết bị, không chia sẻ. Test: `i47_*` |
| **I48** | `SiteRules.watched`: mọi site của block bật áp dụng ở thiết bị này, trừ lockdown chưa chạy, kể cả đang mở. Engine im lặng tổng cộng 60 s thì extension chặn hết danh sách đó, không chỉ thứ đang bị chặn: tắt xrnrule không còn là cách qua hạn mức. Các lần im lặng **cộng dồn** (extension giữ tổng trong storage): dừng xrnrule 50 s, để nó trả lời một lần rồi dừng tiếp không bắt đầu lại phút đó. Tổng về 0 ở lần im lặng đầu tiên sau một ngày kể từ lúc bắt đầu đếm, nên ân hạn là một phút mỗi ngày, không phải mỗi lần dừng. Đồng hồ chỉnh lùi trong lúc im lặng (khoảng âm) tính là đã quá 60 s khi còn im lặng, và là trọn 60 s khi xrnrule trả lời lại. Test: `i48_*`, `extension/test/background.test.mjs` |
| **I49** | `Settings.blockOtherBrowsers` (mặc định bật; trộn: OR; tắt là nới lỏng): trình duyệt không có extension, khi đã biết một trình duyệt có, bị chặn lúc có block website áp dụng ở đây, sau 10 s ở trước mặt. Trình duyệt có extension trên điện thoại cũng bị chặn như vậy, nhưng chỉ khi extension đã im lặng ở trước mặt trong nó (tắt extension, tab ẩn danh nó không được chạy) **cộng dồn** đủ 2 phút qua các lần quay lại (`ExtensionSilence`, về 0 khi extension báo một site từ trình duyệt đó); từ đó mỗi lần nó ra trước mặt còn 10 s, đủ để vào trang extension bật lại, nên vẫn còn đường sửa. Laptop: trình duyệt extension đã từng nói từ đó mà giờ im lặng ở cửa sổ trước mặt (extension bị tắt, cửa sổ riêng tư nó không được chạy) bị đóng khi thời gian im lặng ở trước mặt **cộng dồn** đủ 120 s (`BrowserWatch.SILENT_GRACE_MS`): rời đi rồi quay lại, hay mở lại trình duyệt đã bị đóng, không bắt đầu lại 120 s đó; từ đó mỗi lần quay lại chỉ còn 10 s (`OTHER_GRACE_MS`). Tổng chỉ về 0 khi extension nói cho cửa sổ trước mặt; máy ngủ và màn hình khóa không tính vào nó, cũng không xóa nó. Cửa sổ riêng của trình duyệt mà extension không thấy (Picture-in-Picture, DevTools) ở trước mặt không tính là trình duyệt ở trước mặt, chỉ với trình duyệt extension đã từng nói từ đó, và nhận theo **cả** tiêu đề cửa sổ, không theo phần đầu: trang đặt tên "DevTools - …" vẫn có tên trình duyệt ở cuối tiêu đề. Test: `i49_*`, `BrowserWatchTest` |
| **I50** | Block đang khóa (I39) không có lối tắt: Pause (I25) không nhấc nó (`pausable(block, clock)`), override không mua được (`overrideRejection` = `NOT_OVERRIDABLE`, xét lại lúc `ClaimOverride`, không tốn lượt), phút đã mua trước đó không tính trong lúc khóa (`overrideRemainingMs` = 0), và tắt `blockOtherBrowsers` (I49, chỉ phải chờ, hay ghi tay vào bản của laptop hay server) không thả site của nó: trình duyệt không có extension vẫn bị chặn khi có block đang khóa có site áp dụng ở đây (`ExtensionApi.otherBrowsersMatter(world, clock)`). Làm habit vẫn mở block như cũ (I39). Xét theo từng lúc, không xóa gì: hết khóa hay mở khẩn cấp (I40) thì phút đã mua còn hạn lại tính và Pause đang chạy lại nhấc. Test: `i50_*` |
| **I51** | Nhật ký ghi đủ những lần gặp shield và những lần đi đường tắt: `ForegroundChanged` tới app bị chặn phát `BlockedImpression`, tới site bị chặn phát `SiteBlocked` (host đã `Sites.normalize`). Cùng một target trong vòng `Defaults.BLOCKED_AGAIN_MS` (30 s) chỉ tính một lần (`World.lastBlocked`, riêng từng máy, không chung), để một lần chớp tắt không đếm hai. `OverrideGranted` và `BreakTaken` (từ `StartPause` thật sự có hiệu lực) cũng vào nhật ký. Mở khẩn cấp thì đã có `emergencyLog` (I40). `HabitCompleted` ghi một lần cho mỗi lần làm habit: block kiếm lại từ đúng những entry chưa tiêu đã ghi (credit hết hạn, qua nửa đêm, hủy, bỏ tick rồi tick lại cùng ngày) thì không ghi nữa (`World.habitsReported`, riêng từng máy: mỗi habit item xong, với ngày của nó và phần đã tiêu của ngày đó); tick mới, ngày habit mới hay một phần mở khóa nữa thì ghi. Block kiếm bằng timer hay mục tick tay thì lần nào cũng ghi: về ARMED đã đặt lại chúng (I10). Test: `i51_*` |
| **I52** | Giới hạn số lần mở (`Block.opensPerDay`, 0 = không; thuộc nhóm giới hạn của I44: `hasLimit`, `limitComesFirst`). Một **lần mở** là: target của block ra foreground, không gì khác đang chặn nó (shield gặp phải không tính), đang trong lịch của block, không nhờ Pause hay phút mua, và đã khuất ít nhất `Defaults.OPEN_GRACE_MS` (60 s): chuyển app chốc lát không tốn lượt. `World.openRuns` (riêng từng máy) nhớ lần mở đang chạy. Đếm trong `HabitProgress.opens`, qua `AllowanceUse.opens` sang máy khác, cộng các máy như I19 trừ khi `perDevice` (I33), về 0 khi qua ngày, sống qua `returnToArmed` như phút đã dùng (I44). Hết lượt thì `limitHolds`, nhưng lần mở cuối vẫn chạy tới khi rời đi hết grace (`opensReached`). HABIT `limitComesFirst` đang UNLOCKED thì không tính. Nới lượt hay bỏ giới hạn là nới lỏng. Phút mua (I34) và Pause (I25) qua được như giới hạn phút. Test: `i52_*` |
| **I53** | Dừng trước khi mở (`Block.openWaitS`, 0 = không; chỉ trên block có giới hạn): một lần mở mới (định nghĩa I52) giữ shield `openWaitS` giây theo đồng hồ monotonic (`OpenRun.waitUntilMonotonic`, `BlockReason.WAIT`, `holds`), rồi tự mở và **lúc đó** mới tính là một lần mở: rời đi trong lúc chờ thì không tốn lượt, và lần sau lại chờ. Thời gian chờ không tính vào phút dùng, không vào nhật ký I51 (`withoutWaits`), không mua được (`overrideRejection`). Trên laptop chỉ áp cho site: app laptop bị chặn thì cửa sổ bị đóng, không chờ được. `BootOrColdStart` bỏ các lần chờ đang dở (mốc monotonic), giữ lần mở đang chạy. Nhiều block trên một target: chờ theo block lâu nhất, block không chờ tính lượt sau khi hết chờ. Rút ngắn hay bỏ là nới lỏng. Test: `i53_*` |
| **I54** | Múi giờ mà ngày, lịch và giờ chặn theo (`Clock.zone()`). Điện thoại: múi giờ nó tự đặt (theo mạng hay vị trí); múi giờ chọn tay không tính, như giờ chỉnh tay (`ZoneGuard`), và múi giờ nó tự đặt được chia sẻ (`World.ownZone` → `SharedState.zones[deviceId]`). Laptop: Linux không tự đặt múi giờ (`timedatectl set-timezone`, cả menu của Omarchy, là chọn tay), nên laptop theo múi giờ điện thoại tự đặt mới nhất (`World.sharedZone()`), chưa có thì theo múi giờ nó theo lần trước, lúc đầu là múi giờ lúc nó chạy lần đầu; múi giờ của hệ thống đọc ở `/etc/localtime`, không ở `TZ` (biến môi trường của chính daemon). Giờ điện thoại chỉnh tay (wall nhảy lúc giờ tự động tắt) bị bỏ khỏi wall (`ClockGuard`). Bật lại giờ tự động **không** đủ để tin lại: không có mạng (chế độ máy bay) thì Android giữ nguyên giờ chỉnh tay. Chỉ tin lại khi đồng hồ về lại trong 5 s của giờ đã giữ, hay theo giờ mạng (`SystemClock.currentNetworkTimeClock`, Android 13+, neo theo monotonic nên chỉnh giờ không đổi được nó): có giờ mạng thì skew là phần wall lệch khỏi nó quá 60 s, nên nó bắt được cả giờ chỉnh lúc xrnrule không chạy hay trước một lần khởi động lại. Giờ tự động bật mà wall nhảy ra xa giờ đã giữ là máy tự đặt giờ: để giờ mạng xét. Giờ laptop chỉnh tay (wall nhảy lúc NTP không giữ đồng hồ: `NTPSynchronized` khác `yes`, mà chỉnh tay thì xóa cờ đó) bị bỏ khỏi wall như ở điện thoại (`ClockGuard`), nên chỉnh ngày không mở ngày mới, không hết khóa (I39); NTP giữ lại đồng hồ thì tin lại. Khởi động lại thì không có gì để so (đồng hồ boot chạy lại): laptop chỉnh giờ (cả đồng hồ phần cứng) rồi khởi động lại lúc NTP tắt thì bị bắt ở câu trả lời đầu tiên của server đồng bộ: `Date` của nó (chỉ qua https, không từ chính máy này) cộng 1 s và thời gian chờ là giờ muộn nhất có thể; wall chạy trước giờ đó quá 2 phút thì bị kéo về đó. Chỉ kéo lùi, không bao giờ đẩy tới, nên một câu trả lời giả không hết khóa hay mở ngày mới được. Lúc chưa có mạng thì không gì biết được, ở cả hai máy. Trộn (§2.4): theo thiết bị, `atWall` muộn hơn. | `i54_theLaptopGoesByTheZoneThePhoneSetItself`; `ClockGuardTest` (desktop và app); `ZoneGuardTest` (app) |
| **I55** | Điện thoại kiểm lại cái máy khác kiếm được (§2.4). Dữ liệu của laptop và bản trên server sửa tay được, nên ở điện thoại (`deviceKind == PHONE`) credit hay session mà nó không tự làm ra chỉ mở một block **được canh** (`BlockEdits.guarded`: `HARDCORE`, đang khóa (I39), hay unlock của nó mở một block như vậy (I6); xét cả block trước lẫn sau lần trộn) khi điện thoại chứng được bằng bằng chứng của nó: timer của chính nó; tag item chỉ xong khi chính nó đọc thẻ (tick từ máy khác bỏ được, không đặt được, I43); mục tick tay theo tick chung (tick ở đây cũng được); habit item theo entry của nó: còn một phần mở khóa chưa tiêu (I36) thì tiêu ở đây như I27, hoặc session nói nó đã tiêu (`UnlockSession.paid[itemId] = PaidUnit(epochDay, upTo)`, máy redeem ghi lúc redeem) mà lời đó **mới** (lúc điện thoại thấy session lần đầu, `upTo` lớn hơn phần nó đã thấy tiêu ngày đó: phần đã trả rồi không trả lần nữa), đúng ngày của item lúc session bắt đầu, ít nhất một phần mở khóa, và entry ở đây có đủ `upTo`. Session không dài hơn `reward.unlockDurationMs` và không tự điều tiết khi block không; credit không nhiều hơn phần thưởng và không sống lâu hơn `creditTtlMs`. Chưa chứng được thì **giữ** (`World.heldCredits`/`heldSessions`): chiếu lên server y như đến (điện thoại không xóa unlock thật của laptop), không mở gì ở đây, session giữ vẫn tính vào hạn mức ngày (I9). Sau mọi sự kiện xét lại (entry có thể đến sau session): chứng được, hay block không còn được canh, thì mở như lúc nhận (I27); hết giờ (cộng `Defaults.HELD_GRACE_MS`, 1 phút) thì bỏ và ghi `unlockLog` như máy redeem (I28); credit hết hạn thì bỏ. Session của chính điện thoại còn chạy không bị một session lạ không chứng được thay. Ở mọi block: session điện thoại đang chạy giữ độ dài, kiểu và `paid` của nó, `usedMs` chỉ tăng; credit nó đang giữ không đổi theo bản khác cùng `earnedAtWall`; `spentEpochDay` của habit item sau ngày habit hôm nay không được nhận (giữ sổ của máy này). Block không được canh thì tin như cũ (cả timer của laptop): giả một unlock không dễ hơn tắt block sau 60 s chờ. Laptop vẫn tin: không chứng được gì hơn file của chính nó. | `i55_*` (`EarnedElsewhereTest`) |
| **I56** | Chỉ extension nói được cho extension (lớp ngoài, `ExtensionPairing` trong `:domain`). Mọi chương trình trên máy gọi được `127.0.0.1` của engine (daemon laptop, app điện thoại) và thêm `X-Xrnrule`: tắt extension rồi một vòng lặp hỏi danh sách luật mỗi phút vẫn giữ trình duyệt là "có extension" (I49), và nhịp tim báo site khác ở trước mặt làm phút của site có hạn mức không được tính. Nên engine chỉ coi một lần gọi `/ext/*` là của extension khi nó được **ký** bằng khóa engine đã trao cho trình duyệt lúc ghép đôi: `X-Xrnrule-Key: <id>.<ts>.<mac>`, `mac` là HMAC-SHA256 dưới bí mật của khóa, trên id, `ts` (lệch đồng hồ của máy ≤ `SKEW_MS`, 5 phút), method, đường dẫn kèm query như đã gửi, và body. Bí mật không bao giờ đi theo lần gọi, nên chương trình chiếm cổng lúc engine tắt không học được gì để nói thay; nó cũng không nằm trong câu trả lời nào: engine tự mở `<địa chỉ>/pair#<id>.<bí mật>` trong trình duyệt (laptop: `xdg-open`, trình duyệt mặc định; điện thoại: link tới trình duyệt có extension), extension lấy khóa từ tab đó (chỉ trên địa chỉ của engine), thử nó (`GET /ext/pair` ký bằng khóa đó) và chỉ giữ khi engine nhận, nên trang web gửi tab tới đó với khóa tự chế không thay được khóa đang giữ. Lần gọi không ký, ký sai, ký cho lần gọi khác hay quá giờ: `401 not paired`, không tính là extension còn sống (laptop: `heardExtension`, `BrowserWatch.spoke`; điện thoại: `SiteSightings.heard`, `ExtensionVoice`), không đổi site ở trước mặt, không nhận danh sách luật hay câu trả lời nào. Extension coi 401 như không có câu trả lời: chặn như I48 (fail closed), biểu tượng báo "not paired". Trang chặn mà app điện thoại phục vụ báo qua `/block/beat`: chỉ thay cho site nó đứng thay (standIn), không bao giờ là extension. Cửa đó không ký, app nào cũng gọi được, nên nó chỉ giữ ở trước mặt một site **đang bị chặn**, không đè lên trang extension vừa báo (đã ký) trong 3 s cuối (`Sightings.standIn`), và chỉ được trả lời có bị chặn không và có phải rời đi không: không tên block, giờ mở lại hay lý do. Khóa trao ra mà chưa dùng quá `PENDING_MS` (10 phút) thì bỏ, khóa chờ sau thay khóa chờ trước; tối đa `MAX_KEYS` (8, mỗi trình duyệt một). Ghép đôi không cần chờ 60 s: khóa chỉ tới được trình duyệt, nên ai bấm Pair (kể cả chương trình gọi trang laptop) cũng chỉ ghép đôi extension thật. Vì thế laptop tự trao khóa (`ExtensionGate.handAgain`) khi trình duyệt đã biết là có extension đứng trước mặt, im lặng đủ `HAND_MS` (30 s) và lần gọi nói thay cửa sổ trước mặt bị từ chối: nếu không, I49 đóng trình duyệt đó trong khi nút Pair nằm ngay trong nó. Tối đa một lần mỗi `HAND_AGAIN_MS` (10 phút); extension đã tắt thì không gọi gì nên không được trao, và thời gian của I48, I49 không đổi. Ở điện thoại nút Pair có trên màn hình chặn phủ trình duyệt, và lần gọi đầu bằng khóa mới tính là extension đã nói ở đó (I49). **Ân hạn:** tới `GRACE_END_WALL` (2027-01-01 UTC, một ngày cố định: xóa file không mở lại được), engine chưa từng được ghép đôi (`everPaired`) vẫn nhận lần gọi không ký có `X-Xrnrule` như trước, để cập nhật daemon, rồi app, rồi extension mà không chặn gì; lần ghép đôi đầu tiên chấm dứt ân hạn ở engine đó mãi mãi, kể cả khi quên hết khóa. Trong `NOTICE_MS` (7 ngày) cuối của ân hạn, engine chưa từng được ghép đôi mà có site bị chặn thì báo (`pairSoon`): điện thoại một thông báo ở lại tới khi ghép đôi, laptop mỗi ngày một lần. Chỉ là lời báo, không đổi gì về ai được nhận. Đồng hồ của ân hạn là đồng hồ đã bỏ chỉnh tay (I54). **Giới hạn:** trên laptop mọi chương trình chạy dưới tên user đọc được file khóa của daemon (`extension-keys.json`) và dữ liệu của trình duyệt, như đọc được `world.json`, và đặt được trình duyệt mặc định: khóa chặn chương trình chỉ biết cách gọi, không chặn chương trình đào file. Trên điện thoại khóa nằm trong dữ liệu riêng của app và của trình duyệt: app khác không đọc được, cũng không bấm được Pair. | `ExtensionPairingTest`, `LocalServerTest.i56_*`, `ExtensionServerTest.i56_*`, `SightingsTest.i56_*`, `extension/test` "I56: …" |
| **I57** | Nới lỏng ở máy khác cũng phải chờ ở máy này (`World.seenSettings`, `SettingsWait.kt`). Một lần nới lỏng settings mua phút hay "Block other browsers" (`BlockEdits.settingsLoosen`, trừ `dailyCapMs`: §2.4) đến qua lần trộn, bất kể máy nào hay ai làm (cả bản sửa tay trên server), chỉ có hiệu lực ở đây sau `Defaults.LOOSEN_WAIT_MS` (60 s) kể từ lúc máy này **thấy nó lần đầu**; phần chặt hơn và mọi field khác có hiệu lực ngay. Máy làm ra nó đã chờ 60 s của mình (§2.3) thì không chờ lần nữa: sửa ở máy này (`BlockEdits.stamped`) có hiệu lực ngay và thay bản đang chờ của đúng field đó, field khác chờ tiếp. Quy tắc: `World.settings` (thứ engine và mọi màn hình dùng) là, từng field, giá trị **chặt nhất** trong 60 s vừa qua của settings chung như máy này thấy. Nên lần nới lỏng thứ hai không đẩy lùi lần đầu cũng không đi nhờ thời gian của nó; siết lại thì hủy lần đang chờ, và nới lỏng lại sau đó chờ đủ từ đầu; thấy lại cùng một bản ở mỗi vòng thì không đổi gì. Bản chiếu (`SharedState.of`) mang settings **như đã đến** (`sharedSettings`), không phải như đang có hiệu lực ở đây: không thế thì máy đang chờ sẽ đẩy bản cũ lên như một lần siết và xóa thay đổi ở máy kia; cũng vì thế hai máy luôn thống nhất trong lúc chờ và không đẩy qua lại. Thời gian chờ đo bằng monotonic, không có mốc wall: chỉnh giờ không rút ngắn được. Mốc monotonic sống qua khởi động lại app hay daemon (lưu cùng world); sau khi máy khởi động lại, mốc lớn hơn `now_mono` được đọc thành 0 (đã qua ít nhất uptime này), nên không bao giờ ngắn hơn 60 s thật và không dài quá phút đầu của lần khởi động mới. Lần đồng bộ đầu tiên, cài lại, hay server lùi phiên bản (I45) cũng vậy, so với settings máy đang có (mặc định nếu mới). Laptop giữ thêm bản chờ trong `shared-base.json` và lúc khởi động lấy settings cùng bản chờ từ đó (`SettingsHeldTo`), nên sửa hay xóa `world.json` lúc daemon dừng không bỏ được lần chờ; phần chặt hơn trong `world.json` vẫn đứng. Máy còn chạy bản cũ áp ngay ở nó; không có gì mới trên server nên nó không làm mất hay rút ngắn lần chờ ở máy kia. | `SettingsWaitTest.i57_*`, `PersistTest.i57_*`, `SyncPaceTest.i57_*` |
| **I58** | Tắt có hạn. `Block.offUntilWall` (0 = tới khi tự bật): block `enabled == false` mà `now_wall ≥ offUntilWall > 0` thì sweep bật lại (`enabled = true`, `offUntilWall = 0`), **không** đóng dấu `editedAtWall`: mọi máy tự làm ra cùng một block, và một lần sửa thật (để nó tắt lâu hơn) có dấu muộn hơn nên thắng. `offAtWall`: lúc bị tắt, `BlockEdits.stamped` đặt, về 0 khi bật. | `i58_*`: tắt 3 ngày → tick sau 3 ngày → chặn lại, ở cả hai máy, không vòng đồng bộ nào lặp; kéo dài là nới lỏng; bật lại sớm thì không |
| **I59** | Nhật ký ghi cả việc sửa luật. `BlockEdits.ruleChanges(before, after, now)` so hai world quanh **một lần sửa ở máy này** và trả về, mỗi block một dòng: `add`, `delete`, `off` (kèm thời gian tắt, 0 = không hạn), `on`, `watch`, `lock` (kèm thời gian), `unlock` (mở khẩn cấp), `ease` (sửa nới lỏng), `edit` (sửa khác). Thay đổi đến từ lần trộn hay do sweep không sinh dòng nào: máy đã sửa ghi nó. Tick, dùng phút, trạng thái không phải là sửa. | `i59_*`: từng loại; trộn không ghi; một lần lưu không đổi gì không ghi |
| **I60** | Khóa lặp lại. `Block.lockHours` (một `Schedule`, null = không): khi đang trong một khung của nó, sweep đặt khóa thường `BlockLock(untilWall = cuối khung, setAtWall = đầu khung)` nếu khóa đang có kết thúc sớm hơn. Mốc là đầu khung chứ không phải lúc này, nên mọi máy làm ra cùng một khóa. Khóa đang có mà đặt sau đầu khung thì giữ mốc của nó. **Mở khẩn cấp** (I40: `untilWall == setAtWall`, có trong `emergencyLog`) làm trong khung này thì khung này thôi không khóa lại nữa. Mọi quy tắc của I39, I40, I50 áp dụng nguyên vẹn vì nó là khóa thường. Sweep đặt khóa này **trước** khi áp sửa đang đợi (I61), nên khung bắt đầu lúc máy ngủ vẫn giữ. | `i60_*`: vào khung → khóa tới cuối khung; mở khẩn cấp trong khung → không khóa lại tới khung sau; hai máy cùng một khóa; bỏ giờ khóa lúc đang khóa bị từ chối; máy ngủ từ trước khung tới sau 06:00 → sửa đang đợi bị bỏ |
| **I61** | Nới lỏng để sáng mai. `Settings.loosenNextDay` (mặc định tắt; bật là chặt hơn, tắt là nới lỏng). Khi bật, lớp ngoài đưa một lần sửa qua `BlockEdits.postponed(before, after, clock)`: phần chặt hơn áp ngay; mỗi block bị nới lỏng, bị xóa, hay mở block khác (I6, kể cả block mới) giữ như cũ và thành một `PendingEdit` tới hạn lúc 06:00 **ngày lịch hôm sau**; settings nới lỏng thành `pendingSettings`. Block chưa giữ gì (chỉ theo dõi, lockdown chưa chạy) thì sửa áp ngay, trừ khi nó mở block khác. Sweep áp cái tới hạn lên block **như lúc đó** (`rebased`, `rebasedItems`): danh sách thì từng phần một (khung giờ, trần theo nhóm target), nên thứ thêm vào trong lúc đợi ở lại; trần mà form đổi nhóm target nhưng không đổi phút thì giữ số phút của lúc đó. Block đang khóa (I39), hay mất rồi, thì sửa đang đợi của nó bị bỏ, và cả sửa (cấu hình hay checklist) mở một block đang khóa (I6). Mỗi block một sửa đang đợi: lần sau thay lần trước. Chỉ ở máy này. Nghỉ (I25) và sửa habit vẫn qua guard chờ. | `i61_*`: tắt block → vẫn chặn tới 06:00, rồi tắt; máy kia siết trong đêm thì phần siết ở lại; khóa bỏ sửa đang đợi; tắt chính công tắc này cũng đợi; block chỉ theo dõi mà mở block khác vẫn đợi; trần và giờ thêm trong đêm còn nguyên |
| **I62** | Chờ dài dần. `World.loosenLog["blockId@wall"] = wall` (chung): `BlockEdits.stamped` thêm một mục cho mỗi block mà lần sửa nới lỏng, xóa hay mở (I6), và `"settings@wall"` cho settings nới lỏng; lockdown không đang chạy thì không. `loosenWaitMs(world, ids, now)` = `LOOSEN_WAITS_MS[min(n, 3)]` = 1, 2, 5, 10 phút, với `n` là số lần nhiều nhất của một trong `ids` trong 7 ngày qua. Mục quá 7 ngày, hay từ tương lai hơn `FUTURE_STAMP_MS`, bị bỏ. I57 giữ 60 s của nó. | `i62_*`: lần 1..5 → 1, 2, 5, 10, 10 phút; block khác không bị tính; sau 7 ngày về 1; hai máy cộng chung; các vòng dừng lại lúc mục hết hạn |
| **I63** | Chỉ theo dõi. `Block.watchSinceWall` (0 = không): block đếm phút, số lần mở như thường (không dừng ở hạn mức) nhưng không chặn gì, không vào kế hoạch shield, không đếm ngược. Khi target của nó ở foreground, không gì khác chặn, mà block này đáng lẽ đã chặn (`isBlocking` như khi có hiệu lực) → `Effect.WouldBlock(blockId, target)`, một lần mỗi lượt: lại sau `BLOCKED_AGAIN_MS` không gặp. Chuyển từ có hiệu lực sang theo dõi là nới lỏng; sửa một block chỉ theo dõi thì không cần guard, trừ khi đang khóa, kể cả HARDCORE và sửa ở laptop. | `i63_*`: hết hạn mức mà vẫn mở, phát một `WouldBlock` một lượt; bật → chặn ngay với số phút đã đếm |
| **I64** | Trần theo target. `Block.caps`: mỗi `TargetCap(ms, apps, desktopApps, sites)` là một nhóm target của block được tối đa `ms` mỗi ngày **bên trong** hạn mức chung (`dailyAllowanceMs`, có thể 0 = không có). Phút đếm theo từng target (`HabitProgress.targetMs`, khóa `app:`, `desk:`, `site:`), nên đổi nhóm không làm mất số đã dùng; đã dùng của nhóm là tổng các target của nó, cộng các máy khác trừ khi `perDevice`. Hết trần → `limitHolds` chỉ với target của nhóm. Mọi thứ khác như hạn mức ngày: habit trước/sau (I44), phút mua (I34), lịch. Là hạn mức: có trần thì `hasLimit`. Trần ≤ 0 phút là không có (`sane`). Gộp nhiều block thành một (Combine): mỗi block cũ thành một trần bằng hạn mức của nó, trần riêng và app laptop của nó đi theo, hai trần trùng target thì giữ số phút ít hơn, và phút đã dùng hôm nay cũng đi theo (cùng target bị đếm ở hai block thì tính một lần). | `i64_*`: 6 phút Reddit hết → Reddit chặn, X mở; hết chung → cả hai; hai máy cộng lại; bỏ rồi đặt lại trần trong ngày không trả lại phút; phút mua mở cả trần; gộp block không mất trần riêng hay app laptop |
| **I65** | Hạn mức của một ngày (`BlockEngine.limitTodayMs`), thay cho mọi chỗ đọc thẳng `dailyAllowanceMs`: `Block.limitOn(epochDay)` + phút mang sang. `limitOn`: `limitByDay[thứ]` nếu có, không thì `dailyAllowanceMs`; có `stepDown(toMs, stepMs, fromDay)` thì trừ `stepMs` cho mỗi 7 ngày trọn từ `fromDay`, không xuống dưới `min(toMs, số của ngày)`. Mang sang (`carryHalf`, không dùng cùng `perDevice`): sang ngày mới, mỗi máy tính `carry = (limitOn(hôm qua) − đã dùng hôm qua ở mọi máy) / 2`, không âm, không cộng dồn phút mang sang trước đó; chung, lấy số nhỏ hơn, nên máy biết nhiều phút dùng hơn thắng. `dailyAllowanceMs == 0` vẫn là không có hạn mức ngày, bất kể phần còn lại. Không lần đếm nào làm số đã dùng **giảm**, kể cả khi hạn mức xuống dưới nó. Trang trạng thái (`blocks.js`) và xrnhub (`daybook.py`) tính lại `limitOn`: cả ba chạy cùng `docs/limit-cases.json`. | `i65_*`: thứ 7 có số riêng; sau 2 tuần giảm 2 nấc, dừng ở đích; dùng 10/30 → hôm sau 40; laptop thức dậy báo thêm → phút mang sang giảm ở cả hai |
| **I66** | Nghỉ dần vào giờ chặn. `Block.windDownMs` (0 = không): trong `WIND_DOWN_SPAN_MS` (60 phút) đầu của mỗi khung giờ chặn, block chưa chặn vì giờ cho tới khi dùng hết `windDownMs` phút trong khung đó (mọi máy cộng lại, trừ `perDevice`). Đếm theo đầu khung (`windStartWall`, `windMs`), không theo ngày: khung bắt đầu 23:30 vẫn là một, và hai khung nối nhau (21:00–00:00 rồi 00:00–09:00) là một (`Hours.around`). Dời đầu khung sớm hơn chỉ là chặt hơn nên không qua guard: phút đã dùng từ đầu khung cũ vẫn tính (`windStartWall` nằm trong khung đang chạy). Hạn mức, trần, khóa vẫn như thường. | `i66_*`: 22:00, 20 phút → dùng 20 thì chặn; không dùng thì 23:00 chặn; khung sau có lại; hai máy chia nhau; dời giờ sớm hơn không có thêm phút |
| **I67** | Loại app. `Block.targetCategories` (`game`, `social`, `video`, …): ở điện thoại, `appTargets` gồm cả mọi app thuộc các loại đó (`World.categoryApps`, của riêng máy, điện thoại điền lúc khởi động và khi có app mới hay bị gỡ: `BlockEvent.AppCategories`). App của chính xrnrule, màn hình chính, điện thoại và Cài đặt không bao giờ thuộc loại nào: lớp ngoài bỏ chúng ra. Laptop không có loại app. Với I6, một loại chỉ chung với chính loại đó: block HABIT theo loại không mở app mà block HABIT khác gọi đúng tên, và ngược lại. App nào thuộc loại nào đổi theo app đang cài và chỉ điện thoại biết, nên nếu mở được thì không form hay phép trộn nào thấy hết đường đó (gỡ app, tạo block, cài lại). | `i67_*`: game mới cài bị chặn ngay; bỏ loại là nới lỏng; laptop không chặn gì vì loại; block theo loại không mở block gọi đúng tên app |
| **I68** | Cuộc gọi luôn qua được. `BlockEvent.CallChanged(pkg)`: app đang gọi hay đổ chuông (lớp ngoài: chế độ âm thanh là gọi, app khai báo nó gọi được, và nó đang chạy foreground service bắt đầu cùng cuộc gọi; chưa biết service nào thì chỉ app đầu tiên ở trước mặt từ lúc có cuộc gọi, trừ khi app ở trước mặt lúc cuộc gọi bắt đầu đang chạy service như vậy: đó là cuộc gọi của nó, như của trình duyệt). Trong lúc đó shield bỏ qua đúng app ấy, dù luật nào, kể cả lockdown, hardcore và khóa; không đếm phút nào của nó, không ghi lần bị chặn. Khởi động lại thì quên. | `i68_*`: app bị chặn đổ chuông → mở; hết gọi → chặn lại; app khác vẫn chặn; phút gọi không tính |
| **I69** | Giữ một block tới một giờ. `StartLockdown(blockId, untilWall)` tạo `Lockdown` cho **bất kỳ** block nào đang có hiệu lực (`inForce`), độ dài `untilWall − now_wall`, đếm bằng monotonic như I21. Chỉ kéo dài: kết thúc không muộn hơn lần đang chạy, đã qua, hay xa hơn `HOLD_MAX_MS` (24 h) → no-op. Đang giữ thì block chặn mọi target (`BlockReason.LOCKDOWN`), bất kể hạn mức, habit đã mở, phút đã mua hay Pause; không mua phút được. Không sự kiện nào kết thúc sớm: tắt hay xóa block (có guard) thì hết. Không có `untilWall` thì như cũ, chỉ block `LOCKDOWN`. Chung như mọi lockdown (§2.4: kết thúc muộn hơn thắng). | `i69_*`: block hạn mức còn phút → giữ tới giờ; giờ sớm hơn không đổi gì; unlock, Pause, phút mua không mở; laptop cũng giữ; hết giờ mở lại |
| **I70** | Mọi thứ trừ một danh sách. `Block.everything`: ở điện thoại block phủ **mọi app** mở được của máy (`World.categoryApps[Defaults.ALL_APPS]`, điện thoại điền cùng `AppCategories`: mọi app có biểu tượng mở, trừ những gì luôn tự do như ở I67: app của xrnrule, màn hình chính, điện thoại, bàn phím, giao diện hệ thống, Cài đặt) trừ `Block.exceptApps`, và **mọi site** trừ `exceptSites` và trang của chính engine (`Sites.alwaysFree`: `127.0.0.1`, `localhost`; vị trí không mang cổng, nên mọi trang trên hai host đó đều tự do với block mọi thứ, chỉ với nó). Ở laptop chỉ có site: app laptop vẫn chỉ là `targetDesktopApps`, nên nó không đóng cửa sổ nào. `exceptApps` chỉ có nghĩa khi `everything`. Khi một block như vậy chặn ở đây (target `Sites.ALL`: chỉ luật của cả block), `ShieldPlan.allSites` và mọi host bị chặn trừ `ShieldPlan.allExcept` (giao `exceptSites` của các block đó); extension làm theo (`SiteRules.all`, `allExcept`), và lúc engine im lặng (I48) chặn mọi site (`SiteRules.watchedAll`, tách khỏi `watched`, mà extension trước 2.5 biến thành luật trình duyệt từ chối). Một site có tên trong trần (I64) của nó vẫn được xét riêng như site có tên. I6, I67: mọi thứ là một loại riêng. Hai block chung một app qua nó chỉ khi **cả hai** là mọi thứ và cùng phủ app đó; chung một site khi cả hai gọi tên nó (`targetSites`) hay cả hai là mọi thứ, không bao giờ khi một bên gọi tên còn bên kia phủ vì là mọi thứ. Nên unlock của block mọi thứ không mở YouTube cho block YouTube, và ngược lại. App nó gọi tên (`targetPackages`) và loại app của nó vẫn bị chặn, kể cả khi có trong `exceptApps`, nên trộn hai bản (`strictest`) không bao giờ thả app bên kia gọi tên. Nới lỏng: bỏ `everything`; thêm app vào `exceptApps` của block đang là mọi thứ. | `i70_*`: app mới cài bị chặn; app trong danh sách và app luôn tự do không; laptop chỉ chặn site; mọi site trừ ngoại lệ, trang engine luôn mở; hai block mọi thứ mở cho nhau, block mọi thứ không mở block YouTube; bỏ hay thêm ngoại lệ là nới lỏng; engine im lặng thì extension chặn mọi site |
| **I71** | Kênh không tính. `Block.freeChannels`: kênh video (khóa như xrntube viết: `@handle` chữ thường, ký tự ngoài ASCII mã hóa phần trăm như trong địa chỉ, hay id `UC…`; `Channels.key` đưa cái gõ trong form và dấu trên trang về khóa đó) mà thời gian xem không tính vào block này. Trang mang dấu (xrntube đặt trên `documentElement`: `data-xrntube-channels`, mọi khóa của chủ video), extension của xrnrule đọc và báo kèm nhịp tim, lớp ngoài gửi `ForegroundChanged(pkg, site, channels)`; `World.foregroundChannels` của riêng máy. Lúc site ở trước mặt có một kênh trong `freeChannels` của block phủ site đó: không tính phút hạn mức (I19), trần (I64), lượt liên tục (I32), nghỉ dần (I66), lượt mở (I52) hay lượt dùng của unlock tự điều tiết (I41) cho **block đó**; timer chờ (I4) như cũ; block khác vẫn tính. Chặn thì vẫn chặn: hết hạn mức thì site đóng cả, kênh đó cũng vậy. Tiếng ở nền (I47) không mang kênh nên vẫn tính. Danh sách là của block, gõ trong form, không đọc từ danh sách "không bao giờ chặn" của xrntube, nên sửa xrntube không qua được guard: thêm kênh là nới lỏng (qua guard như mọi sửa), bỏ thì không. Dấu chỉ được đọc khi site ở trước mặt là YouTube (`Channels.onVideoSite`), nơi duy nhất xrntube đặt nó. Giới hạn: chương trình chạy trên trang YouTube (userscript) đặt được dấu đó. | `i71_*`: xem kênh trong danh sách 10 phút không tốn phút; kênh khác tốn; block khác vẫn tính; hết hạn mức thì kênh đó cũng bị chặn; thêm kênh là nới lỏng, bỏ thì không |
| **I72** | Xem nốt video. `Block.finishVideoMs` (0 = không). `VideoChanged(video)`: video đang phát ở trang trước mặt, `VideoNow(key, endsAtMonotonic)` (extension báo phần còn lại theo tốc độ đang phát; null khi không phát); `World.video` của riêng máy. Khi hạn mức ngày (I19) hay một trần (I64) của block **vừa** hết cho site ở trước mặt (trước sự kiện chưa hết, sau thì hết), mà video còn chạy, còn ≤ `finishVideoMs`, block không đang khóa (I50), và hôm nay block chưa cho lần nào (`HabitProgress.finishedAtWall`, qua `AllowanceUse.finishedAtWall` sang máy khác: mọi máy chung một lần, trừ `perDevice`) → `World.finishing[blockId] = Finishing(key, untilMonotonic = endsAt + FINISH_SLACK_MS)` (riêng máy) và `finishedAtWall = now_wall`. Tới `untilMonotonic`, lúc video ở trước mặt vẫn là `key`, hạn mức ngày và trần đã hết của block đó không chặn; video khác hay không có video thì chặn như thường. Giờ chặn, nghỉ bắt buộc, lượt mở, giữ (I69) không bị nhấc. Hết hạn mức lúc không xem video, hay video còn dài hơn, thì không có. Đồng hồ góc đếm tới `untilMonotonic` (`UNLOCK`). Bật hay tăng là nới lỏng. | `i72_*`: hết hạn mức giữa video còn 4 phút → xem nốt, rồi chặn; video khác chặn ngay; lần thứ hai trong ngày, kể cả ở máy kia, không có; video còn dài hơn thì chặn; khóa thì không có |
| **I73** | Phần mở khóa riêng của habit item. `ChecklistItem.unitAmount` (phần nghìn, 0 = theo habit, I36): với habit số `AT_LEAST`, mỗi lần mở khóa cần, và tiêu (I24), đúng lượng này ("mỗi 2.000 bước"); `AT_MOST` vẫn không mở gì; habit `CHECK` bỏ qua nó. `BlockEngine.unitOf` thay mọi chỗ đọc `Habit.unlockUnit` cho một item (I24, I36, I55). Nới lỏng (`itemsLoosen`, chỉ xét item nên hai bên trộn xét như nhau): lượng nhỏ hơn, bỏ lượng riêng, hay đặt lượng riêng cho item chưa có (không biết lượng của habit nên coi như nhỏ hơn). | `i73_*`: 5.000 bước với mỗi 2.000 → mở hai lần, lần ba chờ tới 6.000; nhỏ đi là nới lỏng, lớn lên thì không |
| **I74** | Để dành cho cuối tuần. `Block.bank` (chỉ HABIT; bật là nới lỏng). `SaveCredit(blockId)`: block `EARNED` có credit, còn chỗ → tiêu habit như redeem (I24), ghi `World.bank["blockId@deviceId@now_wall"] = min(credit, chỗ còn)` rồi về `ARMED` như I10; không thì no-op. Chỗ còn = `BANK_MAX_MS` (60 phút) trừ những gì đã để cho **cuối tuần đó** (của một mốc: thứ Bảy cùng tuần thứ Hai–Chủ nhật, ngày theo `Clock.zone()`). `OpenBank(blockId)`: thứ Bảy hay Chủ nhật, block `ARMED`, không bị luật của chính nó giữ (`holds`), còn phút cho cuối tuần này (`min(60 phút, Σ để dành) − Σ đã mở`; ở điện thoại, block được canh (`BlockEdits.guarded`) chỉ tính phần chính điện thoại để dành, theo `deviceId` trong khóa: cái kiếm ở máy khác nó không kiểm được, I55) → session như redeem, dài `min(còn, dailyCapMs − committed)` (I9: trong hạn mức mở khóa mỗi ngày), tự điều tiết nếu block vậy, không `paid`, và `World.bankUsed[session.key] = độ dài`; không còn gì thì no-op. Cả hai chung (§2.4). Phút để dành hết dùng được khi cuối tuần đó qua, hay `bank` tắt. Ở điện thoại, session từ máy khác cho block được canh vẫn theo I55, `bankUsed` nhận từ máy khác chỉ thêm vào, không bớt hay giảm cái nó đã có, và phần `bank` mang `deviceId` của chính điện thoại chỉ lấy từ bản của nó (khóa giả từ máy khác không tính). | `i74_*`: để 15 phút thứ Tư → thứ Bảy mở 15 phút; thứ Sáu không mở được; tới 60 phút thì không để thêm; trong hạn mức ngày; được canh thì điện thoại chỉ mở phần nó để; hai máy chung; tuần sau thì hết |
| **I75** | Entry tự ghi. `EntryRecord.auto` / `HabitEntry.auto`: nguồn đã tự ghi entry đó (habit server tự điền: `"steps"`, `"cards"`, …), rỗng = ghi tay. Nhận từ server (I38) thì giữ; mọi lần ghi ở máy này (I35, I37) là ghi tay (`auto = ""`), trộn mà bản ở máy này thắng cũng vậy, và bản gửi lên không mang `auto` (server bỏ dấu của nó). Engine không xét khác: entry tự ghi mở block như entry tay; các màn hình đánh dấu nó. Server chỉ điền ngày habit hôm nay và không bao giờ ghi đè entry ghi tay (lớp ngoài, `xrnloop-sync`). | `i75_*`: nhận entry tự ghi giữ nguồn; thêm ở đây thành ghi tay; trộn số với phần thêm ở đây thành ghi tay |
| **I76** | Giờ ngoài: sự kiện Focus và giờ ngủ. `Block.followFocus`, `Block.followBed` (tắt là nới lỏng). `World.outside` (chung): `"kind:id"` → `OutsideHours(kind, startWall, endWall)`, `kind` là `focus` (sự kiện của lịch tên Focus hay có `#focus`, server của xrnrule đọc từ hub trên cùng máy) hay `bed` (giờ ngủ tới giờ báo thức, provider chỉ đọc của xrntool). Lớp ngoài đọc rồi gửi `OutsideRead(kind, hours)`, chỉ khi đọc được (không đọc được không phải là không có): giờ của `kind` đó chưa bắt đầu thay bằng danh sách mới; giờ **đã bắt đầu** ở lại, kể cả khi sự kiện bị xóa, và chỉ dài ra; mục hỏng (kết thúc không sau bắt đầu, dài quá `OUTSIDE_MAX_MS`, đã qua, hay bắt đầu xa hơn `OUTSIDE_AHEAD_MS`) bị bỏ. Trong một mục đang chạy (`startWall ≤ now_wall < endWall`) của loại block theo: block chặn như giờ chặn (`BlockReason.HOURS`, I44: habit không mở; phút mua và Pause như giờ chặn), không có phút nghỉ dần (I66); đồng hồ góc đếm tới lúc nó bắt đầu (`HOURS`). Trộn (§2.4) theo khóa, ba chiều; sweep bỏ mục đã kết thúc quá `OUTSIDE_KEEP_MS`. | `i76_*`: sự kiện Focus 14:00–15:00 → block theo nó chặn trong giờ đó, block khác không; xóa sự kiện lúc 14:10 không mở; dời trước khi bắt đầu thì theo; bản trên server bỏ giờ đang chạy không được; tắt là nới lỏng |

Hằng số mặc định (cấu hình qua Settings, nhưng đây là default hợp đồng):

```
creditTtlMs        = 2 * 60 * 60 * 1000      // I1
dailyCapMs         = 60 * 60 * 1000          // I9
skewToleranceMs    = 5_000                   // I3
unlockWarningMs    = 30_000                  // cảnh báo trước khi cắt (G3)
overridePhrase     = "I choose to keep scrolling"   // I34
overrideWaitMs     = 45_000                  // I34
overrideGrantMs    = 10 * 60 * 1000          // I34
overridesPerDay    = 2                       // I34, mỗi block
focusBreakMs       = 5 * 60 * 1000           // I37, nút "Nghỉ 5 phút"
loosenWaitMs       = 60_000                  // I57: chờ ở máy nhận
loosenWaitsMs      = 1, 2, 5, 10 phút        // I62: lần 1, 2, 3, từ 4 trong loosenLogMs
loosenLogMs        = 7 * 24 * 60 * 60 * 1000 // I62
loosenHour         = 6                       // I61: 06:00 hôm sau
windDownSpanMs     = 60 * 60 * 1000          // I66
holdMaxMs          = 24 * 60 * 60 * 1000     // I69
finishSlackMs      = 10_000                  // I72: sau lúc video hết
bankMaxMs          = 60 * 60 * 1000          // I74: mỗi block, mỗi cuối tuần
bankKeepMs         = 16 * 24 * 60 * 60 * 1000 // I74
outsideMaxMs       = 24 * 60 * 60 * 1000     // I76: một mục dài nhất
outsideAheadMs     = 48 * 60 * 60 * 1000     // I76: bắt đầu xa nhất
outsideKeepMs      = 24 * 60 * 60 * 1000     // I76: sau lúc kết thúc
```

---

## 4. Cổng (ports) — `:domain` định nghĩa interface, Android hiện thực

```
interface Clock {
    fun nowMonotonicMs(): Long     // SystemClock.elapsedRealtime()
    fun nowWallMs(): Long          // System.currentTimeMillis()
    fun zone(): ZoneId             // múi giờ mà ngày và lịch theo, xem I54; wall của cả hai máy đã bỏ giờ chỉnh tay (ClockGuard)
}

interface PersistPort {
    fun loadWorld(): World                       // toàn bộ blocks + progress + credits + sessions + lockdowns
    fun save(world: World)                       // atomic, cả World; phải xong trước khi engine đụng shield
}

interface ShieldPort {
    fun apply(plan: ShieldPlan)                  // ShieldPlan(blockedPackages, blockedSites) — trạng thái mong muốn đầy đủ
}

interface Telemetry {                            // cho Insights; khi bật sync, còn gửi lên server của người dùng (trang Review)
    fun onBlockedImpression(pkg: String, atWallMs: Long)
    fun onSiteBlocked(host: String, atWallMs: Long)   // I51
    fun onMinutesBought(blockIds: Set<String>, ms: Long, atWallMs: Long)   // I51
    fun onBreakTaken(ms: Long, atWallMs: Long)   // I51
    fun onRuleChanged(change: RuleChange, atWallMs: Long)   // I59
    fun onWouldBlock(blockId: String, target: String, atWallMs: Long)   // I63
    fun onHabitCompleted(blockId: String, atWallMs: Long)
    fun onUnlockConsumed(blockId: String, ms: Long, atWallMs: Long, startedAtWall: Long)  // startedAtWall: tên phiên (I28), các thiết bị cùng phiên ghi cùng một tên
}
```

`BlockEngine` là hàm thuần trên `World` + sự kiện + `Clock`; nó **không** tự gọi `ShieldPort`.
Nó trả về `Outcome(newWorld, shieldPlan?, effects[])`. `shieldPlan != null` ⟺ phép chiếu chặn
hiện tại khác `World.appliedShield` (plan đã phát lần trước, được ghi lại trong World) hoặc là
`BootOrColdStart`. So với plan đã phát — không so với phép chiếu của World cũ — vì
`SCHEDULE`/`LOCKDOWN`/ngày mới đổi kết quả chặn chỉ bằng thời gian trôi. Lớp Android:
1. `PersistPort.save(outcome.world)`
2. nếu `outcome.shieldPlan != null` → `ShieldPort.apply(...)`
3. phát `outcome.effects` (notification cảnh báo 30s, telemetry, ...).

Thứ tự 1→2 là hiện thực của **I7**.

---

## 5. Sự kiện đầu vào của engine

```
sealed interface BlockEvent {
    data class ForegroundChanged(val pkg: String?, val site: String? = null,
                                 val channels: Set<String> = emptySet()) : BlockEvent  // app + host trình duyệt đang mở + kênh (I71)
    data class VideoChanged(val video: VideoNow?)           : BlockEvent   // I72
    data class SaveCredit(val blockId: String)              : BlockEvent   // I74
    data class OpenBank(val blockId: String)                : BlockEvent   // I74
    data class OutsideRead(val kind: String, val hours: Map<String, OutsideHours>) : BlockEvent   // I76, theo "kind:id"
    data object Tick                                         : BlockEvent   // ~1s khi có timer/session/mode ≠ HABIT
    data class ToggleChecklistItem(val itemId: String, val done: Boolean) : BlockEvent
    data class Redeem(val blockId: String)                  : BlockEvent
    data class UserResetEarned(val blockId: String)         : BlockEvent
    data class TimerControl(val blockId: String, val running: Boolean)     : BlockEvent  // nút "Bắt đầu"
    data class StartLockdown(val blockId: String, val untilWall: Long? = null) : BlockEvent   // I21, I69
    data class AppCategories(val byCategory: Map<String, Set<String>>) : BlockEvent   // I67
    data class CallChanged(val pkg: String?)                : BlockEvent   // I68
    data class StartPause(val durationMs: Long = 15 * 60 * 1000) : BlockEvent  // I25
    data object EndPause                                     : BlockEvent   // I25
    data class SharedStateMerged(val base: SharedState?, val remote: SharedState) : BlockEvent  // §2.4, I26/I27
    data class BeginOverride(val blockIds: Set<String>)     : BlockEvent   // I34
    data object CancelOverride                               : BlockEvent   // I34
    data class ClaimOverride(val phrase: String)            : BlockEvent   // I34
    data class LogHabit(val habitId: String, val amount: Long) : BlockEvent   // I35
    data class SetHabitEntry(val habitId: String, val epochDay: Long, val value: Long, val notes: String? = null) : BlockEvent  // I35, null = giữ ghi chú
    data class HabitServerPulled(val habits: List<HabitRecord>, val entries: List<EntryRecord>, val seq: Long, val dayStartHour: Int?) : BlockEvent  // I38
    data class HabitServerPushed(val sent: HabitPush, val accepted: HabitAcceptance, val rejectedHabits: List<HabitRecord>,
                                 val rejectedEntries: List<EntryRecord>) : BlockEvent  // I38
    data class StartFocus(val habitId: String)              : BlockEvent   // I37
    data class PauseFocus(val breakMs: Long = 0)            : BlockEvent   // I37
    data object EndFocus                                     : BlockEvent   // I37
    data object BootOrColdStart                              : BlockEvent
}
```

- `ForegroundChanged`: trước hết cộng giờ cho foreground *cũ* (timer HABIT theo I4/I16/I18,
  hạn mức ALLOWANCE theo I19), rồi mới đổi sang `pkg`/`site` mới. `site` chỉ khác null khi
  `pkg` là trình duyệt và lớp Android đọc được host; màn hình tắt ⇒ lớp Android gửi
  `ForegroundChanged(null)` để không cộng giờ lúc máy khóa.
- `Tick`: kiểm I1 (credit hết hạn), I3 (tamper), UNLOCKED timeUp, phát cảnh báo 30s.
- Credit sắp mất (I1): lớp ngoài hỏi `LapseNotices.due` và báo **một lần** cho mỗi credit, 10 phút
  trước lúc mất (`LAPSE_NOTICE_MS`; lúc mất = `lapseAtWall`: hết `creditTtlMs` hoặc hết ngày, cái
  nào tới trước). Chỉ báo khi mở được ngay hoặc còn để dành được (I74), và không báo cho credit do
  riêng habit item làm ra: ghi chép còn đó nên nó được làm ra lại ngay. Báo không đổi gì ở state.
- `ToggleChecklistItem`: chỉ hiệu lực khi block ARMED (I12) và item không phải habit item (I23);
  sau khi toggle, kiểm `triggerMet`.
- `SharedStateMerged`: lớp ngoài (điện thoại: `SharedSync`; laptop: daemon) gửi sau khi đọc server;
  engine trộn và nhận ngay trong `reduce`, dưới mutex của store, nên không chạy đua với sự kiện
  khác. Xem §2.4.
- `LogHabit` / `SetHabitEntry` / `StartFocus` / `PauseFocus` / `EndFocus`: ghi habit (I35) và đồng
  hồ tập trung (I37); habit item của mọi block `ARMED` được tính lại sau mọi sự kiện (I36), nên ghi
  ở máy kia (qua `HabitServerPulled`) cũng làm block ở đây `EARNED`.
- `HabitServerPulled` / `HabitServerPushed`: một vòng đồng bộ với habit server (§2.5, I38). Đọc
  thất bại thì lớp ngoài **không** gửi gì; engine không bao giờ coi "không đọc được" là "chưa làm".
- `VideoChanged`: lớp ngoài gửi khi video ở trang trước mặt đổi, hay lúc nó hết dời hơn 5 s (tua,
  tốc độ, dừng); trang trước mặt không còn báo thì `null` (I72). `ForegroundChanged` sang site khác
  bỏ `video` (video của trang cũ không bao giờ thành của trang mới), nên lớp ngoài gửi
  `VideoChanged` **sau** `ForegroundChanged` của cùng một lần báo.
- `OutsideRead`: như habit server, chỉ khi đọc được; đọc thất bại không gửi gì (I76).
- `BootOrColdStart`: `rebuild()` — xem I8.

---

## 6. Những gì KHÔNG thuộc hợp đồng này

- Chiến lược phát hiện foreground (UsageStats vs Accessibility) — chi tiết Android, xem `app/.../block/ForegroundAppDetector.kt` (usage access, không Accessibility).
- Cách biết trình duyệt đang mở site nào (extension của xrnrule trong trình duyệt, báo host cho
  app/daemon qua `127.0.0.1`, mỗi lần gọi ký bằng khóa ghép đôi, I56) và thống kê thời gian theo
  website — chi tiết lớp ngoài; engine chỉ nhận `site` qua `ForegroundChanged`.
- Thời gian dùng theo app và site (Insights, ở điện thoại và laptop, `docs/laptop-screen-time.md`):
  chỉ là thống kê, **không bao giờ** vào engine, nên dừng, hỏng hay xóa nó không qua được giới hạn
  nào. Hạn mức vẫn đếm theo I19 (phần mọi máy cộng lại, trừ `perDevice`), không theo thống kê này;
  máy không dùng (khóa màn hình, ngủ, không chạm phím chuột) chỉ dừng thống kê, không dừng hạn mức.
- Habit server (`xrnloop-sync`), giao thức HTTP của nó và lúc nào đồng bộ; nhắc nhở, widget, biểu
  đồ — chi tiết lớp ngoài; engine chỉ nhận `HabitServerPulled`/`HabitServerPushed` (§2.5). Luật
  điểm số, chuỗi ngày và tự điền của Loop nằm ở `LoopRules` trong `:domain` (port từ Loop, test bằng
  số liệu test của Loop), dùng chung cho engine (I23) và biểu đồ.
- Server đồng bộ (`server/xrnrule-sync.py`), giao thức HTTP, lúc nào đồng bộ và cách laptop phát
  hiện app/website — chi tiết lớp ngoài; engine chỉ nhận `SharedStateMerged` (§2.4).
- Giao diện overlay và các màn hình — `app/.../block/OverlayShieldPort.kt`, `app/.../ui/`.
- Cơ chế sống sót (foreground service, WorkManager, OEM autostart) — `BlockerForegroundService`, `ServiceWatchdogWorker`, `BootReceiver`, `OemAutostart` trong `app/`.
- Device Admin / anti-bypass — module `:hardcore`, `SettingsGuardOverlay`, `HardcoreGuard`. Lúc một
  block áp dụng ở điện thoại đang khóa (I39), Settings và app bảo mật của hãng (nơi có Force stop và
  tắt Usage access, hai thứ dừng mọi block) chỉ mở sau 60 s chờ như một sửa nới lỏng, rồi mở 5 phút
  (`SettingsGate`, `SettingsWait`): khóa không có lối tắt (I50), mà Settings không bao giờ bị khóa hẳn.
- Health Connect / Location / Beacon — phase E.

---

## 7. Ghi chú test

- `:domain` dùng `FakeClock`, `InMemoryPersist`, `RecordingShield` — không JUnit-Android, không Robolectric.
- Mỗi bất biến I1–I76 có ít nhất một test đặt tên `i01_...` ... `i76_...` (I58–I69 ở `RulesThatStayTest`, I70–I76 ở `EarningTest`) (I54 thêm `ClockGuardTest` ở desktop và app, `ZoneGuardTest` ở app; I55 ở `EarnedElsewhereTest`; I56 ở `ExtensionPairingTest`, và ở lớp ngoài `LocalServerTest`, `ExtensionServerTest`, `extension/test`); quy tắc sửa block (§2.3) nằm ở `BlockEditsTest`, bảng trộn (§2.4) ở `SharedStateTest`.
- Các tiêu chí nghiệm thu ban đầu map thành test tích hợp cấp `:domain` trong `AcceptanceTests.kt`,
  chạy chuỗi sự kiện end-to-end trên engine.
