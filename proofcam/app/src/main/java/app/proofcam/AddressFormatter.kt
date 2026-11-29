package app.proofcam

import android.location.Address

/** Turns a geocoder result into a short line such as "12 Đường số 4, Cẩm Thành, Quảng Ngãi". */
object AddressFormatter {

    private val COUNTRY_SUFFIX = Regex(""",\s*(Việt Nam|Viet Nam|Vietnam)\s*$""", RegexOption.IGNORE_CASE)
    private val POSTAL = Regex("""\s+\d{5,6}(?=,|$)""")
    private val PLUS_CODE = Regex("""^[23456789CFGHJMPQRVWX]{4,8}\+[23456789CFGHJMPQRVWX]{2,3}\s*,?\s*""")

    fun format(a: Address): String? {
        val line = a.getAddressLine(0)?.let { clean(it) }
        if (!line.isNullOrBlank() && line.contains(',')) return line

        val street = listOfNotNull(a.subThoroughfare, a.thoroughfare)
            .joinToString(" ").ifBlank { a.featureName }
        val parts = listOf(street, a.subLocality, a.locality, a.subAdminArea, a.adminArea)
            .mapNotNull { it?.trim() }
            .filter { it.isNotEmpty() && !it.contains("Unnamed", true) }
            .distinct()
        return clean(parts.joinToString(", ")).ifBlank { line }
    }

    /** Long administrative words, shortened so the full address fits on two lines. */
    private val ABBREVIATIONS = listOf(
        "Thành phố " to "TP. ",
        "Thị xã " to "TX. ",
        "Thị trấn " to "TT. ",
        "Phường " to "P. ",
        "Quận " to "Q. ",
        "Huyện " to "H. ",
        "Tỉnh " to "",
    )

    fun clean(line: String): String {
        var s = line.replace(PLUS_CODE, "")
            .replace(COUNTRY_SUFFIX, "")
            .replace(POSTAL, "")
        for ((long, short) in ABBREVIATIONS) s = s.replace(long, short)
        return s.trim().trim(',').trim()
    }
}
