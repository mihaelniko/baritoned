# Sub-Project 8 Design: Vehicles, Mounts & Wind-Charge Mobility (`26.3`)

**Date:** 2026-12-09
**Branch / Target:** `26.3` (Minecraft `26.3`, Java `25`, Baritone `1.20.0`, multi-loader: `common`, `api`, `launch`, `fabric`, `forge`, `neoforge`, `tweaker`)
**Roadmap Position:** Sub-Project 8 of 8 — Final Sub-Project (Builds on Sub-Projects 1–7 `488c0e4a`..`f50cca80`).

---

## 1. Objective & Architecture Contract

Add complete, MC `26.3`-native **Vehicle, Mount, and Wind-Charge Mobility** to Baritone across all loaders with zero new Mixin risk, exact `MoveExpander` parity, and non-disruptive coexistence with existing goals and survival reflexes:

1. **MC `26.3` Vehicle/Mount Intelligence, Clearance-Aware Route Planning & Wind-Charge Physics (Unit A):** Classify every MC `26.3` rideable (`AbstractBoat`/Raft/ChestBoat, `AbstractHorse`/Donkey/Mule/SkeletonHorse/ZombieHorse, `Camel`/`CamelHusk`, `HappyGhast`, `AbstractNautilus`/ZombieNautilus, `Strider`, `Pig`, `AbstractMinecart`), evaluate readiness & missing gear (`SADDLE`, `ItemTags.HARNESSES`, `WARPED_FUNGUS_ON_A_STICK`, `CARROT_ON_A_STICK`), plan clearance-aware 2D/3D routes matching each mount's true bounding box, and model MC `26.3` Wind Charge burst kinematics (`PROJECTILE_SHOOT_POWER = 1.5f`, radius `1.2f`, knockback `1.22f`, 10-tick cooldown).
2. **Riding Controller/Look Hooks, Kinematics Steering Controllers & Wind-Charge Execution (Unit B):** Extend `IPlayerController` with backward-compatible `interactEntity(Player, Entity, InteractionHand)`; upgrade `LookBehavior.pig()` + `PathingControlManager.postTick()` so ridden mounts receive zero-tick-lag **yaw AND pitch** (essential for 3D `HappyGhast` and `AbstractNautilus` steering and `freeLook` restoration); implement pure deterministic `BoatSteeringController` (tank-steering with `deltaRotation` damping and ice-corner braking) and `MountSteeringController` (Horse jump-bar targeting, Camel stand-up & dash, Happy Ghast 3D flight/hover/landing, Nautilus submerged 3D dive & dash, Strider/Pig item-steered boost, Minecart rail travel); add Nether-safe `MlgStrategy.WIND_CHARGE` fall saves and `MovementWindCharge` execution.
3. **Wind-Charge A\* Moves (`MoveExpander` Parity) & Dual-Priority `RideProcess` (Unit C):** Add opt-in `Moves.WIND_CHARGE_ASCEND_*` (`2..windChargeMaxClimbHeight` blocks) and `Moves.WIND_CHARGE_PARKOUR_*` (`5..windChargeMaxGap` blocks) with zero overhead when disabled and exact `MoveExpander` equivalence; build `RideProcess` supporting explicit `#ride`/`#boat` travel (`-1.0`, `isTemporary() == false`) and opt-in non-disruptive `autoBoatOnWater` water crossing (`-0.7`, `isTemporary() == true`) with automatic boat placement, shoreline dismount, boat reclamation, and clean 1-tick `CANCEL_AND_SET_GOAL(null)` handoff back to paused workers.
4. **Public API, Commands, Settings & Full Verification (Unit D):** Expose `IRideProcess` on `IBaritone`, wire `RideProcess` in `Baritone`, register `#ride` (`#mount`, `#vehicle`) and `#boat` commands in `DefaultCommands` with tab completion, add safe opt-in `Settings`, and verify every layer with headless JUnit tests, multi-loader compilation, and Javadoc generation.

### Explicitly Out of Scope
- Automated mob breeding, wild horse taming mini-games, or lead-caravan hauling.
- Multi-passenger squad dispatch or entity-speed exploits (all motion uses standard MC `26.3` client inputs, look rotations, jump bars, and cooldowns).

### Unified Process Priority Ladder (`PathingControlManager`)

| Priority | Process | `isTemporary()` | Role |
|---:|---|---|---|
| `5.1` | `InventoryPauserProcess` | `true` | Stationary inventory swap pause |
| `5.0` | `BackfillProcess` | `true` | Hole backfill behind player |
| `0.0` | `#pause` / `ElytraProcess` | `true` / `false` | User pause & 3D Elytra flight |
| `-0.1` | `SafetyRetreatProcess` | `true` | `#human` emergency low-HP / unkillable threat retreat |
| `-0.15` | `CombatProcess` (`DEFEND` / `GUARD`) | `true` | Non-disruptive PvE self-defense & area guard |
| `-0.2` | `AutoEatProcess` | `true` | `#human` hunger/health recovery |
| `-0.3` | `AutoTorchProcess` | `true` | `#human` dark-area torching |
| `-0.5` | `SupplyProcess` | `true` | Shared restock / inventory offload |
| `-0.6` | `CraftProcess` (autonomous hook mode) | `true` | Temporary `autoCraftMissing` / `autoCraftTools` |
| `-0.7` | `RideProcess` (`AUTO_BOAT_ASSIST`) | `true` | Non-disruptive temporary boat crossing across wide water for active goals |
| `-1.0` | `RideProcess` (`TRAVEL` / `MOUNT_ONLY`) & primary workers | `false` | Explicit `#ride`/`#boat` travel and primary workers (`CustomGoal`, `Explore`, `Mine`, `Builder`, `Farm`, `Follow`, `Craft`, `Combat HUNT`, `RealisticExplorer`) |

### Zero-Clobber & Clean-Preemption Contract
1. **Non-disruptive `AUTO_BOAT_ASSIST` (`-0.7`, `isTemporary() == true`):** Never invokes `onLostControl()` on lower-priority workers (`#goto`, `#explore`, `#rexplore`, etc.). Places a carried boat at the shoreline, crosses the water corridor toward the active goal, dismounts safely on the far shore, breaks & collects the placed boat (if `ridePickupPlacedBoat == true` and inventory has space), and emits a single temporary `CANCEL_AND_SET_GOAL(null)` cleanup tick before returning control to the paused worker.
2. **Clean preemption by `#pause`, `SafetyRetreat`, `Combat`, `AutoEat`:** Whenever `RideProcess` is preempted, cancelled, or unloaded (`onLostControl()` / `onWorldEvent()`), it immediately clears all forced vehicle inputs (`MOVE_FORWARD`, `MOVE_BACK`, `MOVE_LEFT`, `MOVE_RIGHT`, `JUMP`, `SNEAK`, `CLICK_RIGHT`) so the boat or mount never drifts blindly into danger.
3. **Zero-tick-lag ridden rotation (`LookBehavior.applyRidingRotation()`):** Because `ClientLevel.tickNonPassenger(vehicle)` ticks the vehicle before `tickPassenger(vehicle, player)` calls `LocalPlayer.rideTick()` (and `LocalPlayer.tick()` does not run while riding), `PathingControlManager.postTick()` invokes `LookBehavior.applyRidingRotation()` when `player.isPassenger()`, setting BOTH yaw and pitch (saving `prevRotation` for `freeLook` restoration in `onPlayerUpdate(POST)`). `MixinClientPlayerEntity.updateRidden` (`LookBehavior.pig()`) delegates idempotently to the same helper.

### New Settings (`src/api/java/baritone/api/Settings.java`)
- `allowWindCharge` (`false`): Enable wind-charge vertical ledge climbs (`2..windChargeMaxClimbHeight`) and long-gap boosts (`5..windChargeMaxGap`) in A\* pathfinding when carrying `Items.WIND_CHARGE`.
- `allowWindChargeMlg` (`true`): Allow Nether-safe wind-charge fall-damage saves in `MovementFall` (used when no higher-priority reusable bucket or block MLG is available).
- `windChargeMaxClimbHeight` (`5`): Maximum vertical ledge height in blocks (`2..6`) considered for wind-charge climbs.
- `windChargeMaxGap` (`6`): Maximum horizontal gap in blocks (`5..7`) considered for wind-charge parkour jumps.
- `windChargeMinReserve` (`1`): Minimum wind charges kept in inventory reserve before A\* stops planning wind-charge jumps.
- `windChargeActionPenalty` (`10.0`): Tick-cost penalty added to wind-charge A\* moves so normal walking/parkour is preferred when comparable.
- `autoBoatOnWater` (`false`): Enable non-disruptive temporary boat crossing (`-0.7`) across wide water stretches during active walking goals when carrying a boat.
- `rideAutoBoatMinWaterRun` (`12`): Minimum continuous water run (blocks) toward the active goal before `autoBoatOnWater` engages.
- `ridePickupPlacedBoat` (`true`): Automatically break and collect a boat placed by `RideProcess` after dismounting (skipped for non-empty chest boats or full inventory).
- `rideAutoEquipSaddle` (`true`): Automatically equip a carried Saddle or Harness (`ItemTags.HARNESSES`) onto a ready mount before boarding.
- `rideMountSearchRadius` (`32.0`): Maximum radius in blocks to search for nearby mounts/boats for `#ride`.
- `rideUseCamelDash` (`true`): Trigger Camel horizontal dash across gaps and open straightaways.
- `rideUseNautilusDash` (`true`): Trigger Nautilus underwater dash boost on straight submerged corridors.
- `rideUseItemSteerBoost` (`true`): Right-click Carrot/Warped Fungus on a Stick to boost Pigs and Striders (respecting `itemSaver`).
- `rideDismountOnArrival` (`false`): Automatically dismount on explicit `#ride goto` arrival (`autoBoatOnWater` always dismounts at shore).
- `rideIceCornerSlowdown` (`true`): Brake/coast boats ahead of sharp turns on Ice, Packed Ice, and Blue Ice highways.
- `rideReplanIntervalTicks` (`20`): Periodic mounted route refresh interval in ticks.

---

## 2. Detailed Unit Designs

### Unit A — MC `26.3` Vehicle/Mount Intelligence, Clearance Planner & Wind-Charge Physics
- **MC `26.3` Verified APIs:**
  - `net.minecraft.world.entity.vehicle.boat.AbstractBoat` (`Boat`, `Raft`, `AbstractChestBoat`, `ChestBoat`, `ChestRaft`), `BoatItem`, `ItemTags.BOATS`, `ItemTags.CHEST_BOATS`
  - `net.minecraft.world.entity.animal.equine.AbstractHorse` (`Horse`, `Donkey`, `Mule`, `SkeletonHorse`, `ZombieHorse`, `Llama`), `net.minecraft.world.entity.animal.camel.Camel` (`CamelHusk`), `PlayerRideableJumping`
  - `net.minecraft.world.entity.animal.happyghast.HappyGhast` (`isWearingBodyArmor()`, `isOnStillTimeout()`, `isFlyingVehicle()`, `ItemTags.HARNESSES`, `4.0 × 4.0` hitbox)
  - `net.minecraft.world.entity.animal.nautilus.AbstractNautilus` (`Nautilus`, `ZombieNautilus`, `isSaddled()`, `isTame()`, `isDashing()`, `getJumpCooldown()`)
  - `net.minecraft.world.entity.monster.Strider`, `net.minecraft.world.entity.animal.pig.Pig`, `ItemSteerable`, `Items.WARPED_FUNGUS_ON_A_STICK`, `Items.CARROT_ON_A_STICK`, `Items.SADDLE`
  - `net.minecraft.world.entity.vehicle.minecart.AbstractMinecart` (`isRideable()`)
  - `net.minecraft.world.item.WindChargeItem` (`PROJECTILE_SHOOT_POWER = 1.5f`), `net.minecraft.world.entity.projectile.hurtingprojectile.windcharge.WindCharge` (`radius = 1.2f`, `knockbackMultiplier = 1.22f`, `ExplosionInteraction.TRIGGER`), `ItemCooldowns.isOnCooldown(ItemStack)`
- **Classes (`baritone.process.ride.*` & `baritone.pathing.movement.WindChargePhysics`):**
  - `VehicleKind`: Enum classifying all rideables plus medium capability helpers (`isWaterCraft()`, `isAerial()`, `isAquatic()`, `isLavaCraft()`, `isLandMount()`, `usesTankSteering()`, `uses3DPitchSteering()`).
  - `VehicleSnapshot`: Pure immutable snapshot + `fromEntity(Entity, Player)` live extractor.
  - `VehicleClassifier`: Evaluates mountability, missing gear (`GearRequirement`: `NONE`, `SADDLE`, `HARNESS`, `WARPED_FUNGUS_ON_A_STICK`, `CARROT_ON_A_STICK`), inventory gear discovery, and suitability scoring for target terrain (`TerrainMedium`).
  - `VehicleRoutePlanner`: Bounded clearance-aware 2D/3D A\* planner operating on an abstract `BlockQuery` interface (live `BlockStateInterface` or headless test world) with per-mount clearance envelopes (`Boat 2×1`, `Horse 2×3`, `Camel 2×3 + 1.5 step + dash gaps`, `HappyGhast 5×5×5 3D`, `Nautilus 2×2 3D submerged`, `Strider 2×2 lava+land`, `Pig 2×2 land`) and waypoint line-of-sight smoothing.
  - `WindChargePhysics`: Pure MC `26.3` kinematics helper for climb height bounds, downward/rear-angled burst pitch calculation, MLG trigger altitude window (`1.8..3.4` blocks lead-compensated by `-vy`), cooldown checks, and usable-slot lookup.

### Unit B — Riding Controller/Look Hooks, Kinematics Steering & Wind-Charge Execution
- **`IPlayerController` & `BaritonePlayerController`:** Add `default InteractionResult interactEntity(Player player, Entity target, InteractionHand hand)` delegating to `mc.gameMode.interact(player, target, new EntityHitResult(target, center), hand)`.
- **`LookBehavior` & `PathingControlManager`:** Upgrade `LookBehavior.pig()` into `applyRidingRotation()` setting both `yRot` and `xRot` while saving `prevRotation` for `freeLook`; invoke from `PathingControlManager.postTick()` when `ctx.player().isPassenger()`.
- **`VehicleControlOutput`, `BoatSteeringController`, `MountSteeringController`:** Pure tick steering controllers converting `(VehicleSnapshot, waypoint, nextWaypoint, worldContext)` into deterministic controls:
  - **Boat:** Angular PD steering with `deltaRotation` damping (`±1°/tick` input, `0.9` angular decay), turn-angle braking on Ice / Packed Ice / Blue Ice highways, and shore deceleration.
  - **Horse / Camel:** Yaw alignment, jump-bar charging calibrated to `Attributes.JUMP_STRENGTH` / obstacle height or gap width, Camel sitting stand-up & dash cooldown awareness, water-eject depth guard (`>= 2` blocks deep).
  - **Happy Ghast:** 3D pitch & yaw pursuit + `JUMP` climb assist on steep ascents + level-off hover + controlled vertical touchdown descent before dismount.
  - **Nautilus:** 3D submerged pitch & yaw steering + dash burst charging when aligned on open underwater corridors.
  - **Strider / Pig / Minecart:** Stick selection + durability-safe right-click boost cadence; Minecart rail thrust + arrival/stuck dismount.
- **`MlgStrategy.WIND_CHARGE`, `MlgHelper` & `MovementFall`:** Add Nether-safe `WIND_CHARGE` MLG strategy (gated by `allowWindChargeMlg`) that aims straight down and triggers `processRightClick` in the lead-compensated burst window without expecting a placed block.
- **`MovementWindCharge`:** Executes vertical ledge climbs (`2..6` blocks) and long-gap wind-charge jumps (`5..7` blocks), respecting cooldowns, headroom, hazard avoidance, and `InventoryBehavior` hotbar preservation.

### Unit C — Wind-Charge A\* Integration (`MoveExpander` Parity) & `RideProcess`
- **`CalculationContext`, `Moves`, `MoveExpander`:**
  - Snapshot `canUseWindCharge`, `windChargeMaxClimbHeight`, `windChargeMaxGap`, `windChargeActionPenalty` in `CalculationContext`.
  - Add 8 dynamic moves: `WIND_CHARGE_ASCEND_NORTH/SOUTH/EAST/WEST` (`dynamicXZ=true, dynamicY=true`) and `WIND_CHARGE_PARKOUR_NORTH/SOUTH/EAST/WEST` (`dynamicXZ=true, dynamicY=true`).
  - Wire exact parity in `MoveExpander` gated by a single `if (context.canUseWindCharge)` branch (zero overhead when disabled).
- **`IRideProcess` & `RideProcess`:**
  - Implements explicit `#ride` / `#boat` travel (`-1.0`, `isTemporary() == false`) and non-disruptive `autoBoatOnWater` crossing (`-0.7`, `isTemporary() == true`).
  - Full lifecycle state machine: `FIND_OR_PLACE_VEHICLE` -> `EQUIP_GEAR` -> `MOUNTING` -> `ROUTING` -> `DISMOUNTING` -> `RECLAIM_BOAT` -> clean 1-tick temporary segment reset.
  - Holds `REQUEST_PAUSE` while mounted and actively steering so ground `PathExecutor` never fights vehicle controls; uses ground `SET_GOAL_AND_PATH` only while on foot walking to a mount, shoreline, or dropped boat item.

### Unit D — Public API, Commands (`#ride`, `#boat`), Baritone Wiring & Verification
- **`IBaritone.getRideProcess()` & `Baritone`:** Register `RideProcess` cleanly in `Baritone`.
- **`RideCommand` (`#ride`, `#mount`, `#vehicle`) & `BoatCommand` (`#boat`):** Registered in `DefaultCommands`, full subcommand parsing (`goto`, `mount`, `dismount`, `place`, `pickup`, `auto`, `status`, `cancel`), goal parsing (`RelativeGoal`), vehicle type filter & tab completion.

---

## 3. Verification & Testing Strategy

### Automated Unit Tests (`src/test/java/baritone/process/ride/` & `src/test/java/baritone/pathing/calc/`)
1. **`UnitAVehicleAndWindChargeTest`:**
   - `VehicleClassifier`: mountability checks (tamed/untamed horse, saddled/unsaddled, harnessed/unharnessed adult vs baby Happy Ghast, Nautilus, Camel sitting/standing, Strider/Pig stick requirement, Llama non-steerable rejection, Boat/ChestBoat water & ice scoring).
   - `VehicleRoutePlanner`: Horse `2×3` doorway clearance & deep-water avoidance, Camel `1.5`-block fence step-up & dash gap, Boat water/ice routing + magma bubble avoidance + shore landing, Happy Ghast `5×5×5` 3D aerial obstacle climb & descent, Nautilus submerged 3D routing, Strider lava preference & water avoidance.
   - `WindChargePhysics`: climb height clamping, vertical & gap burst aim geometry, MLG altitude lead window across fall velocities, cooldown gating.
2. **`UnitBSteeringAndHooksTest`:**
   - `BoatSteeringController`: left/right tank steering sign correctness, angular-velocity lead damping (no spin-out oscillation), Blue Ice sharp-corner deceleration, arrival hold.
   - `MountSteeringController`: Horse jump-bar charge scaling for 2–3 block obstacles & 4-block gaps, Camel sitting stand-up & dash trigger, Happy Ghast 3D pitch + `JUMP` climb & ground-descent landing, Nautilus submerged dive/climb + dash, Strider/Pig boost + durability guard, Minecart arrival/stuck dismount.
   - `MlgStrategy.WIND_CHARGE` + `MlgHelper`: priority ordering (after reusable buckets/blocks, Nether-safe), `allowWindChargeMlg` gating.
3. **`UnitCWindChargePathingAndRideProcessTest`:**
   - **Exact `MoveExpander` parity** with `allowWindCharge = true` AND `false` across cliffs (`2..6` blocks), gaps (`5..7` blocks), low ceilings, lava hazards, and unloaded chunk boundaries!
   - Full `AStarPathFinder` searches demonstrating Baritone climbing a 4-block cliff with `allowPlace = false` using `WIND_CHARGE_ASCEND_*` and leaping a 6-block chasm using `WIND_CHARGE_PARKOUR_*`!
   - **`RideProcess` dual-priority & zero-clobber proof:** verifies explicit `#ride` (`-1.0`, `isTemporary() == false`) vs `autoBoatOnWater` (`-0.7`, `isTemporary() == true`, strictly below `Craft -0.6` and above workers `-1.0`), shoreline detection, and single-tick temporary `CANCEL_AND_SET_GOAL(null)` handoff without invoking `onLostControl()` on paused workers.
4. **`UnitDRideApiAndCommandsTest`:**
   - Verifies `#ride` (`goto`, `mount`, `dismount`, `status`, `cancel`), `#mount`, `#vehicle`, `#boat` (`goto`, `place`, `pickup`, `auto on/off`, `status`, `cancel`), tab completion, `DefaultCommands` registration, `IBaritone.getRideProcess()`, and all Sub-Project 8 `Settings` defaults.

### Required Build & Test Commands
```bash
./gradlew test --no-daemon
./gradlew compileJava compileApiJava compileLaunchJava :fabric:classes :forge:classes :neoforge:classes :tweaker:classes --no-daemon
./gradlew javadoc --no-daemon
```

### Live In-Game Smoke Checklist (Minecraft `26.3` — per `AGENTS.md` before any PR)
- **Boat & Ice Highway Crossing:** Carry an Oak Boat, run `#boat <x> <z>` across an ocean and along a Blue Ice nether highway; verify placement, smooth tank steering without spin-out, corner deceleration on ice, shoreline landing, dismount, and boat pickup.
- **Non-Disruptive `autoBoatOnWater`:** Enable `autoBoatOnWater = true`, carry a boat, run `#goto <x> <z>` across a lake; verify automatic boat crossing, far-shore pickup, and seamless resumption of `#goto` on foot.
- **Mounts (Horse, Camel, Happy Ghast, Nautilus, Strider):** Test `#ride goto <x> <z>` on a Horse (jump-bar clearing walls/gaps, avoiding deep water), a Camel (stepping fences & dashing ravines), a harnessed Happy Ghast (3D flight over mountains + safe touchdown dismount), a saddled Nautilus (3D underwater diving & dashing), and a Strider across Nether lava with a Warped Fungus on a Stick.
- **Wind-Charge Climbing, Gaps & MLG:** Enable `allowWindCharge = true` with `allowPlace = false` and Wind Charges in hotbar; run `#goto` up a 4–5 block cliff and across a 6-block ravine, plus a 15-block drop in the Nether with `allowWindChargeMlg = true`.
