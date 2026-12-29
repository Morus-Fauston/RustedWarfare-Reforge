package com.rustedwarfare.reforge.core.sim.runtime
import com.rustedwarfare.reforge.core.content.AttackMovementProfile
import com.rustedwarfare.reforge.core.content.ContentSetValidator
import com.rustedwarfare.reforge.core.content.DirectHitTargetKind
import com.rustedwarfare.reforge.core.content.IncomeProfile
import com.rustedwarfare.reforge.core.content.ModularSpiderRules
import com.rustedwarfare.reforge.core.content.MovementCollisionShape
import com.rustedwarfare.reforge.core.content.MovementType
import com.rustedwarfare.reforge.core.content.RoleCompositionRules
import com.rustedwarfare.reforge.core.content.ScoutBotRules
import com.rustedwarfare.reforge.core.content.WeaponDelayLinkIssue
import com.rustedwarfare.reforge.core.content.canConstruct
import com.rustedwarfare.reforge.core.content.foundationMovementType
import com.rustedwarfare.reforge.core.content.isDeployableBuildingForm
import com.rustedwarfare.reforge.core.content.isTerminalExpiryPayload
import com.rustedwarfare.reforge.core.content.supportsExpirySteering
import com.rustedwarfare.reforge.core.knowledge.PathInformationSource
import com.rustedwarfare.reforge.core.knowledge.TerrainRetention
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

/**
 * Scenario admission & definition consistency validator extracted from [SimulationContext]
 * (ENG-P018-001 / ADR-017). Isolated in its own module so parallel content/combat tracks
 * (`ENG-P019`) can evolve unit/building admission rules with zero merge conflict against
 * match-rule and command-queue tracks (`ENG-P018`).
 */
internal object ScenarioValidation {
    private val ASCII_ID_REGEX = Regex("[A-Za-z0-9._:-]+")

    fun validate(input: Scenario): SimulationError? {
        val seal = ContentSetValidator.sealOf(input.unitDefinitions)
        val isSealed = seal != null
        if (isSealed) ContentSetValidator.recordSealedFastPathHit()
        else try {
            com.rustedwarfare.reforge.core.content.globalResources(input.unitDefinitions.values)
        } catch (conflict: IllegalArgumentException) {
            return SimulationError("invalid-resource", conflict.message.orEmpty())
        }
        validateScenarioHeaderAndMap(input, isSealed)?.let { return it }
        for (definition in input.unitDefinitions.values) {
            validateUnitDefinition(input, definition, isSealed)?.let { return it }
        }
        MaintenanceRules.validate(input)?.let { return it }
        OrdinaryUpgrades.validate(input)?.let { return it }
        if (input.unitDefinitions.values.any { it.combat != null || it.deathExplosion != null || it.nuclearSilo != null } && input.combatContract == null)
            return SimulationError("missing-combat-contract", "Combat scenes require an explicit identity and seed contract")
        input.combatContract?.let { combat ->
            val values = combat.unitObjectIds.values
            if (combat.unitObjectIds.keys != input.units.map { it.unitId }.toSet() || values.any { it <= 0L } ||
                values.toSet().size != values.size || combat.nextObjectId <= (values.maxOrNull() ?: 0L) ||
                combat.nextObjectId == Long.MAX_VALUE)
                return SimulationError("invalid-combat-contract", "Expected complete unique positive IDs and a usable next object ID")
        }
        return validateInitialSpawns(input)
    }

    // A type label comes from content. It is not a world object ID, player ID or path.
    private fun validTypeName(name: String, native: Boolean) = name.isNotBlank() && name == name.trim() &&
        name.none { it.isISOControl() || it == ',' || !native && it in "[]" }

    private fun validateScenarioHeaderAndMap(input: Scenario, isSealed: Boolean): SimulationError? {
        val ids = listOf(input.scenarioId, input.coordinateModel.id, input.timeModel.id) +
            input.players.map { it.playerId } + input.players.mapNotNull { it.teamId } +
            input.units.map { it.unitId }
        if (input.unitDefinitions.any { (id,def) -> !validTypeName(id,def.nativeIni) })
            return SimulationError("invalid-id", "Invalid unit type name")
        if (ids.any { !ASCII_ID_REGEX.matches(it) }) return SimulationError("invalid-id", "Identifiers must be nonempty ASCII IDs")
        if (input.players.map { it.playerId }.toSet().size != input.players.size) return SimulationError("duplicate-id", "Duplicate player id")
        if (input.units.map { it.unitId }.toSet().size != input.units.size) return SimulationError("duplicate-id", "Duplicate unit id")
        if (MatchRuleEngine.productionNamespaceEnabled(input) && input.units.any { it.unitId.startsWith(SimulationContext.PRODUCED_UNIT_PREFIX) })
            return SimulationError("reserved-unit-id", "Production scenes reserve the produced unit namespace")
        if (MatchRuleEngine.constructionNamespaceEnabled(input) && input.units.any { it.unitId.startsWith(SimulationContext.CONSTRUCTED_UNIT_PREFIX) })
            return SimulationError("reserved-unit-id", "Construction scenes reserve the constructed unit namespace")
        val players = input.players.map { it.playerId }.toSet()
        val incomes = input.unitDefinitions.values.mapNotNull { it.income }
        if (incomes.any { it.period !in 1f..IncomeProfile.MAX_PERIOD || !it.credits.isFinite() || it.credits < 0f })
            return SimulationError("unsupported-income", "Income requires a finite period of at least one tick and finite nonnegative credits")
        val nonNeutralPlayers = input.players.filterNot {
            com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isSystemNeutral(it.playerId)
        }.map { it.playerId }.toSet()
        input.economyContract?.let { economy ->
            val keysMatch = economy.initialBalances.keys == players || economy.initialBalances.keys == nonNeutralPlayers
            if (!keysMatch || economy.initialBalances.values.any {
                    it < 0L || (incomes.isNotEmpty() && it > ProductionLedger.INCOME_LIMIT.toLong()) }) {
                return SimulationError("invalid-economy-contract", "Expected an explicit nonnegative balance for every declared player")
            }
        }
        if (input.unitDefinitions.values.any { it.production != null || it.income != null || it.builder != null ||
                it.construction != null || (it.blink?.unlockCredits ?: 0L) > 0L } && input.economyContract == null) {
            return SimulationError("missing-economy-contract", "Production, income and construction require an explicit economy contract")
        }
        if (input.units.any { !com.rustedwarfare.reforge.core.sim.primitives.NeutralSeats.isDeclaredOrSystemOwner(it.ownerPlayerId, input.players) })
            return SimulationError("bad-reference", "Unit owner is not a declared player")
        if (input.units.any { it.typeId !in input.unitDefinitions }) return SimulationError("bad-reference", "Unit type is not declared")
        if (input.unitDefinitions.values.any { it.attachmentLayout != null } &&
            input.units.any { it.unitId.startsWith(UnitAttachments.UNIT_PREFIX) })
            return SimulationError("reserved-unit-id", "Attached units reserve their own unit namespace")
        UnitAttachments.validateDefinitions(input, skipCrossUnitGraph = isSealed)?.let { return it }
        if (input.map.widthTiles <= 0 || input.map.heightTiles <= 0) return SimulationError("invalid-map", "Map dimensions must be positive")
        if (input.automaticVision != null && input.map.widthTiles.toLong() * input.map.heightTiles != input.map.groundGids.size.toLong()) {
            return SimulationError("invalid-map", "Automatic terrain knowledge requires matching ground dimensions")
        }
        if (input.automaticVision?.retention == TerrainRetention.HARDCORE_FORGET &&
            input.automaticVision.pathSource != PathInformationSource.PLAYER_KNOWLEDGE) {
            return SimulationError("incompatible-rules", "Hardcore forgetting requires player knowledge path information")
        }
        if (input.map.tileWidth != 20 || input.map.tileHeight != 20 ||
            input.map.blocking.widthTiles != input.map.widthTiles || input.map.blocking.heightTiles != input.map.heightTiles) {
            return SimulationError("unsupported-map", "Expected matching blocking dimensions and 20-unit square tiles")
        }
        if (input.subWorlds.isNotEmpty()) {
            if (!ASCII_ID_REGEX.matches(input.defaultWorldId)) {
                return SimulationError("invalid-id", "Default sub-world ID must be a nonempty ASCII ID")
            }
            val seenWorldIds = HashSet<String>(input.subWorlds.size * 2)
            for (sw in input.subWorlds) {
                if (!ASCII_ID_REGEX.matches(sw.worldId)) {
                    return SimulationError("invalid-id", "Sub-world ID must be a nonempty ASCII ID")
                }
                if (!seenWorldIds.add(sw.worldId)) {
                    return SimulationError("duplicate-id", "Duplicate sub-world id '${sw.worldId}'")
                }
                val m = sw.map
                if (m.widthTiles <= 0 || m.heightTiles <= 0) {
                    return SimulationError("invalid-map", "Sub-world '${sw.worldId}' map dimensions must be positive")
                }
                if (input.automaticVision != null && m.widthTiles.toLong() * m.heightTiles != m.groundGids.size.toLong()) {
                    return SimulationError("invalid-map", "Sub-world '${sw.worldId}' automatic terrain knowledge requires matching ground dimensions")
                }
                if (m.tileWidth != 20 || m.tileHeight != 20 ||
                    m.blocking.widthTiles != m.widthTiles || m.blocking.heightTiles != m.heightTiles
                ) {
                    return SimulationError("unsupported-map", "Sub-world '${sw.worldId}' expected matching blocking dimensions and 20-unit square tiles")
                }
            }
            val defaultSw = input.subWorlds.firstOrNull { it.worldId == input.defaultWorldId }
                ?: return SimulationError("bad-reference", "defaultWorldId '${input.defaultWorldId}' is not declared in subWorlds")
            if (defaultSw.map !== input.map) {
                return SimulationError("invalid-map", "Scenario.map must reference the default sub-world map")
            }
        }
        if (!ScreenPlane.supports(input.coordinateModel)) {
            return SimulationError("unsupported-coordinate-model", "Coordinate model is not supported by this contract")
        }
        if (!FixedSimTick.supports(input.timeModel)) return SimulationError("unsupported-time-model", "Unsupported time model")
        val contract = input.movementContract ?: return SimulationError("missing-contract", "Movement contract must be explicit")
        if (!contract.pathPointRadius.isFinite() || contract.pathPointRadius <= 0.0 ||
            !contract.targetRadius.isFinite() || contract.targetRadius <= 0.0) {
            return SimulationError("invalid-contract", "Capture radii must be finite and positive")
        }
        return null
    }

    private fun validateUnitDefinition(
        input: Scenario,
        definition: com.rustedwarfare.reforge.core.content.UnitDefinition,
        isSealed: Boolean,
    ): SimulationError? {
        val m = definition.movement
        val attachedProfile = definition.attachmentLayout != null || definition.attachmentModule != null
        val spiderWork = ModularSpiderRules.supportsWork(definition)
        val roles = RoleCompositionRules.usesRoles(definition)
        val spiderLightning = attachedProfile &&
            definition.combat?.namedWeapons?.ordered?.any { it.projectile.lightning } == true &&
            ModularSpiderRules.supportsModule(definition)
        val submarine = definition.submarine != null
        val amphibious = definition.amphibiousJet != null
        val dropship = definition.transport == com.rustedwarfare.reforge.core.content.TransportProfile.NATIVE_DROPSHIP
        val bunker = Bunker.supports(definition)
        val engineer = MechEngineer.supports(definition)
        val nautilus = com.rustedwarfare.reforge.core.content.NautilusRules.supports(definition)
        val scout = ScoutBotRules.supports(definition)
        val flameMech = definition.mech != null && definition.combat?.namedWeapons?.ordered?.any { it.projectile.flame } == true
        val bomber = definition.attackMovement == AttackMovementProfile.BOMBER
        val beamGunship = definition.afterburn != null

        validateUnitCoreCapabilities(input, definition, isSealed, roles, bunker, scout, bomber, beamGunship)?.let { return it }
        validateUnitMovementAndFlight(definition, m, roles, amphibious, submarine, dropship, beamGunship, bomber)?.let { return it }
        validateUnitBuilderAndMaintenance(input, definition, m, isSealed, roles, spiderWork, engineer, scout)?.let { return it }
        validateUnitConstruction(input, definition, m)?.let { return it }
        validateUnitPointDefenseAndDeathExplosion(definition, m, attachedProfile, spiderWork)?.let { return it }
        validateUnitProductionAndBuilding(input, definition, m, isSealed, roles, nautilus)?.let { return it }
        validateUnitBodyAndDurability(definition, m, roles, bunker)?.let { return it }
        return validateUnitCombatProfiles(input, definition, m, isSealed, spiderLightning, submarine, nautilus, flameMech, bomber)
    }

    private fun validateUnitCoreCapabilities(
        input: Scenario,
        definition: com.rustedwarfare.reforge.core.content.UnitDefinition,
        isSealed: Boolean,
        roles: Boolean,
        bunker: Boolean,
        scout: Boolean,
        bomber: Boolean,
        beamGunship: Boolean,
    ): SimulationError? {
        val m = definition.movement
        if (definition.nuclearSilo != null && !NuclearOrdnance.supports(definition))
            return SimulationError("unsupported-nuclear-silo", "Expected the complete finite effective nuclear silo")
        if (definition.techLevel !in 1..3)
            return SimulationError("unsupported-tech-level", "Expected a supported construction tech level from 1 to 3")
        val maximumHealth = definition.maximumHealth
        if (!definition.selfRegenRate.isFinite() || !definition.nativeIni && definition.selfRegenRate < 0f ||
            definition.selfRegenRate != 0f && (maximumHealth == null ||
                !maximumHealth.toFloat().isFinite() || maximumHealth <= 0.0))
            return SimulationError("unsupported-self-regeneration", "Expected nonnegative finite HP regeneration on a durable unit")
        if (definition.transport != null && !Transport.supports(definition))
            return SimulationError("unsupported-transport", "Expected a finite native transport capability")
        if (definition.transportSlots < 0) return SimulationError("invalid-transport-slots", "Transport slots must be a nonnegative integer")
        if (definition.shield?.let { !it.isValid(definition.nativeIni) || definition.maximumHealth == null } == true)
            return SimulationError("unsupported-shield", "Expected finite positive shield capacity and nonnegative regeneration on a durable unit")
        if (!isSealed && roles && !RoleCompositionRules.supports(definition, input.unitDefinitions))
            return SimulationError("unsupported-unit-roles", "Expected complete compatible authored roles and valid mobile construction")
        if (bomber && !definition.nativeIni && (definition.movement.type != MovementType.AIR || definition.combat?.namedWeapons == null ||
                definition.combat.namedWeapons.ordered.size < 2))
            return SimulationError("unsupported-bomber", "Expected a qualified multi-weapon air bomber")
        if (definition.combat?.namedWeapons?.ordered?.any { it.interception?.tags?.isEmpty() == true } == true &&
            !com.rustedwarfare.reforge.core.content.NavalInterceptionRules.supports(definition))
            return SimulationError("unsupported-naval-interception", "Expected one qualified naval interception mount and stock action")
        if (definition.groundHeight != null && !bunker && !scout &&
            !(definition.className == "CustomUnitMetadata" && definition.groundHeight.target.isFinite()))
            return SimulationError("unsupported-unit-actions", "Ground height requires a qualified custom form")
        if (beamGunship) {
            if (!AaBeamGunship.supports(definition))
                return SimulationError("unsupported-aa-beam", "Expected a qualified afterburn profile with an energy beam")
            if (!isSealed) {
                val profile = checkNotNull(definition.afterburn)
                if (listOf(profile.normalForm, profile.boostedForm).any { input.unitDefinitions[it]?.afterburn != profile })
                    return SimulationError("invalid-unit-action-target", "Afterburn conversion forms must share the same profile")
            }
        }
        definition.energy?.let { profile ->
            if (!profile.maximum.isFinite() || profile.maximum < 0f || profile.maximum == 0f && !definition.nativeIni ||
                !profile.regeneration.isFinite() || !profile.rechargingRegeneration.isFinite())
                return SimulationError("unsupported-energy", "Expected finite positive energy capacity and finite regeneration")
        }
        definition.blink?.let { profile ->
            if (!profile.isValid() || definition.production?.let { it.speedMultiplier != profile.queueSpeed } == true ||
                definition.attachmentLayout != null || definition.attachmentModule != null ||
                definition.nuclearSilo != null || (!profile.locked && m.type != MovementType.HOVER) ||
                definition.customActions?.actions?.filter { it.blinkWork != null } != profile.actions().actions)
                return SimulationError("unsupported-blink", "Expected valid Blink work and a mobile or locked form")
        }
        if (definition.customActions != null) {
            if (!CustomUnitActions.supports(definition))
                return SimulationError("unsupported-unit-actions", "Expected qualified custom unit actions")
            if (definition.customActions.actions.any { action ->
                action.blinkWork != null && definition.blink == null ||
                (!isSealed && (
                    action.targetTypeId?.let { targetId ->
                        val target = input.unitDefinitions[targetId]
                        target == null || !CustomUnitActions.supports(target) ||
                            (CustomUnitActions.supportsCustomUnit(definition) &&
                                ((target.building != null && !target.isDeployableBuildingForm) || (definition.production != null) != (target.production != null)))
                    } == true ||
                    action.groundLaunch?.let { launch ->
                        input.unitDefinitions[launch.payloadUnitTypeId]?.let(ScoutBotRules::supportsPayload) != true
                    } == true
                )) })
                return SimulationError("invalid-unit-action-target", "Custom action target must be registered and qualified")
        }
        return null
    }

    private fun validateUnitMovementAndFlight(
        definition: com.rustedwarfare.reforge.core.content.UnitDefinition,
        m: com.rustedwarfare.reforge.core.content.MovementProfile,
        roles: Boolean,
        amphibious: Boolean,
        submarine: Boolean,
        dropship: Boolean,
        beamGunship: Boolean,
        bomber: Boolean,
    ): SimulationError? {
        if (amphibious && !AmphibiousJetMotion.supports(definition))
            return SimulationError("unsupported-amphibious-jet", "Expected the finite native amphibious jet capability")
        if (submarine && !SubmarineMotion.supports(definition))
            return SimulationError("unsupported-submarine", "Expected the finite native submarine capability")
        val air = m.type == MovementType.AIR
        val authoredAir = definition.authoredAirCombat
        if (authoredAir && (!air || m.flight?.isValid(definition.nativeIni) != true || definition.rotor != null ||
                !definition.nativeIni && (!m.slidingMode || !m.ignoringBody) || m.reverseSpeedPercentage !in 0.0..1.0 ||
                definition.className != "CustomUnitMetadata" || !definition.nativeIni && definition.mech != null ||
                definition.building != null && !definition.nativeIni || definition.amphibiousJet != null || definition.combat == null))
            return SimulationError("unsupported-flight", "Expected finite rotorless AIR combat movement")
        val hovering = m.type == MovementType.HOVER && m.hover != null
        if (m.hover != null && (!hovering || !m.hover.isValid(definition.nativeIni) || m.flight != null ||
                !m.reverseSpeedPercentage.isFinite() || m.reverseSpeedPercentage !in 0.0..1.0 || !definition.nativeIni && definition.mech != null))
            return SimulationError("unsupported-hover", "Expected a finite HOVER height profile")
        if (m.waterLandSpeed != null && !m.waterLandSpeed.isValid())
            return SimulationError("unsupported-unit", "Expected finite positive water/land speed profile")
        if (m.submersible != null && (!m.submersible.isValid() || m.type == MovementType.NONE ||
                m.hover != null || m.verticalPose != null || m.flight != null ||
                definition.amphibiousJet != null || definition.fixedUnderwaterTarget != null || definition.building != null && !definition.nativeIni))
            return SimulationError("unsupported-submarine", "Expected a finite exclusive submersible motion profile")
        if (m.verticalPose != null && (!m.verticalPose.isValid() || m.type == MovementType.AIR ||
                m.hover != null || m.submersible != null || m.flight != null))
            return SimulationError("unsupported-unit", "Expected a finite exclusive non-air custom vertical pose profile")
        if (m.shortReverseDistance != null && (!m.shortReverseDistance.isFinite() || m.shortReverseDistance <= 0.0 ||
                !(m.shortReverseDistance * m.shortReverseDistance).isFinite()))
            return SimulationError("unsupported-unit", "Short reverse distance must be finite, positive, and have a finite square")
        definition.fixedUnderwaterTarget?.let { fixed ->
            if (fixed.height != -8.0 || m.type != MovementType.WATER ||
                listOf(m.moveSpeed, m.moveAccelerationSpeed, m.moveDecelerationSpeed, m.maxTurnSpeed,
                    m.turnAcceleration, m.reverseSpeedPercentage).any { it != 0.0 } || m.slidingMode || m.ignoringBody ||
                !m.canTurnInPlace || m.linearThrottle != null ||
                m.flight != null || definition.combat != null || definition.build != null || definition.building != null ||
                definition.builder != null || definition.construction != null || definition.production != null ||
                definition.upgrades != null || definition.income != null || definition.mech != null || definition.rotor != null ||
                definition.deathExplosion != null || definition.pointDefense != null || definition.maximumHealth == null)
                return SimulationError("unsupported-underwater-target", "Expected the finite fixed-depth unarmed WATER target")
        }
        val customUnarmedAir = air && definition.className == "CustomUnitMetadata" && definition.combat == null &&
            definition.rotor == null && m.flight?.isValid(definition.nativeIni) == true &&
            m.reverseSpeedPercentage in 0.0..1.0 && (definition.nativeIni || definition.mech == null) &&
            (definition.building == null || definition.nativeIni) && definition.amphibiousJet == null
        if (air && !amphibious && !dropship && !beamGunship && !bomber && !authoredAir && !customUnarmedAir && !roles &&
            (m.flight?.isValid(definition.nativeIni) != true || definition.rotor?.spinRate?.isFinite() != true ||
                !m.slidingMode || !m.ignoringBody || m.reverseSpeedPercentage != .1 || definition.mech != null) ||
            !air && (m.flight != null || definition.rotor != null))
            return SimulationError("unsupported-flight", "Expected a finite AIR profile and a single finite rotor")
        if (!m.reverseSpeedPercentage.isFinite() || m.reverseSpeedPercentage !in 0.0..1.0 ||
            ((m.type == MovementType.NONE || m.slidingMode || m.ignoringBody) && !m.canTurnInPlace) ||
            (m.type == MovementType.NONE && m.linearThrottle == true) ||
            definition.mech?.let { !it.isValid(definition.nativeIni) } == true)
            return SimulationError("unsupported-mech", "Expected finite reverse speed in [0, 1] and valid mech locomotion")
        return null
    }

    private fun validateUnitBuilderAndMaintenance(
        input: Scenario,
        definition: com.rustedwarfare.reforge.core.content.UnitDefinition,
        m: com.rustedwarfare.reforge.core.content.MovementProfile,
        isSealed: Boolean,
        roles: Boolean,
        spiderWork: Boolean,
        engineer: Boolean,
        scout: Boolean,
    ): SimulationError? {
        val authoredMaintenance = definition.maintenance == com.rustedwarfare.reforge.core.content.MaintenanceProfile.AUTHORED
        val customRepairUnit = authoredMaintenance && definition.className == "CustomUnitMetadata" &&
            (definition.nativeIni || definition.building == null) && definition.builder != null
        if (authoredMaintenance != (definition.authoredMaintenance != null) || authoredMaintenance &&
                (definition.authoredMaintenance?.isValid(definition.nativeIni) != true ||
                    (!customRepairUnit && definition.className != "AuthoredConstructor" && !roles) ||
                    definition.builder == null || definition.building != null && !definition.nativeIni ||
                    definition.combat != null && !roles && !customRepairUnit))
            return SimulationError("unsupported-maintenance", "Expected a finite authored constructor maintenance profile")
        if (definition.maintenance != null && !authoredMaintenance && !RepairBay.supports(definition) && !engineer && !scout && !spiderWork)
            return SimulationError("unsupported-repair-bay", "Expected the complete finite native repair bay capability")
        if (definition.reclaimPrice != null && definition.reclaimPrice < 0L)
            return SimulationError("invalid-reclaim-price", "Explicit reclaim price must be nonnegative")
        definition.builder?.takeUnless { scout }?.let { builder ->
            val repairOnly = customRepairUnit && builder.buildingTypeIds.isEmpty() && builder.repairRate > 0f
            val deployedCustomBuilder = m.type == MovementType.NONE && definition.building == null && definition.customActions != null
            if (!definition.nativeIni && (definition.fogOfWarSightRange < 15 || (m.type == MovementType.NONE && !roles && !deployedCustomBuilder) ||
                (!engineer && !spiderWork && !roles && !authoredMaintenance && m.type == MovementType.LAND && m.moveSpeed > .8)) ||
                !builder.range.isFinite() || builder.range < 0f || !definition.nativeIni && (builder.range == 0f || builder.range > 500f) ||
                !builder.repairRate.isFinite() || builder.repairRate < 0f || !definition.nativeIni && builder.repairRate > 10f ||
                !builder.preparation.isFinite() || builder.preparation < 0f ||
                !builder.decay.isFinite() || builder.decay < 0f ||
                !builder.buildSpeedMultiplier.isFinite() || builder.buildSpeedMultiplier < 0f || builder.buildSpeedMultiplier == 0f && !definition.nativeIni ||
                !builder.buildingRangeBonus.isFinite() || builder.buildingRangeBonus < 0f || builder.buildingRangeBonus > 500f ||
                builder.independentNanoTurnSpeed?.let { !it.isFinite() || it <= 0f } == true ||
                (builder.mainNanoTurret != null && builder.mainNanoTurret !in definition.combat?.namedWeapons?.byName.orEmpty()) ||
                (!repairOnly && !definition.nativeIni && builder.buildingTypeIds.isEmpty()) ||
                builder.buildingTypeIds.distinct().size != builder.buildingTypeIds.size ||
                !builder.buildingTypeIds.containsAll(builder.nanoConstructionTypes) ||
                (!isSealed && builder.buildingTypeIds.any { id -> input.unitDefinitions[id]?.let(definition::canConstruct) != true }))
                return SimulationError("unsupported-construction", "Finite construction requires supported sight, movement and building targets")
        }
        return null
    }

    private fun validateUnitConstruction(
        input: Scenario,
        definition: com.rustedwarfare.reforge.core.content.UnitDefinition,
        m: com.rustedwarfare.reforge.core.content.MovementProfile,
    ): SimulationError? {
        definition.construction?.let { construction ->
            val building = definition.building
            val mechFactory = FactoryExit.supportsMechFactory(definition)
            val airFactory = FactoryExit.supportsAirFactory(definition)
            val seaFactory = FactoryExit.supportsSeaFactory(definition)
            val experimentalFactory = com.rustedwarfare.reforge.core.content.ExperimentalFactoryRules.supports(definition)
            val factory = building?.placementFootprint == com.rustedwarfare.reforge.core.content.BuildingFootprint(-1, -1, 1, 3) &&
                building.footprint == com.rustedwarfare.reforge.core.content.BuildingFootprint(-1, -1, 1, 1) &&
                building.anchor == null && !building.requiresResourcePool
            val pureEconomic = definition.combat == null &&
                definition.pointDefense == null && definition.production == null && definition.builder == null
            val extractor = pureEconomic && building?.requiresResourcePool == true &&
                building.footprint == com.rustedwarfare.reforge.core.content.BuildingFootprint(0, 0, 0, 0) &&
                building.placementFootprint == building.footprint && building.anchor == com.rustedwarfare.reforge.core.content.FootprintAnchor(10f, 10f)
            val fabricator = pureEconomic && building?.requiresResourcePool == false &&
                building.footprint == com.rustedwarfare.reforge.core.content.BuildingFootprint(-1, -1, 1, 1) &&
                building.placementFootprint == building.footprint && building.anchor == com.rustedwarfare.reforge.core.content.FootprintAnchor(10f, 10f)
            val defenseShape = building?.requiresResourcePool == false &&
                building.footprint == com.rustedwarfare.reforge.core.content.BuildingFootprint(0, 0, 1, 1) &&
                building.placementFootprint == building.footprint &&
                building.anchor == com.rustedwarfare.reforge.core.content.FootprintAnchor(20f, 20f)
            val defense = defenseShape && definition.production == null && definition.builder == null && definition.income == null &&
                (definition.combat != null || definition.pointDefense != null)
            val outpost = pureEconomic && building != null && !building.requiresResourcePool && definition.income == null &&
                building.footprint.left <= 0 && building.footprint.top <= 0 &&
                building.footprint.right >= 0 && building.footprint.bottom >= 0 &&
                building.placementFootprint.left <= 0 && building.placementFootprint.top <= 0 &&
                building.placementFootprint.right >= 0 && building.placementFootprint.bottom >= 0 &&
                building.placementFootprint.left <= building.placementFootprint.right &&
                building.placementFootprint.top <= building.placementFootprint.bottom
            val authoredFactory = definition.className == "AuthoredBuilding" &&
                com.rustedwarfare.reforge.core.content.AuthorFactoryRules.supports(definition, input.unitDefinitions)
            val validFactoryPlacement = definition.production == null ||
                definition.production.exitProfile == com.rustedwarfare.reforge.core.content.FactoryExitProfile.NATIVE_LAND ||
                definition.production.exitProfile == com.rustedwarfare.reforge.core.content.FactoryExitProfile.CUSTOM_MECH &&
                definition.radius <= 30.0 && definition.pointDefense == null &&
                definition.deathExplosion == null && definition.directHitTargetKind == DirectHitTargetKind.ORDINARY &&
                definition.durability?.maxDamagePerHit == null ||
                mechFactory || airFactory || seaFactory || experimentalFactory || authoredFactory
            val repairBay = RepairBay.supports(definition)
            val supportedPlacement = building != null && validFactoryPlacement &&
                (defense || outpost || factory || airFactory || seaFactory || experimentalFactory || authoredFactory ||
                    extractor || fabricator || repairBay || NuclearOrdnance.supports(definition) ||
                    building.foundationMovementType != null || definition.nativeIni)
            val mobileNano = definition.building == null &&
                definition.mech != null &&
                definition.build != null &&
                m.type == MovementType.LAND
            val contractBaseMismatch = definition.build == null &&
                input.maintenanceContract?.basePrices?.get(definition.id)?.let { it != construction.price } == true
            val buildPriceMismatch = definition.build?.let { it.price != construction.price } == true
            if ((!mobileNano && building == null) || construction.price < 0L || !construction.rate.isFinite() || construction.rate <= 0f ||
                contractBaseMismatch || buildPriceMismatch || !supportedPlacement && !mobileNano)
                return SimulationError("unsupported-construction", "Expected finite construction metadata within the supported placement envelope")
        }
        return null
    }

    private fun validateUnitPointDefenseAndDeathExplosion(
        definition: com.rustedwarfare.reforge.core.content.UnitDefinition,
        m: com.rustedwarfare.reforge.core.content.MovementProfile,
        attachedProfile: Boolean,
        spiderWork: Boolean,
    ): SimulationError? {
        definition.pointDefense?.let { profile ->
            val attachedDefense = definition.attachmentModule != null && ModularSpiderRules.supportsModule(definition)
            val hoverDefense = profile.authored && (m.type == MovementType.HOVER || definition.blink?.locked == true) &&
                definition.building == null && definition.combat != null && profile.attachedBarrel == null
            val customDefense = profile.authored && definition.className == "CustomUnitMetadata" &&
                definition.maximumHealth != null && profile.attachedBarrel == null
            if (!attachedDefense && !hoverDefense && !customDefense && (definition.building == null || m.type != MovementType.NONE) ||
                !profile.range.isFinite() || profile.range < 0.0 || profile.range == 0.0 && !definition.nativeIni || !(profile.range * profile.range).isFinite() ||
                !profile.muzzleOffsetX.isFinite() || !profile.muzzleOffsetY.isFinite() ||
                !profile.recharge.isFinite() || profile.recharge < 0f || !profile.cost.isFinite() || profile.cost < 0f ||
                !profile.energyUsage.isFinite() || profile.energyUsage < 0f ||
                (profile.energyUsage > 0f && definition.energy == null) ||
                !profile.initialEnergy.isFinite() || profile.initialEnergy !in 0f..1f)
                return SimulationError("unsupported-point-defense", "Expected a qualified defense and valid energy profile")
        }
        definition.deathExplosion?.let { profile ->
            val qualified = when {
                definition.nativeIni -> true
                profile.authored -> (m.type in setOf(MovementType.HOVER, MovementType.WATER, MovementType.OVER_CLIFF_WATER) &&
                    definition.combat != null && !attachedProfile) ||
                    (definition.building != null && m.type == MovementType.NONE && definition.durability != null && !profile.nuclear)
                profile.nuclear -> spiderWork && definition.durability != null
                else -> definition.building != null && m.type == MovementType.NONE && definition.durability != null
            }
            if (!qualified || definition.maximumHealth == null ||
                !profile.damage.isFinite() || profile.damage < 0f || !profile.radius.isFinite() || profile.radius < 0f || profile.radius == 0f && !definition.nativeIni ||
                !(profile.radius * profile.radius).isFinite() || !profile.expandTime.isFinite() || profile.expandTime <= 0f)
                return SimulationError("unsupported-death-explosion", "Expected a qualified unit and a finite death area")
        }
        return null
    }

    private fun validateUnitProductionAndBuilding(
        input: Scenario,
        definition: com.rustedwarfare.reforge.core.content.UnitDefinition,
        m: com.rustedwarfare.reforge.core.content.MovementProfile,
        isSealed: Boolean,
        roles: Boolean,
        nautilus: Boolean,
    ): SimulationError? {
        definition.production?.let { production ->
            if (!isSealed && nautilus && production.unitTypeIds.any { id ->
                    input.unitDefinitions[id]?.let(com.rustedwarfare.reforge.core.content.NautilusRules::acceptsProduct) != true })
                return SimulationError("unsupported-production", "Nautilus requires the qualified product price, rate and capability")
            val customMobileFactory = definition.className == "CustomUnitMetadata" && definition.building == null &&
                production.exitProfile == com.rustedwarfare.reforge.core.content.FactoryExitProfile.AUTHORED_MOBILE
            if (customMobileFactory && (production.speedMultiplier !in .01f..20f ||
                    (!isSealed && production.unitTypeIds.any { id ->
                        val product = input.unitDefinitions[id] ?: return@any true
                        val media = if (m.type == MovementType.WATER) setOf(MovementType.AIR, MovementType.WATER)
                        else setOf(MovementType.LAND, MovementType.HOVER, MovementType.OVER_CLIFF, MovementType.AIR)
                        product.movement.type !in media
                    })))
                return SimulationError("unsupported-production", "Expected valid speed and compatible unit products for mobile factory")
            if (production.exitProfile == com.rustedwarfare.reforge.core.content.FactoryExitProfile.AUTHORED_MOBILE && !roles && !customMobileFactory ||
                !production.speedMultiplier.isFinite() || production.speedMultiplier <= 0f ||
                !definition.nativeIni && !roles && !customMobileFactory && production.speedMultiplier != (if (nautilus) 2f else 1f) ||
                production.exitProfile == com.rustedwarfare.reforge.core.content.FactoryExitProfile.CUSTOM_NAUTILUS && !nautilus)
                return SimulationError("unsupported-production", "Expected qualified current factory speed and exit")
            val authoredFactory = definition.className == "AuthoredBuilding" &&
                com.rustedwarfare.reforge.core.content.AuthorFactoryRules.supports(definition, input.unitDefinitions)
            val customBuildingFactory = definition.className == "CustomUnitMetadata" && definition.building != null
            if (production.rallyEnabled && !authoredFactory && !customBuildingFactory)
                return SimulationError("unsupported-production", "Rally points require a qualified building factory")
            if (production.exitProfile == com.rustedwarfare.reforge.core.content.FactoryExitProfile.NATIVE_EXPERIMENTAL &&
                (!com.rustedwarfare.reforge.core.content.ExperimentalFactoryRules.supports(definition) ||
                    (!isSealed && production.unitTypeIds.any { id -> input.unitDefinitions[id]?.build == null })))
                return SimulationError("unsupported-production", "Experimental factory requires the qualified body and buildable products")
            if (!authoredFactory && production.exitProfile == com.rustedwarfare.reforge.core.content.FactoryExitProfile.NATIVE_SEA &&
                (!FactoryExit.supportsSeaFactory(definition) || (!isSealed && production.unitTypeIds.any { id ->
                    input.unitDefinitions[id]?.let {
                        com.rustedwarfare.reforge.core.content.NativeSeaFactoryProducts.accepts(if (definition.nativeIni) Int.MAX_VALUE else definition.techLevel, it)
                    } != true
                })))
                return SimulationError("unsupported-production", "Native sea exits require a supported factory tier and declared products")
            if (!authoredFactory && production.exitProfile == com.rustedwarfare.reforge.core.content.FactoryExitProfile.NATIVE_AIR &&
                (!FactoryExit.supportsAirFactory(definition) || (!isSealed && production.unitTypeIds.any { id ->
                    input.unitDefinitions[id]?.let { product ->
                        com.rustedwarfare.reforge.core.content.acceptsNativeAirProduct(product)
                    } != true
                })))
                return SimulationError("unsupported-production", "Native air exits require the finite factory and its declared AIR product capabilities")
            if (!authoredFactory && production.exitProfile == com.rustedwarfare.reforge.core.content.FactoryExitProfile.CUSTOM_MECH &&
                !FactoryExit.supportsMechFactory(definition))
                return SimulationError("unsupported-production", "Custom mech exits require valid factory and product capabilities")
            if (definition.building == null && !nautilus && !roles && !customMobileFactory || production.unitTypeIds.isEmpty() ||
                production.unitTypeIds.distinct().size != production.unitTypeIds.size ||
                (!isSealed && production.unitTypeIds.any {
                    val build = input.unitDefinitions[it]?.build
                    build == null || build.price < 0L || !build.rate.isFinite() || build.rate <= 0f }))
                return SimulationError("unsupported-production", "Producer requires a fixed building and valid target build metadata")
        }
        definition.building?.let { building ->
            val shape = building.footprint
            val authored = definition.className == "AuthoredBuilding"
            val coreWaterFactory = definition.className == "CustomUnitMetadata" && FactoryExit.supportsSeaFactory(definition)
            if (building.foundationMovementType != null && (!(authored || coreWaterFactory) ||
                    building.foundationMovementType !in setOf(MovementType.LAND, MovementType.WATER)) ||
                authored && (building.foundationMovementType == null || definition.construction == null ||
                    definition.production != null && !com.rustedwarfare.reforge.core.content.AuthorFactoryRules.supports(definition, input.unitDefinitions) ||
                    definition.builder != null ||
                    definition.upgrades != null && !com.rustedwarfare.reforge.core.content.AuthorFactoryRules.supports(definition, input.unitDefinitions) ||
                    definition.income != null && definition.production != null))
                return SimulationError("unsupported-building", "Explicit author foundations require a finite plain construction body")
            if (m.type != MovementType.NONE && (!definition.nativeIni || m.moveSpeed != 0.0 || !m.ignoreMoves) ||
                definition.maximumHealth == null || definition.radius < 0.0 ||
                definition.radius == 0.0 && !definition.nativeIni ||
                !definition.nativeIni && (shape.left > 0 || shape.top > 0 || shape.right < 0 || shape.bottom < 0) ||
                shape.left > shape.right || shape.top > shape.bottom ||
                building.placementFootprint.left > building.placementFootprint.right ||
                building.placementFootprint.top > building.placementFootprint.bottom ||
                building.anchor?.let { !it.offsetX.isFinite() || !it.offsetY.isFinite() } == true)
                return SimulationError("unsupported-building", "Expected an immobile live building with an ordered footprint containing its center")
        }
        return null
    }

    private fun validateUnitBodyAndDurability(
        definition: com.rustedwarfare.reforge.core.content.UnitDefinition,
        m: com.rustedwarfare.reforge.core.content.MovementProfile,
        roles: Boolean,
        bunker: Boolean,
    ): SimulationError? {
        val numbers = listOf(definition.radius, m.moveSpeed, m.moveAccelerationSpeed, m.moveDecelerationSpeed,
            m.maxTurnSpeed, m.turnAcceleration)
        val authoredSurface = definition.authoredWaterCombat
        val customMobileNaval = definition.className == "CustomUnitMetadata" &&
            definition.production?.exitProfile == com.rustedwarfare.reforge.core.content.FactoryExitProfile.AUTHORED_MOBILE
        if (authoredSurface && (m.type != MovementType.WATER || definition.combat == null ||
                definition.className != "CustomUnitMetadata" && !roles || !validTypeName(definition.id,definition.nativeIni) ||
                definition.radius <= 0.0 || !definition.displayRadius.isFinite() || definition.displayRadius <= 0.0 ||
                !definition.imageScale.isFinite() || definition.imageScale < 0.0 || definition.imageScale == 0.0 && !definition.nativeIni || definition.totalFrames <= 0 ||
                definition.fixedUnderwaterTarget != null || definition.building != null ||
                !definition.nativeIni && ((definition.production != null && !roles && !customMobileNaval) ||
                definition.builder != null && !roles && !customMobileNaval ||
                definition.construction != null ||
                definition.income != null && !customMobileNaval ||
                definition.upgrades != null ||
                definition.deathExplosion != null && !customMobileNaval ||
                definition.pointDefense != null && !customMobileNaval ||
                definition.mech != null || definition.rotor != null || m.flight != null ||
                definition.directHitTargetKind != DirectHitTargetKind.ORDINARY)))
            return SimulationError("unsupported-unit", "Expected finite authored surface combat without unsupported capability combinations")
        val validShape = when (val shape = definition.movementCollision) {
            is MovementCollisionShape.Rectangle -> shape.length.isFinite() && shape.width.isFinite() &&
                shape.length / 2.0 > 0.0 && shape.width / 2.0 > 0.0
            is MovementCollisionShape.Circle -> shape.radius.isFinite() && shape.radius >= 0.0
        }
        if (!validShape || numbers.any { !it.isFinite() || it < 0.0 }) {
            return SimulationError("unsupported-unit", "Expected finite nonnegative movement and collision dimensions")
        }
        if (m.type == MovementType.NONE && !definition.nativeIni && !bunker && !NuclearOrdnance.supports(definition) && numbers.drop(1).any { it != 0.0 })
            return SimulationError("unsupported-unit", "Immobile definitions require zero movement parameters")
        definition.durability?.let { durability ->
            if (!durability.maxHp.isFinite() || durability.maxHp <= 0.0 ||
                durability.maxDamagePerHit?.let { !it.isFinite() || it <= 0.0 } == true ||
                durability.armor?.isValid() == false ||
                (definition.combat != null && durability.maxHp != definition.combat.maxHp)) {
                return SimulationError("unsupported-durability", "Expected finite positive health consistent with the combat definition")
            }
        }
        return null
    }

    private fun validateUnitCombatProfiles(
        input: Scenario,
        definition: com.rustedwarfare.reforge.core.content.UnitDefinition,
        m: com.rustedwarfare.reforge.core.content.MovementProfile,
        isSealed: Boolean,
        spiderLightning: Boolean,
        submarine: Boolean,
        nautilus: Boolean,
        flameMech: Boolean,
        bomber: Boolean,
    ): SimulationError? {
        val base = definition.combat ?: return null
        val navalHull = m.type == MovementType.WATER
        val authoredSurface = definition.authoredWaterCombat
        val authoredAir = definition.authoredAirCombat
        base.namedWeapons?.let { catalog ->
            if (catalog.ordered.any { named ->
                named.attachedTo?.let { name ->
                    name == named.name || catalog.byName[name] == null || catalog.byName[name]?.attachedTo != null
                } == true || named.slave && named.attachedTo == null
            }) return SimulationError("unsupported-combat", "Invalid named weapon attachment or slave reference")
            if (!isSealed) {
                when (ContentSetValidator.validateWeaponDelayLinks(catalog.ordered, catalog.byName, definition.nativeIni)) {
                    is WeaponDelayLinkIssue.UnknownTarget ->
                        return SimulationError("unsupported-combat", "Unknown named weapon link")
                    is WeaponDelayLinkIssue.CyclicLink ->
                        return SimulationError("unsupported-combat", "Cyclic named weapon links are unsupported")
                    null -> Unit
                }
            }
            val checkedComponents = HashSet<String>()
            for (weapon in catalog.ordered) {
                if (!checkedComponents.add(weapon.name)) continue
                val component = base.weaponAssembly.delayComponent(weapon.name)
                component.forEach { checkedComponents.add(it.definition.name) }
                val shortTimed = component.map { it.definition }.filter { it.canShoot && it.shootDelay < 9000.0 }
                if (shortTimed.size > 1) {
                    fun mask(w: com.rustedwarfare.reforge.core.content.NamedWeaponDefinition): Int =
                        (if (w.canAttackLandUnits) 1 else 0) or
                            (if (w.canAttackFlyingUnits) 2 else 0) or
                            (if (w.canAttackUnderwaterUnits) 4 else 0)
                    val firstMask = mask(shortTimed.first())
                    val allSame = shortTimed.all { mask(it) == firstMask }
                    val allDisjoint = (0 until shortTimed.size).all { i ->
                        val a = mask(shortTimed[i])
                        (i + 1 until shortTimed.size).all { j -> (a and mask(shortTimed[j])) == 0 }
                    }
                    if (!allSame && !allDisjoint) {
                        return SimulationError("unsupported-combat", "Linked short-delay weapons must share exact domains or be pairwise domain-disjoint")
                    }
                }
            }
        }
        if (base.namedWeapons?.ordered?.any { named ->
                !named.minimumRange.isFinite() || named.minimumRange < 0.0 ||
                !(named.minimumRange * named.minimumRange).isFinite() ||
                named.maximumRange?.let { !it.isFinite() || it < 0.0 || !(it * it).isFinite() } == true ||
                named.limitingAngle?.let { !it.isFinite() || it < 0.0 && it != -1.0 } == true ||
                !named.idleDirection.isFinite() || named.idleDirectionReversing?.isFinite() == false ||
                !named.warmupCallDownRate.isFinite() || !named.warmupShootDelayTransfer.isFinite() ||
                !definition.nativeIni && (named.warmupShootDelayTransfer < 0 || named.warmupCallDownRate < 0) ||
                listOf(named.warmup, named.aimMaxAngle)
                    .any { !it.isFinite() || it < 0.0 }
            } == true) return SimulationError("unsupported-combat", "Named weapon ranges and clocks must be finite and nonnegative")
        val combatProfiles = listOf(base) + base.namedWeapons?.ordered.orEmpty().filter { it.canShoot }.map { NamedWeaponRuntime.profile(base, it) }
        for (combat in combatProfiles) {
            validateSingleCombatProfile(
                input, definition, m, combat, authoredSurface, navalHull, authoredAir,
                spiderLightning, submarine, nautilus, flameMech, bomber,
            )?.let { return it }
        }
        return null
    }

    private fun validateSingleCombatProfile(
        input: Scenario,
        definition: com.rustedwarfare.reforge.core.content.UnitDefinition,
        m: com.rustedwarfare.reforge.core.content.MovementProfile,
        combat: com.rustedwarfare.reforge.core.content.CombatProfile,
        authoredSurface: Boolean,
        navalHull: Boolean,
        authoredAir: Boolean,
        spiderLightning: Boolean,
        submarine: Boolean,
        nautilus: Boolean,
        flameMech: Boolean,
        bomber: Boolean,
    ): SimulationError? {
        validateSpecialCombatProjectileRules(
            input, definition, m, combat, authoredSurface, navalHull, authoredAir, flameMech,
        )?.let { return it }
        return validateCombatProfileNumerics(
            definition, m, combat, spiderLightning, submarine, nautilus, bomber,
        )
    }

    private fun validateSpecialCombatProjectileRules(
        input: Scenario,
        definition: com.rustedwarfare.reforge.core.content.UnitDefinition,
        m: com.rustedwarfare.reforge.core.content.MovementProfile,
        combat: com.rustedwarfare.reforge.core.content.CombatProfile,
        authoredSurface: Boolean,
        navalHull: Boolean,
        authoredAir: Boolean,
        flameMech: Boolean,
    ): SimulationError? {
        val shot = combat.projectile
        if ((!definition.nativeIni && shot.steering != null || shot.endOfLife != null) &&
            (!(authoredSurface || navalHull) || !shot.supportsExpirySteering() ||
                shot.endOfLife?.isTerminalExpiryPayload() == false))
            return SimulationError("unsupported-combat", "Expected a finite direct naval expiry projectile and a terminal payload")
        val flame = combat.projectile.flame
        if (!definition.nativeIni && flame && !flameMech && ((!authoredAir && (m.type != MovementType.NONE || definition.building == null)) ||
                combat.projectile.ground?.let { it.resolveAtSnapshot && it.initialVerticalSpeed == 0f &&
                    it.gravity == 0f && it.trueGravity == 0f && it.speedSpread >= 0f && it.speedSpread <= 100f &&
                    combat.projectile.speed.toFloat() > it.speedSpread &&
                    (combat.projectile.speed.toFloat() * combat.projectile.speed.toFloat()).isFinite() &&
                    it.spread <= 10_000f } != true ||
                combat.projectile.acceleration?.let {
                    !it.targetSpeed.toFloat().isFinite() || !it.acceleration.toFloat().isFinite()
                } == true ||
                combat.projectile.directDamage != 0.0 || combat.projectile.instant || combat.projectile.retargetOnDeath ||
                combat.projectile.splash != null || combat.projectile.ballistic != null || combat.projectile.missile != null))
            return SimulationError("unsupported-combat", "Expected a finite ground snapshot flame projectile")
        val validModifiers = combat.projectile.damageModifiers.let {
            listOf(it.shieldDamage, it.shieldDeflection, it.building).all { n -> n.isFinite() && (definition.nativeIni || n in 0.0..10.0) }
        }
        if (!validModifiers || !definition.nativeIni && (combat.projectile.laserEffect && !combat.projectile.instant && combat.projectile.beam == null))
            return SimulationError("unsupported-combat", "Special projectile damage requires finite modifiers and valid beam/laser setup")
        if (!combat.energyUsage.isFinite() || combat.energyUsage < 0f ||
            (combat.energyUsage > 0f && definition.energy == null))
            return SimulationError("unsupported-combat", "Combat energy usage must be finite, nonnegative, and backed by an energy profile")
        val invalidBeamShot = (combat.projectile.beam != null || (combat.projectile.instant && combat.projectile.laserEffect)) &&
            (combat.projectile.ground != null || combat.projectile.missile != null ||
                combat.projectile.ballistic != null || combat.projectile.splash != null || combat.projectile.acceleration != null)
        if (invalidBeamShot && !definition.nativeIni)
            return SimulationError("unsupported-combat", "Beam projectiles cannot combine with ground, missile, splash, or ballistic paths")
        combat.projectile.missile?.let { missile ->
            if (listOf(missile.targetSpeed, missile.acceleration, missile.climbThreshold, missile.apex,
                    missile.verticalSpeed, missile.retargetForward).any { !it.isFinite() || it < 0f } ||
                !missile.retargetRadius.isFinite() || missile.retargetRadius <= 0f ||
                !(missile.retargetRadius * missile.retargetRadius).isFinite() || missile.apex < missile.climbThreshold ||
                combat.projectile.ground != null || combat.projectile.instant ||
                input.map.widthTiles.toLong() * input.map.tileWidth < 32L ||
                input.map.heightTiles.toLong() * input.map.tileHeight < 32L ||
                listOf(combat.attackRange, combat.projectile.life, combat.projectile.speed).any { !it.toFloat().isFinite() } ||
                !(combat.projectile.speed.toFloat() * combat.projectile.speed.toFloat()).isFinite())
                return SimulationError("unsupported-missile", "Expected finite native missile geometry and supported world dimensions")
        }
        return null
    }

    private fun validateCombatProfileNumerics(
        definition: com.rustedwarfare.reforge.core.content.UnitDefinition,
        m: com.rustedwarfare.reforge.core.content.MovementProfile,
        combat: com.rustedwarfare.reforge.core.content.CombatProfile,
        spiderLightning: Boolean,
        submarine: Boolean,
        nautilus: Boolean,
        bomber: Boolean,
    ): SimulationError? {
        val flame = combat.projectile.flame
        val zeroRecoil = definition.nativeIni || m.type == MovementType.AIR && combat.recoil.offset == 0.0
        val native = definition.nativeIni
        val positive = listOf(combat.maxHp) + (if (native) emptyList() else listOf(combat.shootDelay, combat.projectile.life)) +
            (if (definition.nativeIni) emptyList() else listOf(combat.attackRange)) +
            (if (zeroRecoil) emptyList() else listOf(combat.recoil.outTime, combat.recoil.returnTime)) +
            if (!native && combat.projectile.acceleration == null && !spiderLightning && !combat.projectile.instant) listOf(combat.projectile.speed) else emptyList()
        val nonnegative = listOf(combat.attackRange, combat.shootDelay, combat.projectile.life, combat.turretTurnSpeed, combat.turretTurnAcceleration) +
            (if (native) emptyList() else listOf(combat.turretSize, combat.projectile.directDamage, combat.projectile.speed)) +
            (if (zeroRecoil) listOf(combat.recoil.outTime, combat.recoil.returnTime) else emptyList())
        val invalidAcceleration = combat.projectile.acceleration?.let {
            !it.targetSpeed.toFloat().isFinite() || !it.acceleration.toFloat().isFinite() || combat.projectile.missile != null ||
                !native && (it.targetSpeed <= 0.0 || it.acceleration <= 0.0 || combat.projectile.instant ||
                    combat.projectile.ground != null && !bomber && !flame)
        } == true
        val invalidBallistic = combat.projectile.ballistic?.let {
            !it.delayMoveHeight.isFinite() || !native && it.delayMoveHeight < 0f || !it.apex.isFinite() ||
                !native && it.apex < it.delayMoveHeight && !nautilus || (it.verticalSpeed != -1f &&
                    !(submarine && it == com.rustedwarfare.reforge.core.content.CustomBallisticProfile(40f, 60f, 2f))) || combat.projectile.instant ||
                !native && combat.projectile.ground != null || combat.projectile.missile != null ||
                listOf(combat.attackRange, combat.projectile.life, combat.projectile.speed).any { !it.toFloat().isFinite() } ||
                !(combat.projectile.speed.toFloat() * combat.projectile.speed.toFloat()).isFinite() ||
                combat.projectile.acceleration?.let { acceleration ->
                    !acceleration.targetSpeed.toFloat().isFinite() || !acceleration.acceleration.toFloat().isFinite()
                } == true
        } == true
        val signed = listOf(combat.turretSize,combat.projectile.directDamage,combat.projectile.speed.toFloat().toDouble(),combat.mount.localX, combat.mount.localY, combat.recoil.offset,
            combat.recoil.outTime + combat.recoil.returnTime, combat.barrelX, combat.oddShotOffset)
        val invalidGround = combat.projectile.ground?.let { ground ->
            !ground.areaDamage.isFinite() || !native && ground.areaDamage < 0f ||
            !ground.areaRadius.isFinite() || ground.areaRadius < 0f || ground.areaRadius == 0f && !definition.nativeIni || !(ground.areaRadius * ground.areaRadius).isFinite() ||
            !ground.spread.isFinite() || ground.spread < 0f || !ground.initialVerticalSpeed.isFinite() ||
            !ground.gravity.isFinite() || ground.gravity < 0f || !ground.trueGravity.isFinite() || ground.trueGravity < 0f ||
            !ground.speedSpread.isFinite() || !native && !flame && (ground.speedSpread != 0f || ground.resolveAtSnapshot) ||
            listOf(combat.attackRange, combat.projectile.life, combat.projectile.speed).any { !it.toFloat().isFinite() }
        } == true
        val invalidSplash = combat.projectile.splash?.let { splash ->
            !splash.damage.isFinite() || !native && splash.damage < 0f || !splash.radius.isFinite() || splash.radius < 0f || splash.radius == 0f && !definition.nativeIni ||
                !(splash.radius * splash.radius).isFinite() || combat.projectile.ground != null ||
                combat.projectile.missile != null || !native && combat.projectile.instant
        } == true
        val invalidIdle = combat.idleSweep?.let { !it.angle.isFinite() || it.angle < 0.0 ||
            it.angle == 0.0 && !(definition.afterburn != null && AaBeamGunship.supports(definition)) ||
            !it.delay.isFinite() || it.delay <= 0f || !it.speedFactor.isFinite() || it.speedFactor <= 0f ||
            it.randomDelayExclusive <= 0 } == true
        if (positive.any { !it.isFinite() || it <= 0.0 } || nonnegative.any { !it.isFinite() || it < 0.0 } ||
            signed.any { !it.isFinite() } || invalidIdle || invalidGround || invalidSplash || invalidAcceleration || invalidBallistic ||
            (combat.turretTurnDeceleration?.let { !it.isFinite() || it <= 0.0 } == true) ||
            !combat.projectile.deflectionHealth.isFinite() || combat.projectile.deflectionHealth <= 0f)
            return SimulationError("unsupported-combat", "Ordinary combat numbers must be finite and in range")
        return null
    }

    private fun validateInitialSpawns(input: Scenario): SimulationError? {
        for (spawn in input.units) {
            val spawnWorldId = spawn.worldId ?: input.defaultWorldId
            val spawnSubWorld = input.subWorld(spawnWorldId)
                ?: return SimulationError("bad-reference", "Unit '${spawn.unitId}' references unknown sub-world '$spawnWorldId'")
            val spawnMap = spawnSubWorld.map
            val p = spawn.position
            val spawnDefinition = input.unitDefinitions.getValue(spawn.typeId)
            val spawnHeading = if (spawnDefinition.attachmentLayout == null) spawn.heading else 90.0
            if (!MapBounds.containsHull(spawnMap, p, spawnHeading, spawnDefinition.movementCollision)) {
                return SimulationError("invalid-spawn", "Unit '${spawn.unitId}' movement hull must be finite and entirely within the map")
            }
            val resourceBuilding = spawnDefinition.building?.requiresResourcePool == true
            val surfaceWaterUnit = spawnDefinition.movement.type == MovementType.WATER &&
                spawnDefinition.effectiveSubmersible == null &&
                spawnDefinition.fixedUnderwaterTarget == null &&
                spawnDefinition.movement.verticalPose == null &&
                spawnDefinition.transport != com.rustedwarfare.reforge.core.content.TransportProfile.NAUTILUS_SUBMERGED &&
                spawnDefinition.radius >= 40.0 &&
                spawnDefinition.movement.moveSpeed > 0.0
            if ((spawnDefinition.authoredWaterCombat || surfaceWaterUnit) && spawn.height != 0.0)
                return SimulationError("invalid-spawn", "Surface water combat and movement units must start at height zero")
            if (spawnDefinition.movement.type == MovementType.AIR && spawn.height != 0.0)
                return SimulationError("invalid-spawn", "AIR initial height must use FlightProfile.startingHeightOffset; explicit spawn height must be zero")
            spawnDefinition.fixedUnderwaterTarget?.let { fixed ->
                if (spawn.height != fixed.height) return SimulationError("invalid-spawn", "Fixed underwater target height must match its explicit profile")
            }
            val terrainCheckMap = if (spawnMap.playableZoneMask != null && !spawnMap.playableZoneMask.isFullOpen) {
                spawnMap.withPlayableZoneMask(null)
            } else {
                spawnMap
            }
            if (!spawn.heading.isFinite() || !spawn.height.isFinite() ||
                (!resourceBuilding && spawnDefinition.movement.type != MovementType.AIR &&
                    CenterTerrain.intersects(terrainCheckMap, p, spawnDefinition.foundationMovementType))) {
                return SimulationError("invalid-spawn", "Unit '${spawn.unitId}' heading must be finite and spawn outside blocked terrain")
            }
            if (spawnDefinition.mech != null) try {
                MechMotion.initial(spawnDefinition, p, ScreenPlane.normalize(spawn.heading))
            } catch (_: ArithmeticException) {
                return SimulationError("unsupported-mech", "Initial mech pose must remain finite")
            }
            spawnDefinition.pointDefense?.let { profile ->
                if (!(p.x + profile.muzzleOffsetX).isFinite() || !(p.y + profile.muzzleOffsetY).isFinite())
                    return SimulationError("unsupported-point-defense", "Initial defense muzzle must remain finite")
            }
            if (spawnDefinition.combat != null && !OrdinaryWeapon.hasFiniteGeometry(MutableUnit(
                    unitId = spawn.unitId, ownerPlayerId = spawn.ownerPlayerId, typeId = spawn.typeId,
                    definition = spawnDefinition, position = p,
                    heading = ScreenPlane.normalize(spawn.heading), height = spawn.height,
                    objectId = input.combatContract?.unitObjectIds?.getValue(spawn.unitId)))) {
                return SimulationError("unsupported-combat", "Initial weapon geometry must remain finite")
            }
        }
        return null
    }
}
