package io.github.davidrotner.masach

/**
 * Harness-only BuildConfig stub matching the default app configuration
 * (hub LAN route disabled). Production builds generate the real BuildConfig.
 */
object BuildConfig {
    const val MASACH_HUB_LAN_ROUTE_ENABLED: Boolean = false
    const val MASACH_HUB_LAN_HOST: String = ""
    const val MASACH_HUB_LAN_IP: String = ""
    const val MASACH_HUB_LAN_PORT: Int = 8454
}
