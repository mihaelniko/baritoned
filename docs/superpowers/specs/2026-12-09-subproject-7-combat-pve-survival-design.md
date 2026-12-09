# Sub-Project 7 Design: Combat & PvE Survival (`26.3`)

**Date:** 2026-12-09
**Branch / Target:** `26.3` (Minecraft `26.3`, Java `25`, Baritone `1.20.0`, multi-loader: `common`, `api`, `launch`, `fabric`, `forge`, `neoforge`, `tweaker`)
**Roadmap Position:** Sub-Project 7 of 8 — Builds on Sub-Projects 1–6 (`488c0e4a`..`7f40e9bb`); precedes Sub-Project 8 (Vehicles, Mounts & Wind-Charge Mobility).

---

## 1. Objective & Non-Disruptive Design Contract

Add a complete, reliable, MC `26.3`-native Combat & PvE Survival subsystem to Baritone that **works seamlessly alongside any larger running goal** (`#mine`, `#build`, `#farm`, `#explore`, `#rexplore`, `#craft`, `#goto`, `#follow`) without cancelling, resetting, or derailing that goal:

1. **Pure MC `26.3` Threat, Neutrality, Weapon & Armor Intelligence (Unit A):** Classify MC `26.3` hostile, neutral, boss, and projectile entities accurately (never provoking peaceful or unprovoked neutral mobs), score incoming projectile danger (`DEFLECT` / `SHIELD` / `SIDESTEP`), select optimal melee/ranged/mace/spear weapons using real `DataComponents.ATTRIBUTE_MODIFIERS` + target-specific enchantments, and evaluate armor/totem upgrades respecting Elytra, Nether Piglin-safe gold armor, and Curse of Binding.
2. **Combat Controller Hooks, Ballistics, Execution Drivers & Passive `SurvivalGearBehavior` (Unit B):** Extend `IPlayerController` with backward-compatible `attackEntity`, `releaseUsingItem`, and `getEntityReachDistance`; solve ballistic lead trajectories for bows/crossbows; execute attack-cooldown-timed melee hits, safe jump-crits, Mace smash attacks, Creeper knockback-kiting, shield blocking/timing, and Ghast fireball / Breeze wind-charge deflection; and run passive zero-disruption `AutoTotem` & `AutoArmor` in `SurvivalGearBehavior`.
3. **Non-Disruptive Tethered `CombatProcess` & `CombatTactics` (Unit C):** Run PvE self-defense (`DEFEND`) and area sentry (`GUARD`) as a **temporary** process at priority **`-0.15`** (`isTemporary() == true`) with an engagement anchor + leash radius (`combatLeashRadius`), hotbar restoration, in-place `REQUEST_PAUSE` preference for close-range kills, single-tick temporary `CANCEL_AND_SET_GOAL(null)` cleanup when movement was used, unreachable-target blacklisting, combat timeout guard, combat eating, and harmonious coordination with `SafetyRetreatProcess` (`-0.1`). Reserve primary-worker priority (`-1.0`, `isTemporary() == false`) strictly for explicit `#combat hunt` / `#fight`.
4. **Public API, Commands, Settings & Full Verification (Unit D):** Expose `ICombatProcess` on `IBaritone`, wire `CombatProcess` and `SurvivalGearBehavior` in `Baritone`, register `#combat` (`#pve`) and `#fight` (`#hunt`) CLI commands with tab completion, add safe opt-in settings in `Settings`, and verify every layer with headless unit tests and multi-loader builds.

### Explicitly Out of Scope
- Vehicles, mounts, boats, happy ghasts, horses, and wind-charge traversal jumps (deferred to Sub-Project 8).
- PvP crystal/anchor automation or server-exploiting combat hacks (Baritone combat respects MC `26.3` attack cooldowns, interaction range, LOS, and optional `#human` vision + slew-rate aiming).
- Multi-bot squad combat coordination.

### Unified Process Priority Ladder (`PathingControlManager`)

| Priority | Process | `isTemporary()` | Role |
|---:|---|---|---|
| `5.1` | `InventoryPauserProcess` | `true` | Stationary inventory swap pause |
| `5.0` | `BackfillProcess` | `true` | Hole backfill behind player |
| `0.0` | `#pause` / `ElytraProcess` | `true` / `false` | User pause & 3D Elytra flight |
| `-0.1` | `SafetyRetreatProcess` | `true` | `#human` emergency low-HP / unkillable threat retreat (yields to active `CombatProcess` when healthy & fighting) |
| `-0.15` | `CombatProcess` (`DEFEND` / `GUARD`) | `true` | Non-disruptive PvE self-defense & area guard (tethered leash, zero worker state loss) |
| `-0.2` | `AutoEatProcess` | `true` | `#human` hunger/health recovery |
| `-0.3` | `AutoTorchProcess` | `true` | `#human` dark-area torching |
| `-0.5` | `SupplyProcess` | `true` | Shared restock / inventory offload |
| `-0.6` | `CraftProcess` (autonomous hook mode) | `true` | Temporary `autoCraftMissing` / `autoCraftTools` |
| `-1.0` | `CombatProcess` (`HUNT`) & `Craft` (explicit) / `Builder` / `Mine` / `Farm` / `Explore` / `Follow` / `GetToBlock` / `CustomGoal` / `RealisticExplorer` | `false` | Primary worker processes |

### Zero-Clobber Contract for Larger Goals (`#mine`, `#build`, `#farm`, `#explore`, `#rexplore`, `#craft`, `#goto`)
1. **Never calls `onLostControl()` on lower-priority workers:** In `DEFEND` and `GUARD` modes, `CombatProcess.isTemporary()` returns `true` (including during its optional 1-tick cleanup). `PathingControlManager` therefore leaves `MineProcess`, `BuilderProcess`, `FarmProcess`, `CraftProcess`, `SupplyProcess`, etc. completely intact with all targets, ore clusters, strip-mine lattices, schematic progress, and active furnaces preserved.
2. **In-place dispatch prefers `REQUEST_PAUSE`:** When a threat is already in melee reach (or deflectable/shootable from the current position), `CombatProcess` emits `PathingCommandType.REQUEST_PAUSE` without overwriting the worker's active path segment — once the mob dies, the worker unpauses immediately without even recomputing its path.
3. **Clean 1-tick segment reset after combat movement:** Whenever `CombatProcess` DOES emit a combat movement goal (`SET_GOAL_AND_PATH` / `REVALIDATE_GOAL_AND_PATH` for closing distance, kiting, or retreating), exiting combat sets `needsSegmentCleanup = true` and emits a single temporary `PathingCommand(null, PathingCommandType.CANCEL_AND_SET_GOAL)` tick before going idle, guaranteeing the resumed worker never inherits a stale combat goal or path.
4. **Anchor & Leash Bounds:** On entering `DEFEND` engagement, `CombatProcess` records `engagementAnchor = ctx.playerFeet()` and `savedHotbarSlot`. It never chases threats past `combatLeashRadius` (default `14.0` blocks) from `engagementAnchor`, preventing fleeing mobs from dragging a mining or building bot away from its work site.
5. **Safe Mid-Action Entry & Exit:**
   - If `isSafeToCancel == false` (e.g., mid-jump over a gap), `CombatProcess` still raises shield, deflects projectiles, and swings at in-reach threats while emitting `REQUEST_PAUSE` until safe to cancel.
   - On engagement entry, closes any non-inventory container screen safely (`WorkstationSession.safeCloseMenu`), calls `ctx.playerController().resetBlockRemoving()`, and clears stale forced inputs.
   - On disengage, preemption, `cancel()`, `onLostControl()`, or `onWorldEvent()`: unconditionally releases `minecraft.options.keyUse` (shield/bow/eat), calls `releaseUsingItem` if needed, clears forced inputs, and restores `savedHotbarSlot`.
6. **Anti-Softlock Target Blacklist & Timeout:** Any mob unreachable by pathing (`calcFailed` / stuck outside reach) or taking zero damage for `combatTargetTimeoutTicks` (`200` ticks) in `DEFEND` mode is temporarily blacklisted for `160` ticks (cleared immediately if it damages the player or walks into melee reach), guaranteeing a mob trapped behind a cave wall can never stall `#mine`.
7. **Passive Zero-Disruption Gear (`SurvivalGearBehavior`):** `AutoTotem` and `AutoArmor` operate as a background `Behavior` only when `containerMenu == inventoryMenu`, never claiming pathing control or interfering with open workstations/chests.

### New Settings (`src/api/java/baritone/api/Settings.java`)
- `autoCombat` (`false`): Enable non-disruptive PvE self-defense alongside any running Baritone process.
- `combatSelfDefenseRadius` (`10.0`): Horizontal/Euclidean engage radius for nearby hostile mobs in self-defense mode.
- `combatLeashRadius` (`14.0`): Maximum pursuit distance from the engagement anchor in self-defense mode before disengaging back to the paused worker.
- `combatHuntSearchRadius` (`48.0`): Search radius for explicit `#combat hunt` / `#fight` mode.
- `combatAttackCooldownThreshold` (`0.92f`): Minimum MC attack strength scale (`0.0..1.0`) before executing a melee strike.
- `combatAllowCrits` (`true`): Allow safe jump-critical melee strikes when grounded with headroom and no hazards.
- `combatUseShield` (`true`): Raise carried `DataComponents.BLOCKS_ATTACKS` shield against projectiles, swelling creepers, and melee windups.
- `combatUseRanged` (`true`): Use carried Bow or Crossbow with ballistic lead aiming against aerial, distant, or unreachable hostiles.
- `combatDeflectProjectiles` (`true`): Punch incoming Ghast fireballs and Breeze wind charges back toward their sender.
- `combatAllowMaceSmash` (`true`): Swap to a carried Mace during falls (`>= 1.5` blocks) for smash attacks.
- `combatRetreatHealth` (`7.0f`): Health threshold (HP, max 20) below which `CombatProcess` retreats and heals before re-engaging.
- `combatAutoEat` (`true`): Eat safe carried food during combat retreat/lulls when HP or hunger is low (independent of `#human`).
- `combatAutoTotem` (`false`): Passively swap carried Totem of Undying (`DataComponents.DEATH_PROTECTION`) into offhand on critical HP, lethal fall, or acute Creeper threat.
- `combatKeepTotemInOffhand` (`false`): Keep a carried Totem of Undying in offhand permanently (when `combatAutoTotem` is enabled).
- `combatTotemHealthThreshold` (`8.0f`): HP threshold at or below which `combatAutoTotem` immediately equips a Totem.
- `combatAutoArmor` (`false`): Passively equip strictly better armor upgrades from inventory (preserving Elytra, Nether Piglin-safe gold armor, and Curse of Binding).
- `combatPreserveGoldArmorInNether` (`true`): Keep at least one `ItemTags.PIGLIN_SAFE_ARMOR` piece equipped in the Nether under `combatAutoArmor`.
- `combatCollectLoot` (`true`): Collect nearby dropped items from defeated mobs in `HUNT` mode (and within 3 blocks in `DEFEND` when inventory has free slots).
- `combatTargetTimeoutTicks` (`200`): Ticks without damage progress in `DEFEND` mode before temporarily blacklisting a stalled target and returning to the paused worker.
- `combatGearClickDelayTicks` (`4`): Minimum ticks between passive `SurvivalGearBehavior` armor/offhand clicks (urgent totem swaps bypass this throttle).

---

## 2. Detailed Unit Designs

### Unit A — Threat Intelligence, Neutrality, Weapons & Armor (`baritone.process.combat.*`)
- **MC `26.3` Verified APIs:**
  - Monster hierarchy (`net.minecraft.world.entity.monster.skeleton.AbstractSkeleton`, `...illager.AbstractIllager`, `...illager.Pillager`, `...illager.Vindicator`, `...spider.Spider`, `...spider.CaveSpider`, `...zombie.Zombie`, `...zombie.ZombifiedPiglin`, `...piglin.Piglin`, `...piglin.PiglinBrute`, `...hoglin.Hoglin`, `...breeze.Breeze`, `...warden.Warden`, `...creaking.Creaking`, `...cubemob.AbstractCubeMob`, `Creeper`, `Enderman`, `Blaze`, `Ghast`, `Guardian`, `Witch`, `Ravager`, `Phantom`, `Shulker`, `Vex`).
  - Projectile hierarchy (`net.minecraft.world.entity.projectile.arrow.AbstractArrow`, `...hurtingprojectile.LargeFireball`, `...SmallFireball`, `...WitherSkull`, `...windcharge.AbstractWindCharge`, `...BreezeWindCharge`, `ShulkerBullet`, `...throwableitemprojectile.AbstractThrownPotion`).
  - Item data components: `DataComponents.ATTRIBUTE_MODIFIERS` (`ItemAttributeModifiers.compute(attr, base, slot)`), `DataComponents.EQUIPPABLE` (`Equippable.slot()`, `canBeEquippedBy`), `DataComponents.BLOCKS_ATTACKS` (Shield), `DataComponents.DEATH_PROTECTION` (Totem), `DataComponents.GLIDER` (Elytra), `DataComponents.CHARGED_PROJECTILES` (Crossbow), `DataComponents.PIERCING_WEAPON` / `KINETIC_WEAPON` (Spears), `ItemTags.PIGLIN_SAFE_ARMOR`, `ItemTags.ARROWS`, `ItemTags.SWORDS`, `ItemTags.AXES`, `ItemTags.SPEARS`, `EntityTypeTags.SENSITIVE_TO_SMITE` / `SENSITIVE_TO_BANE_OF_ARTHROPODS` / `SENSITIVE_TO_IMPALING`.
- **`ThreatTraits` & `ThreatAssessor`:**
  - `TargetSnapshot` immutable pure record for headless testing + live `fromEntity(...)` builder.
  - `ProjectileSnapshot` & `ProjectileAssessment` (`Action`: `NONE`, `DEFLECT`, `SHIELD`, `SIDESTEP`) using closest-approach ray-point geometry and time-to-impact calculation.
  - Neutrality filter: ignores tamed pets, villagers, unprovoked `Enderman` (`!isCreepy()`), unprovoked `ZombifiedPiglin`, daytime passive `Spider`, `Piglin` when player wears gold armor, and calm `NeutralMob`s — while promoting any entity in `retaliationMemory` to hostile!
  - Threat scoring prioritizes: (1) deflectable incoming fireballs/wind charges, (2) swelling Creepers within blast range, (3) recent attackers and close melee threats, (4) ranged attackers with LOS, (5) low-HP finishable mobs.
- **`WeaponSelector`:**
  - Evaluates all `0..35` inventory slots for melee DPS, Creeper knockback, multi-mob Sweeping Edge, target-class enchantments (`Smite` vs Undead, `Bane of Arthropods` vs Arthropods, `Impaling` vs Aquatic), Mace smash override during falls (`fallDistance >= 1.5f`), and ranged `Crossbow` (pre-charged first) / `Bow` + ammo availability.
  - Respects `itemSaver` durability floor when another viable weapon exists.
- **`ArmorAndTotemEvaluator`:**
  - Evaluates all 4 armor slots (`HEAD`, `CHEST`, `LEGS`, `FEET`) against `InventoryMenu.ARMOR_SLOT_START` (`5..8`).
  - Preserves worn Elytra (`DataComponents.GLIDER`) when `preserveElytra == true`, preserves at least one `PIGLIN_SAFE_ARMOR` slot in the Nether, ignores `BINDING_CURSE` items, and penalizes nearly broken armor.
  - Evaluates offhand priority (`TOTEM` vs `SHIELD` vs `KEEP_CURRENT`) based on critical HP, fatal fall height, swelling creeper proximity, `combatKeepTotemInOffhand`, and `combatUseShield`.

### Unit B — `IPlayerController` Hooks, `BallisticsSolver`, `CombatExecutor` & `SurvivalGearBehavior`
- **`IPlayerController` additions:**
  - `default void attackEntity(Player player, Entity target) {}` → `mc.gameMode.attack(player, target); player.swing(InteractionHand.MAIN_HAND);`
  - `default void releaseUsingItem(Player player) {}` → `mc.gameMode.releaseUsingItem(player);`
  - `default double getEntityReachDistance() { return 3.0; }` → `mc.player.entityInteractionRange()` when `useEntityAttributes` is enabled.
- **`BallisticsSolver`:**
  - Iterative fixed-point lead + gravity-compensated pitch solver for Bow (`v0 = 3.0 * BowItem.getPowerForTime(drawTicks)`, `g = 0.05`, `drag = 0.99`) and Crossbow (`v0 = 3.15`, `g = 0.05`).
  - Aim helper computing `Rotation(yaw, pitch)` to target center-of-mass with shortest-arc sanity.
- **`CombatExecutor`:**
  - Pure decision methods (`shouldStrikeMelee`, `shouldJumpForCrit`, `shouldRaiseShield`, `requiredBowDrawTicks`) + live tick execution:
    - Handles hotbar switching via `InventoryBehavior.attemptToPutOnHotbar(...)` without losing `savedHotbarSlot`.
    - Handles shield raise/lower cleanly via `minecraft.options.keyUse` + `processRightClick` / `releaseUsingItem`, respecting `player.getCooldowns().isOnCooldown(shield)` and avoiding axe shield-breakers when safe.
    - Handles Bow draw/release and Crossbow load/fire with `LookBehavior` aim settlement check.
    - Handles Mace fall-smash swap and `LargeFireball`/`BreezeWindCharge` deflection strikes.
- **`SurvivalGearBehavior`:**
  - Passive `Behavior` listening to `TickEvent.Type.IN` and `WorldEvent`.
  - Runs Auto-Totem (instant bypass when urgent) and Auto-Armor (throttled by `combatGearClickDelayTicks`) strictly when `ctx.player().containerMenu == ctx.player().inventoryMenu` and cursor is empty, never touching pathing control.

### Unit C — `CombatTactics`, Non-Disruptive `CombatProcess` & `SafetyRetreatProcess` Coordination
- **`CombatTactics`:**
  - Pure tactical decision engine producing `Tactic` (`IDLE`, `DEFLECT_PROJECTILE`, `TACTICAL_RETREAT`, `COMBAT_EAT`, `KITE_CREEPER`, `ENGAGE_MELEE`, `ENGAGE_RANGED`, `COLLECT_LOOT`).
  - Pure anchor/leash validator (`isWithinDefenseLeash`, `clampTargetToLeash`) guaranteeing self-defense never pulls a mining/building player far from their anchor.
  - Retreat hysteresis (`enter <= combatRetreatHealth`, `exit >= combatRetreatHealth + 4.0f` or threats cleared) and unkillable-threat evasion (`Warden`, `Creaking`).
- **`CombatProcess`:**
  - Implements `ICombatProcess` and `AbstractGameEventListener`.
  - Dual priority: `-0.15` (`isTemporary() == true`) in `DEFEND` / `GUARD` (and during single-tick temporary segment cleanup), `-1.0` (`isTemporary() == false`) in `HUNT`.
  - Tracks `retaliationMemory` (`hurtTime` spike detection), `entityBlacklist` (`calcFailed` / progress timeout), `savedHotbarSlot`, `engagementAnchor`, `usedMovementGoal`, and `needsSegmentCleanup`.
  - Integrates `CombatExecutor`, `CombatTactics`, `ThreatAssessor`, `WeaponSelector`, `BallisticsSolver`, and `AutoEatProcess.selectBestFoodSlot`.
- **`SafetyRetreatProcess` coordination:**
  - Yields cleanly to active `CombatProcess` self-defense when player is healthy (`health > humanRetreatHealthThreshold`) and not facing an unkillable threat (`Warden`/`Creaking`) or an unshielded point-blank exploding Creeper; still overrides immediately at low health.

### Unit D — Public API, Commands, Wiring & Verification
- **`ICombatProcess` (`src/api/java/baritone/api/process/ICombatProcess.java`):** Full Javadoc, `CombatMode` enum (`OFF`, `DEFEND`, `GUARD`, `HUNT`), control and introspection methods.
- **`IBaritone` & `Baritone`:** Default `getCombatProcess()`, registers `SurvivalGearBehavior` and `CombatProcess`.
- **`CombatCommand` (`#combat` / `#pve`) & `FightCommand` (`#fight` / `#hunt`):** Registered in `DefaultCommands`, full subcommand and `EntityClassById` tab completion.

---

## 3. Verification & Testing Strategy

### Automated Unit Tests (`src/test/java/baritone/process/combat/`)
1. **`UnitAThreatWeaponArmorTest`:**
   - Hostile vs neutral vs unprovoked mob filtering (`Creeper`, `Enderman` creepy vs calm, `ZombifiedPiglin` calm vs angry, daytime vs nighttime `Spider`, `Piglin` with/without gold armor, tamed pets, `Warden` unkillable trait).
   - Projectile trajectory threat detection (`DEFLECT` fireball/wind-charge, `SHIELD` incoming arrow, ignore stationary/receding/player-owned arrows).
   - `WeaponSelector`: MC `26.3` `ATTRIBUTE_MODIFIERS` scoring, Smite vs Undead, Bane vs Arthropod, Knockback vs Creeper, Sweeping Edge vs pack, Mace smash during fall, charged Crossbow & Bow + arrow ammo checks, `itemSaver` durability preservation.
   - `ArmorAndTotemEvaluator`: armor tier scoring via `EQUIPPABLE` + `ATTRIBUTE_MODIFIERS`, enchantment bonuses, Elytra preservation, Nether Piglin-safe Gold armor preservation, Curse of Binding skip, Totem vs Shield offhand decision logic.
2. **`UnitBBallisticsAndExecutorTest`:**
   - `BallisticsSolver`: gravity-compensated pitch accuracy across 8–40 blocks, moving-target velocity lead convergence, zero-distance & steep-elevation safety.
   - `CombatExecutor`: attack cooldown gating, safe jump-crit gating (blocks crit near lava/water/swelling creeper/low ceiling), Creeper kite/backoff trigger, Shield raise/drop vs arrows/creepers/axe-breakers/cooldown.
   - `SurvivalGearBehavior`: passive Auto-Totem & Auto-Armor slot planning without touching pathing control.
3. **`UnitCCombatTacticsAndProcessTest`:**
   - **Non-disruptive worker preservation proof:** Verify `CombatProcess` in `DEFEND` & `GUARD` modes runs at `-0.15` with `isTemporary() == true` (strictly below `SafetyRetreat -0.1` and strictly above `AutoEat -0.2`, `Supply -0.5`, `Craft -0.6`, and workers `-1.0`); simulate `PathingControlManager`-style preemption verifying `MineProcess` does NOT receive `onLostControl()`!
   - Verify in-place melee uses `REQUEST_PAUSE` (zero path cancellation when no movement needed) and movement-based combat emits exactly ONE temporary `CANCEL_AND_SET_GOAL(null)` cleanup tick on exit.
   - Verify engagement anchor + leash clamping (`combatLeashRadius`), target timeout & unreachable blacklisting, tactical retreat hysteresis, combat eating interruption when mob closes in, and `HUNT` mode (`-1.0`, `isTemporary() == false`).
4. **`UnitDCombatApiAndCommandsTest`:**
   - Verify `#combat` (`on`, `off`, `defend`, `guard [radius]`, `hunt ...`, `status`, `cancel`) and `#fight` / `#hunt` CLI parsing, entity resolution, tab completion, `DefaultCommands` registration, `SafetyRetreatProcess` healthy-combat yield vs low-HP override, and all Sub-Project 7 `Settings` defaults.

### Required Build & Test Commands
```bash
./gradlew test --no-daemon
./gradlew compileJava compileApiJava compileLaunchJava :fabric:classes :forge:classes :neoforge:classes :tweaker:classes --no-daemon
./gradlew javadoc --no-daemon
```

### Live In-Game Smoke Checklist (Minecraft `26.3` — per `AGENTS.md` before any PR)
- **Non-Disruptive Mining + Self-Defense:** Run `#combat defend` then `#mine iron_ore` in a dark cave; spawn a Zombie, Skeleton, and Creeper near the tunnel — verify Baritone pauses mining, swaps to sword/shield, kills/kites the mobs within the leash radius, restores pickaxe, and automatically resumes `#mine iron_ore` without losing targets or stopping!
- **Creeper & Skeleton Tactics:** Verify sprint-hit knockback + backpedal + shield block against a swelling Creeper, and shield block + strafe/approach (or bow counter-fire) against a Skeleton.
- **Ghast / Blaze & Ranged Combat:** In the Nether with a Bow + arrows, verify fireball deflection (`LargeFireball`) and ranged lead-shooting against hovering Blazes/Ghasts while keeping Nether Gold armor equipped (`combatAutoArmor = true`).
- **Passive Survival Gear:** Enable `combatAutoTotem = true` and `combatAutoArmor = true` while running `#mine` / `#elytra`; take damage below `8 HP` to verify instant offhand Totem swap without halting mining, and verify worn Elytra is never overwritten by a carried chestplate.
- **Explicit Hunting & Coexistence with `#human` / `#craft`:** Run `#fight skeleton zombie`, verify active hunting + loot collection; run `#craft` with `#combat defend` + `#human on` while attacked by a zombie to verify clean workstation close, combat defense, low-HP retreat/eat, and craft resume.
