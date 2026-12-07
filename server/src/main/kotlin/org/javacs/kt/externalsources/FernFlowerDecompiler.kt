package org.javacs.kt.externalsources

import java.nio.file.Files
import java.nio.file.Path
import org.javacs.kt.LOG
import org.javacs.kt.util.KotlinLSException
import org.javacs.kt.util.replaceExtensionWith
import org.javacs.kt.util.withCustomStdout
import org.jetbrains.java.decompiler.main.decompiler.ConsoleDecompiler

class FernFlowerDecompiler : Decompiler {
    private val baseOutputDir: Path by lazy {
        Files.createTempDirectory("fernflowerOut").also {
            Runtime.getRuntime().addShutdownHook(Thread { it.toFile().deleteRecursively() })
        }
    }

    private val decompilerOptions =
        arrayOf(
            // -iec=1 memindai SELURUH classpath kls tiap dekompilasi (menit di HP), jadi dimatikan.
            // Efeknya: konteks tipe lebih sedikit, tapi satu kelas selesai dalam hitungan detik.
            "-iec=0",
            "-jpr=1", // Include parameter names in method signatures
            "-log=ERROR", // Kurangi overhead stdout log di Termux
        )

    override fun decompileClass(compiledClass: Path): Path {
        return decompile(compiledClass, ".java")
    }

    override fun decompileJar(compiledJar: Path): Path {
        return decompile(compiledJar, ".jar")
    }

    private fun decompile(input: Path, extension: String): Path {
        if (!Files.exists(input)) {
            throw KotlinLSException("Input file does not exist for decompilation: $input")
        }
        Files.createDirectories(baseOutputDir)
        val jobOutputDir = Files.createTempDirectory(baseOutputDir, "ff").also {
            it.toFile().deleteOnExit()
        }

        LOG.info("Decompiling ${input.fileName} using FernFlower...")

        val args = decompilerOptions + arrayOf(input.toString(), jobOutputDir.toString())

        withCustomStdout(LOG.outStream) { ConsoleDecompiler.main(args) }

        val outName = input.fileName.replaceExtensionWith(extension)
        val outPath = jobOutputDir.resolve(outName)
        if (!Files.exists(outPath)) {
            jobOutputDir.toFile().deleteRecursively()
            throw KotlinLSException(
                "Could not decompile ${input.fileName}: FernFlower did not generate sources at $outName"
            )
        }
        return outPath
    }
}
