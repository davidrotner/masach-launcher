package io.github.davidrotner.masach.update.scheduling

/**
 * In-process holder for the update engine used by [UpdateJobService].
 *
 * Android may recreate the application process just to run the job, so real
 * wiring must install the engine from `Application.onCreate()` (not only from
 * an Activity). Until then the safe [UpdateBackgroundEngine.DISABLED] default
 * returns [UpdateBackgroundOutcome.DISABLED] without network, storage or UI.
 */
object UpdateBackgroundRuntime {
    @Volatile
    private var engine: UpdateBackgroundEngine = UpdateBackgroundEngine.DISABLED

    fun installEngine(engine: UpdateBackgroundEngine) {
        this.engine = engine
    }

    fun currentEngine(): UpdateBackgroundEngine = engine

    /** Restores the disabled default; useful for process/application teardown. */
    fun resetToDisabled() {
        engine = UpdateBackgroundEngine.DISABLED
    }
}
