package io.omaremote.android

/** Stable preference IDs. Applied on the next connection, never by resizing a display. */
internal enum class VideoQuality(val id: String, val label: String, val description: String) {
    AUTOMATIC("automatic", "Automatic", "Save data for remote links · Balanced on direct LAN · lowers quality on video retry"),
    BALANCED("balanced", "Balanced", "Smooth everyday use"),
    TEXT_CLARITY("text_clarity", "Text clarity", "Higher bitrate · uses more data"),
    SAVE_DATA("save_data", "Save data", "Lower bitrate and frame rate"),
    ;
    companion object {
        fun fromSaved(value: String?): VideoQuality = entries.firstOrNull { it.id == value } ?: AUTOMATIC
    }
}
