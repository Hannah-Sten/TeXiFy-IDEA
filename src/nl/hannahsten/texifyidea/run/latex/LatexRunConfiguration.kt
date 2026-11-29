package nl.hannahsten.texifyidea.run.latex

import com.intellij.execution.ExecutionException
import com.intellij.execution.Executor
import com.intellij.execution.configuration.EnvironmentVariablesData
import com.intellij.execution.configurations.*
import com.intellij.execution.impl.RunManagerImpl
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.projectRoots.Sdk
import nl.hannahsten.texifyidea.TexifyBundle
import nl.hannahsten.texifyidea.index.projectstructure.pathOrNull
import nl.hannahsten.texifyidea.run.bibtex.BibtexRunConfiguration
import nl.hannahsten.texifyidea.run.compiler.LatexCompiler
import nl.hannahsten.texifyidea.run.latex.flow.LatexStepRunState
import nl.hannahsten.texifyidea.run.latex.step.LatexRunStepProviders
import nl.hannahsten.texifyidea.run.latex.ui.LatexSettingsEditor
import nl.hannahsten.texifyidea.run.latexmk.LatexmkCitationTool
import nl.hannahsten.texifyidea.run.latexmk.LatexmkCompileMode
import nl.hannahsten.texifyidea.run.makeindex.MakeindexRunConfiguration
import nl.hannahsten.texifyidea.run.pdfviewer.CustomPdfViewer
import nl.hannahsten.texifyidea.run.pdfviewer.PdfViewer
import nl.hannahsten.texifyidea.settings.sdk.LatexSdk
import nl.hannahsten.texifyidea.settings.sdk.LatexSdkUtil
import nl.hannahsten.texifyidea.util.isWsl
import org.jdom.Element
import java.nio.file.Path
import kotlin.io.path.pathString

/**
 * Represents TeXiFy's step-based LaTeX run configuration persisted by IntelliJ.
 * It owns user-editable settings (main file, paths, distribution, environment, and ordered step options) and serves as
 * the bridge between UI configuration and runtime execution.
 *
 * Run configuration flow:
 * 1. Creation: [LatexRunConfigurationProducer] selects a `.tex` file and initializes step options.
 * 2. Persistence: options are serialized by IntelliJ; [readExternal] applies [LegacyLatexRunConfigMigration] when needed.
 * 3. Validation: [checkConfiguration] verifies main-file path presence/resolution and non-empty step list.
 * 4. State building: [getState] validates configured steps, checks executable providers, then creates [LatexStepRunState].
 * 5. Step abstraction: [nl.hannahsten.texifyidea.run.latex.step.LatexRunStepPlanBuilder] maps persisted step options
 *    to executable [nl.hannahsten.texifyidea.run.latex.step.LatexRunStep] instances.
 * 6. Runtime execution: [LatexStepRunState] initializes a [LatexRunSessionState], builds a step plan, and runs it
 *    through [nl.hannahsten.texifyidea.run.latex.flow.StepAwareSequentialProcessHandler].
 * 7. Step Log integration: during the same run, [nl.hannahsten.texifyidea.run.latex.steplog.LatexStepLogTabComponent]
 *    subscribes to handler events and renders merged raw output with per-step drill-down/status in the Run tool window.
 *    The handler returned to IntelliJ is shared, so Step Log and raw process output remain synchronized.
 *
 * This class coordinates configuration semantics but does not execute commands directly.
 */
class LatexRunConfiguration(
    project: Project,
    factory: ConfigurationFactory,
    name: String
) : RunConfigurationBase<LatexRunConfigurationOptions>(project, factory, name), LocatableConfiguration {

    companion object {

        internal const val DEFAULT_LATEXMK_EXTRA_ARGUMENTS = "-synctex=1"
    }

    var isAutoCompiling = false

    override fun getOptions(): LatexRunConfigurationOptions =
        super.getOptions() as LatexRunConfigurationOptions

    internal val configOptions: LatexRunConfigurationOptions
        get() = getOptions()

    var mainFilePath: String?
        get() = configOptions.mainFilePath
        set(value) {
            configOptions.mainFilePath = value?.trim()?.ifEmpty { null }
        }

    var outputPath: Path?
        get() = configOptions.outputPath?.let(::pathOrNull)
        set(value) {
            configOptions.outputPath = value?.toString() ?: LatexPathResolver.defaultOutputPath.toString()
        }

    var auxilPath: Path?
        get() = configOptions.auxilPath?.let(::pathOrNull)
        set(value) {
            configOptions.auxilPath = value?.toString()
        }

    /**
     * UI-only hint source for bibliography/index step editors.
     *
     * This intentionally returns the persisted string form instead of resolving to a filesystem path:
     * placeholders/macros stay visible to the user, and the UI can refresh this hint on EDT without touching indexes.
     */
    fun rawAuxPathOrOutputPathForUiHint(): String = configOptions.auxilPath
        ?.takeUnless(String::isBlank)
        ?: configOptions.outputPath.orEmpty().ifBlank { LatexPathResolver.defaultOutputPath.pathString }

    var workingDirectory: Path?
        get() = configOptions.workingDirectoryPath?.let(::pathOrNull)
        set(value) {
            configOptions.workingDirectoryPath = value?.toString()
        }

    var environmentVariables: EnvironmentVariablesData
        get() = EnvironmentVariablesData.create(
            configOptions.environmentVariables
                .mapNotNull { entry ->
                    val key = entry.name?.trim()?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                    key to (entry.value ?: "")
                }
                .toMap(),
            configOptions.passParentEnvironmentVariables,
        )
        set(value) {
            configOptions.passParentEnvironmentVariables = value.isPassParentEnvs
            configOptions.environmentVariables = value.envs.map { (name, envValue) ->
                LatexRunConfigurationOptions.EnvironmentVariableEntry().apply {
                    this.name = name
                    this.value = envValue
                }
            }.toMutableList()
        }

    var expandMacrosEnvVariables: Boolean
        get() = configOptions.expandMacrosEnvVariables
        set(value) {
            configOptions.expandMacrosEnvVariables = value
        }

    var beforeRunCode: String?
        get() = configOptions.beforeRunCode
        set(value) {
            configOptions.beforeRunCode = value
        }

    var latexDistribution: LatexDistributionType
        get() = configOptions.latexDistribution
        set(value) {
            configOptions.latexDistribution = value
        }

    var pdfViewer: PdfViewer?
        get() {
            val viewerStep = primaryViewerStep()
            if (viewerStep?.usesCustomViewer() == true) {
                return CustomPdfViewer
            }
            val viewerName = viewerStep?.pdfViewerName
            return PdfViewer.availableViewers.firstOrNull { it.name == viewerName }
                ?: PdfViewer.firstAvailableViewer
        }
        set(value) {
            val step = ensurePrimaryViewerStep()
            step.pdfViewerName = value?.name
        }

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> = LatexSettingsEditor(this)

    override fun readExternal(element: Element) {
        super<RunConfigurationBase>.readExternal(element)
        LegacyLatexRunConfigMigration.migrateIfNeeded(this, element)
        normalizePdfViewerSteps()
    }

    override fun writeExternal(element: Element) {
        // Don't resolvePendingLegacyAuxStepsIfNeeded here to avoid CycleInitializationException on RunManager
        super<RunConfigurationBase>.writeExternal(element)
    }

    @Throws(RuntimeConfigurationException::class)
    override fun checkConfiguration() {
        resolvePendingLegacyAuxStepsIfNeeded()
        if (mainFilePath.isNullOrBlank()) {
            throw RuntimeConfigurationError(TexifyBundle.message("run.error.run.config.invalid.no.main.latex.file"))
        }
        if (LatexRunConfigurationStaticSupport.resolveMainFile(this) == null) {
            throw RuntimeConfigurationError(TexifyBundle.message("run.error.run.config.invalid.no.main.latex.file"))
        }
        if (configOptions.steps.isEmpty()) {
            throw RuntimeConfigurationError(TexifyBundle.message("run.error.run.config.invalid.no.compile.steps"))
        }
    }

    @Throws(ExecutionException::class)
    override fun getState(
        executor: Executor,
        environment: ExecutionEnvironment
    ): RunProfileState {
        resolvePendingLegacyAuxStepsIfNeeded()
        val configuredSteps = configOptions.steps
        if (configuredSteps.isEmpty()) {
            throw ExecutionException(TexifyBundle.message("run.error.no.executable.compile.steps.configured"))
        }

        val hasExecutableStep = configuredSteps.any { step ->
            LatexRunStepProviders.find(step.type) != null
        }
        if (!hasExecutableStep) {
            throw ExecutionException(TexifyBundle.message("run.error.no.executable.compile.steps.configured"))
        }

        return LatexStepRunState(this, environment, configuredSteps)
    }

    internal fun copyStepsForUi(): MutableList<LatexStepRunConfigurationOptions> =
        configOptions.steps.also { resolvePendingLegacyAuxStepsIfNeeded() }.mapTo(mutableListOf()) { it.deepCopy() }

    internal fun replaceStepsFromUi(steps: List<LatexStepRunConfigurationOptions>) {
        configOptions.steps = steps.mapTo(mutableListOf()) { it.deepCopy() }
    }

    fun hasDefaultWorkingDirectory(): Boolean = workingDirectory == null

    fun getLatexSdk(): Sdk? = when (latexDistribution) {
        LatexDistributionType.MODULE_SDK -> {
            val mainFile = LatexRunConfigurationStaticSupport.resolveMainFile(this)
            val sdk = mainFile?.let { LatexSdkUtil.getLatexSdkForFile(it, project) }
                ?: LatexSdkUtil.getLatexProjectSdk(project)
            if (sdk?.sdkType is LatexSdk) sdk else null
        }

        LatexDistributionType.PROJECT_SDK -> {
            val sdk = LatexSdkUtil.getLatexProjectSdk(this.project)
            if (sdk?.sdkType is LatexSdk) sdk else null
        }

        else -> null
    }

    fun getLatexDistributionType(): LatexDistributionType {
        val sdk = getLatexSdk()
        val type = (sdk?.sdkType as? LatexSdk?)?.getLatexDistributionType(sdk) ?: latexDistribution
        return if (type == LatexDistributionType.MODULE_SDK || type == LatexDistributionType.PROJECT_SDK) {
            if (project.isWsl()) LatexDistributionType.WSL_TEXLIVE else LatexDistributionType.TEXLIVE
        }
        else {
            type
        }
    }

    fun setSuggestedName() {
        suggestedName()?.let { name = it }
    }

    override fun isGeneratedName(): Boolean {
        val fileNameWithoutExtension = LatexRunConfigurationStaticSupport.mainFileNameWithoutExtension(this) ?: return false
        return fileNameWithoutExtension == name
    }

    override fun suggestedName(): String? = LatexRunConfigurationStaticSupport.mainFileNameWithoutExtension(this)

    override fun toString(): String = "LatexRunConfiguration{" +
        "mainFilePath=$mainFilePath" +
        ", steps=${configOptions.steps.map { it.type }}" +
        '}'.toString()

    internal fun resolvePendingLegacyAuxStepsIfNeeded() {
        val hasPendingLegacyAux = configOptions.steps.any { step ->
            when (step) {
                is BibtexStepOptions -> !step.legacyRunConfigId.isNullOrBlank()
                is MakeindexStepOptions -> !step.legacyRunConfigId.isNullOrBlank()
                else -> false
            }
        }
        if (!hasPendingLegacyAux) {
            return
        }

        val runManager = RunManagerImpl.getInstanceImpl(project)
        configOptions.steps.forEach { step ->
            when (step) {
                is BibtexStepOptions -> hydrateLegacyBibtexStep(step, runManager)
                is MakeindexStepOptions -> hydrateLegacyMakeindexStep(step, runManager)
            }
        }
    }

    override fun clone(): RunConfiguration {
        val cloned = super.clone() as LatexRunConfiguration
        cloned.isAutoCompiling = false
        cloned.configOptions.environmentVariables.clear()
        cloned.configOptions.environmentVariables.addAll(configOptions.environmentVariables.map { it.deepCopy() })
        cloned.configOptions.steps.clear()
        cloned.configOptions.steps.addAll(configOptions.steps.map { it.deepCopy() })
        return cloned
    }

    override fun setFileOutputPath(fileOutputPath: String) {
        if (fileOutputPath.isBlank()) return
        this.outputPath = pathOrNull(fileOutputPath)
    }

    internal fun primaryCompileStep(): LatexStepRunConfigurationOptions? =
        configOptions.steps.firstOrNull { it is LatexCompileStepOptions || it is LatexmkCompileStepOptions }

    internal fun hasEnabledLatexmkStep(): Boolean =
        configOptions.steps.any { it is LatexmkCompileStepOptions }

    internal fun primaryCompiler(): LatexCompiler? = when (val step = primaryCompileStep()) {
        is LatexCompileStepOptions -> step.compiler
        else -> null
    }

    internal fun primaryCompilerPath(): String? = when (val step = primaryCompileStep()) {
        is LatexCompileStepOptions -> step.compilerPath
        is LatexmkCompileStepOptions -> step.compilerPath
        else -> null
    }

    internal fun primaryViewerStep(): PdfViewerStepOptions? =
        configOptions.steps.firstOrNull { it is PdfViewerStepOptions } as? PdfViewerStepOptions

    internal fun ensurePrimaryCompileStepLatexmk(): LatexmkCompileStepOptions {
        val index = configOptions.steps.indexOfFirst {
            it is LatexCompileStepOptions || it is LatexmkCompileStepOptions
        }
        return when {
            index < 0 -> LatexmkCompileStepOptions().also { configOptions.steps.add(0, it) }
            configOptions.steps[index] is LatexmkCompileStepOptions -> configOptions.steps[index] as LatexmkCompileStepOptions
            else -> {
                val old = configOptions.steps[index] as LatexCompileStepOptions
                LatexmkCompileStepOptions().also {
                    it.id = old.id
                    it.compilerPath = old.compilerPath
                    it.latexmkExtraArguments = old.compilerArguments ?: DEFAULT_LATEXMK_EXTRA_ARGUMENTS
                    it.latexmkCompileMode = LatexmkCompileMode.AUTO
                    it.latexmkCustomEngineCommand = null
                    it.latexmkCitationTool = LatexmkCitationTool.AUTO
                    it.beforeRunCommand = old.beforeRunCommand
                    it.selectedOptions = old.selectedOptions
                    configOptions.steps[index] = it
                }
            }
        }
    }

    private fun ensurePrimaryViewerStep(): PdfViewerStepOptions {
        val index = configOptions.steps.indexOfFirst { it is PdfViewerStepOptions }
        return if (index >= 0) {
            configOptions.steps[index] as PdfViewerStepOptions
        }
        else {
            PdfViewerStepOptions().also { configOptions.steps.add(it) }
        }
    }

    private fun hydrateLegacyBibtexStep(step: BibtexStepOptions, runManager: RunManagerImpl) {
        val legacyId = step.legacyRunConfigId ?: return
        val bibConfig = runManager.getConfigurationById(legacyId)?.configuration as? BibtexRunConfiguration
        if (bibConfig != null) {
            step.bibliographyCompiler = bibConfig.compiler ?: step.bibliographyCompiler
            step.compilerPath = bibConfig.compilerPath?.trim()?.ifBlank { null }
            step.compilerArguments = bibConfig.compilerArguments?.trim()?.ifBlank { null }
            step.workingDirectoryPath = bibConfig.bibWorkingDir?.path
        }
        step.legacyRunConfigId = null
    }

    private fun hydrateLegacyMakeindexStep(step: MakeindexStepOptions, runManager: RunManagerImpl) {
        val legacyId = step.legacyRunConfigId ?: return
        val makeindexConfig = runManager.getConfigurationById(legacyId)?.configuration as? MakeindexRunConfiguration
        if (makeindexConfig != null) {
            step.program = makeindexConfig.makeindexProgram
            step.commandLineArguments = makeindexConfig.commandLineArguments?.trim()?.ifBlank { null }
            step.workingDirectoryPath = makeindexConfig.workingDirectory?.path
        }
        step.legacyRunConfigId = null
    }

    private fun normalizePdfViewerSteps() {
        configOptions.steps.filterIsInstance<PdfViewerStepOptions>().forEach { it.normalizeCustomViewerConfiguration() }
    }
}
