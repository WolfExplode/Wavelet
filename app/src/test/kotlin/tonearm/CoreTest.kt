package tonearm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class CoreTest {
    private fun track(path: String, album: String = "A", artist: String = "X") = Track(
        0, path, path.substringBeforeLast('/'), path.substringAfterLast('/'), path.substringAfterLast('/'),
        artist, album, null, null, 0, 0, 0, 1000, 0, 0, 0)

    @Test fun repairsMojibakeOnly() {
        assertEquals("C’est la vie", fixMojibake("Câ€™est la vie"))
        assertEquals("Château", fixMojibake("Château"))
        assertEquals("ÂME", fixMojibake("ÂME"))
        assertEquals("아드리카 おちゃめ", fixMojibake("아드리카 おちゃめ"))
    }

    @Test fun splitsArtists() {
        assertEquals(listOf("Kendrick Lamar", "SZA"), splitArtists("Kendrick Lamar/ SZA"))
        assertEquals(listOf("AC/DC"), splitArtists("AC/DC"))
        assertEquals(1, splitArtists("HyunTaek \"DINY/iNID\" Yun").size)
    }

    @Test fun sortsNumbersNaturally() =
        assertEquals(listOf("1 a", "2 a", "10 a"), listOf("10 a", "2 a", "1 a").sortedBy(::sortKey))

    @Test fun formatsTimes() {
        assertEquals("2:38", clock(158_000)); assertEquals("1:00:05", clock(3_605_000))
    }

    @Test fun folderTreeStartsWhereItBranches() {
        val root = buildFolders(listOf(track("Music/Database/WWW/b.mp3"), track("Music/Database/LaTale/a.mp3"), track("Music/Database/LaTale/rated/c.mp3")))
        assertEquals("Music/Database", root.path)
        assertEquals(listOf("LaTale", "WWW"), root.children.map { it.name })
        assertEquals(2, root.children[0].all.size)
        assertEquals("rated", root.find("Music/Database/LaTale/rated")?.name)
    }

    @Test fun sameAlbumNameInTwoFoldersStaysApart() =
        assertEquals(2, LibraryData(listOf(track("a/1.mp3", "Hits"), track("b/2.mp3", "Hits"))).groups(GroupKind.ALBUM).size)

    @Test fun readsNamesAndNumbers() {
        assertEquals("ATB" to "9Pm (Till I Come)", nameParts("ATB - 9Pm (Till I Come).mp3"))
        assertEquals(null to "Original", nameParts("Original.mp3"))
        assertEquals(3, leadingInt("3/12")); assertEquals(0, leadingInt(null))
        assertEquals(2013, yearOf("2013-04-01")); assertEquals(0, yearOf("19040101T000000.000Z"))
    }

    @Test fun phoneCopyWinsButFoldersStayComplete() {
        val here = track("Music/WWW/a.mp3")
        val there = listOf(track("Music (network)/WWW/a.mp3"), track("Music (network)/LaTale/b.mp3")).map { it.copy(remote = "content://x/${it.key}") }
        val d = LibraryData(listOf(here) + there)
        assertEquals(listOf("Music/WWW/a.mp3", "Music (network)/LaTale/b.mp3"), d.tracks.map { it.key })
        assertEquals("Music (network)", d.picked.single().first)
        assertEquals(2, d.picked.single().second.all.size)
        assertEquals("WWW", d.folder("Music (network)/WWW")?.name)
    }

    @Test fun networkOnlyLibraryWorks() {
        val d = LibraryData(listOf(track("Music (network)/a.mp3").copy(remote = "content://x/a")))
        assertEquals(0, d.folders.all.size); assertEquals(1, d.tracks.size); assertEquals(1, d.picked.single().second.tracks.size)
    }

    @Test fun filtersHitTheirGain() {
        assertEquals(6.0, Biquad.peak(1000.0, 6.0, 48000).gainDb(1000.0, 48000), 0.01)
        assertEquals(0.0, Biquad.peak(1000.0, 6.0, 48000).gainDb(40.0, 48000), 0.1)
        val low = Biquad.shelf(100.0, 8.0, 48000, false); val high = Biquad.shelf(8000.0, -8.0, 48000, true)
        assertEquals(8.0, low.gainDb(10.0, 48000), 0.1); assertEquals(0.0, low.gainDb(10000.0, 48000), 0.1)
        assertEquals(-8.0, high.gainDb(23000.0, 48000), 0.2); assertEquals(0.0, high.gainDb(100.0, 48000), 0.1)
    }

    private fun run(s: EqSettings, amp: Double): Double {
        val eq = Equalizer(48000, 2).apply { use(s) }
        var peak = 0.0
        for (n in 0 until 48000) {
            val f = DoubleArray(2) { amp * sin(2 * PI * 1000 * n / 48000) }
            eq.frame(f)
            if (n > 24000) peak = maxOf(peak, abs(f[0]))
        }
        return peak
    }

    @Test fun equalizerBoostsNeverClipsAndBypasses() {
        val boost = EqSettings(on = true, gains = List(10) { if (it == 5) 6f else 0f })
        assertEquals(0.1995, run(boost, 0.1), 0.002)
        assertTrue(run(boost.copy(preamp = 12f), 0.9) <= 1.0)
        assertEquals(0.5, run(boost.copy(on = false), 0.5), 1e-9)
    }
}
