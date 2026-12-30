# Specialist agents for OpenOBD

The agents in `.claude/agents/` are loaded by Claude Code when a session starts in this
repository, and can be handed a piece of work. Each knows this app.

| Agent | Use it to |
|---|---|
| `code-reviewer` | Review a change for bugs, races, wrong readings and missing tests before it's pushed |
| `vehicle-safety-reviewer` | Check anything that *commands* the car rather than reading it: brakes, resets, clearing faults |
| `reality-checker` | Check a "done" claim against evidence: the code, the tests, the CI build |
| `android-app-builder` | Build or change features the way this project does |
| `android-accessibility-auditor` | Check screens work with TalkBack, large text and at arm's length in a car |

The first, third, fourth and fifth are adapted from the Finance Tracker's agents, which are
adapted from The Agency (MIT); see `THIRD_PARTY_NOTICES.md` beside this file.
`vehicle-safety-reviewer` is written for this app.
