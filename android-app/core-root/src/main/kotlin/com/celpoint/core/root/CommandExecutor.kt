package com.celpoint.core.root

import com.topjohnwu.superuser.Shell

data class ShellResult(
    val exitCode: Int,
    val stdout: List<String> = emptyList(),
    val stderr: List<String> = emptyList()
) {
    val isSuccess: Boolean get() = exitCode == 0
}

interface CommandExecutor {
    fun isRootAvailable(): Boolean
    fun exec(command: String): ShellResult
    fun fileExists(path: String): Boolean
    fun readFile(path: String): String?
    fun writeFile(path: String, value: String): Boolean
}

class LibSuCommandExecutor : CommandExecutor {
    override fun isRootAvailable(): Boolean = runCatching {
        Shell.getShell().isRoot
    }.getOrDefault(false)

    override fun exec(command: String): ShellResult = runCatching {
        val result = Shell.cmd(command).exec()
        ShellResult(
            exitCode = result.code,
            stdout = result.out,
            stderr = result.err
        )
    }.getOrElse { ex ->
        ShellResult(exitCode = -1, stderr = listOf(ex.message ?: "Shell error"))
    }

    override fun fileExists(path: String): Boolean {
        val quoted = shellQuote(path)
        return exec("[ -e $quoted ]").isSuccess
    }

    override fun readFile(path: String): String? {
        val quoted = shellQuote(path)
        val result = exec("cat $quoted")
        return if (result.isSuccess) result.stdout.joinToString("\n").trim() else null
    }

    override fun writeFile(path: String, value: String): Boolean {
        val quotedPath = shellQuote(path)
        val quotedVal = shellQuote(value)
        return exec("printf '%s' $quotedVal > $quotedPath").isSuccess
    }

    private fun shellQuote(raw: String): String = "'" + raw.replace("'", "'\\''") + "'"
}
