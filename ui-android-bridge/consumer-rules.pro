# All bridge calls use public, statically referenced APIs; no blanket keep rules are needed.
# Suppress R8 missing-class warnings for API 37 MemoryBudgetManager referenced by the pinned
# meguviz-android-runtime:1.2.0 AAR when consuming apps compile against older SDKs.
-dontwarn android.app.MemoryBudgetManager*
