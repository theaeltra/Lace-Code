package io.github.theaeltra.lacecode.workbench

import android.view.KeyEvent
import androidx.annotation.StringRes
import io.github.theaeltra.lacecode.R
import io.github.theaeltra.lacecode.host.HostPath

/**
 * A key combination. With [inEditor] the editor handles it by itself, so that the same keys keep working in text
 * fields, and it is only shown here.
 */
internal data class Shortcut(
    val key: String,
    val keyCode: Int,
    val ctrl: Boolean = false,
    val shift: Boolean = false,
    val alt: Boolean = false,
    val inEditor: Boolean = false,
) {
    val label = buildString {
        if (ctrl) append("Ctrl+")
        if (shift) append("Shift+")
        if (alt) append("Alt+")
        append(key)
    }

    fun matches(keyCode: Int, ctrl: Boolean, shift: Boolean, alt: Boolean) =
        !inEditor && this.keyCode == keyCode && this.ctrl == ctrl && this.shift == shift && this.alt == alt
}

/**
 * Something the user can do. Menus, the palette, and shortcuts all run these. Ids are those of VS Code.
 *
 * Commands that act on the row selected in the explorer are left out of the palette with [isInPalette], because the
 * selection cannot be seen from there.
 */
internal class WorkbenchCommand(
    val id: String,
    @StringRes val title: Int,
    val shortcut: Shortcut? = null,
    val isEnabled: () -> Boolean = { true },
    val isInPalette: Boolean = true,
    val run: () -> Unit,
)

internal fun commands(workbench: Workbench): List<WorkbenchCommand> {
    val hasFile = { workbench.activeFile != null }
    val hasText = { workbench.activeFile?.text != null }
    val hasProject = { workbench.project != null }

    fun editors(action: Editors.() -> Unit) = { workbench.project?.editors?.action() ?: Unit }
    fun file(action: Editors.(OpenFile) -> Unit) = editors { active?.let { action(it) } }
    fun explorer(action: Explorer.() -> Unit): () -> Unit = {
        workbench.showSideBar()
        workbench.project?.explorer?.action()
    }
    val hasSelection = { workbench.project?.explorer?.selectedItem() != null }
    fun selected(id: String, @StringRes title: Int, action: Explorer.(TreeRow.Item) -> Unit) =
        WorkbenchCommand(
            id,
            title,
            isEnabled = hasSelection,
            isInPalette = false,
            run = explorer { selectedItem()?.let { action(it) } },
        )

    fun chosen(id: String, @StringRes title: Int, action: Explorer.(List<HostPath>) -> Unit) =
        WorkbenchCommand(
            id,
            title,
            isEnabled = { workbench.project?.explorer?.targets().orEmpty().isNotEmpty() },
            isInPalette = false,
            run = explorer { action(targets()) },
        )

    return listOf(
        WorkbenchCommand(
            "workbench.action.showCommands",
            R.string.command_palette,
            Shortcut("P", KeyEvent.KEYCODE_P, ctrl = true, shift = true),
        ) { workbench.isPaletteOpen = true },
        WorkbenchCommand(
            "workbench.action.files.openFolder",
            R.string.open_folder,
            Shortcut("O", KeyEvent.KEYCODE_O, ctrl = true),
        ) { workbench.openBrowser() },
        WorkbenchCommand("workbench.action.closeFolder", R.string.close_folder, isEnabled = hasProject) {
            workbench.closeFolder()
        },
        WorkbenchCommand(
            "workbench.action.files.save",
            R.string.save,
            Shortcut("S", KeyEvent.KEYCODE_S, ctrl = true),
            hasText,
            run = file { saveSoon(it) },
        ),
        WorkbenchCommand(
            "workbench.action.files.saveAll",
            R.string.save_all,
            isEnabled = hasFile,
            run = editors { saveAll() },
        ),
        WorkbenchCommand(
            "workbench.action.closeActiveEditor",
            R.string.close_editor,
            Shortcut("W", KeyEvent.KEYCODE_W, ctrl = true),
            hasFile,
            run = file { close(it) },
        ),
        WorkbenchCommand(
            "workbench.action.closeUnmodifiedEditors",
            R.string.close_saved,
            isEnabled = hasFile,
            run = editors { closeSaved() },
        ),
        WorkbenchCommand(
            "workbench.action.nextEditor",
            R.string.next_editor,
            Shortcut("PageDown", KeyEvent.KEYCODE_PAGE_DOWN, ctrl = true),
            hasFile,
            run = editors { activateNext(1) },
        ),
        WorkbenchCommand(
            "workbench.action.previousEditor",
            R.string.previous_editor,
            Shortcut("PageUp", KeyEvent.KEYCODE_PAGE_UP, ctrl = true),
            hasFile,
            run = editors { activateNext(-1) },
        ),
        WorkbenchCommand(
            "workbench.action.toggleSidebarVisibility",
            R.string.toggle_side_bar,
            Shortcut("B", KeyEvent.KEYCODE_B, ctrl = true),
            hasProject,
        ) { workbench.toggleSideBar() },
        WorkbenchCommand(
            "workbench.view.explorer",
            R.string.show_explorer,
            Shortcut("E", KeyEvent.KEYCODE_E, ctrl = true, shift = true),
            hasProject,
        ) { workbench.showSideBar() },
        WorkbenchCommand(
            "undo",
            R.string.undo,
            Shortcut("Z", KeyEvent.KEYCODE_Z, ctrl = true, inEditor = true),
            { workbench.document?.canUndo == true },
        ) { workbench.runMenuItem(android.R.id.undo) },
        WorkbenchCommand(
            "redo",
            R.string.redo,
            Shortcut("Z", KeyEvent.KEYCODE_Z, ctrl = true, shift = true, inEditor = true),
            { workbench.document?.canRedo == true },
        ) { workbench.runMenuItem(android.R.id.redo) },
        WorkbenchCommand(
            "editor.action.selectAll",
            R.string.select_all,
            Shortcut("A", KeyEvent.KEYCODE_A, ctrl = true, inEditor = true),
            hasText,
        ) { workbench.runMenuItem(android.R.id.selectAll) },
        WorkbenchCommand(
            "editor.action.toggleWordWrap",
            R.string.toggle_word_wrap,
            Shortcut("Z", KeyEvent.KEYCODE_Z, alt = true),
        ) { workbench.toggleWrap() },
        WorkbenchCommand("explorer.newFile", R.string.new_file, isEnabled = hasProject, run = explorer {
            startNew(NameKind.NewFile, targetFolder())
        }),
        WorkbenchCommand("explorer.newFolder", R.string.new_folder, isEnabled = hasProject, run = explorer {
            startNew(NameKind.NewFolder, targetFolder())
        }),
        WorkbenchCommand("explorer.upload", R.string.import_files, isEnabled = hasProject, run = explorer {
            workbench.transfers.importFiles(targetFolder())
        }),
        WorkbenchCommand("lace.importFolder", R.string.import_folder, isEnabled = hasProject, run = explorer {
            workbench.transfers.importFolder(targetFolder())
        }),
        WorkbenchCommand("lace.exportProject", R.string.export_project, isEnabled = hasProject, run = explorer {
            workbench.transfers.export(listOf(root))
        }),
        WorkbenchCommand("lace.shareFile", R.string.share_file, isEnabled = hasText) {
            workbench.activeFile?.let { workbench.transfers.share(listOf(it.path)) }
        },
        WorkbenchCommand(
            "workbench.files.action.refreshFilesExplorer",
            R.string.refresh_explorer,
            isEnabled = hasProject,
            run = explorer { refresh() },
        ),
        WorkbenchCommand(
            "workbench.files.action.collapseExplorerFolders",
            R.string.collapse_folders,
            isEnabled = hasProject,
            run = explorer { collapseAll() },
        ),
        WorkbenchCommand(
            "copyFilePath",
            R.string.copy_path,
            Shortcut("C", KeyEvent.KEYCODE_C, shift = true, alt = true),
            hasFile,
        ) { workbench.activeFile?.let { workbench.copyPath(it.path) } },
        WorkbenchCommand("copyRelativeFilePath", R.string.copy_relative_path, isEnabled = hasFile) {
            workbench.activeFile?.let { workbench.copyRelativePath(it.path) }
        },
        selected("renameFile", R.string.rename) { startRename(it.path, it.isFolder) },
        selected("lace.selectItems", R.string.select) { startMarking(it.path) },
        chosen("lace.moveTo", R.string.move_to) { workbench.moveTo(it) },
        chosen("lace.share", R.string.share) { workbench.transfers.share(it) },
        chosen("explorer.download", R.string.export) { workbench.transfers.export(it) },
        chosen("deleteFile", R.string.delete) { delete(it) },
        chosen("filesExplorer.cut", R.string.cut) { cut(it) },
        chosen("filesExplorer.copy", R.string.copy) { copy(it) },
        WorkbenchCommand(
            "filesExplorer.paste",
            R.string.paste,
            isEnabled = { workbench.project?.explorer?.clip != null },
            isInPalette = false,
            run = explorer { paste(targetFolder()) },
        ),
        selected("lace.duplicateFile", R.string.duplicate) { duplicate(it.path) },
        selected("lace.copySelectedPath", R.string.copy_path) { workbench.copyPath(it.path) },
        selected("lace.copySelectedRelativePath", R.string.copy_relative_path) { workbench.copyRelativePath(it.path) },
        WorkbenchCommand("lace.showConnection", R.string.connection_and_log) { workbench.page = Page.Connection },
        WorkbenchCommand("lace.testEditor", R.string.test_editor) { workbench.page = Page.EditorTest },
        WorkbenchCommand("lace.about", R.string.about) { workbench.isAboutOpen = true },
    )
}
