package com.eventconductor.intellij

import com.eventconductor.intellij.debug.WorkflowLineBreakpointType
import com.intellij.execution.actions.ConfigurationContext
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.LangDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.xdebugger.breakpoints.XBreakpointType

/** In the IDE: right-click / gutter offer Run and Debug for a workflow, and its lines take step breakpoints. */
class WorkflowRunConfigurationTest : BasePlatformTestCase() {

    private val workflow = "# a booking\nname: Booking\nsteps:\n  - id: start\n    type: START\n"

    private fun contextOf(file: com.intellij.psi.PsiFile): ConfigurationContext = ConfigurationContext.getFromContext(
        SimpleDataContext.builder().add(CommonDataKeys.PROJECT, project).add(CommonDataKeys.PSI_ELEMENT, file)
            .add(LangDataKeys.MODULE, myFixture.module).build(), "test")

    fun testAWorkflowFileGivesARunConfigurationNamedAfterIt() {
        val file = myFixture.configureByText("booking.ec.yaml", workflow)
        val created = contextOf(file).configurationsFromContext.orEmpty().map { it.configuration }.filterIsInstance<WorkflowRunConfiguration>()
        assertEquals(1, created.size)
        assertEquals("booking", created[0].name)
        assertEquals(file.virtualFile.path, created[0].file)
        assertEquals(project.basePath + "/eventconductor-dev.properties", created[0].effectiveConfig())
    }

    fun testOtherYamlGivesNone() {
        val file = myFixture.configureByText("docker-compose.yaml", "services: {}\n")
        assertTrue(contextOf(file).configurationsFromContext.orEmpty().none { it.configuration is WorkflowRunConfiguration })
    }

    fun testTheGutterRunIconIsOnTheFirstTokenOnly() {
        val file = myFixture.configureByText("booking.ec.yaml", workflow)
        val contributor = WorkflowRunLineMarkerContributor()
        val marked = PsiTreeUtil.collectElements(file) { it.firstChild == null }.filter { contributor.getInfo(it) != null }
        assertEquals(listOf("name"), marked.map { it.text })
        val plain = myFixture.configureByText("other.yaml", "name: x\n")
        assertTrue(PsiTreeUtil.collectElements(plain) { it.firstChild == null }.none { contributor.getInfo(it) != null })
    }

    fun testStepBreakpointsGoOnWorkflowFilesOnly() {
        val type = XBreakpointType.EXTENSION_POINT_NAME.findExtension(WorkflowLineBreakpointType::class.java)!!
        assertTrue(type.canPutAt(myFixture.configureByText("booking.ec.yaml", workflow).virtualFile, 3, project))
        assertFalse(type.canPutAt(myFixture.configureByText("other.yaml", "a: 1\n").virtualFile, 0, project))
    }

    fun testTheConfigurationRoundTripsThroughItsSavedForm() {
        val type = WorkflowRuns.type()
        val configuration = type.factory.createTemplateConfiguration(project) as WorkflowRunConfiguration
        configuration.file = "/w/booking.ec.yaml"; configuration.variables = """{"nights": 3}"""; configuration.offline = true
        configuration.timeout = "PT2M"; configuration.config = ""
        val element = org.jdom.Element("configuration")
        configuration.writeExternal(element)
        val copy = type.factory.createTemplateConfiguration(project) as WorkflowRunConfiguration
        copy.readExternal(element)
        val options = copy.runnerOptions(null)
        assertEquals("/w/booking.ec.yaml", options.file)
        assertEquals("""{"nights": 3}""", options.variables)
        assertTrue(options.offline)
        assertEquals("PT2M", options.timeout)
    }
}
