package org.runnerup.export

import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSegment
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.metadata.Metadata
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.runnerup.common.util.Constants.DB

class HealthConnectRecordsTest {
    private val start = Instant.ofEpochSecond(1_700_000_000)

    private fun point(ms: Long, type: Int, bpm: Int? = null) =
        HealthPoint(start.toEpochMilli() + ms, type, bpm)

    @Test
    fun onlyRequestsWorkoutWritePermissionsAndRequiresExercise() {
        val permissions = setOf(
            "android.permission.health.WRITE_EXERCISE",
            "android.permission.health.WRITE_DISTANCE",
            "android.permission.health.WRITE_HEART_RATE",
        )
        assertEquals(permissions, HealthConnectAccess.requested)
        assertFalse(HealthConnectAccess(emptySet()).canExport)
        assertFalse(HealthConnectAccess(permissions - "android.permission.health.WRITE_EXERCISE").canExport)
    }

    @Test
    fun optionalPermissionsControlWhichMeasurementsAreQueried() {
        val exercise = setOf("android.permission.health.WRITE_EXERCISE")
        val sessionOnly = HealthConnectAccess(exercise)
        assertTrue(sessionOnly.canExport)
        assertEquals("NULL", sessionOnly.distanceColumn)
        assertEquals("NULL", sessionOnly.heartRateColumn)
        val withHeartRate = HealthConnectAccess(exercise + "android.permission.health.WRITE_HEART_RATE")
        assertEquals(DB.LOCATION.HR, withHeartRate.heartRateColumn)
        assertEquals("NULL", withHeartRate.distanceColumn)
        val withDistance = HealthConnectAccess(exercise + "android.permission.health.WRITE_DISTANCE")
        assertEquals(DB.ACTIVITY.DISTANCE, withDistance.distanceColumn)
        assertEquals("NULL", withDistance.heartRateColumn)
    }

    @Test
    fun preservesWallClockSamplesAcrossPausesAndIgnoresTimeSpentSaving() {
        val points = sequenceOf(
            point(0, DB.LOCATION.TYPE_START, 93),
            point(4_000, DB.LOCATION.TYPE_PAUSE),
            point(5_000, DB.LOCATION.TYPE_PAUSE),
            point(6_000, DB.LOCATION.TYPE_GPS, 110),
            point(24_000, DB.LOCATION.TYPE_RESUME, 126),
            point(29_500, DB.LOCATION.TYPE_GPS, 148),
            point(30_000, DB.LOCATION.TYPE_PAUSE),
            point(90_000, DB.LOCATION.TYPE_END, 99),
        ).constrainOnce()
        val records = healthConnectRecords(
            42, start.epochSecond, 10, DB.ACTIVITY.SPORT_RUNNING, 37.5, points, 1
        )
        val session = records.filterIsInstance<ExerciseSessionRecord>().single()
        assertEquals(start, session.startTime)
        assertEquals(start.plusSeconds(30), session.endTime)
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, session.exerciseType)
        assertEquals(Metadata.RECORDING_METHOD_ACTIVELY_RECORDED, session.metadata.recordingMethod)
        assertNull(session.notes)
        val pause = session.segments.single()
        assertEquals(ExerciseSegment.EXERCISE_SEGMENT_TYPE_PAUSE, pause.segmentType)
        assertEquals(start.plusSeconds(4), pause.startTime)
        assertEquals(start.plusSeconds(24), pause.endTime)
        val distance = records.filterIsInstance<DistanceRecord>().single()
        assertEquals(37.5, distance.distance.inMeters, 0.0)
        assertEquals(session.endTime, distance.endTime)
        val samples = records.filterIsInstance<HeartRateRecord>().single().samples
        assertEquals(listOf(93L, 126L, 148L), samples.map { it.beatsPerMinute })
        assertEquals(start.plusMillis(29_500), samples.last().time)
    }

    @Test
    fun skipsInvalidDuplicateAndOutOfBoundsSamples() {
        val points = sequenceOf(
            point(-1, DB.LOCATION.TYPE_START, 100),
            point(0, DB.LOCATION.TYPE_GPS),
            point(500, DB.LOCATION.TYPE_GPS, 0),
            point(1_000, DB.LOCATION.TYPE_GPS, 301),
            point(1_500, DB.LOCATION.TYPE_GPS, 125),
            point(1_500, DB.LOCATION.TYPE_GPS, 133),
            point(2_000, DB.LOCATION.TYPE_GPS, 135),
        )
        val records = healthConnectRecords(
            42, start.epochSecond, 2, DB.ACTIVITY.SPORT_GYM, Double.NaN, points, 1
        )
        assertEquals(2, records.size)
        val heart = records.filterIsInstance<HeartRateRecord>().single()
        assertEquals(125L, heart.samples.single().beatsPerMinute)
        assertTrue(heart.startTime < heart.endTime)
    }

    @Test
    fun manualWorkoutNeedsNeitherDistanceNorSensorData() {
        val session = healthConnectRecords(
            42, start.epochSecond, 600, DB.ACTIVITY.SPORT_STATIONARY_BIKE, 0.0, emptySequence(), 1
        ).single() as ExerciseSessionRecord
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY, session.exerciseType)
        assertEquals(Metadata.RECORDING_METHOD_MANUAL_ENTRY, session.metadata.recordingMethod)
        assertEquals(start.plusSeconds(600), session.endTime)
    }

    @Test
    fun longSeriesHasDistinctStableIdsAcrossRetries() {
        val points = (0L..1_800L).asSequence().map { point(it * 1000, DB.LOCATION.TYPE_GPS, 130) }
        fun export(version: Long) = healthConnectRecords(
            42, start.epochSecond, 1_801, DB.ACTIVITY.SPORT_WALKING, 2000.0, points, version
        )
        val first = export(1)
        val retry = export(2)
        val ids = first.map { it.metadata.clientRecordId }
        assertEquals(first.size, ids.filterNotNull().distinct().size)
        assertEquals(ids, retry.map { it.metadata.clientRecordId })
        assertTrue(retry.all { it.metadata.clientRecordVersion == 2L })
        val series = first.filterIsInstance<HeartRateRecord>()
        assertTrue(series.size > 1)
        assertEquals(1_801, series.sumOf { it.samples.size })
        assertTrue(series.zipWithNext().all { (a, b) -> a.endTime <= b.startTime })
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnfinishedWorkouts() {
        healthConnectRecords(42, start.epochSecond, 0, DB.ACTIVITY.SPORT_RUNNING, 0.0, emptySequence(), 1)
    }
}
