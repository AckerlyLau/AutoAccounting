package net.ankio.auto.service

/** Same-channel reposts use the source identity. Only one peer may consume a cross-channel match. */
class IntakeDedup(
    private val noticeTtlMs: Long = 10 * 60_000L,
    private val smsTtlMs: Long = 2 * 60_000L,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    internal class Ticket(val at: Long, val ttl: Long, val body: String?, val broadcast: Boolean) {
        var paired = false
    }

    private val seen = linkedMapOf<String, Ticket>()

    internal fun sms(body: String, sender: String, sim: Int, timestamp: Long) =
        reserve("sms|$sender|$sim|$timestamp|${smsKey(body)}", body, true,
            if (timestamp > 0) smsTtlMs else minOf(smsTtlMs, CROSS_MS))

    internal fun notice(pkg: String, id: String?, at: Long, title: String, text: String, sms: Boolean) =
        reserve(noticeKey(pkg, id, at, title, text), text.takeIf { sms }, false, noticeTtlMs)

    fun firstNotice(pkg: String, sbnKey: String?, whenMs: Long, title: String, text: String) =
        notice(pkg, sbnKey, whenMs, title, text, false) != null

    fun firstSms(body: String) = sms(body, "", -1, 0L) != null

    @Synchronized
    private fun reserve(source: String, text: String?, broadcast: Boolean, ttl: Long): Ticket? {
        val now = clock()
        seen.entries.removeAll { (_, v) -> now - v.at !in 0 until v.ttl }
        val key = digest(source)
        if (seen.containsKey(key)) return null
        val body = text?.let { digest(smsKey(it)) }
        val match = if (body == null) null else seen.values.firstOrNull {
            !it.paired && it.body == body && it.broadcast != broadcast && now - it.at < CROSS_MS
        }
        if (seen.size >= 1024) seen.remove(seen.keys.first())
        if (match != null) {
            match.paired = true
            seen[key] = match
            return null
        }
        return Ticket(now, ttl, body, broadcast).also { seen[key] = it }
    }

    @Synchronized
    internal fun release(ticket: Ticket) {
        seen.entries.removeAll { it.value === ticket }
    }

    companion object {
        private const val CROSS_MS = 5_000L
        val shared = IntakeDedup()

        private fun digest(s: String) = java.util.Base64.getEncoder().encodeToString(
            java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray()))
        internal fun noticeKey(pkg: String, sbnKey: String?, whenMs: Long, title: String, text: String) =
            "n|$pkg|${sbnKey.orEmpty()}|$whenMs|$title|$text"
        internal fun smsKey(body: String) = "s|" + body.replace(Regex("\\s+"), "")
    }
}
