package pg.audiobook.domain

import java.text.Normalizer

private val digits = Regex("\\d+")
private val pieces = Regex("\\d+|\\D")

/** Lower case without diacritics, for comparing names and searching. */
fun fold(text: String): String =
    Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD).filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }
        .replace('ł', 'l')

/**
 * Numbers by value, letters in the Polish order and folders level by level. An own order instead of the system
 * collation, because both platforms must put the files of a book in the same order.
 */
val naturalOrder: Comparator<String> = Comparator { a, b ->
    val left = a.split('/')
    val right = b.split('/')
    left.zip(right).firstNotNullOfOrNull { (x, y) -> compareNames(x, y).takeIf { it != 0 } }
        ?: left.size.compareTo(right.size).takeIf { it != 0 }
        ?: a.compareTo(b)
}

private fun compareNames(a: String, b: String): Int {
    val left = pieces.findAll(Normalizer.normalize(a.lowercase(), Normalizer.Form.NFC)).map { it.value }.toList()
    val right = pieces.findAll(Normalizer.normalize(b.lowercase(), Normalizer.Form.NFC)).map { it.value }.toList()
    left.zip(right).forEach { (x, y) ->
        val order = if (x[0].isDigit() && y[0].isDigit()) compareNumbers(x, y) else compareLetters(x[0], y[0])
        if (order != 0) return order
    }
    return left.size.compareTo(right.size)
}

private fun compareNumbers(a: String, b: String): Int {
    val x = a.trimStart('0')
    val y = b.trimStart('0')
    return compareValuesBy(x, y, { it.length }, { it })
}

/** A letter with a mark comes right after the plain one, which gives the Polish alphabet. */
private fun compareLetters(a: Char, b: Char): Int = compareValuesBy(a, b, { fold(it.toString()).firstOrNull() ?: it }, { it })

internal fun numbersIn(name: String): List<Long> = digits.findAll(name).mapNotNull { it.value.toLongOrNull() }.toList()

fun fileName(path: String) = path.substringAfterLast('/')
fun fileTitle(path: String) = fileName(path).substringBeforeLast('.')
fun folderOf(path: String) = path.substringBeforeLast('/', "")
fun extensionOf(path: String) = fileName(path).substringAfterLast('.', "").lowercase()
