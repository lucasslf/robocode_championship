package lucasslf.battle_service.core;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * One robot's battle result in the BattleFinished payload.
 *
 * <p>Serialized with Jackson (adversarial review 2026-12-04,
 * code-quality finding 3): the old hand-rolled concatenation
 * interpolated {@code robotName} unescaped, so a name containing
 * a quote or backslash produced invalid JSON and the result
 * vanished downstream. Numbers are emitted as numbers, not
 * strings; downstream readers already coerce both.
 *
 * <p>{@code forfeit}/{@code forfeit_reason} are set when the
 * battle ended by forfeit instead of being fought (see
 * {@link BattleFailureException}).
 */
public class BattleResult {

    // Fields only: the getters would otherwise emit duplicate
    // camelCase properties next to the snake_case field names.
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .setVisibility(com.fasterxml.jackson.annotation.PropertyAccessor.ALL,
                    com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility.NONE)
            .setVisibility(com.fasterxml.jackson.annotation.PropertyAccessor.FIELD,
                    com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility.ANY);

    @JsonProperty("battle_id")
    private String battleId;
    @JsonProperty("robot_name")
    private String robotName;
    @JsonProperty("score")
    private int score;
    @JsonProperty("survival")
    private int survival;
    @JsonProperty("survival_bonus")
    private int survivalBonus;
    @JsonProperty("bullet_damage")
    private int bulletDamage;
    @JsonProperty("ram_damage")
    private int ramDamageTimes2;
    @JsonProperty("ram_bonus")
    private int ramBonus;
    @JsonProperty("firsts")
    private int firsts;
    @JsonProperty("seconds")
    private int seconds;
    @JsonProperty("forfeit")
    private boolean forfeit;
    @JsonProperty("forfeit_reason")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String forfeitReason;

    public BattleResult() {
    }

    public BattleResult(String battleId, String robotName, int score, int survival, int survivalBonus, int bulletDamage, int ramDamageTimes2, int ramBonus, int firsts, int seconds) {
        this(battleId, robotName, score, survival, survivalBonus,
                bulletDamage, ramDamageTimes2, ramBonus, firsts, seconds,
                false, null);
    }

    BattleResult(String battleId, String robotName, int score, int survival,
                 int survivalBonus, int bulletDamage, int ramDamageTimes2,
                 int ramBonus, int firsts, int seconds,
                 boolean forfeit, String forfeitReason) {
        this.battleId = battleId;
        this.robotName = robotName;
        this.score = score;
        this.survival = survival;
        this.survivalBonus = survivalBonus;
        this.bulletDamage = bulletDamage;
        this.ramDamageTimes2 = ramDamageTimes2;
        this.ramBonus = ramBonus;
        this.firsts = firsts;
        this.seconds = seconds;
        this.forfeit = forfeit;
        this.forfeitReason = forfeitReason;
    }

    /**
     * The forfeiting robot: score 0, second in every round.
     * APS percent vs the winner is 0.
     */
    static BattleResult forfeitLoser(String battleId, String robotName,
                                     int rounds, String reason) {
        return new BattleResult(battleId, robotName, 0, 0, 0, 0, 0, 0,
                0, rounds, true, reason);
    }

    /**
     * The opponent of a forfeiting robot wins every round:
     * survival 50/round + last-survivor bonus 10/round (the
     * engine's ScoreKeeper values), first in every round.
     */
    static BattleResult forfeitWinner(String battleId, String robotName,
                                      int rounds) {
        return new BattleResult(battleId, robotName, 60 * rounds,
                50 * rounds, 10 * rounds, 0, 0, 0, rounds, 0,
                false, null);
    }

    /** Wire JSON for this result (Jackson-escaped, numeric scores). */
    public String toJson() {
        try {
            return MAPPER.writeValueAsString(this);
        } catch (JsonProcessingException e) {
            // Plain fields only; serialization cannot fail in practice.
            throw new IllegalStateException("cannot serialize BattleResult", e);
        }
    }

    @Override
    public String toString() {
        return toJson();
    }

    public String getBattleId() {
        return battleId;
    }

    public String getRobotName() {
        return robotName;
    }

    public int getScore() {
        return score;
    }

    public int getSurvival() {
        return survival;
    }

    public int getSurvivalBonus() {
        return survivalBonus;
    }

    public int getBulletDamage() {
        return bulletDamage;
    }

    public int getRamDamageTimes2() {
        return ramDamageTimes2;
    }

    public int getRamBonus() {
        return ramBonus;
    }

    public int getFirsts() {
        return firsts;
    }

    public int getSeconds() {
        return seconds;
    }

    public boolean isForfeit() {
        return forfeit;
    }

    public String getForfeitReason() {
        return forfeitReason;
    }
}
