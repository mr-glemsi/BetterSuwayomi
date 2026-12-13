package suwayomi.tachidesk.launcher

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import com.github.weisj.darklaf.LafManager
import com.github.weisj.darklaf.theme.spec.AccentColorRule
import com.github.weisj.darklaf.theme.spec.ColorToneRule
import com.github.weisj.darklaf.theme.spec.PreferredThemeStyle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import net.miginfocom.layout.CC
import net.miginfocom.layout.LC
import net.miginfocom.swing.MigLayout
import suwayomi.tachidesk.launcher.ui.Auth
import suwayomi.tachidesk.launcher.ui.Backup
import suwayomi.tachidesk.launcher.ui.Cloudflare
import suwayomi.tachidesk.launcher.ui.Conversions
import suwayomi.tachidesk.launcher.ui.Database
import suwayomi.tachidesk.launcher.ui.Downloader
import suwayomi.tachidesk.launcher.ui.Extension
import suwayomi.tachidesk.launcher.ui.LocalSource
import suwayomi.tachidesk.launcher.ui.Misc
import suwayomi.tachidesk.launcher.ui.Requests
import suwayomi.tachidesk.launcher.ui.RootDir
import suwayomi.tachidesk.launcher.ui.ServerIpAndPortBindings
import suwayomi.tachidesk.launcher.ui.Socks5
import suwayomi.tachidesk.launcher.ui.Updater
import suwayomi.tachidesk.launcher.ui.WebUI
import suwayomi.tachidesk.launcher.ui.Webview
import java.awt.Color
import java.awt.ComponentOrientation
import java.awt.Container
import java.awt.Dimension
import java.awt.Image
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.util.Locale
import javax.imageio.ImageIO
import javax.swing.JFrame
import javax.swing.JOptionPane
import javax.swing.JTabbedPane
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

private val rtlLocales = setOf("ar", "fa", "he")

suspend fun main(args: Array<String>) {
    Thread.setDefaultUncaughtExceptionHandler { _, e ->
        e.printStackTrace()
        val option =
            JOptionPane.showOptionDialog(
                null,
                e.message ?: I18n.tr("error.unknown"),
                I18n.tr("error.title"),
                JOptionPane.YES_NO_CANCEL_OPTION,
                JOptionPane.ERROR_MESSAGE,
                null,
                arrayOf(
                    I18n.tr("error.copy"),
                    I18n.tr("error.reset"),
                    I18n.tr("error.close"),
                ),
                1,
            )
        when (option) {
            0 -> {
                val error = StringSelection(e.message + ":\n" + e.stackTraceToString())
                Toolkit.getDefaultToolkit().systemClipboard.setContents(error, error)
            }

            1 -> {
                LauncherViewModel.reset()
            }
        }
        exitProcess(100)
    }

    val scope = MainScope()
    val vm = LauncherViewModel()
    I18n.init(vm.language.value)

    if (args.contains("--launch")) {
        vm.launch(forceElectron = args.contains("--electron"))
        delay(Long.MAX_VALUE)
        return
    }

    withContext(Dispatchers.Swing.immediate) {
        setupTheme()

        lateinit var frame: JFrame
        lateinit var rebuild: (Int) -> Unit

        rebuild = { selectedTab ->
            frame.title = I18n.tr("app.title")
            val isRtl = I18n.currentLocaleCode in rtlLocales
            val orientation =
                if (isRtl) ComponentOrientation.RIGHT_TO_LEFT else ComponentOrientation.LEFT_TO_RIGHT
            frame.contentPane = buildContentPane(vm, scope, selectedTab, rebuild)
            frame.contentPane.applyComponentOrientation(orientation)
            frame.revalidate()
            frame.repaint()
        }

        frame =
            jframe(I18n.tr("app.title"), isVisible = false) {
                size = Dimension(430, 660)
                setLocationRelativeTo(null)
                defaultCloseOperation = JFrame.EXIT_ON_CLOSE
                iconImages =
                    listOfNotNull(
                        loadIcon("/icon/icon-32.png"),
                        loadIcon("/icon/icon-64.png"),
                        loadIcon("/icon/icon-128.png"),
                    )
                val isRtl = I18n.currentLocaleCode in rtlLocales
                val orientation =
                    if (isRtl) ComponentOrientation.RIGHT_TO_LEFT else ComponentOrientation.LEFT_TO_RIGHT
                contentPane = buildContentPane(vm, scope, 0, rebuild)
                contentPane.applyComponentOrientation(orientation)
            }
        frame.isVisible = true
    }
}

private fun buildContentPane(
    vm: LauncherViewModel,
    scope: CoroutineScope,
    selectedTab: Int,
    onLanguageChanged: (Int) -> Unit,
): Container =
    jpanel(MigLayout(LC().fill())) {
        lateinit var tabs: JTabbedPane
        tabs =
            jTabbedPane {
                addTab(I18n.tr("tab.extension"), Extension(vm, scope))
                addTab(I18n.tr("tab.serverBindings"), ServerIpAndPortBindings(vm, scope))
                addTab(I18n.tr("tab.socksProxy"), Socks5(vm, scope))
                addTab(I18n.tr("tab.auth"), Auth(vm, scope))
                addTab(I18n.tr("tab.webUI"), WebUI(vm, scope))
                addTab(I18n.tr("tab.updater"), Updater(vm, scope))
                addTab(I18n.tr("tab.downloader"), Downloader(vm, scope))
                addTab(I18n.tr("tab.conversions"), Conversions(vm, scope))
                addTab(
                    I18n.tr("tab.misc"),
                    Misc(vm, scope) { code ->
                        I18n.setLocale(code)
                        Locale.setDefault(Locale.forLanguageTag(I18n.currentLocaleCode))
                        SwingUtilities.invokeLater {
                            onLanguageChanged(tabs.selectedIndex)
                        }
                    },
                )
                addTab(I18n.tr("tab.backup"), Backup(vm, scope))
                addTab(I18n.tr("tab.localSource"), LocalSource(vm, scope))
                addTab(I18n.tr("tab.requests"), Requests(vm, scope))
                addTab(I18n.tr("tab.cloudflare"), Cloudflare(vm, scope))
                addTab(I18n.tr("tab.database"), Database(vm, scope))
                addTab(I18n.tr("tab.webview"), Webview(vm, scope))
                addTab(I18n.tr("tab.rootDir"), RootDir(vm, scope))
                if (selectedTab in 0 until tabCount) {
                    selectedIndex = selectedTab
                }
            }.bind(CC().grow())

        jpanel {
            jbutton(I18n.tr("button.launch")) {
                actions()
                    .onEach {
                        vm.launch()
                    }.flowOn(Dispatchers.Default)
                    .launchIn(scope)
            }.bind()
            if (vm.hasElectron()) {
                jbutton(I18n.tr("button.electron")) {
                    actions()
                        .onEach {
                            vm.launch(forceElectron = true)
                        }.flowOn(Dispatchers.Default)
                        .launchIn(scope)
                }.bind()
            }
        }.bind("south")
    }

private fun loadIcon(path: String): Image? = LauncherViewModel::class.java.getResource(path)?.let { ImageIO.read(it) }

fun setupTheme() {
    try {
        val emberAccent = AccentColorRule.fromColor(Color(0xFF, 0x7A, 0x1A), Color(0xCC, 0x5E, 0x10))
        val base = LafManager.getPreferredThemeStyle()
        val style = PreferredThemeStyle(base.contrastRule, ColorToneRule.DARK, emberAccent, base.fontSizeRule)
        LafManager.install(LafManager.themeForPreferredStyle(style))
    } catch (e: Exception) {
        e.printStackTrace()
    }
}
