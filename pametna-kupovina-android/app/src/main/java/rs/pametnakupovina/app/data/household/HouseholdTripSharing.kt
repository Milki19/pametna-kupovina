package rs.pametnakupovina.app.data.household

import android.content.Context
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.StateFlow
import rs.pametnakupovina.app.alerts.ShoppingTripService
import rs.pametnakupovina.app.data.purchase.PurchaseSession

/** Kupovina najavljena domaćinstvu, sa servisom koji je prati dok traje. */
@Singleton
class HouseholdTripSharing @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val household: HouseholdRepository
) : TripSharing {

    override val addedBy: StateFlow<Map<Long, String?>> = household.addedBy

    override suspend fun start(session: PurchaseSession): Boolean {
        val trip = household.startTrip(
            session.snapshot.listId,
            session.id,
            session.snapshot.scenario.stores.minByOrNull { it.stopOrder }?.storeId,
            session.storeLabel(),
            session.tripProgress()
        ) ?: return false
        if (trip.me) ShoppingTripService.start(context)
        return true
    }

    override suspend fun update(session: PurchaseSession) {
        household.updateTrip(session.tripProgress())
    }

    override suspend fun end() {
        try {
            household.endTrip()
        } finally {
            ShoppingTripService.stop(context)
        }
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class HouseholdModule {
    @Binds
    abstract fun bindTripSharing(sharing: HouseholdTripSharing): TripSharing
}
