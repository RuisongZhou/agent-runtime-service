package com.kylinos.ai.capability.contract

/** major.minor. Within a major version only optional additions are allowed. */
data class ContractVersion(val major: Int, val minor: Int) : Comparable<ContractVersion> {
    /** True when a provider of this version can serve a request for [requested]. */
    fun serves(requested: ContractVersion): Boolean = major == requested.major && minor >= requested.minor

    override fun compareTo(other: ContractVersion): Int = compareValuesBy(this, other, { it.major }, { it.minor })

    override fun toString(): String = "$major.$minor"

    companion object {
        /** Version of ICapabilityService and its parcelables. */
        val SPI = ContractVersion(2, 0)
        val DESCRIPTOR = ContractVersion(1, 0)

        /** Major versions of the client protocol this contract understands. */
        const val PROTOCOL = "1"

        private val PATTERN = Regex("""(0|[1-9]\d{0,5})(?:\.(0|[1-9]\d{0,5}))?""")

        fun parse(text: String): ContractVersion? {
            val match = PATTERN.matchEntire(text) ?: return null
            return ContractVersion(match.groupValues[1].toInt(), match.groupValues[2].ifEmpty { "0" }.toInt())
        }

        /** The SPI version both sides can use, or null when the majors differ. */
        fun negotiateSpi(offered: ContractVersion): ContractVersion? =
            if (offered.major == SPI.major) minOf(offered, SPI) else null
    }
}
