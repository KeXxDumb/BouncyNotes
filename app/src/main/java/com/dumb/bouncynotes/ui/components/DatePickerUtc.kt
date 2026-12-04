package com.dumb.bouncynotes.ui.components

import java.util.Calendar
import java.util.TimeZone

// El DatePicker de Material3 trabaja SIEMPRE en UTC: recibe y devuelve
// "medianoche UTC del día". Si se mezcla tal cual con la hora local, el día
// puede correrse uno para atrás (bug ya ocurrido en esta app). Estas dos
// funciones son el único punto donde se convierte entre los dos mundos, y las
// comparten el selector de recordatorios y el de caducidad al compartir.

internal fun utcMidnightOfLocalDay(millis: Long): Long {
    val local = Calendar.getInstance().apply { timeInMillis = millis }
    return Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
        clear()
        set(local.get(Calendar.YEAR), local.get(Calendar.MONTH), local.get(Calendar.DAY_OF_MONTH))
    }.timeInMillis
}

internal fun localDayFromUtcMidnight(utcMillis: Long): Long {
    val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = utcMillis }
    return Calendar.getInstance().apply {
        clear()
        set(utc.get(Calendar.YEAR), utc.get(Calendar.MONTH), utc.get(Calendar.DAY_OF_MONTH))
    }.timeInMillis
}
