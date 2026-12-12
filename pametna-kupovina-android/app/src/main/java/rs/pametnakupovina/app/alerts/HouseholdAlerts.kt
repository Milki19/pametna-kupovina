package rs.pametnakupovina.app.alerts

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.hilt.work.HiltWorker
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import rs.pametnakupovina.app.MainActivity
import rs.pametnakupovina.app.R
import rs.pametnakupovina.app.data.ShoppingRepository
import rs.pametnakupovina.app.data.household.HouseholdRepository
import rs.pametnakupovina.app.data.household.HouseholdSettings
import rs.pametnakupovina.app.data.household.tripProgress
import rs.pametnakupovina.app.data.network.HouseholdEventDto
import rs.pametnakupovina.app.data.network.HouseholdEventKind
import rs.pametnakupovina.app.data.purchase.PurchaseRepository

/*
 * Obaveštenja domaćinstva bez push servisa:
 *  - dok je ovaj telefon u kupovini, servis u prvom planu pita server svakih
 *    15 sekundi i javlja šta je ukućanin dodao ili skinuo sa spiska;
 *  - inače WorkManager pita na ~15 minuta i javlja kad neko krene u kupovinu
 *    ili završi (da se stigne dodati ono što fali).
 * ponytail: van kupovine kasni do ~15 min (Android odlučuje kad pušta posao);
 * FCM bi to svelo na sekunde, ali traži Firebase (pitanje za Milkija).
 */

private const val CHANNEL_LIST = "household-list"
private const val CHANNEL_TRIPS = "household-trips"
private const val CHANNEL_SHOPPING = "household-shopping"
private const val WATCH_WORK = "household-watch"
private const val SHOPPING_NOTIFICATION_ID = 7_401
private const val POLL_WHILE_SHOPPING_MS = 15_000L
private const val HEARTBEAT_EVERY_MS = 120_000L
/** Posle ovoliko servis odustaje sam, i kad je kupovina zaboravljena otvorena. */
private const val LONGEST_TRIP_MS = 3 * 60 * 60 * 1000L

/** Ime ukućanina u obaveštenju; bez imena „Ukućanin". */
fun HouseholdEventDto.whoOr(context: Context): String =
    who?.takeIf { it.isNotBlank() } ?: context.getString(R.string.household_someone)

/**
 * Jedno obaveštenje po ukućaninu i vrsti: kad tata nalepi deset stavki,
 * stiže „Dodato na spisak: mleko, hleb i još 8", a ne deset zvona.
 */
internal data class HouseholdNotice(val key: String, val title: String, val text: String, val trip: Boolean)

internal fun householdNotices(
    context: Context,
    events: List<HouseholdEventDto>,
    settings: HouseholdSettings,
    shopping: Boolean
): List<HouseholdNotice> {
    val notices = mutableListOf<HouseholdNotice>()
    events.filter { it.kind == HouseholdEventKind.ITEM_ADDED || it.kind == HouseholdEventKind.ITEM_REMOVED }
        .takeIf { shopping && settings.notifyAdds }
        ?.groupBy { it.deviceId to it.kind }
        ?.forEach { (key, group) ->
            val names = group.mapNotNull { it.itemName }
            val listed = names.take(3).joinToString(", ") +
                if (names.size > 3) context.getString(R.string.household_notice_and_more, names.size - 3) else ""
            notices += HouseholdNotice(
                key = "list-${key.first}-${key.second}",
                title = group.first().whoOr(context),
                text = context.getString(
                    if (key.second == HouseholdEventKind.ITEM_ADDED) R.string.household_notice_added
                    else R.string.household_notice_removed,
                    listed
                ),
                trip = false
            )
        }
    if (settings.notifyTrips) {
        events.filter { it.kind == HouseholdEventKind.TRIP_STARTED || it.kind == HouseholdEventKind.TRIP_ENDED }
            .groupBy { it.deviceId }
            .forEach { (deviceId, group) ->
                val last = group.last()
                val store = last.storeLabel?.takeIf { it.isNotBlank() }
                notices += HouseholdNotice(
                    key = "trip-$deviceId",
                    title = last.whoOr(context),
                    text = if (last.kind == HouseholdEventKind.TRIP_STARTED) {
                        if (store != null) context.getString(R.string.household_notice_trip_started_at, store)
                        else context.getString(R.string.household_notice_trip_started)
                    } else {
                        context.getString(
                            R.string.household_notice_trip_ended,
                            last.boughtCount ?: 0,
                            last.itemsTotal ?: 0
                        )
                    },
                    trip = true
                )
            }
    }
    return notices
}

private fun ensureChannels(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(
        NotificationChannel(CHANNEL_LIST, context.getString(R.string.household_channel_list), NotificationManager.IMPORTANCE_HIGH)
    )
    manager.createNotificationChannel(
        NotificationChannel(CHANNEL_TRIPS, context.getString(R.string.household_channel_trips), NotificationManager.IMPORTANCE_DEFAULT)
    )
    manager.createNotificationChannel(
        NotificationChannel(CHANNEL_SHOPPING, context.getString(R.string.household_channel_shopping), NotificationManager.IMPORTANCE_LOW)
    )
}

private fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
    context,
    SHOPPING_NOTIFICATION_ID,
    Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
)

internal fun postHouseholdNotices(context: Context, notices: List<HouseholdNotice>) {
    if (notices.isEmpty()) return
    // Provera stoji ovde, uz notify, da je lint vidi (MissingPermission).
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
        PackageManager.PERMISSION_GRANTED
    ) return
    ensureChannels(context)
    notices.forEach { notice ->
        NotificationManagerCompat.from(context).notify(
            notice.key.hashCode(),
            NotificationCompat.Builder(context, if (notice.trip) CHANNEL_TRIPS else CHANNEL_LIST)
                .setSmallIcon(R.drawable.ic_home)
                .setContentTitle(notice.title)
                .setContentText(notice.text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(notice.text))
                .setContentIntent(openApp(context))
                .setAutoCancel(true)
                .build()
        )
    }
}

/** Retko pitanje van kupovine: samo dok je telefon u domaćinstvu. */
@Singleton
class HouseholdWatchScheduler @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    fun update(settings: HouseholdSettings) {
        val work = WorkManager.getInstance(context)
        if (!settings.shared || !settings.notifyTrips) {
            work.cancelUniqueWork(WATCH_WORK)
            return
        }
        work.enqueueUniquePeriodicWork(
            WATCH_WORK,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<HouseholdWatchWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
        )
    }
}

@HiltWorker
class HouseholdWatchWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted workerParameters: WorkerParameters,
    private val household: HouseholdRepository
) : CoroutineWorker(context, workerParameters) {

    override suspend fun doWork(): Result = try {
        val settings = household.settings.first()
        // Dok je ovaj telefon u kupovini, javlja servis; ovde bi stiglo dvaput.
        if (settings.shared && household.tripSessionId.first() == null) {
            val live = household.poll()
            postHouseholdNotices(applicationContext, householdNotices(applicationContext, live.events, settings, shopping = false))
        }
        Result.success()
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        Result.success() // Sledeći krug za 15 minuta.
    }
}

/**
 * Kupovina u toku na ovom telefonu: stalno obaveštenje „Kupovina u toku"
 * dok servis svakih 15 s pita šta je novo na spisku i na dva minuta javi
 * ukućanima dokle se stiglo. Gasi se kad kupovina završi ili posle tri sata.
 */
@AndroidEntryPoint
class ShoppingTripService : Service() {

    @Inject lateinit var household: HouseholdRepository
    @Inject lateinit var purchases: PurchaseRepository
    @Inject lateinit var shopping: ShoppingRepository

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loop: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stop()
            return START_NOT_STICKY
        }
        ensureChannels(this)
        val notification = NotificationCompat.Builder(this, CHANNEL_SHOPPING)
            .setSmallIcon(R.drawable.ic_home)
            .setContentTitle(getString(R.string.household_shopping_ongoing_title))
            .setContentText(getString(R.string.household_shopping_ongoing_text))
            .setContentIntent(openApp(this))
            .setOngoing(true)
            .build()
        ServiceCompat.startForeground(
            this,
            SHOPPING_NOTIFICATION_ID,
            notification,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        )
        if (loop?.isActive != true) loop = scope.launch { watch() }
        return START_NOT_STICKY
    }

    private suspend fun watch() {
        val started = System.currentTimeMillis()
        var lastHeartbeat = 0L
        while (scope.isActive && System.currentTimeMillis() - started < LONGEST_TRIP_MS) {
            val sessionId = household.tripSessionId.first() ?: break
            try {
                val live = household.poll()
                val settings = household.settings.first()
                if (live.events.any { it.kind == HouseholdEventKind.ITEM_ADDED || it.kind == HouseholdEventKind.ITEM_REMOVED }) {
                    // Spisak na telefonu se osveži, pa novo odmah vidi i kupovina.
                    runCatching { shopping.synchronizeAndRefresh() }
                }
                postHouseholdNotices(this, householdNotices(this, live.events, settings, shopping = true))
                if (System.currentTimeMillis() - lastHeartbeat >= HEARTBEAT_EVERY_MS) {
                    val session = purchases.get(sessionId)
                    if (session == null || session.archivedAt != null) {
                        runCatching { household.endTrip() }
                        break
                    }
                    if (household.updateTrip(session.tripProgress()) == null) break
                    lastHeartbeat = System.currentTimeMillis()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Bez mreže u prodavnici: pokušava ponovo u sledećem krugu.
            }
            delay(POLL_WHILE_SHOPPING_MS)
        }
        stop()
    }

    private fun stop() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val ACTION_STOP = "rs.pametnakupovina.app.STOP_SHOPPING_TRIP"

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, ShoppingTripService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ShoppingTripService::class.java))
        }
    }
}
