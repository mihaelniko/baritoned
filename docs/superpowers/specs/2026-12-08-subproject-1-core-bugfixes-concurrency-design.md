# Sub-Project 1 Design: Core Bugfixes, Concurrency Safety & Idle Overhead Elimination (`26.3`)

**Date:** 2026-12-08
**Branch / Target:** `26.3` (Minecraft `26.3`, Java `25`, Baritone `1.20.0`, multi-loader: `common`, `api`, `launch`, `fabric`, `forge`, `neoforge`, `tweaker`)
**Roadmap Position:** Sub-Project 1 of 5 (Foundation before Sub-Project 2 A\* Engine Overhaul, Sub-Project 3 `.bcr2` Cache/Scanner/Renderer, Sub-Project 4 Modern `26.3` Mobility & Elytra 2.0, Sub-Project 5 Next-Gen Processes & Realistic Explorer).

---

## 1. Objective & Scope Boundary

Establish a **bug-free, thread-safe, zero-idle-overhead foundation** on branch `26.3` by fixing confirmed regressions, race conditions, resource leaks, and wasted main-thread allocations across all Baritone subsystems without changing high-level architecture or on-disk `.bcr` compatibility.

### Explicitly Out of Scope (Deferred to Sub-Projects 2–5)
- Changing `ActionCosts.distanceToTicks` off-by-1 tick behavior (coupled to `ActionCostsTest` and `GoalYLevel` heuristic overhaul in Sub-Project 2).
- Enabling `maxCostIncrease` cancellation for loaded chunks in `PathExecutor` (requires self-modified-block tracking and bounded local repair in Sub-Project 2).
- Structure-of-Arrays A\* nodes, 4-ary heap, ARA\*, HPA\*, `.bcr2` format, batched VBO rendering, 3D swimming/crawling/trapdoors/scaffolding, and Realistic Explorer mode.

---

## 2. Detailed Unit Designs

### Unit A — `26.3` Movement, Physics & Interaction Correctness

#### A.1 Barefoot Water Speed & Depth Strider (`CalculationContext.java`)
- **Problem:** [CalculationContext.java:188-201](../../../src/main/java/baritone/pathing/movement/CalculationContext.java) returns `1.0f` when no `WATER_MOVEMENT_EFFICIENCY` enchantment is found. Line `157` computes `WALK_ONE_IN_WATER_COST * (1 - 1.0f) + WALK_ONE_BLOCK_COST * 1.0f = 4.633`, treating barefoot water wading as land speed, making Depth Strider I (`0.333f`) look slower than barefoot, and defeating `allowSwimming` (`Math.min(4.633, 6.993) == 4.633`). It also omits `enchant.value().matchingSlot(slot)`.
- **Fix:** Replace `waterSpeedMultiplier(LocalPlayer player)` with:
  ```java
  private static float waterSpeedMultiplier(LocalPlayer player) {
      return Mth.clamp((float) player.getAttributeValue(Attributes.WATER_MOVEMENT_EFFICIENCY), 0.0f, 1.0f);
  }
  ```
  Barefoot returns `0.0f` (`waterWalkSpeed = WALK_ONE_IN_WATER_COST = 9.091`, or `SWIM_ONE_BLOCK_COST = 6.993` when `allowSwimming && canSprint`), Depth Strider I/II/III return `1/3`, `2/3`, `1.0f` only from active equipment slots, and non-enchant attribute modifiers are honored automatically.

#### A.2 `BlockPlaceHelper` `InteractionResult` Handling (`BlockPlaceHelper.java`)
- **Problem:** [BlockPlaceHelper.java:47-56](../../../src/main/java/baritone/utils/BlockPlaceHelper.java) compares against `== InteractionResult.SUCCESS` (reference equality on a sealed interface) and unconditionally sets `rightClickTimer` before attempting interaction. Item-transforming or server-success `InteractionResult.Success` records (e.g., emptying/filling a water bucket) fail `==`, skip arm swing, fall through to `processRightClick`, and invoke `OFF_HAND` on the same tick.
- **Fix:**
  - Capture `InteractionResult result = ctx.playerController().processRightClickBlock(...)`.
  - If `result.consumesAction()`:
    - Set `rightClickTimer = Baritone.settings().rightClickSpeed.value - BASE_PLACE_DELAY`.
    - If `result instanceof InteractionResult.Success success && success.swingSource() == InteractionResult.SwingSource.PREDICTED`, call `ctx.player().swing(hand, SwingAnimation.DEFAULT, false)`.
    - Return immediately.
  - Otherwise, if `!ctx.player().getItemInHand(hand).isEmpty()`, invoke `processRightClick(...)`; if `useResult.consumesAction()`, set `rightClickTimer`, swing when `useResult instanceof InteractionResult.Success s && s.swingSource() == InteractionResult.SwingSource.PREDICTED`, and return.

#### A.3 `ToolSet` Material Tier Cost & Thread Safety (`ToolSet.java`)
- **Problem:**
  1. [ToolSet.java:67-74,105-111](../../../src/main/java/baritone/utils/ToolSet.java) tests `itemStack.is(ItemTags.WOODEN_TOOL_MATERIALS)` .. `NETHERITE_TOOL_MATERIALS`, which in MC 1.21.2+/26.3 tag **repair ingredients** (planks, cobblestone, ingots), not tools. Every tool gets cost `-1`, while planks/cobble get `0..1`, making Baritone spend Diamond Pickaxe durability over non-tools on equal-speed blocks.
  2. `breakStrengthCache` (`Object2DoubleOpenHashMap<Block>`, line `53`) is unsynchronized while shared between the background A\* thread and main-thread `PathExecutor.recalculateCost()`.
- **Fix:**
  - Update `getMaterialCost(ItemStack itemStack)`:
    - If `itemStack.isEmpty() || !itemStack.isDamageableItem()`, return `-1` (non-damageable items/hand never waste durability).
    - Read `net.minecraft.world.item.enchantment.Repairable repairable = itemStack.get(DataComponents.REPAIRABLE)`. If non-null, inspect `repairable.items()` against the ordered `materialTagsPriorityList` (`WOODEN`, `STONE`, `COPPER`, `IRON`, `GOLD`, `DIAMOND`, `NETHERITE` `ItemTags.*_TOOL_MATERIALS` — all 7 verified present in MC `26.3`), checking `unwrapKey()` match first and falling back to checking whether any holder in `repairable.items()` is in the tag.
    - Return `0..N` for matched tiers, or `materialTagsPriorityList.size()` for unknown damageable tools so they rank behind non-damageable items.
  - Guard `getStrVsBlock(BlockState state)` with `synchronized (breakStrengthCache)` (or replace `breakStrengthCache` with `ConcurrentHashMap<Block, Double>` or a fast synchronized lookup wrapper — `synchronized (breakStrengthCache)` keeps primitive `Object2DoubleOpenHashMap` zero-boxing while completely eliminating concurrent table corruption; contend-free biased/thin locking is <5ns).

#### A.4 `MovementDiagonal` Door Bug & Mining-Cache Pollution (`MovementDiagonal.java`)
- **Problem:**
  1. [MovementDiagonal.java:149](../../../src/main/java/baritone/pathing/movement/movements/MovementDiagonal.java) calls `isBlockingDoor(ascend ? destIntoUpper : destInto, destX, destZ, x, y)` — passing `y` as `otherZ`.
  2. Lines `224-258` call `MovementHelper.getMiningDurationTicks(...)` up to 4 times solely to test `optionA != 0` / `optionB != 0`. `MovementDiagonal` never mines (`prepared()` always returns `true`), so this wastes 5-neighbor fluid/falling-block scans, pollutes the 64K mining cache, and misclassifies 0-hardness solid blocks (slime/honey/TNT when `blockBreakAdditionalPenalty == 0`) as passable.
- **Fix:**
  - Change line `149` to `isBlockingDoor(ascend ? destIntoUpper : destInto, destX, destZ, x, z)`.
  - Replace lines `224-258`'s `getMiningDurationTicks` calls with direct `!MovementHelper.canWalkThrough(context, ...)` boolean checks (`boolean blockedA = !canWalkThrough(pb0) || !canWalkThrough(pb1);` and likewise for `pb2`/`pb3`, accounting for `ascend`/`descend` vertical offsets identically to existing coordinates).

#### A.5 Placement Aim, `Blocks.MUD`, Modern Hazards & Waterloggable MLG (`MovementHelper.java`, `MovementDescend.java`)
- **Problem:**
  1. [MovementHelper.java:863](../../../src/main/java/baritone/pathing/movement/MovementHelper.java) computes `faceY = (placeAt.y + against1.y + 0.5D) * 0.5D` (`y + 0.25` horizontally, `y - 0.25` inside block for `DOWN`).
  2. `Blocks.MUD` (14/16 height collision) is omitted from `canWalkOnBlockState`, treating Mangrove Swamps as unwalkable.
  3. `fullyPassableBlockState` and `avoidWalkingInto` omit modern hazards (`POWDER_SNOW`, `SWEET_BERRY_BUSH`, `WITHER_ROSE`, `POINTED_DRIPSTONE`, `CAVE_VINES`/`CAVE_VINES_PLANT`, lit `CAMPFIRE`/`SOUL_CAMPFIRE`), letting parkour/diagonal/SprintJump step or jump into them.
  4. [MovementDescend.java:214-220](../../../src/main/java/baritone/pathing/movement/movements/MovementDescend.java) allows water-bucket MLG onto waterloggable blocks (stairs, top slabs, chests, leaves, copper grates), where right-clicking waterlogs the floor instead of placing water above it.
- **Fix:**
  - Fix `faceY` to `(placeAt.y + against1.y + 1.0D) * 0.5D`.
  - Add `block == Blocks.MUD` to `canWalkOnBlockState`.
  - Add `POWDER_SNOW`, `SWEET_BERRY_BUSH`, `WITHER_ROSE`, `POINTED_DRIPSTONE`, `CAVE_VINES`, `CAVE_VINES_PLANT`, and lit `CampfireBlock` (`block instanceof CampfireBlock && state.getValue(CampfireBlock.LIT)`) to `avoidWalkingInto(BlockState)` and mark them `Ternary.NO` in `fullyPassableBlockState(BlockState)` (and mark `WITHER_ROSE` `Ternary.NO` in `canWalkThroughBlockState`).
  - In `MovementDescend.dynamicFallCost()` line `214`, disallow water-bucket MLG when `ontoBlock.hasProperty(BlockStateProperties.WATERLOGGED)` (or `ontoBlock.getBlock() instanceof SimpleWaterloggedBlock`).

---

### Unit B — Pathfinding, Execution & `Avoidance` Correctness + Concurrency

#### B.1 A\* Thread Safety & Dead Hash Removal (`AbstractNodeCostSearch.java`, `AStarPathFinder.java`)
- **Problem:**
  1. [AbstractNodeCostSearch.java:67,73](../../../src/main/java/baritone/pathing/calc/AbstractNodeCostSearch.java) leaves `cancelRequested` and `mostRecentConsidered` non-`volatile`. C2 may hoist `cancelRequested` out of the search loop.
  2. Main-thread calls to `bestPathSoFar()` / `pathToMostRecentConsidered()` traverse `PathNode.previous` concurrently while the worker thread rewires `neighbor.previous` during repropagation, risking a transient cycle / infinite loop on the client thread.
  3. [AStarPathFinder.java:166-167](../../../src/main/java/baritone/pathing/calc/AStarPathFinder.java) computes `BetterBlockPos.longHash(res.x, res.y, res.z)` on every valid move, even though `getNodeAtPosition(...)` ignores `hashCode` and it is only used when `isFavoring && neighbor.favor == 0`.
- **Fix:**
  - Declare `protected volatile boolean cancelRequested;` and `protected volatile PathNode mostRecentConsidered;`.
  - In `Path`'s `previous`-chain walk (used by `bestPathSoFar()` / `pathToMostRecentConsidered()` while `!isFinished`), cap traversal with a `maxSteps` bound (e.g., `Math.max(1024, numNodesCreated + 16)`) or detect a cycle via Floyd's tortoise-and-hare / bounded `LongOpenHashSet`, returning `Optional.empty()` cleanly if a concurrent rewire produces a cycle.
  - Move `BetterBlockPos.longHash` inside `if (isFavoring && neighbor.favor == 0)` (or remove the unused `hashCode` parameter from `getNodeAtPosition` if not part of public API — `AbstractNodeCostSearch` is internal to `baritone.pathing.calc`).

#### B.2 `Path.runBackwards()` `(0,0,0)` Origin Corruption (`Path.java`, `Moves.java`)
- **Problem:** [Moves.java:153-220](../../../src/main/java/baritone/pathing/movement/Moves.java) leaves `MutableMoveResult` at `(0,0,0, COST_INF)` when `MovementDescend.cost()` returns early, causing `DESCEND_*.apply0()` to instantiate `new MovementFall(baritone, src, new BetterBlockPos(0, 0, 0))`. In [Path.java:129-143](../../../src/main/java/baritone/pathing/calc/Path.java), `DESCEND_*` runs before `DIAGONAL_*` and `PARKOUR_*`, so any move landing at `(0, 0, 0)` gets silently replaced with an invalid `MovementFall`.
- **Fix:** In `Path.runBackwards()`, verify that the candidate movement's cost is finite (`double calcCost = move.calculateCost(context); if (calcCost >= ActionCosts.COST_INF) continue;`) before accepting `move.getDest().equals(dest)` — and in `Moves.DESCEND_*` / `DIAGONAL_*` / `PARKOUR_*` `apply0()`, return `null` (handled cleanly in `runBackwards` with `if (move == null) continue;`) when `res.cost >= ActionCosts.COST_INF`.

#### B.3 `PathExecutor` Runtime Bugs (`PathExecutor.java`)
- **Problem:**
  1. [PathExecutor.java:473-475](../../../src/main/java/baritone/pathing/path/PathExecutor.java): `String.format("Fall override at %s %s %s returned illegal destination %s %s %s", current.getSrc(), fallDest)` has 6 `%s` specifiers with 2 arguments (`MissingFormatArgumentException`).
  2. [PathExecutor.java:237-238](../../../src/main/java/baritone/pathing/path/PathExecutor.java): On `MovementStatus.SUCCESS`, calls `onTick()` recursively and discards its boolean return value, returning `true` unconditionally even if the recursive tick entered an unsafe state or launched a `SprintJump`.
  3. [PathExecutor.java:557-562](../../../src/main/java/baritone/pathing/path/PathExecutor.java): `canStartHeadHitting()` duplicates `!ctx.player().onGround() || MovementHelper.isLiquid(ctx, ctx.playerFeet())` twice and omits `!ctx.player().onClimbable()`.
- **Fix:**
  - Fix the format string to `"Fall override at %s returned illegal destination %s"` (2 `%s` args).
  - Change lines `237-238` to `return onTick();`.
  - Deduplicate the ground/liquid check in `canStartHeadHitting()` and add `|| ctx.player().onClimbable()`.

#### B.4 `Avoidance` Correctness & Lazy `Favoring` Evaluation (`Avoidance.java`, `Favoring.java`, `AStarPathFinder.java`)
- **Problem:**
  1. [Avoidance.java:70](../../../src/main/java/baritone/utils/pathing/Avoidance.java) queries `"mob_spawner"` (MC 1.12 ID); the `26.3` registry name stored in `CachedChunk` is `"spawner"`.
  2. Line `75` filters `entity instanceof Mob`, matching all passive animals, villagers, fish, squids, and bats.
  3. Line `76` checks `ctx.player().getLightLevelDependentMagicValue() < 0.5` instead of the spider's own light level.
  4. [Favoring.java:33-35](../../../src/main/java/baritone/utils/pathing/Favoring.java) calls `avoid.applySpherical(favorings)` on the **main client thread**, inserting ~2,145 map entries per entity and causing 100–200 ms stutters.
- **Fix:**
  - Change `"mob_spawner"` → `"spawner"`.
  - Change `entity instanceof Mob` → `entity instanceof Enemy` (`net.minecraft.world.entity.monster.Enemy`, matching hostile mobs only).
  - Change spider check to `entity.getLightLevelDependentMagicValue() < 0.5`.
  - In `Favoring`: store `private final Avoidance[] avoidances` plus an aggregate bounding box (`minX, maxX, minY, maxY, minZ, maxZ`) instead of calling `applySpherical(favorings)` on the main thread. Add `public double calculate(int x, int y, int z)` that multiplies the previous-path map factor (if `!favorings.isEmpty()`) with `avoid.coefficient(x, y, z)` when `(x, y, z)` is inside the aggregate AABB (keep legacy `calculate(long hash)` for any external API callers, and update `isEmpty()` to check `favorings.isEmpty() && avoidances.length == 0`). Update `AStarPathFinder` to call `favoring.calculate(res.x, res.y, res.z)`.

---

### Unit C — World Cache, Chunk Packing, Scanning & Idle Main-Thread Waste

#### C.1 World Cache Correctness (`ChunkPacker.java`, `CachedChunk.java`, `CachedRegion.java`, `BlockUtils.java`)
- **Problem:**
  1. [ChunkPacker.java:138-143](../../../src/main/java/baritone/cache/ChunkPacker.java): `if (flow.x != 0.0 || flow.z != 0.0) return WATER; return AVOID;` is inverted — still water on chunk borders becomes `AVOID` (`Blocks.LAVA`).
  2. [CachedChunk.java:161-167](../../../src/main/java/baritone/cache/CachedChunk.java) indexes `special` using `pos.getY()` (world Y), while [CachedRegion.java:85-88](../../../src/main/java/baritone/cache/CachedRegion.java) queries `chunk.getBlock(x & 15, y - dimension.minY(), z & 15, ...)` (shifted Y). Every Overworld special block is offset by `-64` blocks and anything at `worldY < 0` is lost.
  3. [CachedChunk.java:196](../../../src/main/java/baritone/cache/CachedChunk.java): `y < dimension.minY() + 5` compares shifted `y >= 0` against `-59` in Overworld (always false).
  4. [BlockUtils.java:29,53-64](../../../src/api/java/baritone/api/utils/BlockUtils.java): `resourceCache` is a non-`volatile` `HashMap` replaced across threads.
- **Fix:**
  - Invert [ChunkPacker.java:139-142](../../../src/main/java/baritone/cache/ChunkPacker.java) so `if (flow.x != 0.0 || flow.z != 0.0) return PathingBlockType.AVOID; return PathingBlockType.WATER;`.
  - Pass `int minY` into `CachedChunk` (keeping a 7-arg delegating constructor with `minY = 0` for any test compatibility, and passing `minY` from `ChunkPacker.pack()` and `CachedRegion.load()`). In `CachedChunk.setSpecial(int minY)`, index `special` using `int shiftedY = pos.getY() - minY; if (shiftedY >= 0 && shiftedY < height) special.put(getPositionIndex(pos.getX(), shiftedY, pos.getZ()), entry.getKey());`. Keep `specialBlockLocations` storing world Y so `.bcr` serialization and `getAbsoluteBlocks()` remain 100% backward-compatible.
  - Fix [CachedChunk.java:196](../../../src/main/java/baritone/cache/CachedChunk.java) to `if ((dimensionId == Level.OVERWORLD || dimensionId == Level.NETHER) && y < 5)` (matching shifted `y`).
  - Replace `BlockUtils.resourceCache` with `ConcurrentHashMap<String, Block>` (using `computeIfAbsent` / `get`).

#### C.2 Eliminate Permanent Per-World Thread & Memory Leaks (`WorldProvider.java`, `WorldData.java`, `CachedWorld.java`)
- **Problem:** [CachedWorld.java:105-119](../../../src/main/java/baritone/cache/CachedWorld.java) submits 2 infinite-loop tasks (`PackerThread` + 10-min auto-save sleep loop) to `Baritone.getExecutor()` per `CachedWorld` that **never terminate**, and [WorldProvider.java:44,94-96](../../../src/main/java/baritone/cache/WorldProvider.java) retains every visited `WorldData` in `static worldCache` forever. Furthermore, [CachedWorld.java:186](../../../src/main/java/baritone/cache/CachedWorld.java) uses `allRegions().parallelStream()` to run blocking GZIP I/O on `ForkJoinPool.commonPool()`.
- **Fix:**
  - Add a shared daemon `ScheduledExecutorService` (1 thread, `"Baritone-CacheSaver"`) and a bounded daemon `ExecutorService` (`"Baritone-CacheIO"`, 2 threads) for region saves, replacing both the per-world `Thread.sleep(600000)` loop and `parallelStream()` on `commonPool()`.
  - Make `PackerThread` interruptible with a `volatile boolean closed` flag + storing its `Future<?>` / `ScheduledFuture<?>` on `CachedWorld`. Add `CachedWorld.close()` (called from `WorldData.onClose()` after flushing `save()`): sets `closed = true`, cancels the scheduled auto-save future, interrupts the packer task, drains `toPackQueue`/`toPackMap`, and removes the entry from `WorldProvider.worldCache` once no active `WorldProvider` references it (guarding re-entry to the same dimension cleanly via `synchronized (worldCache)`).

#### C.3 `FasterWorldScanner` Atomic Reads & Allocation Fixes (`IPalettedContainer.java`, `MixinPalettedContainer.java`, `FasterWorldScanner.java`)
- **Problem:**
  1. [FasterWorldScanner.java:196,200,226](../../../src/main/java/baritone/cache/FasterWorldScanner.java) invokes `getStorage()`, `getPalette()`, and `getStorage()` separately (3 polymorphic `DATA_GETTER.invoke(...)` calls and torn reads across concurrent palette resizes).
  2. Line `282` allocates a fresh `boolean[Block.BLOCK_STATE_REGISTRY.size()]` (~27+ KiB) for **every** `GlobalPalette` section on every scan.
  3. Line `57` always walks `maxSearchRadius` (32 → 3,969 chunks) regardless of client render distance.
  4. Lines `206-216` only check `blocks.size() < max` on the innermost `z` loop for `SingleValuePalette`.
- **Fix:**
  - Add `IData<T> getData();` to [IPalettedContainer.java](../../../src/main/java/baritone/utils/accessor/IPalettedContainer.java) and implement it in [MixinPalettedContainer.java](../../../src/launch/java/baritone/launch/mixins/MixinPalettedContainer.java) returning `data()`.
  - In `FasterWorldScanner.visitSection`, read `IData<BlockState> data = ((IPalettedContainer<BlockState>) sectionContainer).getData();` once and take both `data.getPalette()` and `data.getStorage()` from that single snapshot.
  - Precompute the `GlobalPalette` `boolean[]` lazily once per `scanChunksInternal` call (passed down as a lazy holder or cached in a `boolean[][]` single-slot holder per scan) instead of per section.
  - Clamp `maxSearchRadius` to `Math.min(maxSearchRadius, ctx.minecraft().options.renderDistance().get() + 2)` when `ctx.minecraft() != null`.
  - Check `blocks.size() < max` in all 3 `SingleValuePalette` loops (or `return;` as soon as `blocks.size() >= max`).

#### C.4 Eliminate Main-Thread Idle Overhead (`GameEventHandler.java`, `MixinClientChunkProvider.java`, `PathingBehavior.java`, `InventoryPauserProcess.java`)
- **Problem:**
  1. [GameEventHandler.java:56](../../../src/main/java/baritone/event/GameEventHandler.java) runs `baritone.bsi = new BlockStateInterface(baritone.getPlayerContext(), true);` on **every tick**, even when idle — calling `ClientChunkCache.class.getDeclaredFields()` via reflection twice and cloning the entire `ClientChunkCache` (`EmptyLevelChunk`, `LevelLightEngine`, `AtomicReferenceArray`) 20×/second on the main thread!
  2. [MixinClientChunkProvider.java:51-62](../../../src/launch/java/baritone/launch/mixins/MixinClientChunkProvider.java) reflects `getDeclaredFields()` on every `createThreadSafeCopy()` call.
  3. [PathingBehavior.java:258-283](../../../src/main/java/baritone/behavior/PathingBehavior.java) constructs `new CalculationContext(baritone, true)` *before* checking `goal == null || isInGoal || current != null || inProgress != null`, allocating and discarding a full context + chunk copy on every `REVALIDATE_GOAL_AND_PATH` tick.
  4. [InventoryPauserProcess.java:36-74](../../../src/main/java/baritone/process/InventoryPauserProcess.java) stays permanently active every tick even when `inventoryMoveOnlyIfStationary` is `false`, never resets `ticksOfStationary` when knocked while paused, and leaves state dirty in `onLostControl()`.
- **Fix:**
  - Change [GameEventHandler.java:56](../../../src/main/java/baritone/event/GameEventHandler.java) to `baritone.bsi = new BlockStateInterface(baritone.getPlayerContext(), false);` (main-thread-only reads; background threads always construct their own copying `CalculationContext(baritone, true)`).
  - Cache the reflected `Field` in a `static final Field STORAGE_FIELD` (with `setAccessible(true)` in a `static` initializer) in [MixinClientChunkProvider.java](../../../src/launch/java/baritone/launch/mixins/MixinClientChunkProvider.java).
  - In [PathingBehavior.java:258-283](../../../src/main/java/baritone/behavior/PathingBehavior.java), evaluate `goal == null`, `goal.isInGoal(ctx.playerFeet())`, `current != null`, and `inProgress != null` *before* constructing `new CalculationContext(baritone, true)` (still assigning `this.context` when `command instanceof PathingCommandContext` or when starting a search; if `this.context == null`, initialize once lazily).
  - In [InventoryPauserProcess.java](../../../src/main/java/baritone/process/InventoryPauserProcess.java):
    - Return `ctx.player() != null && ctx.world() != null && pauseRequestedLastTick` in `isActive()`.
    - In `onTick()`: when `stationaryNow()` is true, increment `ticksOfStationary`; when false, reset `ticksOfStationary = 0`.
    - In `stationaryForInventoryMove()`: if `safeToCancelLastTick && ticksOfStationary > 1`, clear `pauseRequestedLastTick = false`, `ticksOfStationary = 0`, `safeToCancelLastTick = false` and return `true`; otherwise set `pauseRequestedLastTick = true` and return `false`.
    - In `onLostControl()`: reset `pauseRequestedLastTick = false; safeToCancelLastTick = false; ticksOfStationary = 0;`.

---

### Unit D — Elytra Stability, Process, Camera & CLI/Waypoint Bugfixes

#### D.1 Elytra Concurrency, Solver, Landing & Build-Limit Fixes
- **`NetherPathfinderContext` Lock Contention** ([NetherPathfinderContext.java:109-175](../../../src/main/java/baritone/process/elytra/NetherPathfinderContext.java)):
  - In `pathFindAsync`: always acquire `readLock` and run on `readExecutor` (both `generate == true` and `generate == false`), since `NetherPathfinder.getOrGenChunk()` and `tryLoadRegion()` construct fresh `Chunk`s locally and publish via `ConcurrentHashMap.putIfAbsent` without mutating existing chunks.
  - In `queueForPacking`: allocate a fresh `new Chunk()`, run `writeChunkData(chunk, packed)` **outside** `writeLock`, then acquire `writeLock` only for inserting `packed` via a new `public void putChunk(int cx, int cz, Chunk chunk)` method on `NetherPathfinder` and setting `this.boi.chunk = null`.
- **`ElytraBehavior` Solver & Recovery** ([ElytraBehavior.java:336-343,1112-1199](../../../src/main/java/baritone/process/elytra/ElytraBehavior.java)):
  - In `solvePitch` (`:1152-1198`): collect all non-null simulated `PitchResult`s into an `ArrayList<PitchResult>`, sort descending by `result.dot`, then iterate in descending score order to find the first pitch passing `clearView`. (Fixes the monotonic stack bug that discarded valid fallbacks whenever `goodPitch` had the best dot product but failed LOS.)
  - In desperate `testsBoost` (`:1112, 1124-1128`): use `ticks = 6` with boost delays `{0, 1, 2}` (or `ticksBoostDelay` values strictly `< ticks - 1`) so every desperate boost simulation actually applies rocket acceleration before collision checking and displacement scoring.
  - In `pathfindAroundObstacles` (`:339-343`): remove the early `return;` when `!passable(rangeStart)`; instead set a flag / fall through directly to the `ticksNearUnchanged` check and obstacle-replan trigger so flying into a newly solid block triggers immediate replanning.
- **`ElytraProcess` Landing Search** ([ElytraProcess.java:693-768](../../../src/main/java/baritone/process/ElytraProcess.java)):
  - In `LandingSearchState`: add a `LongOpenHashSet visitedXZ` for `advanceHeightmap` keyed by `ChunkPos.asLong(x, z)` (packing 2D `(x, z)`), avoiding the 3D parent-Y key explosion on hilly terrain.
  - Replace `getBlockState(pos).getBlock() == Blocks.AIR` with `getBlockState(pos).isAir()` in both `advanceUnderground` and `advanceHeightmap` (fixes `CAVE_AIR`).
  - In the `LandingSearchState` constructor: if `!useHeightmap && !ctx.world().getBlockState(target).isAir()` and `!target.equals(origin)`, seed `origin` into the queue as well so a solid `dest` does not immediately mark the search exhausted.
- **`BuildLimitPathFinder` Math Guards** ([BuildLimitPathFinder.java:106-114,236-238](../../../src/main/java/baritone/process/elytra/BuildLimitPathFinder.java)):
  - Guard `generateTransitionUp`: if `distance < 1e-6`, set `stepX = 0; stepZ = 0;` instead of `8 / distance` (`NaN`).
  - Fix line `237`: compare `distanceXZ > 32 * 32` (since `distanceXZ` is squared horizontal distance).

#### D.2 Process Concurrency & Logic Fixes
- **`ExploreProcess` HUD Stall** ([ExploreProcess.java:299-301](../../../src/main/java/baritone/process/ExploreProcess.java)): Cache `private String cachedDisplayName = "Exploring";` updated inside `onTick()` after computing targets (and reset in `onLostControl()`), so `displayName0()` returns the cached string in $O(1)$ without invoking `closestUncachedChunks()` on every render frame.
- **`GetToBlockProcess.blacklistClosest()`** ([GetToBlockProcess.java:131-155,235](../../../src/main/java/baritone/process/GetToBlockProcess.java)):
  - Remove the seed closest block from `knownLocations` immediately when adding it to `newBlacklist`.
  - Replace the $O(N \cdot K^2)$ restart-nested-loop with an $O(N)$ BFS (`ArrayDeque<BlockPos>` + `HashSet<BlockPos>` of remaining `knownLocations`, probing 6 cardinal neighbors per popped block).
  - Remove `System.out.println(ctx.player().containerMenu);` at line `235`.
- **`BackfillProcess` Side Effects** ([BackfillProcess.java:45-66,116](../../../src/main/java/baritone/process/BackfillProcess.java)):
  - Remove `baritone.getInputOverrideHandler().clearAllKeys();` from `isActive()` (move key clearing strictly into `onLostControl()` and active `onTick()` handling).
  - Replace `== Blocks.AIR` with `.isAir()` in `toFillIn()`, and bounds-check `exec.getPosition() < exec.getPath().movements().size()` before indexing `movements().get(...)`.
- **`MineProcess` Off-Thread Safety** ([MineProcess.java:58-60,107-112,228-248](../../../src/main/java/baritone/process/MineProcess.java)):
  - Make `knownOreLocations` `volatile`, add `private final AtomicBoolean scanInFlight = new AtomicBoolean(false);`, snapshot `List<BlockPos> dropped = droppedItemsScan();` on the **main client thread** before dispatching `rescan(curr, dropped, context)` to `Baritone.getExecutor()` (eliminating off-thread `ClientLevel.entitiesForRendering()` iteration and overlapping scan pile-ups), and reset `scanInFlight` in `finally`.
- **`BuilderProcess` & Schematic Decorators** ([BuilderProcess.java:194,462,1118-1135](../../../src/main/java/baritone/process/BuilderProcess.java), [MaskSchematic.java](../../../src/api/java/baritone/api/schematic/MaskSchematic.java), [SubstituteSchematic.java](../../../src/api/java/baritone/api/schematic/SubstituteSchematic.java)):
  - Wrap `new FileInputStream(schematic)` at line `194` in `try-with-resources`.
  - Snapshot `List.copyOf(BuilderProcess.this.approxPlaceable)` inside `BuilderCalculationContext` (instead of reading the mutable `BuilderProcess.this.approxPlaceable` list from the A\* thread).
  - Make `SubstituteSchematic.blockStateCache` a `ConcurrentHashMap<BlockState, Map<Block, BlockState>>` with `ConcurrentHashMap` inner maps.
  - Override `reset()` in both `MaskSchematic` and `SubstituteSchematic` to call `schematic.reset()`.

#### D.3 Camera, Waypoints & Command Fixes
- **`LookBehavior` Yaw Wraparound** ([LookBehavior.java:118-121,292-296](../../../src/main/java/baritone/behavior/LookBehavior.java)):
  - Replace linear `smoothYawBuffer` average with circular mean: `atan2(sumSin, sumCos)` in degrees (so averaging `-179°` and `+179°` yields `180°`, never `0°`), iterating the deque directly without Stream/boxing allocations.
  - In `calculateMouseMove`, add a `boolean wrapYaw` parameter (or separate yaw/pitch helpers) so yaw wraps `delta = Rotation.normalizeYaw(target - current)` before `angleToMouse(delta)`, while pitch remains unwrapped (`target - current`, clamped to `[-90, 90]`). Extract a package-private static helper for direct unit testing.
- **`Waypoint` Contract & `WaypointBehavior`** ([Waypoint.java:57-59,92-101](../../../src/api/java/baritone/api/cache/Waypoint.java), [WaypointBehavior.java:53-75](../../../src/main/java/baritone/behavior/WaypointBehavior.java)):
  - Change `Waypoint.hashCode()` to `Objects.hash(name, tag, location)` so it agrees with `equals()` (removing `creationTimestamp`).
  - Guard `baritone.getWorldProvider().getCurrentWorld() == null` in `WaypointBehavior`, and reuse `baritone.bsi` (falling back to `new BlockStateInterface(ctx)` only if `baritone.bsi == null`) instead of allocating a new `BlockStateInterface` on every right-click.
- **CLI & Datatype Fixes**:
  - [ArgConsumer.java:247-254](../../../src/main/java/baritone/command/argument/ArgConsumer.java): Fix `peekDatatypeFor` → `return copy().getDatatypeFor(datatype);` and `peekDatatypeForOrDefault` → `return copy().getDatatypeForOrDefault(datatype, def);`.
  - [ArgParserManager.java:39,50](../../../src/main/java/baritone/command/argparser/ArgParserManager.java): Change `registry.descendingStream()` → `registry.stream()` so newest registered parsers take precedence as documented.
  - [SurfaceCommand.java:40-63](../../../src/main/java/baritone/command/defaults/SurfaceCommand.java): Call `args.requireMax(0);`, iterate up to `ctx.world().getMaxY()`, and require a solid block (`!state.isAir()`) with open air above it (`world.getBlockState(pos.above()).isAir() && world.getBlockState(pos.above(2)).isAir()`, preferring `world.canSeeSky(pos.above())` first before falling back to highest open 2-block air space) instead of stopping at solid stone inside a mountain.
  - [EntityClassById.java:44](../../../src/api/java/baritone/api/command/datatypes/EntityClassById.java): Change `BuiltInRegistries.ENTITY_TYPE.stream().map(Object::toString)` → `BuiltInRegistries.ENTITY_TYPE.keySet().stream().map(Identifier::toString)`.
  - [ExploreFilterCommand.java:44,68](../../../src/main/java/baritone/command/defaults/ExploreFilterCommand.java): Use `RelativeFile.gameDir(ctx.minecraft())` in both `execute()` and `tabComplete()`.

---

## 3. Verification & Testing Strategy

### Automated Unit Tests (add under `src/test/java/baritone/`)
1. **`CachedChunkSpecialYShiftTest`**: Construct a `CachedChunk` with `minY = -64, height = 384`, place special blocks at negative (`-50`) and positive (`+70`) world Y, verify `getBlock()` resolves them at shifted `adjY = worldY - minY` and never returns phantom blocks 64 blocks below; verify `y < 5` bedrock/obsidian heuristic triggers at `worldY = -64..-60` in Overworld and `0..4` in Nether.
2. **`WaypointContractTest`**: Two `Waypoint`s with identical `(name, tag, location)` and different timestamps must have equal `hashCode()`, deduplicate in `HashSet`, and support `HashSet.remove()`.
3. **`ArgConsumerAndParserTest`**: Verify `peekDatatypeFor` / `peekDatatypeForOrDefault` / `peekDatatypeForOrNull` return parsed values without mutating the consumer or throwing `StackOverflowError`; verify `ArgParserManager` prefers newly registered custom parsers over older ones.
4. **`LookBehaviorMathTest`**: Verify circular yaw averaging across `-179°/+179°` produces `±180°` (not `0°`) and shortest-arc yaw delta from `+179°` to `-179°` is `+2°` (not `-358°`).
5. **`ElytraSubproject1Test`**:
   - Verify `NetherPathfinderContext` allows concurrent `readLock` acquisition during a generating pathfind (or verify lock semantics directly on `NetherPathfinder` + `NetherPathfinderContext`).
   - Verify `solvePitch` candidate-selection logic falls back to second-best valid pitch when top-dot pitch fails LOS.
   - Verify `BuildLimitPathFinder.generateTransitionUp` does not produce `NaN` when `src` and `dst` have equal `(x, z)`, and squared distance threshold uses `32 * 32`.
6. **`AvoidanceAndFavoringTest`**: Verify lazy `Favoring` returns the exact product of previous-path favoring and spherical `Avoidance` coefficients inside the AABB, and `1.0` outside.
7. **`GetToBlockBlacklistTest`**: Verify BFS `blacklistClosest()` removes both the seed closest block and all 6-connected vein neighbors from `knownLocations` in a single call.

### Required Build & Test Commands
All commands must exit `0` on branch `26.3` (Java 25):
```bash
./gradlew test --no-daemon
./gradlew compileJava compileApiJava compileLaunchJava :fabric:classes :forge:classes :neoforge:classes :tweaker:classes --no-daemon
```

### In-Game Smoke Checklist (Minecraft `26.3`)
- Barefoot water walking vs Depth Strider boots + `#allowSwimming true`.
- Water-bucket MLG onto solid stone vs stairs/slabs (should not attempt lethal waterlogged MLG).
- `#avoidance true` near passive mobs (ignored) vs zombies/skeletons/dark spiders/spawners (avoided without frame stutter).
- `#smoothLook true` walking north (`±180°` yaw seam) — no 180° camera snap.
- `#elytra` with `elytraPredictTerrain true` — smooth continuous steering during background pathfinds; landing search on hilly terrain without lag spikes.
- `#surface` inside a cave beneath a mountain — targets actual open surface, not solid stone at sea level.
- `#follow entity <TAB>` — completes clean `minecraft:pig`, `minecraft:zombie`, etc.
- Idle TPS/frame-time check with Baritone loaded and inactive — zero per-tick `ClientChunkCache` cloning/reflection.
