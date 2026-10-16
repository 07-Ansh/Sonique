package android.os

/**
 * The mockable Android jar reports SDK 0. Exercise Sonique's real minimum API instead:
 * DataStore uses NIO replacement on API 26+, while the pre-26 renameTo fallback cannot
 * replace an existing file on Windows. File IO and DataStore remain real in these tests.
 */
class Build private constructor() {
    class VERSION private constructor() {
        companion object {
            @JvmField
            val SDK_INT: Int = 26
        }
    }
}
