// SPDX-License-Identifier: GPL-3.0-only

package com.openrecorder.app

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

internal data class RootUiState(
    val enabled: Boolean = false,
    val showTouches: Boolean = false,
    val status: RootAccessProbe.Status = RootAccessProbe.Status.UNCHECKED,
)

@Composable
internal fun OthersScreen(
    rootCapture: Boolean,
    showTouches: Boolean,
    rootStatus: RootAccessProbe.Status,
    optionsEnabled: Boolean,
    onRootCaptureChanged: (Boolean) -> Unit,
    onShowTouchesChanged: (Boolean) -> Unit,
    onCheckRoot: () -> Unit,
) {
    val scrollBehavior = MiuixScrollBehavior()
    val checking = rootStatus == RootAccessProbe.Status.CHECKING
    val statusText = stringResource(
        when (rootStatus) {
            RootAccessProbe.Status.UNCHECKED -> R.string.root_status_unchecked
            RootAccessProbe.Status.CHECKING -> R.string.root_status_checking
            RootAccessProbe.Status.GRANTED -> R.string.root_status_granted
            RootAccessProbe.Status.DENIED -> R.string.root_status_denied
            RootAccessProbe.Status.UNAVAILABLE -> R.string.root_status_unavailable
            RootAccessProbe.Status.TIMEOUT -> R.string.root_status_timeout
            RootAccessProbe.Status.ERROR -> R.string.root_status_error
        },
    )
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = stringResource(R.string.nav_others),
                scrollBehavior = scrollBehavior,
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .scrollEndHaptic()
                .overScrollVertical()
                .nestedScroll(scrollBehavior.nestedScrollConnection),
            contentPadding = PaddingValues(
                top = innerPadding.calculateTopPadding() + 12.dp,
                bottom = 28.dp + LocalFloatingNavigationBottomPadding.current,
            ),
        ) {
            item {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    BasicComponent(
                        title = stringResource(R.string.advanced_controls),
                        summary = stringResource(R.string.advanced_controls_summary),
                    )
                }
            }
            item {
                SmallTitle(text = stringResource(R.string.section_root))
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    ArrowPreference(
                        title = stringResource(R.string.root_check_access),
                        summary = statusText,
                        enabled = optionsEnabled && !checking,
                        onClick = onCheckRoot,
                    )
                    SwitchPreference(
                        title = stringResource(R.string.root_capture),
                        summary = stringResource(R.string.root_capture_summary),
                        checked = rootCapture,
                        enabled = optionsEnabled && !checking,
                        onCheckedChange = onRootCaptureChanged,
                    )
                    SwitchPreference(
                        title = stringResource(R.string.show_touches),
                        checked = showTouches,
                        enabled = optionsEnabled && !checking,
                        onCheckedChange = onShowTouchesChanged,
                    )
                }
            }
        }
    }
}
