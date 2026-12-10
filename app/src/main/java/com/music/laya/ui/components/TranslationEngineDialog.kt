package com.music.laya.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.laya.R
import com.music.laya.data.lyrics.TranslationProvider
import com.music.laya.data.settings.AppSettings

/**
 * Which engine the lyrics translate button asks, and the listener's own key
 * for it. Keys are saved on Save only, are never exported, and are sent to
 * their own service and nowhere else. An engine that can't answer — no key, a
 * bad key, a quota hit — falls back to the keyless Google translation.
 */
@Composable
fun TranslationEngineDialog(onDismiss: () -> Unit) {
    val savedProvider by AppSettings.translationProvider.collectAsStateWithLifecycle()
    var provider by remember { mutableStateOf(savedProvider) }
    var microsoftKey by remember { mutableStateOf(AppSettings.microsoftTranslatorKey.value) }
    var microsoftRegion by remember { mutableStateOf(AppSettings.microsoftTranslatorRegion.value) }
    var geminiKey by remember { mutableStateOf(AppSettings.geminiApiKey.value) }
    var geminiModel by remember { mutableStateOf(AppSettings.geminiModel.value) }
    var claudeKey by remember { mutableStateOf(AppSettings.claudeApiKey.value) }
    var claudeModel by remember { mutableStateOf(AppSettings.claudeModel.value) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.translation_engine)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                TranslationProvider.entries.forEach { option ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { provider = option }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = provider == option, onClick = { provider = option })
                        Text(option.label, style = MaterialTheme.typography.bodyLarge)
                    }
                }
                when (provider) {
                    TranslationProvider.GOOGLE -> Unit
                    TranslationProvider.MICROSOFT -> {
                        KeyField(stringResource(R.string.translation_engine_api_key), microsoftKey) { microsoftKey = it }
                        PlainField(stringResource(R.string.translation_engine_region), microsoftRegion) { microsoftRegion = it }
                        Hint(stringResource(R.string.translation_engine_microsoft_hint))
                    }
                    TranslationProvider.GEMINI -> {
                        KeyField(stringResource(R.string.translation_engine_api_key), geminiKey) { geminiKey = it }
                        PlainField(stringResource(R.string.translation_engine_model), geminiModel) { geminiModel = it }
                        Hint(stringResource(R.string.translation_engine_gemini_hint))
                    }
                    TranslationProvider.CLAUDE -> {
                        KeyField(stringResource(R.string.translation_engine_api_key), claudeKey) { claudeKey = it }
                        PlainField(stringResource(R.string.translation_engine_model), claudeModel) { claudeModel = it }
                        Hint(stringResource(R.string.translation_engine_claude_hint))
                    }
                }
                if (provider != TranslationProvider.GOOGLE) {
                    Hint(stringResource(R.string.translation_engine_fallback_hint))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                AppSettings.setMicrosoftTranslator(microsoftKey, microsoftRegion)
                AppSettings.setGemini(geminiKey, geminiModel)
                AppSettings.setClaude(claudeKey, claudeModel)
                AppSettings.setTranslationProvider(provider)
                onDismiss()
            }) { Text(stringResource(R.string.save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}

@Composable
private fun KeyField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    )
}

@Composable
private fun PlainField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
    )
}

@Composable
private fun Hint(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
        modifier = Modifier.padding(top = 8.dp),
    )
}
