# Sub-Project 3 Design: `.bcr2` World Cache, HPA\* Chunk-Portal Graph, Inverted Block Index & Batched Rendering (`26.3`)

**Date:** 2026-12-08
**Branch / Target:** `26.3` (Minecraft `26.3`, Java `25`, Baritone `1.20.0`, multi-loader: `common`, `api`, `launch`, `fabric`, `forge`, `neoforge`, `tweaker`)
**Roadmap Position:** Sub-Project 3 of 5 (Builds on Sub-Project 1 `488c0e4a`..`60e70af3` and Sub-Project 2 `72107544`..`f92f5f2b`; precedes Sub-Project 4 Modern `26.3` Mobility & Elytra 2.0, Sub-Project 5 Next-Gen Processes & Realistic Explorer).

---

## 1. Objective & Scope Boundary

Overhaul Baritone's world representation, macro-routing, block discovery, and GPU overlay rendering without breaking public `baritone.api` interfaces or existing `.bcr` region caches:

1. **Higher-fidelity, faster, lock-free world cache (`.bcr2`):** Upgrade from 2-bit monolithic `BitSet` chunks and coarse `synchronized` locks to sparse 4-bit per-section chunks, palette-direct & dirty-section incremental packing, palette-compressed `.bcr2` region files (with full `.bcr` read compatibility including Elytra's `BaritoneRegion`), and wait-free concurrent reads in `CachedWorld` / `CachedRegion`.
2. **Macro-scale Hierarchical Pathfinding A\* (HPA\*):** Build a lazy, incrementally-invalidated chunk-portal graph over cached and loaded chunks that guides ARA\* around oceans, canyons, and walls on long-distance routes while preserving admissibility and optimality at `w = 1.0`.
3. **Instantaneous block discovery:** Add a per-section inverted block-presence index (`WorldSectionIndex`) kept fresh via chunk load/unload and single/multi-block change packets so `FasterWorldScanner` skips 98%+ of irrelevant sections in $O(1)$.
4. **Single-pass batched GPU rendering & retained geometry:** Batch all Baritone overlay draws into one GPU upload and one `RenderPass` per frame via Minecraft `26.3`'s `StagedVertexBuffer`, retain collinear path meshes and per-tick `AABB` selection boxes, throttle live in-progress path snapshots, cull off-screen `GoalComposite` boxes, and fix existing render bugs.

### Explicitly Out of Scope (Deferred to Sub-Projects 4–5)
- Unified entity-attribute `CalculationContext`, 3D underwater swimming/crawling, trapdoors, scaffolding, bubble columns, multi-MLG, diagonal/descending parkour, slew-rate aiming, and Elytra 2.0 (Sub-Project 4).
- Dependency-DAG `BuilderProcess`, `SupplyProcess`, vein/strip `MineProcess`, modern `FarmProcess`, swath `ExploreProcess`, velocity-predictive `FollowProcess`, CLI 2.0, and Realistic Explorer Mode (Sub-Project 5).

### New Settings (`src/api/java/baritone/api/Settings.java`)
- `public final Setting<Boolean> useBcr2Format = new Setting<>(true);`
- `public final Setting<Boolean> useHpaStar = new Setting<>(true);`
- `public final Setting<Integer> hpaMinDistance = new Setting<>(64);`
- `public final Setting<Boolean> useSectionBlockIndex = new Setting<>(true);`
- `public final Setting<Boolean> batchOverlayRendering = new Setting<>(true);`

---

## 2. Detailed Unit Designs

### Unit A — `.bcr2` 4-Bit Sparse Section Cache, Dirty-Section Palette Packing & Lock-Free `CachedWorld`

#### A.1 4-Bit Block Taxonomy (`PathingBlockType4.java`)
- Keep existing 2-bit `PathingBlockType` (`AIR`, `WATER`, `AVOID`, `SOLID`) intact for legacy `.bcr` compatibility and `PathingBlockTypeTest`.
- Introduce `baritone.utils.pathing.PathingBlockType4` (16 nibble codes `0..15`):
  - `0` `AIR`: air, non-hazard passable plants (`Blocks.AIR`)
  - `1` `WATER`: still water source (`Blocks.WATER`)
  - `2` `LAVA_OR_FLOWING`: lava or flowing water (`Blocks.LAVA` — triggers both `avoidWalkingInto` and `avoidAdjacentBreaking`)
  - `3` `SOLID`: standard dimension solid (`STONE` / `NETHERRACK` / `END_STONE`; preserves nether-roof `BEDROCK` and bottom-5 `OBSIDIAN` heuristics)
  - `4` `UNBREAKABLE`: bedrock, barrier, end portal frame, command block (`Blocks.BEDROCK`)
  - `5` `HARD_SOLID`: obsidian, crying obsidian, ancient debris, reinforced deepslate (`Blocks.OBSIDIAN`)
  - `6` `FALLING`: sand, red sand, gravel, concrete powder (`Blocks.GRAVEL`)
  - `7` `BOTTOM_SLAB`: bottom slabs (`Blocks.STONE_SLAB`)
  - `8` `STAIR_OR_STEP`: stairs (`Blocks.COBBLESTONE_STAIRS`)
  - `9` `CLIMBABLE`: ladder, vine, scaffolding, weeping/twisting vines (`Blocks.LADDER`)
  - `10` `DOOR_OR_GATE`: doors and fence gates (`Blocks.OAK_DOOR`)
  - `11` `FENCE_OR_WALL`: fences and walls (`Blocks.OAK_FENCE`)
  - `12` `SOUL_SAND`: soul sand (`Blocks.SOUL_SAND`)
  - `13` `MAGMA`: magma block (`Blocks.MAGMA_BLOCK`)
  - `14` `HAZARD`: non-fluid `avoidWalkingInto` blocks — cactus, sweet berry bush, powder snow, wither rose, lit campfire, fire, pointed dripstone, cobweb (`Blocks.CACTUS`)
  - `15` `WATERLOGGED_SOLID`: waterlogged solid-top blocks (`Blocks.STONE_SLAB` top + waterlogged)
- Legacy 2-bit conversion (`PathingBlockType4.fromLegacy2Bit(int bits)`): `0 -> AIR`, `1 -> WATER`, `2 -> LAVA_OR_FLOWING`, `3 -> SOLID`.

#### A.2 Sparse Section `CachedChunk` (`CachedChunk.java`)
- Store `private final byte[][] sections;` of length `numSections = height >>> 4`.
  - Each non-air `16×16×16` section is a `byte[2048]` packing 2 blocks per byte: nibble index `n = (yLocal << 8) | (z << 4) | x`; low nibble for even `x`, high nibble for odd `x`.
  - All-air sections are stored as `null` (`0` bytes in RAM and `0` bytes on disk).
- Retain the existing `BitSet`-based constructors (converting 2-bit `BitSet` into sparse `byte[][] sections`) and retain `static void calculateHeightMap(BitSet data, int height, int[] heightMap)` for full compatibility with `CachedChunkHeightMapTest` and `CachedChunkSpecialYShiftTest`.
- Add primary section-backed constructor `CachedChunk(int x, int z, int minY, int height, byte[][] sections, BlockState[] overview, Map<String, List<BlockPos>> specialBlockLocations, long cacheTimestamp)`.
- Add fast `calculateHeightMapFromSections(byte[][] sections, int[] heightMap)`: scans sections top-down, skips `null` sections in $O(1)$, and unpacks non-zero nibbles directly without allocating `BitSet.toLongArray()`.
- Expose package-private section helpers (`getSection(int sectionIdx)`, `getBlockType4(int x, int adjY, int z)`, `getSectionCount()`, `getMinY()`, `toLegacy2BitByteArray()`) for `.bcr2`/`.bcr` serialization, incremental dirty-section repacking, and Unit B's HPA\* portal extraction.

#### A.3 Palette-Direct & Dirty-Section Packing (`ChunkPacker.java`)
- **Palette-direct section packer (`packSection`):**
  - Reads `IPalettedContainer.IData<BlockState>` once per section (`((IPalettedContainer<BlockState>) bsc).getData()`).
  - `SingleValuePalette`: classifies the single `BlockState` once. If `AIR`, returns `null` immediately (0 allocation). Otherwise fills `byte[2048]` with `(code << 4) | code` in a single `Arrays.fill`.
  - Local palettes (`LinearPalette` / `HashMapPalette`): pre-classifies each palette entry `i = 0..paletteSize-1` once into `byte[] codes`, `boolean[] isWater`, `boolean[] isSpecial`, then unpacks `BitStorage.getRaw()` directly — eliminating per-block `bsc.get()` and repeated block-type classification. Only `isWater` cells perform neighbor flow checks; only `isSpecial` cells record `BlockPos` entries.
  - Falls back cleanly to `bsc.get(x, y1, z)` for `GlobalPalette` or when `data == null`.
- **Incremental dirty-section repacking (`repackDirtySections(CachedChunk previous, LevelChunk chunk, long dirtySectionMask)`):**
  - Reuses all clean `byte[2048]` section arrays from `previous` by reference (cloning only the tiny `byte[numSections][]` spine).
  - Repacks only sections whose bit is set in `dirtySectionMask`.
  - Updates `specialBlockLocations` by retaining entries outside dirty sections and adding freshly scanned entries from dirty sections.
  - Recomputes `overview` only for columns whose surface height changed or fell inside a dirty section.

#### A.4 `.bcr2` Region Serialization & `BaritoneRegion` Compatibility (`CachedRegion.java`, `BaritoneRegion.java`)
- **`.bcr2` binary layout** (`r.<rx>.<rz>.bcr2`, GZIP-compressed, atomic `.tmp` + `CacheFiles.moveIntoPlace`):
  - Header: `int magic = CACHED_REGION_MAGIC_V2` (`0x42435232`, `"BCR2"`), `short version = 1`, `int minY`, `int height`, `short numSections`, `long[16]` chunk presence bitmask (`1024` bits for `32×32` chunks, `(cx << 5) | cz`).
  - **Block 1 — Sparse 4-bit chunk sections** (for each present chunk in `0..1023` order; placed first so Elytra's `BaritoneRegion` stops immediately after reading geometry without parsing metadata):
    - `byte[(numSections + 7) >>> 3]` section presence mask (handles arbitrary datapack heights, 3 bytes for Overworld)
    - For each set bit `s`: `2048` raw bytes of 4-bit section nibbles
  - **Block 2 — Region metadata** (string table + overview + special + timestamps):
    - Region-wide block string table: `int tableSize`, followed by `tableSize` `writeUTF` block identifiers (eliminating up to 262,144 redundant `writeUTF` calls per region!)
    - For each present chunk in `0..1023` order:
      - `overview`: `256` `short` indices into the region string table
      - `special`: `short numTypes`, for each type: `short blockTableId`, `int numPositions`, then `(byte xz, unsigned short shiftedY)` per position
      - `long cacheTimestamp`
- **Load fallback:** `CachedRegion.load()` checks for `r.<rx>.<rz>.bcr2` first; if absent, loads legacy `r.<rx>.<rz>.bcr` seamlessly and upgrades in memory to 4-bit `CachedChunk`s.
- **Save path:** When `Baritone.settings().useBcr2Format.value` is `true` (default), saves `r.<rx>.<rz>.bcr2`; when `false`, saves legacy `r.<rx>.<rz>.bcr`.
- **Elytra `BaritoneRegion` support:** Update [BaritoneRegion.java](../../../src/main/java/baritone/process/elytra/pathfinder/BaritoneRegion.java) to prefer `r.<rx>.<rz>.bcr2` and fall back to `r.<rx>.<rz>.bcr`, parsing magic `CACHED_REGION_MAGIC_V2` by marking any non-zero 4-bit nibble (`code != 0`) as solid in `Chunk` (and preserving full legacy `.bcr` parsing).

#### A.5 Lock-Free `CachedRegion` & `CachedWorld` (`CachedRegion.java`, `CachedWorld.java`)
- **`CachedRegion`:**
  - Replace `CachedChunk[][] chunks` with `AtomicReferenceArray<CachedChunk> chunks = new AtomicReferenceArray<>(1024)` (`(cx << 5) | cz`).
  - Replace `boolean hasUnsavedChanges` with `AtomicBoolean hasUnsavedChanges`.
  - `getBlock`, `isCached`, `getChunk`, `getLocationsOf`, `mostRecentlyModified` become **lock-free** reads with zero monitor acquisition.
  - `updateCachedChunk` publishes atomically via `chunks.set(...)` + `hasUnsavedChanges.set(true)`.
  - `save` / `load` coordinate strictly via a private `ioLock` (so disk I/O never blocks readers or chunk packing).
- **`CachedWorld`:**
  - Replace `synchronized` `Long2ObjectMap<CachedRegion>` with `ConcurrentHashMap<Long, CachedRegion> cachedRegions` — making `getRegion`, `isCached`, and `regionLoaded` **100% lock-free**.
  - Replace global `diskLock` with per-region load locks (`ConcurrentHashMap<Long, Object> regionLoadLocks`), allowing distinct regions to load concurrently while coalescing duplicate loads of the same region.
  - Add dirty-section queuing: `queueDirtySections(LevelChunk chunk, long dirtySectionMask)` merges section masks atomically into `ConcurrentHashMap<ChunkPos, Long> dirtySectionMasks` (`-1L` for full pack), so `PackerThread` runs fast `ChunkPacker.repackDirtySections` on incremental edits and full `ChunkPacker.pack` on chunk load/unload.

---

### Unit B — HPA\* (Hierarchical Pathfinding A\*) Chunk-Portal Graph & ARA\* Macro Guidance

#### B.1 Chunk-Portal Extraction & Intra-Chunk Graph (`baritone.pathing.calc.hpa`)
- **`ChunkColumnAccess`:** Lightweight read interface (`minY()`, `height()`, `blockType4(x, adjY, z)`) with zero-allocation adapters for `CachedChunk`, `LevelChunk`, and `BlockStateInterface` (allowing seamless testing on `InMemoryTestWorld` and live worlds).
- **`ChunkPortal`:** Value record/class storing `(int id, int chunkX, int chunkZ, byte side, int x, int y, int z, int spanMin, int spanMax)` where `side` is `0=N(z=0), 1=S(z=15), 2=W(x=0), 3=E(x=15)`.
- **`ChunkPortalData`:** Immutable per-chunk abstract summary:
  - `ChunkPortal[] portals` (extracted from contiguous walkable runs on all 4 chunk borders; runs longer than 8 blocks split into ≤8-block segments so open plains retain tight portal positions).
  - Symmetric/directed intra-chunk distance matrix `float[] intraCosts` (`portals.length × portals.length`, `Float.POSITIVE_INFINITY` when unreachable within the chunk), computed via a tiny bounded intra-chunk 3D Dijkstra/BFS (walk=4.633, water=7.0, step-up=7.8, drop-1..3=5.0..12.0; avoiding `LAVA_OR_FLOWING`, `HAZARD`, `FENCE_OR_WALL`, `UNBREAKABLE`).
- **`HpaGraph`:**
  - Stored per `CachedWorld` (and usable standalone with any `ChunkAccessProvider` in tests).
  - Lock-free `ConcurrentHashMap<Long, ChunkPortalData>` keyed by `ChunkPos.asLong(cx, cz)`.
  - Automatically invalidates `ChunkPos.asLong(cx, cz)` whenever `CachedWorld.updateCachedChunk` publishes a new `CachedChunk`, and evicts region chunks when a region is pruned.
  - Builds `ChunkPortalData` lazily on demand when queried by `HpaPlanner`.

#### B.2 Macro Portal A\* & Corridor Guidance (`HpaPlanner.java`, `HpaGuidance.java`)
- **`HpaPlanner.plan(HpaGraph graph, ChunkSourceAdapter provider, int startX, int startY, int startZ, int goalX, int goalY, int goalZ, boolean goalHasY, int maxExpandedPortals, long timeoutMs)`:**
  - Connects `(startX, startY, startZ)` to reachable portals of its chunk (or nearest cached chunk within 1 chunk), and connects target chunk portals to `(goalX, goalY, goalZ)`.
  - Runs weighted-1.0 A\* over chunk portals using inter-chunk border transitions (matching opposite sides `N↔S`, `W↔E` with overlapping spans and vertical step `-3..+1`) and intra-chunk `intraCosts`.
  - If the goal chunk is not cached/loaded yet, terminates cleanly at the best frontier portal closest to the goal (provided progress > 2 chunks).
  - Bounded strictly by `maxExpandedPortals = 4096` and `timeoutMs = 15 ms` so macro planning never stalls search startup.
- **`HpaGuidance`:**
  - Holds the abstract portal sequence `List<BetterBlockPos> portals` and a `Long2DoubleOpenHashMap chunkRemainingCost` mapping every chunk on the HPA\* corridor (and its 1-chunk halo) to the **remaining macro cost** along the portal chain (scaled conservatively by `SPRINT_ONE_BLOCK_COST / WALK_ONE_BLOCK_COST` for strict admissibility).
  - **Integration into `AStarPathFinder`:**
    - Constructed once inside `PathingBehavior.createPathfinder()` when `Baritone.settings().useHpaStar.value` is `true`, `goal` is a positional target (`GoalXZ`, `GoalBlock`, `GoalTwoBlocks`, `GoalGetToBlock`, `GoalNear`), horizontal distance `>= Baritone.settings().hpaMinDistance.value` (`64`), and `!(goal instanceof GoalInverted || goal instanceof GoalRunAway)`.
    - During inflated ARA\* passes (`weight > 1.0`): `guidedH(x, y, z)` applies a **corridor-guided heuristic** — chunks on the HPA\* corridor get `max(rawH, corridorRemainingCost * 0.95)`, while chunks off the HPA\* corridor incur a mild off-corridor detour estimate (`rawH + corridorDetourPenalty`) pulling search rapidly along the macro corridor around oceans/walls/canyons!
    - During final `weight == 1.0` refinement (or when `useAraStar` is disabled): uses **strictly raw `goal.heuristic(x, y, z)`** (zero heuristic distortion), preserving 100% provable optimality whenever refinement completes!
    - When `HpaPlanner` finds no connected portal corridor (e.g. player must mine through solid rock or terrain is uncached), `hpaGuidance` is `null` and `AStarPathFinder` runs completely unchanged.

---

### Unit C — Per-Section Inverted Block Index & Upgraded `FasterWorldScanner`

#### C.1 Complete `BlockChangeEvent` Delivery (`MixinClientPlayNetHandler.java`, `GameEventHandler.java`)
- **Problem:** [MixinClientPlayNetHandler.java:149-173](../../../src/launch/java/baritone/launch/mixins/MixinClientPlayNetHandler.java) intercepts `handleBlockUpdate` (single block changes) and only dispatches a fake `ChunkEvent` when the new block is in `BLOCKS_TO_KEEP_TRACK_OF`, never firing `BlockChangeEvent`! Single-block edits therefore bypassed `GameEventHandler.onBlockChange`, `ElytraBehavior.onBlockChange`, dirty-section repacking, and block index invalidation.
- **Fix:** Dispatch `baritone.getGameEventHandler().onBlockChange(new BlockChangeEvent(ChunkPos.containing(pos), Collections.singletonList(new Pair<>(pos, state))))` from `postHandleBlockChange` (matching `postHandleMultiBlockChange`).
- In `GameEventHandler.onBlockChange`:
  - Update `WorldSectionIndex` for the affected `(chunkX, sectionY, chunkZ)` sections.
  - If `Baritone.settings().repackOnAnyBlockChange.value`, compute the dirty `sectionMask` from `event.getBlocks()` and call `cachedWorld.queueDirtySections(chunk, dirtySectionMask)` (using dirty-section incremental packing instead of full chunk repack; keeping the `BLOCKS_TO_KEEP_TRACK_OF` gate for full repack or repacking dirty section whenever a tracked block or cached chunk is modified!).

#### C.2 Per-Section Inverted Block Index (`WorldSectionIndex.java`)
- Keyed weakly per `Level` via a synchronized `WeakHashMap<Level, WorldSectionIndex>` (auto-cleaned on world unload + explicitly cleared on `WorldEvent`).
- Internal thread-safe state (guarded by `StampedLock` — optimistic lock-free reads on scan queries, brief write lock on chunk load/unload/block edit):
  - `IdentityHashMap<Block, LongOpenHashSet> blockToSections` — maps each `Block` to the set of packed `sectionKey = SectionPos.asLong(cx, sy, cz)` whose palette contains that block.
  - `Long2ObjectOpenHashMap<Block[]> sectionToBlocks` — stores the distinct `Block[]` registered for each `sectionKey`, enabling $O(\text{paletteSize})$ clean removal on unload or dirty-section refresh.
  - `LongOpenHashSet indexedChunks` — tracks `ChunkPos.asLong(cx, cz)` already indexed so any chunk loaded before initialization (or modified outside packets) is lazily indexed on first query (**100% recall guarantee**).
- Lifecycle hooks in `GameEventHandler`:
  - `onChunkEvent(POST POPULATE_FULL / POPULATE_PARTIAL)`: `indexChunk(level, chunk)` (~15 µs per chunk, reads only section palettes!).
  - `onChunkEvent(PRE/POST UNLOAD)`: `removeChunk(level, cx, cz)`.
  - `onBlockChange`: `refreshSections(level, chunk, dirtySectionMask)`.
  - `onWorldEvent(POST)`: `clearLevel(oldWorld)`.

#### C.3 Indexed `FasterWorldScanner` (`FasterWorldScanner.java`)
- In `scanChunkRadius(ctx, filter, max, yLevelThreshold, maxSearchRadius)`:
  - When `Baritone.settings().useSectionBlockIndex.value` is `true` and `filter.blocks()` is non-empty:
    1. Obtain `WorldSectionIndex` for `ctx.world()`.
    2. Lazily index any loaded chunk within the clamped `maxSearchRadius` not yet in `indexedChunks` (fast `LongOpenHashSet` check).
    3. Collect the union of matching `sectionKey`s for all `Block`s in `filter.blocks()` within `[playerChunkX ± radius, playerChunkZ ± radius]`.
    4. Sort only those matching `sectionKey`s by `(chunkDistSq, |sectionY - playerSectionY|)` (no sorting of 20,000 empty sections!).
    5. Visit matching sections in nearest-first order, stopping immediately as soon as `blocks.size() >= max` (eliminating `parallelStream().flatMap().limit()` wasted work).
  - Also optimize `getIncludedFilterIndices` to call `palette.valueFor(i)` directly without allocating an intermediate `BlockState[]` array on every section!

---

### Unit D — Batched GPU Submission & Retained Geometry Rendering

#### D.1 Frame Batching (`RenderBatcher.java`, `IRenderer.java`, `MixinWorldRenderer.java`)
- Create `baritone.utils.RenderBatcher`:
  - Tracks `boolean frameActive`, two reusable per-frame line draws (`linesWithDepthDraw`, `linesNoDepthDraw`), and an ordered list of `QueuedDraw(StagedVertexBuffer.Draw draw, RenderType renderType)` for quads/legacy draws.
  - `beginFrame()`: resets per-frame state and sets `frameActive = true`.
  - `acquireLinesBuilder(boolean ignoreDepth)`: lazily appends the shared depth-bucket `StagedVertexBuffer.Draw` once per frame and returns `(BufferBuilder) stagedVertexBuffer.getVertexBuilder(draw)`.
  - `enqueueDraw(Draw draw, RenderType renderType)`: appends a standalone draw (e.g., beacon quads or legacy `startLines`/`endLines` caller) for single-pass submission at frame end.
  - `flushFrame()`:
    1. Ends `frameActive = false`.
    2. If no draws were recorded, returns immediately (0 GPU commands!).
    3. Calls `stagedVertexBuffer.upload()` **once**.
    4. Resolves `ExecuteInfo` for every queued draw (including shared `linesWithDepth` and `linesNoDepth` draws) **before** creating the `RenderPass` so any sequential index buffer resize completes outside the render pass.
    5. Opens **one** `RenderPass` on `Minecraft.getInstance().gameRenderer.mainRenderTarget()` and executes `renderType.prepare().drawFromBuffer(info, renderPass)` for every non-null `ExecuteInfo` (ordering: depth-tested lines → beacon beams → no-depth lines).
    6. Calls `stagedVertexBuffer.endDraw()` in `finally`.
- Wire `IRenderer.beginFrame()` / `IRenderer.flushFrame()` in [MixinWorldRenderer.java](../../../src/launch/java/baritone/launch/mixins/MixinWorldRenderer.java) around the Baritone `onRenderPass` loop (before `stagedVertexBuffer.endFrame()`).
- Add depth-aware overload `IRenderer.startLines(Color color, float alpha, boolean ignoreDepth)` + `IRenderer.startLines(Color color, boolean ignoreDepth)` while keeping all existing `IRenderer` methods 100% source- and binary-compatible (falling back to immediate draw if called outside `beginFrame`/`flushFrame` or when `batchOverlayRendering` is `false`).
- Update `PathRenderer`, `SelectionRenderer`, `SelCommand`, `ElytraBehavior`, and `GuiClick` to use the depth-aware batched `startLines` path.

#### D.2 Retained Path/Selection Geometry & `PathRenderer` Fixes (`RetainedPathGeometry.java`, `PathRenderer.java`)
- **`RetainedPathGeometry`:**
  - Builds and caches collinear-merged world-space line segments into flat primitive arrays (`float[] x1, y1, z1, x2, y2, z2, nx, ny, nz, alpha`, `int count`) keyed by `(positions identity, size, startIndex, offset, asLine, fadeOut, fadeStart0, fadeEnd0)`.
  - Zero heap allocations and zero `Math.sqrt` calls on cache hit; emits directly by subtracting `(vpX, vpY, vpZ)`.
  - Bounded 8-slot cache evicted cleanly when paths change.
- **`PathRenderer` optimizations & fixes:**
  1. **Fix line 291 alpha bug:** Replace `IRenderer.startLines(color, settings.goalRenderLineWidthPixels.value)` with `IRenderer.startLines(color, 0.4F, settings.renderGoalIgnoreDepth.value)`.
  2. **Batch mixed `GoalComposite`s + distance-cull:** Batch all `IGoalRenderPos` children of `GoalComposite` into a single line draw even when non-`IGoalRenderPos` goals are also present, and skip `IGoalRenderPos` sub-goals beyond `(renderDistance + 2) * 16` blocks horizontally from the camera.
  3. **Reuse `baritone.bsi` + tick-cache selection `AABB[]`:** Eliminate per-frame `new BlockStateInterface(...)` allocation in `drawManySelectionBoxes` and cache resolved `AABB[]` per `(collection, gameTime)` so `VoxelShape` queries run at most once per game tick instead of every render frame.
  4. **Throttle live in-progress path snapshots:** Cache `bestPathSoFar` and `pathToMostRecentNodeConsidered` positions per `(currentlyRunning, gameTime)` (20 Hz instead of 240 Hz), eliminating continuous per-frame `Path` allocations during search rendering.

---

## 3. Verification & Testing Strategy

### Automated Unit Tests (under `src/test/java/baritone/`)
1. **`Bcr2CacheAndLockFreeTest`** (`baritone.cache`):
   - Verify all 16 `PathingBlockType4` nibble codes round-trip through sparse `CachedChunk` sections, null air-section compaction, heightmap calculation, and dimension solid/bedrock/obsidian heuristics.
   - Verify `.bcr2` save + reload round-trips sparse sections, overview blocks, special blocks at negative & positive Overworld Y (`minY = -64, height = 384`), and timestamps identically.
   - Verify legacy `.bcr` v1 files still load cleanly into `CachedRegion` and transparently produce equivalent `BlockState`s.
   - Verify `CachedChunk.withUpdatedSections` / incremental dirty-section replacement preserves clean sections by reference while updating dirty sections, heightmaps, and special blocks.
   - Verify concurrent multi-threaded lock-free `CachedRegion.getBlock` + `updateCachedChunk` + `save` runs cleanly under stress without exceptions or torn nulls.
   - Extend `BaritoneRegionTest` with a `.bcr2` region file test confirming Elytra's `NetherPathfinder` parses `.bcr2` regions accurately alongside legacy `.bcr`.
2. **`HpaStarTest`** (`baritone.pathing.calc.hpa`):
   - Build synthetic multi-chunk worlds (e.g., `8×8` chunks = `128×128` blocks) with an ocean/lava barrier and a single bridge/pass, plus a solid canyon wall with a narrow mountain gap:
     - Verify `ChunkPortalExtractor` extracts accurate border portals and intra-chunk distances, and invalidates cleanly on chunk updates.
     - Verify `HpaPlanner` finds a continuous macro portal path around the barrier in `< 15 ms` and gracefully returns empty when disconnected.
     - Verify `AStarPathFinder` with `HpaGuidance` reaches the distant goal across the barrier with fewer expanded nodes on initial pass while preserving valid optimal paths (and `sanityCheck()`).
3. **`WorldSectionIndexTest`** (`baritone.cache`):
   - Build synthetic chunk sections (`PalettedContainer<BlockState>` with `SingleValuePalette`, `LinearPalette`, and `HashMapPalette`):
     - Verify `WorldSectionIndex` indexes sections accurately, skips non-matching sections on query, respects nearest-first ordering and `max` cutoff, updates incrementally on single/multi-block changes, and cleans up cleanly on chunk unload.
     - Verify 100% recall equivalence against direct brute-force section scanning across randomized multi-chunk worlds.
4. **`RetainedPathGeometryAndBatcherTest`** (`baritone.utils`):
   - Verify `RetainedPathGeometry` produces exact collinear-merged world-space segments, normals, and fade alphas matching `PathRenderer`'s original math (both `renderPathAsLine = true` and `false`, with and without `fadeOut`), and hits cache on repeated frames.
   - Verify `RenderBatcher` state machine correctly groups depth-bucketed draws, enforces single upload + single render pass per frame in batched mode, handles empty frames with zero GPU calls, and falls back cleanly when unbatched.

### Required Build & Test Commands
All commands must exit `0` on branch `26.3` (Java 25):
```bash
./gradlew test --no-daemon
./gradlew compileJava compileApiJava compileLaunchJava :fabric:classes :forge:classes :neoforge:classes :tweaker:classes --no-daemon
```

### Deferred In-Game Smoke Checklist (Minecraft `26.3` — run at end of full 5-sub-project roadmap)
- Walk/explore across chunks, quit/rejoin world — verify `.bcr2` region files are written cleanly, legacy `.bcr` caches load without errors, and slabs/stairs/fences/ladders/hazards preserve accurate types when pathing through cached chunks.
- Long-distance `#goto` (300+ blocks) across a cached ocean/mountain range — verify HPA\* macro guidance routes cleanly around barriers with fast convergence.
- `#mine diamond_ore` / `#farm` while placing and breaking blocks — verify near-instant indexed scans and immediate index updates on single-block edits.
- Render active path + `#mine` composite goals + selections + Elytra path — verify batched single-pass overlays, proper goal box alpha (no blown-out opacity), and reduced frame-time jitter.
