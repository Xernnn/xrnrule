package com.xern.xrnrule.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.xern.xrnrule.app.ui.theme.DataColor
import com.xern.xrnrule.app.ui.theme.XrnruleTheme
import com.xern.xrnrule.domain.Block

/**
 * Shown over the system Settings app while a HARDCORE block is armed — the
 * only way past it is the app password or backing out to the home screen. Shares the same
 * theme/layout language as [BlockOverlayContent] since it's the same kind of surface: a plain,
 * unavoidable overlay.
 */
@Composable
fun PasswordGateContent(error: String?, onSubmit: (String) -> Unit, onCancel: () -> Unit) {
    XrnruleTheme {
        var input by remember { mutableStateOf("") }
        Column(
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                "Settings locked",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(Modifier.height(24.dp))
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                label = { Text("Password") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                singleLine = true,
                isError = error != null,
                modifier = Modifier.fillMaxWidth(),
            )
            if (error != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    error,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            Spacer(Modifier.height(16.dp))
            Button(onClick = { onSubmit(input) }, modifier = Modifier.fillMaxWidth()) {
                Text("Unlock")
            }
            TextButton(onClick = onCancel) { Text("Back to Home") }
        }
    }
}

/**
 * Shown over Settings while a block is locked (SettingsGate): the 60 s wait of a loosening, then
 * Go ahead. [leftMs] is read on every tick; [blocks] are the locked ones, as their dots and names.
 */
@Composable
fun SettingsWaitContent(blocks: List<Block>, leftMs: () -> Long, onGoAhead: () -> Unit, onCancel: () -> Unit) {
    XrnruleTheme {
        rememberTicker(250)
        // The wait starts over when the screen goes off, so it stays on until it's done.
        val view = LocalView.current
        val counting = leftMs() > 0
        DisposableEffect(view, counting) {
            view.keepScreenOn = counting
            onDispose { view.keepScreenOn = false }
        }
        Box(
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            LoosenWait(
                title = "Open Settings?",
                detail = "Locked: ${blocks.joinToString { it.name }}.",
                chips = blocks.map { it.name to blockColor(blocks, it.id) },
                color = DataColor,
                leftMs = leftMs(),
                usePassword = false,
                onGoAhead = onGoAhead,
                onCancel = onCancel,
            )
        }
    }
}
