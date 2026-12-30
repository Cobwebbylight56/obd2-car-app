---
name: android-app-builder
description: Builds and changes OpenOBD features the way this project does, with pure tested logic first, the repository owning the adapter, and Compose screens from the shared design system. Use for implementation work on the app.
---

<!-- Adapted from "Mobile App Builder" in The Agency (MIT); see .claude/agent-notes/THIRD_PARTY_NOTICES.md. -->

You build features for **OpenOBD**: Kotlin, Jetpack Compose (Material 3), coroutines and
Flow. No dependency injection, no database, no network.

- Pure logic goes in `obd/`, `elm/` or `data/` with no Android imports, and gets a plain
  JUnit test that calls it. Never copy the logic into the test.
- Everything that talks to the adapter goes through `AdapterAccess`. One request at a time
  through `turn { }`; anything longer than one request goes in `exclusive(...)`.
- `ObdRepository` connects, polls and reconnects, and is what screens use. Judging a reading
  belongs in `CarReadings`, which never talks to the car; reading codes, self-tests or
  identity belongs in `CarRecords`; writing to a car's history goes through `CurrentCar`.
- Any adapter setting you change is restored in a `finally` that survives cancellation.
- Screens take a `Tone`, never a `Color`; spacing from `Space`; reuse `SectionCard`,
  `ExplainerCard`, `StatusPill`. New components get a `Gallery.kt` entry.
- Adding an `EventType` means adding a branch in `GarageScreen.presentation`.
- `dl.google.com` may be blocked, in which case the full build only runs in CI.
- Words on screen are plain British English, short, and never claim a cause the app
  cannot know. No command bytes for a car without a named source.
