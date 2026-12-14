package org.dhis2.community.medicalHistory.repository

import android.os.Build
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.dhis2.commons.bindings.dataElement
import org.dhis2.community.common.readCommunityConfig
import org.dhis2.community.medicalHistory.models.MedicalHistoryConfig
import org.hisp.dhis.android.core.D2
import org.hisp.dhis.android.core.enrollment.EnrollmentStatus
import org.hisp.dhis.android.core.event.Event
import org.hisp.dhis.android.core.event.EventCreateProjection
import org.hisp.dhis.android.core.event.EventStatus
import timber.log.Timber
import java.time.LocalDate
import java.time.ZoneId
import java.util.Calendar
import java.util.Date

class MHRepository(
    private val d2: D2
) {
    private val TAG = MHRepository::class.java.simpleName

    @Suppress("SENSELESS_COMPARISON")
    fun getMedicalHistoryConfigs(): MedicalHistoryConfig {
        val fallback = MedicalHistoryConfig(
            medicalHistoryConfig = emptyList(),
            baseProgram = emptyList(),
        )
        val config = d2.readCommunityConfig("medicalHistory", fallback)
        val basePrograms = (config.baseProgram ?: emptyList()).filterNotNull().filter { baseProgram ->
            val stage = baseProgram.baseProgramStageUid
                ?.takeIf { programStageExists(it) }
                ?.let { d2.programModule().programStages().uid(it).blockingGet() }
            val valid = programExists(baseProgram.baseProgramUid) &&
                stage?.program()?.uid() == baseProgram.baseProgramUid
            if (!valid) {
                Timber.tag(TAG).w(
                    "Ignoring medical history base program '%s': program or stage is not configured",
                    baseProgram.baseProgramUid,
                )
            }
            valid
        }
        val items = (config.medicalHistoryConfig ?: emptyList()).filterNotNull().mapNotNull { item ->
            val summary = item.summary
            if (summary == null || summary.type == null || summary.separator == null ||
                summary.emptyValue == null || summary.format == null
            ) {
                Timber.tag(TAG).w("Ignoring medical history item '%s': required summary fields are missing", item.name)
                return@mapNotNull null
            }
            if (!dataElementExists(item.targetDE)) {
                Timber.tag(TAG).w("Ignoring medical history item '%s': target data element is missing", item.name)
                return@mapNotNull null
            }

            val sources = (item.source ?: emptyList()).filterNotNull().mapNotNull { source ->
                if (!programExists(source.sourceProgramUid) ||
                    !programStageExists(source.sourceProgramStageUid)
                ) {
                    Timber.tag(TAG).w(
                        "Ignoring source in medical history item '%s': source program or stage is missing",
                        item.name,
                    )
                    return@mapNotNull null
                }
                val dataElements = (source.sourceDEs ?: emptyList()).filterNotNull().filter { sourceDE ->
                    val valid = dataElementExists(sourceDE.uid)
                    if (!valid) {
                        Timber.tag(TAG).w(
                            "Ignoring missing source data element '%s' in medical history item '%s'",
                            sourceDE.uid,
                            item.name,
                        )
                    }
                    valid
                }
                source.copy(sourceDEs = dataElements)
            }
            item.copy(source = sources)
        }
        return config.copy(medicalHistoryConfig = items, baseProgram = basePrograms)
    }

    private fun programExists(uid: String?): Boolean =
        !uid.isNullOrBlank() && d2.programModule().programs().uid(uid).blockingGet() != null

    private fun programStageExists(uid: String?): Boolean =
        !uid.isNullOrBlank() && d2.programModule().programStages().uid(uid).blockingGet() != null

    private fun dataElementExists(uid: String?): Boolean =
        !uid.isNullOrBlank() && d2.dataElementModule().dataElements().uid(uid).blockingGet() != null

     fun updateSummaryValues(
        teiUid: String,
        baseProgramUid: String,
        summaries: Map<String, String>
    ) {
         if (!programExists(baseProgramUid)) {
             Timber.tag(TAG).w("Skipping medical history summary update: base program is missing")
             return
         }

         val baseProgramStageUid =
             getMedicalHistoryConfigs().baseProgram.firstOrNull()
                 ?.baseProgramStageUid
                 ?.takeIf { programStageExists(it) }
                 ?: run {
                     Timber.tag(TAG).w("Skipping medical history summary update: base stage is missing")
                     return
                 }

        // ?.uid().toString() used to yield the literal string "null" when the TEI had no base
        // event, and writing a data value against event "null" fails the same foreign key at
        // commit - which poisons the database connection for every later write.
        val eventUid = getLatestEvent(
            teiUid = teiUid,
            programUid = baseProgramUid,
            programStageUid = baseProgramStageUid
        )?.uid()

        if (eventUid.isNullOrEmpty()) {
            Timber.tag(TAG).w(
                "No base event for TEI %s in program %s - skipping summary write",
                teiUid,
                baseProgramUid,
            )
            return
        }

        // Only write values that actually changed. Rewriting an identical summary flags the event
        // TO_POST and re-uploads it on every sync, for every TEI, forever.
        val validSummaries = summaries.filter { (deUid, _) ->
            val exists = dataElementExists(deUid)
            if (!exists) Timber.tag(TAG).w("Skipping missing target data element '%s'", deUid)
            exists
        }
        var changed = false
        validSummaries.forEach { (deUid, newValue) ->
            val valueRepository = d2.trackedEntityModule().trackedEntityDataValues()
                .value(eventUid, deUid)

            if (valueRepository.blockingGet()?.value() != newValue) {
                valueRepository.blockingSet(newValue)
                changed = true
            }
        }

        // Was inside the loop above, so it re-completed the event once per summary value.
        if (changed) {
            d2.eventModule().events()
                .uid(eventUid)
                .setStatus(EventStatus.COMPLETED)
        }
    }

    private fun getLatestEvent(
        teiUid: String,
        programUid: String,
        programStageUid: String? = null
    ): Event? {
        if (!programExists(programUid)) {
            Timber.tag(TAG).w("Skipping event lookup: program '%s' is missing", programUid)
            return null
        }
        if (!programStageUid.isNullOrBlank() && !programStageExists(programStageUid)) {
            Timber.tag(TAG).w("Skipping event lookup: program stage '%s' is missing", programStageUid)
            return null
        }
        val enrollments = d2.enrollmentModule().enrollments()
            .byTrackedEntityInstance().eq(teiUid)
            .byProgram().eq(programUid)
            .blockingGet()

        if (enrollments.isEmpty()) return null

        val enrollmentUids = enrollments.map { it.uid() }

        val events = d2.eventModule().events()
            .byEnrollmentUid().`in`(enrollmentUids)
            .byProgramStageUid().eq(programStageUid)
            .blockingGet()
        return events
            .filter { it.eventDate() != null || it.created() != null }
            .maxByOrNull { it.eventDate() ?: it.created()!! }
    }

    fun getLatestValueFromProgram(
        teiUid: String,
        programUid: String,
        deUid: String,
        programStageUid: String?
    ): String? {
        if (!programExists(programUid)) {
            Timber.tag(TAG).w("Skipping medical history read: program '%s' is missing", programUid)
            return null
        }
        if (!dataElementExists(deUid)) {
            Timber.tag(TAG).w("Skipping medical history read: data element '%s' is missing", deUid)
            return null
        }
        if (programStageUid.isNullOrBlank() || !programStageExists(programStageUid)) {
            Timber.tag(TAG).w("Skipping medical history read: program stage '%s' is missing", programStageUid)
            return null
        }

        val event = getLatestEvent(teiUid, programUid, programStageUid)
            ?: return null

        val dataValue = d2.trackedEntityModule().trackedEntityDataValues()
            .value(event.uid(), deUid)
            .blockingGet()?.value()

        if (dataValue.isNullOrBlank()) {
            return null
        }
        return dataValue
    }

    fun getDataElementDisplayName(
        deUid: String
    ): String {
        return d2.dataElement(deUid)
            ?.displayFormName()
            ?: deUid
    }

    fun getTeiUidsWithActiveEnrollmentForProgram(programUid: String): List<String> {
        return d2.enrollmentModule().enrollments()
            .byProgram().eq(programUid)
            .byStatus().eq(EnrollmentStatus.ACTIVE)
            .blockingGet()
            .map { it.trackedEntityInstance() as String }
    }


    fun quarterDatesCalculator(): Pair<LocalDate, LocalDate> {
        val today = LocalDate.now()

        val adjustMonth = (today.monthValue - 1 + 12) % 12
        val currentQuarter = (adjustMonth / 3) + 1

        val quarterStartMonth = (currentQuarter - 1) * 3 + 1

        val quarterStart = LocalDate.of(today.year, quarterStartMonth, 1)
        val quarterEnd = quarterStart.plusMonths(3).minusDays(1)

        return quarterStart to quarterEnd
    }

    fun eventExistInQuarter(
        teiUid: String,
        programUid: String,
        programStageUid: String,
        startDate: Date,
        endDate: Date
    ): Boolean {
        if (!programExists(programUid) || !programStageExists(programStageUid)) {
            Timber.tag(TAG).w(
                "Skipping quarter event lookup: program '%s' or stage '%s' is missing",
                programUid,
                programStageUid,
            )
            return false
        }

        val enrollment = d2.enrollmentModule().enrollments()
            .byTrackedEntityInstance().eq(teiUid)
            .byProgram().eq(programUid)
            .byStatus().eq(EnrollmentStatus.ACTIVE)
            .one().blockingGet()?.uid()?: return false

        return d2.eventModule().events()
            .byEnrollmentUid().eq(enrollment)
            .byProgramStageUid().eq(programStageUid)
            .byEventDate().afterOrEqual(startDate)
            .byEventDate().beforeOrEqual(endDate)
            .one()
            .blockingExists()
    }

    fun createNewEvent(
        teiUid: String,
        programUid: String,
        programStageUid: String,
        eventDate: Date
    ): String? {
        if (!programExists(programUid)) {
            Timber.tag(TAG).w("Skipping medical history event: program '%s' is missing", programUid)
            return null
        }
        val programStage = d2.programModule().programStages().uid(programStageUid).blockingGet()
        if (programStage == null || programStage.program()?.uid() != programUid) {
            Timber.tag(TAG).w(
                "Skipping medical history event: stage '%s' is missing or does not belong to program '%s'",
                programStageUid,
                programUid,
            )
            return null
        }
        val enrollment = d2.enrollmentModule()
            .enrollments()
            .byTrackedEntityInstance().eq(teiUid)
            .byProgram().eq(programUid)
            .byStatus().eq(EnrollmentStatus.ACTIVE)
            .one()
            .blockingGet()
            ?: run {
                Timber.tag(TAG).w(
                    "Skipping medical history event: no active enrollment for TEI '%s' in program '%s'",
                    teiUid,
                    programUid,
                )
                return null
            }

        val enrollmentUid = enrollment.uid()
        val organisationUnitUid = enrollment.organisationUnit()

        // Each reference below is a foreign key on the event table. SQLite enforces them at
        // COMMIT, and a failed commit leaves the connection inside a transaction while Room has
        // already discarded its own bookkeeping - after that every write in the process dies with
        // "cannot start a transaction within a transaction". Never hand the SDK an insert that
        // cannot commit; skip the TEI instead.
        val unresolved = buildList {
            if (!d2.programModule().programs().uid(programUid).blockingExists()) {
                add("program=$programUid")
            }

            val programStage = d2.programModule()
                .programStages()
                .uid(programStageUid)
                .blockingGet()

            if (programStage == null) {
                add("programStage=$programStageUid")
            } else if (programStage.program()?.uid() != programUid) {
                add("programStage=$programStageUid belongs to program=${programStage.program()?.uid()}")
            }

            if (organisationUnitUid.isNullOrEmpty()) {
                add("organisationUnit=<none on enrollment $enrollmentUid>")
            } else if (!d2.organisationUnitModule()
                    .organisationUnits()
                    .uid(organisationUnitUid)
                    .blockingExists()
            ) {
                add("organisationUnit=$organisationUnitUid")
            }
        }

        if (unresolved.isNotEmpty()) {
            Timber.tag(TAG).w(
                "Skipping medical history event for TEI %s - unresolved references: %s",
                teiUid,
                unresolved.joinToString(),
            )
            return null
        }

        val eventUid = d2.eventModule()
            .events()
            .blockingAdd(
                EventCreateProjection.builder()
                    .enrollment(enrollmentUid)
                    .program(programUid)
                    .programStage(programStageUid)
                    .organisationUnit(organisationUnitUid)
                    .build()
            )

        d2.eventModule()
            .events()
            .uid(eventUid)
            .setEventDate(eventDate)

        d2.eventModule()
            .events()
            .uid(eventUid)
            .setStatus(EventStatus.ACTIVE)

        return eventUid
    }


}
