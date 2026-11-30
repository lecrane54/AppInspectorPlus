package io.github.networkrules

import com.android.tools.idea.appinspection.inspectors.network.model.connections.ConnectionData
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import javax.swing.JComponent
import javax.swing.JTextField
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent
import javax.swing.table.AbstractTableModel

/**
 * Record Flow: press Record, use the app, press Stop. Every call Network Inspector captured in
 * between is listed (narrowed by URL filters such as `test.com/test`); the ones you check become
 * rules in a team file and, optionally, a scenario that turns them on.
 *
 * Calls are read from Studio's own capture of the session, so nothing runs on the device and the
 * Connection View's timeline selection doesn't matter.
 */
@Service(Service.Level.PROJECT)
class FlowRecorder(private val project: Project) {
    /** A session's calls that existed when recording started, so they're left out. */
    private class Baseline(val traffic: NetworkInspectorBridge.CapturedTraffic, val ids: Set<Long>)

    private var baselines: List<Baseline>? = null

    var filters: List<String> = emptyList()
        private set

    val isRecording: Boolean get() = baselines != null

    /** Starts recording; false when no Network Inspector session is on screen. */
    fun start(filters: List<String>): Boolean {
        val sessions = NetworkInspectorBridge.capturedTraffic(project)
        if (sessions.isEmpty()) return false
        baselines = sessions.map { s -> Baseline(s, s.all().map { it.id }.toSet()) }
        this.filters = filters
        return true
    }

    /** The calls made since Start, per session in the order they were made. A session started since (app restarted) counts whole. */
    private fun connections(): List<ConnectionData> {
        val base = baselines ?: return emptyList()
        val current = runCatching { NetworkInspectorBridge.capturedTraffic(project) }
            .onFailure { LOG.debug("Can't read Network Inspector sessions", it) }.getOrDefault(emptyList())
        val newSessions = current.filter { c -> base.none { it.traffic.model === c.model } }
        val fromBase = base.map { b -> read(b.traffic).filter { it.id !in b.ids } }
        val fromNew = newSessions.map(::read)
        return (fromBase + fromNew).flatMap { session -> session.sortedWith(compareBy({ it.requestStartTimeUs }, { it.id })) }
    }

    private fun read(traffic: NetworkInspectorBridge.CapturedTraffic): List<ConnectionData> =
        runCatching { traffic.all() }.onFailure { LOG.debug("Can't read captured calls", it) }.getOrDefault(emptyList())

    /** Calls so far that match the filters, for the button's tooltip. */
    fun matchingCount(): Int = connections().count { RecordingLogic.matches(it.url, filters) }

    /** Stops recording and returns every call made since Start (unfiltered, so the review can change the filter). */
    fun stop(): List<RecordingLogic.Call> {
        val connections = connections()
        baselines = null
        return connections.mapIndexed { i, c ->
            RecordingLogic.Call(
                id = i.toLong(),
                startUs = i.toLong(),
                method = c.method,
                url = c.url,
                status = TrafficRules.statusCode(c),
                body = runCatching { TrafficRules.responseBody(c) }.getOrDefault(""),
            )
        }
    }

    /** Drops the recording without reviewing it. */
    fun cancel() {
        baselines = null
    }

    companion object {
        private val LOG = logger<FlowRecorder>()
        fun getInstance(project: Project): FlowRecorder = project.service()
    }
}

/** ● Record Flow… / ■ Stop Recording: the toolbar button that starts a recording and, when pressed again, reviews it. */
class RecordFlowAction : ProjectAction() {
    override fun update(e: AnActionEvent) {
        super.update(e)
        val project = e.project ?: return
        val recorder = FlowRecorder.getInstance(project)
        val p = e.presentation
        if (recorder.isRecording) {
            val n = recorder.matchingCount()
            p.icon = AllIcons.Actions.Suspend
            p.text = "Stop Recording ($n matching call${if (n == 1) "" else "s"})…"
            p.description = "Stop and choose which recorded calls to save as rules and a scenario" +
                (if (recorder.filters.isEmpty()) "" else " (filter: ${recorder.filters.joinToString()})")
        } else {
            p.icon = AllIcons.Debugger.Db_set_breakpoint
            p.text = "Record Flow…"
            p.description = "Record the app's calls in Network Inspector, then save the ones you pick as rules and a scenario"
        }
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val recorder = FlowRecorder.getInstance(project)
        if (recorder.isRecording) stopAndReview(project, recorder) else start(project, recorder)
    }

    private fun start(project: Project, recorder: FlowRecorder) {
        val service = SharedRulesService.getInstance(project)
        val dialog = StartRecordingDialog(project, service.recordFilter)
        if (!dialog.showAndGet()) return
        service.recordFilter = dialog.filterText()
        if (!recorder.start(RecordingLogic.parseFilters(dialog.filterText()))) {
            Messages.showInfoMessage(
                project,
                "Open App Inspection → Network Inspector with your app running first, then press Record Flow.",
                "No Network Inspector Session",
            )
            return
        }
        service.notification(
            "Recording calls",
            "Use the app, then press ■ <b>Stop Recording</b> in the Rules tab (or Tools → Network Inspector Shared Rules) to pick the calls to save.",
            com.intellij.notification.NotificationType.INFORMATION,
        ).notify(project)
    }

    private fun stopAndReview(project: Project, recorder: FlowRecorder) {
        val calls = recorder.stop()
        if (calls.isEmpty()) {
            Messages.showInfoMessage(project, "Network Inspector didn't capture any calls while recording.", "Nothing Recorded")
            return
        }
        val service = SharedRulesService.getInstance(project)
        val dialog = RecordedCallsDialog(project, service, calls, service.recordFilter)
        if (!dialog.showAndGet()) return
        service.recordFilter = dialog.filterText()
        saveRecording(project, service, dialog)
    }
}

private class StartRecordingDialog(project: Project, filter: String) : DialogWrapper(project) {
    private val filterField = JBTextField(filter, 40)

    init {
        title = "Record Flow"
        setOKButtonText("Start Recording")
        init()
    }

    override fun createCenterPanel(): JComponent = panel {
        row("URL contains:") {
            cell(filterField).align(AlignX.FILL)
                .comment("e.g. <code>test.com/test</code>. Separate several with commas; a call is kept when its URL " +
                    "contains any of them. Empty records every call. You can change it again when you stop.")
        }
        row {
            comment("Use the app, then press ■ <b>Stop Recording</b> to pick the calls to save as rules and a scenario.")
        }
    }

    override fun getPreferredFocusedComponent(): JComponent = filterField

    fun filterText(): String = filterField.text.trim()
}

/** After Stop: the recorded calls with checkboxes, the response of the selected one, and where to save. */
internal class RecordedCallsDialog(
    project: Project,
    private val service: SharedRulesService,
    private val calls: List<RecordingLogic.Call>,
    filter: String,
) : DialogWrapper(project) {
    private val filterField = JBTextField(filter)
    private var shown: List<RecordingLogic.Call> = RecordingLogic.select(calls, RecordingLogic.parseFilters(filter))
    private val checked: MutableSet<Long> = RecordingLogic.defaultChecked(shown).toMutableSet()

    private val model = object : AbstractTableModel() {
        val columns = listOf("Save", "Method", "Status", "URL")
        override fun getRowCount() = shown.size
        override fun getColumnCount() = columns.size
        override fun getColumnName(column: Int) = columns[column]
        override fun getColumnClass(column: Int) = if (column == 0) java.lang.Boolean::class.java else String::class.java
        override fun isCellEditable(row: Int, column: Int) = column == 0
        override fun getValueAt(row: Int, column: Int): Any = shown[row].let {
            when (column) {
                0 -> it.id in checked
                1 -> it.method.uppercase()
                2 -> it.status.ifEmpty { "…" }
                else -> it.url
            }
        }

        override fun setValueAt(value: Any?, row: Int, column: Int) {
            if (column != 0) return
            val id = shown[row].id
            if (value == true) checked += id else checked -= id
            fireTableCellUpdated(row, column)
            updateSummary()
        }
    }

    private val table = JBTable(model).apply {
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        columnModel.getColumn(0).apply { maxWidth = JBUI.scale(50) }
        columnModel.getColumn(1).apply { preferredWidth = JBUI.scale(70); maxWidth = JBUI.scale(90) }
        columnModel.getColumn(2).apply { preferredWidth = JBUI.scale(60); maxWidth = JBUI.scale(80) }
        columnModel.getColumn(3).preferredWidth = JBUI.scale(560)
    }
    private val preview = JBTextArea(10, 60).apply {
        isEditable = false
        font = JBUI.Fonts.create(java.awt.Font.MONOSPACED, font.size)
    }
    private val summaryLabel = JBLabel()
    private val repeatLabel = JBLabel(AllIcons.General.Warning)
    private val picker = TeamFilePicker(service, NO_TEAM)
    private val scenarioBox = JBCheckBox("Save as scenario:", true)
    private val scenarioCombo = ComboBox(service.scenarios().mapNotNull { it.name }.toTypedArray()).apply {
        isEditable = true
        selectedItem = ""
    }
    private val turnOnBox = JBCheckBox("Turn it on now", true)

    /** The file name we filled in from the scenario name; once the developer types another, we stop. */
    private var autoFile: String? = null

    init {
        title = "Save Recorded Flow"
        setOKButtonText("Save")
        picker.select(service.allTeams().firstOrNull(), null)
        init()

        filterField.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = refilter()
        })
        table.selectionModel.addListSelectionListener { if (!it.valueIsAdjusting) showSelected() }
        scenarioBox.addActionListener { scenarioCombo.isEnabled = scenarioBox.isSelected; updateTurnOnText() }
        (scenarioCombo.editor.editorComponent as? JTextField)?.document?.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = fileFromScenario()
        })
        picker.addListener { autoFile?.let { applyAutoFile(it) } }
        updateTurnOnText()
        updateSummary()
        if (shown.isNotEmpty()) table.setRowSelectionInterval(shown.size - 1, shown.size - 1)
    }

    override fun createCenterPanel(): JComponent = panel {
        row("URL contains:") {
            cell(filterField).align(AlignX.FILL)
                .comment("Separate several with commas; a call is listed when its URL contains any of them. Empty lists every call.")
        }
        row {
            cell(JBScrollPane(table)).align(Align.FILL)
        }.resizableRow()
        row {
            link("Check all") { setAll(true) }
            link("Uncheck all") { setAll(false) }
            cell(summaryLabel)
        }
        row { cell(repeatLabel) }
        row("Response of the selected call:") {}
        row {
            cell(JBScrollPane(preview)).align(Align.FILL)
                .comment("Bodies are saved as captured; edit them in the file or the Rules tab afterwards. Headers aren't saved.")
        }.resizableRow()
        row("Team:") {
            cell(picker.teamCombo)
            label("File:")
            cell(picker.fileCombo)
        }
        row {
            cell(scenarioBox)
            cell(scenarioCombo).align(AlignX.FILL)
        }.rowComment("Pick an existing scenario to add these rules to it, or type a new name.")
        row { cell(turnOnBox) }
    }.apply { preferredSize = JBUI.size(820, 720) }

    override fun getPreferredFocusedComponent(): JComponent = table

    private fun refilter() {
        shown = RecordingLogic.select(calls, RecordingLogic.parseFilters(filterField.text))
        model.fireTableDataChanged()
        updateSummary()
        showSelected()
    }

    private fun setAll(on: Boolean) {
        if (on) shown.mapTo(checked) { it.id } else checked.removeAll(shown.map { it.id }.toSet())
        model.fireTableDataChanged()
        updateSummary()
    }

    private fun showSelected() {
        val call = table.selectedRow.takeIf { it >= 0 }?.let { shown.getOrNull(it) }
        preview.text = when {
            call == null -> ""
            !RecordingLogic.hasResponse(call) -> "(no response yet when recording stopped)"
            call.body.isBlank() -> "(no text body: empty or binary)"
            else -> call.body
        }
        preview.caretPosition = 0
    }

    private fun updateSummary() {
        val saved = checkedCalls()
        summaryLabel.text = "${saved.size} of ${shown.size} call(s) checked (${calls.size} recorded)"
        val repeated = RecordingLogic.repeatedKeys(saved)
        repeatLabel.isVisible = repeated.isNotEmpty()
        repeatLabel.text = "<html>Checked more than once: ${repeated.joinToString { "<code>$it</code>" }}. Studio only plays " +
            "back the first rule that matches a request, so the later ones won't apply.</html>"
    }

    private fun updateTurnOnText() {
        turnOnBox.text = if (scenarioBox.isSelected) "Turn the scenario on now (other shared rules are turned off)" else "Turn the rules on now"
    }

    private fun fileFromScenario() {
        val current = (picker.fileCombo.editor.item as? String)?.trim().orEmpty()
        // Leave a file name the developer typed or picked alone; only replace the default or our own.
        if (current != (autoFile ?: SharedRulesService.STARTER_FILE)) return
        val slug = scenarioName().lowercase().replace(Regex("[^a-z0-9_.-]+"), "-").trim('-', '.')
        if (slug.isEmpty()) return
        applyAutoFile("$slug.json")
    }

    private fun applyAutoFile(name: String) {
        autoFile = name
        if (picker.team() == null) return
        picker.fileCombo.editor.item = name
        picker.fileCombo.selectedItem = name
    }

    fun filterText(): String = filterField.text.trim()

    /** The checked calls among those listed, in the order they were made. */
    fun checkedCalls(): List<RecordingLogic.Call> = shown.filter { it.id in checked }

    fun target(): String? = picker.target()

    fun scenarioName(): String = (scenarioCombo.editor.item as? String)?.trim().orEmpty()

    fun saveScenario(): Boolean = scenarioBox.isSelected

    fun turnOn(): Boolean = turnOnBox.isSelected

    override fun doValidateAll(): List<ValidationInfo> {
        val problems = mutableListOf<ValidationInfo>()
        if (checkedCalls().isEmpty()) problems += ValidationInfo("Check at least one call to save", table)
        if (picker.team() == null) problems += ValidationInfo("Pick the team to save the rules to", picker.teamCombo)
        picker.fileProblem()?.let { problems += ValidationInfo(it, picker.fileCombo) }
        if (saveScenario()) {
            val name = scenarioName()
            if (name.isEmpty()) problems += ValidationInfo("Name the scenario, or uncheck Save as scenario", scenarioCombo)
            else if (!ScenarioLogic.VALID_NAME.matches(name)) problems += ValidationInfo("Use letters, digits, spaces, _ - . in scenario names", scenarioCombo)
        }
        val repeated = RecordingLogic.repeatedKeys(checkedCalls())
        if (repeated.isNotEmpty()) {
            problems += ValidationInfo("${repeated.size} endpoint(s) checked more than once; only the first rule of each applies", table)
                .asWarning().withOKEnabled()
        }
        return problems
    }

    companion object {
        const val NO_TEAM = "(choose a team)"
    }
}

/**
 * Writes the checked calls as rules to the chosen team file (after the email/token check), then saves
 * the scenario and turns it (or the rules) on.
 */
private fun saveRecording(project: Project, service: SharedRulesService, dialog: RecordedCallsDialog) {
    val target = dialog.target() ?: return
    val variables = service.sharedVariables() + NetworkInspectorBridge.variables(project).associate { it.name to it.value }
    var rules = RecordingLogic.rules(dialog.checkedCalls(), variables)

    val existingNames = try {
        service.fileRuleNames(target)
    } catch (ex: IllegalStateException) {
        Messages.showErrorDialog(project, ex.message, "Can't Save Recording")
        return
    }
    val clashes = rules.mapNotNull { it.name }.filter { it in existingNames }
    if (clashes.isNotEmpty()) {
        val answer = Messages.showYesNoCancelDialog(
            project,
            "$target already has ${clashes.size} rule(s) with these names:\n${clashes.joinToString("\n")}\n\n" +
                "Replace them with the recorded responses, or keep both (the new ones get \" (2)\")?",
            "Rules Already Exist",
            "Replace",
            "Keep Both",
            "Cancel",
            Messages.getWarningIcon(),
        )
        when (answer) {
            Messages.YES -> {}
            Messages.NO -> {
                val taken = existingNames.toMutableSet()
                rules = rules.map { r -> r.copy(name = EndpointLogic.uniqueName(r.name.orEmpty(), taken).also { taken += it }) }
            }
            else -> return
        }
    }

    val replacements = SensitiveCheck.review(project, service, rules.associateBy { it.name.orEmpty() }) ?: return
    rules = rules.map { SensitiveData.replace(it, replacements) }
    service.addLocalValues(replacements.entries.associate { (literal, name) -> name to literal })

    val names = rules.mapNotNull { it.name }
    val fileHadOtherRules = (existingNames - names.toSet()).isNotEmpty()
    try {
        service.addRulesToFile(target, rules, active = dialog.turnOn() && !dialog.saveScenario())
        if (!dialog.saveScenario()) return
        val name = dialog.scenarioName()
        val selectors = RecordingLogic.scenarioSelectors(target, names, fileHadOtherRules)
        val existing = service.scenarios().firstOrNull { it.name == name }
        val scenario = existing?.copy(enable = RecordingLogic.mergeSelectors(existing.enable.orEmpty(), selectors).toMutableList())
            ?: SharedScenario(name = name, description = "Recorded flow (${rules.size} call${if (rules.size == 1) "" else "s"})", enable = selectors.toMutableList())
        service.saveScenario(scenario, markActive = dialog.turnOn())
        if (dialog.turnOn()) service.applyScenario(name)
    } catch (ex: IllegalStateException) {
        Messages.showErrorDialog(project, ex.message, "Can't Save Recording")
    }
}
