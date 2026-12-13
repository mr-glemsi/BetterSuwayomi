package suwayomi.tachidesk.launcher.ui

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import net.miginfocom.layout.CC
import net.miginfocom.layout.LC
import net.miginfocom.swing.MigLayout
import suwayomi.tachidesk.launcher.I18n
import suwayomi.tachidesk.launcher.KeyListenerEvent
import suwayomi.tachidesk.launcher.LauncherViewModel
import suwayomi.tachidesk.launcher.actions
import suwayomi.tachidesk.launcher.bind
import suwayomi.tachidesk.launcher.changes
import suwayomi.tachidesk.launcher.jCheckBox
import suwayomi.tachidesk.launcher.jSpinner
import suwayomi.tachidesk.launcher.jTextArea
import suwayomi.tachidesk.launcher.jTextField
import suwayomi.tachidesk.launcher.jpanel
import suwayomi.tachidesk.launcher.keyListener
import java.net.URI
import javax.swing.SpinnerNumberModel

@Suppress("ktlint:standard:function-naming")
fun Cloudflare(
    vm: LauncherViewModel,
    scope: CoroutineScope,
) = jpanel(
    MigLayout(
        LC().alignX("center").alignY("center"),
    ),
) {
    jCheckBox(I18n.tr("cloudflare.enabled"), selected = vm.flareSolverrEnabled.value) {
        toolTipText = I18n.tr("cloudflare.enabled.tooltip")
        actions()
            .onEach {
                vm.flareSolverrEnabled.value = isSelected
            }.flowOn(Dispatchers.Default)
            .launchIn(scope)
    }.bind(CC().wrap())
    jTextArea(I18n.tr("cloudflare.url")) {
        isEditable = false
    }.bind()
    jTextField(vm.flareSolverrUrl.value) {
        toolTipText = I18n.tr("cloudflare.url.tooltip")
        keyListener()
            .filterIsInstance<KeyListenerEvent.Released>()
            .map {
                text?.trim()
            }.onEach {
                if (!it.isNullOrBlank() && runCatching { URI(it).toURL() }.isSuccess) {
                    vm.flareSolverrUrl.value = it
                }
            }.flowOn(Dispatchers.Default)
            .launchIn(scope)
        columns = 10
    }.bind(CC().grow().spanX().wrap())

    jTextArea(I18n.tr("cloudflare.timeout")) {
        isEditable = false
    }.bind()
    jSpinner(
        SpinnerNumberModel(
            vm.flareSolverrTimeout.value.coerceAtLeast(10),
            10,
            Int.MAX_VALUE,
            1,
        ),
    ) {
        toolTipText = I18n.tr("cloudflare.timeout.tooltip")
        changes()
            .onEach {
                vm.flareSolverrTimeout.value = (value as Int)
            }.flowOn(Dispatchers.Default)
            .launchIn(scope)
    }.bind(CC().grow().spanX().wrap())

    jTextArea(I18n.tr("cloudflare.session")) {
        isEditable = false
    }.bind()
    jTextField(vm.flareSolverrSessionName.value) {
        toolTipText = I18n.tr("cloudflare.session.tooltip")
        keyListener()
            .filterIsInstance<KeyListenerEvent.Released>()
            .map {
                text?.trim()
            }.onEach {
                if (!it.isNullOrBlank()) {
                    vm.flareSolverrSessionName.value = it
                }
            }.flowOn(Dispatchers.Default)
            .launchIn(scope)
        columns = 10
    }.bind(CC().grow().spanX().wrap())

    jTextArea(I18n.tr("cloudflare.sessionTtl")) {
        isEditable = false
    }.bind()
    jSpinner(
        SpinnerNumberModel(
            vm.flareSolverrSessionTtl.value.coerceAtLeast(2),
            2,
            Int.MAX_VALUE,
            1,
        ),
    ) {
        toolTipText = I18n.tr("cloudflare.sessionTtl.tooltip")
        changes()
            .onEach {
                vm.flareSolverrSessionTtl.value = (value as Int)
            }.flowOn(Dispatchers.Default)
            .launchIn(scope)
    }.bind(CC().grow().spanX().wrap())
    jCheckBox(I18n.tr("cloudflare.fallback"), selected = vm.flareSolverrAsResponseFallback.value) {
        toolTipText = I18n.tr("cloudflare.fallback.tooltip")
        actions()
            .onEach {
                vm.flareSolverrAsResponseFallback.value = isSelected
            }.flowOn(Dispatchers.Default)
            .launchIn(scope)
    }.bind(CC().wrap())
}
