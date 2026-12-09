# Sub-Project 6 Design: Crafting, Smelting & Workstation Automation (`26.3`)

**Date:** 2026-12-09
**Branch / Target:** `26.3` (Minecraft `26.3`, Java `25`, Baritone `1.20.0`, multi-loader: `common`, `api`, `launch`, `fabric`, `forge`, `neoforge`, `tweaker`)
**Roadmap Position:** Sub-Project 6 of 8 — Builds on Sub-Projects 1–5 (`488c0e4a`..`9271fa7c`) and live-fix pass (`96852886`); precedes Sub-Project 7 (Combat & PvE Survival) and Sub-Project 8 (Vehicles, Mounts & Wind-Charge Mobility).

---

## 1. Objective & Scope Boundary

Add a complete, reliable, MC `26.3`-native crafting, smelting, and workstation automation subsystem to Baritone without breaking public `baritone.api` contracts or existing tests:

1. **Hybrid `RecipeCatalog` & Recursive `RecipePlanner` (Unit A):** Load MC `26.3`'s bundled vanilla recipe and item-tag JSON catalog lazily (works even before server recipe-book unlock and in headless tests), overlay live `ClientRecipeBook` and `RecipeAccess.stonecutterRecipes()` entries, resolve fuels safely client-side via `DataComponents.COOKING_FUEL`, and solve multi-step recursive AND/OR crafting/smelting/stonecutting dependency plans with byproduct reuse and stock-aware costing.
2. **`WorkstationSession`, Deterministic Slot Drivers & Parallel Multi-Furnace `FurnaceManager` (Unit B):** Discover nearby workstations (`CraftingTable`, `Furnace`, `BlastFurnace`, `Smoker`, `Stonecutter`) via indexed `FasterWorldScanner`, optionally place and reclaim portable workstations, perform throttled container open/sync handshakes, execute deterministic 2×2 / 3×3 crafting and Stonecutter recipes, and run non-blocking parallel multi-furnace smelting with minimal-waste fuel budgeting.
3. **Toggleable `GatherPhase` & `SupplyProcess` Handoff (Unit C):** Coordinate seamlessly with `SupplyProcess` (`-0.5`) to pull owned ingredients/fuel/workstations from shulkers, chests, and ender chests; when `craftAutoGather = true` (or `--gather`), execute a self-contained bounded gathering phase inside `CraftProcess` (with tool-tier bootstrapping) without clobbering any paused underlying worker process.
4. **Opt-In Autonomous Hooks, Public API, Commands & Settings (Unit D):** Expose `ICraftProcess` on `IBaritone`, add `#craft` and `#smelt` commands with tab completion and `--gather`/`--no-gather` overrides, and wire opt-in `autoCraftMissing` (Builder fallback) and `autoCraftTools` (durable tool replacement across Mine/Builder/Farm/RealisticExplorer).

### Explicitly Out of Scope
- Anvil repairing/combining, Smithing Table trims/upgrades, Brewing Stands, Enchanting Tables, and Villager Trading (not part of the approved core-workstation scope).
- Combat / PvE self-defense (deferred to Sub-Project 7).
- Vehicles, mounts, and wind-charge traversal (deferred to Sub-Project 8).
- Multi-bot coordination.

### Unified Process Priority Ladder (`PathingControlManager`)

| Priority | Process | `isTemporary()` | Role |
|---:|---|---|---|
| `5.1` | `InventoryPauserProcess` | `true` | Stationary inventory swap pause |
| `5.0` | `BackfillProcess` | `true` | Hole backfill behind player |
| `0.0` | `#pause` / `ElytraProcess` | `true` / `false` | User pause & 3D Elytra flight |
| `-0.1` | `SafetyRetreatProcess` | `true` | `#human` emergency threat retreat |
| `-0.2` | `AutoEatProcess` | `true` | `#human` hunger/health recovery |
| `-0.3` | `AutoTorchProcess` | `true` | `#human` dark-area torching |
| `-0.5` | `SupplyProcess` | `true` | Shared restock / inventory offload |
| `-0.6` | `CraftProcess` (autonomous hook mode) | `true` | Temporary `autoCraftMissing` / `autoCraftTools` |
| `-1.0` | `CraftProcess` (explicit `#craft`/`#smelt`) & `Builder` / `Mine` / `Farm` / `Explore` / `Follow` / `GetToBlock` / `CustomGoal` / `RealisticExplorer` | `false` | Primary worker processes |

> **Why `-0.6` for autonomous mode:** Placing temporary `CraftProcess` at `-0.6` (strictly below `SupplyProcess` at `-0.5` and above primary workers at `-1.0`) prevents circular preemption. When `CraftProcess` needs raw inputs from shulkers or chests—in either explicit (`-1.0`) or autonomous (`-0.6`) mode—`SupplyProcess (-0.5)` cleanly preempts it without calling `CraftProcess.onLostControl()`, delivers the items, and yields back to `CraftProcess`. Higher-priority `#human` reflexes (`-0.3 .. -0.1`) and `#pause` (`0.0`) preempt both cleanly.

> **Preemption & Cleanup Contract:**
> 1. Whenever `CraftProcess` yields to a higher-priority process, finishes, or is cancelled: if the player's cursor carries a stack (`!menu.getCarried().isEmpty()`), return it to an empty inventory slot before closing; if a non-inventory container screen is open (`!(menu instanceof InventoryMenu)`), call `ctx.player().closeContainer()`.
> 2. When finishing or aborting in temporary (`-0.6`) mode, set `needsSegmentCleanup = true` and emit a single `new PathingCommand(null, PathingCommandType.CANCEL_AND_SET_GOAL)` tick before returning `isActive() == false`, guaranteeing the resumed worker (`Builder`, `Mine`, `Farm`, `RealisticExplorer`) never inherits a stale path segment.
> 3. Track any placed portable workstations and loaded active furnaces across temporary preemptions so resuming after `AutoEat`/`SafetyRetreat` picks up cleanly instead of abandoning furnaces or leaving crafting tables behind.

### New Settings (`src/api/java/baritone/api/Settings.java`)
- `public final Setting<Boolean> craftAutoGather = new Setting<>(false);` — When `true`, `#craft` / `#smelt` (and autonomous craft hooks) automatically gather missing raw blocks from the world if inventory and storage lack them. When `false`, fail fast and report exact missing raw materials.
- `public final Setting<Boolean> craftAllowPlaceWorkstations = new Setting<>(true);` — Allow placing a carried (or freshly crafted) Crafting Table, Furnace, or Stonecutter if none is found nearby.
- `public final Setting<Boolean> craftPickupPlacedWorkstations = new Setting<>(true);` — Break and collect temporary workstations placed by `CraftProcess` once the plan completes or is cancelled (skipped if a furnace still contains items or inventory has no free slot).
- `public final Setting<Integer> craftWorkstationSearchRadius = new Setting<>(32);` — Horizontal block radius to search for existing workstations via `FasterWorldScanner`.
- `public final Setting<Integer> craftMaxParallelFurnaces = new Setting<>(4);` — Maximum number of furnaces to load and poll in parallel during smelting.
- `public final Setting<Integer> craftClickDelayTicks = new Setting<>(1);` — Minimum game ticks between container `windowClick` operations (raise on strict anti-cheat servers).
- `public final Setting<Boolean> craftUseRecipeBookFastPath = new Setting<>(true);` — Attempt `IPlayerController.placeRecipe(...)` when a matching unlocked `RecipeDisplayId` exists in `ClientRecipeBook`, falling back to manual grid clicking if the result slot does not populate within 3 ticks.
- `public final Setting<Integer> craftGatherTimeoutSeconds = new Setting<>(120);` — Hard timeout per gather target when `craftAutoGather` is active.
- `public final Setting<Boolean> autoCraftMissing = new Setting<>(false);` — Opt-in hook allowing `BuilderProcess` to automatically craft/smelt/stonecut missing schematic materials when inventory (and `SupplyProcess`, if enabled) cannot supply them.
- `public final Setting<Boolean> autoCraftTools = new Setting<>(false);` — Opt-in hook allowing active `MineProcess`, `BuilderProcess`, `FarmProcess`, and `RealisticExplorerProcess` runs to craft replacement tools when a required tool is missing or nearly broken.
- `public final Setting<Integer> autoCraftToolDurabilityThreshold = new Setting<>(5);` — Remaining uses at or below which `autoCraftTools` triggers replacement (ignored if a spare tool of equal or higher tier is already in inventory).
- `public final Setting<String> autoCraftMaxToolTier = new Setting<>("iron");` — Maximum tool material tier (`"wood"`, `"stone"`, `"iron"`, `"diamond"`) that `autoCraftTools` may spend from inventory/storage without explicit user request (prevents unexpectedly burning diamonds unless configured).

---

## 2. Detailed Unit Designs

### Unit A — Hybrid `RecipeCatalog` & Recursive `RecipePlanner`

#### A.1 MC `26.3` Verified Recipe, Tag & Fuel Realities
All implementations MUST target these verified MC `26.3` Mojmap APIs and data layouts:
- **Identifiers:** MC `26.3` uses `net.minecraft.resources.Identifier` (not `ResourceLocation`), resolved via `Identifier.tryParse(...)`, `BuiltInRegistries.ITEM.getOptional(id)`, and `BuiltInRegistries.ITEM.getKey(item)`.
- **Bundled Vanilla Recipes (`data/minecraft/recipe/*.json`):** The `26.3` client JAR ships `1,660` standard recipes across the 6 supported types:
  - `minecraft:crafting_shaped` (`827`), `minecraft:crafting_shapeless` (`375`), `minecraft:stonecutting` (`351`), `minecraft:smelting` (`73`), `minecraft:blasting` (`25`), `minecraft:smoking` (`9`).
  - Every ingredient value in these 6 types is either a JSON string (`"minecraft:stick"` or `"#minecraft:planks"`) or a JSON array of strings (`["minecraft:cobblestone", "minecraft:cobbled_deepslate"]`).
  - `result` is always a JSON object containing `"id"` (string), optional `"count"` (int, default `1`), and optional `"components"` (object; recipes with custom `"components"` are skipped for plain-item crafting unless no plain recipe exists).
  - `cookingtime` in `blasting` and `smoking` JSONs is `200`, while `BlastFurnaceBlockEntity` and `SmokerBlockEntity` run at `2×` speed (`effectiveCookTicks = cookingTime / 2`, i.e., `100` ticks/item, consuming the same items-per-fuel count).
- **Bundled Item Tags (`data/minecraft/tags/item/*.json`):** All `values` entries are strings, including `136` nested `#minecraft:...` tag references. Flatten tags recursively with a visited-set cycle guard.
- **ProGuard Safety:** Parse recipe and tag JSONs using Gson's tree API (`JsonParser`, `JsonObject`, `JsonArray`, `JsonElement`)—never reflect-deserialized private POJOs—so ProGuard field obfuscation in `dist/` builds cannot break parsing.
- **Fuel Resolution:** On client, `ItemStack.has(DataComponents.COOKING_FUEL)` is the authoritative validity check (`AbstractFurnaceMenu.isFuel` uses it directly). Do **NOT** call `CookingFuel.burnTime().get(lootContext, ...)` on the client because `ResolvableInt` expects a `ServerLevel` `LootContext`. Instead, resolve burn ticks via a client-safe lookup table in `FuelCatalog` with a conservative `200`-tick fallback for any unknown `COOKING_FUEL`-bearing item.

#### A.2 `RecipeEntry` & `RecipeCatalog` (`baritone.process.craft.RecipeEntry`, `RecipeCatalog`, `FuelCatalog`)
- **`RecipeKind` enum:** `CRAFT_2X2`, `CRAFT_3X3`, `STONECUT`, `SMELT`, `BLAST`, `SMOKE`.
  - A `crafting_shaped` recipe with `width <= 2 && height <= 2` or a `crafting_shapeless` recipe with `ingredients.size() <= 4` is tagged `CRAFT_2X2` (executable in either `InventoryMenu` or `CraftingMenu`). Larger crafting recipes are `CRAFT_3X3`.
- **`IngredientSpec`:** Immutable representation of one recipe slot: `Set<Item> acceptedItems` (resolved from exact item ID, item list, or recursively expanded tag), plus original display label for debugging/logs.
- **`RecipeEntry`:** Immutable record holding:
  - `Identifier id`, `RecipeKind kind`, `Item output`, `int outputCount`
  - `int width`, `int height` (for shaped crafting; `0, 0` otherwise)
  - `List<IngredientSpec> gridSlots` (size `width * height` for shaped, nullable empty cells; flat list for shapeless; size `1` for smelt/blast/smoke/stonecut)
  - `int cookTimeTicks` (`200` smelting, `100` effective blasting/smoking, `0` instant)
  - `boolean hasExtraComponents`
  - Optional `RecipeDisplayId liveDisplayId` (when matched in `ClientRecipeBook`).
- **`RecipeCatalog`:**
  - Thread-safe lazy singleton (`getInstance()`) plus test constructor accepting custom recipe/tag collections.
  - Loads `data/minecraft/tags/item/*.json` and `data/minecraft/recipe/*.json` from classpath/MC client JAR resources by locating an anchor resource (`data/minecraft/recipe/stick.json`) via `ClassLoader` / `BuiltInRegistries.class` and enumerating either its `JarURLConnection`/`ZipFile` entries or exploded directory tree via `Files.walk`, ensuring identical behavior across Fabric, Forge, NeoForge, Tweaker, and JUnit.
  - Indexes `Map<Item, List<RecipeEntry>> byOutput` and `Map<Item, List<RecipeEntry>> smeltByInput`.
  - `overlayLiveBook(LocalPlayer player, ClientLevel level)` merges any unlocked `ClientRecipeBook` `RecipeDisplayEntry` (`ShapedCraftingRecipeDisplay`, `ShapelessCraftingRecipeDisplay`, `FurnaceRecipeDisplay`, `StonecutterRecipeDisplay`) and `level.recipeAccess().stonecutterRecipes()` into a per-plan snapshot, attaching `RecipeDisplayId`s to matching recipes for fast-path execution and exposing custom datapack/modded recipes.
- **`FuelCatalog`:**
  - `boolean isFuel(ItemStack stack)` (checks `stack.has(DataComponents.COOKING_FUEL)` with built-in table fallback for headless tests).
  - `int burnTicks(Item item)` (`LAVA_BUCKET=20000`, `COAL_BLOCK=16000`, `DRIED_KELP_BLOCK=4000`, `BLAZE_ROD=2400`, `COAL/CHARCOAL=1600`, `BAMBOO_BLOCK/LOGS/PLANKS/WOOD=300`, `STICK/SAPLING/BOWL=100`, `BAMBOO/SCAFFOLDING=50`, etc.).
  - `int fuelPreferenceRank(Item item)`: ranks safe everyday fuels highest (`CHARCOAL`, `COAL`, `DRIED_KELP_BLOCK`, `PLANKS`, `BAMBOO`, `STICK`, `LOGS`, `BLAZE_ROD`, `COAL_BLOCK`, `LAVA_BUCKET`) and **excludes** protected/precious/non-fuel-intent items (`SHULKER_BOX`, tools, weapons, armor, `CRAFTING_TABLE`, `CHEST`, `BARREL`, `JUKEBOX`, `BOOKSHELF`, `NOTE_BLOCK`, `SCAFFOLDING` unless explicitly the only fuel) from automatic fuel selection.
  - `Map<Item, Integer> selectMinimalFuel(Map<Item, Integer> availableFuel, int totalItemsToSmelt)`: picks the fuel combination that meets `totalItemsToSmelt * 200` burn ticks with minimum wasted burn ticks (e.g., uses 1 coal for 1–8 items instead of a coal block; combines 1 coal + 1 plank/stick for 9–10 items when available).

#### A.3 Recursive `RecipePlanner` (`baritone.process.craft.RecipePlanner`, `CraftPlan`, `CraftStep`, `MissingMaterialsReport`)
- Pure, stateless, headless-testable planner invoked with a `PlanContext`:
  - `Map<Item, Integer> inventoryStock` (available mutable copy, excluding equipped armor/offhand unless consumable, and excluding protected tools currently needed)
  - `Map<Item, Integer> storageStock` (optional aggregated stock from `SupplyPlanner`: carried shulkers + known world containers, when `autoSupply = true`)
  - `Set<WorkstationKind> nearbyWorkstations` (`CRAFTING_TABLE`, `FURNACE`, `BLAST_FURNACE`, `SMOKER`, `STONECUTTER`)
  - `boolean allowPlaceWorkstations`, `boolean allowGather`, `boolean allowStorage`, `int maxDepth` (default `10`), `ToolTier bestAvailablePickaxeTier`
- **Algorithm (bounded AND/OR DAG search with virtual inventory simulation):**
  1. **Already satisfied:** Consume from `inventoryStock` first (cost `0`), then mark needed pull from `storageStock` (emitting a consolidated `RESTOCK` step).
  2. **Recipe expansion:** For remaining shortfall `deficit` of item `X` at `depth < maxDepth`:
     - Maintain `Set<Item> ancestors` on the recursion stack to prevent cycles (e.g., `iron_ingot <-> iron_block <-> iron_nugget`, `bamboo <-> bamboo_block`).
     - Candidate recipes for `X` are scored and tried in deterministic preference order:
       - Direct craft using already-owned ingredients beats multi-hop recursion.
       - `CRAFT_2X2` beats `CRAFT_3X3` (zero workstation overhead).
       - `STONECUT` beats `CRAFT_3X3` when a stonecutter is nearby/carried and yields better material ratio (e.g., `1 stone -> 1 stone_stairs` vs `6 -> 4`).
       - `BLAST` (ores/metals) and `SMOKE` (foods) beat `SMELT` when a Blast Furnace / Smoker is nearby or carried (`2×` faster).
       - Avoid recipes with extra `components` when a plain recipe exists.
     - For each candidate recipe, compute `batches = ceil(deficit / recipe.outputCount)`, snapshot virtual inventory/plan state, recursively satisfy each distinct ingredient requirement (choosing the cheapest accepted item in `IngredientSpec` — preferring items already in inventory, then storage, then lowest-depth craftable, then gatherable), and credit any excess `batches * outputCount - deficit` back into virtual `inventoryStock` so later sibling branches reuse leftovers (e.g., 4 planks crafted for 2 sticks leaves 2 planks available for a wooden pickaxe!).
     - If a recipe requires a `CRAFT_3X3`, `SMELT`/`BLAST`/`SMOKE`, or `STONECUT` workstation that is neither nearby nor in inventory/storage and `allowPlaceWorkstations = true`, recursively insert obtaining that workstation (`CRAFTING_TABLE`, `FURNACE`, `STONECUTTER`) into the plan before the step!
     - If a plan includes any `SMELT`/`BLAST`/`SMOKE` steps, aggregate total smelted item count and satisfy fuel requirements via `FuelCatalog.selectMinimalFuel(...)` (falling back to crafting charcoal/planks or gathering coal/logs when `allowGather = true`).
  3. **Gather fallback (`allowGather = true`):** If no owned/stored recipe branch succeeds and `GatherSourceRegistry` lists a gatherable world block for `X`:
     - Verify `bestAvailablePickaxeTier >= source.minPickaxeTier`; if insufficient, recursively plan crafting the minimum required pickaxe first (e.g., `wood -> stone` pickaxe before gathering `raw_iron`!).
     - Emit a `GATHER(X, deficit, sourceBlocks)` step.
  4. **Plan consolidation & output:**
     - Consolidate all `RESTOCK` requirements into leading `RESTOCK` step(s), merge adjacent identical `GATHER` steps, keep topological order for `CRAFT_2X2` / `CRAFT_3X3` / `STONECUT` / `SMELT` steps, and return `PlanResult.success(CraftPlan)` or `PlanResult.missing(MissingMaterialsReport)` containing the lowest-shortfall branch's exact raw missing items + missing workstation/fuel reason.

---

### Unit B — `WorkstationSession`, Slot Drivers & Multi-Furnace `FurnaceManager`

#### B.1 `IPlayerController` Additions (`src/api/java/baritone/api/utils/IPlayerController.java` & `BaritonePlayerController.java`)
Add two backward-compatible `default` methods (with complete Javadoc for `-Xwerror`):
- `default void clickMenuButton(int windowId, int buttonId) {}` → implemented in `BaritonePlayerController` via `mc.gameMode.handleInventoryButtonClick(windowId, buttonId)`.
- `default void placeRecipe(int windowId, RecipeDisplayId recipeId, boolean shiftDown) {}` → implemented in `BaritonePlayerController` via `mc.gameMode.handlePlaceRecipe(windowId, recipeId, shiftDown)`.

#### B.2 `WorkstationSession` (`baritone.process.craft.WorkstationSession`)
Encapsulates locating, placing, opening, synchronizing, closing, and reclaiming world workstations:
- **Workstation discovery:** Queries `FasterWorldScanner.INSTANCE.scanChunkRadius(...)` within `craftWorkstationSearchRadius` for matching blocks (`Blocks.CRAFTING_TABLE`, `Blocks.FURNACE`, `Blocks.BLAST_FURNACE`, `Blocks.SMOKER`, `Blocks.STONECUTTER`), skipping blacklisted positions and sorting by Euclidean distance to `ctx.playerFeet()`.
- **Portable placement (`craftAllowPlaceWorkstations`):**
  - Searches candidate air blocks within Manhattan distance `1..3` of `ctx.playerFeet()` that are not player feet/head, have a solid supporting block below (`MovementHelper.canWalkOn`), are not in liquid/fire, and have clear line-of-sight placement face via `RotationUtils.reachable(...)`.
  - Selects the workstation item onto the hotbar (`InventoryBehavior.selectThrowaway` / `attemptToPutOnHotbar`), aims via `LookBehavior` (respecting `slewRateAiming` / `isAimSettled`), right-clicks to place, and records the `BlockPos` in `placedWorkstations` (tagged with `WorkstationKind` and `Item`).
- **Throttled open & content-sync handshake:**
  - Paths to `new GoalGetToBlock(pos)` (or `GoalNear(pos, 2)` when already adjacent and within reach).
  - Once within reach (`RotationUtils.reachable(ctx, pos, reach)`), aims at the block, waits for `LookBehavior.isAimSettled()` when `slewRateAiming` is enabled, and right-clicks with a `>= 10`-tick `openClickCooldown` (preventing duplicate open packets from resetting or sticking the screen, matching the live-verified `SupplyProcess` fix in `96852886`).
  - Waits for `ctx.player().containerMenu` to be the expected menu class (`CraftingMenu`, `AbstractFurnaceMenu`, `StonecutterMenu`) AND synchronized (`menu.getStateId() > 0` or settled for `>= 4` ticks) before allowing drivers to send clicks.
  - On timeout (`60` ticks without opening), blacklists `pos` for the current plan and picks the next candidate or places a portable workstation.
- **Safe close & reclamation (`craftPickupPlacedWorkstations`):**
  - `safeCloseMenu(ctx, controller)`: if `!menu.getCarried().isEmpty()`, clicks the first empty player-inventory slot to put it back; then calls `ctx.player().closeContainer()` if a container menu is open.
  - At plan completion or explicit cancel, for each `pos` in `placedWorkstations`: skips if `pos` is a furnace tracked as still containing items or if `SupplyPlanner.countFreeSlots(...) == 0` (logs a clear warning instead of losing items); otherwise paths next to `pos`, equips best tool (`ToolSet`), breaks the block, waits up to `30` ticks moving onto the dropped `ItemEntity` to collect it, and removes `pos` from `placedWorkstations`.

#### B.3 `CraftingDriver` (`baritone.process.craft.CraftingDriver`)
Drives both 2×2 (`InventoryMenu`, `containerId == 0`, slots `1..4`, result `0`, player inv `9..35`, hotbar `36..44` — executable directly via `windowClick(0, ...)` once any external container is closed, without needing to open `InventoryScreen`) and 3×3 (`CraftingMenu`, slots `1..9`, result `0`, player inv `10..36`, hotbar `37..45`):
- **Pre-craft cleanup:** Before placing a recipe, shift-clicks any leftover items currently sitting in grid slots (`1..4` or `1..9`) back into player inventory so stray blocks never corrupt the recipe.
- **Fast path (`craftUseRecipeBookFastPath`):** If `step.recipe.liveDisplayId != null`, calls `controller.placeRecipe(menu.containerId, id, batchCount > 1)` and waits up to `3` ticks for `menu.getSlot(0).getItem()` to match `step.recipe.output`; on mismatch or timeout, clears grid and seamlessly falls back to manual clicking.
- **Manual deterministic clicker (works for ALL unlocked & locked recipes):**
  - Computes target batch size bounded by:
    - `remainingNeededBatches`
    - `minIngredientStackLimit` across required grid cells
    - `outputMaxStackSize / recipe.outputCount` (e.g., `1` for tools/doors/boats so non-stackable outputs never stall or drop!)
    - available free inventory slots (`>= 1` free slot required when output cannot stack into existing partial stacks).
  - For each non-empty recipe cell `(row, col)` → menu slot `gridStart + row * gridWidth + col`:
    - Finds matching player-inventory slot(s) (respecting `IngredientSpec.acceptedItems`, pulling from multiple partial stacks if needed), picks up stack (`ContainerInput.PICKUP`, button `0`), places exact `batchSize` items into the grid slot (left-click when cursor count `<= remainingForCell`, right-click when cursor count `> remainingForCell`, keeping the cursor stack active across sibling cells sharing the same item before returning any remainder to inventory).
    - Respects `craftClickDelayTicks` between clicks (`>= 1` tick).
  - **Result verification & extraction:** Waits up to `5` ticks for `menu.getSlot(0).getItem().is(step.recipe.output)`, then extracts via `ContainerInput.QUICK_MOVE` on slot `0` (or `PICKUP` into an empty inventory slot for single non-stackable crafts), verifies inventory count increased, and handles container leftovers (e.g., empty buckets left in grid after crafting cake/milk recipes) by clearing grid slots before the next batch.

#### B.4 `StonecutterDriver` (`baritone.process.craft.StonecutterDriver`)
Drives `StonecutterMenu` (`INPUT_SLOT = 0`, `RESULT_SLOT = 1`, player inv `2..28`, hotbar `29..37`):
1. Clears any unexpected item in `INPUT_SLOT (0)` back to inventory.
2. Places needed input count (capped by stack size and free inventory capacity) into `INPUT_SLOT (0)`.
3. Scans `menu.getVisibleRecipes().entries()` (`SelectableRecipe.SingleInputSet<StonecutterRecipe>`), resolving each entry's display output `ItemStack` to locate the `buttonIndex` producing `step.recipe.output`.
4. Calls `controller.clickMenuButton(menu.containerId, buttonIndex)` (`handleInventoryButtonClick`).
5. Waits up to `5` ticks for `menu.getSlot(1).getItem().is(step.recipe.output)`, then shift-clicks `RESULT_SLOT (1)` (`ContainerInput.QUICK_MOVE`) until `remaining` is met (re-clicking button if server resets selection between stacks), and returns any leftover input from slot `0` back to inventory before closing.

#### B.5 Parallel Multi-Furnace `FurnaceManager` (`baritone.process.craft.FurnaceManager`)
Drives `AbstractFurnaceMenu` (`INGREDIENT_SLOT = 0`, `FUEL_SLOT = 1`, `RESULT_SLOT = 2`, player inv `3..29`, hotbar `30..38`):
- **Furnace selection & routing:**
  - Discovers up to `craftMaxParallelFurnaces` reachable furnaces within `craftWorkstationSearchRadius`, prioritizing `BlastFurnace` for `BLAST`-eligible items and `Smoker` for `SMOKE`-eligible items, then regular `Furnace`s.
  - If `0` compatible furnaces exist and `craftAllowPlaceWorkstations = true`, places `1` carried/crafted `Furnace` (or more if multiple furnaces are already carried and batch size `>= 16`).
- **Batch splitting & minimal fuel budgeting:**
  - Splits `totalInputCount` across `K` selected furnaces (preferring `2×`-speed Blast/Smoker furnaces with `2×` weight so all furnaces finish near the same wall-clock time!).
  - Computes minimal-waste fuel per furnace via `FuelCatalog.selectMinimalFuel(...)` (accounting for any existing `litTimeRemaining` / fuel already in slot `1` when opened!).
- **Non-blocking state machine (`LOADING` → `POLLING` → `HARVESTING`):**
  1. Visits each assigned furnace, opens via `WorkstationSession`, harvests any existing output in slot `2` first (unless it blocks the desired output item—in which case skip that busy furnace and pick another), inserts its assigned input share into slot `0` and minimal fuel share into slot `1`, records `estimatedReadyTick = currentTick + effectiveCookTicks * loadedCount`, and **closes the GUI**.
  2. While furnaces are cooking, `CraftProcess` stands safely near the furnace cluster (emitting `REQUEST_PAUSE` with `null` goal so `#human` reflexes, eating, and user `#pause` remain completely responsive) and checks `currentTick >= earliestReadyTick` (or polls every `40` ticks if a batch is small).
  3. On ready, opens each furnace, shift-clicks `RESULT_SLOT (2)` into inventory, checks remaining input in slot `0` and `menu.isLit()` / `menu.getBurnProgress()` to top up fuel if needed or schedule the next poll, and clears the furnace from `activeFurnaces` once slot `0` and slot `2` are empty.

---

### Unit C — Toggleable `GatherPhase` & `SupplyProcess` Handoff

#### C.1 `SupplyProcess` Coordination
- When `Baritone.settings().autoSupply.value` is `true`, `CraftProcess` queries `baritone.getSupplyProcess().getPlanner()` (carried shulkers + known containers) during `RecipePlanner` planning.
- If the resulting `CraftPlan` begins with a `RESTOCK(Map<Item, Integer>)` step:
  - `CraftProcess` invokes `baritone.getSupplyProcess().requestRestock(restockItems)` and transitions to `State.AWAITING_SUPPLY`.
  - Because `SupplyProcess` runs at `-0.5` (`> -0.6` and `> -1.0`), `PathingControlManager` immediately gives control to `SupplyProcess` without calling `CraftProcess.onLostControl()`.
  - Once `SupplyProcess.isSupplying()` returns `false`, `CraftProcess` re-checks inventory: if restock succeeded, it advances to the next plan step; if restock came up short, it re-plans with `allowStorage = false` (falling back to `GatherPhase` if `craftAutoGather` is enabled, or reporting exact `MissingMaterialsReport`).

#### C.2 `GatherSourceRegistry` & Self-Contained `GatherPhase` (`baritone.process.craft.GatherSourceRegistry`, `GatherPhase`)
- Activated **only** when `effectiveGatherEnabled` is `true` (`gatherOverride != null ? gatherOverride : Baritone.settings().craftAutoGather.value`).
- **`GatherSourceRegistry`:** Maps standard raw craft/smelt inputs to `(List<Block> sourceBlocks, ToolTier minPickaxeTier, boolean preferVeinClustering)`:
  - Wood logs (`OAK_LOG`, `SPRUCE_LOG`, `BIRCH_LOG`, `JUNGLE_LOG`, `ACACIA_LOG`, `DARK_OAK_LOG`, `MANGROVE_LOG`, `CHERRY_LOG`, `PALE_OAK_LOG`, `POPLAR_LOG` → `ToolTier.NONE`)
  - Stone/cobble (`COBBLESTONE` ← `STONE`/`COBBLESTONE`, `COBBLED_DEEPSLATE` ← `DEEPSLATE` → `ToolTier.WOOD`)
  - Coal (`COAL` ← `COAL_ORE`/`DEEPSLATE_COAL_ORE` → `ToolTier.WOOD`)
  - Raw metals (`RAW_IRON` ← `IRON_ORE`/`DEEPSLATE_IRON_ORE` → `ToolTier.STONE`; `RAW_COPPER` ← `COPPER_ORE`/`DEEPSLATE_COPPER_ORE` → `ToolTier.STONE`; `RAW_GOLD` ← `GOLD_ORE`/`DEEPSLATE_GOLD_ORE` → `ToolTier.IRON`)
  - Gems/minerals (`DIAMOND`, `REDSTONE`, `LAPIS_LAZULI`, `EMERALD`, `QUARTZ`, `AMETHYST_SHARD` with exact vanilla tier requirements)
  - Bulk/surface blocks (`SAND`, `RED_SAND`, `GRAVEL`, `CLAY_BALL` ← `CLAY`, `DIRT`, `NETHERRACK`, `SOUL_SAND`, `OBSIDIAN` → `ToolTier.DIAMOND`, `SUGAR_CANE`, `BAMBOO`, `CACTUS`).
- **`GatherPhase` execution (self-contained inside `CraftProcess`):**
  - Never calls `baritone.getMineProcess().mine(...)`, so an underlying paused `MineProcess` (e.g., when `autoCraftTools` preempts `#mine diamond_ore` to grab logs for sticks) retains 100% of its targets, blacklist, and strip-mine lattice state!
  - Uses `FasterWorldScanner.INSTANCE.scanChunkRadius(...)` with `BlockOptionalMetaLookup(sourceBlocks)` + `OreVeinClusterer` (for ores) to locate reachable targets within `64` blocks, picks up nearby matching `ItemEntity` drops first, paths via `GoalComposite` of `GoalTwoBlocks` / `GoalBlock` using a fresh `CalculationContext(baritone, true)` (enabling breaking), blacklists unreachable blocks on `calcFailed`, and stops immediately once `inventoryCount(targetItem) >= neededCount` or `craftGatherTimeoutSeconds` elapses.

---

### Unit D — Autonomous Hooks, Public API, Commands & Verification

#### D.1 Public API (`src/api/java/baritone/api/process/ICraftProcess.java` & `IBaritone.java`)
- **`ToolKind` enum** (nested in `ICraftProcess`): `PICKAXE`, `SHOVEL`, `AXE`, `HOE`.
- **`ICraftProcess extends IBaritoneProcess`** (full Javadoc on every type/method for `-Xwerror`):
  - `boolean craft(Item item, int count, Boolean gatherOverride)` — Explicit primary-mode (`-1.0`) craft request (`gatherOverride == null` uses `settings().craftAutoGather`).
  - `boolean smelt(Item itemOrInput, int count, Boolean gatherOverride)` — Explicit primary-mode (`-1.0`) smelt request; accepts either a smeltable input (e.g., `Items.RAW_IRON`) or a smelting output (e.g., `Items.IRON_INGOT`).
  - `boolean requestCraftMissing(Map<Item, Integer> missingItems)` — Autonomous temporary-mode (`-0.6`) request used by `BuilderProcess` (`autoCraftMissing`).
  - `boolean requestToolReplacement(ToolKind kind)` — Autonomous temporary-mode (`-0.6`) request used by `ToolReplacementMonitor` (`autoCraftTools`).
  - `boolean isCrafting()`
  - `String statusSummary()`
  - `void cancel()`
- **`IBaritone.java`:**
  - `default ICraftProcess getCraftProcess() { return null; }`
- **`Baritone.java`:** Register `this.craftProcess = this.registerProcess(CraftProcess::new);` and return it from `getCraftProcess()`.

#### D.2 Autonomous Hooks (`BuilderProcess`, `ToolReplacementMonitor`)
Both hooks are **off by default** (`autoCraftMissing = false`, `autoCraftTools = false`):
- **`BuilderProcess` (`autoCraftMissing`):**
  - At [BuilderProcess.java:645-666](../../../src/main/java/baritone/process/BuilderProcess.java#L645-L666), after `autoSupply` is attempted (or immediately if `autoSupply = false`), if `Baritone.settings().autoCraftMissing.value && !craftAttemptedForMissing && !lastMissingItems.isEmpty() && baritone.getCraftProcess() != null`:
    - Set `craftAttemptedForMissing = true` (reset to `false` once a valid goal resumes, mirroring `supplyAttemptedForMissing`) and call `baritone.getCraftProcess().requestCraftMissing(lastMissingItems)`.
    - If accepted, pause and let `CraftProcess (-0.6)` run; if rejected (uncraftable or missing raw inputs), record failed items in `CraftProcess`'s per-item failure cooldown (`600` ticks) and fall through cleanly to Builder's normal pause/layer-skip behavior.
- **`ToolReplacementMonitor` (`baritone.process.craft.ToolReplacementMonitor`):**
  - Pure, headless-testable helper consulted periodically (every `20` ticks, throttled) from `MineProcess`, `BuilderProcess`, `FarmProcess`, and `RealisticExplorerProcess` when `Baritone.settings().autoCraftTools.value` is `true` and `!craftProcess.isCrafting()`.
  - Inspects player inventory for the needed `ToolKind` (`PICKAXE` for `MineProcess`/`RealisticExplorerProcess`, `HOE` for `FarmProcess`, or the best broken/low-durability tool needed by `BuilderProcess`):
    - If any tool of that `ToolKind` exists with remaining durability `> autoCraftToolDurabilityThreshold`, returns `Optional.empty()` (no-op; never wastes materials when a spare exists!).
    - Otherwise picks the highest craftable tier `<= autoCraftMaxToolTier` (`diamond` → `iron` → `stone` → `wood`) according to `RecipePlanner`, honoring a per-`ToolKind` failure cooldown (`600` ticks) so missing materials never trigger repeat planning spam.

#### D.3 CLI Commands (`CraftCommand`, `SmeltCommand`, registered in `DefaultCommands.java`)
- **`#craft`** (aliases: `"craft"`):
  - `#craft [--gather|--no-gather] <item> [count]` (default `count = 1`; item parsed via `ItemById.INSTANCE`, tab-completed with `--gather`, `--no-gather`, `status`, `cancel`, and craftable item IDs).
  - `#craft status` — reports active step (`step 2/5: Crafting 16x oak_planks`), in-flight furnaces, or idle status.
  - `#craft cancel` (alias `stop`) — safely closes container, reclaims placed workstations if enabled, and cancels.
  - On planning failure, prints a concise human-readable `MissingMaterialsReport` (e.g., `Cannot craft 1x iron_pickaxe: missing 3x iron_ingot (or 3x raw_iron + fuel). Enable craftAutoGather or pass --gather to harvest raw materials.`).
- **`#smelt`** (aliases: `"smelt"`, `"cook"`):
  - `#smelt [--gather|--no-gather] <input_or_output_item> [count]` (default `count = 1`; if `<item>` is a smeltable input like `raw_iron` or `cobblestone`, resolves to its smelting output; if `<item>` is a smelting output like `iron_ingot` or `cooked_beef`, plans smelting for that output; tab-completes flags, subcommands, and all smeltable inputs + outputs).
  - `#smelt status` / `#smelt cancel` — delegates to `ICraftProcess`.

---

## 3. Verification & Testing Strategy

### Automated Unit Tests (under `src/test/java/baritone/process/craft/`)
1. **`UnitARecipeCatalogAndPlannerTest`:**
   - Bootstrapping MC `26.3`, verify `RecipeCatalog` loads all `>= 1,600` bundled vanilla recipes across all 6 `RecipeKind`s (`crafting_shaped`, `crafting_shapeless`, `stonecutting`, `smelting`, `blasting`, `smoking`) and flattens nested `#minecraft:...` item tags (including `#minecraft:planks`, `#minecraft:logs`, `#minecraft:iron_tool_materials`).
   - Verify recursive multi-step planning: `oak_log` → `oak_planks` → `stick` + `crafting_table` → `wooden_pickaxe`; `oak_log` + `raw_iron` + `coal` + `cobblestone` → `furnace` + `iron_ingot` + `iron_pickaxe`.
   - Verify excess byproduct reuse (e.g., `1 oak_log -> 4 planks` covers both `2 sticks` and remaining planks without double-counting logs).
   - Verify cycle guard (`iron_ingot <-> iron_block <-> iron_nugget`, `wheat <-> hay_block`) terminates cleanly without stack overflow.
   - Verify Stonecutter preference (`1 stone -> 1 stone_stairs` over `6 -> 4` table craft when stonecutter is available), Blast Furnace / Smoker preference over Furnace, and accurate `MissingMaterialsReport` when stock is short with `allowGather = false`.
   - Verify `FuelCatalog`: `DataComponents.COOKING_FUEL` detection, protected-item exclusion (never selects tools/shulkers/crafting tables), and minimal-waste fuel selection (`1 coal` for `8` items, not a coal block).
2. **`UnitBWorkstationAndFurnaceTest`:**
   - Verify 2×2 (`InventoryMenu` slots `1..4`) and 3×3 (`CraftingMenu` slots `1..9`) shaped & shapeless grid coordinate mapping, batch clamping for non-stackable items (tools/boats/doors = batch `1`), and free-slot bounds.
   - Verify `StonecutterDriver` recipe index matching against `SelectableRecipe` outputs.
   - Verify `FurnaceManager` parallel batch splitting across `BlastFurnace` (`2×` weight) + `Furnace` (`1×` weight), fuel split budgeting, non-blocking poll tick estimation, and portable workstation reclamation guard (refuses to break furnace holding uncollected items or when inventory is full).
3. **`UnitCGatherAndSupplyTest`:**
   - Verify `craftAutoGather = false` fails fast with `MissingMaterialsReport` while `craftAutoGather = true` emits `GATHER` steps from `GatherSourceRegistry`.
   - Verify tool-tier bootstrapping: gathering `raw_iron` with bare hands inserts crafting `wooden_pickaxe` → `stone_pickaxe` before `GATHER(raw_iron)`.
   - Verify `SupplyPlanner` storage stock is preferred over `GATHER` when `autoSupply = true`, emitting a leading `RESTOCK` step before crafting.
4. **`UnitDAutonomousHooksAndCommandsTest`:**
   - Verify `CraftProcess` priority contract: explicit mode (`-1.0`, `isTemporary() == false`), autonomous mode (`-0.6`, `isTemporary() == true`), strictly below `SupplyProcess (-0.5)` and above `BuilderProcess / MineProcess (-1.0)`.
   - Verify `ToolReplacementMonitor`: triggers at durability `<= threshold`, skips when a spare exists, caps tier at `autoCraftMaxToolTier`, and respects failure cooldown.
   - Verify `#craft` and `#smelt` CLI parsing: `--gather` / `--no-gather` overrides, default count `1`, `#smelt raw_iron 16` vs `#smelt iron_ingot 16` equivalence, `status` / `cancel`, and tab completion.

### Required Build & Test Commands
All commands must exit `0` on branch `26.3` (Java `25`):
```bash
./gradlew test --no-daemon
./gradlew compileJava compileApiJava compileLaunchJava :fabric:classes :forge:classes :neoforge:classes :tweaker:classes --no-daemon
./gradlew javadoc --no-daemon
```

### Live In-Game Smoke Checklist (Minecraft `26.3` — per `AGENTS.md` before any PR)
- **Unit A & B (Crafting & Stonecutter):** From raw `oak_log` only, run `#craft crafting_table`, `#craft chest`, and `#craft iron_pickaxe` (with iron ingots + logs) verifying 2×2 inventory craft, portable crafting table place → 3×3 craft → break & collect pickup, and `#craft stone_bricks 32` / `#craft stone_stairs 16` using a nearby or portable Stonecutter.
- **Unit B (Multi-Furnace Smelting):** Place a `BlastFurnace` + `Furnace` (and a `Smoker` for food); run `#smelt raw_iron 32` and `#smelt beef 16` verifying parallel split, minimal coal loading, non-blocking GUI close while cooking, and full harvest.
- **Unit C (`craftAutoGather` & `SupplyProcess`):**
  - With `craftAutoGather = false` and missing inputs, verify `#craft iron_pickaxe` prints exact missing materials without mining.
  - With `autoSupply = true` and ingredients inside a carried shulker / nearby chest, verify `SupplyProcess (-0.5)` fetches inputs and returns cleanly to `CraftProcess`.
  - With `#craft --gather stone_pickaxe` and empty inventory near trees + stone, verify automatic wood → wooden pickaxe → cobble → stone pickaxe loop.
- **Unit D (Autonomous Hooks & `#human` Coexistence):**
  - Run `#build` with `autoCraftMissing = true` when holding oak logs/planks for missing stairs/slabs — verify temporary `-0.6` crafting resumes the build seamlessly without losing schematic state.
  - Run `#mine stone` with `autoCraftTools = true` and a 3-durability pickaxe + cobble & sticks — verify automatic pickaxe replacement resumes mining without losing `MineProcess` state.
  - Trigger a creeper / low hunger while `CraftProcess` has a Crafting Table / Furnace open with `#human on` — verify clean screen close, preemption by `SafetyRetreat` / `AutoEat`, and clean resume afterward.
