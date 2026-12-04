/*
 * Path data in this file comes from Material Icons (Rounded), Copyright The Android Open Source
 * Project, licensed under the Apache License, Version 2.0.
 */
@file:Suppress("ktlint", "MagicNumber")

package com.aicontrolcenter.app.ui.icons

import androidx.compose.ui.graphics.vector.ImageVector

/** Material Icons Rounded "FileDownload": "On this phone" › Download. */
val AppIcons.Download: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
    appIcon("Download") {
        p {
            moveTo(16.59f, 9f); horizontalLineTo(15f); verticalLineTo(4f)
            curveToRelative(0f, -0.55f, -0.45f, -1f, -1f, -1f); horizontalLineToRelative(-4f)
            curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f); verticalLineToRelative(5f)
            horizontalLineTo(7.41f); curveToRelative(-0.89f, 0f, -1.34f, 1.08f, -0.71f, 1.71f)
            lineToRelative(4.59f, 4.59f); curveToRelative(0.39f, 0.39f, 1.02f, 0.39f, 1.41f, 0f)
            lineToRelative(4.59f, -4.59f); curveToRelative(0.63f, -0.63f, 0.19f, -1.71f, -0.7f, -1.71f); close()
            moveTo(5f, 19f); curveToRelative(0f, 0.55f, 0.45f, 1f, 1f, 1f); horizontalLineToRelative(12f)
            curveToRelative(0.55f, 0f, 1f, -0.45f, 1f, -1f); reflectiveCurveToRelative(-0.45f, -1f, -1f, -1f)
            horizontalLineTo(6f); curveToRelative(-0.55f, 0f, -1f, 0.45f, -1f, 1f); close()
        }
    }
}
