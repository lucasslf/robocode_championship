"""Single APS (average percentage score) implementation (#91).

Shared by public-ladder standings, robot detail, promotion (via
standings order) and private-ladder standings, so they can never
disagree. Rules:

- Per opponent, percent = 100 * own / (own + opponent) on summed
  scores across their battles.
- A 0-0 pairing carries no information: its percent is None and it
  is excluded from APS (previously standings counted it as 50.0
  while robot detail excluded it).
- APS is the mean of the defined per-opponent percents, or None
  when no pairing is defined.
- Ranking uses a coverage-adjusted score: APS shrunk toward 50 by
  scored pairing coverage (division opponents with a defined
  percent / division opponents possible), so a 1-battle robot
  cannot outrank a proven one. Raw
  APS is still reported unchanged.
- Provisional means scored coverage below half the division (the
  adjusted score is still dominated by the shrinkage prior) or no
  defined pairing at all. Only scored division pairings count:
  0-0 pairings (double forfeits) carry no ranking information, so
  facing 12/12 with one scored pairing is coverage 1/12 and stays
  provisional, not full coverage at that pairing's APS.
  `scored_pairings`/`no_score_pairings`/`no_score_battles` make
  that state explicit instead of looking like "no battles yet".
- Pairings/coverage count only opponents in the robot's current
  division. APS/battles/total score still cover every counted
  battle in the ladder, including cross-division battles left by
  dual counting or promotion/relegation, so a robot's APS does not
  reset when it changes division; those battles just cannot inflate
  its division pairing coverage (previously an access robot could
  show e.g. 10/8 pairings and lose its provisional flag without
  facing half its division). `division_battles` (vs current-division
  opponents, lining up with pairings) plus
  `cross_division_battles` (the rest) split `battles` so the total
  never reads as unexplained next to pairings; the scheduler caps
  battles per pairing (10 by default), so e.g. 110 division battles
  across 11 pairings is the cap working, not a rerun loop.
"""

PROVISIONAL_COVERAGE = 0.5


def pairing_percent(own, opponent):
    """Percent score vs one opponent, None for a 0-0 pairing."""
    total = (own or 0) + (opponent or 0)
    if total <= 0:
        return None
    return 100.0 * (own or 0) / total


def pairing_percents(vs):
    """Defined percents from {opponent_id: [own, opponent]}."""
    percents = []
    for own, opponent in vs.values():
        percent = pairing_percent(own, opponent)
        if percent is not None:
            percents.append(percent)
    return percents


def compute_aps(vs):
    """APS from {opponent_id: [own, opponent]}, rounded, or None."""
    percents = pairing_percents(vs)
    if not percents:
        return None
    return round(sum(percents) / len(percents), 2)


def coverage(pairings, possible):
    """Fraction of possible opponents faced, capped at 1."""
    if possible <= 0:
        return 1.0
    return min(1.0, pairings / possible)


def rank_score(aps, pairings, possible):
    """Coverage-adjusted APS used for ranking, or None."""
    if aps is None:
        return None
    adjusted = 50.0 + (aps - 50.0) * coverage(pairings, possible)
    return round(adjusted, 2)


def is_provisional(aps, pairings, possible):
    return aps is None or \
        coverage(pairings, possible) < PROVISIONAL_COVERAGE


def standing_fields(vs, battles, total_score, possible, pairings=None,
                    no_score_battles=0, scored_division_pairings=None,
                    division_battles=None):
    """APS/coverage fields shared by every standings row.

    `vs` covers every counted opponent (it drives APS), while
    `pairings` is the distinct current-division opponents faced and
    `possible` the other robots in that division; callers with no
    divisions (private ladders) omit `pairings` and every opponent
    counts. Pairings are clamped to [0, possible] so the displayed
    x/(n-1) can never exceed its denominator.

    `division_battles` splits `battles` into battles vs
    current-division opponents (the ones pairings counts) and
    `cross_division_battles` (dual-counted / promotion history);
    callers with no divisions omit it and every battle is a
    division battle. APS still covers all of them either way.

    `scored_pairings` counts the defined (non-0-0) pairings in
    `vs` — like APS it covers cross-division opponents too — and
    `no_score_battles` is the caller's count of finished battles
    that ended 0-0 (double forfeits included), which the aggregated
    `vs` cannot recover once a later battle vs the same opponent
    scores.
    """
    aps = compute_aps(vs)
    possible = max(0, possible)
    scored_pairings = len(pairing_percents(vs))
    if pairings is None:
        pairings = len(vs)
        if scored_division_pairings is None:
            scored_division_pairings = scored_pairings
    elif scored_division_pairings is None:
        # Legacy callers that only know opponents faced: assume
        # every faced pairing scored (public ladders pass the
        # exact scored count).
        scored_division_pairings = pairings
    battles = max(0, battles)
    if division_battles is None:
        division_battles = battles
    division_battles = max(0, min(division_battles, battles))
    pairings = max(0, min(pairings, possible))
    scored_division_pairings = max(
        0, min(scored_division_pairings, pairings))
    # Coverage, rank shrinkage and provisional status measure
    # scored division pairings, not merely faced ones: a 0-0
    # pairing (double forfeit) carries no ranking information, so
    # 11 no-score pairings plus one 100% pairing must not read as
    # full coverage with rank_score 100 and provisional False.
    return {
        'aps': aps,
        'rank_score': rank_score(
            aps, scored_division_pairings, possible),
        'coverage': round(
            coverage(scored_division_pairings, possible), 4),
        'pairings': pairings,
        'pairings_possible': possible,
        'scored_pairings': scored_pairings,
        'scored_division_pairings': scored_division_pairings,
        'no_score_pairings': len(vs) - scored_pairings,
        'no_score_battles': max(0, no_score_battles),
        'battles': battles,
        'division_battles': division_battles,
        'cross_division_battles': battles - division_battles,
        'total_score': total_score,
        'provisional': is_provisional(
            aps, scored_division_pairings, possible),
    }


def sort_key(row):
    """Rank by adjusted score, then raw APS, then total score."""
    return (
        row['rank_score'] is None,
        -(row['rank_score'] or 0),
        -(row['aps'] or 0),
        -row['total_score'],
        row['robot_id'],
    )
