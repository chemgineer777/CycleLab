package dev.cyclelab.app

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import dev.cyclelab.app.ui.screens.CoachScreen
import dev.cyclelab.app.ui.theme.CycleLabTheme
import dev.cyclelab.core.coach.EventPriority
import dev.cyclelab.core.coach.GoalFocus
import dev.cyclelab.core.coach.Phase
import dev.cyclelab.core.coach.TargetEvent
import dev.cyclelab.core.fitness.AthleteSettings
import dev.cyclelab.core.fitness.FitnessAnalyzer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.ZoneOffset

/** The coach screen on its own: rendering, and the goal / event editors. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h3600dp-xhdpi")
class CoachScreenTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val today = LocalDate.now(ZoneOffset.UTC)
    private val event = TargetEvent("e1", "Spring Classic", today.plusDays(60).toEpochDay(), EventPriority.A, GoalFocus.ROAD_RACE, 3.5)

    private fun show(athlete: AthleteSettings, withRides: Boolean = true, onGoal: (GoalFocus, Double?) -> Unit = { _, _ -> }, onEvent: (TargetEvent) -> Unit = {}, onDelete: (String) -> Unit = {}) {
        val d = Datasets.get("threeYears")
        val report = if (withRides) FitnessAnalyzer.analyze(d.summaries.values.toList(), athlete.copy(zoneId = "UTC", weightKg = 72.0)) else null
        compose.setContent {
            CycleLabTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    CoachScreen(report, athlete, onGoal, onEvent, onDelete)
                }
            }
        }
        compose.waitForIdle()
    }

    private fun has(text: String, substring: Boolean = true) =
        compose.onAllNodesWithText(text, substring = substring, useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun field(label: String) = compose.onNode(hasSetTextAction() and hasText(label, substring = true)).performScrollTo()

    @Test fun rendersPlanForAnEvent() {
        show(AthleteSettings(goal = GoalFocus.ROAD_RACE, events = listOf(event)))
        Shots.capture(compose, "coach_event")
        assertTrue(has("Build phase"))
        assertTrue(has("Spring Classic"))
        assertTrue(has("This week"))
        assertTrue(has("What works for you"))
        assertTrue(has("Road to Spring Classic"))
        assertTrue(has("Projected CTL"))
        val issues = Shots.textIssues(compose, "coach_event")
        assertTrue(issues.joinToString("\n"), issues.isEmpty())
    }

    @Test fun rendersWithoutEvents() {
        show(AthleteSettings())
        assertTrue(has("No target event"))
        assertTrue(has("No events yet"))
    }

    @Test fun rendersWithoutRides() {
        show(AthleteSettings(events = listOf(event)), withRides = false)
        assertTrue(has("Import or sync rides"))
        assertTrue(has("Spring Classic"))
    }

    @Test fun addEventValidatesAndSaves() {
        var saved: TargetEvent? = null
        show(AthleteSettings(goal = GoalFocus.CLIMBING), onEvent = { saved = it })
        compose.onNodeWithText("Add event").performScrollTo().performClick()
        compose.waitForIdle()
        field("Name").performTextInput("Hill Climb Champs")
        field("Date").performTextInput("next tuesday")
        compose.onNodeWithText("B – important").performScrollTo().performClick()
        compose.onNodeWithText("Save event").performScrollTo().performClick()
        compose.waitForIdle()
        assertNull("bad date must not save", saved)
        assertTrue(has("Use YYYY-MM-DD"))

        val date = today.plusDays(30)
        field("Date").performTextClearance()
        field("Date").performTextInput(date.toString())
        field("Expected riding time").performTextInput("0,5")
        compose.onNodeWithText("Save event").performScrollTo().performClick()
        compose.waitForIdle()
        assertNotNull("valid event should save", saved)
        val e = saved!!
        assertEquals("Hill Climb Champs", e.name)
        assertEquals(date.toEpochDay(), e.epochDay)
        assertEquals(EventPriority.B, e.priority)
        assertEquals(GoalFocus.CLIMBING, e.focus) // defaults to your goal
        assertEquals(0.5, e.durationHours!!, 1e-9)
    }

    @Test fun editGoalAndDeleteEvent() {
        var goal: Pair<GoalFocus, Double?>? = null
        var deleted: String? = null
        show(AthleteSettings(events = listOf(event)), onGoal = { g, h -> goal = g to h }, onDelete = { deleted = it })
        compose.onNodeWithText("Edit goal").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Criterium / short race").performScrollTo().performClick()
        field("Hours a week").performTextInput("99")
        compose.onNodeWithText("Save goal").performScrollTo().performClick()
        compose.waitForIdle()
        assertNull("out-of-range hours must not save", goal)
        field("Hours a week").performTextClearance()
        field("Hours a week").performTextInput("7,5")
        compose.onNodeWithText("Save goal").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(GoalFocus.CRITERIUM to 7.5, goal)

        compose.onNodeWithContentDescription("Delete Spring Classic").performScrollTo().performClick()
        assertEquals("e1", deleted)
    }
}

/** The whole app: rides in, set a goal and an event on the Coach tab, and the plan follows. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w400dp-h860dp-xhdpi")
class CoachFlowTest : SeededFlowTestBase() {
    @Test fun addEventDrivesThePlan_andSurvivesRestart() {
        val vm = launchSeeded()
        tab("Coach")
        waitForText("No target event", substring = true)
        shot("coach_01_no_event")

        compose.onNodeWithText("Add event").performScrollTo().performClick()
        compose.waitForIdle()
        val date = LocalDate.now().plusDays(45)
        field("Name").performTextInput("Gran Fondo")
        field("Date").performTextInput(date.toString())
        compose.onNodeWithText("Gran fondo / sportive").performScrollTo().performClick()
        compose.onNodeWithText("Save event").performScrollTo().performClick()
        compose.waitForIdle()

        waitFor("event saved") { store.settings.value.athlete.events.size == 1 }
        waitFor("coach re-planned") { vm.analysis.value.report?.coach?.targetEvent?.name == "Gran Fondo" }
        val coach = vm.analysis.value.report!!.coach!!
        assertEquals(Phase.BUILD, coach.phase)
        waitForText("A · Gran Fondo")
        assertTrue("editor closed after saving", !hasNode("Save event"))
        shot("coach_02_build_phase")

        // Settings are persisted: a fresh store reads the event back.
        settle(500)
        val reloaded = dev.cyclelab.app.data.RideStore(app.filesDir)
        kotlinx.coroutines.runBlocking { reloaded.load() }
        assertTrue("event persisted: ${reloaded.settings.value.athlete.events}", reloaded.settings.value.athlete.events.any { it.name == "Gran Fondo" })
    }
}
