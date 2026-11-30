package lightning.dsp.interop.fusionmode

import java.io.File
import org.junit.Assert.*
import org.junit.Test
import lightning.dsp.session.shared.SessionDspControlPreferences

class FusionModeWorkProfileTest {
    @Test fun personalAndWorkCopiesHaveIndependentPower() {
        val personal = SessionDspControlPreferences.preferenceKey("same.app", 0, 0)
        val work = SessionDspControlPreferences.preferenceKey("same.app", 10, 0)
        assertNotEquals(personal, work)
        val apps = listOf(FusionModeUidSelection.App(10001, "same.app", true),
            FusionModeUidSelection.App(1010001, "same.app", false))
        assertEquals(setOf(0, 10002, 1010001), FusionModeUidSelection.exclusions(apps, 10002, false, 2))
    }

    @Test fun userRulesConsumeTheirOwnCriterionBudget() {
        assertEquals(15, FusionModeExperimentConfig.maxExcludedUids(false, 2))
        assertEquals(12, FusionModeExperimentConfig.maxExcludedUids(true, 2))
        assertEquals(setOf(0, 10), FusionModeExperimentConfig.parseUserIds("0,10"))
        assertThrows(IllegalArgumentException::class.java) { FusionModeExperimentConfig.parseUserIds("0,0") }
        assertThrows(IllegalArgumentException::class.java) { FusionModeExperimentConfig.parseUserIds("-1") }
        assertThrows(IllegalArgumentException::class.java) {
            FusionModeExperimentConfig.parseExcludedUids("--exclude-uids=0," + (10001..10012).joinToString(","), true, 2)
        }
    }

    @Test fun profileRoutingDefaultsOnAndUpdatesTheExistingRelay() {
        val app = sequenceOf(File("."), File("app")).first { File(it, "src/root").isDirectory }
        fun source(name: String) = File(app, "src/root/java/lightning/dsp/interop/fusionmode/$name.kt").readText()
        val inventory = source("FusionModeUidInventory")
        assertTrue(inventory.contains("getBoolean(\"process_work_profile_audio\", true)"))
        assertTrue(inventory.contains("launcher.profiles"))
        assertTrue(inventory.contains("SessionDspControlPreferences.preferenceKey"))
        assertTrue(source("FusionModeModeController").contains("supervisor.updateRules(next, nextSystemSounds, nextUsers)"))
        assertTrue(source("FusionModeRoutingExperiment").contains("require(config.userId in users)"))
        assertTrue(source("FusionModeRoutingExperiment").contains("for (user in users.sorted())"))
    }

    @Test fun workProfileInventoryUsesCompleteRootMembershipAndKeepsCoverageStatusVisible() {
        val app = sequenceOf(File("."), File("app")).first { File(it, "src/root").isDirectory }
        val inventory = File(app, "src/root/java/lightning/dsp/interop/fusionmode/FusionModeUidInventory.kt").readText()
        val controller = File(app, "src/root/java/lightning/dsp/interop/fusionmode/FusionModeModeController.kt").readText()
        assertTrue(inventory.contains("ProcessBuilder(\"su\", \"-c\", \"cmd package list packages -U --user \$userId\")"))
        assertTrue(inventory.contains("val users = if (workIncluded) workInventory!!.userIds + currentUser else setOf(currentUser)"))
        assertTrue(inventory.contains("workProfileIncluded: Boolean"))
        assertTrue(controller.contains("work-profile audio is excluded because its app inventory is unavailable"))
        assertTrue(controller.contains("nextWorkProfileIncluded"))
    }
}
