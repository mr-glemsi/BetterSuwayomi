package suwayomi.tachidesk.graphql.types

enum class TrackerRefreshState { IDLE, RUNNING, COMPLETED, CANCELLED, FAILED }

data class TrackerRefreshStatus(
    val state: TrackerRefreshState = TrackerRefreshState.IDLE,
    val total: Int = 0,
    val updated: Int = 0,
    val skipped: Int = 0,
    val failed: Int = 0,
)
