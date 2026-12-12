package rs.pametnakupovina.app.data.preferences

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.travelDataStore by preferencesDataStore(name = "travel")
private val WALKING = booleanPreferencesKey("walking")
private val ORIGIN_LATITUDE = doublePreferencesKey("origin_latitude")
private val ORIGIN_LONGITUDE = doublePreferencesKey("origin_longitude")
private val ORIGIN_LABEL = stringPreferencesKey("origin_label")

/** Poslednja polazna tačka, samo na telefonu. */
data class SavedOrigin(val latitude: Double, val longitude: Double, val label: String?)

/** Kolima ili peške do prodavnica; pamti se izbor sa Polazne tačke. */
@Singleton
class TravelModeStore @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    val walking: Flow<Boolean> = context.travelDataStore.data.map { it[WALKING] ?: false }

    suspend fun isWalking(): Boolean = walking.first()

    suspend fun setWalking(walking: Boolean) {
        context.travelDataStore.edit { it[WALKING] = walking }
    }

    /** Polazna tačka prošlog računanja; adresa se ne kuca ponovo (test 11.12.2026). */
    suspend fun lastOrigin(): SavedOrigin? = context.travelDataStore.data.first().let { saved ->
        val latitude = saved[ORIGIN_LATITUDE] ?: return@let null
        val longitude = saved[ORIGIN_LONGITUDE] ?: return@let null
        SavedOrigin(latitude, longitude, saved[ORIGIN_LABEL])
    }

    suspend fun rememberOrigin(origin: SavedOrigin) {
        context.travelDataStore.edit {
            it[ORIGIN_LATITUDE] = origin.latitude
            it[ORIGIN_LONGITUDE] = origin.longitude
            if (origin.label != null) it[ORIGIN_LABEL] = origin.label else it.remove(ORIGIN_LABEL)
        }
    }
}
