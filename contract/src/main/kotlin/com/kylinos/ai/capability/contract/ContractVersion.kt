package com.kylinos.ai.capability.contract

/** major.minor of a capability or a file format. Within a major version only optional additions are allowed. */
data class ContractVersion(val major: Int, val minor: Int) : Comparable<ContractVersion> {
    /** True when a provider of this version can serve a request for [requested]. */
    fun serves(requested: ContractVersion): Boolean = major == requested.major && minor >= requested.minor

    override fun compareTo(other: ContractVersion): Int = compareValuesBy(this, other, { it.major }, { it.minor })

    override fun toString(): String = "$major.$minor"

    companion object {
        val DESCRIPTOR = ContractVersion(1, 0)

        private val PATTERN = Regex("""(0|[1-9]\d{0,5})(?:\.(0|[1-9]\d{0,5}))?""")

        fun parse(text: String): ContractVersion? {
            val match = PATTERN.matchEntire(text) ?: return null
            return ContractVersion(match.groupValues[1].toInt(), match.groupValues[2].ifEmpty { "0" }.toInt())
        }
    }
}
