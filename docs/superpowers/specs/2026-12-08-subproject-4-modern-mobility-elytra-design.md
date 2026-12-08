# Sub-Project 4 Design: Modern `26.3` Mobility & Elytra 2.0 (`26.3`)

**Date:** 2026-12-08
**Branch / Target:** `26.3` (Minecraft `26.3`, Java `25`, Baritone `1.20.0`, multi-loader: `common`, `api`, `launch`, `fabric`, `forge`, `neoforge`, `tweaker`)
**Roadmap Position:** Sub-Project 4 of 5 (Builds on Sub-Project 1 `488c0e4a`..`60e70af3`, Sub-Project 2 `72107544`..`f92f5f2b`, and Sub-Project 3 `b0b07647`..`a29b104b`; precedes Sub-Project 5 Next-Gen Processes & Realistic Explorer).

---

## 1. Objective & Scope Boundary

Modernize Baritone's mobility, fall-recovery, camera kinematics, and Elytra flight systems for Minecraft `26.3` without breaking public `baritone.api` contracts, `MoveExpander` exact parity, or existing pathfinding optimality:

1. **Unified entity-attribute `CalculationContext`, 32-bit `IBlockStateFlags` & modern traversal blocks (Unit A):** Snapshot Minecraft `26.3` `Attributes`, potion effects, enchantments, and `EnvironmentAttributes` once per search; eliminate `ToolSet` background-thread inventory races; use the spare bits of `IBlockStateFlags` (`21..30`) to support hand-openable trapdoors (walk-on, walk-through, ladder-continuation), scaffolding (climb up, sneak-descend, walk across), and bubble columns (upward soul-sand elevators and downward magma shafts).
2. **3D underwater swimming, 1-block crawling & diagonal/descending parkour (Unit B):** Add dedicated 3D underwater swimming moves (`SWIM_*`) with oxygen-aware costing and true 3D pitch steering (decoupled from waterline clamping), 1-block-tall land crawling (`CRAWL_*`, via low ceiling, water exit, or trapdoor flip), and generalized diagonal & descending parkour (`PARKOUR_DESCEND_*`, `PARKOUR_DIAGONAL_*`) with full `MoveExpander` equivalence and zero `runBackwards` fallback.
3. **Multi-MLG fall saves & slew-rate aiming (Unit C):** Expand fall-save planning and execution beyond water buckets to Nether-safe and reusable/block MLG strategies (`WATER_BUCKET`, `POWDER_SNOW_BUCKET`, `SLIME_BLOCK`, `COBWEB`, `TWISTING_VINES`, `SCAFFOLDING`, `HAY_BALE`), fixing all 9 existing `MovementFall` / `BlockPlaceHelper` / `InventoryBehavior` MLG bugs; add velocity- and acceleration-bounded kinematic `SlewRateController` integrated cleanly into `LookBehavior` (preserving `IAimProcessor` purity, GCD quantization, and urgent emergency bypass).
4. **Elytra 2.0 (Unit D):** Fix MC `26.3` fall-flying physics (`NaN` at `-90°`, live `getEffectiveGravity()`), add 2D yaw-bank obstacle evasion, emergency collision flare, distance-based lookahead, and energy-aware glide-cruise / corner deceleration; replace cliff-only `GoalYLevel(31)` takeoff with universal flat-ground rocket takeoff + headroom seek + ledge fallback; replace the static landing allowlist with semantic multi-dimension landing, helical descent, pre-touchdown flare, and optional ground handoff; fix offhand/inventory-swap fireworks and select Flight 1/2/3 intelligently; upgrade `BuildLimitPathFinder`, `NetherPathfinder`, `BaritoneRegion`, and rendering.

### Explicitly Out of Scope (Deferred to Sub-Project 5)
- Dependency-DAG `BuilderProcess`, `SupplyProcess`, vein/strip `MineProcess`, modern `FarmProcess`, swath `ExploreProcess`, velocity-predictive `FollowProcess`, CLI 2.0, and Realistic Explorer Mode (Sub-Project 5).

### New Settings (`src/api/java/baritone/api/Settings.java`)
- **Unit A (Modern Traversal & Attributes):**
  - `public final Setting<Boolean> allowTrapdoors = new Setting<>(true);`
  - `public final Setting<Boolean> allowScaffolding = new Setting<>(true);`
  - `public final Setting<Boolean> allowBubbleColumns = new Setting<>(true);`
  - `public final Setting<Boolean> useEntityAttributes = new Setting<>(true);`
- **Unit B (3D Swimming, Crawling & Extended Parkour):**
  - `public final Setting<Boolean> allowUnderwaterSwimming = new Setting<>(false);`
  - `public final Setting<Integer> swimBreathMargin = new Setting<>(60);` (minimum air ticks before preferring surface / air pockets)
  - `public final Setting<Boolean> allowCrawling = new Setting<>(false);`
  - `public final Setting<Boolean> allowDiagonalParkour = new Setting<>(false);`
  - `public final Setting<Boolean> allowDescendingParkour = new Setting<>(false);`
- **Unit C (Multi-MLG & Slew-Rate Aiming):**
  - `public final Setting<Boolean> allowMultiMlg = new Setting<>(true);`
  - `public final Setting<Integer> maxFallHeightHayBale = new Setting<>(15);`
  - `public final Setting<Boolean> slewRateAiming = new Setting<>(false);`
  - `public final Setting<Double> slewMaxYawDegPerTick = new Setting<>(35.0);`
  - `public final Setting<Double> slewMaxPitchDegPerTick = new Setting<>(25.0);`
  - `public final Setting<Double> slewMaxAccelDegPerTickSq = new Setting<>(18.0);`
  - `public final Setting<Boolean> slewUrgentBypass = new Setting<>(true);`
- **Unit D (Elytra 2.0):**
  - `public final Setting<Boolean> elytraFlatTakeoff = new Setting<>(true);`
  - `public final Setting<Boolean> elytraGlideCruise = new Setting<>(true);`
  - `public final Setting<Boolean> elytraCornerSlowdown = new Setting<>(true);`
  - `public final Setting<Boolean> elytraAllowWaterLanding = new Setting<>(true);`
  - `public final Setting<Boolean> elytraGroundHandoff = new Setting<>(true);`
  - `public final Setting<Boolean> elytraAutoEquip = new Setting<>(true);`
  - `public final Setting<Boolean> elytraRefinePath = new Setting<>(true);`
  - `public final Setting<Integer> elytraCruiseAltitudeMargin = new Setting<>(48);`

---

## 2. Detailed Unit Designs

### Unit A — Unified Entity-Attribute `CalculationContext`, 32-bit `IBlockStateFlags` & Modern Traversal Blocks

#### A.1 `PlayerAttributesSnapshot`, `CalculationContext` & `ToolSet` Overhaul
- **New class `baritone.pathing.movement.PlayerAttributesSnapshot`:**
  - Immutable snapshot with `public static final PlayerAttributesSnapshot DEFAULT` (exact vanilla defaults so existing headless tests produce identical numbers) and `public static PlayerAttributesSnapshot fromPlayer(LocalPlayer player, Level world)` reading:
    - `movementSpeed` (`Attributes.MOVEMENT_SPEED`, default `0.1`)
    - `sneakingSpeed` (`Attributes.SNEAKING_SPEED`, default `0.3`)
    - `waterMovementEfficiency` (`Attributes.WATER_MOVEMENT_EFFICIENCY`, default `0.0`, clamped `[0, 1]`)
    - `movementEfficiency` (`Attributes.MOVEMENT_EFFICIENCY`, default `0.0`, Soul Speed / slow-block mitigation)
    - `stepHeight` (`Attributes.STEP_HEIGHT`, default `0.6`)
    - `jumpStrength` (`Attributes.JUMP_STRENGTH`, default `0.42`) and `jumpBoostLevel` (`MobEffects.JUMP_BOOST` amp + 1, `0` if absent)
    - `gravity` (`Attributes.GRAVITY`, default `0.08`) and `hasSlowFalling` (`MobEffects.SLOW_FALLING`)
    - `safeFallDistance` (`Attributes.SAFE_FALL_DISTANCE`, default `3.0`), `fallDamageMultiplier` (`Attributes.FALL_DAMAGE_MULTIPLIER`, default `1.0`), `featherFallingLevel`
    - `blockInteractionRange` (`Attributes.BLOCK_INTERACTION_RANGE`, default `4.5`)
    - `blockBreakSpeed` (`Attributes.BLOCK_BREAK_SPEED`, default `1.0`), `miningEfficiency` (`Attributes.MINING_EFFICIENCY`, default `0.0`), `submergedMiningSpeed` (`Attributes.SUBMERGED_MINING_SPEED`, default `0.2`), `hasConduitPower` (`MobEffects.CONDUIT_POWER`)
    - `oxygenBonus` (`Attributes.OXYGEN_BONUS`, default `0.0`), `hasWaterBreathing` (`MobEffects.WATER_BREATHING || CONDUIT_POWER`)
    - `scale` (`Attributes.SCALE`, default `1.0`)
    - `hasDolphinsGrace` (`MobEffects.DOLPHINS_GRACE`)
    - `waterEvaporates` (`world.environmentAttributes().getDimensionValue(EnvironmentAttributes.WATER_EVAPORATES)`, falling back to `world.dimension() == Level.NETHER`).
- **`CalculationContext` integration (`CalculationContext.java`):**
  - Keep existing 11-arg protected constructor delegating with `PlayerAttributesSnapshot.DEFAULT` (100% compatibility with `InMemoryTestWorld.TestCalculationContext`, `LocalRepairAndWatchdogTest`, and external subclasses), and add an overload accepting `PlayerAttributesSnapshot`.
  - Fix `frostWalker` slot loop to use `Math.max` instead of overwriting across slots.
  - Snapshot previously live-read settings: `allowPlaceInFluidsSource`, `allowPlaceInFluidsFlow`, `avoidUpdatingFallingBlocks`, `strictLiquidCheck`, `allowTrapdoors`, `allowScaffolding`, `allowBubbleColumns`, `allowUnderwaterSwimming`, `allowCrawling`, `allowDiagonalParkour`, `allowDescendingParkour`, `allowMultiMlg`, `maxFallHeightHayBale`, `useEntityAttributes`.
  - Replace live `Baritone.settings().assumeWalkOnWater.value` reads inside `MovementHelper.canWalkThroughPosition` / `canWalkOnPosition` with `context.assumeWalkOnWater` (when a context is available) and eliminate live setting reads in `costOfPlacingAt` and `avoidAdjacentBreaking*`.
  - **Attribute-derived physics & costs (when `useEntityAttributes` is enabled):**
    - `effectiveStepHeight`: `assumeStep ? Math.max(1.0, attributes.stepHeight) : attributes.stepHeight`. When `effectiveStepHeight >= 1.0`, `MovementAscend.cost()` and `MoveExpander.evalAscend()` waive `JUMP_ONE_BLOCK_COST` + `jumpPenalty` (stepping up directly!), and `MovementAscend.updateState()` skips jumping.
    - `effectiveGravity`: `attributes.hasSlowFalling ? Math.min(attributes.gravity, 0.01) : attributes.gravity`. Precompute `double[] fallCosts` once in `CalculationContext` when `effectiveGravity != 0.08` (otherwise reuse `ActionCosts.FALL_N_BLOCKS_COST` in $O(1)$ with zero allocation). Expose `public double fallCost(int height)`.
    - `effectiveMaxFallHeightNoWater`: initialized into `maxFallHeightNoWater` in the constructor (so subclasses like `WalkOffCalculationContext` overriding `maxFallHeightNoWater = 10000` still take precedence!): raises floor to `Math.floor(attributes.safeFallDistance)` when higher, raises to `Math.max(maxFallHeightNoWater, 64)` when `hasSlowFalling || fallDamageMultiplier <= 0.0`, and factors `featherFallingLevel` when `fallDamageMultiplier < 1.0`.
    - `walkOneBlockCost`, `sprintOneBlockCost`, `sneakOneBlockCost`, `soulSandWalkCost`, `waterWalkSpeed`, `swimOneBlockCost`: scale by attribute ratios (`movementSpeed / 0.1`, `sneakingSpeed / 0.3`, `movementEfficiency` lerping Soul Sand/Honey slowdown per `LivingEntity.getBlockSpeedFactor()`, `hasDolphinsGrace` swim boost), floored at `Baritone.settings().costHeuristic.value` for horizontal ground/swim moves so A\* and ARA\* stay admissible!
    - `blockReachDistance`: snapshotted from `attributes.blockInteractionRange`; `PlayerController.getBlockReachDistance()` reads `(float) player.blockInteractionRange()` when `player != null` (respecting MC `26.3` `BLOCK_INTERACTION_RANGE` modifiers in both survival and creative).
- **`ToolSet` thread-safety & MC `26.3` mining accuracy (`ToolSet.java`):**
  - Snapshot the 9 hotbar `ItemStack`s into `private final ItemStack[] hotbarSnapshot = new ItemStack[9]` during construction so background A\* lookups NEVER race `player.getInventory().getItem(i)`.
  - Factor `Attributes.BLOCK_BREAK_SPEED`, player-level `Attributes.MINING_EFFICIENCY`, `MobEffects.CONDUIT_POWER` (Haste-equivalent in MC `26.3` `MobEffectUtil.hasDigSpeed`), and provide `getStrVsBlock(BlockState state, boolean submerged)` applying `Attributes.SUBMERGED_MINING_SPEED` (default `0.2`, `1.0` with Aqua Affinity) when mining underwater.

#### A.2 31-Bit `IBlockStateFlags` & `PrecomputedData` Expansion
- Claim bits `21..30` of the existing `long baritone$pathingFlags` low 32-bit word (leaving bit `31` free):
  - `21`: `IS_TRAPDOOR_MASK` (`block instanceof TrapDoorBlock`)
  - `22`: `IS_HAND_OPENABLE_TRAPDOOR_MASK` (`block instanceof TrapDoorBlock && block != Blocks.IRON_TRAPDOOR`)
  - `23`: `IS_TRAPDOOR_OPEN_MASK` (`block instanceof TrapDoorBlock && state.getValue(TrapDoorBlock.OPEN)`)
  - `24`: `IS_TRAPDOOR_TOP_MASK` (`block instanceof TrapDoorBlock && state.getValue(TrapDoorBlock.HALF) == Half.TOP`)
  - `25`: `IS_SCAFFOLDING_MASK` (`block == Blocks.SCAFFOLDING`)
  - `26`: `IS_BUBBLE_COLUMN_UP_MASK` (`block == Blocks.BUBBLE_COLUMN && !state.getValue(BubbleColumnBlock.DRAG_DOWN)`)
  - `27`: `IS_BUBBLE_COLUMN_DOWN_MASK` (`block == Blocks.BUBBLE_COLUMN && state.getValue(BubbleColumnBlock.DRAG_DOWN)`)
  - `28`: `IS_FENCE_GATE_MASK` (`block instanceof FenceGateBlock`)
  - `29`: `IS_WATER_SOURCE_MASK` (`state.getFluidState().getType() instanceof WaterFluid && state.getFluidState().isSource()`)
  - `30`: `IS_SUBMERSIBLE_WATER_MASK` (`IS_WATER_SOURCE_MASK || IS_BUBBLE_COLUMN_UP_MASK`)
- Update `PrecomputedData.forCurrentSettings()` / `matchesCurrentSettings()` to track `allowTrapdoors`, `allowScaffolding`, and `allowBubbleColumns` so flag caches invalidate cleanly whenever settings change.
- Fix existing `MovementHelper` bugs:
  - Add `WEEPING_VINES`, `WEEPING_VINES_PLANT`, `TWISTING_VINES`, `TWISTING_VINES_PLANT` to `fullyPassableBlockState` -> `NO` (preventing parkour snags).
  - Fix waterlogged bottom-slab ordering in `canWalkOnBlockState` (evaluate `SlabBlock` before `isWater && !isWaterloggedSolidTop`).
  - Use `isClimbable` / `IS_CLIMBABLE_MASK` consistently in `MovementDownward`, `MovementDescend`, and `MoveExpander` (respecting `allowVines` for non-ladder vines).

#### A.3 Modern Traversal Blocks (Trapdoors, Scaffolding, Bubble Columns)
- **Trapdoors (`allowTrapdoors`):**
  - `canWalkOnBlockState`: closed top-half trapdoor (`!OPEN && HALF == TOP`) -> `YES`; closed bottom-half trapdoor (`!OPEN && HALF == BOTTOM`) -> `allowWalkOnBottomSlab ? YES : NO`.
  - `canWalkThroughBlockState`: when `allowTrapdoors` is true, open trapdoor (`OPEN`) or hand-openable trapdoor (`!IRON_TRAPDOOR`) -> `YES` (iron closed trapdoors remain `NO`).
  - Ladder-continuation climbing (`MovementHelper.isTrapdoorClimbable(bsi, x, y, z, state)`): mirrors MC `26.3` `LivingEntity.trapdoorUsableAsLadder` — open (or hand-openable) trapdoor directly above `Blocks.LADDER` with matching `FACING` allows `MovementPillar` ascent and `MovementDownward` descent through the hatch!
  - Execution: add `MovementHelper.openTrapdoors(...)` and `MovementHelper.openFenceGates(...)` and call them in `MovementTraverse`, `MovementAscend`, `MovementDescend`, `MovementDiagonal`, `MovementPillar`, and `MovementDownward` so closed hand-openable hatches and gates are opened instead of broken or blocked on.
- **Scaffolding (`allowScaffolding`):**
  - `canWalkOnBlockState`: `Blocks.SCAFFOLDING` -> `YES` when `allowScaffolding` is `true` (top surface is solid when not sneaking).
  - `canWalkThroughBlockState`: `Blocks.SCAFFOLDING` -> `YES` when `allowScaffolding` is `true` (horizontally passable).
  - `MovementPillar`: climbing up inside/onto scaffolding uses `LADDER_UP_ONE_COST` (with zero block-placement needed), holding `Input.JUMP` while centered inside the column.
  - `MovementDownward`: descending through scaffolding (when `srcFeet` or `srcDown` is scaffolding) uses `LADDER_DOWN_ONE_COST`, holding `Input.SNEAK` in `updateState()` (matching MC `26.3` `ScaffoldingBlock.getCollisionShape` + `LivingEntity.handleOnClimbable`).
  - `MovementDescend` / `MovementFall`: falling into scaffolding resets fall distance safely when sneaking.
- **Bubble Columns (`allowBubbleColumns`):**
  - Upward bubble column (`DRAG_DOWN == false`): `avoidWalkingInto` returns `false`, `canWalkThrough` returns `YES`, `canWalkOn` returns `NO` when `allowBubbleColumns` is true.
  - `MovementPillar`: ascending from an upward bubble column into another upward bubble column or out into air at the top costs `BUBBLE_COLUMN_UP_COST = 3.2` ticks/block (strictly `>= JUMP_ONE_BLOCK_COST = 3.1634` so `GoalYLevel` remains admissible!). Execution centers in the column and holds `JUMP` only at top exit.
  - `MovementDownward`: descending into a downward magma bubble column (`DRAG_DOWN == true`) costs `BUBBLE_COLUMN_DOWN_COST = 3.4` ticks/block (strictly `>= FALL_N_BLOCKS_COST[2]/2 = 3.394` for admissibility!), requiring safe exit / floor clearance at bottom.
  - `MovementDescend` / `MovementFall`: falling into an upward bubble column is a safe zero-damage catch at any height (`Entity.handleOnInsideBubbleColumn` calls `resetFallDistance()`).
  - Update `PathingBlockType4` / `CachedChunk` if needed so `.bcr2` caches retain climbable/water semantics cleanly.

---

### Unit B — 3D Underwater Swimming, 1-Block Crawling & Diagonal/Descending Parkour

#### B.1 3D Underwater Swimming (`MovementSwim`, `Moves.SWIM_*`)
- **New `Moves` ordinals (14 ordinals, `22..35` — well within `NodeArena`'s signed `byte` limit of 127):**
  - `SWIM_UP (0, +1, 0)`, `SWIM_DOWN (0, -1, 0)`
  - `SWIM_NORTH/SOUTH/EAST/WEST (±1, 0, 0 / 0, 0, ±1)`
  - `SWIM_ASCEND_NORTH/SOUTH/EAST/WEST (±1, +1, 0 / 0, +1, ±1)`
  - `SWIM_DESCEND_NORTH/SOUTH/EAST/WEST (±1, -1, 0 / 0, -1, ±1)`
- **Cost & Validity (`MovementSwim.cost` & `MoveExpander.evalSwim3D`):**
  - Gated once on `context.allowUnderwaterSwimming && (fSrcFeet & IS_SUBMERSIBLE_WATER_MASK) != 0` — **zero cost on dry land**.
  - Exploits MC `26.3` `Pose.SWIMMING` `0.6 × 0.6` hitbox:
    - Horizontal `SWIM_*`: requires `destFeet` in `IS_SUBMERSIBLE_WATER_MASK` (1-block-tall underwater tunnels allowed — `destHead` does NOT need to be water or air!).
    - Vertical `SWIM_UP`: allows rising into `IS_SUBMERSIBLE_WATER_MASK` OR surfacing into dry passable air (`canWalkThrough(dest)` && `canWalkThrough(dest.above())`).
    - Vertical `SWIM_DOWN`: allows diving into `IS_SUBMERSIBLE_WATER_MASK` (only if not blocked by upward bubble column).
    - Diagonal-vertical `SWIM_ASCEND_*` / `SWIM_DESCEND_*`: requires `dest` submersible water (or surfacing for ascend) AND clearance through the vertical/horizontal corner block so the player doesn't clip a solid ledge.
  - Cost: `swimCost * stepLength` (`1.0` orthogonal, `SQRT_2` diagonal-vertical), plus an oxygen-depth surcharge when `!attributes.hasWaterBreathing` and `destHead` is submerged (inversely scaled by `1.0 + attributes.oxygenBonus`), floored so every move obeys heuristic admissibility.
- **Execution (`MovementSwim.updateState` + `Movement.java` hook):**
  - Bypass `Movement.update()`'s surface-only `holdWaterline()` and unconditional `Input.JUMP` when `this instanceof MovementSwim`!
  - Actively latch sprint-swim (`Input.SPRINT`, `Input.MOVE_FORWARD`), compute exact 3D yaw+pitch from player eye/center toward `(dest.x + 0.5, dest.y + 0.35, dest.z + 0.5)` (aiming downward for `SWIM_DOWN`/`SWIM_DESCEND_*`, upward + `Input.JUMP` when surfacing out of water!), and respect `swimBreathMargin` (`ctx.player().getAirSupply() < swimBreathMargin` biases surfacing / cancels safely if running out of air).
  - Update `PathExecutor.shouldPause()` so submerged `MovementSwim` does not pause waiting for `canWalkThrough(feet.above())`.

#### B.2 1-Block Crawling (`MovementCrawl`, `Moves.CRAWL_*`)
- **New `Moves` ordinals (4 ordinals, `36..39`):** `CRAWL_NORTH`, `CRAWL_SOUTH`, `CRAWL_EAST`, `CRAWL_WEST`.
- **Cost & Validity (`MovementCrawl.cost` & `MoveExpander.evalCrawl`):**
  - Gated on `context.allowCrawling` (zero overhead when disabled).
  - Applies when normal 2-block `TRAVERSE` cannot enter (`destHead` is NOT `canWalkThrough`), `destFeet` is `canWalkThrough` (not liquid/hazard), and `destDown` is `canWalkOn`.
  - Requires a valid crawl entry condition at `src`:
    1. Already under a 1-block ceiling (`!canWalkThrough(srcHead)` — continuing through a 1-block tunnel), OR
    2. Swimming out of water at `srcFeet` (`(fSrcFeet & IS_WATER_MASK) != 0`), OR
    3. Hand-openable trapdoor at `srcHead` or `srcFeet` (`(fSrcHead & IS_HAND_OPENABLE_TRAPDOOR_MASK) != 0` or `(fSrcFeet & IS_HAND_OPENABLE_TRAPDOOR_MASK) != 0`, which can be closed to force `Pose.SWIMMING`).
  - Cost: `context.crawlOneBlockCost` (`SNEAK_ONE_BLOCK_COST` scaled by `0.3 / attributes.sneakingSpeed`, floored cleanly) + `2.0` ticks if toggling a trapdoor is required.
- **Execution (`MovementCrawl.updateState`):**
  - If already in `Pose.SWIMMING` / visually crawling: walk smoothly toward `dest` center.
  - If entering from water: sprint-swim directly into `(dest.x + 0.5, dest.y + 0.3, dest.z + 0.5)` to cross into crawl pose.
  - If entering via trapdoor: center in `src`, aim at the open hand-openable trapdoor, right-click it closed onto the player to force `Pose.SWIMMING`, then crawl into `dest`.
  - Update `Movement.update()` (`isInWall()`) and `PathExecutor.shouldPause()` to recognize active `MovementCrawl` so 1-block ceilings do not trigger false wall-mining or pause loops.

#### B.3 Diagonal & Descending Parkour (`MovementParkour` generalized, `Moves.PARKOUR_DESCEND_*`, `Moves.PARKOUR_DIAGONAL_*`)
- **New `Moves` ordinals (8 ordinals, `40..47`):**
  - `PARKOUR_DESCEND_NORTH`, `PARKOUR_DESCEND_SOUTH`, `PARKOUR_DESCEND_EAST`, `PARKOUR_DESCEND_WEST` (`dy ∈ {-1, -2, -3}`, gated by `allowParkour && allowDescendingParkour`).
  - `PARKOUR_DIAGONAL_NORTH_EAST`, `PARKOUR_DIAGONAL_NORTH_WEST`, `PARKOUR_DIAGONAL_SOUTH_EAST`, `PARKOUR_DIAGONAL_SOUTH_WEST` (`(|dx|, |dz|) ∈ {(2,2), (3,3)}` with `dy ∈ {+1, 0, -1, -2}`, gated by `allowParkour && allowDiagonalParkour`, with `dy < 0` also requiring `allowDescendingParkour` and `dy > 0` requiring `allowParkourAscend && canSprint`).
- **Physics-verified reach envelope & clearance:**
  - Descending cardinal (`dy = -1..-3`, respecting `Math.abs(dy) <= context.maxFallHeightNoWater`): scans `dist = 2..5` (capped at `4` if `!canSprint`, `2` on soul sand/magma), verifying head clearance `y+2` at `src`, full jump arc clearance along `1..dist-1`, and `canWalkOn(destDown)` + `canWalkThrough(dest, dest+1)` (no farmland/bottom-slab landing hazards).
  - Diagonal parkour (`(2*dx, dy, 2*dz)` flat/ascend/descend; `(3*dx, dy, 3*dz)` only for `dy ∈ {-1, -2}` and `canSprint`): checks intermediate corner cells `(x+dx, y..y+2, z)`, `(x, y..y+2, z+dz)`, midpoint `(x+dx, minY..maxY+2, z+dz)`, and landing clearance so corners are never clipped.
- **Generalized `MovementParkour`:**
  - Accepts any `(src, dest)` directly; `calculateCost(context)` evaluates the exact `(src, dest)` target (so `Path.assembleMovements()` always hits $O(1)$ direct creation with `usedRunBackwards() == false`).
  - `calculateValidPositions()` populates every traversed cell from `src` to `dest` across `[min(src.y, dest.y) .. max(src.y, dest.y) + 2]`, preventing `PathExecutor.possiblyOffPath()` false cancellations mid-flight.
  - `updateState()` fails with `UNREACHABLE` only if `playerFeet.y < Math.min(src.y, dest.y)`, backs up slightly toward the rear of `src` if entering a long jump (`euclidDist >= 3.5` or diagonal ascend) at standstill (`horizSpeed < 0.12`), then sprints and jumps at the takeoff edge.
  - `MoveExpander` implements exact parity for all 26 new `Moves` ordinals (`22..47`), verified by `MoveExpanderEquivalenceTest`.

---

### Unit C — Multi-MLG Fall Saves & Slew-Rate Aiming

#### C.1 Multi-MLG Fall Saves (`MlgStrategy`, `MlgHelper`, `CalculationContext`, `MovementDescend`, `MoveExpander`, `MovementFall`, `InventoryBehavior`, `BlockPlaceHelper`)
- **New enum & helper `baritone.pathing.movement.MlgStrategy` & `baritone.pathing.movement.MlgHelper`:**
  - Priority-ordered strategies:
    1. `WATER_BUCKET` (`Items.WATER_BUCKET`) — 100% negation, reusable pickup, requires `!waterEvaporates` and non-waterloggable landing block.
    2. `POWDER_SNOW_BUCKET` (`Items.POWDER_SNOW_BUCKET`) — 100% negation, Nether-safe, reusable pickup, requires `allowMultiMlg`.
    3. `SLIME_BLOCK` (`Items.SLIME_BLOCK`) — 100% negation, Nether-safe, requires `allowMultiMlg`; **MUST NOT hold `Input.SNEAK` on touchdown** (`SlimeBlock.fallOn` checks `!entity.isSuppressingBounce()`).
    4. `COBWEB` (`Items.COBWEB`) — 100% negation, Nether-safe, requires `allowMultiMlg`.
    5. `TWISTING_VINES` (`Items.TWISTING_VINES`) — 100% negation, Nether-safe, requires `allowMultiMlg` and sturdy full top face on landing block.
    6. `SCAFFOLDING` (`Items.SCAFFOLDING`) — 100% negation, Nether-safe, requires `allowMultiMlg`; **MUST hold `Input.SNEAK` on touchdown** to enter climbable scaffolding and reset fall distance.
    7. `HAY_BALE` (`Items.HAY_BLOCK`) — 80% fall damage reduction (`0.2f` multiplier), Nether-safe, requires `allowMultiMlg` and `unprotectedFallHeight <= maxFallHeightHayBale + 1`.
  - **Inventory discovery (`MlgHelper.findBestStrategy`):**
    - Scans hotbar slots `0..8` AND offhand (`InteractionHand.OFF_HAND`) matching by `Item` (`stack.is(strategy.item)`) so **renamed** buckets/items work!
    - Snapshots `MlgStrategy bestMlgStrategy` (plus `hasWaterBucket` kept for backwards compatibility) in `CalculationContext`.
    - Protects the active MLG hotbar slot from eviction in `InventoryBehavior.getTempHotbarSlot()`.
- **Planning (`MovementDescend.dynamicFallCost` & `MoveExpander.evalDynamicFall`):**
  - Validate `dest` (`newY + 1`) is replaceable (`IS_REPLACEABLE_MASK`) and `worldBorder.canPlaceAt(destX, destZ)` before accepting an MLG landing.
  - Check `context.bestMlgStrategy` compatibility with `ontoBlock` (`dest.below()`), `unprotectedFallHeight`, and `context.placeBucketCost()`. Keep exact parity between `MovementDescend` and `MoveExpander`.
- **Execution (`MovementFall` + `BlockPlaceHelper` + `PathExecutor`):**
  - **Early Predictive Aiming:** Start selecting the MLG slot (or using `OFF_HAND` directly if held in offhand!) and aiming at exact top-face center `(dest.x + 0.5, dest.y, dest.z + 0.5)` once `player.y - dest.y <= reach + 3.0 + Math.abs(vy) * 2.0`, using `urgent = true` rotation!
  - **Fix `BlockPlaceHelper` silent-rotation bug:** When falling through to `processRightClick` (`useItem`) while `LookBehavior` has an active `SERVER` target, apply the effective target rotation during `useItem` and restore immediately after — fixing `blockFreeLook = true` water bucket placement AND pickup!
  - **Fix interactive landing blocks:** Sneak on the placement tick when `dest.below()` is interactive (unless landing on `SLIME_BLOCK` where sneak is released after placement / before impact!).
  - **Fix flowing-water & natural-water bugs:** Track `private boolean placedMlg` and `private MlgStrategy placedStrategy` (reset in `reset()`). Only scoop back up when `placedMlg && placedStrategy.isBucketPickup()`, and check `fluidState.isSource()` for water (or `destState.is(Blocks.POWDER_SNOW)` for powder snow!). Suppress `Movement.update()`'s `shouldSwim()` / `Input.JUMP` bobbing during bucket recovery.
  - **Guard `PathExecutor.overrideFall()`:** Never bypass a `MovementFall` when `willPlaceMlg()` is true.

#### C.2 Kinematic Slew-Rate Aiming & `LookBehavior` Hardening
- **New class `baritone.behavior.SlewRateController`:**
  - Pure, forkable, tick-stepped kinematic controller maintaining `(float currentYaw, float currentPitch, float yawVel, float pitchVel)`:
    - Computes shortest-arc angular error `(dYaw, dPitch)` via `LookBehavior.shortestAngleDelta`.
    - Bounds per-tick angular velocity by `(maxYawDegPerTick, maxPitchDegPerTick)` and angular acceleration by `maxAccelDegPerTickSq` (using braking-distance clamping `v_max_stop = sqrt(2 * a * |error|)` for critically damped arrival with zero overshoot or jitter!).
    - Exposes `step(Rotation current, Rotation desired, double maxYaw, double maxPitch, double maxAccel)` -> slewed `Rotation` and `fork()` for lookahead simulation.
- **Integration in `LookBehavior` (`LookBehavior.java`, `ILookBehavior.java`):**
  - Add default method `default void updateTarget(Rotation rotation, boolean blockInteract, boolean urgent) { updateTarget(rotation, blockInteract); }` on `ILookBehavior` (100% backwards-compatible API extension!).
  - Keep `AbstractAimProcessor.peekRotation(desired)` pure for `RotationUtils.reachableOffset()` (so reachability raycasts never fail while rotating!).
  - In `LookBehavior`: when `slewRateAiming.value` is `true` and `!target.urgent` (or `!slewUrgentBypass.value`), step `SlewRateController` from current effective rotation toward `target.rotation`, then feed the slewed rotation through `processor.peekRotation(...)` so every packet is both kinematically slew-bounded AND mouse-GCD quantized!
  - **Fix existing `LookBehavior` bugs:**
    1. `getEffectiveRotation()`: return `Optional.ofNullable(serverRotation)` when `freeLook.value || (ctx.player().isFallFlying() && elytraFreeLook.value)`!
    2. Clear `smoothYawBuffer`, `smoothPitchBuffer`, and `SlewRateController` state on `onWorldEvent` and when idle (`target == null`), and guard `smoothLookTicks <= 0`.
    3. Deduplicate `onSendPacket` (`event.getState() == EventState.POST`) and respect `Target.Mode` in `pig()`.

---

### Unit D — Elytra 2.0

#### D.1 MC `26.3` Flight Physics & 2D Trajectory Controller (`ElytraFlightPhysics`, `ElytraBehavior`)
- **New class `baritone.process.elytra.ElytraFlightPhysics`:**
  - Pure, headless-testable flight integrator mirroring MC `26.3` `LivingEntity.updateFallFlyingMovement` bytecode:
    - Guard `pitchBase2 > 0.0` (fixes `0.0 / 0.0 = NaN` crash at `pitch = -90°`!).
    - Accept live `effectiveGravity` (`LivingEntity.getEffectiveGravity()` — handles `Attributes.GRAVITY` and `MobEffects.SLOW_FALLING`).
    - Provide optimal glide-slope / kinetic-energy helpers and emergency crash-flare pitch/yaw calculator.
- **Upgrades in `ElytraBehavior`:**
  - **2D Lateral Yaw-Bank Evasion:** When straight-bearing `solvePitch` finds no collision-free pitch, test yaw offsets `{+15°, -15°, +30°, -30°, +45°, -45°, +60°, -60°}` before giving up!
  - **Emergency Crash Flare:** When even 2D search finds no collision-free path, command an `urgent` flare (`pitch = -45°`, banked toward more open lateral side) to shed horizontal velocity before wall contact!
  - **Distance-Based Lookahead:** Compute lookahead distance `clamp(horizSpeed * 25.0, 24.0, 96.0)` blocks along the unpacked path instead of fixed `playerNear + 20` octree indices.
  - **Energy-Aware Glide-Cruise & Corner Deceleration:**
    - When `elytraGlideCruise` is enabled and altitude/glide-ratio (`~10:1` at `-1°`) suffices to reach the lookahead/goal without stalling (`speed > 0.65`), prefer shallow glide and conserve rockets!
    - When `elytraCornerSlowdown` is enabled and the path ahead turns `> 45°` within 24 blocks (or approaching landing), suppress firework boosts so momentum doesn't throw the player into outer walls!

#### D.2 Universal Flat-Ground Takeoff, Smart Landing & Ground Handoff (`ElytraProcess`, `LandingZoneEvaluator`)
- **Fix `State` machine:** Properly enter `State.FLYING` once airborne & gliding (replacing stuck `"Elytra - Begin flying"` display), plus clean `TAKEOFF_FLAT`, `APPROACH`, `LANDING`, and `GROUND_HANDOFF` flow.
- **3-Tier Takeoff Pipeline:**
  1. **Flat-Ground Rocket Takeoff** (`elytraFlatTakeoff = true`): check glider equipped (or auto-equip if `elytraAutoEquip`), 4 blocks clear headroom above player, fireworks available -> Tick 0 `JUMP=true` -> Tick 1 `JUMP=false` -> Tick 2 `JUMP=true` + urgent pitch `-50°` -> fire Flight-1/available rocket on `isFallFlying()`!
  2. **Open-Headroom Seek:** If overhead is blocked, ground-path within 24 blocks to the nearest open-sky/4-headroom spot and execute Tier 1!
  3. **Dimension-Aware Ledge Walk-Off Fallback:** If no rockets or flat takeoff disabled, walk off a safe cliff (`minFallHeight = 4..8`) targeting `player.y - 12` (clamped above `minY + 8`, NEVER hardcoded `GoalYLevel(31)`!).
- **New class `baritone.process.elytra.LandingZoneEvaluator`:**
  - Semantic block safety check: full sturdy non-hazardous top surface (`!LAVA`, `!FIRE`, `!MAGMA_BLOCK`, `!CACTUS`, `!CAMPFIRE`, `!SWEET_BERRY_BUSH`, `!POWDER_SNOW`, `!WITHER_ROSE`, `!POINTED_DRIPSTONE`), supporting all modern Overworld/Nether/End biomes + optional 2-deep still water (`elytraAllowWaterLanding`)!
  - Adaptive pad radius (`radius = 3` preferred, gracefully relaxing to `radius = 1` in dense forests/caverns) and radial loaded/cached search over End void / lava oceans.
- **Controlled Arrival, Helical Descent, Pre-Touchdown Flare & Ground Handoff:**
  - Aim consistently at block centers (`+0.5`) and transition smoothly to `State.LANDING` within arrival radius.
  - In `State.LANDING`: fly a shrinking helical/orbit descent toward the landing pad (`orbitRadius = clamp(heightAbovePad * 0.55, 3.5, 16.0)`) and flare (`pitch = -30°`, urgent) within 5 blocks of touchdown when `horizSpeed > 0.35`.
  - After safe touchdown, if `elytraGroundHandoff` is true and the original `Goal` is `> 2` blocks away, hand off cleanly to `CustomGoalProcess` to walk the final blocks!

#### D.3 Firework & Durability 2.0 (`ElytraInventoryHelper`, `InventoryBehavior`, `ElytraBehavior`, `ElytraProcess`)
- **New helper `baritone.process.elytra.ElytraInventoryHelper`:**
  - Uses MC `26.3` `DataComponents.GLIDER` (`LivingEntity.canGlideUsing`) and `DataComponents.FIREWORKS` (`Fireworks.flightDuration()`).
  - Counts fireworks across **both** main inventory (`0..35`) AND **offhand** (`InteractionHand.OFF_HAND`).
  - **Flight-Duration Selection:** Picks Flight-1 rockets for tight caves, takeoff, or short remaining distance (`< 120` blocks), and Flight-3 (falling back to 2 -> 1) for open high-altitude cruise.
  - Fixes **offhand firework firing** (calls `processRightClick` with the actual `InteractionHand` containing the rocket!).
  - Fixes **`InventoryBehavior.throwaway()` main-inventory swap race** (returns `false` when `requestSwapWithHotBar` is deferred or pending so callers wait until the item is actually in the hotbar!).
  - **Safe Elytra Swap & Auto-Equip:** Guards `trySwapElytra()` with `player.containerMenu == player.inventoryMenu`, adds a swap grace counter so `shouldLandForSafety()` never aborts mid-swap, and supports optional chestplate <-> elytra auto-equip & restore on safe landing (`elytraAutoEquip`).

#### D.4 Multi-Dimension Pathfinding 2.0 & Rendering Polish
- **`BuildLimitPathFinder`:**
  - Adaptive cruise altitude: `Y = 136` on Nether roof (`elytraAllowAboveRoof && y >= 128`), or `clamp(maxTerrainY + elytraCruiseAltitudeMargin, minSafeY, worldMaxY + 16)` in Overworld/End instead of blindly climbing to `Y = 335`!
  - Glide-slope descent trigger: begin descending at `max(96, (cruiseY - destY) * 6)` blocks instead of `500` blocks early!
  - Replace blocking `.get()` calls on `ForkJoinPool.commonPool()` with `CompletableFuture.thenCompose`.
- **`NetherPathfinderContext`, `PathFinder`, `Raytracer`, `BaritoneRegion`:**
  - Unify `isPassableForElytra(BlockState)` between `writeChunkData` and `queueBlockUpdate` so non-colliding foliage/air variants (`VOID_AIR`, grass, flowers, torches, nether roots/sprouts, signs, etc.) are passable instead of solid walls!
  - Smart `GoalXZ` Y resolution from loaded chunks / `CachedWorld` heightmap (instead of hardcoded `y = 64` in Overworld/End).
  - Add node-limit & `cancelFlag` check inside `PathFinder.findAir()`.
  - Add mild climb-vs-descent asymmetric step cost in `PathFinder` and wire `Raytracer.refine(path, cacheMiss)` (respecting `CacheMiss`, gated by `elytraRefinePath`).
  - Upgrade `BaritoneRegion` to parse `.bcr2` headers for arbitrary dimension folder names without hardcoded `"overworld_384"` / `"the_nether_128"` / `"the_end_256"` matching.
- **Rendering & CLI cleanup:**
  - Pass stable `path` + `startIndex` in `ElytraBehavior.onRenderPass` (stopping per-tick `subList` churn that busted Sub-Project 3's `RetainedPathGeometry` cache), and add dimension + `settings.renderPath.value` guards.
  - Remove stale "native library" references from `ElytraCommand.java` and `IElytraProcess.java`.

---

## 3. Verification & Testing Strategy

### Automated Unit Tests (under `src/test/java/baritone/`)
1. **`UnitAAttributesAndModernBlocksTest`** (`baritone.pathing.movement`):
   - Verify `PlayerAttributesSnapshot` attribute scaling (`STEP_HEIGHT >= 1.0` waives jump cost, custom `GRAVITY` / `SLOW_FALLING` fall cost table & safe-fall elevation, `MOVEMENT_SPEED` / `SNEAKING_SPEED` / `MOVEMENT_EFFICIENCY` / `WATER_MOVEMENT_EFFICIENCY` / `SUBMERGED_MINING_SPEED`, `BLOCK_BREAK_SPEED` / `CONDUIT_POWER`).
   - Verify all 31 bits of `PrecomputedData` (`bits 0..30`), settings invalidation for `allowTrapdoors`/`allowScaffolding`/`allowBubbleColumns`, and waterlogged slab / vine passability fixes.
   - Verify end-to-end A\* pathfinding through trapdoor hatches (including ladder-continuation), scaffolding towers (up & sneak-down), upward soul-sand bubble columns, and downward magma bubble columns, plus `MoveExpanderEquivalenceTest` parity.
2. **`UnitBSwimCrawlParkourTest`** (`baritone.pathing.calc`):
   - Verify 3D underwater swimming (`SWIM_*`): diving down into submerged chambers, swimming through 1-block-tall underwater tunnels, surfacing, oxygen-depth cost preference, and `usedRunBackwards() == false`.
   - Verify 1-block crawling (`CRAWL_*`): continuing through 1-block tunnels, water-to-crawl entry, trapdoor-forced crawl entry, and rejecting unreachable 1-block ceilings without entry mechanism.
   - Verify diagonal & descending parkour (`PARKOUR_DIAGONAL_*`, `PARKOUR_DESCEND_*`): flat/ascend/descend diagonal jumps, cardinal descending gaps `dy = -1..-3`, corner-clearance rejection, `calculateValidPositions()` trajectory coverage, and `usedRunBackwards() == false`.
   - Extend `MoveExpanderEquivalenceTest` to fuzz all 48 `Moves` ordinals with all Unit A & Unit B flags enabled!
3. **`UnitCMultiMlgAndSlewAimTest`** (`baritone.pathing.movement` & `baritone.behavior`):
   - Verify `MlgHelper` priority ordering, Nether water-evaporation fallback (`POWDER_SNOW_BUCKET` -> `SLIME_BLOCK` -> `COBWEB` -> `TWISTING_VINES` -> `SCAFFOLDING` -> `HAY_BALE`), offhand & renamed-item matching, `dest` replaceability checks, and `MoveExpander` exact parity.
   - Verify `SlewRateController` shortest-arc wraparound (`±180°` seam), bounded angular velocity, bounded angular acceleration, critically-damped zero-overshoot convergence, `fork()` determinism, urgent bypass, and `LookBehavior.getEffectiveRotation()` with `elytraFreeLook`.
4. **`UnitDElytra2Test`** (`baritone.process.elytra`):
   - Verify `ElytraFlightPhysics`: `-90°` pitch produces finite non-NaN velocity, live `effectiveGravity` / Slow Falling matches MC `26.3`, glide-slope & emergency flare kinematics reduce horizontal velocity cleanly.
   - Verify `LandingZoneEvaluator`: modern Nether/Overworld/End blocks accepted, hazards rejected, water landing toggle, adaptive radius fallback.
   - Verify `ElytraInventoryHelper`: Flight 1 vs Flight 3 rocket selection by context, offhand + main inventory counting, `DataComponents.GLIDER` check.
   - Verify `NetherPathfinder` / `PathFinder` / `Raytracer.refine` / `BaritoneRegion`: non-colliding foliage passability, bounded `findAir` cancellation, LOS path refinement, custom dimension `.bcr2` header loading, and adaptive `BuildLimitPathFinder` cruise altitude + glide-slope trigger.

### Required Build & Test Commands
All commands must exit `0` on branch `26.3` (Java 25):
```bash
./gradlew test --no-daemon
./gradlew compileJava compileApiJava compileLaunchJava :fabric:classes :forge:classes :neoforge:classes :tweaker:classes --no-daemon
```

### Deferred In-Game Smoke Checklist (Minecraft `26.3` — per `AGENTS.md` before any PR)
- Test modified entity attributes (`/attribute @s minecraft:step_height base set 1.2`, Slow Falling, Speed II, Aqua Affinity, Depth Strider) and traverse trapdoors, scaffolding shafts, and soul-sand/magma bubble elevators.
- Test 3D underwater cavern swimming, 1-block crawl tunnel (trapdoor & water entry), and diagonal/descending parkour jumps.
- Test Multi-MLG fall saves in Overworld (water bucket with `blockFreeLook=true`) and Nether (powder snow bucket, slime block, cobweb, hay bale) and verify smooth camera kinematics with `slewRateAiming=true`.
- Test Elytra 2.0 flat-ground takeoff on Overworld plains & Nether roof, long-distance adaptive-altitude cruise, tight Nether tunnel yaw-bank evasion, offhand/Flight-1/Flight-3 fireworks, helical descent + flare landing, and final ground handoff.
