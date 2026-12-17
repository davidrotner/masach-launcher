package io.github.davidrotner.masach

import io.github.davidrotner.masach.trial.mirroring.BuildConfig as TrialConfig

// Shared pairing transport expects the launcher names. Use only this APK's route.
internal object BuildConfig {
    val MASACH_HUB_LAN_ROUTE_ENABLED = TrialConfig.MASACH_TRIAL_LAN_ROUTE_ENABLED
    val MASACH_HUB_LAN_HOST = TrialConfig.MASACH_TRIAL_HOST
    val MASACH_HUB_LAN_IP = TrialConfig.MASACH_TRIAL_LAN_IP
    val MASACH_HUB_LAN_PORT = TrialConfig.MASACH_TRIAL_LAN_PORT
}
