package com.carparking.app.bluetooth

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.glance.appwidget.updateAll
import com.carparking.app.MainActivity
import com.carparking.app.data.database.AppDatabase
import com.carparking.app.data.model.ParkingRecord
import com.carparking.app.data.repository.ParkingRepository
import com.carparking.app.notification.AutoParkNotification
import com.carparking.app.notification.OngoingParkingNotification
import com.carparking.app.notification.ReminderScheduler
import com.carparking.app.utils.LatLng
import com.carparking.app.utils.LocationUtils
import com.carparking.app.widget.CarParkingWidget

/**
 * Logique métier de l'auto-parking, indépendante de la source de l'événement.
 *
 * Deux sources l'appellent :
 *  - [CarCompanionService] : réveillé par le système via le Companion Device Manager,
 *    y compris quand l'appli est fermée (source principale sur Android 12+).
 *  - [BluetoothCarMonitor] : receiver classique, qui couvre le cas où l'appli tourne
 *    déjà et les appareils Android 11.
 *
 * Un garde-fou anti-doublon ([BluetoothPreferences.claimEvent]) évite
 * une double sauvegarde si les deux sources reçoivent le même événement.
 */
object AutoParkHandler {

    private const val TAG = "AutoParkHandler"
    private const val NOTIF_CHANNEL_ID = "bt_autopark_channel"
    private const val NOTIF_ID_CONNECTED = 60_000

    /** Au-delà, une position fraîche serait celle du piéton, plus celle de la voiture. */
    private const val MAX_FIX_DELAY_MS = 2 * 60_000L

    /**
     * La voiture s'arrête (déconnexion Bluetooth) : on capture et sauvegarde la position.
     */
    suspend fun handleDisconnected(context: Context, deviceAddress: String, source: String) {
        if (!BluetoothPreferences.isBluetoothAutoParkEnabled(context)) return
        val link = BluetoothPreferences.getLinkForDevice(context, deviceAddress)
        if (link == null) {
            BluetoothPreferences.recordEvent(context, "[$source] Déconnexion $deviceAddress (non lié)")
            return
        }

        // Anti-doublon : si l'autre source vient de traiter la même déconnexion, on sort.
        val parkedAt = BluetoothPreferences.claimEvent(context, deviceAddress, connected = false)
        if (parkedAt == null) {
            Log.d(TAG, "Déconnexion déjà traitée par une autre source — ignorée")
            return
        }
        BluetoothPreferences.recordDisconnectAttempt(context)
        BluetoothPreferences.recordEvent(context, "[$source] Déconnexion ${link.deviceName} — sauvegarde…")

        try {
            // Position RAPIDE : dernière position connue (instantanée, la voiture roulait
            // à l'instant), enregistrée tout de suite.
            val parkingId = LocationUtils.getLastKnownLocation(context)
                ?.let { saveParking(context, link.carId, it, parkedAt, source) }

            // Le reste est lent (fix GPS frais si besoin, adresse) : WorkManager le mène au
            // bout même si le système referme le service ou le processus entre-temps.
            AutoParkWorker.enqueue(context, deviceAddress, link.carId, parkedAt, parkingId, source)
        } catch (e: Exception) {
            Log.e(TAG, "Erreur lors de la sauvegarde auto", e)
            BluetoothPreferences.recordEvent(context, "Erreur sauvegarde : ${e.message}")
        }
    }

    /** Partie lente de la sauvegarde, exécutée par [AutoParkWorker]. */
    suspend fun finishDisconnected(
        context: Context, deviceAddress: String, carId: Int, parkedAt: Long, savedId: Int?, source: String
    ) {
        val dao = AppDatabase.getDatabase(context).parkingRecordDao()
        val parkingId = savedId ?: run {
            // La voiture est repartie, ou l'utilisateur a enregistré lui-même sa position
            suspend fun obsolete() =
                !BluetoothPreferences.isLatestDisconnect(context, deviceAddress, parkedAt) ||
                    dao.getAllActiveParkingsSync().any { it.carId == carId && it.parkedAt >= parkedAt }
            if (obsolete()) return

            val location = if (System.currentTimeMillis() - parkedAt <= MAX_FIX_DELAY_MS) {
                LocationUtils.getCurrentLocation(context)
            } else null
            if (obsolete()) return
            if (location == null) {
                Log.w(TAG, "Impossible d'obtenir la position GPS")
                BluetoothPreferences.recordEvent(context,
                    "Échec GPS — vérifiez la localisation \"Tout le temps\"")
                AutoParkNotification.show(context)
                return
            }
            saveParking(context, carId, location, parkedAt, source) ?: return
        }

        val saved = dao.getParkingById(parkingId) ?: return
        val address = LocationUtils.getAddressFromCoordinates(context, saved.latitude, saved.longitude)
            ?: return
        // N'écrit que l'adresse, et seulement si la position n'a pas été corrigée depuis
        if (dao.setAddressIfMissing(parkingId, address, saved.latitude, saved.longitude) == 0) return
        val current = dao.getParkingById(parkingId)?.takeIf { it.isActive } ?: return
        val car = AppDatabase.getDatabase(context).carDao().getCarById(carId) ?: return
        showOngoing(context, car.name, current)
        updateWidget(context)
    }

    /** Enregistre les coordonnées sans attendre l'adresse. Retourne l'id, ou null si la voiture n'existe plus. */
    private suspend fun saveParking(
        context: Context, carId: Int, location: LatLng, parkedAt: Long, source: String
    ): Int? {
        val db = AppDatabase.getDatabase(context)
        val car = db.carDao().getCarById(carId) ?: return null

        // Le rappel est propre à chaque voiture (réglé dans sa fiche)
        val reminderMins = car.autoReminderMinutes
        val workerId = if (reminderMins > 0) {
            ReminderScheduler.schedule(context, car.name, reminderMins, car.id)
        } else null

        val record = ParkingRecord(
            carId = car.id,
            latitude = location.latitude,
            longitude = location.longitude,
            note = "Sauvegarde automatique (Bluetooth)",
            parkedAt = parkedAt,
            reminderAt = if (reminderMins > 0) System.currentTimeMillis() + reminderMins * 60_000L else null,
            reminderWorkerId = workerId
        )
        val id = ParkingRepository(db.parkingRecordDao()).saveParking(record).toInt()
        BluetoothPreferences.recordEvent(context, "[$source] Parking sauvegardé ✓")
        Log.d(TAG, "Parking auto-sauvegarde (coordonnées enregistrées)")
        showOngoing(context, car.name, record)
        updateWidget(context)
        return id
    }

    private fun showOngoing(context: Context, carName: String, parking: ParkingRecord) =
        OngoingParkingNotification.show(
            context = context,
            carId = parking.carId,
            carName = carName,
            address = parking.address,
            latitude = parking.latitude,
            longitude = parking.longitude,
            parkedSince = parking.parkedAt
        )

    /** Le widget est secondaire : son échec ne doit jamais interrompre la sauvegarde. */
    private suspend fun updateWidget(context: Context) {
        runCatching { CarParkingWidget().updateAll(context) }
            .onFailure { Log.w(TAG, "Widget non mis à jour", it) }
    }

    /**
     * La voiture redémarre (reconnexion Bluetooth) : on archive le parking en cours.
     */
    suspend fun handleConnected(context: Context, deviceAddress: String, source: String) {
        if (!BluetoothPreferences.isBluetoothAutoParkEnabled(context)) return
        val link = BluetoothPreferences.getLinkForDevice(context, deviceAddress) ?: return

        if (BluetoothPreferences.claimEvent(context, deviceAddress, connected = true) == null) {
            Log.d(TAG, "Connexion déjà traitée par une autre source — ignorée")
            return
        }
        BluetoothPreferences.recordEvent(context, "[$source] Connexion ${link.deviceName} — archivage")

        try {
            val db = AppDatabase.getDatabase(context)
            val car = db.carDao().getCarById(link.carId) ?: return
            db.parkingRecordDao().deactivateParkingForCar(car.id)
            OngoingParkingNotification.dismiss(context, car.id)
            updateWidget(context)
            Log.d(TAG, "Parking archive pour ${car.name}")
            notifyArrival(context, car.name)
        } catch (e: Exception) {
            Log.e(TAG, "Erreur lors de l'archivage", e)
        }
    }

    /**
     * Notification de confirmation au démarrage de la voiture.
     *
     * On ne lance plus l'activité directement : Android bloque le démarrage d'activité
     * depuis l'arrière-plan, et cela faisait surgir l'appli par-dessus le GPS/la musique.
     * Une notification cliquable est plus fiable et moins intrusive.
     */
    private fun notifyArrival(context: Context, carName: String) {
        ensureChannel(context)
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            context, NOTIF_ID_CONNECTED, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, NOTIF_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("🚗 Bon trajet !")
            .setContentText("Parking de $carName archivé.")
            .setContentIntent(openPending)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
        context.getSystemService(NotificationManager::class.java)
            .notify(NOTIF_ID_CONNECTED, notif)
    }

    private fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(NOTIF_CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                NOTIF_CHANNEL_ID,
                "Bluetooth Auto-Park",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply { description = "Notifications de démarrage/arrêt automatique du parking" }
        )
    }
}
