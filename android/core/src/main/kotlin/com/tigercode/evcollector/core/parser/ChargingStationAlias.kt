package com.tigercode.evcollector.core.parser

import com.tigercode.evcollector.core.model.CityDistricts

/** Spelling variants only: never use these keys to merge POIs or change a saved address. */
object ChargingStationAlias {
    private val wrapper = Regex("""^([^()（）]+)[(（]([^()（）]+)[)）]$""")
    private val truncated = Regex("""…|⋯|[.．]{3}""")
    private val noise = Regex("""[\s·•\-—_]+""")
    private val suffixes = listOf("快充站", "充电站", "超充站", "充电桩")
    private val generic = setOf("充电", "汽车", "超级", "新能源", "重卡", "重卡专用", "重卡快充", "重卡超充")
    private fun plain(value: String) = noise.replace(value, "").lowercase()
    private fun operator(head: String) = StationNameNormalizer.normalize(head).removeSuffix("充电站")

    /** Keep the operator and complete site, including 重卡, direction, phase, power and number. */
    fun sameSite(left: String, right: String): Boolean {
        val names = listOf(left.trim(), right.trim())
        if (names.any { truncated.containsMatchIn(it) }) return false
        val wrapped = names.firstNotNullOfOrNull { wrapper.matchEntire(it) }
        val brand = wrapped?.let { operator(it.groupValues[1]) }.orEmpty()
        if (wrapped != null && (brand.length < 2 || brand in generic)) return false
        fun key(name: String): String? {
            val parts = wrapper.matchEntire(name)
            val site = if (parts != null) {
                if (operator(parts.groupValues[1]) != brand) return null
                plain(parts.groupValues[2]).removePrefix(brand)
            } else {
                if (name.any { it in "()（）" }) return null
                val flat = plain(name)
                if (!flat.startsWith(brand)) return null
                flat.removePrefix(brand)
            }
            val full = if (site.endsWith("快速充电站")) site.removeSuffix("快速充电站") + "快充站" else site
            val suffix = suffixes.firstOrNull(full::endsWith) ?: return null
            val stem = full.removeSuffix(suffix)
            if (stem.length < (if (brand.isEmpty()) 8 else 4) || stem in generic ||
                stem.removeSuffix("重卡") in generic) return null
            return full
        }
        val first = key(names.first()) ?: return false
        return first == key(names.last())
    }

    private val cities = CityDistricts.cityDistricts.keys.map { "${it}市" }
    private val districts = CityDistricts.cityDistricts.values.flatten().toSet()
    private val distance = Regex("""^(?:距[您你]?)?[\d.]+(?:km|公里|米|m)""")
    private val province = Regex("""^\p{IsHan}{2,6}?(?:省|自治区)""")
    private data class Address(val city: String, val district: String, val street: String)

    private fun parse(value: String): Address {
        val local = value.removePrefix("河南省")
        val city = cities.firstOrNull(local::startsWith).orEmpty()
        val rest = local.removePrefix(city)
        val district = districts.firstOrNull(rest::startsWith).orEmpty()
        return Address(city, district, rest.removePrefix(district))
    }

    // High-frequency tasks sometimes have only city + district. Never persist this search hint.
    fun matchAddress(address: String, city: String, district: String): String {
        val raw = plain(address)
        val parsed = parse(raw)
        val cityName = plain(city).removePrefix("河南省").let { if (it in CityDistricts.cityDistricts) "${it}市" else it }
        val county = plain(district)
        val prefix = if (raw.startsWith("河南省")) "河南省" else ""
        return prefix + parsed.city.ifEmpty { cityName } + parsed.district.ifEmpty { county } + parsed.street
    }

    /** Only the current row can prove the location. A verified row permits missing detail text, not a conflict. */
    fun matchesAddress(expected: String, actual: String, verifiedRow: Boolean = false): Boolean {
        val target = parse(plain(expected))
        if (target.district.isBlank() && target.street.length < 3) return false
        var confirmed = verifiedRow
        for (line in actual.lineSequence()) {
            // Detail nodes can prefix the actual address with opening hours and driving distance.
            val text = plain(line).replaceFirst(distance, "")
            val value = if ("河南省" in text) text.substringAfter("河南省") else text
            if (province.containsMatchIn(value)) return false
            val row = parse(value)
            if (target.city.isNotEmpty() && row.city.isNotEmpty() && row.city != target.city) return false
            if (target.district.isNotEmpty() && row.district.isNotEmpty() && row.district != target.district) return false
            if (target.street.length >= 3) {
                if (target.street in row.street || (row.street.length >= 4 && row.street in target.street)) {
                    confirmed = true
                } else if (row.street.length >= 3 && (row.district.isNotEmpty() || row.city.isNotEmpty())) {
                    return false
                }
            } else if (target.district.isNotEmpty() && row.district == target.district) {
                confirmed = true
            }
        }
        return confirmed
    }
}
