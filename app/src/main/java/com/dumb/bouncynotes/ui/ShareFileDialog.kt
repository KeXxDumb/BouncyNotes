package com.dumb.bouncynotes.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.dumb.bouncynotes.data.Note
import com.dumb.bouncynotes.data.ShareFileManager
import com.dumb.bouncynotes.ui.components.localDayFromUtcMidnight
import com.dumb.bouncynotes.ui.components.utcMidnightOfLocalDay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShareFileDialog(
    notes: List<Note>,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var useExpiry by remember { mutableStateOf(false) }
    var expiresAt by remember { mutableStateOf<Long?>(null) }
    // Día local (medianoche) elegido en el calendario. La hora se aplica
    // recién al aceptar el selector de hora.
    var pickedDate by remember { mutableStateOf<Long?>(null) }
    var showDatePicker by remember { mutableStateOf(false) }
    var showTimePicker by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var isCreating by remember { mutableStateOf(false) }

    // El DatePicker de Material3 trabaja en UTC: se le pasa/lee "medianoche
    // UTC del día", nunca la medianoche local. Ver DatePickerUtc.kt.
    val todayUtc = remember { utcMidnightOfLocalDay(System.currentTimeMillis()) }
    val datePickerState = rememberDatePickerState(initialSelectedDateMillis = todayUtc)
    val timePickerState = rememberTimePickerState()

    val dateText = expiresAt?.let {
        SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date(it))
    } ?: "Sin fecha límite"

    // Se usa AlertDialog + DatePicker/TimePicker en vez de DatePickerDialog /
    // TimePickerDialog: la firma de esos últimos cambió entre versiones de
    // Material 3 (algunas no tienen parámetro `title`), y este proyecto está
    // fijado a una versión concreta. AlertDialog es estable.
    if (showDatePicker) {
        AlertDialog(
            onDismissRequest = { showDatePicker = false },
            title = { Text("Elegir fecha") },
            text = { DatePicker(state = datePickerState) },
            confirmButton = {
                TextButton(
                    enabled = datePickerState.selectedDateMillis != null,
                    onClick = {
                        // selectedDateMillis es medianoche UTC; se convierte a
                        // medianoche LOCAL antes de mezclarla con hora/minuto.
                        pickedDate = datePickerState.selectedDateMillis
                            ?.let { localDayFromUtcMidnight(it) }
                        showDatePicker = false
                        if (pickedDate != null) showTimePicker = true
                    }
                ) { Text("Aceptar") }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) { Text("Cancelar") }
            }
        )
    }

    if (showTimePicker) {
        AlertDialog(
            onDismissRequest = { showTimePicker = false },
            title = { Text("Elegir hora") },
            text = { TimePicker(state = timePickerState) },
            confirmButton = {
                TextButton(onClick = {
                    val cal = Calendar.getInstance().apply {
                        timeInMillis = pickedDate ?: System.currentTimeMillis()
                        set(Calendar.HOUR_OF_DAY, timePickerState.hour)
                        set(Calendar.MINUTE, timePickerState.minute)
                        set(Calendar.SECOND, 0)
                        set(Calendar.MILLISECOND, 0)
                    }
                    expiresAt = cal.timeInMillis
                    error = null
                    showTimePicker = false
                }) { Text("Aceptar") }
            },
            dismissButton = {
                TextButton(onClick = { showTimePicker = false }) { Text("Cancelar") }
            }
        )
    }

    AlertDialog(
        onDismissRequest = { if (!isCreating) onDismiss() },
        title = { Text("Compartir archivo .bnotes") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Se guardarán ${notes.size} nota(s) en un archivo cifrado " +
                        "que se puede compartir y abrir con BouncyNotes."
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Poner fecha límite", modifier = Modifier.fillMaxWidth(0.75f))
                    Switch(
                        checked = useExpiry,
                        enabled = !isCreating,
                        onCheckedChange = { enabled ->
                            useExpiry = enabled
                            if (!enabled) expiresAt = null
                        }
                    )
                }
                if (useExpiry) {
                    Button(
                        enabled = !isCreating,
                        onClick = { showDatePicker = true }
                    ) {
                        Text(if (expiresAt == null) "Elegir fecha y hora" else "Cambiar: $dateText")
                    }
                    Text(
                        "Al llegar esa hora las notas se eliminan y el archivo deja de abrirse.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !isCreating,
                onClick = {
                    val limit = expiresAt
                    if (useExpiry && (limit == null || limit <= System.currentTimeMillis())) {
                        error = "Elegí una fecha y hora futura."
                        return@TextButton
                    }

                    error = null
                    isCreating = true
                    scope.launch {
                        val outcome = try {
                            Result.success(
                                withContext(Dispatchers.IO) {
                                    // Crear y cifrar en segundo plano: con
                                    // fotos/videos esto puede tardar y antes
                                    // se hacía en el hilo principal.
                                    val file = ShareFileManager.createFile(
                                        context = context,
                                        notes = notes,
                                        expiresAt = if (useExpiry) limit else null
                                    ) ?: throw IllegalStateException("No se pudo crear el archivo.")
                                    file to ShareFileManager.uriFor(context, file)
                                }
                            )
                        } catch (e: CancellationException) {
                            // El diálogo se cerró mientras se creaba: no hay
                            // nada que mostrar ni que compartir.
                            return@launch
                        } catch (t: Throwable) {
                            Result.failure(t)
                        }

                        isCreating = false
                        outcome.fold(
                            onSuccess = { (_, uri) ->
                                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                    type = ShareFileManager.MIME_TYPE
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    putExtra(Intent.EXTRA_SUBJECT, "Notas de BouncyNotes")
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                val launched = runCatching {
                                    val chooser = Intent.createChooser(sendIntent, "Compartir notas").apply {
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    context.startActivity(chooser)
                                }
                                if (launched.isSuccess) {
                                    onDismiss()
                                } else {
                                    error = "No hay ninguna app disponible para compartir el archivo."
                                }
                            },
                            onFailure = { t ->
                                error = when (t) {
                                    is OutOfMemoryError -> "La nota es demasiado grande para compartirla."
                                    else -> "No se pudo compartir el archivo: ${t.message ?: "error desconocido"}"
                                }
                            }
                        )
                    }
                }
            ) {
                Text(if (isCreating) "Creando…" else "Crear y compartir")
            }
        },
        dismissButton = {
            TextButton(
                enabled = !isCreating,
                onClick = onDismiss
            ) { Text("Cancelar") }
        }
    )
}
