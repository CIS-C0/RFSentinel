package com.rfsentinel.app.data

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A trace's map draws its sightings thinned to grid cells, so a huge trace can't run the app out of memory. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class TripMapPingsTest {

    private lateinit var db: AppDatabase
    private val dao get() = db.tripDao()

    @Before fun open() { db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java).allowMainThreadQueries().build() }
    @After fun close() { db.close() }

    @Test
    fun sightingsInOneSpotMakeOneDotPerDevice() = runBlocking {
        val trip = dao.insertTrip(TripEntity(name = "t", startTime = 0))
        // Two devices, each heard 50 times within a metre or so.
        dao.insertPings((0 until 100).map { TripPingEntity(tripId = trip, mac = "M${it % 2}", time = it.toLong(), rssi = -60, lat = 10.50001 + it * 1e-7, lon = -20.50001) })
        val spots = TripDao.mapPings(dao, trip)
        assertEquals(setOf("M0", "M1"), spots.map { it.mac }.toSet())
        assertEquals(2, spots.size)
    }

    @Test
    fun tooManySpotsGoToACoarserGridAndNeverPastTheCap() = runBlocking {
        val trip = dao.insertTrip(TripEntity(name = "t", startTime = 0))
        // 30 000 sightings of one device, each about 22 m apart: too many 11 m cells, few 1.1 km ones.
        dao.insertPings((0 until 30_000).map { TripPingEntity(tripId = trip, mac = "M", time = it.toLong(), rssi = -60, lat = 10.5 + it * 0.0002, lon = -20.5) })
        val spots = TripDao.mapPings(dao, trip)
        assertTrue(spots.size in 1..TripDao.MAX_PING_DOTS)
        assertTrue(spots.size < 30_000)
    }
}
