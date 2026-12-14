package com.streambox.tvonline

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun OnlineTranslatorScreen(onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val clipboardManager = LocalClipboardManager.current
    var inputText by remember { mutableStateOf("") }
    var translatedText by remember { mutableStateOf("") }
    var sourceLanguage by remember { mutableStateOf(TranslationLanguage.RUSSIAN) }
    var targetLanguage by remember { mutableStateOf(TranslationLanguage.ENGLISH) }
    var isTranslating by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF090D16))
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = onBack) {
                Text("← Назад")
            }
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = "Онлайн-переводчик",
                color = Color.White,
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.titleLarge
            )
        }

        Text(
            text = "Перевод текста между популярными языками",
            color = Color(0xFFCBD5E1),
            style = MaterialTheme.typography.bodyMedium
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LanguageSelector(
                label = "С",
                selectedLanguage = sourceLanguage,
                enabled = !isTranslating,
                onSelect = {
                    sourceLanguage = it
                    translatedText = ""
                    status = null
                },
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(
                onClick = {
                    val previousSource = sourceLanguage
                    sourceLanguage = targetLanguage
                    targetLanguage = previousSource
                    translatedText = ""
                    status = null
                },
                enabled = !isTranslating,
                modifier = Modifier.width(52.dp)
            ) {
                Text("⇄")
            }
            LanguageSelector(
                label = "На",
                selectedLanguage = targetLanguage,
                enabled = !isTranslating,
                onSelect = {
                    targetLanguage = it
                    translatedText = ""
                    status = null
                },
                modifier = Modifier.weight(1f)
            )
        }

        OutlinedTextField(
            value = inputText,
            onValueChange = { value ->
                inputText = value.take(MAX_TRANSLATION_CHARACTERS)
                translatedText = ""
                status = null
            },
            enabled = !isTranslating,
            label = { Text("Исходный текст") },
            placeholder = { Text("Введите или вставьте текст") },
            supportingText = { Text("${inputText.length}/$MAX_TRANSLATION_CHARACTERS символов") },
            minLines = 4,
            maxLines = 8,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 150.dp)
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (inputText.isNotEmpty() && !isTranslating) {
                TextButton(onClick = {
                    inputText = ""
                    translatedText = ""
                    status = null
                }) {
                    Text("Очистить")
                }
            }
            Button(
                onClick = {
                    val textToTranslate = inputText.trim()
                    val source = sourceLanguage
                    val target = targetLanguage
                    if (source == target) {
                        translatedText = ""
                        status = "Выберите разные исходный и целевой языки."
                        statusIsError = true
                    } else {
                        isTranslating = true
                        translatedText = ""
                        status = "Выполняется онлайн-перевод..."
                        statusIsError = false
                        scope.launch {
                            try {
                                translatedText = withContext(Dispatchers.IO) {
                                    OnlineTranslator.translate(textToTranslate, source, target)
                                }
                                status = "Перевод готов."
                                statusIsError = false
                            } catch (_: Exception) {
                                status = "Не удалось перевести. Проверьте интернет или попробуйте позже."
                                statusIsError = true
                            } finally {
                                isTranslating = false
                            }
                        }
                    }
                },
                enabled = inputText.isNotBlank() && !isTranslating
            ) {
                if (isTranslating) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        color = Color.White,
                        strokeWidth = 2.dp
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                }
                Text(if (isTranslating) "Перевод..." else "Перевести")
            }
        }

        status?.let { message ->
            Text(
                text = message,
                color = if (statusIsError) Color(0xFFFCA5A5) else Color(0xFF38BDF8),
                style = MaterialTheme.typography.bodySmall
            )
        }

        if (translatedText.isNotBlank()) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Перевод",
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold,
                            style = MaterialTheme.typography.titleSmall
                        )
                        TextButton(onClick = {
                            clipboardManager.setText(AnnotatedString(translatedText))
                            status = "Перевод скопирован."
                            statusIsError = false
                        }) {
                            Text("Копировать")
                        }
                    }
                    SelectionContainer {
                        Text(
                            text = translatedText,
                            color = Color(0xFFE2E8F0),
                            style = MaterialTheme.typography.bodyLarge
                        )
                    }
                }
            }
        }

        Text(
            text = "Перевод выполняется сервисом MyMemory онлайн. Введённый текст отправляется внешнему сервису — не вводите пароли и конфиденциальные данные.",
            color = Color(0xFF94A3B8),
            style = MaterialTheme.typography.bodySmall
        )
    }
}

@Composable
private fun LanguageSelector(
    label: String,
    selectedLanguage: TranslationLanguage,
    enabled: Boolean,
    onSelect: (TranslationLanguage) -> Unit,
    modifier: Modifier = Modifier
) {
    var expanded by remember { mutableStateOf(false) }

    Box(modifier = modifier) {
        OutlinedButton(
            onClick = { expanded = true },
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = "$label: ${selectedLanguage.label}",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            TranslationLanguage.values().forEach { language ->
                DropdownMenuItem(
                    text = { Text(language.label) },
                    onClick = {
                        onSelect(language)
                        expanded = false
                    }
                )
            }
        }
    }
}
