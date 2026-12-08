# Sub-Project 5 Design: Next-Gen Processes, Schematics, CLI 2.0 & Realistic Explorer (`26.3`)

**Date:** 2026-12-08
**Branch / Target:** `26.3` (Minecraft `26.3`, Java `25`, Baritone `1.20.0`, multi-loader: `common`, `api`, `launch`, `fabric`, `forge`, `neoforge`, `tweaker`)
**Roadmap Position:** Sub-Project 5 of 5 — Final Sub-Project (Builds on Sub-Project 1 `488c0e4a`..`60e70af3`, Sub-Project 2 `72107544`..`f92f5f2b`, Sub-Project 3 `b0b07647`..`a29b104b`, and Sub-Project 4 `7aafe31f`..`7511fde1`).

---

## 1. Objective & Scope Boundary

Transform Baritone's high-level automation processes, schematic engine, command/waypoint UX, and human-like exploration into a scalable, closed-loop, and realistically behaved Minecraft `26.3` autonomy stack without breaking public `baritone.api` contracts or existing tests:

1. **Sparse Schematics, Chunked Dependency-DAG `BuilderProcess` & Shared `SupplyProcess` (Unit A):** Replace dense `BlockState[x][z][y]` schematic arrays with sparse `16×16×16` bit-packed palette sections supporting Sponge v1–v3, Litematica v4–v7, MCEdit, and `sel copy`; overhaul `BuilderProcess` with event-driven dirty-section bitsets, a structural support/attachment dependency DAG, and non-destructive pause placement; add a shared temporary `SupplyProcess` for closed-loop shulker/chest/ender-chest material restocking and offloading.
2. **Next-Gen Core Processes (Unit B):** Upgrade `MineProcess` (26-connected vein clustering + 2-opt ordering + full-vein blacklisting, modern `26.3` ore Y-distribution + 3-block strip/poke-hole lattice, incremental boundary-shell `legitMine`), `FarmProcess` (modern `26.3` crops + tree farming, per-tile crop memory, auto-hoe trample repair, serpentine row sweeps, thread-safe scan & range-bounded pickup), `ExploreProcess` (player-anchored swath-spaced frontier waypoints with unreachable-sector blacklisting), and `FollowProcess` (EMA velocity-predictive pursuit, last-known-position tracking, heading-relative offsets, optional standoff/kiting, deduplicated scan & failure blacklisting).
3. **CLI 2.0 & Waypoints 2.0 (Unit C):** Add shell-style quoting/escaping, top-level `;` / `&&` command chaining, persistent macros/aliases (`#macro`), quote- and chain-aware tab completion, and async execution for heavy commands (`#find`, `#saveall`, `#reloadall`, `#sel copy`); upgrade waypoints with thread-safe `WaypointCollection`, JSON export/import, distance sorting/nearest/rename/move, automatic Overworld ↔ Nether `8:1` coordinate linking, and single-pass batched 3D in-world markers (`WaypointRenderer`).
4. **Global `#human` Layer & `RealisticExplorerProcess` `#rexplore` (Unit D):** Add a modular global `#human` layer (`HumanVision` FOV/light/raycast perception + reaction delay, `LookBehavior` aim-convergence gating & idle curiosity glances over `SlewRateController`, and three temporary survival reflexes: `SafetyRetreatProcess`, `AutoEatProcess`, `AutoTorchProcess`), plus a dedicated `RealisticExplorerProcess` (`#rexplore`) composing `NaturalTerrainCalculationContext`, `CaveFrontierTracker`, `BranchMinePlanner`, `SurfaceRoamStrategy`, and `VisibleVeinMiner`.

### Unified Process Priority Ladder (`PathingControlManager`)
All temporary processes preserve lower-priority worker state (`isTemporary() == true`) while yielding cleanly to `#pause (0.0)`, `ElytraProcess (0.0)`, `BackfillProcess (5.0)`, and `InventoryPauserProcess (5.1)`:

| Priority | Process | `isTemporary()` | Role |
|---:|---|---|---|
| `5.1` | `InventoryPauserProcess` | `true` | Stationary inventory swap pause |
| `5.0` | `BackfillProcess` | `true` | Hole backfill behind player |
| `0.0` | `#pause` / `ElytraProcess` | `true` / `false` | User pause & 3D Elytra flight |
| `-0.1` | `SafetyRetreatProcess` | `true` | `#human` emergency threat retreat |
| `-0.2` | `AutoEatProcess` | `true` | `#human` hunger/health recovery |
| `-0.3` | `AutoTorchProcess` | `true` | `#human` dark-area torching |
| `-0.5` | `SupplyProcess` | `true` | Shared restock / inventory offload |
| `-1.0` | `Builder` / `Mine` / `Farm` / `Explore` / `Follow` / `GetToBlock` / `CustomGoal` / `RealisticExplorer` | `false` | Primary worker processes |

> **Preemption Contract:** Any goal-overriding temporary process (`SafetyRetreatProcess`, `SupplyProcess`) MUST cancel its own temporary path segment before yielding back so lower-priority worker processes never inherit a stale temporary segment.

### New Settings (`src/api/java/baritone/api/Settings.java`)
- **Unit A (Schematics, Builder & Supply):**
  - `public final Setting<Boolean> builderUseDependencyDag = new Setting<>(true);`
  - `public final Setting<Boolean> builderPauseInsteadOfCancel = new Setting<>(true);`
  - `public final Setting<Boolean> autoSupply = new Setting<>(false);`
  - `public final Setting<Boolean> supplyAllowShulkers = new Setting<>(true);`
  - `public final Setting<Boolean> supplyAllowEnderChest = new Setting<>(true);`
  - `public final Setting<Integer> supplySearchRadius = new Setting<>(64);`
  - `public final Setting<Integer> supplyOffloadFreeSlotThreshold = new Setting<>(2);`
- **Unit B (Core Processes):**
  - `public final Setting<Boolean> mineVeinClustering = new Setting<>(true);`
  - `public final Setting<Boolean> mineStripLattice = new Setting<>(true);`
  - `public final Setting<Boolean> mineAutoTargetY = new Setting<>(true);`
  - `public final Setting<Integer> mineStripSpacing = new Setting<>(3);`
  - `public final Setting<Boolean> farmModernCrops = new Setting<>(true);`
  - `public final Setting<Boolean> farmTrees = new Setting<>(false);`
  - `public final Setting<Boolean> farmAutoHoe = new Setting<>(true);`
  - `public final Setting<Boolean> farmSerpentineSweep = new Setting<>(true);`
  - `public final Setting<Boolean> farmUseBonemeal = new Setting<>(true);`
  - `public final Setting<Boolean> exploreSwathMode = new Setting<>(true);`
  - `public final Setting<Boolean> followVelocityPrediction = new Setting<>(true);`
  - `public final Setting<Double> followLeadMaxBlocks = new Setting<>(4.0);`
  - `public final Setting<Integer> followLostTargetTicks = new Setting<>(100);`
  - `public final Setting<Boolean> followRelativeToTargetHeading = new Setting<>(false);`
  - `public final Setting<Double> followStandoffDistance = new Setting<>(0.0);`
  - `public final Setting<Integer> followMaxTargets = new Setting<>(8);`
- **Unit C (CLI 2.0 & Waypoints 2.0):**
  - `public final Setting<Boolean> renderWaypoints = new Setting<>(true);`
  - `public final Setting<Boolean> renderWaypointsIgnoreDepth = new Setting<>(true);`
  - `public final Setting<Integer> renderWaypointsMaxDistance = new Setting<>(256);`
  - `public final Setting<Color> colorWaypointHome = new Setting<>(Color.CYAN);`
  - `public final Setting<Color> colorWaypointDeath = new Setting<>(Color.RED);`
  - `public final Setting<Color> colorWaypointBed = new Setting<>(Color.YELLOW);`
  - `public final Setting<Color> colorWaypointUser = new Setting<>(Color.MAGENTA);`
- **Unit D (Global `#human` Layer & `#rexplore`):**
  - `public final Setting<Boolean> humanMode = new Setting<>(false);`
  - `public final Setting<Double> humanVisionFovDeg = new Setting<>(110.0);`
  - `public final Setting<Integer> humanVisionMinLight = new Setting<>(1);`
  - `public final Setting<Integer> humanReactionDelayTicks = new Setting<>(5);`
  - `public final Setting<Double> humanAimSettleToleranceDeg = new Setting<>(6.0);`
  - `public final Setting<Boolean> humanIdleGlances = new Setting<>(true);`
  - `public final Setting<Boolean> humanAutoRetreat = new Setting<>(true);`
  - `public final Setting<Float> humanRetreatHealthThreshold = new Setting<>(8.0f);`
  - `public final Setting<Boolean> humanAutoEat = new Setting<>(true);`
  - `public final Setting<Integer> humanEatHungerThreshold = new Setting<>(14);`
  - `public final Setting<Boolean> humanAutoTorch = new Setting<>(true);`
  - `public final Setting<Integer> humanTorchLightThreshold = new Setting<>(4);`
  - `public final Setting<Integer> humanTorchMinSpacing = new Setting<>(7);`
  - `public final Setting<Integer> rexploreBranchSpacing = new Setting<>(4);`
  - `public final Setting<Boolean> rexploreMineVisibleOres = new Setting<>(true);`

---

## 2. Detailed Unit Designs

### Unit A — Sparse Schematics, Chunked Dependency-DAG `BuilderProcess` & Shared `SupplyProcess`

#### A.1 Sparse Bit-Packed Schematics (`SparseSchematic`, `DefaultSchematicFormats`, `SpongeSchematic`, `LitematicaSchematic`, `MCEditSchematic`)
- **New class `baritone.utils.schematic.SparseSchematic extends AbstractSchematic implements IStaticSchematic`:**
  - Stores non-air blocks in `16×16×16` sections keyed by packed section coordinates in a `Long2ObjectOpenHashMap<Section>`. All-air sections are absent (`0` bytes).
  - Each `Section` uses either a single uniform non-air `BlockState` (zero `long[]` allocation for solid fills) or a local `BlockState[] palette` + `int bitsPerEntry` + bit-packed `long[] data` (matching Minecraft's `SimpleBitStorage` layout without cross-word spanning).
  - Provides `SparseSchematic.Builder(int widthX, int heightY, int lengthZ)` with `set(int x, int y, int z, BlockState state)` and `build()`, plus `getDirect(x, y, z)`, `getColumn(x, z)`, `nonAirCount()`, and `sectionCount()`.
- **Format Upgrades:**
  - **`DefaultSchematicFormats.SPONGE` & `SpongeSchematic`:** Support Sponge **v1**, **v2**, AND **v3** (unwrapping optional root `"Schematic"` compound, reading `"Blocks"` -> `"Palette"` & `"Data"`, plus `"Offset"`). Stream VarInts directly into `SparseSchematic.Builder` without allocating dense `int[x*y*z]` or `BlockState[x][z][y]` arrays.
  - **`DefaultSchematicFormats.LITEMATICA` & `LitematicaSchematic`:** Accept Litematica versions **4, 5, 6, and 7**, compute `getVolume` with `long` arithmetic to prevent 32-bit overflow, and unpack each subregion directly into a `SparseSchematic` instead of dense `StaticSchematic` arrays.
  - **`MCEditSchematic` & `SelCommand.Action.COPY`:** Store parsed/copied blocks in `SparseSchematic`.
  - **`RotatedSchematic` & `MirroredSchematic`:** Cache transformed `approxPlaceable` lists keyed by input list identity & size/elements instead of re-allocating a new `ArrayList` via `Stream.collect` on every single `desiredState()` call.
  - **`ReplaceSchematic`:** Replace dense `Boolean[widthX][heightY][lengthZ]` cache with a sparse `Long2ByteOpenHashMap` (0=unset, 1=false, 2=true).

#### A.2 Chunked Section-Bitset & Dependency-DAG `BuilderProcess`
- **New class `baritone.process.builder.SchematicSectionTracker`:**
  - Partitions `[0..widthX) × [0..heightY) × [0..lengthZ)` into `16×16×16` sections.
  - Maintains per-section `dirty` flags and per-section `BitSet` (4,096 bits) of currently incorrect voxels, plus an `observedCompleted` bitset for unloaded chunks.
  - `BuilderProcess` registers as an `IGameEventListener` (`onBlockChange`, `onChunkEvent`) so block updates and chunk loads mark ONLY affected sections dirty rather than triggering O(W×H×L) `fullRecalc()` sweeps.
  - Evaluates dirty sections nearest-first around the player (bounded per tick so giant schematics never hitch the client thread).
- **New class `baritone.process.builder.BuildDependencyGraph`:**
  - Pure, headless-testable structural & attachment dependency analyzer for MC `26.3` blocks:
    1. **Gravity blocks** (`FallingBlock`: sand, gravel, concrete powder, anvils, dragon egg): require `pos.below()` to be solid/placed first.
    2. **Vertical/floor-attached blocks** (torches, rails, redstone dust/repeaters/comparators, pressure plates, carpets, doors, beds, saplings, flowers, snow layers, standing lanterns/signs, scaffolding): require `pos.below()` (or `pos.above()` for hanging lanterns/chains/weeping vines) first.
    3. **Wall-attached blocks** (`WallTorchBlock`, `WallSignBlock`, `LadderBlock`, `TripWireHookBlock`, wall banners/buttons/levers/signs): inspect `FACING` / `AttachFace` and require the backing support block first.
    4. **Double-block structures** (`DoorBlock`, `BedBlock`, `DoublePlantBlock`): require lower/foot half before upper/head half.
    5. **Structural cantilever frontier**: filters candidate placements to positions that either already have a solid 6-neighbor in the world OR have all structural prerequisites satisfied, eliminating wasted paths to mid-air unplaceable voxels.
  - Ranks ready positions by `(layerY, localPatchDistance)` so nearby clusters complete cleanly without thrashing.
- **`BuilderProcess` Integration:**
  - Preserve 100% of `IBuilderProcess`, `GoalBreak`/`GoalAdjacent`/`GoalPlace`, `placeAt()`, `placementPlausible()`, `buildInLayers`, and `buildRepeat`.
  - When `builderPauseInsteadOfCancel` is true, emit `REQUEST_PAUSE` during in-reach break/place actions instead of `CANCEL_AND_SET_GOAL` so active paths are not destroyed on every single block.
  - When `missing` blocks occur and `autoSupply` is enabled, invoke `baritone.getSupplyProcess().requestRestock(missingCounts)` instead of deadlocking in pause state.

#### A.3 Shared `SupplyProcess` (`ISupplyProcess`, `SupplyProcess`, `SupplyPlanner`, `SupplyCommand`)
- **Public API:** `src/api/java/baritone/api/process/ISupplyProcess.java` (`extends IBaritoneProcess`) with `requestRestock(Map<Item, Integer>)`, `requestOffload(Set<Item> keepItems)`, `isSupplying()`, `cancel()`, exposed via `IBaritone.getSupplyProcess()`.
- **Cache Coverage:** Add `Blocks.BARREL` and undyed `Blocks.SHULKER_BOX` to `CachedChunk.BLOCKS_TO_KEEP_TRACK_OF` so both loaded (`WorldSectionIndex`/`FasterWorldScanner`) and unloaded (`CachedWorld`) container discovery find all chests, trapped chests, barrels, ender chests, and shulker boxes.
- **New class `baritone.process.supply.SupplyPlanner`:**
  - Pure, headless-testable inventory & container planner:
    - Inspects shulker boxes in player inventory via MC `26.3` `DataComponents.CONTAINER` (`ItemContainerContents.nonEmptyItemCopyStream()`).
    - Tracks known container inventories (`Map<BlockPos, Map<Item, Integer>>`) updated whenever the player views any `ChestMenu` or `ShulkerBoxMenu`.
    - Chooses the optimal restock plan: (1) matching inventory shulker box (`PLACE_SHULKER -> OPEN -> QUICK_MOVE -> CLOSE -> BREAK_SHULKER -> PICKUP`), (2) nearest known chest/barrel containing needed items, (3) ender chest (placed or world-located), (4) nearest unexplored chest/barrel within `supplySearchRadius`.
    - Plans inventory offload when free non-hotbar slots drop to `<= supplyOffloadFreeSlotThreshold`: deposits non-protected bulk items into an available shulker box or storage chest.
- **`SupplyProcess` State Machine:**
  - Priority `-0.5`, `isTemporary() = true`.
  - States: `IDLE`, `MOVING_TO_CONTAINER`, `PLACING_SHULKER`, `OPENING_CONTAINER`, `TRANSFERRING_ITEMS`, `BREAKING_SHULKER`, `COLLECTING_SHULKER`.
  - Respects `ticksBetweenInventoryMoves`, `inventoryMoveOnlyIfStationary`, and `ContainerInput.QUICK_MOVE`.
  - Cancels its own temporary path segment cleanly (`baritone.getPathingBehavior().cancelSegmentIfSafe()`) before transitioning back to `IDLE` so the preempted worker process resumes cleanly.
- **`SupplyCommand` (`#supply`):** `#supply fetch <item> [count]`, `#supply offload`, `#supply status`, `#supply cancel`.

---

### Unit B — Next-Gen Core Processes (`MineProcess`, `FarmProcess`, `ExploreProcess`, `FollowProcess`)

#### B.1 `MineProcess` Overhaul
- **New helper `baritone.process.mine.OreVeinClusterer`:**
  - Clusters candidate ore `BlockPos`es into 26-connected veins in $O(N)$ using `Long2IntOpenHashMap` + BFS.
  - Orders veins via nearest-neighbor + 2-opt tour improvement from player position so Baritone clears complete veins without zig-zagging.
  - Extracts a compact goal subset (all blocks of the current active vein + entry blocks of the next nearest veins) to keep `GoalComposite` small.
  - Provides $O(N)$ 26-connected vein extraction for blacklisting entire unreachable veins on `calcFailed`, backed by a `LongOpenHashSet` blacklist for $O(1)$ pruning.
- **New helper `baritone.process.mine.StripMinePlanner`:**
  - MC `26.3` optimal ore Y-level table (`DIAMOND_ORE`/`DEEPSLATE_DIAMOND_ORE` -> `-59`, `ANCIENT_DEBRIS` -> `15`, `LAPIS_ORE` -> `0`, `GOLD_ORE` -> `-16`, `IRON_ORE` -> `16`, `COPPER_ORE` -> `48`, `COAL_ORE` -> `96`, `EMERALD_ORE` -> `128`, `NETHER_QUARTZ_ORE` -> `64`).
  - Generates deterministic 3-block-spaced parallel strip corridors with optional periodic poke-holes anchored from `branchPoint` at the target Y level, replacing aimless `GoalRunAway` when `mineStripLattice` is enabled.
- **Incremental `legitMine` Boundary Shell:**
  - Track `lastLegitScanPos`; run full `21³` scan only on start or movement `> 3` blocks; on 1-block steps scan ONLY the newly entered boundary faces (≤ 1,323 blocks vs 9,261 — ~7×–20× speedup on the client thread).
- **Supply Integration:** When `autoSupply` is enabled and free inventory slots drop to `<= supplyOffloadFreeSlotThreshold`, trigger `SupplyProcess.requestOffload(...)` preserving tools/torches/food/throwaway.

#### B.2 `FarmProcess` Overhaul
- **New helper `baritone.process.farm.FarmCropHelper` & `SerpentineOrderer`:**
  - Expands `Harvest` for MC `26.3` (gated by `farmModernCrops`):
    - `SWEET_BERRY_BUSH` (`AGE >= 3`, right-click harvest without breaking)
    - `GLOW_BERRIES` (`CAVE_VINES` / `CAVE_VINES_PLANT` with `CaveVines.hasGlowBerries(state)`, right-click harvest)
    - `TORCHFLOWER` (`Blocks.TORCHFLOWER` bloomed)
    - `PITCHER_PLANT` (`PitcherCropBlock`: `AGE >= PitcherCropBlock.MAX_AGE && HALF == DoubleBlockHalf.LOWER`)
    - `KELP` (`Blocks.KELP` / `Blocks.KELP_PLANT` above base kelp plant)
    - `CHORUS` (`Blocks.CHORUS_FLOWER` / `Blocks.CHORUS_PLANT` above `END_STONE`)
    - `MUSHROOM` (`RED_MUSHROOM`, `BROWN_MUSHROOM`)
  - **Tree Farming (`farmTrees`):** Within explicit farm range or selection bounds (never scanning unbounded wild jungle logs outside bounds), detects harvestable `BlockTags.LOGS` above dirt/grass/podzol/moss, fells the trunk, and remembers the base spot to replant a matching sapling (`ItemTags.SAPLINGS`).
  - **Per-Tile Crop Memory (`Long2ObjectOpenHashMap<Item>`):** Records the crop seed/item harvested at each `(x, y, z)` farmland coordinate so replanting restores the exact same crop to that plot (falling back to any plantable seed if out of that specific seed).
  - **Auto-Hoe Trample Repair (`farmAutoHoe`):** Tracks known farmland coordinates (and dirt/grass directly adjacent to farmland within farm bounds); if trampled back to dirt, equips any hoe (`ItemTags.HOES`) and right-clicks to restore farmland before replanting.
  - **Serpentine Row Sweeps (`SerpentineOrderer`):** Orders harvest/plant targets along alternating `(rowZ, alternating colX)` lanes to minimize zig-zagging.
  - **Correctness Fixes:** Make `locations` `volatile` + `AtomicBoolean scanInFlight`; enforce `range` and `farmUsingSelection` on dropped `ItemEntity` pickups; respect `farmUseBonemeal`; blacklist unreachable crop coordinates on `calcFailed` instead of immediately aborting the entire farm job; optional `SupplyProcess` offload when full.

#### B.3 `ExploreProcess` Overhaul
- **New helper `baritone.process.explore.SwathFrontierPlanner`:**
  - Generates swath-spaced frontier chunk targets with spacing `step = Math.max(2, 2 * renderDistance - 2)` chunks (eliminating duplicate `(±dist, 0)` visits and overlapping 1-chunk rings).
  - Prioritizes unexplored frontier waypoints nearest to the **player's current chunk** (with directional continuity bonus along current heading) instead of forcing cross-map backtracking to the original origin.
  - Maintains a `LongOpenHashSet blacklistedSectors` so `calcFailed` blacklists the unreachable sector and advances smoothly instead of cancelling `ExploreProcess`.
  - Preserves `JsonChunkFilter` (`applyJsonFilter`), `BaritoneChunkCache`, `exploreMaintainY`, and $O(1)$ `cachedDisplayName`.

#### B.4 `FollowProcess` Overhaul
- **New helper `baritone.process.follow.VelocityPredictor`:**
  - Per-entity EMA velocity tracker (`alpha = 0.35`, auto-reset on teleports `> 6` blocks/tick) extrapolating lead target `pos + vel * leadTicks` clamped by `followLeadMaxBlocks` (bypassed for `into` item pickup).
  - Heading-relative offset calculation (`followRelativeToTargetHeading`) transforming `(followOffsetDirection, followOffsetDistance)` relative to the target's facing yaw.
  - Standoff/kiting vector computation when `followStandoffDistance > 0` and target is closer than standoff radius.
- **`FollowProcess` Fixes & Upgrades:**
  - Deduplicate `scanWorld()` per game tick (stop double-scanning in `isActive()` + `onTick()`).
  - Last-known-position tracking: remember last observed target position and pursue it for up to `followLostTargetTicks` when target temporarily leaves range.
  - Cap `GoalComposite` to nearest `followMaxTargets` entities and temporarily blacklist unreachable targets on `calcFailed`.

---

### Unit C — CLI 2.0 & Waypoints 2.0

#### C.1 CLI 2.0 (`CommandTokenizer`, `CommandArguments`, `CommandManager`, `MacroManager`, `MacroCommand`, Async Commands)
- **New class `baritone.command.argument.CommandTokenizer`:**
  - Shell-style lexer supporting `"double quotes"`, `'single quotes'`, and backslash escapes (`\"`, `\'`, `\\`, `\ `, `\;`), tracking exact start/end character offsets for every token and preserving exact `rawRest` slices.
  - Top-level command-chain splitter recognizing unquoted `;` (unconditional sequence) and `&&` (stop-on-failure sequence) with proper quote/escape awareness.
  - `CommandArguments.from(String, boolean)` delegates to `CommandTokenizer`, remaining 100% compatible with existing unquoted commands while enabling quoted filenames/waypoint names with spaces.
  - Update `RelativeFile` tab-completion to emit quoted paths when a filename contains spaces instead of filtering them out.
  - Update `MixinCommandSuggestionHelper` token range computation using `CommandTokenizer.lastTokenStart(prefix)` so tab completion inside quotes or after `;` replaces the exact active token.
  - Trim leading whitespace in `CommandManager.expand(...)` so `# goto 0 0` works cleanly.
- **New class `baritone.command.macro.MacroManager` & `MacroCommand` (`#macro`):**
  - Persistent JSON-backed user macros/aliases (`<baritoneDir>/macros.json`, atomic save via `CacheFiles.moveIntoPlace`).
  - Supports positional argument substitution (`$1`..`$9`, `$*`), chained bodies (`;`, `&&`), and recursion depth guard (`MAX_MACRO_DEPTH = 8`).
  - `#macro set <name> <body...>`, `#macro remove <name>`, `#macro list`, `#macro run <name> [args...]`; also executable directly as `#<macroName> [args...]` via `CommandManager` fallback.
- **Async Heavy Commands:**
  - `FindCommand`: runs asynchronously on `Baritone.getExecutor()` with null guard on `worldData`, queries BOTH loaded chunks (`FasterWorldScanner`/`WorldSectionIndex`) and `CachedWorld`, deduplicates, sorts by distance from player, and displays via `Paginator` with clickable `#goto` links.
  - `SaveAllCommand` & `ReloadAllCommand`: run asynchronously on `Baritone.getExecutor()` with per-command `AtomicBoolean` in-flight guards and null guards on `worldData`.
  - `SelCommand.Action.COPY`: copies selection asynchronously using a thread-safe `BlockStateInterface(ctx, true)` snapshot into `SparseSchematic`.

#### C.2 Waypoints 2.0 (`WaypointCollection`, `WaypointCoordinateLinker`, `WaypointsCommand`, `WaypointRenderer`)
- **Thread-Safe `WaypointCollection` & JSON Export/Import:**
  - Guard all `WaypointCollection` reads/mutations with `ReentrantReadWriteLock` (returning snapshot collections for safe render-thread iteration).
  - Preserve full binary `.mp4` persistence compatibility (`CacheFilesTest` green), plus add `exportJson(Path)` and `importJson(Path)` using Gson + atomic `CacheFiles.moveIntoPlace`.
  - Add `renameWaypoint(IWaypoint, String newName)` and `moveWaypoint(IWaypoint, BetterBlockPos newLoc)` helpers.
- **New class `baritone.cache.WaypointCoordinateLinker`:**
  - Pure Overworld ↔ Nether `8:1` coordinate conversion (`toNether(pos)` using `Math.floorDiv(x, 8)`, `toOverworld(pos)` using `x * 8`, dimension-aware link resolution).
- **Enhanced `WaypointsCommand` (`#wp`):**
  - Distance display & sorting (`#wp list [tag] [nearest|recent]`, `#wp nearest [tag]`).
  - `#wp rename <tag/name> <newName>`, `#wp move <tag/name> <x> <y> <z>`.
  - `#wp export <file>`, `#wp import <file>`.
  - `#wp link <tag/name>` (displays linked 8:1 coordinates with clickable `#goto` and `#wp save` actions).
  - Switch `deletedWaypoints` from strong `HashMap` to `WeakHashMap` to prevent closed-world retention; null-guard `ForWaypoints`.
- **New class `baritone.utils.WaypointRenderer implements IRenderer` (hooked via `WaypointBehavior.onRenderPass`):**
  - Uses Sub-Project 3's batched `IRenderer.startLines` / `emitAABB` / `emitLine` / `endLines` — merges directly into the single shared frame `RenderPass` with zero extra GPU uploads.
  - Respects `renderWaypoints`, `renderWaypointsIgnoreDepth`, `renderWaypointsMaxDistance`, dimension matching, and per-tag color settings (`colorWaypointHome/Death/Bed/User`), drawing a clean block box + vertical beacon spire + diamond crown.

---

### Unit D — Global `#human` Layer & `RealisticExplorerProcess` (`#rexplore`)

#### D.1 Global `#human` Layer
- **New class `baritone.behavior.human.HumanVision`:**
  - Pure, headless-testable perception engine:
    - Horizontal + vertical FOV cone check against player's look vector (`humanVisionFovDeg`).
    - Light-level threshold check (`light >= humanVisionMinLight`, bypassed if emissive block or Night Vision).
    - Line-of-sight raycast helper (live `world.clip(ClipContext.Block.VISUAL)` in-game; voxel DDA raycast against `BlockStateInterface` for headless tests).
    - Reaction-delay tracker (`Long2LongOpenHashMap` keyed by target ID/pos): targets only become actionable once observed for `>= humanReactionDelayTicks`, pruning stale entries automatically.
- **Humanized Aiming, Convergence Gating & Idle Glances (`HumanGlanceController`, `LookBehavior`, `MovementHelper`):**
  - Add `LookBehavior.isAimSettled(double toleranceDeg)` and `getAngularErrorDeg()` querying angular delta between current effective rotation and pending target rotation.
  - Gate non-urgent `openDoors`/`openTrapdoors`/`openFenceGates` and `BlockBreakHelper`/`BlockPlaceHelper` clicks when `humanMode` is active so Baritone waits for aim convergence (`<= humanAimSettleToleranceDeg`) before clicking.
  - Add `baritone.behavior.human.HumanGlanceController`: during straight non-interacting travel when `humanMode && humanIdleGlances && slewRateAiming`, periodically emits gentle slew-bounded head glances (±12°–28° yaw, ±6°–14° pitch) with deterministic `ForkableRandom` cadence, suppressing immediately whenever any interaction or urgent target is active.
- **Three Modular Temporary Survival Reflex Processes (`baritone.process.human.*`):**
  1. **`SafetyRetreatProcess`** (priority `-0.1`, `isTemporary = true`):
     - Evaluates nearby hostile `Enemy` threats (filtered via `HumanVision` or close proximity `< 4.5` blocks / `hurtTime > 0`) against `humanRetreatHealthThreshold` and threat proximity score.
     - Computes a safe retreat goal (`GoalRunAway` biased toward brighter/open ground), retreats until safe, and cancels its own temporary segment cleanly before returning `DEFER`.
  2. **`AutoEatProcess`** (priority `-0.2`, `isTemporary = true`):
     - Pure food scorer `FoodSelector` inspecting MC `26.3` `DataComponents.FOOD` (`nutrition`, `saturation`) & `DataComponents.CONSUMABLE` (`onConsumeEffects` — skipping poisonous items unless starving `food <= 4`).
     - Triggers on `food <= humanEatHungerThreshold` or low health (`health < maxHealth - 4 && food < 18`), pauses movement (`REQUEST_PAUSE` when `isSafeToCancel`), equips food, calls `processRightClick` AND holds `mc.options.keyUse.setDown(true)` while consuming (avoiding MC `26.3` `Minecraft.handleKeybinds()` immediate cancellation!), cleanly releasing `keyUse.setDown(false)` in all exit paths (`onLostControl`, `onWorldEvent`, completion, interruption).
  3. **`AutoTorchProcess`** (priority `-0.3`, `isTemporary = true`):
     - Pure placement selector `TorchPlacer`: triggers underground/dark when `blockLight <= humanTorchLightThreshold` and distance from last placed torch `>= humanTorchMinSpacing`, finding a valid sturdy floor or side-wall placement spot for `TORCH` / `SOUL_TORCH` / `COPPER_TORCH`.
     - Pauses briefly (`REQUEST_PAUSE`), equips torch, aims smoothly (waiting for aim convergence), places torch, and yields.
- **`HumanCommand` (`#human`):** `#human [on|off|status|preset <stealth|casual|cautious>]` toggling `humanMode` and harmonized presets cleanly.

#### D.2 Dedicated `RealisticExplorerProcess` (`#rexplore`)
- **Public API:** `src/api/java/baritone/api/process/IRealisticExplorerProcess.java` (`extends IBaritoneProcess`) with `enum Mode { AUTO, CAVE, BRANCH, SURFACE }`, `explore(Mode mode)`, `getMode()`, `cancel()`, exposed via `IBaritone.getRealisticExplorerProcess()`.
- **Registered at `DEFAULT_PRIORITY` (`-1.0`), `isTemporary() == false`**; controlled via **`RexploreCommand` (`#rexplore [auto|cave|branch|surface|status|stop]`)**.
- **5 Composable, Headless-Testable Modules under `baritone.process.explorer/`:**
  1. **`NaturalTerrainCalculationContext`:** Deterministic `CalculationContext` subclass strongly favoring natural open floors/caves, penalizing artificial stone-digging and pillaring, and using smooth turn preferences so paths look organically walked rather than robotically tunneled.
  2. **`CaveFrontierTracker`:** Discovers visible unvisited open cave corridors (`HumanVision`-aware), tracks visited voxel cells (`LongOpenHashSet`), scores candidate frontiers by forward continuity, open volume, safe footing, and hazard avoidance, and blacklists dead-ends/unreachable frontiers.
  3. **`BranchMinePlanner`:** Human-like underground branch mining (2-high central corridor at optimal Y with alternating left/right side branches spaced by `rexploreBranchSpacing`) when in `BRANCH` mode or when no cave frontiers remain underground.
  4. **`SurfaceRoamStrategy`:** Scenic overland roaming choosing reachable surface landmarks/ridges/open terrain ahead of current heading, automatically detecting visible cave mouths in `AUTO` mode to transition into caving.
  5. **`VisibleVeinMiner`:** Mines valuable ore veins ONLY once visually spotted through `HumanVision` (with reaction-delay gating — zero x-ray wall-tunneling!), clustering connected exposed ores and resuming exploration immediately after clearing the vein.

---

## 3. Verification & Testing Strategy

### Automated Unit Tests (under `src/test/java/baritone/`)
1. **Unit A (`UnitASchematicsBuilderSupplyTest`):**
   - `SparseSchematic`: empty-section zero-allocation, uniform-section optimization, multi-palette bit-packing, `getDirect`/`getColumn` equivalence, Sponge v1/v2/v3 NBT parsing, Litematica v4–v7 NBT parsing, `ReplaceSchematic` sparse caching, `RotatedSchematic`/`MirroredSchematic` memoization.
   - `SchematicSectionTracker` & `BuildDependencyGraph`: dirty-section tracking, gravity/wall/floor/double-block prerequisite ordering, cantilever frontier filtering.
   - `SupplyPlanner`: MC `26.3` `DataComponents.CONTAINER` shulker inspection, restock source priority (shulker -> known chest -> ender chest -> unexplored chest), offload slot selection.
2. **Unit B (`UnitBNextGenProcessesTest`):**
   - `OreVeinClusterer` & `StripMinePlanner`: 26-connected clustering, 2-opt tour ordering, full-vein blacklist BFS, MC `26.3` ore Y-level lookup, 3-block strip/poke-hole coordinates, incremental boundary-shell delta count.
   - `FarmCropHelper` & `SerpentineOrderer`: MC `26.3` modern crop readiness (sweet berries, glow berries, torchflower, pitcher, kelp, chorus), per-tile crop memory, auto-hoe trample detection, serpentine ordering.
   - `SwathFrontierPlanner`: swath spacing `2*RD-2`, no duplicate coordinates, player-anchored selection, unreachable-sector blacklisting.
   - `VelocityPredictor`: EMA velocity convergence, teleport reset, lead clamping, heading-relative offset math, standoff/kiting vector.
3. **Unit C (`UnitCCliAndWaypointsTest`):**
   - `CommandTokenizer` & `CommandArguments`: single/double quotes, backslash escapes, `rawRest` preservation, `;` and `&&` splitting (ignoring separators inside quotes), `lastTokenStart` tab-completion offset.
   - `MacroManager`: set/remove/list/expand `$1`..`$*`, JSON persistence round-trip, recursion depth protection.
   - `WaypointCollection` & `WaypointCoordinateLinker`: concurrent read/write safety, JSON export/import round-trip, rename/move, Overworld ↔ Nether `8:1` negative-coordinate floor division, and `WaypointRenderer` batched emission with `RenderBatcher`.
4. **Unit D (`UnitDHumanAndRexploreTest`):**
   - `HumanVision`: horizontal/vertical FOV cone math, light-level filtering, voxel line-of-sight occlusion against `InMemoryTestWorld`, reaction-delay buffer readiness & pruning.
   - `HumanGlanceController` & `LookBehavior.isAimSettled`: deterministic bounded glances, suppression during active target, aim-convergence threshold checks.
   - `FoodSelector`, `SafetyRetreatProcess` threat scoring & retreat goal math, `TorchPlacer` light/spacing/surface selection.
   - `CaveFrontierTracker`, `BranchMinePlanner`, `SurfaceRoamStrategy`, `VisibleVeinMiner`, and `NaturalTerrainCalculationContext` end-to-end preference for open cave floor over stone digging in `InMemoryTestWorld`.

### Required Build & Test Commands
All commands must exit `0` on branch `26.3` (Java 25):
```bash
./gradlew test --no-daemon
./gradlew compileJava compileApiJava compileLaunchJava :fabric:classes :forge:classes :neoforge:classes :tweaker:classes --no-daemon
```

### Deferred End-of-Roadmap In-Game Smoke Checklist (Minecraft `26.3` — per `AGENTS.md` before any PR)
- **Unit A:** Build a Sponge v3 and Litematica v5–v7 schematic containing torches, ladders, sand/gravel, doors, and cantilevers; verify incremental section updates, dependency-ordered placement, and `#autoSupply true` shulker/chest restock + offload.
- **Unit B:** Run `#mine diamond_ore` (verify vein clustering, Y=-59 auto-strip lattice, incremental `legitMine`), `#farm` across modern `26.3` crops + `#farmTrees true`, `#explore` (verify swath spacing & sector blacklisting), and `#follow` moving players/mobs with lead prediction & standoff.
- **Unit C:** Test quoted paths/waypoint names, `#set slewRateAiming true; goto 0 0`, `#macro set ...`, async `#find`/`#saveall`/`#reloadall`/`#sel copy`, and `#wp` 3D markers, JSON export/import, rename/move, and 8:1 Nether linking.
- **Unit D:** Enable `#human on` and verify slew-gated clicks, idle glances, auto-retreat, auto-eat (no `keyUse` stuck), and auto-torch; run `#rexplore auto`, `#rexplore cave`, `#rexplore branch`, and `#rexplore surface` verifying natural paths and line-of-sight ore mining.
