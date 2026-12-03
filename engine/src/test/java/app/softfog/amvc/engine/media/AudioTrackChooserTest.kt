package app.softfog.amvc.engine.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioTrackChooserTest {
    private fun audio(i: Int, lang: String?, vararg disposition: String) =
        ProbedStream(i, buildMap {
            put("type", "audio")
            lang?.let { put("language", it) }
            if (disposition.isNotEmpty()) put("disposition", disposition.joinToString(","))
        })

    @Test fun preferredLanguageDefaultFirst() {
        val c = AudioTrackChooser.choose(listOf(audio(1, "jpn", "default"), audio(2, "eng"), audio(3, "eng", "default")))
        assertEquals(3, c.stream!!.index)
        assertFalse(c.needsReview)
    }

    @Test fun commentaryNeverPicked() {
        val c = AudioTrackChooser.choose(listOf(audio(1, "eng", "comment", "default"), audio(2, "eng")))
        assertEquals(2, c.stream!!.index)
    }

    @Test fun singleTrackWhateverItsLanguage() {
        val c = AudioTrackChooser.choose(listOf(audio(1, "jpn")))
        assertEquals(1, c.stream!!.index)
        assertFalse(c.needsReview)
    }

    @Test fun noMatchGoesToReview() {
        val c = AudioTrackChooser.choose(listOf(audio(1, null), audio(2, "fre", "default")))
        assertTrue(c.needsReview)
        assertEquals(2, c.stream!!.index)
        assertNull(AudioTrackChooser.choose(emptyList()).stream)
    }

    @Test fun languageCodes() {
        assertEquals("eng", AudioTrackChooser.normalise("en"))
        assertEquals("deu", AudioTrackChooser.normalise("ger"))
        assertEquals("deu", AudioTrackChooser.normalise("de"))
        val c = AudioTrackChooser.choose(listOf(audio(1, "ja"), audio(2, "en")), "eng")
        assertEquals(2, c.stream!!.index)
    }
}
