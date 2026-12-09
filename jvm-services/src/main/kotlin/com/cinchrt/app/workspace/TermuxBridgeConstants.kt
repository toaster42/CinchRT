package com.cinchrt.app.workspace

/**
 * Pure JVM constants shared by Android Termux bridge UI/ViewModel layers without pulling in
 * Android `Context` or `Intent` dependencies.
 */
object TermuxBridgeConstants {
    const val ALLOW_EXTERNAL_APPS_SETUP_COMMAND =
        "mkdir -p ~/.termux && echo \"allow-external-apps=true\" >> ~/.termux/termux.properties && termux-reload-settings"
    const val PERMISSION_RUN_COMMAND = "com.termux.permission.RUN_COMMAND"
    const val TERMUX_ECHO_EXECUTABLE = "/data/data/com.termux/files/usr/bin/echo"
    const val VERIFY_PROBE_ARG = "cinchrt-ready"
    const val TERMUX_HOME_DIR = "/data/data/com.termux/files/home"
    const val VERIFY_TIMEOUT_MS = 10_000L
    const val TERMUX_ERR_EXTERNAL_APPS_DISABLED = 2
}
