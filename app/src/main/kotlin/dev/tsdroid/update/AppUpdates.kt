package dev.tsdroid.update

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.tsdroid.han.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Persistent "ignore this version" choice for the update dialog. */
internal interface IgnoredUpdates {
    fun ignoredVersion(): String?
    fun ignore(versionName: String)
}

private object NoIgnoredUpdates : IgnoredUpdates {
    override fun ignoredVersion(): String? = null
    override fun ignore(versionName: String) {}
}

internal class SharedPrefsIgnoredUpdates(context: Context) : IgnoredUpdates {
    private val prefs = context.applicationContext
        .getSharedPreferences("update_preferences", Context.MODE_PRIVATE)

    override fun ignoredVersion(): String? = prefs.getString(KEY_IGNORED_VERSION, null)

    override fun ignore(versionName: String) {
        prefs.edit().putString(KEY_IGNORED_VERSION, versionName).apply()
    }

    private companion object {
        const val KEY_IGNORED_VERSION = "ignored_version"
    }
}

internal class UpdateViewModel(application: Application) : AndroidViewModel(application) {
    val updates = AppUpdates(viewModelScope, SharedPrefsIgnoredUpdates(application))
}

internal data class UpdateState(
    val checking: Boolean = false,
    val result: CheckResult? = null,
    val prompt: UpdateInfo? = null,
    val download: InAppUpdater.DownloadProgress = InAppUpdater.DownloadProgress(),
    /** Newest available version the user chose to ignore for good. */
    val ignoredVersion: String? = null,
) {
    val downloading get() = download.state == InAppUpdater.DownloadState.DOWNLOADING
}

/** Activity-scoped so navigation and configuration changes keep the same check and download. */
internal class AppUpdates(
    private val scope: CoroutineScope,
    private val ignored: IgnoredUpdates = NoIgnoredUpdates,
    private val request: suspend () -> CheckResult = { UpdateChecker.checkForUpdate(BuildConfig.VERSION_NAME) },
) {
    private val current = MutableStateFlow(UpdateState())
    val state = current.asStateFlow()
    private var manualRequested = false

    fun check(manual: Boolean = false) {
        if (state.value.prompt != null) return
        if (state.value.downloading) {
            if (manual) current.update { it.copy(prompt = it.result?.update) }
            return
        }
        // A manual tap during the startup request should get its result, even on failure.
        if (manual) manualRequested = true
        if (state.value.checking) return
        current.value = UpdateState(checking = true)
        scope.launch {
            val result = request()
            val update = result.update
            val skipped = update != null && update.versionName == ignored.ignoredVersion()
            current.value = UpdateState(
                result = if (skipped) null else result.takeIf { manualRequested || it.update != null },
                prompt = if (skipped) null else update,
                ignoredVersion = if (skipped) update?.versionName else null,
            )
            manualRequested = false
        }
    }

    fun dismiss() {
        current.update { it.copy(prompt = null) }
    }

    /** Permanently close the dialog for this version: never prompt for it again. */
    fun ignoreVersion() {
        val info = state.value.prompt ?: return
        if (state.value.downloading) return
        ignored.ignore(info.versionName)
        current.update { it.copy(prompt = null, ignoredVersion = info.versionName) }
    }

    fun install(context: Context) {
        val info = state.value.prompt ?: return
        if (state.value.downloading) return
        if (!info.downloadUrl.endsWith(".apk", ignoreCase = true)) {
            // Releases without an APK link to a web page, not an installable file.
            dismiss()
            UpdateChecker.openDownload(context, info.downloadUrl)
            return
        }
        val app = context.applicationContext
        current.update { it.copy(download = InAppUpdater.DownloadProgress(InAppUpdater.DownloadState.DOWNLOADING)) }
        scope.launch {
            InAppUpdater.downloadAndInstall(app, info.downloadUrl) { progress ->
                current.update {
                    if (progress.state == InAppUpdater.DownloadState.DONE) it.copy(prompt = null, download = progress)
                    else it.copy(download = progress)
                }
            }
        }
    }
}
