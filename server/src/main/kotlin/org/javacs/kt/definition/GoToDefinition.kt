package org.javacs.kt.definition

import com.intellij.openapi.vfs.VirtualFile
import org.eclipse.lsp4j.Location
import org.eclipse.lsp4j.Position
import org.eclipse.lsp4j.Range
import org.javacs.kt.CompiledFile
import org.javacs.kt.CompilerClassPath
import org.javacs.kt.ExternalSourcesConfiguration
import org.javacs.kt.LOG
import org.javacs.kt.externalsources.ClassContentProvider
import org.javacs.kt.externalsources.KlsURI
import org.javacs.kt.externalsources.toKlsURI
import org.javacs.kt.position.isZero
import org.javacs.kt.position.location
import org.javacs.kt.position.position
import org.javacs.kt.util.TemporaryDirectory
import org.javacs.kt.util.parseURI
import org.javacs.kt.util.partitionAroundLast
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.ConstructorDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptorWithSource
import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.descriptors.TypeAliasDescriptor
import org.jetbrains.kotlin.js.resolve.diagnostics.findPsi
import org.jetbrains.kotlin.load.java.sources.JavaSourceElement
import org.jetbrains.kotlin.load.java.structure.impl.classFiles.BinaryJavaClass
import org.jetbrains.kotlin.load.kotlin.JvmPackagePartSource
import org.jetbrains.kotlin.load.kotlin.KotlinJvmBinarySourceElement
import org.jetbrains.kotlin.load.kotlin.VirtualFileKotlinClass
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.resolve.source.PsiSourceElement
import org.jetbrains.kotlin.serialization.deserialization.descriptors.DeserializedMemberDescriptor
import java.io.File
import java.nio.file.Path
import java.nio.file.Paths

private val cachedTempFiles = mutableMapOf<KlsURI, Path>()
private val typeDefinitionPattern = Regex("(?:class|interface|object|enum|@interface)\\s+(\\w+)")

fun goToDefinition(
    file: CompiledFile,
    cursor: Int,
    classContentProvider: ClassContentProvider,
    tempDir: TemporaryDirectory,
    config: ExternalSourcesConfiguration,
    cp: CompilerClassPath
): Location? {
    val (_, target) = file.referenceExpressionAtPoint(cursor) ?: return null

    LOG.info("Found declaration descriptor {}", target)
    var destination = location(target)
    val psi = target.findPsi()

    if (psi is KtNamedDeclaration) {
        destination = psi.nameIdentifier?.let(::location) ?: destination
    }

    if (destination == null) {
        destination = resolveBinaryLocation(target)
    }

    if (destination != null) {
        val rawClassURI = destination.uri

        if (isInsideArchive(rawClassURI, cp)) {
            parseURI(rawClassURI).toKlsURI()?.let { klsURI ->
                val (klsSourceURI, content) = classContentProvider.contentOf(klsURI)

                if (config.useKlsScheme) {
                    // Defer decompilation until a jarClassContents request is sent
                    destination.uri = klsSourceURI.toString()
                } else {
                    // Return the path to a temporary file
                    // since the client has not opted into
                    // or does not support KLS URIs
                    val tmpFile = cachedTempFiles[klsSourceURI] ?: run {
                        val name = klsSourceURI.fileName.partitionAroundLast(".").first
                        val extensionWithoutDot = klsSourceURI.fileExtension
                        val extension = if (extensionWithoutDot != null) ".$extensionWithoutDot" else ""
                        tempDir.createTempFile(name, extension)
                            .also {
                                it.toFile().writeText(content)
                                cachedTempFiles[klsSourceURI] = it
                            }
                    }

                    destination.uri = tmpFile.toUri().toString()
                }

                if (destination.range.isZero) {
                    locateSymbolRange(content, target)?.let { destination.range = it }
                }
            }
        }
    }

    return destination
}

private fun resolveBinaryLocation(target: DeclarationDescriptor): Location? {
    val virtualFile = resolveBinaryVirtualFile(target) ?: return null
    val uri = virtualFileToLocationUri(virtualFile)
    return Location(uri, Range(Position(0, 0), Position(0, 0)))
}

private fun resolveBinaryVirtualFile(
    descriptor: DeclarationDescriptor,
    visited: MutableSet<DeclarationDescriptor> = HashSet()
): VirtualFile? {
    var current: DeclarationDescriptor? = descriptor
    while (current != null && visited.add(current)) {
        val source = (current as? DeclarationDescriptorWithSource)?.source
        when (source) {
            is PsiSourceElement -> {
                source.psi?.containingFile?.virtualFile?.let { return it }
            }
            is JavaSourceElement -> {
                (source.javaElement as? BinaryJavaClass)?.virtualFile?.let { return it }
            }
            is KotlinJvmBinarySourceElement -> {
                (source.binaryClass as? VirtualFileKotlinClass)?.file?.let { return it }
            }
            is JvmPackagePartSource -> {
                (source.knownJvmBinaryClass as? VirtualFileKotlinClass)?.file?.let { return it }
            }
        }

        val containerSource = (current as? DeserializedMemberDescriptor)?.containerSource
        when (containerSource) {
            is KotlinJvmBinarySourceElement -> {
                (containerSource.binaryClass as? VirtualFileKotlinClass)?.file?.let { return it }
            }
            is JvmPackagePartSource -> {
                (containerSource.knownJvmBinaryClass as? VirtualFileKotlinClass)?.file?.let { return it }
            }
        }

        if (current is TypeAliasDescriptor) {
            current.classDescriptor?.let { expanded ->
                resolveBinaryVirtualFile(expanded, visited)?.let { return it }
            }
        }

        current = current.containingDeclaration
    }
    return null
}

private fun virtualFileToLocationUri(virtualFile: VirtualFile): String {
    val rawUrl = virtualFile.url
    return when {
        rawUrl.startsWith("jar:///") -> "file:///" + rawUrl.removePrefix("jar:///")
        rawUrl.startsWith("jar:file:///") -> rawUrl.removePrefix("jar:")
        rawUrl.startsWith("zip:///") -> "file:///" + rawUrl.removePrefix("zip:///")
        rawUrl.startsWith("zip:file:///") -> rawUrl.removePrefix("zip:")
        rawUrl.startsWith("jrt:///") -> "file:///" + rawUrl.removePrefix("jrt:///")
        rawUrl.startsWith("jrt:file:///") -> rawUrl.removePrefix("jrt:")
        else -> rawUrl
    }
}

private fun locateSymbolRange(content: String, target: DeclarationDescriptor): Range? {
    val rawName = when (target) {
        is ConstructorDescriptor -> target.constructedClass.name.asString()
        else -> target.name.asString()
    }
    if (rawName.isBlank() || rawName.startsWith("<")) return null

    if (target is ClassDescriptor || target is ConstructorDescriptor || target is TypeAliasDescriptor) {
        typeDefinitionPattern.findAll(content)
            .mapNotNull { it.groups[1] }
            .find { it.value == rawName }
            ?.range
            ?.let { return Range(position(content, it.first), position(content, it.last + 1)) }
    }

    val escaped = Regex.escape(rawName)
    if (target is FunctionDescriptor) {
        val fnRegex = Regex("""\b(?:fun\s+(?:<[^>]+>\s+)?|(?:<[^>]+>\s+)?[\w.<>\[\], ?]+\s+)$escaped\s*\(""")
        fnRegex.find(content)?.let { match ->
            val idx = content.indexOf(rawName, match.range.first)
            if (idx >= 0) {
                return Range(position(content, idx), position(content, idx + rawName.length))
            }
        }
    }

    if (target is PropertyDescriptor) {
        val cap = rawName.replaceFirstChar { it.uppercaseChar() }
        val propRegex = Regex("""\b(?:(?:val|var)\s+$escaped\b|(?:get|is)${Regex.escape(cap)}\s*\()""")
        propRegex.find(content)?.let { match ->
            val matchedText = match.value
            val targetToken = when {
                matchedText.contains("get$cap") -> "get$cap"
                matchedText.contains("is$cap") -> "is$cap"
                else -> rawName
            }
            val idx = content.indexOf(targetToken, match.range.first)
            if (idx >= 0) {
                return Range(position(content, idx), position(content, idx + targetToken.length))
            }
        }
    }

    // Fallback to enclosing class declaration if member signature wasn't matched directly
    val enclosingClassName = (target.containingDeclaration as? ClassDescriptor)?.name?.asString()
    if (!enclosingClassName.isNullOrBlank()) {
        typeDefinitionPattern.findAll(content)
            .mapNotNull { it.groups[1] }
            .find { it.value == enclosingClassName }
            ?.range
            ?.let { return Range(position(content, it.first), position(content, it.last + 1)) }
    }

    return typeDefinitionPattern.findAll(content)
        .mapNotNull { it.groups[1] }
        .find { it.value == rawName }
        ?.range
        ?.let { Range(position(content, it.first), position(content, it.last + 1)) }
}

private fun isInsideArchive(uri: String, cp: CompilerClassPath) =
    uri.contains(".jar!") || uri.contains(".zip!") || cp.javaHome?.let {
        Paths.get(parseURI(uri)).toString().startsWith(File(it).path)
    } ?: false
