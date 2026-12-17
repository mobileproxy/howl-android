package io.nekohasekai.sfa.bg

internal enum class SelectedExit { Unknown, Missing, Unsupported, Checkable }

/** A null delay denotes a member that must never be selected by the watchdog. */
internal data class WatchdogGroup(val selected: String?, val members: Map<String, Int?>) {
    val nodes: List<Pair<String, Int>> = members.mapNotNull { (tag, delay) -> delay?.let { tag to it } }
}

internal data class WatchdogGroups(
    val selectorTag: String?,
    val autoTag: String?,
    val selector: WatchdogGroup?,
    val auto: WatchdogGroup?,
) {
    val selection = selector?.selected
    val node = if (selection != null && selection == autoTag) auto?.selected else selection
    val exit = when {
        selector == null -> SelectedExit.Unknown
        selection == null || selection !in selector.members -> SelectedExit.Missing
        selection == autoTag -> when {
            auto == null || node == null || node !in auto.members -> SelectedExit.Missing
            auto.members[node] == null -> SelectedExit.Unsupported
            else -> SelectedExit.Checkable
        }
        selector.members[selection] == null -> SelectedExit.Unsupported
        else -> SelectedExit.Checkable
    }

    fun canSearchMissingExit(coreReady: Boolean?, captive: Boolean, eligibleTags: Set<String>): Boolean =
        coreReady == true && !captive && exit == SelectedExit.Missing &&
            selector?.nodes.orEmpty().any { (tag, _) -> tag != selection && tag in eligibleTags }
}
