package rs.pametnakupovina.app.ui.screens

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Duration
import java.time.Instant
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import retrofit2.HttpException
import rs.pametnakupovina.app.R
import rs.pametnakupovina.app.data.BarcodeScanner
import rs.pametnakupovina.app.data.NotAHouseholdCode
import rs.pametnakupovina.app.data.ScanCancelled
import rs.pametnakupovina.app.data.ScannerFailed
import rs.pametnakupovina.app.data.ShoppingRepository
import rs.pametnakupovina.app.data.household.HouseholdRepository
import rs.pametnakupovina.app.data.household.HouseholdSettings
import rs.pametnakupovina.app.data.network.HouseholdDto
import rs.pametnakupovina.app.data.network.HouseholdMemberDto
import rs.pametnakupovina.app.data.network.ShoppingTripDto
import rs.pametnakupovina.app.data.network.serverMessage
import rs.pametnakupovina.app.text.UiText
import rs.pametnakupovina.app.text.asString
import rs.pametnakupovina.app.text.asUiText
import rs.pametnakupovina.app.text.uiText
import rs.pametnakupovina.app.ui.components.AppIcon
import rs.pametnakupovina.app.ui.components.AppSpacing
import rs.pametnakupovina.app.ui.components.AppTopBar
import rs.pametnakupovina.app.ui.components.Barcode
import rs.pametnakupovina.app.ui.components.ErrorState
import rs.pametnakupovina.app.ui.components.GlassCard
import rs.pametnakupovina.app.ui.components.IconTile
import rs.pametnakupovina.app.ui.components.LoadingState
import rs.pametnakupovina.app.ui.components.NoticeBanner
import rs.pametnakupovina.app.ui.components.SectionHeader
import rs.pametnakupovina.app.ui.components.StatusPill
import rs.pametnakupovina.app.ui.components.StatusTone
import rs.pametnakupovina.app.ui.components.TonalActionButton
import rs.pametnakupovina.app.ui.components.cardBorder

/** Kod važi koliko i na serveru (AccountSignInService.INVITE_VALID_FOR). */
private const val INVITE_VALID_MS = 15 * 60 * 1000L
/** Dok je ekran otvoren, ko je u kupovini osvežava se ovoliko često. */
private const val REFRESH_WHILE_OPEN_MS = 15_000L

data class HouseholdUiState(
    val household: HouseholdDto? = null,
    val loadFailed: Boolean = false,
    val inviteQr: String? = null,
    /** SystemClock.elapsedRealtime() kad kod ističe. */
    val inviteExpiresAt: Long = 0,
    val busy: Boolean = false,
    val joined: Boolean = false,
    val message: UiText? = null
)

@HiltViewModel
class HouseholdViewModel @Inject constructor(
    private val repository: ShoppingRepository,
    private val household: HouseholdRepository,
    private val scanner: BarcodeScanner
) : ViewModel() {

    private val _uiState = MutableStateFlow(HouseholdUiState())
    val uiState: StateFlow<HouseholdUiState> = _uiState.asStateFlow()

    val settings: StateFlow<HouseholdSettings> = household.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HouseholdSettings())

    fun load() {
        viewModelScope.launch {
            try {
                val loaded = household.household()
                _uiState.update { it.copy(household = loaded, loadFailed = false) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                _uiState.update { it.copy(loadFailed = it.household == null) }
            }
        }
    }

    fun rename(name: String) = run(uiText(R.string.household_rename_failed)) {
        val renamed = household.rename(name)
        _uiState.update { it.copy(household = renamed) }
        null
    }

    fun invite() = run(uiText(R.string.household_invite_failed)) {
        val qr = repository.householdInvite()
        _uiState.update {
            it.copy(inviteQr = qr, inviteExpiresAt = SystemClock.elapsedRealtime() + INVITE_VALID_MS)
        }
        null
    }

    fun join(activityContext: Context) = run(uiText(R.string.household_join_failed)) {
        repository.joinHousehold(scanner.anyBarcode(activityContext).value)
        household.forgetSeenEvents()
        _uiState.update { it.copy(joined = true, household = household.household()) }
        uiText(R.string.household_joined)
    }

    fun removeMember(deviceId: Long) = run(uiText(R.string.household_remove_failed)) {
        repository.removeAccountDevice(deviceId)
        _uiState.update { it.copy(household = household.household()) }
        null
    }

    fun setNotifyAdds(enabled: Boolean) {
        viewModelScope.launch { household.setNotifyAdds(enabled) }
    }

    fun setNotifyTrips(enabled: Boolean) {
        viewModelScope.launch { household.setNotifyTrips(enabled) }
    }

    private fun run(failure: UiText, action: suspend () -> UiText?) {
        if (_uiState.value.busy) return
        viewModelScope.launch {
            _uiState.update { it.copy(busy = true, message = null) }
            val message = try {
                action()
            } catch (error: CancellationException) {
                throw error
            } catch (_: ScanCancelled) {
                null
            } catch (_: ScannerFailed) {
                uiText(R.string.household_scan_failed)
            } catch (_: NotAHouseholdCode) {
                uiText(R.string.household_not_a_code)
            } catch (error: HttpException) {
                error.serverMessage()?.asUiText() ?: failure
            } catch (_: Exception) {
                failure
            }
            _uiState.update { it.copy(busy = false, message = message) }
        }
    }
}

/**
 * Domaćinstvo: ko je u njemu, ko je sada u kupovini i dokle je stigao, poziv
 * novog ukućanina i šta telefon javlja. Po stitch nacrtu „Domaćinstvo i QR
 * pozivnica"; deljenje kartica i računa nije prekidač jer domaćinstvo deli
 * ceo nalog.
 */
@Composable
fun HouseholdScreen(
    onBack: () -> Unit,
    onJoined: () -> Unit,
    onLeave: () -> Unit,
    viewModel: HouseholdViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // Ko je u kupovini menja se dok je ekran otvoren.
    val scope = rememberCoroutineScope()
    LifecycleResumeEffect(Unit) {
        val job = scope.launch {
            while (true) {
                viewModel.load()
                delay(REFRESH_WHILE_OPEN_MS)
            }
        }
        onPauseOrDispose { job.cancel() }
    }
    LaunchedEffect(state.joined) { if (state.joined) onJoined() }

    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val askForNotifications = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    // U domaćinstvu obaveštenja imaju smisla; pita se jednom, kad se vidi zašto.
    LaunchedEffect(state.household?.shared) {
        if (state.household?.shared == true && (settings.notifyAdds || settings.notifyTrips)) askForNotifications()
    }

    Scaffold(
        containerColor = Color.Transparent,
        topBar = { AppTopBar(title = stringResource(R.string.household_title), onBack = onBack) }
    ) { padding ->
        val household = state.household
        when {
            household == null && state.loadFailed -> Box(Modifier.padding(padding)) {
                ErrorState(
                    title = stringResource(R.string.household_title),
                    message = stringResource(R.string.household_load_failed),
                    onRetry = viewModel::load
                )
            }
            household == null -> Box(Modifier.padding(padding)) { LoadingState() }
            else -> Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = AppSpacing.lg, vertical = AppSpacing.md)
                    .testTag("household-screen"),
                verticalArrangement = Arrangement.spacedBy(AppSpacing.lg)
            ) {
                HouseholdHeader(household)
                state.message?.let {
                    NoticeBanner(text = it.asString(), modifier = Modifier.testTag("household-message"))
                }
                MembersSection(household, state.busy, viewModel::rename, viewModel::removeMember)
                InviteSection(state, onInvite = viewModel::invite, onShare = { link -> shareInvite(context, link) })
                JoinCard(enabled = !state.busy && !state.joined, onJoin = { viewModel.join(context) })
                if (household.shared) {
                    NotificationSettings(
                        settings = settings,
                        onAdds = { enabled -> viewModel.setNotifyAdds(enabled); if (enabled) askForNotifications() },
                        onTrips = { enabled -> viewModel.setNotifyTrips(enabled); if (enabled) askForNotifications() }
                    )
                    TonalActionButton(
                        text = stringResource(R.string.household_leave),
                        icon = R.drawable.ic_close,
                        onClick = onLeave,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("household-leave")
                    )
                    Text(
                        stringResource(R.string.household_leave_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun HouseholdHeader(household: HouseholdDto) {
    val shopping = household.members.count { it.trip != null }
    GlassCard(color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(AppSpacing.lg),
            horizontalArrangement = Arrangement.spacedBy(AppSpacing.md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconTile(R.drawable.ic_home)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AppSpacing.xs)) {
                Text(
                    if (household.shared) {
                        pluralStringResource(R.plurals.household_members_count, household.members.size, household.members.size)
                    } else {
                        stringResource(R.string.household_alone_title)
                    },
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    stringResource(if (household.shared) R.string.household_shared_intro else R.string.household_intro),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (shopping > 0) {
                    StatusPill(pluralStringResource(R.plurals.household_shopping_now, shopping, shopping), StatusTone.POSITIVE)
                }
            }
        }
    }
}

@Composable
private fun MembersSection(
    household: HouseholdDto,
    busy: Boolean,
    onRename: (String) -> Unit,
    onRemove: (Long) -> Unit
) {
    var renaming by rememberSaveable { mutableStateOf(false) }
    var removing by rememberSaveable { mutableStateOf<Long?>(null) }
    val me = household.members.firstOrNull { it.me }

    Column(verticalArrangement = Arrangement.spacedBy(AppSpacing.sm)) {
        SectionHeader(stringResource(R.string.household_members_header), trailing = household.members.size.toString())
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Column {
                household.members.forEach { member ->
                    MemberRow(
                        member = member,
                        onRename = { renaming = true },
                        onRemove = { removing = member.deviceId }
                    )
                }
            }
        }
        if (me != null && me.name.isNullOrBlank()) {
            // Bez imena ukućani vide samo „Ukućanin"; ponudi odmah.
            TonalActionButton(
                text = stringResource(R.string.household_set_my_name),
                icon = R.drawable.ic_add,
                enabled = !busy,
                onClick = { renaming = true },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("household-set-name")
            )
        }
    }

    if (renaming) {
        RenameDialog(
            current = me?.name.orEmpty(),
            onDismiss = { renaming = false },
            onSave = { name -> renaming = false; onRename(name) }
        )
    }
    removing?.let { deviceId ->
        val member = household.members.firstOrNull { it.deviceId == deviceId }
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text(stringResource(R.string.household_remove_title, memberName(member))) },
            text = { Text(stringResource(R.string.household_remove_text)) },
            confirmButton = {
                TextButton(
                    onClick = { removing = null; onRemove(deviceId) },
                    modifier = Modifier.testTag("household-remove-confirm")
                ) { Text(stringResource(R.string.household_remove_confirm)) }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text(stringResource(R.string.common_cancel)) } }
        )
    }
}

@Composable
private fun memberName(member: HouseholdMemberDto?): String =
    member?.name?.takeIf { it.isNotBlank() }
        ?: member?.deviceName?.takeIf { it.isNotBlank() }
        ?: stringResource(R.string.household_someone)

@Composable
private fun MemberRow(member: HouseholdMemberDto, onRename: () -> Unit, onRemove: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    val name = memberName(member)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .padding(horizontal = AppSpacing.md, vertical = AppSpacing.sm)
            .testTag("household-member-${member.deviceId}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.md)
    ) {
        Initials(name, shopping = member.trip != null)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(AppSpacing.sm), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    name,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (member.me) StatusPill(stringResource(R.string.household_me), StatusTone.NEUTRAL)
            }
            val trip = member.trip
            Text(
                if (trip != null) tripStatus(trip) else seenStatus(member.lastSeenAt),
                style = MaterialTheme.typography.bodySmall,
                color = if (trip != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Box {
            IconButton(onClick = { menu = true }, modifier = Modifier.testTag("household-member-menu-${member.deviceId}")) {
                AppIcon(R.drawable.ic_more_vert, contentDescription = stringResource(R.string.household_member_actions, name))
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                if (member.me) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.household_rename)) },
                        onClick = { menu = false; onRename() }
                    )
                } else {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.household_remove)) },
                        onClick = { menu = false; onRemove() }
                    )
                }
            }
        }
    }
}

@Composable
private fun Initials(name: String, shopping: Boolean) {
    val initials = name.split(' ').filter { it.isNotBlank() }.take(2).joinToString("") { it.take(1).uppercase() }
    Box {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.size(44.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(initials.ifEmpty { "?" }, style = MaterialTheme.typography.titleSmall)
            }
        }
        if (shopping) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .size(14.dp)
                    .align(Alignment.TopEnd)
            ) {}
        }
    }
}

/** „U kupovini: Maxi, Južni bulevar · 3 od 8". */
@Composable
fun tripStatus(trip: ShoppingTripDto): String {
    val store = trip.storeLabel?.takeIf { it.isNotBlank() }
    val progress = if (trip.itemsTotal > 0) {
        stringResource(R.string.household_trip_progress, trip.boughtItemIds.size, trip.itemsTotal)
    } else {
        null
    }
    val where = store?.let { stringResource(R.string.household_trip_at, it) } ?: stringResource(R.string.household_trip_on)
    return listOfNotNull(where, progress).joinToString(" · ")
}

@Composable
private fun seenStatus(lastSeenAt: String?): String {
    val seen = lastSeenAt?.let { runCatching { Instant.parse(it) }.getOrNull() }
        ?: return stringResource(R.string.household_seen_unknown)
    val minutes = Duration.between(seen, Instant.now()).toMinutes().coerceAtLeast(0)
    return when {
        minutes < 2 -> stringResource(R.string.household_seen_now)
        minutes < 60 -> stringResource(R.string.household_seen_minutes, minutes.toInt())
        minutes < 48 * 60 -> stringResource(R.string.household_seen_hours, (minutes / 60).toInt())
        else -> stringResource(R.string.household_seen_days, (minutes / (24 * 60)).toInt())
    }
}

@Composable
private fun RenameDialog(current: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(current) }
    val tooLong = text.trim().length > 24
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.household_rename_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(AppSpacing.sm)) {
                Text(stringResource(R.string.household_rename_hint), style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    isError = tooLong,
                    supportingText = if (tooLong) ({ Text(stringResource(R.string.household_rename_too_long)) }) else null,
                    placeholder = { Text(stringResource(R.string.household_rename_placeholder)) },
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (!tooLong) onSave(text) }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("household-name-field")
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(text) },
                enabled = !tooLong,
                modifier = Modifier.testTag("household-name-save")
            ) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) } }
    )
}

@Composable
private fun InviteSection(state: HouseholdUiState, onInvite: () -> Unit, onShare: (String) -> Unit) {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(state.inviteQr) {
        while (state.inviteQr != null) {
            now = SystemClock.elapsedRealtime()
            delay(1_000)
        }
    }
    val qr = state.inviteQr
    val left = (state.inviteExpiresAt - now).coerceAtLeast(0)
    val expired = qr != null && left == 0L

    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(AppSpacing.lg),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(AppSpacing.md)
        ) {
            Text(
                stringResource(R.string.household_invite_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.semantics { heading() }
            )
            Text(
                stringResource(R.string.household_join_instructions),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (qr != null && !expired) {
                Surface(shape = MaterialTheme.shapes.medium, color = Color.White, border = cardBorder) {
                    Barcode(
                        qr,
                        "QR_CODE",
                        modifier = Modifier
                            .padding(AppSpacing.md)
                            .size(200.dp)
                            .testTag("household-qr"),
                        // Kod je ključ naloga; čitač ekrana ne treba da ga izgovara.
                        contentDescription = stringResource(R.string.household_qr_description)
                    )
                }
                val minutes = left / 60_000
                val seconds = (left / 1_000) % 60
                StatusPill(
                    stringResource(R.string.household_code_expires_in, "%d:%02d".format(minutes, seconds)),
                    StatusTone.WARNING
                )
                TonalActionButton(
                    text = stringResource(R.string.household_share_invite),
                    icon = R.drawable.ic_share,
                    primary = true,
                    onClick = { onShare(qr) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("household-share")
                )
            }
            if (expired) {
                Text(
                    stringResource(R.string.household_code_expired),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
            }
            TonalActionButton(
                text = stringResource(if (qr == null) R.string.household_invite else R.string.household_new_code),
                icon = R.drawable.ic_add,
                primary = qr == null || expired,
                enabled = !state.busy,
                onClick = onInvite,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("household-invite")
            )
        }
    }
}

@Composable
private fun JoinCard(enabled: Boolean, onJoin: () -> Unit) {
    GlassCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(AppSpacing.md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AppSpacing.md)
        ) {
            IconTile(R.drawable.ic_camera)
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.household_join_title), style = MaterialTheme.typography.titleSmall)
                Text(
                    stringResource(R.string.household_join_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
    TonalActionButton(
        text = stringResource(R.string.household_join),
        icon = R.drawable.ic_camera,
        enabled = enabled,
        onClick = onJoin,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("household-join")
    )
}

@Composable
private fun NotificationSettings(
    settings: HouseholdSettings,
    onAdds: (Boolean) -> Unit,
    onTrips: (Boolean) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(AppSpacing.sm)) {
        SectionHeader(stringResource(R.string.household_notifications_header))
        GlassCard(modifier = Modifier.fillMaxWidth()) {
            Column {
                SettingRow(
                    icon = R.drawable.ic_shopping_cart,
                    title = stringResource(R.string.household_notify_adds_title),
                    text = stringResource(R.string.household_notify_adds_text),
                    checked = settings.notifyAdds,
                    onChange = onAdds,
                    tag = "household-notify-adds"
                )
                SettingRow(
                    icon = R.drawable.ic_home,
                    title = stringResource(R.string.household_notify_trips_title),
                    text = stringResource(R.string.household_notify_trips_text),
                    checked = settings.notifyTrips,
                    onChange = onTrips,
                    tag = "household-notify-trips"
                )
            }
        }
        Text(
            stringResource(R.string.household_notifications_privacy),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun SettingRow(
    icon: Int,
    title: String,
    text: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    tag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(AppSpacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AppSpacing.md)
    ) {
        AppIcon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange, modifier = Modifier.testTag(tag))
    }
}

/** Link poziva kroz Viber, WhatsApp, poruku…; važi 15 minuta i jednom. */
private fun shareInvite(context: Context, link: String) {
    val send = Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_TEXT, context.getString(R.string.household_share_text, link))
    context.startActivity(Intent.createChooser(send, context.getString(R.string.household_share_invite)))
}
