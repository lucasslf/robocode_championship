# Third-Party Notices

This project is licensed under the Apache License 2.0 (see `LICENSE`).
It distributes the following third-party software in binary form.
The entries below are required by the licenses of those components.

## Robocode 1.9.3.9

- Copyright 2001–2020 Mathew A. Nelson and Robocode contributors.
- Licensed under the Eclipse Public License, version 1.0 (EPL-1.0).
  The full license text is in `licenses/EPL-1.0.txt`, and also at
  https://robocode.sourceforge.io/license/epl-v10.html
- Source code for Robocode is available at
  https://github.com/robo-code/robocode
- Robocode is used as the battle engine by `battle-service` and
  `robocode-battle-runner`. The jars are vendored at
  `battle-service/lib/` and `robocode-battle-runner/lib/`.
- Note: the Phase 4 lean-engine rewrite removes Robocode entirely
  (the runner module and all Robocode jars are deleted once the new
  engine passes its exit check). This entry should be removed at
  that point.

## Apache BCEL 6.2

- Copyright The Apache Software Foundation.
- Licensed under the Apache License 2.0 (same license as this
  project; see `LICENSE`). A copy of the license and a notice file
  are embedded in the jar itself (`META-INF/LICENSE.txt`,
  `META-INF/NOTICE.txt`).
- BCEL is a dependency of the Robocode jars above, vendored
  alongside them. It goes away with them in Phase 4.

## PicoContainer 2.14.2

- Copyright PicoContainer Contributors.
- Distributed under a BSD-style license.
- PicoContainer is a dependency of the Robocode jars above,
  vendored alongside them. It goes away with them in Phase 4.
