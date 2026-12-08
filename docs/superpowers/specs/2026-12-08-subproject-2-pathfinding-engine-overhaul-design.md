# Sub-Project 2 Design: Core Pathfinding Engine & Execution Overhaul (`26.3`)

**Date:** 2026-12-08
**Branch / Target:** `26.3` (Minecraft `26.3`, Java `25`, Baritone `1.20.0`, multi-loader: `common`, `api`, `launch`, `fabric`, `forge`, `neoforge`, `tweaker`)
**Roadmap Position:** Sub-Project 2 of 5 (Builds on Sub-Project 1 foundation `488c0e4a`..`60e70af3`; precedes Sub-Project 3 `.bcr2` Cache/HPA\*/Scanner/Renderer, Sub-Project 4 Modern `26.3` Mobility & Elytra 2.0, Sub-Project 5 Next-Gen Processes & Realistic Explorer).

---

## 1. Objective & Scope Boundary

Deliver a **3×–5× faster, ~70% lower-GC, anytime-optimal ground pathfinding engine and responsive execution layer** on branch `26.3` without breaking public `baritone.api` contracts or on-disk `.bcr` compatibility.

### Architectural Decisions
- **Modular SoA Engine + Adaptive ARA\* + Async Local Repair:** Decompose search internals into focused, independently testable units (`NodeArena`, `Primitive4AryHeap`, `SearchCachePool`, `MoveExpander`, `GoalComposite` spatial index, `LocalRejoinGoal`/`LocalRepairTask`) while keeping public `baritone.api` interfaces (`IPathFinder`, `IPath`, `Goal`, `CalculationContext` subclasses) intact.
- **Adaptive ARA\* Refinement Budget:** Start inflated (`araInitialWeight = 1.75`) for fast first-path latency, then refine `{1.35, 1.15, 1.0}` up to `min(primaryTimeout, firstGoalTime + min(primaryTimeout / 2, max(25 ms, firstPathMs * 2)))`, exiting immediately once `w = 1.0` completes or `f_min >= incumbentCost`.
- **Asynchronous Bounded Local Repair:** Run obstacle repair off the main client thread on `Baritone.getExecutor()` (1–2 tick pause, `6,000`-node / `40 ms` cap) to avoid single-frame hitches, preserving planned `next` segments and falling back to full ARA\* when an obstacle is not locally bypassable.
- **`long` `IBlockStateFlags` Stamp:** Widen `MixinBlockStateBase.baritone$pathingFlags` from `int` to `long` (`high 32 bits = generation`, `low 32 bits = flags`) so 21 hot-loop flags fit cleanly with zero generation wraparound and 11 spare bits reserved for Sub-Project 4.

### Explicitly Out of Scope (Deferred to Sub-Projects 3–5)
- `.bcr2` 4-bit region format, lock-free `CachedWorld`, dirty-section palette packing, **HPA\*** chunk-portal graph, per-section inverted block index, and batched/retained rendering (Sub-Project 3).
- Unified entity-attribute `CalculationContext`, 3D underwater swimming/crawling, trapdoors, scaffolding, bubble columns, multi-MLG, diagonal/descending parkour, slew-rate aiming, and Elytra 2.0 (Sub-Project 4).
- Dependency-DAG `BuilderProcess`, `SupplyProcess`, vein/strip `MineProcess`, modern `FarmProcess`, swath `ExploreProcess`, velocity-predictive `FollowProcess`, CLI 2.0, and Realistic Explorer Mode (Sub-Project 5).

### New Settings (`src/api/java/baritone/api/Settings.java`)
All new engine behaviors expose clean, backward-safe settings:
- `public final Setting<Boolean> useAraStar = new Setting<>(true);`
- `public final Setting<Double> araInitialWeight = new Setting<>(1.75);`
- `public final Setting<Double> turnPenalty = new Setting<>(0.2);` (ticks penalty for horizontal heading change; `0.0` disables)
- `public final Setting<Boolean> localRepairEnabled = new Setting<>(true);`
- `public final Setting<Integer> localRepairMaxNodes = new Setting<>(6000);`
- `public final Setting<Long> localRepairTimeoutMS = new Setting<>(40L);`
- `public final Setting<Integer> stuckWatchdogTicks = new Setting<>(25);` (`RUNNING`-state stagnation threshold in ticks; `0` disables)

---

## 2. Detailed Unit Designs

### Unit A — Data-Oriented A\* Core

#### A.1 SoA `NodeArena`, 8×4×8 Cells & $O(1)$ Path Assembly (`NodeArena.java`, `AbstractNodeCostSearch.java`, `Path.java`, `Moves.java`)
- **Problem:**
  1. [AbstractNodeCostSearch.java:55-63](../../../src/main/java/baritone/pathing/calc/AbstractNodeCostSearch.java) allocates ~64-byte [PathNode](../../../src/main/java/baritone/pathing/calc/PathNode.java) heap objects inside 8 KiB `16×8×16` (`PathNode[2048]`) cells (87–99% null on surface and tunnels).
  2. [Path.java:162-183](../../../src/main/java/baritone/pathing/calc/Path.java) re-runs up to 22 `Moves.apply0()` calls per step in `runBackwards()`.
- **Design:**
  - Create package-private `NodeArena` under `baritone.pathing.calc`:
    - **Slab allocation:** Fixed-size slabs of `SLAB_SIZE = 1 << 14` (`16,384` nodes/slab; `slabIdx = nodeId >>> 14`, `off = nodeId & 0x3FFF`) stored in `AtomicReferenceArray<Slab>` (`MAX_SLABS = 1024` → up to `16.7M` nodes; zero array-copy stalls on growth; JMM-safe happens-before publication for concurrent main-thread reads).
    - **Per-`Slab` `final` primitive arrays:**
      - `final int[] x, y, z, prevId;` (`prevId` initialized to `-1`)
      - `final double[] g, h;` (`g` initialized to `ActionCosts.COST_INF`)
      - `final byte[] moveOrd;` (`Moves.ordinal()` `0..21`, `-1` for start/none)
      - `final byte[] prevDir;` (`0..7` horizontal octant N/NE/E/SE/S/SW/W/NW, `-1` for vertical/start)
      - `final int[] closedIter;` (`0` = never closed; equals `searchIter` iff closed in the current ARA\* pass)
      - `final byte[] flags;` (`FLAG_IN_INCONS = 1` for ARA\* `INCONS` membership)
      - `final float[] favor;` (allocated only if `isFavoring == true`, else `null`; `0f` = uncomputed)
    - **8×4×8 spatial cells:** `CELL_BITS_X = 3`, `CELL_BITS_Y = 2`, `CELL_BITS_Z = 3`, `CELL_SIZE = 256` (`int[256]` = 1 KiB). Cells store `nodeId + 1` so `0` means empty with zero `Arrays.fill(-1)` initialization cost on fresh arrays.
    - **Collision-free 64-bit cell key:**
      ```java
      long cellKey = ((long) ((x >> 3) & 0x3FFFFFF) << 38)
              | ((long) ((z >> 3) & 0x3FFFFFF) << 12)
              | ((y >> 2) & 0xFFF);
      ```
      26 bits X (`±268M` blocks), 26 bits Z (`±268M` blocks), 12 bits Y (`±8192` blocks — safe for custom datapack world heights).
    - **4-entry cell cache:** 4 parallel register fields `(cellKey0..3, cell0..3)` checked inline before `Long2ObjectOpenHashMap<int[]>` lookup, updated round-robin (`cacheCursor = (cacheCursor + 1) & 3`) on miss so cardinal and vertical neighbors hit cache without thrashing.
    - **`getOrCreateNode(int x, int y, int z, Goal goal)`:** Returns existing `nodeId` or allocates `nodeId = size++` in the current slab, computes `h = goal.heuristic(x, y, z)` (throwing `IllegalStateException` on `Double.isNaN(h)` as before), initializes `g = COST_INF`, `prevId = -1`, `moveOrd = -1`, `prevDir = -1`, `closedIter = 0`, `flags = 0`, `favor = 0f` (if favoring).
  - **Thread-safe live queries on `AbstractNodeCostSearch`:**
    - Publish `volatile int startNodeId = -1`, `volatile int mostRecentNodeId = -1`, `volatile int numNodesCreated = 0`, and `AtomicIntegerArray bestSoFarIds` (initialized to `-1`).
    - `bestPathSoFar()` and `pathToMostRecentNodeConsidered()` walk `arena.prevId(id)` using Floyd tortoise-and-hare cycle detection + `maxSteps = Math.max(1024, numNodesCreated + 16)` and build `Path` directly from primitive `BetterBlockPos[]`, `double[] nodeCosts`, and `byte[] moveOrds` (zero `PathNode` allocations).
    - Add zero-allocation `public boolean bestPathContains(int x, int y, int z)` (and `bestPathContains(BetterBlockPos pos)`) that walks `bestSoFarIds`'s qualifying node's `prevId` chain (skipping index 0 just like `PathExecutor.shouldPause()`'s `subList(1, size)`, or checking the full chain for `PathingBehavior`) with Floyd cycle detection + `maxSteps` cap, eliminating per-tick `Path` list allocations on the main thread.
  - **$O(1)$ direct `Movement` assembly in `Path`:**
    - Replace `List<PathNode> nodes` in [Path.java](../../../src/main/java/baritone/pathing/calc/Path.java) with `double[] nodeCosts` and `byte[] moveOrds`.
    - Add `Moves.createMovement(CalculationContext context, BetterBlockPos src, BetterBlockPos dest)` (package-private/public helper on `Moves`) that directly instantiates the movement from `(ordinal, src, dest)`:
      - `DOWNWARD` → `new MovementDownward(baritone, src, dest)`
      - `PILLAR` → `new MovementPillar(baritone, src, dest)`
      - `TRAVERSE_*` → `new MovementTraverse(baritone, src, dest)`
      - `ASCEND_*` → `new MovementAscend(baritone, src, dest)`
      - `DESCEND_*` → `dest.y == src.y - 1 ? new MovementDescend(baritone, src, dest) : new MovementFall(baritone, src, dest)`
      - `DIAGONAL_*` → `new MovementDiagonal(baritone, src, dir1, dir2, dest.y - src.y)`
      - `PARKOUR_*` → `MovementParkour.create(baritone, src, Math.abs(dest.x - src.x) + Math.abs(dest.z - src.z), dir, dest.y > src.y)` (add static factory on `MovementParkour`)
    - In `Path.assembleMovements()`: if `moveOrds[i + 1] >= 0`, instantiate via `Moves.values()[moveOrds[i + 1]].createMovement(context, src, dest)`, compute `calcCost = move.calculateCost(context)`; if `calcCost < COST_INF`, call `move.override(Math.min(calcCost, nodeCostDiff))` and accept; otherwise fall back to `runBackwards(src, dest, nodeCostDiff)` (which also handles the synthetic `realStart` hop where `moveOrd == -1`).

#### A.2 4-ary Lazy-Deletion Primitive Heap (`Primitive4AryHeap.java`)
- **Problem:** [BinaryHeapOpenSet.java:81-141](../../../src/main/java/baritone/pathing/calc/openset/BinaryHeapOpenSet.java) writes `heapPosition` to random heap objects on every sift step and has no `(f, -g)` tie-breaking, causing wide flat-terrain diamond expansion.
- **Design:**
  - Create `baritone.pathing.calc.openset.Primitive4AryHeap`:
    - 0-indexed parallel primitive arrays: `double[] keys`, `int[] nodeIds`, `int size`.
    - Parent of `i` is `(i - 1) >>> 2`; children of `i` are `(i << 2) + 1 .. (i << 2) + 4` (all 4 child keys fit inside 32 bytes / half a cache line, cutting tree height in half vs binary heap).
    - `insert(int nodeId, double key)`: doubles arrays if `size == keys.length`, sifts up using only `keys[]` and `nodeIds[]` (zero random-memory `heapPosition` writes).
    - `removeLowestNodeId()` & `peekMinKey()`: unrolled 4-child minimum selection in `siftDown`.
    - `clear()`: sets `size = 0` in $O(1)$ (no array zeroing needed for primitives; reusable across ARA\* passes and pooled across searches).
  - **Lazy deletion + `(f, -g)` tie-breaking:**
    - Heap key formula: `key(id, w) = (g[id] + w * h[id]) + TIE_EPS * h[id]` where `TIE_EPS = 1e-9`.
      - When two nodes have equal `f = g + w * h` (even up to `~1e-13` ULP addition-order noise on flat terrain), smaller `h` (equivalently larger `g`) wins by `~3.56e-9`, collapsing flat diamonds to straight rays.
      - Perturbation is `< 1e-5` even at `h = 10,000` (`1000×` smaller than `MIN_IMPROVEMENT = 0.01`).
    - On relaxation, push `(neighborId, key)` without touching old heap entries.
    - On pop, read `poppedKey = openSet.peekMinKey()`, `id = openSet.removeLowestNodeId()`; skip if `arena.isClosed(id, searchIter)` or `poppedKey > expectedKey(id, weight) + 1e-12`.
  - Retain [BinaryHeapOpenSet](../../../src/main/java/baritone/pathing/calc/openset/BinaryHeapOpenSet.java) and [IOpenSet](../../../src/main/java/baritone/pathing/calc/openset/IOpenSet.java) untouched for API compatibility and [OpenSetsTest](../../../src/test/java/baritone/pathing/calc/openset/OpenSetsTest.java).

#### A.3 21-Bit `IBlockStateFlags` & `PrecomputedData` Expansion (`IBlockStateFlags.java`, `MixinBlockStateBase.java`, `PrecomputedData.java`, `MovementHelper.java`)
- **Design:**
  - Change [IBlockStateFlags](../../../src/main/java/baritone/utils/accessor/IBlockStateFlags.java) and [MixinBlockStateBase](../../../src/launch/java/baritone/launch/mixins/MixinBlockStateBase.java) field `baritone$pathingFlags` from `int` to `long`:
    - High 32 bits: `generation` (`(int) (word >>> 32)`).
    - Low 32 bits: `flags` (`(int) word`).
  - Expand [PrecomputedData](../../../src/main/java/baritone/pathing/precompute/PrecomputedData.java) bit layout from 9 bits to **21 bits**:
    - Bits `0..8` (unchanged): `COMPLETED_MASK`, `FULLY_PASSABLE_MAYBE_MASK`, `FULLY_PASSABLE_MASK`, `CAN_WALK_THROUGH_MAYBE_MASK`, `CAN_WALK_THROUGH_MASK`, `CAN_WALK_ON_MAYBE_MASK`, `CAN_WALK_ON_MASK`, `CAN_PLACE_AGAINST_MASK`, `NEVER_BREAK_MASK`.
    - Bits `9..20` (new):
      - `9`: `IS_WATER_MASK` (`MovementHelper.isWater(state)`)
      - `10`: `IS_LAVA_MASK` (`MovementHelper.isLava(state)`)
      - `11`: `IS_LIQUID_MASK` (`!state.getFluidState().isEmpty()`)
      - `12`: `AVOID_WALKING_INTO_MASK` (`MovementHelper.avoidWalkingInto(state)` — depends on `allowWalkOnMagmaBlocks`, already snapshotted by `PrecomputedData`)
      - `13`: `IS_CLIMBABLE_MASK` (`MovementHelper.isClimbable(block)`)
      - `14`: `IS_FALLING_MASK` (`block instanceof FallingBlock`)
      - `15`: `IS_BOTTOM_SLAB_MASK` (`MovementHelper.isBottomSlab(state)`)
      - `16`: `IS_WATERLOGGED_SOLID_TOP_MASK` (`MovementHelper.isWaterloggedSolidTop(state)`)
      - `17`: `IS_REPLACEABLE_MASK` (`block instanceof AirBlock || block == Blocks.LARGE_FERN || block == Blocks.TALL_GRASS || (!(block instanceof SnowLayerBlock) && state.canBeReplaced())`)
      - `18`: `IS_REPLACEABLE_MAYBE_MASK` (`block instanceof SnowLayerBlock`)
      - `19`: `IS_FROST_WALKER_TARGET_MASK` (`state == FrostedIceBlock.meltsInto() && state.getValue(LiquidBlock.LEVEL) == 0`)
      - `20`: `IS_DOOR_MASK` (`block instanceof DoorBlock`)
  - Make `public int flags(BlockState state)` public on `PrecomputedData` along with fast helpers (`canWalkOn(bsi, x, y, z, state, flags)`, `canWalkThrough(bsi, x, y, z, state, flags)`, `fullyPassable(bsi, x, y, z, state, flags)`, `isReplaceable(bsi, x, y, z, state, flags)`), so callers with a fetched flag word perform single-cycle bitmask tests with zero repeated `getFluidState()` / `instanceof` / `isFaceSturdy()` calls.
  - Reorder [MovementHelper.getMiningDurationTicks0](../../../src/main/java/baritone/pathing/movement/MovementHelper.java): check `context.precomputedData.neverBreak(...)` and `double strVsBlock = context.toolSet.getStrVsBlock(state); if (strVsBlock <= 0) return COST_INF;` **before** running the 5-neighbor `avoidAdjacentBreaking(...)` block fetches (immediately rejecting bedrock/unmineable blocks with zero neighbor lookups).

#### A.4 Pooled Search Caches & Flattened `MoveExpander` (`SearchCachePool.java`, `MoveExpander.java`, `CalculationContext.java`, `BlockStateInterface.java`)
- **Problem:**
  1. [CalculationContext.claimSearchCaches()](../../../src/main/java/baritone/pathing/movement/CalculationContext.java) and [BlockStateInterface.claimCache()](../../../src/main/java/baritone/utils/BlockStateInterface.java) allocate ~2.75 MB of fresh arrays per search.
  2. `bsi.get0()` and `MovementHelper.getMiningDurationTicks()` call `Thread.currentThread()` >125× per expanded node.
  3. [AStarPathFinder.java:108-197](../../../src/main/java/baritone/pathing/calc/AStarPathFinder.java) runs a megamorphic 22-way `Moves` enum loop that re-fetches center and cardinal columns up to 22× per node.
- **Design:**
  - Create `baritone.pathing.calc.SearchCachePool` (bounded lock-free `ConcurrentLinkedQueue<SearchBuffers>` capped at 2 pooled instances):
    - Each `SearchBuffers` bundle holds:
      - `long[] bsiKeys = new long[1 << 16]`, `BlockState[] bsiVals = new BlockState[1 << 16]`
      - `long[] miningKeys = new long[1 << 16]`, `long[] miningKeysFalling = new long[1 << 16]`
      - `double[] miningVals = new double[1 << 16]`, `double[] miningValsFalling = new double[1 << 16]`
      - `Primitive4AryHeap openSet` (cleared in $O(1)$ on acquire)
      - `IntArrayList inconsList` (reusable primitive list for ARA\* `INCONS`)
    - Checked out at the start of `AbstractNodeCostSearch.calculate()`, `Arrays.fill(keys, -1L)` on the 3 key arrays (~0.12 ms total), and returned in `finally` (keeping `NodeArena`'s `AtomicReferenceArray<Slab>` strictly per-search instance so a concurrent `PathRenderer` calling `bestPathSoFar()` on a just-finished search can never observe slabs recycled by a subsequent search; `bsiVals` holds only immutable registry `BlockState` singletons and leaks zero chunks).
    - Also wire `CalculationContext.claimSearchCaches(SearchBuffers)` / `releaseSearchCaches()` so existing `Movement*.cost()` callers still get pooled caches when invoked from the search thread.
  - **Zero `Thread.currentThread()` hot path:**
    - Add `public BlockState getFast(int x, int y, int z, long[] cacheKeys, BlockState[] cacheVals)` on [BlockStateInterface](../../../src/main/java/baritone/utils/BlockStateInterface.java) (identical hashing logic to `get0()`, no `Thread.currentThread()` check because `SearchBuffers` is exclusively owned by the active search call).
    - Add `getMiningDurationTicksFast(CalculationContext context, SearchBuffers buf, int x, int y, int z, BlockState state, int flags, boolean includeFalling)` using `buf.miningKeys*` / `buf.miningVals*` and the already-loaded `flags` word, with zero `Thread.currentThread()` checks.
  - **Flattened `MoveExpander` (`baritone.pathing.calc.MoveExpander`):**
    - Replaces the megamorphic `for (Moves moves : allMoves)` loop with a concrete, C2-inlinable `expandNode(...)` invoking a direct callback/inline relaxation method on `AStarPathFinder`:
      1. **Center column loaded once:** Fetch `srcDown (x,y-1,z)`, `srcFeet (x,y,z)`, `srcHead (x,y+1,z)`, `srcUp2 (x,y+2,z)` and their 21-bit flag words `fSrcDown`, `fSrcFeet`, `fSrcHead`, `fSrcUp2`. Precompute once: `srcDownClimbable`, `srcDownBottomSlab`, `srcStandingOnBlock`, `srcInWater`, `srcOnSoulSand`, `srcOnMagma`.
      2. **Vertical moves:**
         - `DOWNWARD` (`Moves.DOWNWARD.ordinal()`): gated on `context.allowDownward && y - 1 >= minY`.
         - `PILLAR` (`Moves.PILLAR.ordinal()`): gated on `y + 1 <= maxY`.
      3. **4 Cardinal directions** (`NORTH (0,-1)`, `SOUTH (0,1)`, `EAST (1,0)`, `WEST (-1,0)`):
         - Check `(destX >> 4 != x >> 4 || destZ >> 4 != z >> 4) && !context.isLoaded(destX, destZ)` **once** per cardinal direction (incrementing `numEmptyChunk` by the count of non-dynamicXZ moves skipped in that direction — 3: `TRAVERSE`, `ASCEND`, `DESCEND` — preserving exact `pathingMaxChunkBorderFetch` semantics!).
         - Check `worldBorder.entirelyContains(destX, destZ)` **once** per cardinal direction.
         - Fetch cardinal column `cDown (destX,y-1,destZ)`, `cFeet (destX,y,destZ)`, `cHead (destX,y+1,destZ)` and their flag words **once**, storing all 4 cardinal `(cFeet, cHead, cDown)` states + flags in local slots to reuse in diagonals!
         - Evaluate `TRAVERSE`, `ASCEND` (if `y + 1 <= maxY`), and `DESCEND`/`FALL` (if `y - 1 >= minY`) sharing those fetched states and flags.
      4. **4 Diagonal directions** (`NE (+1,-1)`, `NW (-1,-1)`, `SE (+1,+1)`, `SW (-1,+1)`):
         - Check chunk-loaded (incrementing `numEmptyChunk` by 1 if unloaded) and `worldBorder` once per diagonal.
         - Reuse center `srcDown`/`srcFeet` and the already-fetched cardinal corner states `(x+dx, y, z)` / `(x, y, z+dz)`!
      5. **4 Parkour directions** (gated **once** outside the loop):
         - Skip all 4 parkour checks immediately if `!context.allowParkour || (!context.allowJumpAtBuildLimit && y >= maxY) || srcDownClimbable || srcDownBottomSlab || srcDown.getBlock() instanceof StairBlock || (srcInWater || (fSrcFeet & IS_LIQUID_MASK) != 0) || (context.assumeWalkOnWater && (fSrcDown & IS_LIQUID_MASK) != 0 && (fSrcDown & IS_WATERLOGGED_SOLID_TOP_MASK) == 0)`.
         - Otherwise evaluate N/S/E/W parkour reusing `fSrcUp2` and the cardinal adjacent states `(x+dx, y-1..y+1, z+dz)`!
    - Preserves **100% exact cost parity** with `MovementTraverse.cost`, `MovementAscend.cost`, `MovementDescend.cost`, `MovementDiagonal.cost`, `MovementDownward.cost`, `MovementPillar.cost`, and `MovementParkour.cost` — including all `CalculationContext` subclass overrides (`costOfPlacingAt`, `breakCostMultiplierAt`, `isPossiblyProtected`).

---

### Unit B — Search Intelligence, Spatial Goals & Cost Alignment

#### B.1 Anytime Repairing A\* (ARA\*) (`AStarPathFinder.java`)
- **Problem:** Unweighted A\* (`f = g + h`, with `h` based on sprint cost `3.563`) flood-fills 3D space whenever real movement costs exceed `3.563` (mining, swimming, bridging, climbing), relying on passive 7-coefficient fallback stubs (`COEFFICIENTS = {1.5..10}`) when `primaryTimeoutMS` expires.
- **Design:**
  - **Activation:** Enabled when `Baritone.settings().useAraStar.value` is `true`, `araInitialWeight > 1.0`, and the goal has a non-negative heuristic (automatically fall back to single-pass `w = 1.0` when `goal instanceof GoalInverted || goal instanceof GoalRunAway || startH < 0 || slowPath` so inverted/retreat goals and debug `slowPath` behave predictably).
  - **Weight schedule:** Build monotonically decreasing schedule from `w0 = Math.max(1.0, Baritone.settings().araInitialWeight.value)`:
    - If `w0 > 1.35`: `{w0, 1.35, 1.15, 1.0}`
    - Else if `w0 > 1.15`: `{w0, 1.15, 1.0}`
    - Else: `{w0, 1.0}`
  - **Pass execution (`improvePath(double weight, long deadline)`):**
    - Increment `searchIter++` ($O(1)$ closed-set reset — no sweeping of `NodeArena`!).
    - While `!openSet.isEmpty() && numEmptyChunk < pathingMaxChunkBorderFetch && !cancelRequested`:
      - Every 64 expansions (`(numNodes & 63) == 0`), check `System.currentTimeMillis()` against `deadline` (before first goal: `failureTimeoutTime` if `failing`, else `primaryTimeoutTime`; after first goal: `refineDeadline`).
      - Pop minimum valid (non-closed, non-stale) node `currentId` with `poppedF = g[id] + weight * h[id]`.
      - **Upper-bound pruning:** If `incumbentCost < Double.POSITIVE_INFINITY && poppedF >= incumbentCost - minimumImprovement`, the current `weight` pass is complete (break loop!).
      - Mark `arena.setClosed(currentId, searchIter)`. Publish `mostRecentNodeId = currentId`.
      - If `goal.isInGoal(cx, cy, cz)`:
        - If `g[currentId] < incumbentCost`: update `incumbentCost = g[currentId]`, `incumbentGoalId = currentId`, snapshot the incumbent path chain (`int[] snapX, snapY, snapZ`, `double[] snapG`, `byte[] snapMoveOrd`) so subsequent refinement passes can never corrupt the valid incumbent if interrupted mid-rewire!
        - Set `failing = false`; break out of `improvePath`.
      - Expand `currentId` via `MoveExpander`:
        - On edge improvement (`g[neighbor] - tentativeG > minimumImprovement`):
          - Update `prevId[neighbor] = currentId`, `moveOrd[neighbor] = moveOrdinal`, `prevDir[neighbor] = outDir`, `g[neighbor] = tentativeG`.
          - Update `bestSoFarIds` (`COEFFICIENTS = {1.5..10}`) exactly as before so partial segments towards unloaded chunks still work seamlessly if no goal is reached.
          - If `arena.isClosed(neighbor, searchIter)`: mark `FLAG_IN_INCONS` and append `neighbor` to `inconsList` (do not re-open during the same pass).
          - Else: if `tentativeG + weight * h[neighbor] < incumbentCost`, push `(neighbor, key(neighbor, weight))` into `openSet`.
  - **Refinement loop between passes:**
    - After pass `k` finds a goal at `now = System.currentTimeMillis()`:
      - If `weight == 1.0` → provably optimal; return incumbent immediately!
      - If first goal found: compute adaptive refinement deadline:
        ```java
        long firstElapsed = Math.max(1L, now - startTime);
        long refineBudget = Math.min(primaryTimeout / 2, Math.max(25L, firstElapsed * 2));
        long refineDeadline = Math.min(primaryTimeoutTime, now + refineBudget);
        ```
      - If `now >= refineDeadline` or `numEmptyChunk >= pathingMaxChunkBorderFetch` or `cancelRequested` → return incumbent immediately!
      - Otherwise advance to `nextWeight = schedule[k + 1]`:
        - Collect all remaining valid non-stale open node IDs + all `inconsList` node IDs (clearing `FLAG_IN_INCONS`), rebuild `openSet` with `key(id, nextWeight)`, skipping any node with `g[id] + nextWeight * h[id] >= incumbentCost - minimumImprovement` (and skipping any node with `g[id] + h[id] >= incumbentCost - minimumImprovement` — admissible lower-bound pruning!).
        - If rebuilt `openSet` is empty → incumbent is already provably optimal; return incumbent immediately!
  - **No goal reached fallback:** If `incumbentGoalId == -1`, return `bestSoFar(true, numNodes)` using `COEFFICIENTS` exactly as before (returning empty on cancellation).
  - **Optional `maxNodes` cap:** Add a `private final int maxNodes` field (default `Integer.MAX_VALUE`, set to `localRepairMaxNodes` for Unit C's local repair searches) checked in the search loop.

#### B.2 Turn Penalty (`AStarPathFinder.java`, `MoveExpander.java`, `Settings.java`)
- **Problem:** On flat terrain, zig-zag staircases (`N, E, N, E`) have identical cost to straight runs (`N, N, E, E`), causing jerky movement and breaking `SprintJump` / `headHitters` runways.
- **Design:**
  - Map the 8 horizontal directions to octant bytes `0..7` (`N=0, NE=1, E=2, SE=3, S=4, SW=5, W=6, NW=7`); vertical moves (`DOWNWARD`, `PILLAR`) carry `-1` (preserving or resetting `prevDir` to `-1`).
  - Snapshot `double turnPenalty = Math.max(0.0, Baritone.settings().turnPenalty.value);` at search start.
  - When expanding a horizontal move with heading `outDir >= 0` from `currentId`:
    - If `turnPenalty > 0 && prevDir >= 0 && prevDir != outDir`:
      - Compute octant angular delta `int diff = Math.abs(outDir - prevDir); if (diff > 4) diff = 8 - diff;`.
      - Add `turnPenalty * (diff == 1 ? 0.5 : 1.0)` (45° turn pays `0.5 * turnPenalty = 0.1` ticks; ≥90° turn pays `1.0 * turnPenalty = 0.2` ticks) to `actionCost` (before `favor` multiplication, or after — adding before `tentativeG` ensures strictly positive `actionCost`).
  - **Compatibility with `Path.postProcess()`:** Because `Path.assembleMovements()` sets `move.override(Math.min(calcCost, nodeCostDiff))` and `nodeCostDiff >= calcCost`, `Movement.getCost()` continues to store the exact movement cost `calcCost`, so `PathExecutor.maxCostIncrease` is completely unaffected.

#### B.3 Spatial KD-Tree + Collision-Free `LongOpenHashSet` for `GoalComposite` (`GoalComposite.java`, `ISpatialGoal.java`, `GoalBlock.java`, `GoalTwoBlocks.java`, `GoalGetToBlock.java`, `GoalNear.java`, `GoalXZ.java`, `BuilderProcess.java`, `MineProcess.java`)
- **Problem:** [GoalComposite.java:41-58](../../../src/api/java/baritone/api/pathing/goals/GoalComposite.java) iterates all $G$ sub-goals linearly on every `heuristic()` and `isInGoal()` call ($O(G)$ per node for `MineProcess`, `BuilderProcess`, `FarmProcess`, `ExploreProcess`).
- **Critical Correctness Invariant:** [BuilderProcess.GoalPlace](../../../src/main/java/baritone/process/BuilderProcess.java) and [BuilderProcess.GoalAdjacent](../../../src/main/java/baritone/process/BuilderProcess.java) override `heuristic()` to add `this.y * 100.0`, so geometric distance alone is NOT an admissible lower bound unless the tree also tracks `minBias`!
- **Design:**
  - Add package-public API interface `baritone.api.pathing.goals.ISpatialGoal` (optional opt-in for spatial indexing — non-implementing external `Goal`s automatically fall back to exact linear scan):
    - `int spatialMinX()`, `spatialMaxX()`, `spatialMinY()`, `spatialMaxY()`, `spatialMinZ()`, `spatialMaxZ()` (bounding box of the zero-distance core: e.g., `[x,x]×[y,y]×[z,z]` for `GoalBlock`/`GoalNear`, `[x,x]×[y-1,y]×[z,z]` for `GoalTwoBlocks`/`GoalGetToBlock`/`GoalBreak`/`GoalAdjacent`, `[x,x]×[y-2,y]×[z,z]` for `GoalThreeBlocks`).
    - `double spatialHeuristicBias()` (`0.0` default; `this.y * 100.0` for `GoalPlace` and `GoalAdjacent`).
    - `int spatialMaxRadiusSq()` (`-1` for exact-point goals; `rangeSq` for `GoalNear`).
    - `int exactGoalPointEstimate()` & `void forEachExactGoalPoint(LongConsumer serializedPosConsumer)`: emits `BetterBlockPos.serializeToLong(px, py, pz)` for every `(px, py, pz)` satisfying `isInGoal` (used only when `spatialMaxRadiusSq() < 0`). `GoalBlock` emits 1 point; `GoalTwoBlocks` emits 2; `GoalThreeBlocks` emits 3; `GoalGetToBlock` iterates its 12 candidate offsets and emits each where `this.isInGoal(px, py, pz)` is true (automatically respecting `GoalBreak` and `GoalAdjacent` overrides without `src/api` needing to know about `src/main` subclasses!).
    - `boolean isSpatialIndexable()` (returns `true` ONLY when `getClass()` matches the exact known class, or overridden deliberately by subclasses like `GoalBreak`/`GoalAdjacent`/`GoalPlace`/`GoalThreeBlocks`! This guarantees an arbitrary user subclass overriding `heuristic()` on `GoalBlock` is NEVER mis-indexed!).
  - Implement `ISpatialGoal` on:
    - `GoalBlock`, `GoalTwoBlocks`, `GoalGetToBlock`, `GoalNear` (in `src/api`),
    - `BuilderProcess.GoalBreak`, `BuilderProcess.GoalAdjacent`, `BuilderProcess.GoalPlace`, and `MineProcess.GoalThreeBlocks` (in `src/main`).
  - Inside [GoalComposite](../../../src/api/java/baritone/api/pathing/goals/GoalComposite.java):
    - Preserve `equals`, `hashCode`, `toString`, `goals()`, and 0-arg `heuristic()` identically against `this.goals`.
    - Activate spatial indexing only when `goals.length >= 16` (below 16, keep the flat loop).
    - Partition `goals` in the constructor into:
      1. **3D KD-Tree** (`spatial3D` goals): compact array-backed binary KD-tree (leaf size 8) splitting along the widest `(X, Y, Z)` extent. Each node stores `(minX, maxX, minY, maxY, minZ, maxZ, minBias, maxRadiusSq)`.
         - **Provably admissible lower bound** at `(x, y, z)`:
           ```java
           int dx = x < minX ? minX - x : (x > maxX ? x - maxX : 0);
           int dz = z < minZ ? minZ - z : (z > maxZ ? z - maxZ : 0);
           int dy = y < minY ? y - minY : (y > maxY ? y - maxY : 0);
           double lb = minBias + GoalBlock.calculate(dx, dy, dz);
           ```
           Visit nearer child first; prune any subtree with `lb >= bestSoFar`.
         - **Exact $O(1)$ `isInGoal(x, y, z)`:** For point-like 3D goals (`spatialMaxRadiusSq() < 0`, coords within `BetterBlockPos.serializeToLong` 26/12/26-bit bounds `|x|,|z| < (1 << 25)` and `|y| < (1 << 11)`, and total `exactGoalPointEstimate() <= 100_000`), insert every point emitted by `forEachExactGoalPoint(...)` into a `LongOpenHashSet exactPoints3D` (100% collision-free; any out-of-range coordinate goal falls back to `unindexedGoals`). For `GoalNear` goals (`spatialMaxRadiusSq() >= 0`), query the 3D KD-tree pruning subtrees whose squared distance to AABB exceeds `maxRadiusSq`!
      2. **2D KD-Tree + `LongOpenHashSet`** (`GoalXZ` exact class): 2D array-backed KD-tree over `(x, z)` with `GoalXZ.calculate(dx, dz)` AABB lower bound, plus `LongOpenHashSet exactPoints2D` keyed by `(((long) x) << 32) | (z & 0xFFFFFFFFL)` for $O(1)$ `isInGoal`.
      3. **Fallback array** (`unindexedGoals`): any remaining custom/unrecognized `Goal`s (e.g., `JankyGoalComposite`, `GoalYLevel`, external mod goals) evaluated linearly.
  - **Guarantee:** Returns **bit-for-bit identical** `isInGoal()` and `heuristic()` (within IEEE-754 identity) to the original linear scan on every possible `GoalComposite`.

#### B.4 `ActionCosts.distanceToTicks` Off-by-1 Fix & `GoalYLevel` Alignment (`ActionCosts.java`, `ActionCostsTest.java`)
- **Problem:** [ActionCosts.java:88-102](../../../src/api/java/baritone/api/pathing/movement/ActionCosts.java) starts `tickCount = 0` where `velocity(0) == 0.0`, adding 1 full phantom zero-displacement tick to every `FALL_N_BLOCKS_COST[i]` ($i \ge 1$), `FALL_1_25_BLOCKS_COST`, and `FALL_0_25_BLOCKS_COST`.
- **Fix:**
  - Start the integration loop at `int tickCount = 1;` and return `(tickCount - 1) + tmpDistance / fallDistance;` when `tmpDistance <= fallDistance` (retaining `if (distance == 0) return 0;`).
  - Resulting constants:
    - `FALL_1_25_BLOCKS_COST`: `6.23440` → `5.23440`
    - `FALL_0_25_BLOCKS_COST`: `3.07100` → `2.07100`
    - `JUMP_ONE_BLOCK_COST`: unchanged at `3.16340`
    - `FALL_N_BLOCKS_COST[1]`: `5.61472` → `4.61472`
    - `FALL_N_BLOCKS_COST[2]`: `7.78808` → `6.78808`
    - `GoalYLevel.calculate` (`FALL_N_BLOCKS_COST[2] / 2 * dy`): automatically tightens from `3.89404/block` to `3.39404/block`, making it strictly admissible for all dry falls up to 3 blocks (`(WALK_OFF + FALL[3]) / 3 = 4.058`) while preserving strong vertical guidance during staircasing/mining (unlike `FALL_N_BLOCKS_COST[dy]` which would collapse to `0.36/block` and cause horizontal flood-fill).
  - Update [ActionCostsTest.java](../../../src/test/java/baritone/pathing/movement/ActionCostsTest.java) so `ticksToBlocks()` integrates starting at `tick = 1` (`velocity(tick + 1)`) and asserts the corrected constants (`5.23440`, `2.07100`, `3.16340`).

---

### Unit C — Execution Engine, Dynamic Local Repair & `SprintJump` Optimization

#### C.1 Loaded-Chunk `maxCostIncrease` & Self-Modified-Block Tracking (`PathExecutor.java`)
- **Problem:** [PathExecutor.java:215](../../../src/main/java/baritone/pathing/path/PathExecutor.java) gates `maxCostIncrease` behind `!movement.calculatedWhileLoaded()`, which is always `false` for loaded-chunk paths — leaving Baritone blind when an external block (obsidian, cobble, flowing lava, falling gravel) appears on a loaded movement.
- **Design:**
  - Add `public BlockPos getPositionToPlace() { return positionToPlace; }` on [Movement](../../../src/main/java/baritone/pathing/movement/Movement.java) (since `positionToPlace` is `protected` in `baritone.pathing.movement`, whereas `PathExecutor` is in `baritone.pathing.path`).
  - Add a bounded `LongOpenHashSet selfModifiedBlocks` (and parallel `LongArrayFIFOQueue selfModifiedOrder` capped at 256 entries) on [PathExecutor](../../../src/main/java/baritone/pathing/path/PathExecutor.java), keyed by `BetterBlockPos.serializeToLong(x, y, z)`.
  - Whenever `pathPosition` advances past a completed movement (or when `onTick()` records a movement finishing `SUCCESS` / skipping forward), record every block in that movement's `toBreakAll()` and `getPositionToPlace()` (if non-null) into `selfModifiedBlocks` (evicting oldest entries past 256).
  - Add helper `boolean isSelfModified(Movement m)`: checks whether `m.toBreakAll()`, `m.getPositionToPlace()`, `m.getSrc().below()`, or `m.getDest().below()` intersects `selfModifiedBlocks`.
  - Update the `maxCostIncrease` check at line `215`:
    ```java
    if (currentCost - currentMovementOriginalCostEstimate > Baritone.settings().maxCostIncrease.value
            && canCancel
            && (!movement.calculatedWhileLoaded() || !isSelfModified(movement))) {
        handleObstacleOrCancel(pathPosition, "Original cost " + currentMovementOriginalCostEstimate + " current cost " + currentCost);
        return true;
    }
    ```
  - Preserve `selfModifiedBlocks` across `trySplice()`, `cutIfTooLong()`, and local repair replacement so self-edited blocks remain recognized.

#### C.2 Async Bounded Local Obstacle Repair (`LocalRejoinGoal.java`, `SplicedPath.java`, `PathingBehavior.java`, `PathExecutor.java`)
- **Problem:** When a single block changes ahead on a 300-block path (gravel falls, player places a block, lava spreads), [PathExecutor.java:201-221](../../../src/main/java/baritone/pathing/path/PathExecutor.java) wipes the entire path and stalls for a full 500–2,000 ms replan.
- **Design:**
  - Create `baritone.pathing.path.LocalRejoinGoal implements Goal`:
    - Constructed from `IPath path`, `int rejoinStart` (`Math.min(brokenIdx + 1, path.length() - 1)`), `int rejoinEnd` (`Math.min(brokenIdx + 16, path.length() - 1)`).
    - Stores `Long2IntOpenHashMap posToIndex` (serialized `BetterBlockPos` → highest path index in `[rejoinStart, rejoinEnd]`) and `int[] xs, ys, zs` (at most 16 points).
    - `isInGoal(x, y, z)`: $O(1)$ `posToIndex.containsKey(...)`.
    - `heuristic(x, y, z)`: exact minimum `GoalBlock.calculate` over the `≤ 16` target points.
    - `getRejoinIndex(BetterBlockPos pos)`: returns matched path index in `path`.
  - Add static `SplicedPath.spliceRepair(IPath original, int startPosIdx, IPath repair, int rejoinIdx)` in [SplicedPath.java](../../../src/main/java/baritone/pathing/path/SplicedPath.java):
    - Validates `original.positions().get(startPosIdx).equals(repair.getSrc())` and `original.positions().get(rejoinIdx).equals(repair.getDest())` and `startPosIdx < rejoinIdx`.
    - Builds `positions = original[0..startPosIdx] + repair[1..repair.length()-1] + original[rejoinIdx+1..end]` and `movements = originalMoves[0..startPosIdx-1] + repairMoves[0..repairMoves.size()-1] + originalMoves[rejoinIdx..end-1]`.
    - Preserves `original.getGoal()` and runs `sanityCheck()`.
  - Integrate into [PathingBehavior](../../../src/main/java/baritone/behavior/PathingBehavior.java) & [PathExecutor](../../../src/main/java/baritone/pathing/path/PathExecutor.java):
    - `PathExecutor.handleObstacleOrCancel(int brokenIdx, String reason)`:
      - Attempts `behavior.requestLocalRepair(this, brokenIdx)` when `Baritone.settings().localRepairEnabled.value` is `true` and `brokenIdx < path.length() - 1`.
      - If accepted: clears keys and returns `true` (pausing cleanly while the bounded repair runs).
      - If rejected: logs `reason` and calls `cancel()` as before.
    - `PathingBehavior.requestLocalRepair(PathExecutor exec, int brokenIdx)` (invoked under `pathPlanLock`):
      - Rejects (returning `false` → normal full replan) if:
        - `this.context != null && this.context.getClass() != CalculationContext.class` (preserves schematic/custom protection rules for `BuilderCalculationContext`, `GetToBlockCalculationContext`, `WalkOffCalculationContext`!), OR
        - Anti-thrash guard tripped: `>= 2` local repair attempts within the last `40` ticks (`ticksElapsedSoFar`), OR
        - `repairInProgress != null` (already repairing — keep pausing cleanly and return `true`).
      - Captures `int startIdx = exec.getPosition()`, `BetterBlockPos startPos = exec.getPath().positions().get(startIdx)`, builds `LocalRejoinGoal`, creates fresh `CalculationContext(baritone, true)`, and instantiates `AStarPathFinder` with `maxNodes = Baritone.settings().localRepairMaxNodes.value` (`6000`).
      - Dispatches on `Baritone.getExecutor()` with `timeout = Baritone.settings().localRepairTimeoutMS.value` (`40 ms`, failure `timeout + 20 ms`).
      - While `repairInProgress != null`, `PathingBehavior.tickPath()` holds position (`clearAllKeys()`, `safeToCancel = true`) without advancing `current`.
      - On completion under `synchronized (pathPlanLock)`:
        - Clear `repairInProgress = null`.
        - If `current == exec && !exec.failed() && exec.getPosition() == startIdx && result.getType() == SUCCESS_TO_GOAL && result.getPath().isPresent()`:
          - Splice via `SplicedPath.spliceRepair(exec.getPath(), startIdx, repairPath, rejoinGoal.getRejoinIndex(repairPath.getDest()))`.
          - Replace `current` with a new `PathExecutor` at `pathPosition = startIdx` preserving `selfModifiedBlocks` (and keeping `next` if `current.getPath().getDest().equals(next.getPath().getSrc())`).
        - Else if `current == exec`:
          - Call `exec.cancel()` so the very next tick immediately starts a full ARA\* replan.
      - On `secretInternalSegmentCancel()`, `softCancelIfSafe()`, and `forceCancel()`: cancel and clear `repairInProgress` cleanly.

#### C.3 Velocity / Progress Stuck Watchdog (`PathExecutor.java`)
- **Problem:** [PathExecutor.java:244](../../../src/main/java/baritone/pathing/path/PathExecutor.java) waits `currentMovementOriginalCostEstimate + movementTimeoutTicks` (`100` ticks = 5+ seconds) before escaping a wedged movement.
- **Design:**
  - Track `Vec3 stuckAnchor`, `double bestDistToDestSq`, and `int ticksStuckRunning` on [PathExecutor](../../../src/main/java/baritone/pathing/path/PathExecutor.java) (all reset in `onChangeInPathPosition()`).
  - After `MovementStatus movementStatus = movement.update();`:
    - Only evaluate watchdog when `movementStatus == RUNNING` and `Baritone.settings().stuckWatchdogTicks.value > 0` and `flight == null`.
    - Reset `ticksStuckRunning = 0` whenever:
      - `movementStatus != RUNNING` (never fires while `PREPPING` / mining obsidian or waiting for falling gravel), OR
      - `recalcBP` triggered this tick (a block break/place progressed), OR
      - Player moved `>= 0.15` blocks (`distSq >= 0.0225`) from `stuckAnchor` (updating `stuckAnchor`), OR
      - Squared distance to `movement.getDest()` center improved by `>= 0.10` blocks over `bestDistToDestSq` (updating `bestDistToDestSq`).
    - Otherwise increment `ticksStuckRunning++`.
    - When `ticksStuckRunning > Baritone.settings().stuckWatchdogTicks.value` (`25` ticks = 1.25 s):
      - If `canCancel`: invoke `handleObstacleOrCancel(pathPosition, "Stuck watchdog triggered after " + ticksStuckRunning + " running ticks")`.
      - Else: log and `cancel()`.
  - Keep the existing `movementTimeoutTicks` check as the outer safety net for `PREPPING` / oscillating states.

#### C.4 Per-Tick `PathExecutor` & `MovementFall` Churn Elimination (`PathExecutor.java`, `PathingBehavior.java`, `MovementFall.java`)
- **Fixes:**
  1. [PathExecutor.java:149](../../../src/main/java/baritone/pathing/path/PathExecutor.java): Reuse `behavior.baritone.bsi` (already freshly created each tick with `copyLoadedChunks = false` in `GameEventHandler`, falling back to `new BlockStateInterface(ctx)` only if `null`) instead of allocating `new BlockStateInterface(ctx)` every tick.
  2. [PathExecutor.java:150-168](../../../src/main/java/baritone/pathing/path/PathExecutor.java): Narrow per-tick block-cache invalidation window from `[pathPosition - 10 .. pathPosition + 10]` to `[pathPosition .. Math.min(size, pathPosition + 12)]` (movements behind `pathPosition` are never added to `toBreak`/`toPlace` at line 173 anyway!), mark `recalcBP = true` in `onChangeInPathPosition()`, and skip `resetBlockCache()` for movements that have empty `positionsToBreak` and `positionToPlace == null` (e.g., non-placing `MovementParkour`).
  3. [PathExecutor.java:257-270](../../../src/main/java/baritone/pathing/path/PathExecutor.java): Rewrite `closestPathPos(IPath)` to compare **squared** distances (eliminating `Math.sqrt` inside the inner loop, calling `Math.sqrt` once at return) and probe local window `[Math.max(0, pathPosition - 4) .. Math.min(size - 1, pathPosition + 8)]` first — returning immediately if `bestSq <= MAX_DIST_FROM_PATH * MAX_DIST_FROM_PATH` (avoiding 300-movement full scans on 99.9% of ticks).
  4. [PathingBehavior.java:142-149](../../../src/main/java/baritone/behavior/PathingBehavior.java) & [PathExecutor.java:291-303](../../../src/main/java/baritone/pathing/path/PathExecutor.java): Replace the two per-tick `inProgress.bestPathSoFar()` full `Path` allocations with zero-allocation `inProgress.bestPathContains(...)` checks (`skipFirst = false` in `PathingBehavior`, `skipFirst = true` with `minLen = 3` in `PathExecutor.shouldPause()`).
  5. [MovementFall.java:80-84](../../../src/main/java/baritone/pathing/movement/movements/MovementFall.java): Eliminate per-tick `new CalculationContext(baritone)` allocation in `willPlaceBucket()`. Cache `private Boolean willPlaceBucketCached;` and `private BlockState lastDestStateChecked;` (reset in `reset()`), recomputing only once when starting the fall or if `destState` changes, using `((PathingBehavior) baritone.getPathingBehavior()).secretInternalGetCalculationContext()`.

#### C.5 $O(T)$ `SprintJump` Braking Optimization (`SprintJump.java`)
- **Problem:** [SprintJump.java:227-264](../../../src/main/java/baritone/pathing/path/SprintJump.java) calls `fly(..., BRAKE_THEN_PUSH)` inside every tick of `fly()`, making `jump()` $O(T^2)$ and `plan()` $O(T^2 \cdot M \cdot K \cdot W)$ on the main client thread.
- **Design:**
  - Exploit the exact bang-bang invariant of `SprintJump.fly`: once `throttle` flips from `-1` to `+1`, `committed` stays `true` forever, so every trajectory is uniquely determined by `b` air-brake ticks (`1..b`) followed by push ticks (`b+1..end`).
  - Add `Landing[] precomputeBrakeTable(double s0, double v0)`:
    - Advances tick `0` (takeoff) once, then marches along the single shared brake-prefix (`u = -1`).
    - At each air tick `t = 1..MAX_TICKS`, computes `L[t - 1]` (landing when switching to push at tick `t`):
      - **Flat-runway $O(1)$ fast path** (when `allFloorsZero` and `v >= 0`): flat jumps land at exact tick `FLAT_LAND_TICK = 11` (`ticks = 12`, `apex = 1.252203352512`), so remaining `rem = FLAT_LAND_TICK - tick + 1` ticks of pushing yield `s_land = s + v * PUSH_V_COEFF[rem] + PUSH_ACCEL_DIST[rem]` and `v_land = v * PUSH_V_END[rem] + PUSH_ACCEL_END[rem]` in $O(1)$ (precomputed static tables, exact to `1e-15`), verifying `highest(s_land) != Double.POSITIVE_INFINITY`!
      - **General stepped-runway path**: calls non-recursive `finishPush(s, v, y, vy, apex, tick)` directly ($O(T)$ per `b`, zero nested `fly()` recursion).
    - If the brake prefix lands at tick `t`, appends that landing; if the brake prefix hits a wall or `MAX_TICKS` without landing, appends a `null` sentinel entry so `lookupBrakeTable` reproduces `null` identically.
  - Add `static Landing lookupBrakeTable(Landing[] table, double target)`:
    - If `Double.isNaN(target)` → `return table[0]`.
    - Scan `b = 0 .. table.length - 2`: first index where `table[b + 1] != null && table[b + 1].s() < target` returns `table[b]`; else returns `table[table.length - 1]`.
  - In `choose(s, v, margins, chain)`:
    - Precompute `Landing[][] tables` **once** per margin (only 3 tables for `MARGINS = {0.85, 1.0, 1.15}` — lazily computing `tables[1..2]` only if `tables[0]` succeeds, or computing on demand for `NaN` first and caching for all `k = floors.length - 1 .. 1`!).
    - Reuse the already-computed `margin == 1.0` table entry inside `chains(...)` instead of re-simulating `jump(s, v, target)`.
  - Keep `steer(ctx)` using a single direct `fly(..., BRAKE_THEN_PUSH)` call (1× $O(T)$ per game tick while airborne, <0.5 µs).
  - **Guarantee:** 100% mathematically identical trajectories and target selections to original `SprintJump` across all flat, uphill, downhill, diagonal, wall-clipping, and chained runways.

---

## 3. Verification & Testing Strategy

### Automated Unit Tests (under `src/test/java/baritone/`)
1. **`NodeArenaAndHeapTest`** (`baritone.pathing.calc`):
   - Verify `NodeArena` allocates seamlessly across slab boundaries (`> 20,000` nodes), retrieves identical node IDs from 8×4×8 cells across negative X/Z and extreme Y (`-2048`..`+2048`), and exercises 4-entry cell cache eviction.
   - Verify `Primitive4AryHeap` matches sorted order across random insert/remove workloads (`1..10,000`), handles lazy stale-entry skipping cleanly, and breaks equal-`f` ties in favor of smaller `h` (larger `g`) even with `1e-13` ULP noise.
2. **`PrecomputedDataFlagsTest`** (`baritone.pathing.precompute`):
   - Bootstrapping MC `26.3`, verify every one of the 21 flag bits in `PrecomputedData` (`IS_WATER`, `IS_LAVA`, `IS_LIQUID`, `AVOID_WALKING_INTO`, `IS_CLIMBABLE`, `IS_FALLING`, `IS_BOTTOM_SLAB`, `IS_WATERLOGGED_SOLID_TOP`, `IS_REPLACEABLE`, `IS_REPLACEABLE_MAYBE`, `IS_FROST_WALKER_TARGET`, `IS_DOOR`, plus original 9 bits) matches `MovementHelper` across representative block states (air, stone, water, flowing water, lava, top/bottom/double slab, waterlogged top slab, ladder, vine, gravel, oak door, snow layer 1 & 4, soul sand, magma block, sweet berry bush, powder snow, frosted ice target) and invalidates cleanly when settings change.
3. **`MoveExpanderEquivalenceTest`** (`baritone.pathing.calc`):
   - Using an in-memory `BlockStateInterface` subclass (no running client required), construct test terrain scenarios covering flat sprint, bridging/backplacing, ascending, descending, falling + water MLG, diagonals (normal, ascend, descend, corner-edging, door blocking), downward/ladder, pillaring, parkour (2–4 block gaps, parkour-ascend, parkour-place), soul sand, magma, and water.
   - Assert `MoveExpander.expandNode(...)` emits the **exact same set of `(destX, destY, destZ, cost, moveOrd)`** (within `1e-9`) as iterating all 22 `Moves.values()`.
4. **`AraStarAndTurnPenaltyTest`** (`baritone.pathing.calc`):
   - Run `AStarPathFinder` on synthetic in-memory grids (open flat plain, U-shaped obstacle maze, high-cost mining wall with open bypass):
     - Verify ARA\* reaches the goal with significantly fewer node expansions on the initial pass than unweighted A\* and converges to optimal cost (`w = 1.0`) when given refinement time.
     - Verify tight refinement timeout returns the valid snapshotted incumbent without corruption.
     - Verify `GoalInverted` and `GoalRunAway` safely bypass ARA\* inflation (`w = 1.0`).
     - Verify `turnPenalty > 0` chooses a straight L-shaped path over an equal-cost zig-zag staircase.
     - Verify `Path` assembled via `moveOrd` passes `sanityCheck()` and matches expected movements without invoking `runBackwards()`.
5. **`GoalCompositeSpatialTest`** (`baritone.api.pathing.goals`):
   - Fuzz `GoalComposite` with `50`, `250`, and `1,500` mixed sub-goals (`GoalBlock`, `GoalTwoBlocks`, `GoalGetToBlock`, `GoalNear`, `GoalXZ`, `BuilderProcess.GoalPlace` & `GoalAdjacent` with `y * 100` bias, `MineProcess.GoalThreeBlocks`, plus custom anonymous `Goal`s).
   - Assert `isInGoal(x, y, z)` and `heuristic(x, y, z)` match a naive linear scan across 1,000 random & boundary query points to `1e-9`.
6. **`ActionCostsTest`** (updated in-place):
   - Verify `ticksToBlocks` starting at `tick = 1` reproduces `0..4096` to `1e-11`, and assert `FALL_1_25_BLOCKS_COST == 5.23440`, `FALL_0_25_BLOCKS_COST == 2.07100`, `JUMP_ONE_BLOCK_COST == 3.16340`.
7. **`LocalRepairAndWatchdogTest`** (`baritone.pathing.path`):
   - Verify `SplicedPath.spliceRepair` constructs a valid continuous path preserving `getGoal()`, exact prefix/repair/suffix positions and movements, and passes `sanityCheck()`.
   - Verify `LocalRejoinGoal` returns `isInGoal == true` for all positions in `[rejoinStart, rejoinEnd]` and reports the exact rejoin index.
   - Verify `PathExecutor`'s `selfModifiedBlocks` tracking suppresses `maxCostIncrease` for self-broken/placed blocks while flagging external modifications.
8. **`SprintJumpTest`** (extended in-place):
   - Keep all 4 existing tests passing AND add an exhaustive equivalence test verifying the $O(T)$ brake-table planner produces **identical** `plan(s, v)` and `jump(s, v, target)` results to a reference recursive simulator across flat, ascending, descending, diagonal, stepped, and wall-clipping runways.

### Required Build & Test Commands
All commands must exit `0` on branch `26.3` (Java 25):
```bash
./gradlew test --no-daemon
./gradlew compileJava compileApiJava compileLaunchJava :fabric:classes :forge:classes :neoforge:classes :tweaker:classes --no-daemon
```

### Deferred In-Game Smoke Checklist (Minecraft `26.3` — run at end of full 5-sub-project roadmap)
- Long-distance `#goto` across hilly terrain & caves — verify fast initial path via ARA\* and straight non-zigzagging runs (`turnPenalty`).
- `#mine diamond_ore` / `#build` with hundreds of targets — verify smooth pathing with spatial KD-tree `GoalComposite`.
- Place obsidian/cobble directly in front of Baritone while walking on a loaded path — verify loaded-chunk `maxCostIncrease` + async local repair detours around the block within 1–2 ticks without cancelling the whole path or freezing frames.
- Trap Baritone against an entity/corner — verify `stuckWatchdogTicks` recovers in ~1.25 s instead of 5+ s.
- `#sprintJumping true` across flat ground, stairs, and hills — verify smooth sprinting without main-thread frame spikes.
- `#goto` with a deep water-bucket fall — verify `MovementFall` executes cleanly without per-tick lag.
