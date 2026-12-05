"""Public-ladder configuration (extracted from public_ladders, #102)."""

from dataclasses import dataclass

from championship_service.domain.common import env_int as _env_int


@dataclass(frozen=True)
class LadderConfig:
    main_cap: int = 50
    promotion_count: int = 5
    promotion_interval_days: int = 7
    access_rounds: int = 10
    main_rounds: int = 35
    battles_per_pairing: int = 10
    scheduler_batch_limit: int = 100
    scheduler_max_pending: int = 8
    # Worst case queue+run: max_pending 8 battles, pool 2, a
    # 35-round main battle ~6min => the last queued battle starts
    # after ~18min and finishes ~24min after creation (deadline
    # cap 875s if it runs to the limit). 30min expiry churned
    # legit queued battles into 'failed'; 60 leaves real headroom
    # while still freeing the cap after a lost-battle deploy.
    scheduler_pending_expiry_minutes: int = 60
    scheduler_interval_seconds: int = 0

    @classmethod
    def from_env(cls):
        return cls(
            main_cap=_env_int('PUBLIC_LADDER_MAIN_CAP', 50),
            promotion_count=_env_int('PUBLIC_LADDER_PROMOTION_COUNT', 5),
            promotion_interval_days=_env_int(
                'PUBLIC_LADDER_PROMOTION_INTERVAL_DAYS', 7),
            access_rounds=_env_int('PUBLIC_LADDER_ACCESS_ROUNDS', 10),
            main_rounds=_env_int('PUBLIC_LADDER_MAIN_ROUNDS', 35),
            battles_per_pairing=_env_int(
                'PUBLIC_LADDER_BATTLES_PER_PAIRING', 10),
            scheduler_batch_limit=_env_int(
                'PUBLIC_LADDER_SCHEDULER_BATCH_LIMIT', 100),
            scheduler_max_pending=_env_int(
                'PUBLIC_LADDER_SCHEDULER_MAX_PENDING', 8),
            scheduler_pending_expiry_minutes=_env_int(
                'PUBLIC_LADDER_SCHEDULER_PENDING_EXPIRY_MINUTES', 60),
            scheduler_interval_seconds=_env_int(
                'PUBLIC_LADDER_SCHEDULER_INTERVAL_SECONDS', 0, minimum=0),
        )

    def rounds_for(self, division):
        return self.main_rounds if division == 'main' \
            else self.access_rounds

    def to_dict(self):
        return {
            'main_cap': self.main_cap,
            'promotion_count': self.promotion_count,
            'promotion_interval_days': self.promotion_interval_days,
            'access_rounds': self.access_rounds,
            'main_rounds': self.main_rounds,
            'battles_per_pairing': self.battles_per_pairing,
            'scheduler_batch_limit': self.scheduler_batch_limit,
            'scheduler_max_pending': self.scheduler_max_pending,
            'scheduler_pending_expiry_minutes':
                self.scheduler_pending_expiry_minutes,
            'scheduler_interval_seconds': self.scheduler_interval_seconds,
        }

