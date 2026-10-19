package android.util

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Filesystem adapter only: Android AtomicFile crash recovery is outside this JVM test. */
class AtomicFile(private val base: File) {
    private val stage = File(base.parentFile, base.name + ".new")
    fun openRead(): FileInputStream = base.inputStream()
    fun startWrite(): FileOutputStream {
        base.parentFile.mkdirs()
        return stage.outputStream()
    }
    fun finishWrite(output: FileOutputStream) {
        output.close()
        Files.move(stage.toPath(), base.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
    fun failWrite(output: FileOutputStream) { output.close(); stage.delete() }
}
