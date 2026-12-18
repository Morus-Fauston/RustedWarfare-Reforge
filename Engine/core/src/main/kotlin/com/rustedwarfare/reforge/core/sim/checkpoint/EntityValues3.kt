package com.rustedwarfare.reforge.core.sim.checkpoint

import com.rustedwarfare.reforge.core.ai.*
import com.rustedwarfare.reforge.core.content.*
import com.rustedwarfare.reforge.core.knowledge.*
import com.rustedwarfare.reforge.core.navigation.*
import com.rustedwarfare.reforge.core.sim.*
import com.rustedwarfare.reforge.core.sim.combat.*
import com.rustedwarfare.reforge.core.sim.economy.*
import com.rustedwarfare.reforge.core.sim.runtime.*
import com.rustedwarfare.reforge.core.sim.tactics.*
import com.rustedwarfare.reforge.core.sim.units.*

internal fun StateWriter.writeAttachmentUpgrade(value: AttachmentUpgrade) {
    stream.string(value.action)
    stream.string(value.targetTypeId)
    stream.long(value.cost)
    stream.float(value.ticks)
}

internal fun StateReader.readAttachmentUpgrade(): AttachmentUpgrade = AttachmentUpgrade(
    action = stream.string(),
    targetTypeId = stream.string(),
    cost = stream.long(),
    ticks = stream.float(),
)

internal fun StateWriter.writeAttachmentRemoval(value: AttachmentRemoval) {
    stream.string(value.targetTypeId)
    stream.long(value.refund)
    stream.float(value.ticks)
}

internal fun StateReader.readAttachmentRemoval(): AttachmentRemoval = AttachmentRemoval(
    targetTypeId = stream.string(),
    refund = stream.long(),
    ticks = stream.float(),
)
