package org.sunsetware.phocid.ui.views

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import org.sunsetware.phocid.Dialog
import org.sunsetware.phocid.MainViewModel
import org.sunsetware.phocid.R
import org.sunsetware.phocid.globals.Strings
import org.sunsetware.phocid.ui.components.DialogBase

/** Asks the user whether to index the library on first launch. */
@Stable
class LibraryScanPromptDialog : Dialog() {
    @Composable
    override fun Compose(viewModel: MainViewModel) {
        DialogBase(
            title = Strings[R.string.library_scan_prompt_title],
            onConfirm = {
                viewModel.updatePreferences { it.copy(libraryScanPromptShown = true) }
                viewModel.uiManager.closeDialog()
                viewModel.scanLibrary(false)
            },
            onDismiss = {
                // Remember the choice so the prompt does not reappear on every launch. The user can
                // still start a scan from Settings › Indexing.
                viewModel.updatePreferences { it.copy(libraryScanPromptShown = true) }
                viewModel.uiManager.closeDialog()
            },
            confirmText = Strings[R.string.library_scan_prompt_scan_now],
            dismissText = Strings[R.string.library_scan_prompt_later],
            properties = DialogProperties(dismissOnClickOutside = false),
        ) {
            Text(
                Strings[R.string.library_scan_prompt_body],
                modifier = Modifier.padding(horizontal = 24.dp),
            )
        }
    }
}
