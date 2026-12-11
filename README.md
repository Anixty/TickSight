# TickSight

[![Build TickSight](https://github.com/Anixty/TickSight/actions/workflows/build.yml/badge.svg)](https://github.com/Anixty/TickSight/actions/workflows/build.yml)

<img src="web/src/assets/logo.svg" width="96" height="96" alt="TickSight logo">

A fork of [tasgon's Observable](https://github.com/tasgon/observable), TickSight
profiles loaded block entities and entities so server owners can find which
objects consume tick time and where. Results include average or per-tick peak
times, with a world overlay and browser viewer. Use stack sampling to see where
an object spends time, exact call counts to inspect a method tree, or the
Locations heatmap to find expensive work in the world.

## Minecraft versions and loaders

Available builds target these Minecraft versions and loaders:

| Minecraft | Forge | NeoForge | Fabric | Java for Minecraft |
| --- | --- | --- | --- | --- |
| 1.20.1 | Yes | — | Yes | 17 |
| 1.21.1 | — | Yes | Yes | 21 |
| 1.21.4 | — | Yes | Yes | 21 |
| 26.1.2 | — | Yes | Yes | 25 |

Install **Architectury API** for your loader and Minecraft version. Fabric also needs
Fabric API and Fabric Language Kotlin. Forge and NeoForge need Kotlin for Forge.
The exact dependency versions are recorded in `versions/<minecraft>/gradle.properties`.

TickSight and the original Observable **should not** be installed together.

## Install and view a profile

Install the TickSight JAR for your Minecraft version and loader, plus its required
dependencies, in the server's `mods/` directory. To see the in-world overlay,
install the matching client build and dependencies as well.

To build from source, run `./gradlew collectJars` on macOS/Linux or
`.\gradlew.bat collectJars` in PowerShell from the repository root.
The JARs are written to `build/libs/`.

As a level 4 operator, run a short profile in chat:

```text
/ticksight run 3
```

This records tick times for all loaded ticking objects across dimensions for three
seconds and initially shows averages. When an upload succeeds, the initiator and
online operators receive a clickable report link. Open it in the browser viewer
to inspect the results. Server commands also work from an unmodified client.
For a map of expensive handlers and their coordinates, see [Locations](#locations).

## Profiling

```text
/ticksight run <duration> [modifiers...]
```

Use `3` or `3s` for three elapsed seconds, or `60t` for 60 server ticks at
the current TPS. Use positive whole numbers. You can combine a recording mode,
a scope and a dimension in any order. Each modifier may appear once.
The default collects timings for every loaded ticking object across all
dimensions, without stack sampling or exact calls, and initially shows averages.

| Modifier | Meaning and default | Compatibility |
| --- | --- | --- |
| `sample` | Collect server and per-object stack samples | Works with ordinary timings and `locations` |
| `calls` | Record method counts and timings for ticking objects | Requires the Java agent and a separate recording |
| `locations` | Map server-thread work to observed locations | Requires the Java agent. Add `sample` to collect stacks in the same recording |
| `no-new-hooks` | Skip hook installation before recording | Requires `calls` or `locations` and a ready preparation for that mode |
| `peak` | Initially show each object's largest total time within one server tick; default is average | Every recording mode and scope |
| `full` | Trace unlimited method repeats (-1) for this run; default is configured repeat limit | Requires explicit calls; keeps every safety budget |
| `no-tickets` | Skip chunk ticket sources and levels for this run; recorded by default | Every mode and scope; chunk readiness, generation, tracking and players remain |
| `no-runtime`, `no-generation`, `no-ticket-levels`, `no-ticket-sources`, `no-visibility`, `no-players` | Skip the corresponding Heatmap layer for this run; all are recorded by default | Every mode and scope |
| `no-layers [runtime generation ticket-levels ticket-sources visibility players]` | Skip all layers, or keep only the adjacent names that follow | Another modifier closes the list; negative flags always win |
| `in <dimension>` | Only collect objects in that dimension | Every mode and scope; once per run |
| `radius <r> <circle or sphere> [at <x y z>]` | Radius defaults to blocks. Use `b` for blocks or `c` for chunks of 16 blocks. The center defaults to the source position | One scope per run. Choose one shape |
| `circle` | X/Z circle from the center's height down to the selected dimension's floor | Requires radius |
| `sphere` | 3D sphere around the center | Requires radius |
| `box <from x y z> <to x y z>` | Volume including both block corners, in either order | One scope per run |
| `chunks <cx cz> [to <cx cz>]` | Inclusive rectangle of chunks at full world height; defaults to one chunk | One scope per run |
| `xz "minX,minZ,maxX,maxZ;..."` | Exact union of block X/Z rectangles at all heights; upper edges excluded | One scope per run; preserves selection holes |
| `entity <uuid or selector or numericId>` | Only that entity | One scope per run; available in every mode |
| `block <x y z>` | Only ticks at that block position | One scope per run; available in every mode |

Use `at` after `radius` and `to` after `chunks`. Other modifiers may go
between them. `0.5c` and `8b` both mean eight blocks. Conflicting scopes,
shapes or collection modes, duplicate modifiers, and missing prerequisites
are rejected before a recording starts.

```text
/ticksight run 60t sample peak
/ticksight run 5 no-tickets
/ticksight run 5 no-layers players visibility peak
/ticksight run 6t box -96 60 -176 -80 80 -160 peak calls
/ticksight run 3s radius 1c circle at ~ ~ ~ sample
/ticksight run 3s radius 0.5c sphere peak
/ticksight run 6t chunks -6 -11 to -5 -10 calls peak
/ticksight run 3s in minecraft:the_nether
/ticksight run 20t entity @e[type=minecraft:armor_stand,limit=1] sample
/ticksight run 6t block ~ ~-1 ~ calls full in minecraft:overworld
```

Areas, block positions and numeric entity IDs use the source dimension unless
`in` is supplied. Native UUID/selector lookup can find an entity in its
dimension; an explicit `in` must match the selected entity. Coordinates
support absolute, relative (`~`) and local (`^`) forms. `in` uses Minecraft's
`execute in` coordinate context. It scales the source X/Z when changing
dimensions for relative/local positions and for the default radius center.
Absolute coordinate values stay as entered. The entity argument retains Minecraft's crosshair
suggestions; block positions suggest the looked-at block when it is in the
selected dimension. Selection only examines loaded ticking objects and does
not load chunks. Entities use their position; blocks use their center. Areas
are fixed at the start and filter before allocating timing data or recording
calls. Selected objects retain the complete work they perform.

`peak` selects peak values for the Minecraft world's colored overlay and
labels when the client has TickSight, and the initial mode in the web viewer.
Both average and peak values are always saved. Repeated ticks of the same
object within one server tick are added before finding its peak. The web
Individual tab offers Average, Peak and Per tick; Stack trace opens that
object's samples for the selected tick (or its peak tick in Peak mode).

In timings, sample and calls reports, the tick timeline runs from the start of
TickSight's tick-start callback to the start of its tick-end callback. Overlapping
object timings count once. The remainder includes work outside the selected
scope or hooks. A missing tick boundary leaves the total unavailable.

Use `/ticksight stop` to export a running recording early.

Server reports also record chunk and player state at the end of each recorded
server tick. A complete first snapshot is followed by changes and removals,
independently of object timings and the selected recording mode. Inspection
reads existing holders, completed futures and ticket trackers; it never requests
a chunk or advances generation. The map distinguishes a holder, a completed
generation stage, full-chunk readiness, and block/entity ticking. Server tracking
and queued chunk sends are separate observations where the Minecraft version
exposes them; neither proves client rendering.

State follows the command's dimension and X/Z scope. Boundary chunks can extend
beyond that scope; player positions remain inside it. Real watchers and ticket
owners outside it may be identified without publishing their positions. Ticket
types and generation names come from the running server. Direct tickets remain
distinct from propagated effective levels; matching source candidates are not
claimed to be a unique cause. NeoForge's shared forced-ticket owner groups are
recorded separately when the native ticket no longer retains an owner key.

If chunk telemetry reaches its storage limit, the report keeps the complete
frames and marks later state as unknown. Use the server report to inspect
these frames. During a `locations` recording, enabled chunk layers have a
quarter of the recording memory budget. Use `no-layers` to dedicate that
memory to Locations.

Use layer flags to reduce how much state the server records. For example,
`no-tickets` skips ticket levels and sources, and `no-layers players` records
only player frames. List the layers you want immediately after `no-layers`.
An explicit `no-…` flag disables its layer wherever it appears in the command.

The report records who started the run. For a player, TickSight saves the
account name and UUID known to the server at that moment. For a command, the
origin is the command source supplied by Minecraft. `execute as` changes the
effective entity for the command and leaves the recorded origin intact. A
console, command block or identified automation source has a source label and
no player UUID. Automation that uses the ordinary console source appears as
server console. The viewer displays the recorded identity without a network
lookup, even if someone else stopped the recording or the player left.
Client exports made when upload is unavailable retain the owner with the
client's profiling data. Exact call trees are available in the server report.

### Help and settings

`/ticksight help` is a short index; `help run`, `help scopes`,
`help calls`, `help agent`, `help settings`, `help commands` and individual modifier
topics explain details with clickable examples. Clicking inserts an editable
command; it executes only after you send it.

`/ticksight configure` lists the server settings by purpose. Hover for the
description and default. Click to edit. You can also edit `config/ticksight.json`
while the server is running. TickSight reads saved changes on a server tick.
If the file is incomplete or invalid, the running settings stay in effect.

Strings use command quotes; `allowedPlayers` is a JSON UUID array inside
that quoted string. For example:

```text
/ticksight set traceInterval 0.1
/ticksight set deviation 0.05
/ticksight set allowedPlayers "[\"01234567-89ab-4cde-9012-3456789abcde\"]"
/ticksight set allowedPlayers "[]"
/ticksight set uploadURL "https://ticksight.anixty.net/v1/add"
/ticksight set uploadURL ""
```

`traceInterval` is the base pause between stack samples (default 3 ms).
`deviation` adds random variation (default 1 ms, `0` disables it). Both
accept fractional milliseconds. The sampler rounds to nanoseconds and caps
the variation so the pause stays positive. The observed cadence also depends
on stack collection cost and JVM and OS scheduling. Exact calls are recorded
independently. `includeJvmArgs` controls whether report diagnostics include
JVM launch flags. `allPlayersAllowed`
and the UUID set `allowedPlayers` control client UI access, which refreshes
for online clients after changing those values.

| Server command | Action |
| --- | --- |
| `run <duration> [modifiers...]` | Start a recording |
| `stop` | End collection and export the data collected so far |
| `agent status` | Show preparation, recording and Locations cache status |
| `configure` | Open the interactive settings menu |
| `set <field> <value>` | Validate, save and apply one setting |
| `allow <player>` / `deny <player>` | Grant or revoke access to the profiler screen by player name or player selector |
| `tp <dimension> entity <numericId>` | Teleport to an entity |
| `tp <dimension> position <x y z>` | Teleport to coordinates |
| `reset` | Save every setting's default |

All server commands require operator level 4. To edit profiler screen access
by UUID, use `/ticksight set allowedPlayers` with a quoted JSON array of player UUIDs.

### Java agent setup for `calls` and `locations`

The mod JAR includes the agent. To load it when you first use either mode, add
the following JVM option and restart the server. On a standard Forge or NeoForge
server, put it on its own line in `user_jvm_args.txt`.

```text
-Djdk.attach.allowAttachSelf=true
```

Run `/ticksight run 5t calls` or `/ticksight run 5t locations`. The first run
prepares the requested mode. When recording ends, TickSight freezes the data
and exports the report. The installed hooks stay ready for subsequent runs.
Basic timings and stack sampling work without the agent.

If the JVM reports that dynamic agent loading is disabled, you can enable it
with `-XX:+EnableDynamicAgentLoading` at startup. For servers that disable
dynamic attachment or run without the `jdk.attach` module, place the standalone
agent from the same TickSight version beside the launch script and add
`-javaagent:ticksight-call-trace-agent-<version>.jar` to the JVM options.
Build the standalone JAR with `./gradlew :call-trace-agent:collectJar`.

### Locations

Open the report from `/ticksight run 5t locations` and select **Heatmap**.
Use `/ticksight run 10s locations sample` for a heatmap and a **Traces** view in one report.
An **Individual** row offers a stack trace when the sampler observed that location throughout the stack read.
A scoped recording includes only samples from a confirmed location in the selection.
Choose **In server ticks** for entity ticks, block updates and event listeners, or
**Between-tick tasks** for queued work on the server thread. These windows
exclude idle time between tasks and work on other threads.

Select a handler to see where it spent time. When an exact position is available,
right-click it and choose **Copy teleport command**. For a chunk-level result,
**Visit** copies a command to the center of that chunk at your current Y.
**Call source** marks the calling object when the target
lacks usable coordinates. If neither position is known, the report still shows
the measured time under **Dimension only** or **Unknown**. For a chunk or X/Z
selection, a chunk that only partly overlaps the selection counts as unresolved.

The Heatmap also lists managers that dispatch callbacks through a type-indexed
service registry. Each row measures one service instance and operation during
the recording. Select a manager to visit devices observed during its callbacks.
The shared time stays in the service row. A scoped recording counts only work
with a location in the selection.

When a service checks a subscriber registry before starting work, TickSight can
take a snapshot of the active subscribers on the first observed populated
dispatch. The viewer shows verified device positions and faces, and indicates
when the registry could only be read in part. A subscriber can appear here even
when its callback received no notification during the recording.

### Reusing a prepared agent

Preparing loaded classes can take time and slow server ticks. To do that work
before the first recording, prepare the agent and wait for the ready message:

```text
/ticksight agent prepare locations
```

Use `/ticksight agent prepare all` if you want to alternate between call trees
and location maps. Check the prepared modes with `/ticksight agent status`. To
switch to a mode outside that set, run `/ticksight agent restore`, then prepare
the desired mode. Completed recordings, `/ticksight stop`, and normal time or
memory cutoffs leave the prepared set available. Run `/ticksight agent restore`
when you want to remove the hooks.

Before a `calls` or `locations` recording, TickSight checks queued classes
and installs any missing hooks it can use. The set of hooks stays fixed while
recording. If a class loads or a handler first appears during a tick, recording
continues with the existing hooks. The report can cover every requested tick
and still have gaps in method or location coverage. A later run can pick up
eligible classes from the queue.

To skip the pre-recording check as well, use `/ticksight run 5t locations no-new-hooks`
or `/ticksight run 5t calls no-new-hooks`. The requested mode must already be
prepared. Queued classes remain available for a later run without this modifier.

To prepare before players can join, set `agentPrepareOnStart` to `locations`,
`calls`, or `all` and restart the server. The default is `off`. A dedicated server
prepares the classes loaded so far before opening its game port. Watch the console
for `TickSight startup preparation READY`. Startup uses batches up to
`agentMaxClassesPerBatch` without waiting for game ticks. Classes loaded later
follow the normal handling for an already prepared agent.

If Java cannot load the agent, TickSight logs an error, skips preparation, and
lets the server start. If the agent loads but installing the hooks fails,
startup stops and the log gives the cause. Once the server is running, manual
preparation and restoration use the shared tick budget. To stop the recurring
prepared-agent reminder, run `/ticksight set agentReminderIntervalSeconds 0`.

Use `/ticksight configure` to see these settings or `/ticksight set <field> <value>`
to change one.

| Setting | Default | Effect |
| --- | --- | --- |
| `agentRetransformBudgetMsPerTick` | 500 ms | Shared budget for installing and restoring classes. Changes apply on the next tick grant. A JVM call already in progress can exceed the budget. |
| `agentMaxClassesPerBatch` | 64 | Maximum classes per batch across all workers (1–256). A change takes effect when the next batch is planned. |
| `agentPrepareThreads` | 4 | Maximum preparation workers (1–8). A change applies to upcoming work in the current preparation. |
| `agentProgressIntervalSeconds` | 7 | Seconds between progress messages. Set to 0 or less to disable periodic messages. |
| `agentReminderIntervalSeconds` | 180 | Seconds between reminders while the agent is prepared. Set to 0 to turn them off. Changes take effect while the server is running. |
| `agentResetTickLag` | `true` | Clears accumulated scheduling delay during preparation and restoration. The agent selects its tick hook at the start of preparation. |

To pause a preparation or restoration, run `/ticksight agent stop`. Already
admitted JVM calls can finish. Use `/ticksight agent status` to check when
the worker has paused. Changed classes stay in their current state.

Use `/ticksight agent resume` to continue the same operation, or
`/ticksight agent restore` to remove the hooks. During an installation,
`restore` requests cancellation and rolls back the classes already changed.
Restoration waits for tick time when the server stalls. A failed initial
installation rolls back its partial changes. Closing an integrated world
also cleans up its preparation before the next world uses the same JVM.

### Method call counts

```text
/ticksight set callTraceTickLimitMs 1536
/ticksight set callTraceMaxRepeats 128
/ticksight run 5t calls
/ticksight run 5t calls in minecraft:overworld entity 42
/ticksight run 3s calls in minecraft:overworld block -12 64 -9
```

Run `calls` without a target to record ticking entities, block entities, and
scheduled block and fluid ticks in one report. Each object has a separate tree,
including blocks at different positions or in different dimensions. To
focus on a single target, use `entity` or `block` as in the examples above.

Open **Calls** and choose an object and tick. Each row shows the number of calls,
total time, and self time after subtracting recorded child calls. Percentages
use the object's recorded time in that tick. **Calls per parent** shows the average
number of child calls per parent call on that branch. The Heatmap switch colors
sibling rows by the selected numeric metric.

The **Profile** action on an Individual row copies a six-tick `calls` command
for that object. It uses an entity's UUID or a block's coordinates in the
recorded dimension.
The command ends with `full`, which removes the repeat limit for that recording
without changing `callTraceMaxRepeats`. The server tick safety limit still applies.
The full modifier can be added anywhere in an explicit calls command.

`callTraceTickLimitMs` in `config/ticksight.json` defaults to **1536 ms**. It limits
the full server tick during call recording. When any tick exceeds the limit,
TickSight ends the recording, reports the tick and its duration to operators and
the initiator, and uploads the partial report. The affected tick is marked in
the viewer. Set a positive limit before starting a recording.

`callTraceMaxRepeats` defaults to **128**. Set **-1** for the full call tree or a nonnegative
value to trace the first N invocations of each method path per object and tick.
Further invocations retain their exact count and inclusive elapsed time, while
their descendants are omitted. The limit resets each tick and applies separately
to each parent path. Omitted invocations are marked on the row. Their self time
is unavailable, and child counts refer to the traced invocations of the parent.
Use `/ticksight set callTraceMaxRepeats 128` to change the limit from the next
recorded tick. An explicit `full` recording keeps its unlimited repeat count.

### Recording limits

Set the shared recording memory budget with `/ticksight set recordingMemoryLimitMiB 1024`
or edit `config/ticksight.json`. The old name `callTraceMemoryLimitMiB` is
accepted for existing configurations and commands. These are the default limits:

```json
{
  "callTraceTickLimitMs": 1536,
  "callTraceMaxRepeats": 128,
  "callTraceHardTickLimitMs": 5000,
  "recordingMemoryLimitMiB": 1024,
  "callTraceHeapReserveMiB": 256
}
```

A watchdog checks the hard tick limit while the server thread is busy.
If it stops recording, TickSight finalizes the partial report when the server
thread finishes the tick. Recording also stops when its estimated working data
exceeds the memory budget or free heap falls below the reserve. The exported JSON
contains the collected results and has a separate file size limit of 128 MiB.
These limits also apply to `full` recordings.

With chunk layers enabled, a `locations` run uses one quarter of the budget
for those layers. A `calls` run assigns up to one quarter, capped at 32 MiB,
to chunk layers. The rest goes to the selected recorder. For example, a
128 MiB budget allows 96 MiB for Locations and 32 MiB for chunk telemetry.
`no-layers` leaves the whole budget for the recorder. Changes apply at the
next tick for Calls, the next tick or between-tick task for Locations, and the
next frame for chunk telemetry.

Reports whose uploads are disabled or fail, and partial call reports, are saved
as JSON under `ticksight/profiles/`. The directory retains the latest 32 saved
reports. Each report records its stop reason, which is also shown to the initiator
and operators.

The agent counts entries to instrumented Java methods in Minecraft, mods, and
application libraries on the server thread. The tree links the closest recorded
parent to each method. JVM classes, native implementations, loader infrastructure,
and generated classes the agent cannot transform are outside that coverage.
Constructor bodies are counted from the point where the object is initialized.
Use short recordings to limit the overhead from recording calls.

### Locations cache

TickSight remembers which classes the JVM rejected when tried individually.
During the next preparation it retries those classes separately so the others
can stay in larger batches. This cache is enabled by default.

On a dedicated server a mod's method signatures can refer to client classes.
If inspecting an owner's methods fails, TickSight saves a hint in
`config/ticksight-schema-failures.cache`. On a matching later launch,
Locations skips that reflective check and inspects the bytecode supplied by
the JVM, so server methods in the same class can still be profiled.

Use `/ticksight agent cache locations` to inspect available class resources in
the background. `/ticksight agent status` displays progress, and
`/ticksight agent cache stop` saves the completed work. The job pauses during
profiling and agent transitions. Its budget is separate from retransformation.
Set `agentCacheMinMsPerTick` and `agentCacheMaxMsPerTick` with
`/ticksight configure` or `/ticksight set`. Defaults are 0 and 1 ms per tick,
respectively. Use a positive minimum such as 0.1 to advance under load.

Modpack authors can build an index before starting Minecraft. Substitute the
paths to the agent, game, loader, mods and configuration files from your pack.
In this example, `agent.jar` is the standalone agent from the matching release.

```text
java -jar agent.jar ticksight-locations.index 1.21.1 NeoForge-21.1.264 server.jar loader.jar mods/example.jar config/example.json
```

Place `ticksight-locations.index` next to `ticksight.json` before
`/ticksight agent prepare locations`. The index and locally saved
`ticksight-locations.cache` can avoid repeated bytecode analysis when the
runtime bytes match exactly. Classes whose transformed bytes differ are
rechecked.

## Profile uploads

TickSight announces when an upload starts, then posts the report link after it
succeeds. If a limit stops the recording, the message includes the reason.
With uploads disabled, a partial report is saved locally.

TickSight's default hosted viewer is [ticksight.anixty.net](https://ticksight.anixty.net/).
The server posts gzip-compressed UTF-8 JSON to its `/v1/add` endpoint and expects
an absolute HTTP(S) profile URL as a plain-text response. Set `uploadURL` in
`config/ticksight.json` to use a compatible backend, or set it to an empty string
to disable uploads. Failed uploads leave the profiling results available for
local export.

To host the receiver and browser viewer on your own domain, follow the
[web viewer setup guide](web/README.md).

## Links

- [Source code](https://github.com/Anixty/TickSight)
- [Issues](https://github.com/Anixty/TickSight/issues)
- [Releases](https://github.com/Anixty/TickSight/releases)

## Credits

- [tasgon](https://github.com/tasgon) and the [Observable contributors](https://github.com/tasgon/observable/graphs/contributors)
  for the original profiler.
- [LagGoggles](https://www.curseforge.com/minecraft/mc-mods/laggoggles), the original inspiration for Observable.

## License

The TickSight mod is licensed under the **Mozilla Public License 2.0**. See
[LICENSE](LICENSE). The browser viewer is based on a separate upstream project;
its revision, TickSight adaptations, attribution, and license status are recorded
in [web/UPSTREAM.md](web/UPSTREAM.md).
