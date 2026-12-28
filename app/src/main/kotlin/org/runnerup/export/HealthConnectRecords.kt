package org.runnerup.export

import androidx.annotation.RequiresApi
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSegment
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Length
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import org.runnerup.common.util.Constants.DB

internal data class HealthPoint(val timeMillis: Long, val type: Int, val bpm: Int?)

/** Consumes the workout's points once, in timestamp order. */
@RequiresApi(28)
internal fun healthConnectRecords(
    activityId: Long,
    startSeconds: Long,
    durationSeconds: Long,
    sport: Int,
    distanceMeters: Double,
    points: Sequence<HealthPoint>,
    version: Long,
): List<Record> {
    require(activityId > 0 && startSeconds > 0 && durationSeconds > 0 && version >= 0)
    val start = Instant.ofEpochSecond(startSeconds)
    var end = start.plusSeconds(durationSeconds)
    val pauses = mutableListOf<ExerciseSegment>()
    val samples = mutableListOf<HeartRateRecord.Sample>()
    var pausedAt: Instant? = null
    var recorded = false
    for ((millis, type, bpm) in points) {
        recorded = true
        val time = Instant.ofEpochMilli(millis)
        if (time < start) continue
        if (type == DB.LOCATION.TYPE_END) break

        // RunnerUp stores active seconds. Only paired pauses extend wall time.
        // The final PAUSE before the save screen never has a matching RESUME.
        val pause = pausedAt
        if (pause != null) {
            if (type != DB.LOCATION.TYPE_RESUME) continue
            if (time > pause) {
                pauses += ExerciseSegment(pause, time, ExerciseSegment.EXERCISE_SEGMENT_TYPE_PAUSE)
                end = end.plus(Duration.between(pause, time))
            }
            pausedAt = null
        }
        if (time >= end) break
        when (type) {
            DB.LOCATION.TYPE_PAUSE -> pausedAt = time
            DB.LOCATION.TYPE_START, DB.LOCATION.TYPE_GPS, DB.LOCATION.TYPE_RESUME -> {
                if (bpm != null && bpm in 1..300 && samples.lastOrNull()?.time != time) {
                    samples += HeartRateRecord.Sample(time, bpm.toLong())
                }
            }
        }
    }

    fun metadata(kind: String): Metadata {
        val id = "runnerup:$activityId:$startSeconds:$kind"
        return if (recorded) {
            Metadata.activelyRecorded(Device(Device.TYPE_PHONE), id, version)
        } else {
            Metadata.manualEntry(id, version)
        }
    }

    val exerciseType = when (sport) {
        DB.ACTIVITY.SPORT_RUNNING, DB.ACTIVITY.SPORT_ORIENTEERING ->
            ExerciseSessionRecord.EXERCISE_TYPE_RUNNING
        DB.ACTIVITY.SPORT_WALKING -> ExerciseSessionRecord.EXERCISE_TYPE_WALKING
        DB.ACTIVITY.SPORT_BIKING -> ExerciseSessionRecord.EXERCISE_TYPE_BIKING
        DB.ACTIVITY.SPORT_STATIONARY_BIKE -> ExerciseSessionRecord.EXERCISE_TYPE_BIKING_STATIONARY
        DB.ACTIVITY.SPORT_TREADMILL -> ExerciseSessionRecord.EXERCISE_TYPE_RUNNING_TREADMILL
        else -> ExerciseSessionRecord.EXERCISE_TYPE_OTHER_WORKOUT
    }
    val zone = ZoneId.systemDefault().rules
    val startOffset = zone.getOffset(start)
    val endOffset = zone.getOffset(end)
    return buildList {
        add(ExerciseSessionRecord(
            start, startOffset, end, endOffset, metadata("session"), exerciseType, segments = pauses
        ))
        if (distanceMeters > 0 && distanceMeters <= 1_000_000) {
            add(DistanceRecord(
                start, startOffset, end, endOffset, Length.meters(distanceMeters), metadata("distance")
            ))
        }
        // Bound individual records even on long runs with a sample every second.
        samples.chunked(900).forEachIndexed { index, chunk ->
            val from = chunk.first().time
            val until = chunk.last().time.plusMillis(1)
            add(HeartRateRecord(
                from, zone.getOffset(from), until, zone.getOffset(until), chunk, metadata("hr:$index")
            ))
        }
    }
}
