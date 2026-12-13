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
import suwayomi.tachidesk.launcher.LanguageOption
import suwayomi.tachidesk.launcher.LauncherViewModel
import suwayomi.tachidesk.launcher.actions
import suwayomi.tachidesk.launcher.bind
import suwayomi.tachidesk.launcher.changes
import suwayomi.tachidesk.launcher.jCheckBox
import suwayomi.tachidesk.launcher.jComboBox
import suwayomi.tachidesk.launcher.jSpinner
import suwayomi.tachidesk.launcher.jTextArea
import suwayomi.tachidesk.launcher.jTextField
import suwayomi.tachidesk.launcher.jpanel
import suwayomi.tachidesk.launcher.keyListener
import javax.swing.SpinnerNumberModel

@Suppress("ktlint:standard:function-naming")
fun Misc(
    vm: LauncherViewModel,
    scope: CoroutineScope,
    onLanguageChanged: (String?) -> Unit = {},
) = jpanel(
    MigLayout(
        LC().alignX("center").alignY("center"),
    ),
) {
    jTextArea(I18n.tr("misc.language")) {
        isEditable = false
    }.bind()
    val options = I18n.languageOptions().toTypedArray()
    jComboBox(options) {
        selectedItem = options.firstOrNull { it.code == vm.language.value } ?: options.first()
        toolTipText = I18n.tr("misc.language.tooltip")
        actions()
            .onEach {
                val chosen = selectedItem as? LanguageOption ?: return@onEach
                if (chosen.code != vm.language.value) {
                    vm.language.value = chosen.code
                    onLanguageChanged(chosen.code)
                }
            }.flowOn(Dispatchers.Default)
            .launchIn(scope)
    }.bind(CC().grow().spanX().wrap())

    jCheckBox(I18n.tr("misc.debug"), selected = vm.debug.value) {
        toolTipText = I18n.tr("misc.debug.tooltip")
        actions()
            .onEach {
                vm.debug.value = isSelected
            }.flowOn(Dispatchers.Default)
            .launchIn(scope)
    }.bind(CC().wrap())

    jCheckBox(I18n.tr("misc.systemTray"), selected = vm.systemTray.value) {
        toolTipText = I18n.tr("misc.systemTray.tooltip")
        actions()
            .onEach {
                vm.systemTray.value = isSelected
            }.flowOn(Dispatchers.Default)
            .launchIn(scope)
    }.bind(CC().grow().spanX().wrap())

    jTextArea(I18n.tr("misc.maxLogFiles")) {
        isEditable = false
    }.bind()
    jSpinner(
        SpinnerNumberModel(
            vm.maxLogFiles.value.coerceAtLeast(10),
            0,
            Int.MAX_VALUE,
            1,
        ),
    ) {
        toolTipText = I18n.tr("misc.maxLogFiles.tooltip")
        changes()
            .onEach {
                vm.maxLogFiles.value = (value as Int)
            }.flowOn(Dispatchers.Default)
            .launchIn(scope)
    }.bind(CC().grow().spanX().wrap())

    val regex = "([0-9]+)\\s*(|kb|mb|gb)s?".toRegex(RegexOption.IGNORE_CASE)

    jTextArea(I18n.tr("misc.maxLogFileSize")) {
        isEditable = false
    }.bind()
    jTextField(vm.maxLogFileSize.value) {
        toolTipText = I18n.tr("misc.maxLogFileSize.tooltip")
        keyListener()
            .filterIsInstance<KeyListenerEvent.Released>()
            .map {
                text?.trim()
            }.onEach {
                if (!it.isNullOrBlank() && regex.matches(it.trim())) {
                    vm.maxLogFileSize.value = it.trim()
                }
            }.flowOn(Dispatchers.Default)
            .launchIn(scope)
        columns = 10
    }.bind(CC().grow().spanX().wrap())

    jTextArea(I18n.tr("misc.maxLogFolderSize")) {
        isEditable = false
    }.bind()
    jTextField(vm.maxLogFolderSize.value) {
        toolTipText = I18n.tr("misc.maxLogFolderSize.tooltip")
        keyListener()
            .filterIsInstance<KeyListenerEvent.Released>()
            .map {
                text?.trim()
            }.onEach {
                if (!it.isNullOrBlank() && regex.matches(it.trim())) {
                    vm.maxLogFolderSize.value = it.trim()
                }
            }.flowOn(Dispatchers.Default)
            .launchIn(scope)
        columns = 10
    }.bind(CC().grow().spanX().wrap())
}
