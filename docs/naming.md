# Naming: championship vs ladder

"Championship" historically meant several things; current usage:

- **Public ladders** (human / AI / mega): the always-on ranked
  ladders. Code: `domain/public_ladders.py`, `LadderConfig`.
- **Private ladders**: user-created finite competitions (custom
  competition). Internally they still run on the legacy
  `Championship` aggregate/projection and Kafka events
  (`ChampionshipCreated/Validated/Started/Deleted`), so
  `championship_id` on a battle record usually means "private
  ladder id". Renaming the wire fields would churn live data for
  no user benefit; treat it as a legacy internal name.
- **Public-ladder battles** carry a synthetic `championship_id`
  (`uuid5(NAMESPACE_URL, "public-ladder:<ladder>")`) plus
  `ladder_contexts`; there is no projection row for it.
- **Tournaments / public championships**: removed 2026-12-04.
  Legacy rows/events still decode; nothing creates them.
- `robot_1`/`robot_2` on battle events carry robot ids for
  public-ladder battles, but *entry* ids (the snapshotted robot
  version ids) for private-ladder battles;
  `robot_1_version_id`/`robot_2_version_id` carry the exact
  version ids that fought on public-ladder battles.
  Private-ladder `entries` snapshot entry ids (robot + version)
  at creation time.
