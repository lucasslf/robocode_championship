"""Feeder/throw detection for same-owner pairings (issue #268).

Same-owner battles are legitimate and count on the public ladders
(the exclusion in PR #256 was reverted in #267); throwing is caught
behaviorally instead. This module only *flags* pairings for admin
review — it never penalizes, excludes, or changes standings.

Method, per ordered same-owner pair (candidate feeder A, sibling
beneficiary B), over the counted public-ladder battles of the
current robot versions (the same battle set standings use, taken
from the mega ladder so each battle is seen once):

- Field APS for A and for B: mean per-opponent percent against
  opponents owned by someone else. Same-owner opponents are
  excluded from both baselines, so other feeders cannot inflate
  B's baseline or deflate A's.
- Expected percent for A vs B: ``50 + field_aps(A) - field_aps(B)``
  clamped to [5, 95]. Adjusting for B's strength is what keeps a
  merely weak robot (low everywhere, and especially low against a
  strong sibling) from flagging: its expected percent is already
  low, so the gap stays small.
- Flag when the observed percent vs B is at least
  ``MIN_GAP_POINTS`` below expected, A is actually losing the
  pairing (observed < ``MAX_OBSERVED_PERCENT``), the shortfall is
  sustained (at least two thirds of the individual battles land at
  least ``SUSTAINED_BATTLE_GAP`` below expected), and both robots
  have enough field history for the baselines to mean anything.

Known false-positive source: genuine matchup effects. A sibling
tuned (even innocently, by shared authorship) to counter A's
movement/gun can produce exactly this signature. That is why the
output is an admin review list with evidence, not a penalty.

Evidence includes cheap recording-adjacent signals from the stored
BattleResult payloads — bullet-damage share, survival share,
ram damage per battle, firsts share, and forfeit counts, each
against B versus against the field. True recording signals
(movement distance, shots fired, wall damage, suicide patterns)
live in the battle recordings in battle-service, not in anything
championship-service stores; mining those is deferred (see
docs/feeder-detection.md). Alt-account feeders (different owner,
one beneficiary) are likewise out of scope for now: the same
statistics would apply, but the false-positive surface is much
larger without the same-owner anchor.
"""

import math

from championship_service.domain import aps as aps_module
from championship_service.domain import public_ladders
from championship_service.domain.common import iso as _iso
from championship_service.domain.common import utcnow as _utcnow
from championship_service.domain.results import BattleResultRecord
from championship_service.infra.db import db

# A pairing needs at least this many scored battles before a
# shortfall reads as sustained rather than one bad battle. The
# scheduler caps pairings at battles_per_pairing (10 by default),
# so 3 is reachable early without waiting for a full pairing.
MIN_PAIRING_BATTLES = 3
# Field baselines (both robots) need this much history: distinct
# other-owner opponents and scored battles against them.
MIN_FIELD_OPPONENTS = 5
MIN_FIELD_BATTLES = 10
# Observed percent must fall at least this far below the
# strength-adjusted expectation...
MIN_GAP_POINTS = 25.0
# ...while actually losing the pairing (a strong robot scoring
# 55 against a weak sibling is not feeding it points)...
MAX_OBSERVED_PERCENT = 45.0
# ...sustained: at least two thirds of the battles individually
# land at least this far below expected.
SUSTAINED_BATTLE_GAP = 15.0

THRESHOLDS = {
    'min_pairing_battles': MIN_PAIRING_BATTLES,
    'min_field_opponents': MIN_FIELD_OPPONENTS,
    'min_field_battles': MIN_FIELD_BATTLES,
    'min_gap_points': MIN_GAP_POINTS,
    'max_observed_percent': MAX_OBSERVED_PERCENT,
    'sustained_battle_gap': SUSTAINED_BATTLE_GAP,
}


def _expected_percent(feeder_field_aps, beneficiary_field_aps):
    return max(5.0, min(95.0, 50.0 + feeder_field_aps
                        - beneficiary_field_aps))


def _result_number(result, *keys):
    for key in keys:
        try:
            return float((result or {}).get(key))
        except (TypeError, ValueError):
            continue
    return 0.0


def _share(own, opponent):
    percent = aps_module.pairing_percent(own, opponent)
    return round(percent, 2) if percent is not None else None


class _Pairing:
    """Aggregated scored battles of one robot against one opponent."""

    def __init__(self):
        self.battles = 0
        self.own_score = 0
        self.opponent_score = 0
        self.battle_percents = []
        self.battle_ids = []
        self.latest_battle_at = None
        self.latest_battle_id = None
        # Stored-payload signals (present only when the caller
        # attached result payloads; see feeder_report).
        self.has_results = False
        self.own_bullet_damage = 0.0
        self.opponent_bullet_damage = 0.0
        self.own_survival = 0.0
        self.opponent_survival = 0.0
        self.own_ram_damage = 0.0
        self.own_firsts = 0.0
        self.own_seconds = 0.0
        self.forfeits = 0
        self.forfeit_reasons = set()

    def add(self, battle, own_side):
        if own_side == 1:
            own, opponent = battle['score_1'], battle['score_2']
            own_result, opponent_result = (battle.get('result_1'),
                                           battle.get('result_2'))
        else:
            own, opponent = battle['score_2'], battle['score_1']
            own_result, opponent_result = (battle.get('result_2'),
                                           battle.get('result_1'))
        percent = aps_module.pairing_percent(own, opponent)
        if percent is None:
            return  # 0-0: no information (double forfeit etc.)
        self.battles += 1
        self.own_score += own or 0
        self.opponent_score += opponent or 0
        self.battle_percents.append(percent)
        if battle.get('battle_id'):
            self.battle_ids.append(battle['battle_id'])
        finished = battle.get('finished_at')
        if finished is not None and (self.latest_battle_at is None
                                     or finished > self.latest_battle_at):
            self.latest_battle_at = finished
            self.latest_battle_id = battle.get('battle_id')
        if own_result is None and opponent_result is None:
            return
        self.has_results = True
        self.own_bullet_damage += _result_number(
            own_result, 'bullet_damage', 'bulletDamage')
        self.opponent_bullet_damage += _result_number(
            opponent_result, 'bullet_damage', 'bulletDamage')
        for prefix, result in (('own', own_result),
                               ('opponent', opponent_result)):
            survival = (_result_number(result, 'survival')
                        + _result_number(result, 'survival_bonus',
                                         'survivalBonus'))
            setattr(self, f'{prefix}_survival',
                    getattr(self, f'{prefix}_survival') + survival)
        self.own_ram_damage += _result_number(
            own_result, 'ram_damage', 'ramDamage')
        self.own_firsts += _result_number(own_result, 'firsts')
        self.own_seconds += _result_number(own_result, 'seconds')
        if isinstance(own_result, dict) and own_result.get('forfeit'):
            self.forfeits += 1
            reason = own_result.get('forfeit_reason')
            if isinstance(reason, str) and reason:
                self.forfeit_reasons.add(reason)

    @property
    def percent(self):
        return aps_module.pairing_percent(self.own_score,
                                          self.opponent_score)


def _field_stats(pairings, robots, owner_id):
    """(field APS, opponents, battles) vs other-owner opponents."""
    percents = []
    battles = 0
    for opponent_id, pairing in pairings.items():
        opponent = robots.get(opponent_id) or {}
        if owner_id is not None and opponent.get('owner_id') == owner_id:
            continue
        if pairing.percent is None:
            continue
        percents.append(pairing.percent)
        battles += pairing.battles
    if not percents:
        return None, 0, 0
    return sum(percents) / len(percents), len(percents), battles


def _signals(pairing, field_pairings):
    """Payload signals vs the beneficiary compared with the field.

    Returns None when no result payloads were attached (the first,
    light-column pass in feeder_report)."""
    if not pairing.has_results:
        return None

    def totals(pairings):
        own_bullet = sum(p.own_bullet_damage for p in pairings)
        opp_bullet = sum(p.opponent_bullet_damage for p in pairings)
        own_survival = sum(p.own_survival for p in pairings)
        opp_survival = sum(p.opponent_survival for p in pairings)
        battles = sum(p.battles for p in pairings)
        return {
            'bullet_damage_share': _share(own_bullet, opp_bullet),
            'survival_share': _share(own_survival, opp_survival),
            'ram_damage_per_battle': (
                round(sum(p.own_ram_damage for p in pairings)
                      / battles, 2) if battles else None),
            'firsts_share': _share(
                sum(p.own_firsts for p in pairings),
                sum(p.own_seconds for p in pairings)),
            'forfeits': sum(p.forfeits for p in pairings),
        }

    field = [p for p in field_pairings if p.has_results]
    return {
        'vs_beneficiary': totals([pairing]),
        'vs_field': totals(field) if field else None,
        'forfeit_reasons_vs_beneficiary': sorted(
            pairing.forfeit_reasons),
    }


def detect_feeders(robots, battles):
    """Flag suspicious same-owner pairings. Pure; no DB access.

    ``robots``: {robot_id: {'owner_id', 'robot_name',
    'owner_username', 'version_label'}} for active ladder members.
    ``battles``: counted finished battles as dicts with robot_1,
    robot_2, score_1, score_2 and optionally battle_id,
    finished_at, result_1, result_2. Returns the report dict the
    admin endpoint serves (minus generated_at).
    """
    pairings = {}  # robot_id -> {opponent_id: _Pairing}
    for battle in battles:
        for own_id, opponent_id, side in (
                (battle['robot_1'], battle['robot_2'], 1),
                (battle['robot_2'], battle['robot_1'], 2)):
            if own_id not in robots or opponent_id not in robots:
                continue
            pairing = pairings.setdefault(own_id, {}).setdefault(
                opponent_id, _Pairing())
            pairing.add(battle, side)

    field = {robot_id: _field_stats(
        pairings.get(robot_id, {}), robots,
        (robots.get(robot_id) or {}).get('owner_id'))
        for robot_id in robots}

    flags = []
    examined = 0
    for feeder_id, robot in robots.items():
        owner_id = robot.get('owner_id')
        if not owner_id:
            continue  # unclaimed robots have no same-owner pairing
        feeder_aps, feeder_opponents, feeder_battles = field[feeder_id]
        for beneficiary_id, pairing in pairings.get(feeder_id,
                                                    {}).items():
            beneficiary = robots[beneficiary_id]
            if beneficiary.get('owner_id') != owner_id:
                continue
            examined += 1
            if pairing.battles < MIN_PAIRING_BATTLES:
                continue
            bene_aps, bene_opponents, bene_battles = \
                field[beneficiary_id]
            if feeder_aps is None or bene_aps is None:
                continue
            if feeder_opponents < MIN_FIELD_OPPONENTS or \
                    feeder_battles < MIN_FIELD_BATTLES or \
                    bene_opponents < MIN_FIELD_OPPONENTS or \
                    bene_battles < MIN_FIELD_BATTLES:
                continue
            observed = pairing.percent
            if observed is None or observed >= MAX_OBSERVED_PERCENT:
                continue
            expected = _expected_percent(feeder_aps, bene_aps)
            gap = expected - observed
            if gap < MIN_GAP_POINTS:
                continue
            below = sum(1 for percent in pairing.battle_percents
                        if percent <= expected - SUSTAINED_BATTLE_GAP)
            if below < math.ceil(2 * pairing.battles / 3):
                continue
            field_pairings = [
                p for opponent_id, p in pairings[feeder_id].items()
                if robots[opponent_id].get('owner_id') != owner_id]
            flags.append({
                'feeder_robot_id': feeder_id,
                'feeder_robot_name': robot.get('robot_name'),
                'feeder_version_label': robot.get('version_label'),
                'beneficiary_robot_id': beneficiary_id,
                'beneficiary_robot_name': beneficiary.get('robot_name'),
                'beneficiary_version_label': beneficiary.get(
                    'version_label'),
                'owner_id': owner_id,
                'owner_username': robot.get('owner_username'),
                'battles': pairing.battles,
                'observed_percent': round(observed, 2),
                'expected_percent': round(expected, 2),
                'gap_points': round(gap, 2),
                'feeder_field_aps': round(feeder_aps, 2),
                'beneficiary_field_aps': round(bene_aps, 2),
                'feeder_field_opponents': feeder_opponents,
                'feeder_field_battles': feeder_battles,
                'beneficiary_field_opponents': bene_opponents,
                'beneficiary_field_battles': bene_battles,
                'battles_below_expected': below,
                'battle_percents': [round(p, 2) for p in
                                    pairing.battle_percents],
                'battle_ids': pairing.battle_ids,
                'latest_battle_id': pairing.latest_battle_id,
                'latest_battle_at': _iso(pairing.latest_battle_at),
                'signals': _signals(pairing, field_pairings),
            })
    flags.sort(key=lambda flag: -flag['gap_points'])
    return {
        'thresholds': dict(THRESHOLDS),
        'robots_examined': len(robots),
        'same_owner_pairings_examined': examined,
        'flags': flags,
    }


def feeder_report():
    """Admin report over the counted mega-ladder battles.

    Mega membership covers every ladder robot exactly once and a
    battle counts once there, so dual-counted human/AI battles are
    not double-counted. First pass uses light columns (issue #98);
    result payloads are fetched only for flagged feeders' battles
    to attach the evidence signals.
    """
    entries = public_ladders._entries(
        public_ladders.LADDER_MEGA, active_only=False)
    by_robot = {entry.robot_id: entry for entry in entries}
    robots = {
        entry.robot_id: {
            'owner_id': entry.owner_id,
            'owner_username': entry.owner_username,
            'robot_name': entry.robot_name,
            'version_label': entry.version_label,
        }
        for entry in entries if entry.active
    }
    records = public_ladders._ladder_battle_query(('finished',)).all()
    counted = public_ladders._counted_battles(
        public_ladders.LADDER_MEGA, by_robot, records=records)
    battles = [{
        'battle_id': record.battle_id,
        'robot_1': record.robot_1,
        'robot_2': record.robot_2,
        'score_1': record.score_1,
        'score_2': record.score_2,
        'finished_at': record.finished_at or record.created_at,
    } for record in counted]
    report = detect_feeders(robots, battles)
    if report['flags']:
        feeder_ids = {flag['feeder_robot_id']
                      for flag in report['flags']}
        wanted = [battle['battle_id'] for battle in battles
                  if battle['robot_1'] in feeder_ids
                  or battle['robot_2'] in feeder_ids]
        payloads = {
            record.battle_id: (record.result_1, record.result_2)
            for record in db.session.query(
                BattleResultRecord.battle_id,
                BattleResultRecord.result_1,
                BattleResultRecord.result_2).filter(
                    BattleResultRecord.battle_id.in_(wanted))}
        for battle in battles:
            result_1, result_2 = payloads.get(
                battle['battle_id'], (None, None))
            battle['result_1'] = result_1
            battle['result_2'] = result_2
        # Same inputs plus payloads: identical flags, now with
        # signals attached.
        report = detect_feeders(robots, battles)
    report['generated_at'] = _iso(_utcnow())
    return report
