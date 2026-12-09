"""Single APS implementation edge cases (#91)."""

from championship_service.domain import aps


class TestPairingPercent:
    def test_normal(self):
        assert aps.pairing_percent(750, 250) == 75.0
        assert aps.pairing_percent(0, 100) == 0.0
        assert aps.pairing_percent(100, 0) == 100.0

    def test_zero_zero_is_undefined(self):
        assert aps.pairing_percent(0, 0) is None
        assert aps.pairing_percent(None, None) is None


class TestComputeAps:
    def test_mean_over_opponents(self):
        assert aps.compute_aps({'a': [750, 250], 'b': [250, 750]}) == 50.0

    def test_zero_zero_pairing_excluded(self):
        # Previously standings counted 0-0 as 50.0, detail excluded it.
        assert aps.compute_aps({'a': [750, 250], 'b': [0, 0]}) == 75.0

    def test_no_defined_pairing_is_none(self):
        assert aps.compute_aps({}) is None
        assert aps.compute_aps({'a': [0, 0]}) is None


class TestCoverageRanking:
    def test_one_battle_robot_does_not_outrank_proven(self):
        proven = aps.standing_fields(
            {f'o{i}': [700, 300] for i in range(49)}, 49, 34300,
            possible=49)
        lucky = aps.standing_fields({'o0': [1000, 0]}, 1, 1000,
                                    possible=49)
        assert lucky['aps'] == 100.0 and proven['aps'] == 70.0
        assert lucky['rank_score'] < proven['rank_score']
        rows = sorted(
            [{'robot_id': 'lucky', **lucky},
             {'robot_id': 'proven', **proven}], key=aps.sort_key)
        assert rows[0]['robot_id'] == 'proven'

    def test_full_coverage_rank_score_equals_aps(self):
        fields = aps.standing_fields({'a': [750, 250]}, 1, 750,
                                     possible=1)
        assert fields['rank_score'] == fields['aps'] == 75.0
        assert fields['coverage'] == 1.0
        assert fields['provisional'] is False

    def test_provisional_below_half_coverage(self):
        fields = aps.standing_fields({'a': [750, 250]}, 1, 750,
                                     possible=9)
        assert fields['provisional'] is True
        assert fields['pairings_possible'] == 9

    def test_no_battles_provisional_and_unranked(self):
        fields = aps.standing_fields({}, 0, 0, possible=9)
        assert fields['aps'] is None
        assert fields['rank_score'] is None
        assert fields['provisional'] is True

    def test_cross_division_opponents_do_not_inflate_pairings(self):
        # APS covers all 5 counted opponents, but only 2 are in the
        # current division of 5 (4 possible): pairings/coverage and
        # the provisional flag must use 2/4, not 5/4.
        fields = aps.standing_fields(
            {f'o{i}': [750, 250] for i in range(5)}, 5, 3750,
            possible=4, pairings=2)
        assert fields['aps'] == 75.0
        assert fields['pairings'] == 2
        assert fields['pairings_possible'] == 4
        assert fields['coverage'] == 0.5
        assert fields['rank_score'] == 62.5
        # Scored/no-score split the division pairings, not every
        # counted opponent: the 3 cross-division opponents are
        # reported separately, so scored can never exceed the
        # pairings denominator.
        assert fields['scored_pairings'] == 2
        assert fields['no_score_pairings'] == 0
        assert fields['cross_division_pairings'] == 3
        assert fields['scored_cross_division_pairings'] == 3
        # Exactly half the division scored: no longer provisional.
        assert fields['provisional'] is False

    def test_battles_split_division_plus_cross_division(self):
        # Anastasia shape: 175 total, 28 vs current-division
        # opponents, 147 dual-counted cross-division. Split sums
        # to battles; APS unchanged (covers all opponents).
        fields = aps.standing_fields(
            {f'o{i}': [750, 250] for i in range(5)}, 175, 3750,
            possible=14, pairings=14, division_battles=28)
        assert fields['battles'] == 175
        assert fields['division_battles'] == 28
        assert fields['cross_division_battles'] == 147
        assert fields['aps'] == 75.0
        # No divisions (private ladders): all division battles.
        fields = aps.standing_fields({'a': [750, 250]}, 3, 2250,
                                     possible=1)
        assert fields['division_battles'] == 3
        assert fields['cross_division_battles'] == 0
        # Clamped to [0, battles] like pairings.
        fields = aps.standing_fields(
            {'a': [750, 250]}, 3, 2250, possible=1,
            division_battles=99)
        assert fields['division_battles'] == 3
        assert fields['cross_division_battles'] == 0

    def test_provisional_threshold_boundary(self):
        # Under half is provisional; at least half is not, including
        # the odd-denominator boundary (4/9 vs 5/9).
        for pairings, possible, provisional in (
                (1, 4, True), (2, 4, False),
                (4, 9, True), (5, 9, False),
                (0, 8, True), (4, 8, False)):
            vs = {f'o{i}': [750, 250] for i in range(pairings)}
            fields = aps.standing_fields(
                vs, pairings, 750 * pairings,
                possible=possible, pairings=pairings)
            assert fields['provisional'] is provisional, (
                pairings, possible)

    def test_pairings_never_exceed_denominator(self):
        # Regression guard for the 10/8 display: even a caller that
        # passes every opponent faced is clamped to the division.
        fields = aps.standing_fields(
            {f'o{i}': [750, 250] for i in range(10)}, 10, 7500,
            possible=8, pairings=10)
        assert fields['pairings'] == 8
        assert fields['pairings_possible'] == 8
        assert fields['coverage'] == 1.0
        fields = aps.standing_fields(
            {f'o{i}': [750, 250] for i in range(10)}, 10, 7500,
            possible=8)
        assert fields['pairings'] == 8

    def test_all_zero_zero_at_full_coverage_is_no_score(self):
        # Bud 1.1 shape: 11 battles, 11/12 pairings, every battle
        # 0-0. APS is undefined and provisional stays on (no scored
        # pairing), but the fields must distinguish it from a
        # robot with no battles.
        fields = aps.standing_fields(
            {f'o{i}': [0, 0] for i in range(11)}, 11, 0,
            possible=12, pairings=11, no_score_battles=11)
        assert fields['aps'] is None
        assert fields['rank_score'] is None
        assert fields['pairings'] == 11
        # Faced 11/12 but scored none: coverage is scored-based.
        assert fields['coverage'] == 0.0
        assert fields['scored_pairings'] == 0
        assert fields['no_score_pairings'] == 11
        assert fields['cross_division_pairings'] == 0
        assert fields['scored_cross_division_pairings'] == 0
        assert fields['no_score_battles'] == 11
        assert fields['provisional'] is True


class TestScoredCoverage:
    def test_no_score_pairings_do_not_end_provisional(self):
        # Bud 1.1 regression: 12/12 faced, 11 double forfeits,
        # one scored 100% pairing. Coverage/rank/provisional must
        # use the 1 scored pairing, not the 12 faced.
        vs = {'scored': [600, 0]}
        vs.update({f'o{i}': [0, 0] for i in range(11)})
        fields = aps.standing_fields(
            vs, 12, 600, possible=12, pairings=12,
            no_score_battles=11, scored_division_pairings=1)
        assert fields['aps'] == 100.0
        assert fields['coverage'] == round(1 / 12, 4)
        assert fields['rank_score'] == round(50 + 50 / 12, 2)
        assert fields['provisional'] is True
        assert fields['pairings'] == 12
        assert fields['scored_division_pairings'] == 1
        assert fields['scored_pairings'] == 1
        assert fields['no_score_pairings'] == 11

    def test_private_ladder_scored_coverage(self):
        fields = aps.standing_fields(
            {'a': [600, 0], 'b': [0, 0]}, 2, 600, possible=9)
        assert fields['coverage'] == round(1 / 9, 4)
        assert fields['provisional'] is True
        # No divisions: scored/no-score cover every opponent and
        # the cross-division counts are zero.
        assert fields['pairings'] == 2
        assert fields['scored_pairings'] == 1
        assert fields['no_score_pairings'] == 1
        assert fields['cross_division_pairings'] == 0
        assert fields['scored_cross_division_pairings'] == 0

    def test_mega_main_shape_counts_are_consistent(self):
        # Live mega-main shape after same-owner exclusion: 48 in
        # division, 2 same-owner mates, so 45 eligible opponents,
        # all faced, 44 scored and 1 no-score; plus 2 scored
        # cross-division opponents behind 12 cross battles.
        # Previously scored_pairings counted the cross opponents
        # too (46 > 45 possible) while no_score_pairings did not
        # line up with the division pairings.
        vs = {f'd{i}': [600, 400] for i in range(44)}
        vs['d-no-score'] = [0, 0]
        vs.update({f'x{i}': [600, 400] for i in range(2)})
        fields = aps.standing_fields(
            vs, 173, 0, possible=45, pairings=45,
            no_score_battles=1, scored_division_pairings=44,
            division_battles=161)
        assert fields['pairings'] == 45
        assert fields['pairings_possible'] == 45
        assert fields['scored_pairings'] == 44
        assert fields['scored_division_pairings'] == 44
        assert fields['no_score_pairings'] == 1
        assert fields['scored_pairings'] + \
            fields['no_score_pairings'] == fields['pairings']
        assert fields['cross_division_pairings'] == 2
        assert fields['scored_cross_division_pairings'] == 2
        assert fields['coverage'] == round(44 / 45, 4)
        assert fields['battles'] == 173
        assert fields['division_battles'] == 161
        assert fields['cross_division_battles'] == 12
        assert fields['provisional'] is False
