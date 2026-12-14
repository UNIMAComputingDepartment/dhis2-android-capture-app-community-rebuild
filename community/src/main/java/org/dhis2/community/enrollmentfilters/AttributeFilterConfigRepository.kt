package org.dhis2.community.enrollmentfilters

import org.dhis2.community.common.readCommunityConfig
import org.dhis2.community.enrollmentfilters.models.AttributeFilterConfig
import org.dhis2.community.enrollmentfilters.models.FilterOption
import org.dhis2.community.enrollmentfilters.models.FilterWidget
import org.dhis2.community.enrollmentfilters.models.FilterableAttribute
import org.hisp.dhis.android.core.D2
import org.hisp.dhis.android.core.arch.repositories.scope.RepositoryScope

/**
 * Resolves, per program, the ordered list of [FilterableAttribute] shown on the enrollment list.
 *
 * Source of truth:
 *  1. If the datastore config ([COMMUNITY_NAMESPACE]/[DATASTORE_KEY]) has an entry for the program,
 *     its `attributes` allow-list (in order) is used, with optional per-attribute `typeOverrides`.
 *  2. Otherwise, the program's attributes flagged `displayInList` (ordered by sort order) are used.
 *
 * The widget for each attribute is derived from its value type ([FilterWidget.forAttribute]) unless
 * an override is present. Attributes whose value type can't be filtered (and have no option set) are
 * dropped.
 */
class AttributeFilterConfigRepository(
    private val d2: D2,
) {
    private val cache = mutableMapOf<String, List<FilterableAttribute>>()

    fun getFilterableAttributes(programUid: String?): List<FilterableAttribute> {
        if (programUid.isNullOrBlank()) return emptyList()
        cache[programUid]?.let { return it }

        val programFilter = readConfig()
            ?.programFilters.orEmpty()
            .firstOrNull { it?.programUid == programUid }

        val allowList =
            programFilter?.attributes.orEmpty()
                .filterNotNull()
                .filter { it.isNotBlank() }
        val overrides = programFilter?.typeOverrides.orEmpty()

        val orderedUids =
            if (allowList.isNotEmpty()) {
                allowList
            } else {
                displayInListAttributeUids(programUid)
            }

        val resolved =
            orderedUids.mapNotNull { uid ->
                resolveAttribute(uid, FilterWidget.fromOverride(overrides[uid]))
            }

        cache[programUid] = resolved
        return resolved
    }

    private fun displayInListAttributeUids(programUid: String): List<String> =
        d2.programModule()
            .programTrackedEntityAttributes()
            .byProgram().eq(programUid)
            .orderBySortOrder(RepositoryScope.OrderByDirection.ASC)
            .blockingGet()
            .filter { it.displayInList() == true }
            .mapNotNull { it.trackedEntityAttribute()?.uid() }

    private fun resolveAttribute(uid: String, override: FilterWidget?): FilterableAttribute? {
        val attribute =
            d2.trackedEntityModule().trackedEntityAttributes().uid(uid).blockingGet()
                ?: return null

        val optionSetUid = attribute.optionSet()?.uid()
        val widget = override ?: FilterWidget.forAttribute(attribute.valueType(), optionSetUid != null)
        if (widget == null) return null

        val options =
            if (widget == FilterWidget.OPTIONS && optionSetUid != null) {
                loadOptions(optionSetUid)
            } else {
                emptyList()
            }
        // An option-set widget with no resolvable options is useless — drop it.
        if (widget == FilterWidget.OPTIONS && options.isEmpty()) return null

        return FilterableAttribute(
            uid = uid,
            label = attribute.displayFormName() ?: attribute.displayName() ?: uid,
            widget = widget,
            valueType = attribute.valueType(),
            optionSetUid = optionSetUid,
            options = options,
        )
    }

    private fun loadOptions(optionSetUid: String): List<FilterOption> =
        d2.optionModule().options()
            .byOptionSetUid().eq(optionSetUid)
            .orderBySortOrder(RepositoryScope.OrderByDirection.ASC)
            .blockingGet()
            .mapNotNull { option ->
                val code = option.code() ?: return@mapNotNull null
                FilterOption(code = code, label = option.displayName() ?: code)
            }

    private fun readConfig(): AttributeFilterConfig =
        d2.readCommunityConfig(DATASTORE_KEY, AttributeFilterConfig())

    companion object {
        const val DATASTORE_KEY = "enrollmentListFilters"
    }
}
