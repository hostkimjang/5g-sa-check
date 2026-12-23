package kr.sacheck.android

/** Current primary registration only. Do not persist, log or pass these values in an Intent. */
@ConsistentCopyVisibility
data class CellReference private constructor(
    val rat: Rat, val mcc: String, val mnc: String, val id: Long, val tac: Int?, val pci: Int?
) {
    val plmn get() = "$mcc-$mnc"
    val idLabel get() = if (rat == Rat.LTE) "ECI $id" else "NCI $id"
    val enb get() = if (rat == Rat.LTE) id shr 8 else null
    val sector get() = if (rat == Rat.LTE) id and 255 else null

    // Domestic assets contain only two-digit MNCs. Never collapse a different PLMN into one.
    internal val domesticKey: Long? get() = if (mcc == "450" && mnc.length == 2)
        ((mnc.toLong() + if (rat == Rat.NR) 1000 else 0) shl 36) or id else null

    override fun toString() = "CellReference($rat)"

    companion object {
        fun from(rat: Rat, mcc: String?, mnc: String?, id: Long, tac: Int, pci: Int): CellReference? {
            if (mcc == null || mcc.length != 3 || mnc == null || mnc.length !in 2..3 ||
                !(mcc + mnc).all { it in '0'..'9' } || mcc == "000") return null
            val nr = rat == Rat.NR
            if ((!nr && rat != Rat.LTE) || id !in 0L..(if (nr) 68_719_476_735L else 268_435_455L)) return null
            return CellReference(rat, mcc, mnc, id, tac.takeIf { it in 0..(if (nr) 16_777_215 else 65_535) },
                pci.takeIf { it in 0..(if (nr) 1007 else 503) })
        }
    }
}
