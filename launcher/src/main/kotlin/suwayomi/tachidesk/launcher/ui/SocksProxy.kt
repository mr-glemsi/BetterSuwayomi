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
import suwayomi.tachidesk.launcher.jPasswordField
import suwayomi.tachidesk.launcher.jSpinner
import suwayomi.tachidesk.launcher.jTextArea
import suwayomi.tachidesk.launcher.jTextField
import suwayomi.tachidesk.launcher.jpanel
import suwayomi.tachidesk.launcher.keyListener
import javax.swing.SpinnerNumberModel

@Suppress("ktlint:standard:function-naming")
fun Socks5(
    vm: LauncherViewModel,
    scope: CoroutineScope,
) = jpanel(
    MigLayout(
        LC().alignX("center").alignY("center"),
    ),
) {
    jCheckBox(I18n.tr("proxy.enabled"), selected = vm.socksProxyEnabled.value) {
        toolTipText = I18n.tr("proxy.enabled.tooltip")
        actions()
            .onEach {
                vm.socksProxyEnabled.value = isSelected
            }.flowOn(Dispatchers.Default)
            .launchIn(scope)
    }.bind(CC().spanX())

    jTextArea(I18n.tr("proxy.version")) {
        isEditable = false
    }.bind()
    jSpinner(SpinnerNumberModel(vm.socksProxyVersion.value.coerceAtLeast(4), 4, 5, 1)) {
        toolTipText = I18n.tr("proxy.version.tooltip")
        changes()
            .onEach {
                vm.socksProxyVersion.value = (value as Int)
            }.flowOn(Dispatchers.Default)
            .launchIn(scope)
    }.bind(CC().grow().spanX().wrap())

    /*
    TODO
     - Validate host maybe?
     */
    jTextArea(I18n.tr("proxy.host")) {
        isEditable = false
    }.bind()
    jTextField(vm.socksProxyHost.value) {
        isEnabled = vm.socksProxyEnabled.value
        vm.socksProxyEnabled
            .onEach {
                isEnabled = it
            }.launchIn(scope)
        toolTipText = I18n.tr("proxy.host.tooltip")
        actions()
            .onEach {
                vm.socksProxyHost.value = text
            }.flowOn(Dispatchers.Default)
            .launchIn(scope)
        columns = 10
    }.bind(CC().grow().spanX().wrap())

    jTextArea(I18n.tr("proxy.port")) {
        isEditable = false
    }.bind()
    jSpinner(
        SpinnerNumberModel(
            vm.socksProxyPort.value
                .toIntOrNull()
                ?.coerceAtLeast(0) ?: 0,
            0,
            Int.MAX_VALUE,
            1,
        ),
    ) {
        toolTipText = I18n.tr("proxy.port.tooltip")
        isEnabled = vm.socksProxyEnabled.value
        vm.socksProxyEnabled
            .onEach {
                isEnabled = it
            }.launchIn(scope)
        changes()
            .onEach {
                vm.socksProxyPort.value =
                    (value as Int).takeUnless { it == 0 }?.toString().orEmpty()
            }.flowOn(Dispatchers.Default)
            .launchIn(scope)
    }.bind(CC().grow().spanX().wrap())

    jTextArea(I18n.tr("common.username")) {
        isEditable = false
    }.bind()
    jTextField(vm.socksProxyUsername.value) {
        isEnabled = vm.socksProxyEnabled.value
        vm.socksProxyEnabled
            .onEach {
                isEnabled = it
            }.launchIn(scope)
        toolTipText = I18n.tr("proxy.username.tooltip")
        keyListener()
            .filterIsInstance<KeyListenerEvent.Released>()
            .onEach {
                vm.socksProxyUsername.value = text?.trim().orEmpty()
            }.flowOn(Dispatchers.Default)
            .launchIn(scope)
        columns = 10 // todo why?
    }.bind(CC().grow().spanX().wrap())

    jTextArea(I18n.tr("common.password")) {
        isEditable = false
    }.bind()
    jPasswordField(vm.socksProxyPassword.value) {
        isEnabled = vm.socksProxyEnabled.value
        vm.socksProxyEnabled
            .onEach {
                isEnabled = it
            }.launchIn(scope)
        toolTipText = I18n.tr("proxy.password.tooltip")
        keyListener()
            .filterIsInstance<KeyListenerEvent.Released>()
            .onEach {
                vm.socksProxyPassword.value = password?.concatToString()?.trim().orEmpty()
            }.flowOn(Dispatchers.Default)
            .launchIn(scope)
        columns = 10 // todo why?
    }.bind(CC().grow().spanX())
}
