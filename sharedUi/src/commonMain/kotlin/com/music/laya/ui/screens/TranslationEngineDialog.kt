package com.music.laya.ui.screens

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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.music.laya.data.lyrics.TranslationEngines
import com.music.laya.data.lyrics.TranslationProvider
import com.music.laya.data.settings.AppSettings
import com.music.laya.sharedui.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * Which engine the lyrics translate button asks, and the listener's own key
 * for it. Keys are saved on Save only, are never exported, and are sent to
 * their own service and nowhere else. An engine that can't answer — no key, a
 * bad key, a quota hit — falls back to the keyless Google translation.
 */
@Composable
fun TranslationEngineDialog(onDismiss: () -> Unit) {
    var provider by remember { mutableStateOf(AppSettings.translationProvider.value) }
    var microsoftKey by remember { mutableStateOf(AppSettings.microsoftTranslatorKey.value) }
    var microsoftRegion by remember { mutableStateOf(AppSettings.microsoftTranslatorRegion.value) }
    var geminiKey by remember { mutableStateOf(AppSettings.geminiApiKey.value) }
    var geminiModel by remember { mutableStateOf(AppSettings.geminiModel.value) }
    var claudeKey by remember { mutableStateOf(AppSettings.claudeApiKey.value) }
    var claudeModel by remember { mutableStateOf(AppSettings.claudeModel.value) }
    var prompt by remember { mutableStateOf(AppSettings.translationPrompt.value) }
    var saveFailed by remember { mutableStateOf(false) }
    // Typed into since the last successful save. A shown blank can stand for a stored key that could not be read.
    var microsoftKeyEdited by remember { mutableStateOf(false) }
    var geminiKeyEdited by remember { mutableStateOf(false) }
    var claudeKeyEdited by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.translation_engine)) },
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
                        KeyField(stringResource(Res.string.translation_engine_api_key), microsoftKey) { microsoftKey = it; microsoftKeyEdited = true }
                        PlainField(stringResource(Res.string.translation_engine_region), microsoftRegion) { microsoftRegion = it }
                        Hint(stringResource(Res.string.translation_engine_microsoft_hint))
                    }
                    TranslationProvider.GEMINI -> {
                        KeyField(stringResource(Res.string.translation_engine_api_key), geminiKey) { geminiKey = it; geminiKeyEdited = true }
                        PlainField(stringResource(Res.string.translation_engine_model), geminiModel) { geminiModel = it }
                        Hint(stringResource(Res.string.translation_engine_gemini_hint))
                    }
                    TranslationProvider.CLAUDE -> {
                        KeyField(stringResource(Res.string.translation_engine_api_key), claudeKey) { claudeKey = it; claudeKeyEdited = true }
                        PlainField(stringResource(Res.string.translation_engine_model), claudeModel) { claudeModel = it }
                        Hint(stringResource(Res.string.translation_engine_claude_hint))
                    }
                }
                if (provider == TranslationProvider.GEMINI || provider == TranslationProvider.CLAUDE) {
                    OutlinedTextField(
                        value = prompt,
                        onValueChange = { prompt = it },
                        label = { Text(stringResource(Res.string.translation_engine_prompt)) },
                        placeholder = { Text(stringResource(Res.string.translation_engine_prompt_placeholder)) },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    )
                    Hint(stringResource(Res.string.translation_engine_prompt_hint))
                }
                if (provider != TranslationProvider.GOOGLE) {
                    Hint(stringResource(Res.string.translation_engine_fallback_hint))
                }
                if (saveFailed) {
                    Text(
                        text = stringResource(Res.string.something_went_wrong),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                // Only engines with changes are written; one that saved stops counting as edited, so a retry skips it.
                val normalizedMsRegion = microsoftRegion.trim()
                val normalizedGeminiModel = geminiModel.trim().ifBlank { TranslationEngines.DEFAULT_GEMINI_MODEL }
                val normalizedClaudeModel = claudeModel.trim().ifBlank { TranslationEngines.DEFAULT_CLAUDE_MODEL }
                val microsoftSaved = !microsoftKeyEdited && normalizedMsRegion == AppSettings.microsoftTranslatorRegion.value ||
                    AppSettings.setMicrosoftTranslator(microsoftKey, microsoftRegion, microsoftKeyEdited)
                        .also { if (it) microsoftKeyEdited = false }
                val geminiSaved = !geminiKeyEdited && normalizedGeminiModel == AppSettings.geminiModel.value ||
                    AppSettings.setGemini(geminiKey, geminiModel, geminiKeyEdited)
                        .also { if (it) geminiKeyEdited = false }
                val claudeSaved = !claudeKeyEdited && normalizedClaudeModel == AppSettings.claudeModel.value ||
                    AppSettings.setClaude(claudeKey, claudeModel, claudeKeyEdited)
                        .also { if (it) claudeKeyEdited = false }
                saveFailed = !(microsoftSaved && geminiSaved && claudeSaved)
                if (saveFailed) return@TextButton
                AppSettings.setTranslationPrompt(prompt)
                AppSettings.setTranslationProvider(provider)
                onDismiss()
            }) { Text(stringResource(Res.string.save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(Res.string.cancel)) }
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
