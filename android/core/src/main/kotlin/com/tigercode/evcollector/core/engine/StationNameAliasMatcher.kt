package com.tigercode.evcollector.core.engine

import com.tigercode.evcollector.core.parser.StationNameNormalizer

/** Address-backed aliases for renamed POIs; never used for station identity or deduplication. */
internal object StationNameAliasMatcher {
    private data class Area(val name: String, val suffix: String)
    private val areaPrefix = Regex("""^([\p{IsHan}]{1,8}?)(省|市|县|区)""")
    private val stationSuffix = Regex("""充(?:换)?电站$""")

    fun matches(target: String, candidate: String, expectedAddress: String, candidateText: String): Boolean {
        val expectedAreas = areas(expectedAddress)
        // Retain the county/district as an anchor. Names alone cannot justify
        // removing arbitrary place names or distinguishing same-brand sites.
        if (expectedAreas.lastOrNull()?.suffix !in setOf("县", "区")) return false
        if (candidateText.lineSequence().any { line -> conflicts(expectedAreas, areas(line)) }) return false
        val targetParts = stationParts(target) ?: return false
        val candidateParts = stationParts(candidate) ?: return false
        if (targetParts.first != candidateParts.first) return false
        val prefixes = addressPrefixes(expectedAreas)
        val targetSite = localSite(targetParts.second, prefixes) ?: return false
        val candidateSite = localSite(candidateParts.second, prefixes) ?: return false
        return targetSite == candidateSite
    }

    private fun stationParts(label: String): Pair<String, String>? {
        if (label.contains("…") || label.contains("...")) return null
        val opening = label.indexOfFirst { it == '(' || it == '（' }
        if (opening < 0 || !(label.endsWith(")") || label.endsWith("）"))) return null
        val outer = StationNameNormalizer.normalize(label.substring(0, opening))
        if (!outer.endsWith("充电站")) return null
        val brand = outer.removeSuffix("充电站")
        if (brand.length < 2) return null
        val site = StationNameNormalizer.normalize(label.substring(opening + 1)).removePrefix(brand)
        return brand to site
    }

    private fun localSite(site: String, prefixes: Set<String>): String? {
        val prefix = prefixes.filter { site.startsWith(it) }.maxByOrNull { it.length } ?: return null
        val local = site.removePrefix(prefix)
        if (!stationSuffix.containsMatchIn(local)) return null
        // Keep the entire township/site/road/number, including 重卡 and 铁塔.
        // A generic category or a short shared fragment is insufficient.
        val specific = stationSuffix.replace(local, "")
        return specific.takeIf { it.length >= 6 }
    }

    private fun areas(address: String): List<Area> {
        var rest = address.trim()
        return buildList {
            repeat(3) {
                val match = areaPrefix.find(rest) ?: return@buildList
                add(Area(match.groupValues[1], match.groupValues[2]))
                rest = rest.substring(match.value.length)
            }
        }
    }

    private fun addressPrefixes(areas: List<Area>): Set<String> {
        var prefixes = setOf("")
        for ((index, area) in areas.withIndex()) {
            val forms = listOf(area.name, area.name + area.suffix)
            val expanded = prefixes.flatMap { prefix -> forms.map { prefix + it } }.toSet()
            prefixes = if (index == areas.lastIndex) expanded else prefixes + expanded
        }
        return prefixes
    }

    private fun conflicts(expected: List<Area>, actual: List<Area>): Boolean =
        actual.any { area ->
            val comparable = expected.filter { it.suffix == area.suffix }
            comparable.isNotEmpty() && comparable.none { it.name == area.name }
        }
}
