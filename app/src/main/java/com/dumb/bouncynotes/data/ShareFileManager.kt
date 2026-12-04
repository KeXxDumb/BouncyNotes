package com.dumb.bouncynotes.data

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Base64InputStream
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.crypto.Cipher
import javax.crypto.CipherOutputStream
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// Formato de archivo propio de la app: .bnotes.
//
// Estructura del archivo (binario):
//   "BNOT1" (5 bytes) | versión (1 byte) | tamaño del IV (1 byte) | IV (12 bytes)
//   | contenido cifrado (AES-256-GCM, tag de 128 bits al final)
//
// Versión 2 (la que se usa cuando la nota tiene medios): el contenido
// descifrado es un ZIP con
//   - notes.json: notas + fecha límite ABSOLUTA (epoch millis)
//   - media/<nombre>: imágenes/videos tal cual, uno por entrada
//
// Se usa ZIP y no un JSON gigante con base64 a propósito: así una nota con
// fotos o videos se escribe y se lee "de a pedazos", sin mantener el archivo
// entero (ni su base64, que ocupa ~33% más) en memoria. Ese era el motivo de
// los OutOfMemoryError al compartir una nota con medios.
//
// Versión 1: JSON (con los medios embebidos en base64 en los archivos viejos).
// Se sigue escribiendo cuando la nota NO tiene medios, para que las versiones
// anteriores de la app puedan abrir esos archivos; al leer se aceptan las dos
// versiones.
//
// La fecha límite se guarda en el momento de compartir, no cuando el receptor
// abre el archivo.
//
// "Encriptado simple" a propósito: la clave se deriva de una frase fija que
// vive en la app. Sirve para que el archivo no sea legible a simple vista y
// para detectar modificaciones (GCM autentica el contenido), PERO no protege
// contra alguien que extraiga la clave del APK. Si en el futuro se quiere
// secreto real, lo correcto sería pedir una contraseña al que envía y
// derivar la clave con PBKDF2/Argon2.
object ShareFileManager {

    const val MIME_TYPE = "application/x-bouncynotes"
    const val EXTENSION = "bnotes"

    private const val MAGIC = "BNOT1"
    private const val FORMAT_VERSION = 2
    private const val LEGACY_FORMAT_VERSION = 1
    private const val IV_LENGTH = 12
    private const val TAG_LENGTH_BITS = 128
    private const val PASSPHRASE = "BouncyNotes.ShareFile.v1"

    private const val ZIP_NOTES_ENTRY = "notes.json"
    private const val ZIP_MEDIA_PREFIX = "media/"
    private const val COPY_BUFFER_SIZE = 64 * 1024

    // Límites defensivos al importar: un archivo .bnotes puede venir de
    // cualquier lado (la clave es conocida), así que no confiamos en sus
    // tamaños. Los videos propios ya están limitados a 25 MB al insertarse.
    private const val MAX_NOTES_JSON_BYTES = 16L * 1024 * 1024
    private const val MAX_MEDIA_ENTRY_BYTES = 64L * 1024 * 1024
    private const val MAX_MEDIA_TOTAL_BYTES = 256L * 1024 * 1024
    private const val MAX_MEDIA_ENTRIES = 200

    private val key: SecretKeySpec by lazy {
        val digest = MessageDigest.getInstance("SHA-256").digest(PASSPHRASE.toByteArray(Charsets.UTF_8))
        SecretKeySpec(digest, "AES")
    }

    data class Payload(
        val createdAt: Long,
        val expiresAt: Long?,
        val notes: List<Note>,
        /** Medios ya extraídos a una carpeta temporal; los borra prepareForImport. */
        val media: Map<String, File>
    )

    sealed class ReadResult {
        data class Success(val payload: Payload) : ReadResult()
        object Expired : ReadResult()
        object Invalid : ReadResult()
    }

    fun createFile(context: Context, notes: List<Note>, expiresAt: Long?): File? {
        val root = File(context.cacheDir, "share_files").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val file = File(root, "bouncynotes_$stamp.$EXTENSION")

        return try {
            val mediaNames = notes.flatMap { extractImageFileNames(it.content) }.distinct()
            val imagesDir = ImageStorage.imagesDir(context)

            val notesArray = JSONArray()
            notes.forEach { notesArray.put(BackupManager.noteToJson(it)) }

            val iv = ByteArray(IV_LENGTH).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_LENGTH_BITS, iv))

            // Solo los medios que de verdad existen en disco; si no hay
            // ninguno, el archivo se escribe en el formato 1 (JSON), que las
            // versiones anteriores de la app también saben abrir.
            val mediaFiles = mediaNames.mapNotNull { rawName ->
                val safeName = safeMediaName(rawName) ?: return@mapNotNull null
                val mediaFile = File(imagesDir, rawName)
                if (mediaFile.isFile) safeName to mediaFile else null
            }

            if (mediaFiles.isEmpty()) {
                val json = JSONObject().apply {
                    put("format", LEGACY_FORMAT_VERSION)
                    put("createdAt", System.currentTimeMillis())
                    put("expiresAt", expiresAt ?: JSONObject.NULL)
                    put("notes", notesArray)
                }
                file.outputStream().use { out ->
                    out.write(MAGIC.toByteArray(Charsets.US_ASCII))
                    out.write(LEGACY_FORMAT_VERSION)
                    out.write(iv.size)
                    out.write(iv)
                    out.write(cipher.doFinal(json.toString().toByteArray(Charsets.UTF_8)))
                }
            } else {
                // notes.json es chico: las notas en sí nunca están en base64.
                // Los medios van como entradas del ZIP y se copian en
                // streaming, para no cargar fotos/videos enteros en memoria.
                val json = JSONObject().apply {
                    put("format", FORMAT_VERSION)
                    put("createdAt", System.currentTimeMillis())
                    put("expiresAt", expiresAt ?: JSONObject.NULL)
                    put("notes", notesArray)
                }.toString()

                file.outputStream().use { fileOut ->
                    fileOut.write(MAGIC.toByteArray(Charsets.US_ASCII))
                    fileOut.write(FORMAT_VERSION)
                    fileOut.write(iv.size)
                    fileOut.write(iv)

                    CipherOutputStream(fileOut, cipher).use { cipherOut ->
                        ZipOutputStream(BufferedOutputStream(cipherOut)).use { zip ->
                            // Los medios ya vienen comprimidos (JPG/PNG/GIF/MP4):
                            // deflate solo gastaría CPU. El JSON tampoco necesita.
                            zip.setLevel(Deflater.NO_COMPRESSION)

                            zip.putNextEntry(ZipEntry(ZIP_NOTES_ENTRY))
                            zip.write(json.toByteArray(Charsets.UTF_8))
                            zip.closeEntry()

                            mediaFiles.forEach { (safeName, mediaFile) ->
                                zip.putNextEntry(ZipEntry(ZIP_MEDIA_PREFIX + safeName))
                                mediaFile.inputStream().use { it.copyTo(zip, COPY_BUFFER_SIZE) }
                                zip.closeEntry()
                            }
                        }
                    }
                }
            }
            file
        } catch (t: Throwable) {
            file.delete()
            // El OutOfMemoryError se deja subir para que la pantalla pueda
            // mostrar "la nota es demasiado grande" en vez de un error
            // genérico (o, peor, tumbar la app).
            if (t is OutOfMemoryError) throw t
            null
        }
    }

    fun uriFor(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

    fun read(context: Context, uri: Uri): ReadResult {
        val result = try {
            val input = context.contentResolver.openInputStream(uri) ?: return ReadResult.Invalid
            input.use { fileIn ->
                val header = ByteArray(MAGIC.length + 2)
                fileIn.readFully(header)
                if (String(header, 0, MAGIC.length, Charsets.US_ASCII) != MAGIC) {
                    return ReadResult.Invalid
                }

                val version = header[MAGIC.length].toInt() and 0xFF
                val ivLength = header[MAGIC.length + 1].toInt() and 0xFF
                if (ivLength != IV_LENGTH) return ReadResult.Invalid

                val iv = ByteArray(ivLength)
                fileIn.readFully(iv)

                when (version) {
                    LEGACY_FORMAT_VERSION -> readLegacyJson(context, fileIn, iv)
                    FORMAT_VERSION -> readZip(context, fileIn, iv)
                    else -> ReadResult.Invalid
                }
            }
        } catch (t: Throwable) {
            // Un archivo corrupto o demasiado grande no debe tumbar la app:
            // se informa como inválido y se sigue.
            ReadResult.Invalid
        }

        // Si el archivo ya caducó, borramos la copia si está en nuestro caché
        // (flujo "Compartir" -> "Abrir con" local). El contenido nunca se
        // devuelve antes de esta comprobación.
        if (result is ReadResult.Expired) deleteLocalCopyIfPossible(context, uri)
        return result
    }

    // --- Lectura del formato viejo (v1, JSON con base64) ---------------------
    private fun readLegacyJson(context: Context, fileIn: InputStream, iv: ByteArray): ReadResult {
        // Formato viejo: no hay otra opción que tener el JSON entero en
        // memoria, pero al menos cada medio se decodea en streaming a disco.
        val cipherText = fileIn.readBytes()
        if (cipherText.size <= TAG_LENGTH_BITS / 8) return ReadResult.Invalid

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_LENGTH_BITS, iv))
        val json = JSONObject(String(cipher.doFinal(cipherText), Charsets.UTF_8))
        if (json.optInt("format", -1) != LEGACY_FORMAT_VERSION) return ReadResult.Invalid

        val expiresAt = if (json.isNull("expiresAt")) null else json.optLong("expiresAt")
        if (expiresAt != null && System.currentTimeMillis() >= expiresAt) return ReadResult.Expired

        val notesArray = json.optJSONArray("notes") ?: return ReadResult.Invalid
        val notes = mutableListOf<Note>()
        for (i in 0 until notesArray.length()) {
            notes.add(BackupManager.jsonToNote(notesArray.getJSONObject(i)))
        }

        val media = mutableMapOf<String, File>()
        var mediaRoot: File? = null
        try {
            json.optJSONObject("media")?.let { mediaObj ->
                val keys = mediaObj.keys()
                while (keys.hasNext()) {
                    val rawName = keys.next()
                    val name = safeMediaName(rawName)
                        ?: throw IllegalArgumentException("Nombre de medio inválido")
                    val dir = mediaRoot ?: newMediaTempDir(context).also { mediaRoot = it }
                    val target = File(dir, name)
                    media[name] = target
                    val base64 = mediaObj.getString(rawName)
                    Base64InputStream(
                        ByteArrayInputStream(base64.toByteArray(Charsets.US_ASCII)),
                        Base64.NO_WRAP
                    ).use { encoded ->
                        target.outputStream().use { output -> encoded.copyTo(output, COPY_BUFFER_SIZE) }
                    }
                }
            }
        } catch (t: Throwable) {
            deleteTempMedia(media.values)
            return ReadResult.Invalid
        }

        return ReadResult.Success(
            Payload(
                createdAt = json.optLong("createdAt", System.currentTimeMillis()),
                expiresAt = expiresAt,
                notes = notes,
                media = media
            )
        )
    }

    // --- Lectura del formato actual (v2, ZIP cifrado) ------------------------
    private fun readZip(context: Context, fileIn: InputStream, iv: ByteArray): ReadResult {
        val tempZip = File(newMediaBaseDir(context), "in_${UUID.randomUUID()}.zip")
        try {
            // Descifrado en streaming a un ZIP temporal. Se usa
            // cipher.update/doFinal a mano (en vez de CipherInputStream)
            // porque CipherInputStream se traga los errores de tag GCM; acá
            // doFinal() lanza si el archivo fue modificado.
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_LENGTH_BITS, iv))
            tempZip.outputStream().use { out ->
                val buffer = ByteArray(COPY_BUFFER_SIZE)
                while (true) {
                    val read = fileIn.read(buffer)
                    if (read < 0) {
                        out.write(cipher.doFinal())
                        break
                    }
                    val chunk = cipher.update(buffer, 0, read)
                    if (chunk != null && chunk.isNotEmpty()) out.write(chunk)
                }
            }

            // Primera pasada: solo notes.json, para comprobar la caducidad
            // ANTES de extraer medios.
            val json = readZipNotes(tempZip) ?: return ReadResult.Invalid
            if (json.optInt("format", -1) != FORMAT_VERSION) return ReadResult.Invalid

            val expiresAt = if (json.isNull("expiresAt")) null else json.optLong("expiresAt")
            if (expiresAt != null && System.currentTimeMillis() >= expiresAt) {
                return ReadResult.Expired
            }

            val notesArray = json.optJSONArray("notes") ?: return ReadResult.Invalid
            val notes = mutableListOf<Note>()
            for (i in 0 until notesArray.length()) {
                notes.add(BackupManager.jsonToNote(notesArray.getJSONObject(i)))
            }

            val media = extractZipMedia(context, tempZip)
            return ReadResult.Success(
                Payload(
                    createdAt = json.optLong("createdAt", System.currentTimeMillis()),
                    expiresAt = expiresAt,
                    notes = notes,
                    media = media
                )
            )
        } catch (t: Throwable) {
            return ReadResult.Invalid
        } finally {
            runCatching { tempZip.delete() }
        }
    }

    private fun readZipNotes(zipFile: File): JSONObject? {
        ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && entry.name == ZIP_NOTES_ENTRY) {
                    val bytes = ByteArrayOutputStream()
                    val copied = copyLimited(zip, bytes, MAX_NOTES_JSON_BYTES) ?: return null
                    if (copied == 0L) return null
                    return JSONObject(String(bytes.toByteArray(), Charsets.UTF_8))
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return null
    }

    private fun extractZipMedia(context: Context, zipFile: File): Map<String, File> {
        val media = mutableMapOf<String, File>()
        var mediaRoot: File? = null
        try {
            ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
                var entry = zip.nextEntry
                var count = 0
                var total = 0L
                while (entry != null) {
                    if (!entry.isDirectory && entry.name.startsWith(ZIP_MEDIA_PREFIX)) {
                        val rawName = entry.name.removePrefix(ZIP_MEDIA_PREFIX)
                        val name = safeMediaName(rawName)
                            ?: throw IllegalArgumentException("Nombre de medio inválido")
                        if (count >= MAX_MEDIA_ENTRIES) {
                            throw IllegalArgumentException("Demasiados medios")
                        }

                        val dir = mediaRoot ?: newMediaTempDir(context).also { mediaRoot = it }
                        val target = File(dir, name)
                        // Se registra antes de copiar para que, si la copia
                        // falla a medias, el archivo parcial también se borre.
                        media[name] = target
                        target.outputStream().use { output ->
                            val copied = copyLimited(zip, output, MAX_MEDIA_ENTRY_BYTES)
                                ?: throw IllegalArgumentException("Medio demasiado grande")
                            total += copied
                            if (total > MAX_MEDIA_TOTAL_BYTES) {
                                throw IllegalArgumentException("Medios demasiado grandes")
                            }
                        }
                        count++
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
            return media
        } catch (t: Throwable) {
            deleteTempMedia(media.values)
            throw t
        }
    }

    // Escribe los medios con un prefijo propio por lote para no pisar fotos
    // de notas ya existentes, y reescribe las referencias dentro del contenido.
    fun prepareForImport(context: Context, payload: Payload): List<Note> {
        val batch = payload.expiresAt?.toString() ?: System.currentTimeMillis().toString()
        val prefix = "shared_${batch}_"
        val imagesDir = ImageStorage.imagesDir(context)

        // Solo se reescribe la referencia si la copia salió bien.
        val renamed = mutableMapOf<String, String>()
        try {
            payload.media.forEach { (name, source) ->
                val newName = prefix + name
                try {
                    File(imagesDir, newName).outputStream().use { output ->
                        source.inputStream().use { input -> input.copyTo(output, COPY_BUFFER_SIZE) }
                    }
                    renamed[name] = newName
                } catch (e: Exception) {
                    runCatching { File(imagesDir, newName).delete() }
                }
            }
        } finally {
            deleteTempMedia(payload.media.values)
        }

        return payload.notes.map { note ->
            var content = note.content
            renamed.forEach { (oldName, newName) -> content = content.replace(oldName, newName) }
            note.copy(
                id = 0,
                content = content,
                expiresAt = payload.expiresAt,
                createdAt = System.currentTimeMillis(),
                updatedAt = System.currentTimeMillis(),
                deletedAt = null,
                pinned = false
            )
        }
    }

    fun deleteLocalCopyIfPossible(context: Context, uri: Uri) {
        val cacheDir = File(context.cacheDir, "share_files")
        when (uri.scheme) {
            "file" -> {
                val path = uri.path ?: return
                val cacheRoot = cacheDir.absolutePath
                if (path.startsWith(cacheRoot)) runCatching { File(path).delete() }
            }
            "content" -> {
                // OpenDocument nos devuelve un URI de nuestro propio
                // FileProvider cuando el archivo está en nuestro caché. En ese
                // caso sí podemos borrarlo: hacemos match por autoridad para
                // no intentar borrar archivos de otras apps.
                if (uri.authority != "${context.packageName}.fileprovider") return
                val name = uri.lastPathSegment ?: return
                runCatching { File(cacheDir, name).delete() }
            }
        }
    }

    // --- Utilidades ----------------------------------------------------------

    private fun newMediaBaseDir(context: Context): File =
        File(context.cacheDir, "share_import").apply { mkdirs() }

    private fun newMediaTempDir(context: Context): File =
        File(newMediaBaseDir(context), UUID.randomUUID().toString()).apply { mkdirs() }

    private fun deleteTempMedia(files: Collection<File>) {
        val dirs = files.mapNotNull { it.parentFile }.distinct()
        files.forEach { runCatching { it.delete() } }
        dirs.forEach { dir ->
            runCatching { dir.delete() }
            // Si share_import quedó vacío, también lo borramos.
            runCatching { dir.parentFile?.delete() }
        }
    }

    private fun safeMediaName(raw: String): String? {
        if (raw.isEmpty() || raw == "." || raw == "..") return null
        if (raw.length > 200) return null
        if (raw.contains('/') || raw.contains('\\') || raw.contains('\u0000')) return null
        return raw
    }

    private fun copyLimited(input: InputStream, output: OutputStream, limit: Long): Long? {
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return total
            total += read
            if (total > limit) return null
            output.write(buffer, 0, read)
        }
    }

    private fun InputStream.readFully(buffer: ByteArray) {
        var offset = 0
        while (offset < buffer.size) {
            val read = read(buffer, offset, buffer.size - offset)
            if (read < 0) throw EOFException()
            offset += read
        }
    }
}
