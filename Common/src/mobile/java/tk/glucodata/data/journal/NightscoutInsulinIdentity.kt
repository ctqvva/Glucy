package tk.glucodata.data.journal

import org.json.JSONObject

/**
 * Nightscout v3 locks eventType, so changing a dose between a correction bolus,
 * a meal bolus, and a basal note creates a new document. The dated part is the
 * follower's identity for the dose. The suffix orders replacements even when a
 * refused delete leaves an old copy visible.
 */
internal data class NightscoutInsulinIdentity(
    val baseId: String,
    val form: Form,
    val revision: Long
) {
    enum class Form(val suffix: String, val eventType: String) {
        CORRECTION("bolus", "Correction Bolus"),
        MEAL("meal", "Meal Bolus"),
        BASAL("basal", "Note");

        companion object {
            fun fromSuffix(suffix: String): Form? = when (suffix) {
                "", "bolus" -> CORRECTION
                "meal" -> MEAL
                "basal" -> BASAL
                else -> null
            }

            fun fromEventType(eventType: String): Form? =
                entries.firstOrNull { it.eventType == eventType }
        }
    }

    val basalNote: Boolean get() = form == Form.BASAL

    companion object {
        private val pattern = Regex("(jng-j-[0-9a-f]+-[0-9a-f]+)(?:-(basal|bolus|meal)(?:-([0-9a-f]+))?)?")

        fun parse(identifier: String?): NightscoutInsulinIdentity? {
            val match = identifier?.let(pattern::matchEntire) ?: return null
            val (baseId, formSuffix, version) = match.destructured
            val form = Form.fromSuffix(formSuffix) ?: return null
            val revision = if (version.isNotEmpty()) {
                version.toLongOrNull(radix = 16)?.takeIf { it in 2 until Long.MAX_VALUE } ?: return null
            } else if (formSuffix.isEmpty()) {
                0L
            } else {
                1L
            }
            return NightscoutInsulinIdentity(baseId, form, revision)
        }

        fun fromTreatment(treatment: JSONObject): NightscoutInsulinIdentity? {
            val id = treatment.optString("identifier").takeUnless { it.isBlank() || it == "null" }
                ?: treatment.optString("_id")
            val identity = parse(id) ?: return null
            if (!treatment.optBoolean("isValid", true)) return identity
            if (treatment.optString("app") != "JugglucoNG" ||
                treatment.optString("type") != JournalEntryType.INSULIN.storageValue
            ) return null
            return identity.takeIf { treatment.optString("eventType") == identity.form.eventType }
        }

        fun forUpload(baseId: String, previousId: String?, form: Form): String {
            val previous = parse(previousId)
            if (previous == null || previous.baseId != baseId) {
                return when (form) {
                    Form.CORRECTION -> baseId
                    Form.MEAL -> "$baseId-meal"
                    Form.BASAL -> "$baseId-basal"
                }
            }
            if (previous.form == form) return checkNotNull(previousId)
            val revision = maxOf(previous.revision + 1, 2L)
            return "$baseId-${form.suffix}-${revision.toString(16)}"
        }

        fun forUpload(baseId: String, previousId: String?, basalNote: Boolean): String =
            forUpload(baseId, previousId, if (basalNote) Form.BASAL else Form.CORRECTION)
    }
}
