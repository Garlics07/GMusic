package com.gmusic.app.ui.settings.sections

import androidx.annotation.StringRes
import com.gmusic.app.R

data class ChangelogEntry(
    val key: String,
    @StringRes val descRes: Int,
    @StringRes val titleRes: Int? = null,
    val literalTitle: String? = null
)

object SettingsChangelogData {
    val entries: List<ChangelogEntry> = listOf(
        ChangelogEntry(
            key = "v3.1.2",
            titleRes = R.string.settings_changelog_v312_title,
            descRes = R.string.settings_changelog_v312_desc
        ),
        ChangelogEntry(
            key = "v3.1.0",
            titleRes = R.string.settings_changelog_v310_title,
            descRes = R.string.settings_changelog_v310_desc
        ),
        ChangelogEntry(
            key = "v3.0.5",
            titleRes = R.string.settings_changelog_v305_title,
            descRes = R.string.settings_changelog_v305_desc
        ),
        ChangelogEntry(
            key = "v3.0.4",
            titleRes = R.string.settings_changelog_v304_title,
            descRes = R.string.settings_changelog_v304_desc
        ),
        ChangelogEntry(
            key = "v3.0.3",
            titleRes = R.string.settings_changelog_v303_title,
            descRes = R.string.settings_changelog_v303_desc
        ),
        ChangelogEntry(
            key = "v3.0.2",
            titleRes = R.string.settings_changelog_v302_title,
            descRes = R.string.settings_changelog_v302_desc
        ),
        ChangelogEntry(
            key = "v3.0.1",
            titleRes = R.string.settings_changelog_v301_title,
            descRes = R.string.settings_changelog_v301_desc
        ),
        ChangelogEntry(
            key = "v2.9.5",
            titleRes = R.string.settings_changelog_v295_title,
            descRes = R.string.settings_changelog_v295_desc
        ),
        ChangelogEntry(
            key = "v2.8.9",
            titleRes = R.string.settings_changelog_v289_title,
            descRes = R.string.settings_changelog_v289_desc
        ),
        ChangelogEntry(
            key = "v2.8.5",
            titleRes = R.string.settings_changelog_v285_title,
            descRes = R.string.settings_changelog_v285_desc
        ),
        ChangelogEntry(
            key = "v2.8.0",
            titleRes = R.string.settings_changelog_v280_title,
            descRes = R.string.settings_changelog_v280_desc
        ),
        ChangelogEntry(
            key = "v2.7.0",
            literalTitle = "v2.7.0",
            descRes = R.string.settings_changelog_v270_desc
        ),
        ChangelogEntry(
            key = "v2.6.0",
            literalTitle = "v2.6.0",
            descRes = R.string.settings_changelog_v260_desc
        ),
        ChangelogEntry(
            key = "v2.5.0",
            literalTitle = "v2.5.0",
            descRes = R.string.settings_changelog_v250_desc
        ),
        ChangelogEntry(
            key = "v2.4.0",
            literalTitle = "v2.4.0",
            descRes = R.string.settings_changelog_v240_desc
        ),
        ChangelogEntry(
            key = "v2.3.0",
            literalTitle = "v2.3.0",
            descRes = R.string.settings_changelog_v230_desc
        ),
        ChangelogEntry(
            key = "v2.0.0",
            literalTitle = "v2.0.0",
            descRes = R.string.settings_changelog_v200_desc
        )
    )
}
