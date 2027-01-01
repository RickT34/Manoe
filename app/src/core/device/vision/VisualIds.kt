package io.manoe.agent.core.device.vision

/** Shared by crops of one immutable frame. Never recycle an ID for a different region. */
internal class VisualIds {
    private val regions = linkedMapOf<String, Box>()
    private var next = 1

    fun assign(proposals: List<Proposal>): List<Proposal> {
        val used = mutableSetOf<String>()
        val first = regions.isEmpty()
        return proposals.map { proposal ->
            if (proposal.kind != "V") return@map proposal
            val box = proposal.nativeBox
            val match = if (first) null else regions.entries
                .filter { (id, other) ->
                    val overlap = box.intersect(other).area
                    id !in used && overlap * 10 >= (box.area + other.area - overlap) * 7
                }.maxByOrNull { it.value.intersect(box).area }?.key
            val id = when {
                first -> proposal.id
                match != null -> match
                else -> "V" + next.toString().padStart(2, '0')
            }
            next = maxOf(next, id.drop(1).toInt() + 1)
            used.add(id)
            // Bound memory for sessions that repeatedly crop the same image.
            if (regions.size < 256) regions.putIfAbsent(id, box)
            proposal.copy(id = id)
        }
    }
}
