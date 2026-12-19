package com.rfsentinel.app.ui

import com.rfsentinel.app.service.CellDb
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TowerLookupTest {
    @Test fun nearTowerIsNotFlagged() {
        val t = TowerLookup.text(CellDb.Look(10.0, 20.0, 1000), 10.01, 20.0, "here")
        assertTrue(t, t.contains("1.1 km from here"))
        assertFalse(t, t.contains("fake"))
    }

    @Test fun farTowerIsFlagged() {
        val t = TowerLookup.text(CellDb.Look(10.0, 20.0, 1000), 10.5, 20.0, "here")
        assertTrue(t, t.contains("fake station"))
    }

    @Test fun noPositionGivesOnlyWhere() {
        assertFalse(TowerLookup.text(CellDb.Look(10.0, 20.0, 500), null, null, "here").contains("km"))
    }
}
