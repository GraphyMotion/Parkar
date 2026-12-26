package com.carparking.app.bluetooth

import android.content.Context
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf

/** Termine une sauvegarde automatique (GPS frais si besoin, puis adresse) hors du service. */
class AutoParkWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        AutoParkHandler.finishDisconnected(
            context = applicationContext,
            deviceAddress = inputData.getString(KEY_DEVICE) ?: return Result.failure(),
            carId = inputData.getInt(KEY_CAR_ID, -1),
            parkedAt = inputData.getLong(KEY_PARKED_AT, 0L),
            savedId = inputData.getInt(KEY_PARKING_ID, -1).takeIf { it != -1 },
            source = inputData.getString(KEY_SOURCE).orEmpty()
        )
        return Result.success()
    }

    companion object {
        private const val KEY_DEVICE = "device"
        private const val KEY_CAR_ID = "car_id"
        private const val KEY_PARKED_AT = "parked_at"
        private const val KEY_PARKING_ID = "parking_id"
        private const val KEY_SOURCE = "source"

        fun enqueue(
            context: Context, device: String, carId: Int, parkedAt: Long, parkingId: Int?, source: String
        ) {
            val request = OneTimeWorkRequestBuilder<AutoParkWorker>()
                .setInputData(
                    workDataOf(
                        KEY_DEVICE to device,
                        KEY_CAR_ID to carId,
                        KEY_PARKED_AT to parkedAt,
                        KEY_PARKING_ID to (parkingId ?: -1),
                        KEY_SOURCE to source
                    )
                )
                .apply {
                    // Avant Android 12, « expedited » imposerait une notification de service
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    }
                }
                .build()
            WorkManager.getInstance(context).enqueue(request)
        }
    }
}
