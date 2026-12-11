package io.customer.scenariotests

/**
 * Breaks one output per run on purpose, in the captured stream, to show the harness's grader catches it.
 * `REPLAY_MUTATION`:
 * - `drop`, `duplicate`, `swap`: the run's first `segment.track` is removed, repeated, or moved after
 *   the next output.
 * - `wrong_user`: the first output of any kind carrying a non-empty `user` carries `mallory` instead.
 * - `missing_field`: the first output carrying any `p.*` field or `path` loses all of them.
 * - `wrong_delivery`: the first output carrying `p.deliveryId` names delivery `d9` instead.
 */
internal class OutputMutation(private val kind: String) {
    init {
        require(kind in KINDS) { "unknown REPLAY_MUTATION '$kind'" }
    }

    fun apply(emitted: List<Emitted>): List<Emitted> {
        val target = emitted.indexOfFirst { it.isOutput && targets(it) }
        if (target < 0) return emitted
        val records = emitted.toMutableList()
        val output = records[target]
        when (kind) {
            "drop" -> records.removeAt(target)
            "duplicate" -> records.add(target + 1, output)
            "wrong_user" -> records[target] = output.copy(fields = output.fields + ("user" to "mallory"))
            "swap" -> {
                val next = (target + 1 until records.size).firstOrNull { records[it].isOutput } ?: records.lastIndex
                records.removeAt(target)
                records.add(next, output)
            }
            "missing_field" -> records[target] = output.copy(fields = output.fields.filterKeys { !isPayloadField(it) })
            "wrong_delivery" -> records[target] = output.copy(fields = output.fields + (DELIVERY_ID to "d9"))
        }
        return records.mapIndexed { index, record -> record.copy(index = index) }
    }

    private fun targets(output: Emitted): Boolean = when (kind) {
        "missing_field" -> output.fields.keys.any(::isPayloadField)
        "wrong_delivery" -> DELIVERY_ID in output.fields
        "wrong_user" -> !output.fields["user"].isNullOrEmpty()
        else -> output.ev == "segment.track"
    }

    private fun isPayloadField(field: String) = field.startsWith(ScenarioVocabulary.PROPERTY_PREFIX) || field == "path"

    companion object {
        val KINDS = setOf("drop", "duplicate", "wrong_user", "swap", "missing_field", "wrong_delivery")

        private const val DELIVERY_ID = "p.deliveryId"

        fun fromEnvironment(): OutputMutation? = System.getenv("REPLAY_MUTATION")?.takeIf { it.isNotBlank() }?.let(::OutputMutation)
    }
}
