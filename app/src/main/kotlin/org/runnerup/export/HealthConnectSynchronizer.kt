package org.runnerup.export

import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.annotation.WorkerThread
import androidx.appcompat.app.AppCompatActivity
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.health.connect.client.permission.HealthPermission
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.Record
import kotlinx.coroutines.runBlocking
import org.runnerup.R
import org.runnerup.common.util.Constants.DB
import org.runnerup.export.Synchronizer.AuthMethod
import org.runnerup.export.Synchronizer.ExternalIdStatus
import org.runnerup.export.Synchronizer.Feature
import org.runnerup.export.Synchronizer.Status

/** Choose the smallest database projection allowed for this export. */
@RequiresApi(28)
internal class HealthConnectAccess(granted: Set<String>) {
    companion object {
        private val exercise = HealthPermission.getWritePermission(ExerciseSessionRecord::class)
        private val distance = HealthPermission.getWritePermission(DistanceRecord::class)
        private val heartRate = HealthPermission.getWritePermission(HeartRateRecord::class)
        val requested = setOf(exercise, distance, heartRate)
    }

    val canExport = exercise in granted
    val distanceColumn = if (distance in granted) DB.ACTIVITY.DISTANCE else "NULL"
    val heartRateColumn = if (heartRate in granted) DB.LOCATION.HR else "NULL"
}

/** Local, write-only export. The account stores opt-in, never a cached permission grant. */
@RequiresApi(28)
class HealthConnectSynchronizer(context: Context) : DefaultSynchronizer() {
    companion object {
        const val NAME = "Health Connect"
        private const val CONNECTED = """{"connected":true}"""
    }

    private val app = context.applicationContext
    private var accountId = 0L
    private var connected = false
    private val contract = PermissionController.createRequestPermissionResultContract()

    override fun getName() = NAME
    override fun getId() = accountId
    override fun checkSupport(feature: Feature) = feature == Feature.UPLOAD
    override fun getAuthConfig() = CONNECTED
    override fun isConfigured() = connected

    override fun init(config: ContentValues) {
        accountId = config.getAsLong(DB.PRIMARY_KEY)
        connected = config.getAsString(DB.ACCOUNT.AUTH_CONFIG) == CONNECTED
    }

    override fun reset() {
        connected = false
    }

    override fun connect(): Status {
        if (!available()) return Status.ERROR
        if (connected) return Status.OK
        return Status.NEED_AUTH.apply { authMethod = AuthMethod.HEALTH_CONNECT }
    }

    override fun getAuthIntent(activity: AppCompatActivity): Intent =
        contract.createIntent(activity, HealthConnectAccess.requested)

    override fun getAuthResult(resultCode: Int, data: Intent?): Status {
        connected = HealthConnectAccess(contract.parseResult(resultCode, data)).canExport
        return if (connected) Status.OK else Status.CANCEL
    }

    fun openSettings(activity: AppCompatActivity) {
        if (!available()) return
        try {
            activity.startActivity(Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS))
        } catch (_: ActivityNotFoundException) {
            notifyUser(R.string.health_connect_unavailable)
        }
    }

    private fun available(): Boolean {
        when (HealthConnectClient.getSdkStatus(app)) {
            HealthConnectClient.SDK_AVAILABLE -> return true
            HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED ->
                notifyUser(R.string.health_connect_update)
            else -> notifyUser(R.string.health_connect_unavailable)
        }
        return false
    }

    private fun notifyUser(@StringRes message: Int) {
        app.mainExecutor.execute { Toast.makeText(app, message, Toast.LENGTH_LONG).show() }
    }

    @WorkerThread
    override fun upload(db: SQLiteDatabase, activityId: Long): Status {
        if (!connected || !available()) return Status.ERROR
        // SyncManager calls this synchronous interface on its single-threaded executor.
        try {
            val client = HealthConnectClient.getOrCreate(app)
            val exported = runBlocking {
                val access = HealthConnectAccess(client.permissionController.getGrantedPermissions())
                if (!access.canExport) throw SecurityException()
                val records = readWorkout(db, activityId, access) ?: return@runBlocking false
                client.insertRecords(records)
                true
            }
            if (!exported) {
                notifyUser(R.string.health_connect_unsupported)
                return Status.SKIP
            }
        } catch (_: SecurityException) {
            notifyUser(R.string.health_connect_permission)
            return Status.ERROR
        } catch (e: Exception) {
            // Provider exceptions can contain sensitive record data.
            Log.w(NAME, "Export failed (${e.javaClass.simpleName})")
            notifyUser(R.string.health_connect_failed)
            return Status.ERROR
        }
        // Status is shared across exporters. Do not reuse another service's external ID.
        return Status.OK.apply {
            this.activityId = activityId
            externalId = null
            externalIdStatus = ExternalIdStatus.NONE
        }
    }

    private fun readWorkout(db: SQLiteDatabase, id: Long, access: HealthConnectAccess): List<Record>? {
        val args = arrayOf(id.toString())
        val columns = arrayOf(
            DB.ACTIVITY.START_TIME, DB.ACTIVITY.TIME, DB.ACTIVITY.SPORT, access.distanceColumn
        )
        db.query(
            DB.ACTIVITY.TABLE, columns, "${DB.PRIMARY_KEY} = ? AND ${DB.ACTIVITY.DELETED} = 0",
            args, null, null, null
        ).use { activity ->
            if (!activity.moveToFirst() || activity.getLong(1) <= 0) return null
            // Coordinates and free text are deliberately excluded, even for a GPS workout.
            val fields = arrayOf(
                DB.LOCATION.TIME, DB.LOCATION.TYPE, access.heartRateColumn, DB.LOCATION.ELAPSED
            )
            db.query(
                DB.LOCATION.TABLE, fields, "${DB.LOCATION.ACTIVITY} = ?", args, null, null,
                "${DB.LOCATION.TIME}, ${DB.PRIMARY_KEY}"
            ).use { cursor ->
                // Tracker writes elapsed time. A track lacking it throughout could be a
                // RunKeeper import or a pre-v31 recording. Don't claim it as our own.
                if (cursor.count > 0) {
                    while (cursor.moveToNext() && cursor.isNull(3)) continue
                    if (cursor.isAfterLast) return null
                    cursor.moveToPosition(-1)
                }
                val points = sequence {
                    while (cursor.moveToNext()) {
                        val bpm = if (cursor.isNull(2)) null else cursor.getInt(2)
                        yield(HealthPoint(cursor.getLong(0), cursor.getInt(1), bpm))
                    }
                }
                return healthConnectRecords(
                    activityId = id,
                    startSeconds = activity.getLong(0),
                    durationSeconds = activity.getLong(1),
                    sport = if (activity.isNull(2)) DB.ACTIVITY.SPORT_OTHER else activity.getInt(2),
                    distanceMeters = if (activity.isNull(3)) 0.0 else activity.getDouble(3),
                    points = points,
                    version = System.currentTimeMillis(),
                )
            }
        }
    }
}
