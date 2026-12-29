package tk.glucodata

import org.json.JSONArray
import org.json.JSONObject

/** An opaque, stable native connection identity, never a mutable host-table index. */
internal data class WearClonePeer(
    val id: String,
    val hybrid: Boolean,
    val enabled: Boolean,
    val pending: Boolean,
    val updatedAtMs: Long,
)

internal interface WearCloneSourceGateway {
    fun list(): String?
    fun add(hybrid: Boolean): String?
    fun qr(id: String): String?
    fun remove(id: String): Boolean
    fun setEnabled(id: String, enabled: Boolean): Boolean
}

/**
 * The native host table is the only persistent owner. Every action is on the
 * exact stable ID selected by the user; native revalidates the ordinary sender
 * role under the host-change lock. QR credentials are requested on demand and
 * deliberately not included in the list or retained in controller state.
 * Call these blocking operations outside the UI thread.
 */
internal class WearCloneSourceController(private val gateway: WearCloneSourceGateway) {
    fun list(): List<WearClonePeer> {
        val json = JSONArray(checkNotNull(gateway.list()) { "Could not read Clone senders" })
        val result = List(json.length()) { index ->
            val row = json.getJSONObject(index)
            WearClonePeer(
                checkedId(row.getString("id")),
                row.getBoolean("hybrid"),
                row.getBoolean("enabled"),
                row.getBoolean("pending"),
                row.getLong("updatedAtMs").coerceAtLeast(0L),
            )
        }
        check(result.distinctBy { it.id }.size == result.size) { "Duplicate Clone sender identity" }
        return result
    }

    fun add(hybrid: Boolean): String =
        checkedId(checkNotNull(gateway.add(hybrid)) { "Could not create Clone sender" })

    fun qr(id: String): String {
        val raw = checkNotNull(gateway.qr(checkedId(id))) { "Clone sender unavailable" }
        // Do not display a partial or unauthenticated pairing code on a wearable.
        check(raw.endsWith(QR_SUFFIX)) { "Invalid Clone pairing code" }
        val payload = JSONObject(raw.removeSuffix(QR_SUFFIX))
        check(payload.opt("receive") == true &&
            (payload.opt("pass") as? String)?.isNotBlank() == true &&
            payload.optString("label") == id &&
            listOf("nums", "scans", "stream").none { payload.optBoolean(it) }) {
            "Invalid Clone receiver credentials"
        }
        return raw
    }

    fun remove(id: String): Boolean = gateway.remove(checkedId(id))
    fun setEnabled(id: String, enabled: Boolean): Boolean = gateway.setEnabled(checkedId(id), enabled)

    private fun checkedId(id: String): String {
        require(ID.matches(id)) { "Invalid Clone sender identity" }
        return id
    }

    private companion object {
        val ID = Regex("WCS-[0-9a-f]{11}")
        const val QR_SUFFIX = " MirrorJuggluco"
    }
}

internal object WearCloneSource {
    val controller = WearCloneSourceController(object : WearCloneSourceGateway {
        private fun checkWear() = check(Applic.isWearable) { "Wear sender setup is watch-local" }
        override fun list(): String? { checkWear(); return Natives.wearCloneSourceList() }
        override fun add(hybrid: Boolean): String? { checkWear(); return Natives.wearCloneSourceAdd(hybrid) }
        override fun qr(id: String): String? { checkWear(); return Natives.wearCloneSourceQr(id) }
        override fun remove(id: String): Boolean { checkWear(); return Natives.wearCloneSourceRemove(id) }
        override fun setEnabled(id: String, enabled: Boolean): Boolean {
            checkWear()
            return Natives.wearCloneSourceSetEnabled(id, enabled)
        }
    })
}
