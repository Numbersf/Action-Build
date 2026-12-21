#!/usr/bin/env kotlin
import java.io.File
import kotlin.system.exitProcess

/** 在第一个匹配的锚点之后插入行(不重复已有的行) */
fun File.insertAfter(anchor: Regex, vararg newLines: String) {
    if (!exists()) return
    val lines = readLines().toMutableList()
    val missing = newLines.filterNot { wanted -> lines.any { it.trim() == wanted.trim() } }
    if (missing.isEmpty()) return
    val index = lines.indexOfFirst { anchor.containsMatchIn(it) }
    if (index < 0) return
    lines.addAll(index + 1, missing)
    writeText(lines.joinToString("\n") + "\n")
}

fun File.insertAfterFirst(anchor: Regex, vararg newLines: String) {
    if (!exists()) return
    val lines = readLines().toMutableList()
    val missing = newLines.filterNot { wanted -> lines.any { it.trim() == wanted.trim() } }
    if (missing.isEmpty()) return
    val index = lines.indexOfFirst { anchor.containsMatchIn(it) }
    if (index < 0) return
    lines.addAll(index + 1, missing)
    writeText(lines.joinToString("\n") + "\n")
}

/** 在第一个匹配的锚点之前插入行(不重复已有的行) */
fun File.insertBefore(anchor: Regex, vararg newLines: String) {
    if (!exists()) return
    val lines = readLines().toMutableList()
    val missing = newLines.filterNot { wanted -> lines.any { it.trim() == wanted.trim() } }
    if (missing.isEmpty()) return
    val index = lines.indexOfFirst { anchor.containsMatchIn(it) }
    if (index < 0) return
    lines.addAll(index, missing)
    writeText(lines.joinToString("\n") + "\n")
}

fun File.insertBeforeFirst(anchor: Regex, vararg newLines: String) {
    val out = mutableListOf<String>()
    var inserted = false
    for (line in readLines()) {
        if (!inserted && anchor.containsMatchIn(line)) {
            out.addAll(newLines)
            inserted = true
        }
        out.add(line)
    }
    writeText(out.joinToString("\n") + "\n")
}

/** sed '/pattern/d' —— 删除匹配到的行 */
fun File.deleteLine(pattern: Regex) {
    val out = readLines().filterNot { pattern.containsMatchIn(it) }
    writeText(out.joinToString("\n") + "\n")
}

/** sed '/pattern/,+N d' —— 删除匹配行及其后 N 行 */
fun File.deleteLineAndFollowing(pattern: Regex, extraLines: Int) {
    val out = mutableListOf<String>()
    var skip = 0
    for (line in readLines()) {
        if (skip > 0) {
            skip--
            continue
        }
        if (pattern.containsMatchIn(line)) {
            skip = extraLines
            continue
        }
        out.add(line)
    }
    writeText(out.joinToString("\n") + "\n")
}

/** sed '/start/,/end/d' —— 删除从 start 到 end(含首尾)的整段,支持多段 */
fun File.deleteBlock(start: Regex, end: Regex) {
    val out = mutableListOf<String>()
    var inBlock = false
    for (line in readLines()) {
        if (!inBlock && start.containsMatchIn(line)) {
            inBlock = true
            continue
        }
        if (inBlock) {
            if (end.containsMatchIn(line)) inBlock = false
            continue
        }
        out.add(line)
    }
    writeText(out.joinToString("\n") + "\n")
}

/** perl -pe 's/pattern/repl/' —— 逐行做正则替换(支持 pattern 内的反向引用 \1) */
fun File.replaceEachLine(pattern: Regex, replacement: String) {
    val out = readLines().map { pattern.replace(it, replacement) }
    writeText(out.joinToString("\n") + "\n")
}

/** sed 's/exact_old/exact_new/' —— 整行精确替换 */
fun File.replaceWholeLine(oldLine: String, newLine: String) {
    val out = readLines().map { if (it == oldLine) newLine else it }
    writeText(out.joinToString("\n") + "\n")
}

val kmi = System.getenv("KMI") ?: ""
val sublevel = (System.getenv("SUBLEVEL") ?: "0").toIntOrNull() ?: 0
val mode = args.getOrNull(0) ?: "apply" // apply | prepare-patch | postfix | revert
val workDir = args.getOrNull(1) ?: "kernel_workspace/kernel_platform/common"

fun f(relPath: String) = File(workDir, relPath)
fun File.rel(): String = this.path.removePrefix("$workDir/").removePrefix("$workDir\\")
val useColor = System.getenv("NO_COLOR") == null
fun tag(name: String, code: String) =
    if (useColor) "\u001B[${code}m[$name]\u001B[0m" else "[$name]"
fun logApply(file: File, detail: String) = println("${tag("apply", "31")}-${file.rel()}: $detail")          // 红
fun logPostfix(file: File, detail: String) = println("${tag("postfix", "38;5;208")}-${file.rel()}: $detail") // 橙
fun logRevert(file: File, detail: String) = println("${tag("revert", "33")}-${file.rel()}: $detail")         // 黄

val fdinfoCommentStart = Regex("""^[ \t]*/\*$""")
val fdinfoCommentEnd = Regex("""^[ \t]*u32 mask = mark->mask & IN_ALL_EVENTS;$""")

val inotifyFdinfoFuncAnchor = Regex("""^static void inotify_fdinfo\(struct seq_file \*m, struct fsnotify_mark \*mark\)$""")

fun addInotifyMarkUserMaskFunction(file: File) {
    file.insertBeforeFirst(
        inotifyFdinfoFuncAnchor,
        "static inline u32 inotify_mark_user_mask(struct fsnotify_mark *mark)",
        "{",
        "\treturn mark->mask & IN_ALL_EVENTS;",
        "}",
        ""
    )
}

fun applyFdinfo(file: File) {
    if (!file.exists()) return
    var src = file.readText()
    val helper = """static inline u32 inotify_mark_user_mask(struct fsnotify_mark *mark)
{
	return mark->mask & IN_ALL_EVENTS;
}
"""
    val func = Regex("""(?m)^static void inotify_fdinfo\(struct seq_file \*m, struct fsnotify_mark \*mark\)$""")
    val targetCall = Regex("""seq_printf\(m, "inotify wd:%x ino:%lx sdev:%x mask:%x ignored_mask:0 ",\s*\n[ \t]*inode_mark->wd, inode->i_ino, inode->i_sb->s_dev,\s*\n[ \t]*inotify_mark_user_mask\(mark\)\);""")
    if (!func.containsMatchIn(src)) {
        failFix("fdinfo.c: inotify_fdinfo() not found; refusing unsafe compatibility rewrite")
    }
    if (targetCall.containsMatchIn(src) &&
        Regex("""(?m)^static inline u32 inotify_mark_user_mask\(struct fsnotify_mark \*mark\)$""").containsMatchIn(src) &&
        !Regex("""(?m)^\s*u32 mask = mark->mask & IN_ALL_EVENTS;""").containsMatchIn(src)) {
        println("${tag("apply", "31")}-${file.rel()}: already in SUSFS fdinfo shape")
        return
    }

    val comment = Regex("""(if \(inode\) \{\n)[ \t]*/\*.*?\n[ \t]*\*/[ \t]*\n""", RegexOption.DOT_MATCHES_ALL)
    src = comment.replaceFirst(src, "$1")
    src = Regex("""(?m)^[ \t]*u32 mask = mark->mask & IN_ALL_EVENTS;\n""").replaceFirst(src, "")
    val call = Regex(
        """(?m)([ \t]*)seq_printf\(m, "inotify wd:%x ino:%lx sdev:%x mask:%x ignored_mask:%x ",\n([ \t]*)inode_mark->wd, inode->i_ino, inode->i_sb->s_dev,\n[ \t]*)mask, mark->ignored_mask\);"""
    )
    val match = call.find(src)
    if (match != null) {
        src = src.replaceRange(
            match.range,
            """${match.groupValues[1]}seq_printf(m, "inotify wd:%x ino:%lx sdev:%x mask:%x ignored_mask:0 ",
${match.groupValues[2]}inode_mark->wd, inode->i_ino, inode->i_sb->s_dev,
${match.groupValues[2]}inotify_mark_user_mask(mark));"""
        )
    }
    if (!Regex("""(?m)^static inline u32 inotify_mark_user_mask\(struct fsnotify_mark \*mark\)$""").containsMatchIn(src)) {
        src = func.replaceFirst(src, helper + "\n" + "$0")
    }
    if (!targetCall.containsMatchIn(src) || Regex("""(?m)^\s*u32 mask = mark->mask & IN_ALL_EVENTS;""").containsMatchIn(src)) {
        failFix("fdinfo.c: failed to reshape inotify_fdinfo() into the SUSFS patch's expected form")
    }
    file.writeText(src)
    logApply(file, "reshaped inotify_fdinfo() to the SUSFS fake-patch form with an anchored helper and verified call")
}

// android15-6.6 SUBLEVEL<=30 特殊单独处理

fun applyAndroid15VmaBlock(taskMmu: File, namespace: File) {
    taskMmu.insertAfter(
        Regex("""smap_gather_stats\(vma, &mss, last_vma_end\);"""),
        "last_vma_end = vma->vm_end;"
    )
    logApply(taskMmu, "inserted 'last_vma_end = vma->vm_end;' immediately after the smap_gather_stats(vma, &mss, last_vma_end); call")

    val lines = taskMmu.readLines().toMutableList()
    val alreadyBraced = lines.any { it.contains("if (vma->vm_end > last_vma_end) {") }
    if (!alreadyBraced) {
        val ifPattern = Regex("""if\s*\(vma->vm_end > last_vma_end\)\s*$""")
        val trailingParen = Regex("""\)\s*$""")
        var fixed = false
        for (i in lines.indices.reversed()) {
            if (lines[i].contains("last_vma_end = vma->vm_end;")) {
                val ifIndex = (i downTo 0).firstOrNull { ifPattern.containsMatchIn(lines[it]) }
                    ?: failFix("6.6 task_mmu.c: Case 4 if-anchor not found")
                lines[ifIndex] = trailingParen.replace(lines[ifIndex], ") {")
                lines[i] = "\t" + lines[i]
                lines.add(i + 1, lines[ifIndex].takeWhile { it == '\t' } + "}")
                fixed = true
                break
            }
        }
        if (!fixed) failFix("6.6 task_mmu.c: Case 4 last_vma_end anchor not found")
        taskMmu.writeText(lines.joinToString("\n") + "\n")
        logApply(taskMmu, "braced the show_smaps_rollup Case 4 block")
    }

    // 3) task_mmu.c: 在 "int ret = 0, copied = 0;" 之后插入两行
    taskMmu.insertAfter(
        Regex("""int ret = 0, copied = 0;"""),
        "\tunsigned int nr_subpages = __PAGE_SIZE / PAGE_SIZE;",
        "\tpagemap_entry_t *res = NULL;"
    )
    logApply(taskMmu, "declared 'unsigned int nr_subpages = __PAGE_SIZE / PAGE_SIZE;' and 'pagemap_entry_t *res = NULL;' right after 'int ret = 0, copied = 0;'")
}

fun revertAndroid15VmaBlock(taskMmu: File, namespace: File) {
    namespace.deleteLine(Regex("""#include <trace/hooks/fs\.h>"""))
    logRevert(namespace, "removed #include <trace/hooks/fs.h>")
    taskMmu.deleteLine(Regex("""unsigned int nr_subpages = __PAGE_SIZE / PAGE_SIZE;"""))
    logRevert(taskMmu, "removed 'unsigned int nr_subpages = __PAGE_SIZE / PAGE_SIZE;' declaration")
    taskMmu.deleteLine(Regex("""pagemap_entry_t \*res = NULL;"""))
    logRevert(taskMmu, "removed 'pagemap_entry_t *res = NULL;' declaration")
}

fun failFix(msg: String): Nothing {
    println("${tag("postfix", "38;5;208")}-ERROR: $msg")
    exitProcess(1)
}

fun fixSusMapTaskMmu() {
    val file = f("fs/proc/task_mmu.c")
    if (!file.exists()) return
    var text = file.readText()
    var changed = false

    fun funcRange(sig: String): IntRange? {
        val s = text.indexOf(sig)
        if (s < 0) return null
        val e = text.indexOf("\n}\n", s)
        if (e < 0) return null
        return s until (e + 3)
    }

    val smapRange = funcRange("static int show_smap(struct seq_file *m, void *v)")
    if (smapRange != null) {
        val body = text.substring(smapRange.first, smapRange.last + 1)
        if (!body.contains("SUSFS_IS_INODE_SUS_MAP")) {
            val anchor = Regex("""(?m)^[ \t]*(if \(!vma_(data_)?pages\(vma\)\)|smap_gather_stats\()""")
            val m = anchor.find(body) ?: failFix("show_smap: anchor not found")
            val block = "#ifdef CONFIG_KSU_SUSFS_SUS_MAP\n" +
                "\tif (vma->vm_file) {\n" +
                "\t\tif (SUSFS_IS_INODE_SUS_MAP(file_inode(vma->vm_file)))\n" +
                "\t\t\treturn 0;\n" +
                "\t}\n" +
                "#endif // #ifdef CONFIG_KSU_SUSFS_SUS_MAP\n\n"
            val nb = body.substring(0, m.range.first) + block + body.substring(m.range.first)
            text = text.substring(0, smapRange.first) + nb + text.substring(smapRange.last + 1)
            changed = true
            logPostfix(file, "inserted SUS_MAP check at the top of show_smap()")
        }
    }

    val rollRange = funcRange("static int show_smaps_rollup(struct seq_file *m, void *v)")
    if (rollRange != null) {
        val body = text.substring(rollRange.first, rollRange.last + 1)
        if (!body.contains("SUSFS_IS_INODE_SUS_MAP")) {
            val oldCall = Regex("""(?m)^([ \t]+)smap_gather_stats\(vma, &mss, (0|last_vma_end)\);$""")
            val oldCallCount = oldCall.findAll(body).count()
            val nb: String
            if (oldCallCount > 0) {
                if (oldCallCount != 3) failFix("show_smaps_rollup: expected 3 pre-refactor smap_gather_stats() calls, found $oldCallCount")
                nb = oldCall.replace(body) { mr ->
                    val indent = mr.groupValues[1]
                    val off = mr.groupValues[2]
                    "#ifdef CONFIG_KSU_SUSFS_SUS_MAP\n" +
                        "${indent}if (!vma->vm_file || !(SUSFS_IS_INODE_SUS_MAP(file_inode(vma->vm_file))))\n" +
                        "#endif\n" +
                        "${indent}\tsmap_gather_stats(vma, &mss, $off);"
                }
                logPostfix(file, "guarded smap_gather_stats() calls in show_smaps_rollup() with SUS_MAP check (pre-refactor structure)")
            } else {
                val ifRe = Regex("""(?m)^([ \t]*)if \(vma->vm_start < last_vma_end\)""")
                val endRe = Regex("""(?m)^[ \t]*last_vma_end = vma->vm_end;$""")
                val m1 = ifRe.find(body)
                val m2 = endRe.find(body)
                if (m1 == null || m2 == null || m2.range.first < m1.range.first) {
                    failFix("show_smaps_rollup: anchors not found")
                }
                val ind = m1.groupValues[1]
                val blk1 = "#ifdef CONFIG_KSU_SUSFS_SUS_MAP\n" +
                    "${ind}if (vma->vm_file && SUSFS_IS_INODE_SUS_MAP(file_inode(vma->vm_file)))\n" +
                    "${ind}\tgoto bypass_orig_flow;\n" +
                    "#endif // #ifdef CONFIG_KSU_SUSFS_SUS_MAP\n\n"
                val blk2 = "#ifdef CONFIG_KSU_SUSFS_SUS_MAP\n" +
                    "bypass_orig_flow:\n" +
                    "#endif // #ifdef CONFIG_KSU_SUSFS_SUS_MAP\n"
                nb = body.substring(0, m1.range.first) + blk1 +
                    body.substring(m1.range.first, m2.range.first) + blk2 +
                    body.substring(m2.range.first)
                logPostfix(file, "inserted bypass_orig_flow SUS_MAP skip in show_smaps_rollup() (refactored structure)")
            }
            text = text.substring(0, rollRange.first) + nb + text.substring(rollRange.last + 1)
            changed = true
        }
    }

    if (changed) {
        file.writeText(text)
        val rej = f("fs/proc/task_mmu.c.rej")
        if (rej.exists()) {
            rej.delete()
            logPostfix(rej, "removed stale .rej after manual SUS_MAP port")
        }
    }
}

fun preparePatch(patchFile: File) {
    if (!patchFile.exists()) failFix("SUSFS patch not found: ${patchFile.path}")
    val execFile = f("fs/exec.c")
    val mmuFile = f("fs/proc/task_mmu.c")
    if (!execFile.exists() || !mmuFile.exists()) failFix("6.12 compatibility sources are missing")
    val execSource = execFile.readText()
    val mmuSource = mmuFile.readText()
    val oldRollup = mmuSource.contains("\tvma_start = vma->vm_start;\n\tdo {\n") &&
        mmuSource.contains("\t\tsmap_gather_stats(vma, &mss, 0);")
    val sections = Regex("(?m)(?=^diff --git )").split(patchFile.readText()).toMutableList()

    for (i in sections.indices) {
        var section = sections[i]
        if (section.startsWith("diff --git a/fs/exec.c ")) {
            if (!execSource.contains("#include <linux/dma-buf.h>")) {
                val old = " #include <linux/dma-buf.h>\n"
                if (section.split(old).size != 2)
                    failFix("6.12 patch: unexpected fs/exec.c dma-buf include hunk")
                section = section.replaceFirst(old, "")
                val hunk = Regex("""(?m)^@@ -(\d+),(\d+) \+(\d+),(\d+) @@""")
                val m = hunk.find(section) ?: failFix("6.12 patch: fs/exec.c hunk header not found")
                val oldCount = m.groupValues[2].toInt()
                val newCount = m.groupValues[4].toInt()
                section = section.replaceRange(m.range, "@@ -${m.groupValues[1]},${oldCount - 1} +${m.groupValues[3]},${newCount - 1} @@")
            }
        } else if (section.startsWith("diff --git a/fs/proc/task_mmu.c ")) {
            if (mmuSource.contains("if (!vma_pages(vma))")) {
                val old = " \tif (!vma_data_pages(vma))\n"
                if (section.split(old).size != 2) failFix("6.12 patch: unexpected show_smap vma_pages hunk")
                section = section.replaceFirst(old, " \tif (!vma_pages(vma))\n")
            }
            if (oldRollup) {
                val hunks = Regex("(?m)(?=^@@ )").split(section)
                val kept = mutableListOf(hunks.first())
                var removed = 0
                for (h in hunks.drop(1)) {
                    val header = h.substringBefore('\n')
                    if (header.contains("show_smaps_rollup") &&
                        (h.contains("goto bypass_orig_flow;\n") || h.contains("\n+bypass_orig_flow:\n"))) {
                        removed++
                    } else kept.add(h)
                }
                if (removed != 2) failFix("6.12 patch: expected two show_smaps_rollup SUS_MAP hunks, found $removed")
                section = kept.joinToString("")
            }
        }
        sections[i] = section
    }
    patchFile.writeText(sections.joinToString(""))
    println("${tag("apply", "31")}-${patchFile.name}: adapted for ${if (oldRollup) "pre-refactor" else "current"} 6.12 smaps_rollup and exec.c layout")
}

/** 兜底修复 */
fun applyPostPatchFixups() {
    val taskMmu = f("fs/proc/task_mmu.c")
    if (taskMmu.exists()) {
        val content = taskMmu.readText()
        if (content.contains("VMA_PAD_START(") &&
            !Regex("""#include <linux/pgsize_migration(_inline)?\.h>|define VMA_PAD_START""").containsMatchIn(content)
        ) {
            val lines = taskMmu.readLines().toMutableList()
            lines.addAll(
                1,
                listOf(
                    "#ifndef VMA_PAD_START",
                    "#define VMA_PAD_START(vma) ((vma)->vm_end)",
                    "#endif"
                )
            )
            taskMmu.writeText(lines.joinToString("\n") + "\n")
            logPostfix(taskMmu, "inserted fallback macro '#define VMA_PAD_START(vma) ((vma)->vm_end)' guarded by #ifndef, because VMA_PAD_START() is used but neither pgsize_migration(_inline).h is included nor the macro is defined on this baseline")
        }

        val content2 = taskMmu.readText()
        if (content2.contains("__fold_filemap_fixup_entry(") &&
            !Regex("""static\s+inline\s+void\s+__fold_filemap_fixup_entry""").containsMatchIn(content2)
        ) {
            val headerFile = f("include/linux/page_size_compat.h")
            val headerDeclaresFn = headerFile.exists() && headerFile.readText().contains("__fold_filemap_fixup_entry")

            if (headerDeclaresFn) {
                if (!content2.contains("#include <linux/page_size_compat.h>")) {
                    val lines = taskMmu.readLines().toMutableList()
                    lines.add(1, "#include <linux/page_size_compat.h>")
                    taskMmu.writeText(lines.joinToString("\n") + "\n")
                    logPostfix(taskMmu, "added #include <linux/page_size_compat.h>, since that header already declares __fold_filemap_fixup_entry() and it was only being called, not defined, in this file")
                }
            } else {
                val lines = taskMmu.readLines().toMutableList()
                val lastIncludeIdx = lines.indexOfLast { it.trimStart().startsWith("#include") }
                val insertAt = if (lastIncludeIdx >= 0) lastIncludeIdx + 1 else 1
                lines.addAll(
                    insertAt,
                    listOf(
                        "#ifndef __fold_filemap_fixup_entry",
                        "static inline void __fold_filemap_fixup_entry(struct vma_iterator *iter, unsigned long *end) { }",
                        "#endif /* __fold_filemap_fixup_entry */"
                    )
                )
                taskMmu.writeText(lines.joinToString("\n") + "\n")
                logPostfix(taskMmu, "inserted a no-op static inline stub 'void __fold_filemap_fixup_entry(struct vma_iterator *iter, unsigned long *end) { }' after the last #include, because page_size_compat.h is missing or doesn't declare this symbol on this baseline")
            }
        }
    }

    if (kmi == "android12-5.10" || kmi == "android13-5.10") {
        val namei = f("fs/namei.c")
        if (namei.exists() && namei.readText().contains("set_nameidata(nd, old_dfd, fake_filename, NULL)")) {
            namei.replaceEachLine(
                Regex("""set_nameidata\(nd, old_dfd, fake_filename, NULL\)"""),
                "set_nameidata(nd, old_dfd, fake_filename)"
            )
            logPostfix(namei, "rewrote 4-arg set_nameidata(nd, old_dfd, fake_filename, NULL) calls to the 3-arg form set_nameidata(nd, old_dfd, fake_filename) required on this 5.10 baseline")
        }
    }

    if (kmi == "android16-6.12") {
        val openC = f("fs/open.c")
        if (openC.exists() && openC.readText().contains("getname_flags(filename, lookup_flags, NULL)")) {
            openC.replaceEachLine(
                Regex("""getname_flags\(filename, lookup_flags, NULL\)"""),
                "getname_flags(filename, lookup_flags)"
            )
            logPostfix(openC, "rewrote 3-arg getname_flags(filename, lookup_flags, NULL) calls to the 2-arg form getname_flags(filename, lookup_flags) required on this 6.12 baseline")
        }
        fixSusMapTaskMmu()
    }
}

// Main
fun adaptSusfsSource() {
    val susfs = f("fs/susfs.c")
    if (!susfs.exists() || kmi == "android17-6.18") return
    var src = susfs.readText()
    val oldSwitch = "static struct cred *susfs_switch_to_ksu_domain(void) {"
    val newSwitch = "static struct cred * __maybe_unused susfs_switch_to_ksu_domain(void) {"
    val oldRestore = "static void susfs_restore_creds(struct cred *orig_cred) {"
    val newRestore = "static void __maybe_unused susfs_restore_creds(struct cred *orig_cred) {"
    if (src.contains(oldSwitch)) src = src.replaceFirst(oldSwitch, newSwitch)
    if (src.contains(oldRestore)) src = src.replaceFirst(oldRestore, newRestore)

    val fsHeader = f("include/linux/fs.h")
    val hasIUserNs = fsHeader.exists() && fsHeader.readText().contains("i_user_ns")
    if (!hasIUserNs && src.contains("i_user_ns")) {
        val uidCall = Regex("""i_uid_into_mnt\(i_user_ns\(([^()]*)\),""")
        val count = uidCall.findAll(src).count()
        if (count == 0) failFix("fs/susfs.c references i_user_ns but no supported i_uid_into_mnt() call was found")
        src = uidCall.replace(src) { "i_uid_into_mnt(&init_user_ns," }
        if (src.contains("i_user_ns")) failFix("fs/susfs.c still contains i_user_ns references after idmap adaptation")
        logApply(susfs, "rewrote $count legacy i_uid_into_mnt() call(s) to use &init_user_ns")
    }
    if (src != susfs.readText()) {
        susfs.writeText(src)
        logApply(susfs, "marked SUSFS credential helpers __maybe_unused where required")
    }
}

fun apply() {
    adaptSusfsSource()

    if (kmi == "android12-5.10") {
        if (sublevel <= 43) {
            val file = f("fs/proc/base.c")
            file.replaceEachLine(
                Regex("""(int|size_t)\s+this_len\s*=\s*min_t\s*\(\s*\1\s*,"""),
                "size_t this_len = min_t(size_t,"
            )
            logApply(file, "normalized 'this_len' declaration and its min_t() call to use size_t (was declared/cast as int on this baseline)")
        }
        if (sublevel <= 117) {
            applyFdinfo(f("fs/notify/fdinfo.c"))
        }
    }

    if (kmi == "android13-5.10") {
        if (sublevel <= 107) {
            applyFdinfo(f("fs/notify/fdinfo.c"))
        }
    }

    if (kmi == "android13-5.15") {
        if (sublevel <= 41) {
            val namespace = f("fs/namespace.c")
            namespace.insertAfter(
                Regex("""^#include <linux/shmem_fs\.h>$"""),
                "#include <linux/mnt_idmapping.h>"
            )
            logApply(namespace, "added #include <linux/mnt_idmapping.h> directly after #include <linux/shmem_fs.h>")

            val openC = f("fs/open.c")
            openC.insertAfter(
                Regex("""^#include <linux/compat\.h>$"""),
                "#include <linux/mnt_idmapping.h>"
            )
            logApply(openC, "added #include <linux/mnt_idmapping.h> directly after #include <linux/compat.h>")

            val idmap = f("include/linux/mnt_idmapping.h")
            if (!idmap.exists()) {
                idmap.writeText("/* Stub: mnt idmap helpers live in linux/fs.h on this sublevel. */\n")
                logApply(idmap, "stubbed missing include/linux/mnt_idmapping.h")
            }

            applyFdinfo(f("fs/notify/fdinfo.c"))
        }
        if (sublevel >= 123) {
            val memory = f("mm/memory.c")
            memory.deleteLine(Regex("""#include <linux/swap_slots\.h>"""))
            logApply(memory, "removed #include <linux/swap_slots.h> (now provided elsewhere on this baseline)")
        }
    }

    if (kmi == "android14-6.1") {
        if (sublevel <= 25) {
            val base = f("fs/proc/base.c")
            base.insertAfter(
                Regex("""^#include <trace/events/oom\.h>$"""),
                "#include <trace/hooks/sched.h>"
            )
            logApply(base, "added #include <trace/hooks/sched.h> directly after #include <trace/events/oom.h>")
        }
        if (sublevel <= 141) {
            val base = f("fs/proc/base.c")
            base.insertAfter(
                Regex("""^#include <linux/cpufreq_times\.h>$"""),
                "#include <linux/dma-buf.h>"
            )
            logApply(base, "added #include <linux/dma-buf.h> directly after #include <linux/cpufreq_times.h>")
        }
    }

    if (kmi == "android15-6.6") {
        if (sublevel <= 30) {
            applyAndroid15VmaBlock(f("fs/proc/task_mmu.c"), f("fs/namespace.c"))
        }
        if (sublevel <= 57) {
            val memory = f("mm/memory.c")
            memory.insertAfter(
                Regex("""^#include <linux/sched/sysctl\.h>$"""),
                "#include <linux/zswap.h>"
            )
            logApply(memory, "added #include <linux/zswap.h> directly after #include <linux/sched/sysctl.h>")
        }
        if (sublevel <= 92) {
            val base = f("fs/proc/base.c")
            base.insertAfter(
                Regex("""^#include <linux/cpufreq_times\.h>$"""),
                "#include <linux/dma-buf.h>"
            )
            logApply(base, "added #include <linux/dma-buf.h> directly after #include <linux/cpufreq_times.h>")
        }
    }

    if (kmi == "android16-6.12") {
        if (sublevel <= 38) {
            val exec = f("fs/exec.c")
            exec.insertAfterFirst(Regex("""^#include <linux/ksm\.h>$"""), "#include <linux/dma-buf.h>")
            logApply(exec, "added #include <linux/dma-buf.h> after <linux/ksm.h>")
        }
        if (sublevel >= 58) {
            val exec = f("fs/exec.c")
            exec.deleteLine(Regex("""^#include <linux/dma-buf\.h>$"""))
            logApply(exec, "removed #include <linux/dma-buf.h>")
        }
        if (sublevel >= 69) {
            val taskMmu = f("fs/proc/task_mmu.c")
            taskMmu.replaceEachLine(Regex("""vma_data_pages"""), "vma_pages")
            logApply(taskMmu, "renamed all occurrences of vma_data_pages to vma_pages (upstream helper rename on this baseline)")
        }
    }

}

fun postfix() {
    applyPostPatchFixups()
    if (kmi != "android17-6.18") {
        val fdinfo = f("fs/notify/fdinfo.c")
        if (fdinfo.exists()) {
            var src = fdinfo.readText()
            val wide = Regex("""static void show_fdinfo\(struct seq_file \*m, struct file \*f,\s*\n\s*void \(\*show\)\(struct seq_file \*m,\s*\n\s*struct fsnotify_mark \*mark,\s*\n\s*struct file \*file\)\)""")
            val fan2 = Regex("""static void fanotify_fdinfo\(struct seq_file \*m, struct fsnotify_mark \*mark\)""")
            val fan3 = Regex("""static void fanotify_fdinfo\(struct seq_file \*m, struct fsnotify_mark \*mark,\s*\n?\s*struct file \*file\)""")
            if (wide.containsMatchIn(src) && !fan3.containsMatchIn(src) && fan2.containsMatchIn(src)) {
                src = fan2.replaceFirst(src, "static void fanotify_fdinfo(struct seq_file *m, struct fsnotify_mark *mark,\n\t\t\t     struct file *file)")
                fdinfo.writeText(src)
                logPostfix(fdinfo, "widened fanotify_fdinfo() to match the SUSFS show_fdinfo() callback")
            }
        }
    }
}

fun revert() {
    if (kmi == "android12-5.10") {
        if (sublevel <= 43) {
            val file = f("fs/proc/base.c")
            file.replaceWholeLine(
                "size_t this_len = min_t(size_t, count, PAGE_SIZE);",
                "int this_len = min_t(int, count, PAGE_SIZE);"
            )
            logRevert(file, "restored 'int this_len = min_t(int, count, PAGE_SIZE);' declaration, undoing the size_t normalization")
        }
    }

    if (kmi == "android13-5.15") {
        if (sublevel <= 41) {
            val namespace = f("fs/namespace.c")
            namespace.deleteLine(Regex("""#include <linux/mnt_idmapping\.h>$"""))
            logRevert(namespace, "removed #include <linux/mnt_idmapping.h>")

            val openC = f("fs/open.c")
            openC.deleteLine(Regex("""#include <linux/mnt_idmapping\.h>$"""))
            logRevert(openC, "removed #include <linux/mnt_idmapping.h>")

        }
        if (sublevel >= 123) {
            val memory = f("mm/memory.c")
            memory.insertBefore(
                Regex("""#ifdef CONFIG_KSU_SUSFS_SUS_MAP"""),
                "#include <linux/swap_slots.h>"
            )
            logRevert(memory, "restored #include <linux/swap_slots.h> directly before #ifdef CONFIG_KSU_SUSFS_SUS_MAP")
        }
    }

    if (kmi == "android14-6.1") {
        if (sublevel <= 25) {
            val base = f("fs/proc/base.c")
            base.deleteLine(Regex("""^#include <trace/hooks/sched\.h>$"""))
            logRevert(base, "removed #include <trace/hooks/sched.h>")
        }
        if (sublevel <= 141) {
            val base = f("fs/proc/base.c")
            base.deleteLine(Regex("""^#include <linux/dma-buf\.h>$"""))
            logRevert(base, "removed #include <linux/dma-buf.h>")
        }
    }

    if (kmi == "android15-6.6") {
        if (sublevel <= 30) {
            revertAndroid15VmaBlock(f("fs/proc/task_mmu.c"), f("fs/namespace.c"))
        }
        if (sublevel <= 57) {
            val memory = f("mm/memory.c")
            memory.deleteLine(Regex("""^#include <linux/zswap\.h>$"""))
            logRevert(memory, "removed #include <linux/zswap.h>")
        }
        if (sublevel <= 92) {
            val base = f("fs/proc/base.c")
            base.deleteLine(Regex("""^#include <linux/dma-buf\.h>$"""))
            logRevert(base, "removed #include <linux/dma-buf.h>")
        }
    }

    if (kmi == "android16-6.12") {
        if (sublevel <= 38) {
            val exec = f("fs/exec.c")
            exec.deleteLine(Regex("""^#include <linux/dma-buf\.h>$"""))
            logRevert(exec, "removed #include <linux/dma-buf.h>")
        }
        if (sublevel >= 58) {
            val exec = f("fs/exec.c")
            exec.insertAfterFirst(Regex("""^#include """), "#include <linux/dma-buf.h>")
            logRevert(exec, "restored #include <linux/dma-buf.h> directly after the first #include line")
        }
        if (sublevel >= 69) {
            val taskMmu = f("fs/proc/task_mmu.c")
            taskMmu.replaceEachLine(Regex("""vma_pages"""), "vma_data_pages")
            logRevert(taskMmu, "renamed all occurrences of vma_pages back to vma_data_pages")
        }
    }
}


when (mode) {
    "apply" -> apply()
    "prepare-patch" -> preparePatch(File(args.getOrNull(2) ?: ""))
    "postfix" -> postfix()
    "revert" -> revert()
    else -> {
        println("Usage: kotlin SusfsCompat.kts <apply|prepare-patch|postfix|revert> [workDir] [patchFile]")
        exitProcess(1)
    }
}