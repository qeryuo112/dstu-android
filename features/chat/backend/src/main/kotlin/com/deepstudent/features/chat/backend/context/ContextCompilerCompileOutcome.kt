package com.deepstudent.features.chat.backend.context

/** Outcome of a context compile. */
enum class ContextCompilerCompileOutcome {
    /** Compiled history fits the budget. */
    Ok,

    /** Projection fell back to raw history because summary/boundary were invalid. */
    RawHistoryFallback,

    /** Protected rows cannot fit the budget; compaction (S3.24) is required. */
    ContextWindowExceeded,
}
