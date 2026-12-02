# Third-Party Notices

This project is licensed under the Apache License 2.0 (see `LICENSE`).
It currently distributes no third-party software in binary form.

## Robocode (historical)

Earlier versions of this repository vendored Robocode 1.9.3.9
(EPL-1.0) and its dependencies Apache BCEL 6.2 and PicoContainer
2.14.2, in a separate `robocode-battle-runner` module and in
`battle-service/lib/`.

That vendoring ended when the lean engine (`battle-engine/`) replaced
Robocode entirely: the runner module, all vendored jars, and
`licenses/EPL-1.0.txt` were deleted. The repository now contains no
Robocode code and no Robocode jars.

The `robocode.*` API provided by `battle-engine` is a clean-room
reimplementation — class and method signatures plus observed behavior,
written so existing robot jars keep running unchanged. No Robocode
source code, comments, or documentation were copied.

"Robocode" is a name belonging to its respective owners and is used
here nominatively, only to describe compatibility. This project is not
affiliated with or endorsed by Robocode, and any future public ladder
will operate under its own name.
