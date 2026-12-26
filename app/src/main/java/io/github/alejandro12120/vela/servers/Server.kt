package io.github.alejandro12120.vela.servers

enum class ServerAuth { KEY, PASSWORD }

data class Server(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val user: String,
    val keyId: String,
    val auth: ServerAuth = ServerAuth.KEY,
    val initialRemotePath: String = "",
) {
    val displayName: String get() = name.ifBlank { host }
    val address: String get() = "${if (':' in host) "[$host]" else host}:$port"
    val usesPassword: Boolean get() = auth == ServerAuth.PASSWORD
}

fun validHost(host: String): Boolean = host.isNotEmpty() && host.all {
    it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in ".-:_"
}

fun parsePort(port: String): Int? = port.takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }
    ?.toIntOrNull()?.takeIf { it in 1..65535 }

fun validInitialRemotePath(path: String): Boolean {
    val trimmed = path.trim()
    if (trimmed.isEmpty()) return true
    if (trimmed.any { it == '\n' || it == '\r' || it == '\u0000' }) return false
    return trimmed.split('/').none { it == ".." }
}

private fun normalizeAbsolutePath(path: String): String {
    val segments = path.split('/').filter { it.isNotEmpty() && it != "." }
    return if (segments.isEmpty()) "/" else "/${segments.joinToString("/")}"
}

fun resolveInitialRemotePath(home: String, configured: String): String {
    val cleanHome = normalizeAbsolutePath(home)
    val trimmed = configured.trim()
    if (trimmed.isEmpty() || !validInitialRemotePath(trimmed)) return cleanHome
    return when {
        trimmed == "~" -> cleanHome
        trimmed.startsWith("~/") -> normalizeAbsolutePath("$cleanHome/${trimmed.removePrefix("~/")}")
        trimmed.startsWith("/") -> normalizeAbsolutePath(trimmed)
        else -> normalizeAbsolutePath("$cleanHome/$trimmed")
    }
}

data class Breadcrumb(val label: String, val path: String)

/** Remote paths use POSIX separators, independently of the Android device locale. */
fun breadcrumbs(path: String): List<Breadcrumb> = buildList {
    add(Breadcrumb("/", "/"))
    var parent = ""
    for (segment in path.split('/').filter { it.isNotEmpty() }) {
        parent += "/$segment"
        add(Breadcrumb(segment, parent))
    }
}

fun childPath(parent: String, name: String): String = "${parent.trimEnd('/')}/$name"

fun parentPath(path: String): String = breadcrumbs(path).dropLast(1).lastOrNull()?.path ?: "/"
