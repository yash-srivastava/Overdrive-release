package com.overdrive.app.ui

/**
 * What the `navigate_to` extra names (external surfaces: the OverDrive Launcher's cards, notifications): a page, and
 * for `sentry` optionally one event's clip, as `sentry:<recording id>` (32 lowercase hex). A malformed id falls back
 * to the page alone, so the Sentry recordings still open.
 */
internal data class NavigateTarget(val page: String, val clipId: String? = null) {
    companion object {
        private const val SENTRY = "sentry"

        /** The target [raw] names, or null for none. */
        fun parse(raw: String?): NavigateTarget? {
            val v = raw?.trim().orEmpty()
            if (v.isEmpty()) return null
            if (!v.startsWith("$SENTRY:")) return NavigateTarget(v)
            return NavigateTarget(SENTRY, v.substring(SENTRY.length + 1).takeIf(::validClipId))
        }

        /** A recording id: 32 lowercase hex characters, never a path or a file name. */
        fun validClipId(id: String?): Boolean =
            id != null && id.length == 32 && id.all { it in '0'..'9' || it in 'a'..'f' }
    }
}
