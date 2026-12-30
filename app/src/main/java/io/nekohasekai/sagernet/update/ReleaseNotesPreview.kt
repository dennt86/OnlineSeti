package app.qthrone.mobile.update

import java.text.BreakIterator
import java.util.Locale
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

// Use the runtime's Unicode rules. Fall back to the platform character
// iterator on Android versions whose regex engine lacks extended clusters.
private val grapheme = try {
    Pattern.compile("\\X")
} catch (_: PatternSyntaxException) {
    null
}

internal fun releaseNotesPreview(notes: String, clusterPattern: Pattern? = grapheme): String {
    val limit = 4000
    if (notes.length <= limit) return notes

    // Match against the full string so the boundary has its right-hand context.
    val clusters = clusterPattern?.matcher(notes) ?: run {
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(notes)
        var cut = iterator.preceding(limit)
        // Older character iterators can split emoji sequences.
        while (cut > 0 && notes.insideEmoji(cut)) cut = iterator.previous()
        return notes.take(cut) + "…"
    }
    var end = 0
    while (clusters.find() && clusters.end() < limit) {
        end = clusters.end()
    }
    return notes.take(end) + "…"
}

private fun String.insideEmoji(cut: Int): Boolean {
    val next = codePointAt(cut)
    // Keep subdivision flag tags, including CANCEL TAG, with their base emoji.
    if (next in 0xE0020..0xE007F) return true
    if (next == 0x200D || codePointBefore(cut) == 0x200D || next in 0x1F3FB..0x1F3FF) return true

    // Regional indicators pair from the start of the run, even for adjacent flags.
    if (next !in 0x1F1E6..0x1F1FF) return false
    var start = cut
    while (start > 0 && codePointBefore(start) in 0x1F1E6..0x1F1FF) start -= 2
    return (cut - start) % 4 != 0
}
