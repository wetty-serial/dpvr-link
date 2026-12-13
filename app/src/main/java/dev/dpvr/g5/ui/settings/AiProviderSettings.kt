package dev.dpvr.g5.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.dpvr.g5.R
import dev.dpvr.g5.core.AiProvider
import dev.dpvr.g5.core.SettingsRepository
import dev.dpvr.g5.ui.LocalSnackbarHostState
import dev.dpvr.g5.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

private data class OpenAiPreset(val name: String, val url: String, val model: String)

/** よく使う OpenAI 互換の接続先（名前・URL・既定モデル）。 */
private val OPENAI_PRESETS = listOf(
    OpenAiPreset("OpenAI", "https://api.openai.com/v1", "gpt-4o-mini"),
    OpenAiPreset("Gemini", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.5-flash"),
    OpenAiPreset("OpenRouter", "https://openrouter.ai/api/v1", "openai/gpt-4o-mini"),
)

private val MODEL_ID_REGEX = Regex("\"id\"\\s*:")
private val testHttpClient by lazy {
    OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build()
}

/**
 * AI 設定。接続先は OpenAI 互換 API（誰でも）と Hermes（上級者向けスイッチ ON のときだけ選べる）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiSettingsScreen(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val repository = remember { SettingsRepository.get(context) }
    val settings by repository.settings.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val provider = settings.effectiveAiProvider

    Column(modifier.fillMaxSize()) {
        if (settings.advancedEnabled) {
            SingleChoiceSegmentedButtonRow(
                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.sm),
            ) {
                AiProvider.entries.forEachIndexed { i, p ->
                    SegmentedButton(
                        selected = provider == p,
                        onClick = { scope.launch { repository.setAiProvider(p) } },
                        shape = SegmentedButtonDefaults.itemShape(i, AiProvider.entries.size),
                        label = {
                            Text(stringResource(if (p == AiProvider.OPENAI) R.string.ai_provider_openai else R.string.ai_provider_hermes))
                        },
                    )
                }
            }
        }
        when (provider) {
            AiProvider.HERMES -> HermesSettingsSection(Modifier.weight(1f))
            AiProvider.OPENAI -> OpenAiSettingsSection(Modifier.weight(1f))
        }
    }
}

@Composable
private fun OpenAiSettingsSection(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val repository = remember { SettingsRepository.get(context) }
    val settings by repository.settings.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snackbar = LocalSnackbarHostState.current
    val saved = stringResource(R.string.settings_saved)

    var url by rememberSaveable(settings.openAiBaseUrl) { mutableStateOf(settings.openAiBaseUrl) }
    var key by rememberSaveable(settings.openAiKey) { mutableStateOf(settings.openAiKey) }
    var model by rememberSaveable(settings.openAiModel) { mutableStateOf(settings.openAiModel) }
    var stt by rememberSaveable(settings.openAiSttModel) { mutableStateOf(settings.openAiSttModel) }
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    val dirty = url.trim() != settings.openAiBaseUrl || key.trim() != settings.openAiKey ||
        model.trim() != settings.openAiModel || stt.trim() != settings.openAiSttModel

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = Spacing.lg)) {
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(vertical = Spacing.sm),
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        ) {
            OPENAI_PRESETS.forEach { preset ->
                AssistChip(onClick = { url = preset.url; model = preset.model }, label = { Text(preset.name) })
            }
        }
        OutlinedTextField(
            value = url, onValueChange = { url = it },
            label = { Text(stringResource(R.string.settings_ai_url)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = key, onValueChange = { key = it },
            label = { Text(stringResource(R.string.ai_openai_key)) },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth().padding(top = Spacing.sm),
        )
        OutlinedTextField(
            value = model, onValueChange = { model = it },
            label = { Text(stringResource(R.string.ai_openai_model)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = Spacing.sm),
        )
        OutlinedTextField(
            value = stt, onValueChange = { stt = it },
            label = { Text(stringResource(R.string.ai_openai_stt_model)) },
            supportingText = { Text(stringResource(R.string.ai_openai_stt_hint)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = Spacing.sm),
        )
        Row(Modifier.padding(top = Spacing.lg), horizontalArrangement = Arrangement.spacedBy(Spacing.md)) {
            Button(
                enabled = dirty && !testing,
                onClick = {
                    scope.launch {
                        repository.setOpenAi(url.trim(), key.trim(), model.trim(), stt.trim())
                        snackbar.showSnackbar(saved)
                    }
                },
            ) { Text(stringResource(R.string.settings_save)) }
            OutlinedButton(
                enabled = url.isNotBlank() && !testing,
                onClick = {
                    testing = true
                    result = null
                    scope.launch {
                        try {
                            result = testOpenAi(url.trim(), key.trim())
                        } finally {
                            testing = false
                        }
                    }
                },
            ) { Text(stringResource(if (testing) R.string.settings_ai_testing else R.string.settings_ai_test)) }
        }
        result?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = Spacing.md))
        }
        Text(
            stringResource(R.string.ai_openai_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = Spacing.lg, bottom = Spacing.xl),
        )
    }
}

/** `GET {base}/models` で疎通確認。成功ならモデル数、失敗なら HTTP コードと本文先頭を返す。 */
private suspend fun testOpenAi(baseUrl: String, key: String): String = withContext(Dispatchers.IO) {
    runCatching {
        val req = Request.Builder().url(baseUrl.trimEnd('/') + "/models").apply {
            if (key.isNotBlank()) header("Authorization", "Bearer $key")
        }.build()
        testHttpClient.newCall(req).execute().use { res ->
            val body = res.body?.string().orEmpty()
            if (res.isSuccessful) {
                val n = MODEL_ID_REGEX.findAll(body).count()
                "接続成功（モデル $n 件）"
            } else {
                "接続失敗 HTTP ${res.code}: ${body.take(200)}"
            }
        }
    }.getOrElse { "接続失敗: ${it.message}" }
}
