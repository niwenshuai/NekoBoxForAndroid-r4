package moe.matsuri.nb4a.utils

internal object LogRedactor {
    private val jsonSecret = Regex(
        """(?i)("(?:pass(?:word|phrase)?|auth(?:_str|_payload|orization)?|(?:access_|refresh_)?token|secret|(?:pre_shared_|private_|udp2raw_)?key|psk|uuid|username)"\s*:\s*)"(?:[^"\\]|\\.)*""""
    )
    private val labeledSecret = Regex(
        """(?i)(\b(?:password|passphrase|authorization|auth_str|token|secret|private_key|udp2raw-key|psk)\s*[=:]\s*)(?:Bearer\s+)?[^;\s]+"""
    )
    private val uri = Regex(
        """(?i)\b(?:https?|hysteria2?|hy2|ssr?|trojan(?:-go)?|tuic|vmess|vless|socks5?|wireguard|naive\+https|mieru|anytls)://[^\s"<>]+"""
    )

    fun sanitize(line: String): String {
        // r3 and older may have stored a complete generated configuration.
        if (line.contains("\"outbounds\"") && line.contains("\"inbounds\"")) {
            return "[Proxy configuration omitted]"
        }
        if (line.contains("\"-----BEGIN ") && line.contains("PRIVATE KEY")) {
            return "[Private key omitted]"
        }
        val withoutJson = jsonSecret.replace(line) { "${it.groupValues[1]}\"<redacted>\"" }
        val withoutLabels = labeledSecret.replace(withoutJson) { "${it.groupValues[1]}<redacted>" }
        return uri.replace(withoutLabels, "<redacted URL>")
    }
}
