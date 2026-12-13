package com.rfsentinel.app.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** A recorded scan trace: your GPS path plus every device heard along it. Also a snapshot: a device list saved at one moment. */
@Entity(tableName = "trips")
data class TripEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val startTime: Long,
    val endTime: Long? = null,
    val distanceM: Double = 0.0,
    val pointCount: Int = 0,
    val deviceCount: Int = 0,
    val flaggedCount: Int = 0,
    /** [KIND_TRACE] (a recorded route) or [KIND_SNAPSHOT] (the device list saved at one moment, no route). */
    @ColumnInfo(defaultValue = KIND_TRACE) val kind: String = KIND_TRACE
) {
    val recording: Boolean get() = endTime == null
    val snapshot: Boolean get() = kind == KIND_SNAPSHOT

    companion object {
        const val KIND_TRACE = "trace"
        const val KIND_SNAPSHOT = "snapshot"
    }
}

@Entity(
    tableName = "trip_points",
    foreignKeys = [ForeignKey(entity = TripEntity::class, parentColumns = ["id"], childColumns = ["tripId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("tripId")]
)
data class TripPointEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val tripId: Long,
    val time: Long,
    val lat: Double,
    val lon: Double,
    val accuracyM: Float? = null,
    val speedMs: Float? = null
)

/** One time a device was heard during a trace, where your phone was then (Settings › Log every sighting in traces). */
@Entity(
    tableName = "trip_pings",
    foreignKeys = [ForeignKey(entity = TripEntity::class, parentColumns = ["id"], childColumns = ["tripId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("tripId")]
)
data class TripPingEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val tripId: Long,
    val mac: String,
    val time: Long,
    val rssi: Int,
    val lat: Double,
    val lon: Double
)

/** Where a device was heard on a trip, rounded to a grid cell: what a trace's map draws. */
data class TripPingSpot(val mac: String, val lat: Double, val lon: Double)

/**
 * A device heard during a trip. Its position is where YOUR phone was when the
 * device's signal was strongest - an approximation of where it was, not a fix.
 */
@Entity(
    tableName = "trip_devices",
    primaryKeys = ["tripId", "mac"],
    foreignKeys = [ForeignKey(entity = TripEntity::class, parentColumns = ["id"], childColumns = ["tripId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("tripId")]
)
data class TripDeviceEntity(
    val tripId: Long,
    val mac: String,
    val label: String,
    val name: String?,
    val vendor: String?,
    val deviceType: String?,
    val source: String,
    /** detect.Category name when flagged, else null. */
    val category: String?,
    val confidence: Int,
    val evidence: String?,
    val firstSeen: Long,
    val lastSeen: Long,
    val bestRssi: Int,
    val lat: Double?,
    val lon: Double?,
    /** WiFi network names it asked for (probe requests via a USB adapter / Marauder), one per line. */
    val probed: String? = null,
    /** A WiFi access point's "frequency MHz|capabilities", for the WiGLE export; null for the rest. */
    val wifi: String? = null
) {
    val flagged: Boolean get() = category != null
    val probedList: List<String> get() = probed?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()
}

@Dao
interface TripDao {
    companion object {
        /** Most sighting dots a trace's map draws. */
        const val MAX_PING_DOTS = 20_000
        /** Grid cells for the dots: about 11 m, 110 m, then 1.1 km. */
        private val PING_SCALES = listOf(10_000.0, 1_000.0, 100.0)

        /**
         * A trace's sightings for its map: one dot per device per grid cell, the finest grid that fits [MAX_PING_DOTS].
         * A long trace can log millions of sightings; one map feature each ran the app out of memory.
         */
        suspend fun mapPings(dao: TripDao, tripId: Long): List<TripPingSpot> {
            val scale = PING_SCALES.firstOrNull { dao.pingSpotCount(tripId, it) <= MAX_PING_DOTS } ?: PING_SCALES.last()
            return dao.pingSpots(tripId, scale, MAX_PING_DOTS)
        }
    }

    @Insert
    suspend fun insertTrip(trip: TripEntity): Long

    @Query("UPDATE trips SET endTime = :end, distanceM = :distance, pointCount = :points, deviceCount = :devices, flaggedCount = :flagged WHERE id = :id")
    suspend fun updateStats(id: Long, end: Long?, distance: Double, points: Int, devices: Int, flagged: Int)

    @Query("UPDATE trips SET name = :name WHERE id = :id")
    suspend fun rename(id: Long, name: String)

    @Query("SELECT * FROM trips ORDER BY startTime DESC")
    fun allFlow(): Flow<List<TripEntity>>

    @Query("SELECT * FROM trips WHERE id = :id")
    suspend fun get(id: Long): TripEntity?

    /** A trip left "recording" by a crash / force-stop. */
    @Query("SELECT * FROM trips WHERE endTime IS NULL ORDER BY startTime DESC LIMIT 1")
    suspend fun openTrip(): TripEntity?

    @Query("DELETE FROM trips WHERE id = :id")
    suspend fun delete(id: Long)

    @Insert
    suspend fun insertPoints(points: List<TripPointEntity>)

    @Query("SELECT * FROM trip_points WHERE tripId = :tripId ORDER BY time")
    suspend fun points(tripId: Long): List<TripPointEntity>

    @Insert
    suspend fun insertPings(pings: List<TripPingEntity>)

    @Query("SELECT * FROM trip_pings WHERE tripId = :tripId ORDER BY time")
    suspend fun pings(tripId: Long): List<TripPingEntity>

    @Query("SELECT COUNT(*) FROM (SELECT 1 FROM trip_pings WHERE tripId = :tripId GROUP BY mac, ROUND(lat * :scale), ROUND(lon * :scale))")
    suspend fun pingSpotCount(tripId: Long, scale: Double): Int

    @Query("SELECT mac, ROUND(lat * :scale) / :scale AS lat, ROUND(lon * :scale) / :scale AS lon FROM trip_pings " +
        "WHERE tripId = :tripId GROUP BY mac, ROUND(lat * :scale), ROUND(lon * :scale) LIMIT :max")
    suspend fun pingSpots(tripId: Long, scale: Double, max: Int): List<TripPingSpot>

    @Upsert
    suspend fun upsertDevices(devices: List<TripDeviceEntity>)

    @Query("SELECT * FROM trip_devices WHERE tripId = :tripId ORDER BY (category IS NULL), confidence DESC, bestRssi DESC")
    suspend fun devices(tripId: Long): List<TripDeviceEntity>

    /** One device of a trip, read on the caller's (background) thread: a recording trace re-reading one it let go of. */
    @Query("SELECT * FROM trip_devices WHERE tripId = :tripId AND mac = :mac")
    fun deviceNow(tripId: Long, mac: String): TripDeviceEntity?

    @Query("SELECT COUNT(*) FROM trip_devices WHERE tripId = :tripId")
    suspend fun deviceCount(tripId: Long): Int

    @Query("SELECT COUNT(*) FROM trip_devices WHERE tripId = :tripId AND category IS NOT NULL")
    suspend fun flaggedCount(tripId: Long): Int

    /** Flagged devices with a position from every recorded trace, for the history map. */
    @Query("SELECT * FROM trip_devices WHERE category IS NOT NULL AND lat IS NOT NULL AND lastSeen >= :since")
    suspend fun flaggedDevicesSince(since: Long): List<TripDeviceEntity>

    /** One device in every recorded trace with a position (flagged or not), for its sightings map. */
    @Query("SELECT * FROM trip_devices WHERE mac = :mac AND lat IS NOT NULL AND lastSeen >= :since")
    suspend fun sightingsOf(mac: String, since: Long): List<TripDeviceEntity>
}
