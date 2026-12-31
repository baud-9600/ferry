@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.kongeskog.music

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.mudita.mmd.components.text.TextMMD
import com.mudita.mmd.components.text_field.TextFieldMMD

/** Where a Navidrome or other Subsonic server is entered and synced. */
@Composable
fun ServerSettingsScreen(
    config: SubsonicConfig?,
    sendsPassword: Boolean,
    busy: Boolean,
    status: String?,
    onBack: () -> Unit,
    onConnect: (SubsonicConfig) -> Unit,
    onSync: () -> Unit,
    onForget: () -> Unit,
) {
    var address by remember { mutableStateOf(config?.baseUrl ?: "") }
    var user by remember { mutableStateOf(config?.user ?: "") }
    var password by remember { mutableStateOf(config?.password ?: "") }

    LaunchedEffect(config) {
        if (config == null) {
            address = ""
            user = ""
            password = ""
        } else {
            address = config.baseUrl
            user = config.user
            password = config.password
        }
    }

    val addressField = remember { FocusRequester() }
    val userField = remember { FocusRequester() }
    val passwordField = remember { FocusRequester() }
    val focus = LocalFocusManager.current

    Column(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.White)) {
        AppBar(stringResource(R.string.server_settings), onBack = onBack)
        BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth().imePadding()) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = maxHeight)
                    .fillMaxWidth()
                    .padding(Gutter),
            ) {
                TextMMD(
                    stringResource(R.string.server_kind),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                )
                TextMMD(
                    stringResource(R.string.server_kind_subsonic),
                    style = MaterialTheme.typography.labelSmall,
                )

                Spacer(Modifier.height(12.dp))

                TextFieldMMD(
                    modifier = Modifier.fillMaxWidth().focusRequester(addressField),
                    value = address,
                    onValueChange = { address = it },
                    label = { TextMMD(stringResource(R.string.server_address)) },
                    placeholder = { TextMMD("music.example.org") },
                    singleLine = true,
                    readOnly = busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { userField.requestFocus() }),
                )
                Spacer(Modifier.height(8.dp))
                TextMMD(
                    stringResource(
                        if (PlainHttp.onOpenNetwork(address)) R.string.server_plain_http
                        else R.string.server_address_note,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                )

                Spacer(Modifier.height(12.dp))

                TextFieldMMD(
                    modifier = Modifier.fillMaxWidth().focusRequester(userField),
                    value = user,
                    onValueChange = { user = it },
                    label = { TextMMD(stringResource(R.string.server_username)) },
                    singleLine = true,
                    readOnly = busy,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
                    keyboardActions = KeyboardActions(onNext = { passwordField.requestFocus() }),
                )

                Spacer(Modifier.height(12.dp))

                TextFieldMMD(
                    modifier = Modifier.fillMaxWidth().focusRequester(passwordField),
                    value = password,
                    onValueChange = { password = it },
                    label = { TextMMD(stringResource(R.string.server_password)) },
                    singleLine = true,
                    readOnly = busy,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = {
                        focus.clearFocus()
                        val entered = SubsonicConfig(address, user, password)
                        if (entered.isComplete && !busy) onConnect(entered)
                    }),
                )

                Spacer(Modifier.height(20.dp))

                val entered = SubsonicConfig(address, user, password)
                PrimaryButton(
                    text = if (config == null) stringResource(R.string.server_connect) else stringResource(R.string.server_connect_again),
                    modifier = Modifier.fillMaxWidth(),
                    enabled = entered.isComplete && !busy,
                ) { onConnect(entered) }

                if (config != null) {
                    Spacer(Modifier.height(12.dp))
                    SecondaryButton(
                        text = stringResource(R.string.server_sync),
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !busy,
                    ) { onSync() }
                    Spacer(Modifier.height(8.dp))
                    TextMMD(
                        stringResource(R.string.server_connected_as, config.normalisedBaseUrl, config.user),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }

                if (status != null) {
                    Spacer(Modifier.height(16.dp))
                    TextMMD(status, style = MaterialTheme.typography.labelSmall)
                }

                Spacer(Modifier.height(24.dp))

                TextMMD(
                    stringResource(
                        if (sendsPassword) R.string.server_password_note_sent else R.string.server_password_note,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                )

                if (config != null) {
                    Spacer(Modifier.weight(1f))
                    ForgetServerRow(enabled = !busy, onForget = onForget)
                }
            }
        }
    }
}

@Composable
private fun ForgetServerRow(enabled: Boolean, onForget: () -> Unit) {
    var armed by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) {
                if (armed) {
                    armed = false
                    onForget()
                } else {
                    armed = true
                }
            }
            .padding(vertical = 12.dp),
        horizontalArrangement = Arrangement.Start,
    ) {
        TextMMD(
            text = if (armed) stringResource(R.string.server_forget_armed) else stringResource(R.string.server_forget),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = if (armed) FontWeight.Bold else FontWeight.Normal,
        )
    }
}
