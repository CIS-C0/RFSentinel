package com.rfsentinel.app.link

import com.rfsentinel.app.link.PhoneLink.Path

/**
 * Passes packets on between the ways of linking, so a Sentinel of the group gets the same whichever way it is linked:
 * from the mesh and Bluetooth to the internet relay, and what matters most from both to the mesh, whose air time is
 * short. A packet goes on as it came, still sealed (sealed again it would need another number). PhoneLink's thread only.
 */
class MeshGateway(private val toNet: (ByteArray) -> Unit, private val toMesh: (ByteArray) -> Unit = {}) {
    /** As many as PhoneLink remembers of mesh packets: one can be played back for as long. */
    private val seen = SeenBatches(12_000)
    /** Matches passed on to the mesh lately, and when. */
    private val flagged = HashMap<String, Long>()
    private var meshAt: Long? = null

    /**
     * Takes note of a packet that opened, and passes it on to the relay; false for a copy of one that already came (this
     * phone's own from the relay included). A mesh copy still counts: the relay's alerts can be off.
     */
    fun take(origin: Long, counter: Int, path: Path, packet: ByteArray): Boolean {
        val first = seen.first(origin, counter)
        if (first && path != Path.NET) toNet(packet)
        return first || path == Path.MESH
    }

    /**
     * After a first [take] of [m]: on to the mesh when its Sentinel isn't heard there ([onMesh]). Only alerts, place
     * reports and devices with a match go, each match once in [AGAIN_MS]; what repeats keeps [GAP_MS] apart.
     */
    fun mesh(m: MeshCodec.Message, path: Path, onMesh: Boolean, packet: ByteArray, now: Long) {
        if (path == Path.MESH || onMesh) return
        val rare = m.place != null || m.air?.any { it.kind != AirNote.RADIO } == true
        // Bluetooth's devices aren't packets: this phone's own turns carry them (toMesh).
        val macs = m.devices.filter { d -> d.hits.isNotEmpty() && flagged[d.mac].let { it == null || now - it > AGAIN_MS } }.map { it.mac }
        if (!rare && ((macs.isEmpty() && m.air == null) || meshAt.let { it != null && now - it < GAP_MS })) return
        meshAt = now
        if (flagged.size > 500) flagged.values.removeAll { now - it > AGAIN_MS }
        macs.forEach { flagged[it] = now }
        toMesh(packet)
    }

    fun clear() { seen.clear(); flagged.clear(); meshAt = null }

    companion object {
        /** A match again: as often as a phone repeats its own over the mesh. */
        const val AGAIN_MS = 15 * 60_000L
        const val GAP_MS = 30_000L
    }
}
