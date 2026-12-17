package io.github.davidrotner.masach.trial.mirroring

/**
 * Harness-only BuildConfig stub matching the default (LAN route disabled)
 * generated trial configuration. Production app builds generate the real
 * BuildConfig from trial/mirror-receiver/build.gradle.kts.
 */
object BuildConfig {
    const val MASACH_TRIAL_LAN_ROUTE_ENABLED: Boolean = false
    const val MASACH_TRIAL_HOST: String = ""
    const val MASACH_TRIAL_LAN_IP: String = ""
    const val MASACH_TRIAL_LAN_PORT: Int = 8454
}
