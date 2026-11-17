package dev.smsforwarder.ui

import androidx.compose.material.icons.materialIcon
import androidx.compose.material.icons.materialPath
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * The two icons the screens use that `material-icons-core` doesn't have. They
 * are kept here so the app doesn't ship `material-icons-extended`, whose
 * thousands of unused icons were most of the APK (no code shrinking,
 * docs/DECISIONS.md D2).
 *
 * The path data is copied unchanged from
 * `androidx.compose.material:material-icons-extended` 1.7.2 (`filled/Error.kt`
 * and `automirrored/filled/Rule.kt`), Copyright 2024 The Android Open Source
 * Project, licensed under the Apache License, Version 2.0
 * (http://www.apache.org/licenses/LICENSE-2.0).
 */
internal object AppIcons {

    /** Material "Error": a filled circle with an exclamation mark. */
    val Error: ImageVector by lazy {
        materialIcon(name = "Filled.Error") {
            materialPath {
                moveTo(12.0f, 2.0f)
                curveTo(6.48f, 2.0f, 2.0f, 6.48f, 2.0f, 12.0f)
                reflectiveCurveToRelative(4.48f, 10.0f, 10.0f, 10.0f)
                reflectiveCurveToRelative(10.0f, -4.48f, 10.0f, -10.0f)
                reflectiveCurveTo(17.52f, 2.0f, 12.0f, 2.0f)
                close()
                moveTo(13.0f, 17.0f)
                horizontalLineToRelative(-2.0f)
                verticalLineToRelative(-2.0f)
                horizontalLineToRelative(2.0f)
                verticalLineToRelative(2.0f)
                close()
                moveTo(13.0f, 13.0f)
                horizontalLineToRelative(-2.0f)
                lineTo(11.0f, 7.0f)
                horizontalLineToRelative(2.0f)
                verticalLineToRelative(6.0f)
                close()
            }
        }
    }

    /** Material "Rule": two lines, one ticked and one crossed. Mirrored in right-to-left layouts. */
    val Rule: ImageVector by lazy {
        materialIcon(name = "AutoMirrored.Filled.Rule", autoMirror = true) {
            materialPath {
                moveTo(16.54f, 11.0f)
                lineTo(13.0f, 7.46f)
                lineToRelative(1.41f, -1.41f)
                lineToRelative(2.12f, 2.12f)
                lineToRelative(4.24f, -4.24f)
                lineToRelative(1.41f, 1.41f)
                lineTo(16.54f, 11.0f)
                close()
                moveTo(11.0f, 7.0f)
                horizontalLineTo(2.0f)
                verticalLineToRelative(2.0f)
                horizontalLineToRelative(9.0f)
                verticalLineTo(7.0f)
                close()
                moveTo(21.0f, 13.41f)
                lineTo(19.59f, 12.0f)
                lineTo(17.0f, 14.59f)
                lineTo(14.41f, 12.0f)
                lineTo(13.0f, 13.41f)
                lineTo(15.59f, 16.0f)
                lineTo(13.0f, 18.59f)
                lineTo(14.41f, 20.0f)
                lineTo(17.0f, 17.41f)
                lineTo(19.59f, 20.0f)
                lineTo(21.0f, 18.59f)
                lineTo(18.41f, 16.0f)
                lineTo(21.0f, 13.41f)
                close()
                moveTo(11.0f, 15.0f)
                horizontalLineTo(2.0f)
                verticalLineToRelative(2.0f)
                horizontalLineToRelative(9.0f)
                verticalLineTo(15.0f)
                close()
            }
        }
    }
}
