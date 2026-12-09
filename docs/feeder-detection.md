# Feeder/throw detection (issue #268)

Same-owner battles are legitimate and count on the public ladders
(the exclusion in PR #256 was reverted in #267). Throwing is caught
behaviorally instead: an admin-only report flags pairings where a
robot scores anomalously low against a same-owner sibling relative
to its field performance. **Flags are for admin review only — no
automatic penalty, exclusion, or standings change.**

Surface: Admin page → "Feeder flags", backed by
`GET /public-ladders/admin/feeder-report` (admin JWT required,
`no-store`). Implementation:
`championship-service/championship_service/domain/feeder_detection.py`.

## Method

Computed over the counted public-ladder battles of the current
robot versions (the same battle set standings use), taken from the
mega ladder so dual-counted battles are seen once. For each ordered
same-owner pair (candidate feeder A, sibling beneficiary B):

- **Field APS** for A and B: mean per-opponent percent against
  opponents owned by someone else. Same-owner opponents are excluded
  from both baselines, so other feeders cannot inflate B's baseline
  or deflate A's. Unclaimed robots (no owner) are never a
  same-owner pairing, but do count as field opponents.
- **Expected percent** for A vs B:
  `50 + field_aps(A) − field_aps(B)`, clamped to [5, 95].
  Adjusting for B's strength is what keeps a merely weak robot
  (low everywhere, especially against a strong sibling) from
  flagging: its expectation is already low, so the gap stays small.

A pairing flags only when **all** of these hold:

| Threshold | Value | Why |
|---|---|---|
| Scored battles vs sibling | ≥ 3 | One bad battle is not a pattern; the pairing cap is 10, so 3 is reachable early. |
| Field history (both robots) | ≥ 5 other-owner opponents and ≥ 10 scored field battles | Baselines must mean something before they accuse anyone. |
| Gap | observed ≥ 25 points below expected | Far outside normal matchup variance for a sustained pairing. |
| Observed percent | < 45 | The feeder must actually be losing the pairing; a strong robot scoring 55 against a weak sibling is not feeding it points. |
| Sustained | ≥ ⅔ of battles individually ≥ 15 points below expected | A single shutout among normal battles cannot carry a flag. |

Thresholds are constants in `feeder_detection.py` and echoed in the
report payload. Tune them there if real flags prove noisy or silent.

## Evidence in each flag

Battle count, observed vs expected percent, gap, both field APS
values and sample sizes, per-battle percents, battle ids, and a
Watch link to the latest battle. Plus cheap signals from the stored
BattleResult payloads, against the sibling versus against the
field: bullet-damage share, survival share, ram damage per battle,
firsts share, and forfeit counts/reasons. A feeder that stops
shooting shows a bullet share near zero against the sibling while
normal against the field; deliberate ramming shows up in ram damage.

Forfeit battles count in the percent (as they do in standings APS);
the forfeit evidence lets the admin dismiss infra-caused flags
(e.g. repeated `invalid_recording` against one sibling).

## Known limits / deferred

- **Matchup false positives.** A sibling tuned — even innocently,
  by shared authorship — to counter A's movement or gun produces
  exactly this signature. That is why this is a review list.
- **Recording signals deferred.** Movement distance, shots fired,
  wall damage, and suicide patterns live in the battle recordings
  in battle-service; championship-service stores only result
  payloads. Mining recordings for flagged pairings is a follow-up
  if payload signals prove insufficient.
- **Alt-account feeders deferred.** A feeder under a different
  account feeding one beneficiary would need the same statistics
  without the same-owner anchor; the false-positive surface is much
  larger (every bad matchup in the ladder becomes a candidate), so
  it is out of scope until same-owner detection is proven useful.
- **Current versions only.** Uploading a new version resets the
  counted battle set (as in standings), so historical throwing by
  an old version stops flagging. Acceptable for a review aid;
  revisit if version churn is used to dodge flags.
