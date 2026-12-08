package com.cinchrt.desktop.execution

import java.io.File

/**
 * OS-aware defaults for Desktop native command execution, Git workflows, and workspaces root.
 */
object DesktopExecutionDefaults {

    fun isWindows(osName: String = System.getProperty("os.name", "")): Boolean =
        osName.startsWith("Windows", ignoreCase = true)

    fun defaultShellExecutable(osName: String = System.getProperty("os.name", "")): String =
        if (isWindows(osName)) "cmd.exe" else "/bin/sh"

    fun defaultGitExecutable(osName: String = System.getProperty("os.name", "")): String =
        if (isWindows(osName)) "git.exe" else "git"

    /**
     * Returns `<appConfigDir>/workspaces` normalized with forward slashes `'/'` so shared
     * `GitWorkflowService.cloneRepository` splits parent directories cleanly on Windows as well
     * as POSIX platforms.
     */
    fun defaultWorkspacesBaseDir(appConfigDir: File): String =
        File(appConfigDir, "workspaces").absolutePath.replace('\\', '/')

    fun defaultAppConfigDir(
        osName: String = System.getProperty("os.name", ""),
        envProvider: (String) -> String? = System::getenv,
        userHome: String = System.getProperty("user.home", "."),
    ): File {
        val trimmedOs = osName.trim()
        return when {
            trimmedOs.startsWith("Windows", ignoreCase = true) -> {
                val appData = envProvider("APPDATA")?.trim()?.takeIf { it.isNotEmpty() }
                if (appData != null) {
                    File(appData, "CinchRT")
                } else {
                    File(userHome, "AppData/Roaming/CinchRT")
                }
            }
            trimmedOs.startsWith("Mac", ignoreCase = true) -> {
                File(userHome, "Library/Application Support/CinchRT")
            }
            else -> {
                val xdgConfig = envProvider("XDG_CONFIG_HOME")?.trim()?.takeIf { it.isNotEmpty() }
                if (xdgConfig != null) {
                    File(xdgConfig, "cinchrt")
                } else {
                    File(userHome, ".config/cinchrt")
                }
            }
        }
    }
}
