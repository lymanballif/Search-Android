package com.searchbrowser.android.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.searchbrowser.android.browser.InstallOffer
import com.searchbrowser.android.data.Address
import com.searchbrowser.android.data.WebAppIcons
import com.searchbrowser.android.design.Palette
import com.searchbrowser.android.design.tr

/**
 * "Add to Home Screen": the icon the home screen will show, a name you can change, and one
 * button. The launcher then asks once more and places the icon.
 */
@Composable
fun InstallDialog(
    offer: InstallOffer,
    pageHasManifest: Boolean,
    onAdd: () -> Unit,
    onCancel: () -> Unit,
) {
    val colors = Palette.current
    val manifest = offer.manifest
    val isApp = manifest?.display?.isApp ?: pageHasManifest
    val preview = remember(offer.icon) { offer.icon?.let { WebAppIcons.visible(it, 192).asImageBitmap() } }

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(tr(if (isApp) "Install App" else "Add to Home Screen")) },
        text = {
            if (manifest == null || preview == null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    modifier = Modifier.fillMaxWidth().height(64.dp),
                ) {
                    CircularProgressIndicator(strokeWidth = 2.dp, color = colors.muted, modifier = Modifier.size(22.dp))
                    Text(tr("Getting it ready…"), color = colors.muted)
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Image(
                            bitmap = preview,
                            contentDescription = null,
                            modifier = Modifier.size(60.dp).clip(RoundedCornerShape(15.dp)),
                        )
                        OutlinedTextField(
                            value = offer.name,
                            onValueChange = { offer.name = it.take(40) },
                            label = { Text(tr("Name")) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { onAdd() }),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Text(
                        text = Address.host(manifest.startUrl) + " · " +
                            tr(if (isApp) "Opens in its own window, like an app." else "Opens in Search."),
                        color = colors.muted,
                        fontSize = 13.sp,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onAdd, enabled = offer.ready && offer.name.isNotBlank()) {
                Text(tr(if (isApp) "Install" else "Add"))
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text(tr("Cancel")) }
        },
    )
}
