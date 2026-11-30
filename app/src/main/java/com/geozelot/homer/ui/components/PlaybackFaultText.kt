package com.geozelot.homer.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.geozelot.homer.R
import com.geozelot.homer.playback.PlaybackFault

/** What to tell the listener about [fault], ending in the retry the line offers. */
@Composable
fun playbackFaultText(fault: PlaybackFault?): String = when (fault) {
    PlaybackFault.Network -> stringResource(R.string.player_error_banner)
    is PlaybackFault.Server -> if (fault.code > 0) {
        stringResource(R.string.player_error_server, fault.code)
    } else {
        stringResource(R.string.player_error_server_unknown)
    }
    PlaybackFault.SignIn -> stringResource(R.string.player_error_sign_in)
    PlaybackFault.Throttled -> stringResource(R.string.player_error_throttled)
    PlaybackFault.Missing -> stringResource(R.string.player_error_missing)
    PlaybackFault.Other, null -> stringResource(R.string.player_error_other)
}
