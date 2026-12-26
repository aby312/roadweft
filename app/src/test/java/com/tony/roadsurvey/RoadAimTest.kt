package com.tony.roadsurvey

import org.junit.Assert.assertEquals
import org.junit.Test

class RoadAimTest {
    @Test fun levelCamera() = assertEquals(260.0, RoadAim.row(5.0, 1.3, 0.0, 1000.0), 0.01)

    @Test fun tiltingDownBringsTheNearRoadToTheCentre() =
        assertEquals(0.0, RoadAim.row(5.0, 1.3, -14.574, 1000.0), 0.1)

    @Test fun nearerIsLower() = assert(RoadAim.row(3.0, 1.3, -5.0, 1000.0) > RoadAim.row(10.0, 1.3, -5.0, 1000.0))
}
