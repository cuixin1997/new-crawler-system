package android.util

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/** JVM filesystem adapter; does not claim to test Android's AtomicFile crash recovery. */
class AtomicFile(private val base: File) {
    private val stage = File(base.parentFile, base.name + ".new")
    fun openRead(): FileInputStream = base.inputStream()
    fun startWrite(): FileOutputStream { base.parentFile.mkdirs(); return stage.outputStream() }
    fun finishWrite(output: FileOutputStream) {
        output.close()
        java.nio.file.Files.move(stage.toPath(), base.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }
    fun failWrite(output: FileOutputStream) { output.close(); stage.delete() }
}
