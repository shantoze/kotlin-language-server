package org.javacs.kt.codeaction.quickfix

import com.intellij.psi.PsiElement
import org.eclipse.lsp4j.CodeAction
import org.eclipse.lsp4j.CodeActionKind
import org.eclipse.lsp4j.Command
import org.eclipse.lsp4j.Diagnostic
import org.eclipse.lsp4j.DiagnosticSeverity
import org.eclipse.lsp4j.Range
import org.eclipse.lsp4j.TextEdit
import org.eclipse.lsp4j.WorkspaceEdit
import org.eclipse.lsp4j.jsonrpc.messages.Either
import org.javacs.kt.CompiledFile
import org.javacs.kt.index.SymbolIndex
import org.javacs.kt.position.offset
import org.javacs.kt.position.position
import org.javacs.kt.util.isSubrangeOf
import org.javacs.kt.util.toPath
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtConstantExpression
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtLiteralStringTemplateEntry
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtObjectLiteralExpression
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtParameterList
import org.jetbrains.kotlin.psi.KtPrefixExpression
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtStringTemplateExpression
import org.jetbrains.kotlin.psi.psiUtil.parentsWithSelf

/*
 * [TULIS] Quick fix tambahan untuk kls. Prinsipnya "lebih baik diam daripada salah":
 *  - Semua aksi hanya muncul bila berkas belum berubah sejak terakhir di-compile (posisi PSI = posisi editor).
 *  - Tiap aksi hanya menyisipkan teks, kecuali RemoveUnusedVariableQuickFix yang hanya menghapus baris
 *    variabel lokal berinisialisasi konstanta/nama/string literal (tanpa pemanggilan fungsi).
 */

private fun codeOf(d: Diagnostic): String? {
    val c = d.code ?: return null
    return if (c.isLeft) c.left else c.right?.toString()
}

/** PSI (hasil compile terakhir) hanya boleh dipakai bila isinya sama persis dengan isi editor saat ini. */
private fun isFresh(file: CompiledFile): Boolean = file.parse.text == file.content

private fun fileUri(file: CompiledFile): String = file.parse.toPath().toUri().toString()

private fun lineStart(content: String, offset: Int): Int = content.lastIndexOf('\n', offset - 1) + 1

private fun singleEditAction(
    file: CompiledFile,
    title: String,
    diagnostic: Diagnostic,
    edit: TextEdit
): Either<Command, CodeAction> {
    val action = CodeAction()
    action.title = title
    action.kind = CodeActionKind.QuickFix
    action.diagnostics = listOf(diagnostic)
    action.edit = WorkspaceEdit(mapOf(fileUri(file) to listOf(edit)))
    return Either.forRight(action)
}

// ---------------------------------------------------------------------------------------------
// 1. Tambah @Suppress("KODE") untuk warning apa pun
// ---------------------------------------------------------------------------------------------
class AddSuppressQuickFix : QuickFix {
    override fun compute(
        file: CompiledFile,
        index: SymbolIndex,
        range: Range,
        diagnostics: List<Diagnostic>
    ): List<Either<Command, CodeAction>> {
        if (!isFresh(file)) return emptyList()
        val content = file.content
        val results = mutableListOf<Either<Command, CodeAction>>()
        val seen = mutableSetOf<Pair<String, Int>>()

        for (d in diagnostics) {
            if (d.severity != DiagnosticSeverity.Warning) continue
            val code = codeOf(d) ?: continue
            if (!range.isSubrangeOf(d.range)) continue

            val start = offset(content, d.range.start)
            val declaration = file.parse.findElementAt(start)?.let(::suppressTarget) ?: continue

            // Sudah ada @Suppress di deklarasi itu: jangan digabung otomatis (lebih aman diam).
            val alreadySuppressed = declaration.modifierList?.annotationEntries
                ?.any { it.shortName?.asString() == "Suppress" } == true
            if (alreadySuppressed) continue

            val insertAt = declarationStart(content, declaration.textRange.startOffset)
            if (!seen.add(Pair(code, insertAt))) continue

            val prefix = content.substring(lineStart(content, insertAt), insertAt)
            val text = if (prefix.isBlank()) "@Suppress(\"$code\")\n$prefix" else "@Suppress(\"$code\") "
            val pos = position(content, insertAt)

            results.add(
                singleEditAction(file, "Add @Suppress(\"$code\")", d, TextEdit(Range(pos, pos), text))
            )
        }
        return results
    }

    private fun suppressTarget(leaf: PsiElement): KtDeclaration? =
        leaf.parentsWithSelf.filterIsInstance<KtDeclaration>().firstOrNull { canAnnotate(it) }

    private fun canAnnotate(d: KtDeclaration): Boolean = when (d) {
        is KtNamedFunction -> d.name != null
        is KtClassOrObject -> d.parent !is KtObjectLiteralExpression
        is KtProperty -> true
        // hanya parameter fungsi biasa (bukan lambda / konstruktor)
        is KtParameter -> d.parent is KtParameterList && d.parent?.parent is KtNamedFunction
        else -> false
    }

    /** Awal deklarasi, melewati KDoc di depannya supaya anotasi tidak menyelip di atas komentar dokumentasi. */
    private fun declarationStart(content: String, start: Int): Int {
        var pos = start
        if (content.startsWith("/**", pos)) {
            val end = content.indexOf("*/", pos)
            if (end < 0) return pos
            pos = end + 2
            while (pos < content.length && content[pos].isWhitespace()) pos++
        }
        return pos
    }
}

// ---------------------------------------------------------------------------------------------
// 2. Tambah modifier `override` (VIRTUAL_MEMBER_HIDDEN)
// ---------------------------------------------------------------------------------------------
class AddOverrideModifierQuickFix : QuickFix {
    override fun compute(
        file: CompiledFile,
        index: SymbolIndex,
        range: Range,
        diagnostics: List<Diagnostic>
    ): List<Either<Command, CodeAction>> {
        if (!isFresh(file)) return emptyList()
        val content = file.content
        val results = mutableListOf<Either<Command, CodeAction>>()

        for (d in diagnostics) {
            if (codeOf(d) != "VIRTUAL_MEMBER_HIDDEN") continue
            if (!range.isSubrangeOf(d.range)) continue

            val start = offset(content, d.range.start)
            val declaration = file.parse.findElementAt(start)
                ?.parentsWithSelf
                ?.firstOrNull { it is KtNamedFunction || it is KtProperty } as? KtDeclaration
                ?: continue
            if (declaration.hasModifier(KtTokens.OVERRIDE_KEYWORD)) continue

            val keyword = declaration.node.findChildByType(KtTokens.FUN_KEYWORD)
                ?: declaration.node.findChildByType(KtTokens.VAL_KEYWORD)
                ?: declaration.node.findChildByType(KtTokens.VAR_KEYWORD)
                ?: continue

            val pos = position(content, keyword.startOffset)
            results.add(
                singleEditAction(file, "Add 'override' modifier", d, TextEdit(Range(pos, pos), "override "))
            )
        }
        return results
    }
}

// ---------------------------------------------------------------------------------------------
// 3. Hapus variabel lokal yang tidak dipakai (UNUSED_VARIABLE) - hanya bila aman
// ---------------------------------------------------------------------------------------------
class RemoveUnusedVariableQuickFix : QuickFix {
    override fun compute(
        file: CompiledFile,
        index: SymbolIndex,
        range: Range,
        diagnostics: List<Diagnostic>
    ): List<Either<Command, CodeAction>> {
        if (!isFresh(file)) return emptyList()
        val content = file.content
        val results = mutableListOf<Either<Command, CodeAction>>()

        for (d in diagnostics) {
            if (codeOf(d) != "UNUSED_VARIABLE") continue
            if (!range.isSubrangeOf(d.range)) continue

            val start = offset(content, d.range.start)
            val property = file.parse.findElementAt(start)
                ?.parentsWithSelf
                ?.firstOrNull { it is KtProperty } as? KtProperty
                ?: continue

            // Diagnostik harus tepat pada nama variabel ini (bukan variabel lain di dalam inisialisasinya).
            val nameRange = property.nameIdentifier?.textRange ?: continue
            if (start < nameRange.startOffset || start > nameRange.endOffset) continue

            if (!property.isLocal || property.hasDelegate()) continue
            if (!isSideEffectFree(property.initializer)) continue

            val s = property.textRange.startOffset
            val e = property.textRange.endOffset
            val ls = lineStart(content, s)
            val lineEnd = content.indexOf('\n', e).let { if (it < 0) content.length else it }

            // Hanya bila variabel itu satu-satunya isi barisnya (tidak ada kode / komentar lain di baris yang sama).
            if (content.substring(ls, s).isNotBlank() || content.substring(e, lineEnd).isNotBlank()) continue

            val delEnd = if (lineEnd < content.length) lineEnd + 1 else lineEnd
            val edit = TextEdit(Range(position(content, ls), position(content, delEnd)), "")
            results.add(singleEditAction(file, "Remove unused variable '${property.name}'", d, edit))
        }
        return results
    }

    /** Konstanta, string literal, nama (mis. `val a = b`), atau angka negatif. Pemanggilan fungsi TIDAK termasuk. */
    private fun isSideEffectFree(e: KtExpression?): Boolean = when (e) {
        null -> true
        is KtConstantExpression -> true
        is KtNameReferenceExpression -> true
        is KtStringTemplateExpression -> e.entries.all { it is KtLiteralStringTemplateEntry }
        is KtPrefixExpression -> e.operationToken == KtTokens.MINUS && isSideEffectFree(e.baseExpression)
        else -> false
    }
}
