package com.rikkaminis.app.ui.settings

import com.rikkaminis.app.ui.components.SectionCard
import com.rikkaminis.app.ui.components.SectionFooter
import com.rikkaminis.app.ui.components.SectionHeader
import androidx.activity.compose.BackHandler

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatteryFull
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.rikkaminis.app.MinisApp
import com.rikkaminis.app.R
import com.rikkaminis.app.power.PowerOptimizationManager
import com.rikkaminis.app.ui.theme.ChatColors

/**
 * T50 settings screen — surfaces the two pieces of background-keep-alive
 * state the user can fix from the OS but the app cannot:
 *
 *   1. Battery-optimisation exemption (`isIgnoringBatteryOptimizations`).
 *   2. OEM-specific autostart permission (Xiaomi/Huawei/OPPO/Vivo/Samsung).
 *
 * Both rows just deep-link to the right system settings page; the app
 * has no privileged way to flip these directly. The state for (1) is
 * polled on resume — when the user comes back from the system settings
 * dialog, the row updates to "already allowed".
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackgroundSettingsScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val activity = context as? Activity

    // T180-bg-notif: pull the BackgroundSettingsRepository off the
    // Application instance — keeps AppNavigation parameters unchanged
    // (no plumbing churn through the nav graph). MinisApp.onCreate is
    // guaranteed to have run before any composable composes.
    val app = context.applicationContext as MinisApp
    val backgroundRepo = app.backgroundSettingsRepository
    val taskNotificationsEnabled by backgroundRepo.taskNotificationsEnabled.collectAsState()
    val backgroundOverlayEnabled by backgroundRepo.backgroundOverlayEnabled.collectAsState()

    var ignoringOptimizations by remember {
        mutableStateOf(PowerOptimizationManager.isIgnoringBatteryOptimizations(context))
    }
    var canDrawOverlays by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
                Settings.canDrawOverlays(context),
        )
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    // [audit-0917] DisposableEffect, not LaunchedEffect: the observer was
    // registered on every (re)entry and never removed - it outlived the screen
    // and pinned its context.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                ignoringOptimizations =
                    PowerOptimizationManager.isIgnoringBatteryOptimizations(context)
                canDrawOverlays =
                    Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
                        Settings.canDrawOverlays(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val vendor = remember { PowerOptimizationManager.Vendor.current() }
    val needsOemGuidance = remember { PowerOptimizationManager.needsOemAutostartGuidance() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { SettingsTopBarTitle(stringResource(R.string.bg_section_header)) },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState()),
        ) {
            Spacer(Modifier.size(com.rikkaminis.app.ui.components.SectionDesign.SectionTopGap))
            // T180-bg-notif: Task Notifications toggle. Mirrors iOS
            // EnhancedBackgroundSettingsView's first section (the toggle
            // ships ON to match iOS default — see
            // BackgroundSettingsRepository.DEFAULT_TASK_NOTIFICATIONS).
            SectionHeader(stringResource(R.string.settings_section_notifications))
            SectionCard {
                SettingsSwitchRow(
                    icon = Icons.Outlined.NotificationsActive,
                    title = stringResource(R.string.settings_task_notifications),
                    checked = taskNotificationsEnabled,
                    onCheckedChange = { backgroundRepo.setTaskNotificationsEnabled(it) },
                    showDivider = false,
                )
            }
            SectionFooter(stringResource(R.string.settings_task_notifications_footer))

            // T-bg-overlay phase 2: floating tool-status overlay toggle.
            // Tapping ON without SYSTEM_ALERT_WINDOW deep-links the user to
            // the system "Display over other apps" screen; canDrawOverlays
            // is re-polled on ON_RESUME so flipping the system grant
            // immediately makes the UI reflect ready-to-use state.
            Spacer(Modifier.size(com.rikkaminis.app.ui.components.SectionDesign.SectionTopGap))
            SectionCard {
                SettingsSwitchRow(
                    icon = Icons.Outlined.Layers,
                    title = stringResource(R.string.settings_bg_overlay),
                    checked = backgroundOverlayEnabled && canDrawOverlays,
                    onCheckedChange = { wanted ->
                        if (wanted && !canDrawOverlays) {
                            try {
                                val intent = Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:" + context.packageName),
                                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                                context.startActivity(intent)
                            } catch (_: Throwable) {
                                // Fallback: open generic overlay settings screen.
                                val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                                    .apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                                try { context.startActivity(intent) } catch (_: Throwable) {}
                            }
                            // Persist the user's intent so when they return
                            // with the grant in place, the overlay turns on
                            // immediately (canDrawOverlays re-polls on
                            // ON_RESUME — see LaunchedEffect above).
                            backgroundRepo.setBackgroundOverlayEnabled(true)
                        } else {
                            backgroundRepo.setBackgroundOverlayEnabled(wanted)
                        }
                    },
                    showDivider = false,
                )
            }
            SectionFooter(
                if (!canDrawOverlays && backgroundOverlayEnabled) {
                    stringResource(R.string.settings_bg_overlay_permission_needed)
                } else {
                    stringResource(R.string.settings_bg_overlay_footer)
                },
            )

            Spacer(Modifier.size(com.rikkaminis.app.ui.components.SectionDesign.SectionTopGap))
            SectionHeader(stringResource(R.string.battery_opt_section_title))
            SectionCard {
                SettingsRow(
                    icon = Icons.Outlined.BatteryFull,
                    iconColor = if (ignoringOptimizations) ChatColors.success else MaterialTheme.colorScheme.tertiary,
                    title = stringResource(R.string.battery_opt_row_title),
                    subtitle = if (ignoringOptimizations) {
                        stringResource(R.string.battery_opt_already_exempt)
                    } else {
                        stringResource(R.string.battery_opt_request_subtitle)
                    },
                    onClick = {
                        if (!ignoringOptimizations && activity != null) {
                            PowerOptimizationManager.requestBatteryOptimizationExemption(activity)
                        }
                    },
                    showDivider = false,
                )
            }
            SectionFooter(stringResource(R.string.battery_opt_section_footer))

            if (needsOemGuidance) {
                Spacer(Modifier.size(com.rikkaminis.app.ui.components.SectionDesign.SectionTopGap))
                SectionHeader(stringResource(R.string.rom_autostart_section_title))
                SectionCard {
                    SettingsRow(
                        icon = Icons.Outlined.PhoneAndroid,
                        iconColor = MaterialTheme.colorScheme.tertiary,
                        title = stringResource(R.string.rom_autostart_row_title),
                        subtitle = stringResource(
                            R.string.rom_autostart_row_subtitle,
                            vendor.displayName,
                        ),
                        onClick = {
                            if (activity != null) {
                                val ok = PowerOptimizationManager.openOemAutostartSettings(activity)
                                if (!ok) PowerOptimizationManager.openAppDetailsSettings(activity)
                            }
                        },
                        showDivider = false,
                    )
                }
                SectionFooter(
                    stringResource(R.string.rom_autostart_section_footer, vendor.displayName),
                )
            }

            Spacer(Modifier.size(com.rikkaminis.app.ui.components.SectionDesign.SectionTopGap))
        }
    }
}
