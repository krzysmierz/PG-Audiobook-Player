package pg.audiobook.domain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** What a file says about itself. */
@Serializable
data class Tags(
    val title: String? = null, val album: String? = null, val author: String? = null, val narrator: String? = null,
    val year: Int? = null, val language: String? = null, val disc: Int? = null, val track: Int? = null,
)

/** The path is relative to the source. */
@Serializable
data class ScannedFile(val path: String, val tags: Tags = Tags())

/** The answer of the user about a folder. */
@Serializable
enum class SplitRule {
    @SerialName("one_book") ONE_BOOK,
    @SerialName("book_per_folder") BOOK_PER_FOLDER,
    @SerialName("book_per_file") BOOK_PER_FILE,
    @SerialName("skip") SKIP,
}

/** Files in the order of listening. The name is null for the whole source, which has a name of its own. */
@Serializable
data class FoundBook(val name: String?, val path: String, val files: List<String>)

@Serializable
data class UndecidedFiles(val path: String, val files: List<String>)

@Serializable
data class Grouping(val books: List<FoundBook>, val undecided: List<UndecidedFiles>)

private val discFolder = Regex("(cd|disc|disk|plyta|part|czesc|vol)[ ._-]*(\\d+)")
private val partName = Regex("(cd|disc|disk|plyta|part|czesc|cz)[ ._-]*\\d+")
private val leadingNumbers = Regex("^\\d+([ ._-]+\\d+)*")
private val byPath = compareBy<ScannedFile, String>(naturalOrder) { it.path }

/**
 * Finds the books of a source. Files are joined only when their names, numbers and tags agree, and the rest waits for
 * a decision. A decision in [rules] covers only the files of its folder that the automatic part cannot place.
 */
fun groupFiles(files: List<ScannedFile>, rules: Map<String, SplitRule> = emptyMap(), wholeSource: Boolean = false): Grouping {
    val sorted = files.sortedWith(byPath)
    if (wholeSource) return Grouping(if (files.isEmpty()) emptyList() else listOf(folderBook("", sorted)), emptyList())
    val books = mutableListOf<FoundBook>()
    val undecided = mutableListOf<UndecidedFiles>()
    joinDiscs(sorted.groupBy { folderOf(it.path) }).forEach { set ->
        val leftover = when (set.join) {
            Join.ONE_BOOK -> emptyList<ScannedFile>().also { books += folderBook(set.path, set.files) }
            Join.UNCERTAIN -> set.files
            Join.NONE -> splitFolder(set.path, set.files, books)
        }
        if (leftover.isEmpty()) return@forEach
        when (rules[set.path] ?: rules[folderOf(set.path)].takeIf { discNumber(set.path) != null }) {
            null -> undecided += UndecidedFiles(set.path, leftover.map { it.path })
            SplitRule.SKIP -> Unit
            SplitRule.ONE_BOOK -> books += folderBook(set.path, leftover)
            SplitRule.BOOK_PER_FILE -> leftover.mapTo(books, ::fileBook)
            SplitRule.BOOK_PER_FOLDER -> leftover.groupBy { folderOf(it.path) }.mapTo(books) { (path, inside) -> folderBook(path, inside) }
        }
    }
    return Grouping(books.sortedWith(compareBy(naturalOrder) { it.files.first() }), undecided)
}

/** Rebuilds the folders of [UndecidedFiles] from the paths alone, because the tags are not kept. */
fun undecidedFolders(paths: List<String>): List<UndecidedFiles> {
    val discs = discParents(paths.map(::folderOf).toSet())
    return paths.groupBy { path -> folderOf(path).let { folder -> folderOf(folder).takeIf { discs[it]?.contains(folder) == true } ?: folder } }
        .map { (folder, files) -> UndecidedFiles(folder, files.sortedWith(naturalOrder)) }
}

/** Folders with at least two numbered discs. */
private fun discParents(folders: Set<String>): Map<String, List<String>> =
    folders.filter { discNumber(it) != null }.groupBy(::folderOf).filterValues { it.size > 1 }

private enum class Join { ONE_BOOK, UNCERTAIN, NONE }

private class FileSet(val path: String, val files: List<ScannedFile>, val join: Join = Join.NONE)

private fun joinDiscs(folders: Map<String, List<ScannedFile>>): List<FileSet> {
    val discs = discParents(folders.keys)
    val others = folders.filterKeys { folder -> folder !in discs && folderOf(folder).let { discs[it]?.contains(folder) != true } }
    return others.map { FileSet(it.key, it.value) } + discs.flatMap { (parent, inside) ->
        val own = folders[parent].orEmpty()
        val albums = inside.map { disc -> folders.getValue(disc).mapNotNull { album(it)?.let(::withoutNumbers) }.toSet() }
        val names = albums.flatten().toSet()
        if (names.size > 1 && albums.all { it.size == 1 }) {
            return@flatMap (inside + parent).mapNotNull { folder -> folders[folder]?.let { FileSet(folder, it) } }
        }
        // Volumes can be parts of one recording or books of a series.
        val areUnnamedVolumes = names.isEmpty() && inside.any { fold(fileName(it)).startsWith("vol") }
        val isUncertain = own.isNotEmpty() || names.size > 1 || areUnnamedVolumes || !inside.allUnique(::discNumber)
        val all = (own + inside.flatMap(folders::getValue)).sortedWith(byPath)
        listOf(FileSet(parent, all, if (isUncertain) Join.UNCERTAIN else Join.ONE_BOOK))
    }
}

/** Adds the books it is sure about to [books] and returns the other files. */
private fun splitFolder(path: String, files: List<ScannedFile>, books: MutableList<FoundBook>): List<ScannedFile> {
    if (files.size == 1) {
        books += if (path.isEmpty()) fileBook(files.single()) else folderBook(path, files)
        return emptyList()
    }
    if (files.all { extensionOf(it.path) == "m4b" }) {
        if (areParts(files)) books += folderBook(path, files) else files.mapTo(books, ::fileBook)
        return emptyList()
    }
    val unnamed = files.filter { album(it) == null }
    val albums = (files - unnamed.toSet()).groupBy(::album).values
    return when {
        albums.isEmpty() -> splitByName(path, files, books)
        albums.size == 1 && unnamed.isEmpty() -> emptyList<ScannedFile>().also { books += folderBook(path, files) }
        albums.all { it.size == 1 } && areNumbered(files) -> files
        else -> unnamed.also {
            albums.mapTo(books) { if (it.size == 1) fileBook(it.single()) else FoundBook(it.first().tags.album?.trim(), path, order(it)) }
        }
    }
}

private fun splitByName(path: String, files: List<ScannedFile>, books: MutableList<FoundBook>): List<ScannedFile> {
    val names = files.groupBy { fold(withoutNumbers(fileTitle(it.path))) }
    val isOneName = names.size == 1 && names.keys.single().isNotEmpty() && files.allUnique { numbersIn(fileTitle(it.path)) }
    if (isOneName || areNumbered(files)) {
        books += folderBook(path, files)
        return emptyList()
    }
    val sure = names.filter { (name, group) -> name.isNotEmpty() && group.size > 1 && group.allUnique { numbersIn(fileTitle(it.path)) } }
    sure.values.mapTo(books) { FoundBook(withoutNumbers(fileTitle(it.first().path)), path, order(it)) }
    return names.filterKeys { it !in sure }.values.flatten().sortedWith(byPath)
}

private fun areParts(files: List<ScannedFile>): Boolean {
    if (files.distinctBy(::album).size == 1 && album(files.first()) != null && tagNumbers(files) != null) return true
    val names = files.map { fold(fileTitle(it.path)) }
    return names.all(partName::containsMatchIn) && names.distinctBy(::withoutNumbers).size == 1 && names.allUnique(::numbersIn)
}

/** Every name starts with another number and a single number has no gaps, unlike years. */
private fun areNumbered(files: List<ScannedFile>): Boolean {
    val numbers = files.map { numbersIn(leadingNumbers.find(fileTitle(it.path))?.value ?: return false) }
    if (!numbers.allUnique { it } || numbers.any { it.isEmpty() }) return false
    return numbers.any { it.size > 1 } || numbers.maxOf { it[0] } - numbers.minOf { it[0] } == files.size - 1L
}

/** Numbers from the tags count only when they are complete and do not repeat. */
private fun tagNumbers(files: List<ScannedFile>): Map<ScannedFile, Int>? {
    val numbers = files.map { (it.tags.disc ?: 0) to (it.tags.track ?: return null) }
    if (!numbers.allUnique { it }) return null
    return files.zip(numbers).sortedWith(compareBy({ it.second.first }, { it.second.second })).withIndex().associate { it.value.first to it.index }
}

private fun order(files: List<ScannedFile>): List<String> {
    val numbers = tagNumbers(files)
    val discs = files.associateWith { discNumber(folderOf(it.path)) }
    val areDiscs = null !in discs.values && files.distinctBy { folderOf(folderOf(it.path)) }.size == 1
    val sorted = when {
        numbers != null -> files.sortedBy(numbers::getValue)
        areDiscs -> files.sortedWith(compareBy(discs::getValue).then(byPath))
        else -> files.sortedWith(byPath)
    }
    return sorted.map { it.path }
}

private fun folderBook(path: String, files: List<ScannedFile>) = FoundBook(fileName(path).ifEmpty { null }, path, order(files))
private fun fileBook(file: ScannedFile) = FoundBook(fileTitle(file.path), file.path, listOf(file.path))
private fun album(file: ScannedFile) = file.tags.album?.trim()?.ifEmpty { null }?.let(::fold)
private fun discNumber(folder: String) = discFolder.matchEntire(fold(fileName(folder)))?.groupValues?.get(2)?.toLongOrNull()
private fun withoutNumbers(name: String) = name.replace(Regex("\\d+"), " ").replace(Regex("\\s+"), " ").trim(' ', '.', '_', '-', '–', ',', '#', '(', ')', '[', ']')
private fun <T, K> List<T>.allUnique(key: (T) -> K) = distinctBy(key).size == size
