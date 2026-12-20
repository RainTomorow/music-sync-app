package com.musicsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncPlannerTest {
    private val t = 1_700_000_000L

    private fun synced(vararg files: Pair<String, Pair<Long, Long>>) =
        files.associate { (f, s) -> f to ManifestEntry(s.first, s.second, s.first, s.second) }

    @Test
    fun noManifestMeansNoDeletions() {
        val plan = planSync(SyncMode.MERGE, mapOf("a.flac" to (t to 10L)), mapOf("b.flac" to (t to 20L)), emptyMap())
        assertEquals(listOf("a.flac"), plan.toUpload)
        assertEquals(listOf("b.flac"), plan.toDownload)
        assertTrue(plan.deleteRemote.isEmpty() && plan.deleteLocal.isEmpty())
    }

    @Test
    fun deletedOnPhoneIsDeletedOnPiInMergeAndPush() {
        val manifest = synced("a.flac" to (t to 10L))
        val remote = mapOf("a.flac" to (t to 10L))
        for (mode in listOf(SyncMode.MERGE, SyncMode.PUSH)) {
            val plan = planSync(mode, emptyMap(), remote, manifest)
            assertEquals(listOf("a.flac"), plan.deleteRemote)
            assertTrue(plan.toDownload.isEmpty())
        }
    }

    @Test
    fun pullRestoresFileDeletedOnPhone() {
        val plan = planSync(SyncMode.PULL, emptyMap(), mapOf("a.flac" to (t to 10L)), synced("a.flac" to (t to 10L)))
        assertEquals(listOf("a.flac"), plan.toDownload)
        assertTrue(plan.deleteRemote.isEmpty())
    }

    @Test
    fun deletedOnPiIsDeletedOnPhoneInMergeAndPull() {
        val manifest = synced("a.flac" to (t to 10L))
        val local = mapOf("a.flac" to (t to 10L))
        for (mode in listOf(SyncMode.MERGE, SyncMode.PULL)) {
            assertEquals(listOf("a.flac"), planSync(mode, local, emptyMap(), manifest).deleteLocal)
        }
    }

    @Test
    fun deletedHereEditedThereAsksUnlessAutoMergeNewer() {
        val manifest = synced("a.flac" to (t to 10L))
        val retaggedOnPi = mapOf("a.flac" to (t + 100 to 12L))
        // Deleted on the phone, retagged on the Pi since the last sync: asked (delete vs restore) ...
        val ask = planSync(SyncMode.MERGE, emptyMap(), retaggedOnPi, manifest)
        assertEquals(listOf("a.flac"), ask.deleteRemote)
        assertTrue(ask.toDownload.isEmpty())
        // ... or, with auto-merge newer, the edited copy is brought back without asking.
        val auto = planSync(SyncMode.MERGE, emptyMap(), retaggedOnPi, manifest, autoMergeNewer = true)
        assertEquals(listOf("a.flac"), auto.toDownload)
        assertTrue(auto.deleteRemote.isEmpty())
        // Same the other way: deleted on the Pi, edited on the phone.
        val editedOnPhone = mapOf("a.flac" to (t + 100 to 12L))
        assertEquals(listOf("a.flac"), planSync(SyncMode.MERGE, editedOnPhone, emptyMap(), manifest).deleteLocal)
        val auto2 = planSync(SyncMode.MERGE, editedOnPhone, emptyMap(), manifest, autoMergeNewer = true)
        assertEquals(listOf("a.flac"), auto2.toUpload)
        assertTrue(auto2.deleteLocal.isEmpty())
    }

    @Test
    fun mergeAsksAboutEveryDifferenceUnlessAutoMergeNewer() {
        val manifest = synced("list.m3u" to (t to 100L), "a.flac" to (t to 10L))
        val local = mapOf("list.m3u" to (t + 60 to 120L), "a.flac" to (t to 10L))
        val remote = mapOf("list.m3u" to (t to 100L), "a.flac" to (t + 60 to 11L))
        val ask = planSync(SyncMode.MERGE, local, remote, manifest)
        assertEquals(setOf("list.m3u", "a.flac"), ask.conflicts.map { it.file }.toSet())
        assertTrue(ask.toUpload.isEmpty() && ask.toDownload.isEmpty())

        val auto = planSync(SyncMode.MERGE, local, remote, manifest, autoMergeNewer = true)
        assertEquals(listOf("list.m3u"), auto.toUpload)
        assertEquals(listOf("a.flac"), auto.toDownload)
        assertTrue(auto.conflicts.isEmpty())
    }

    @Test
    fun autoMergeNewerStillAsksWhenTimesAreEqual() {
        val plan = planSync(SyncMode.MERGE, mapOf("a.flac" to (t to 10L)), mapOf("a.flac" to (t + 1 to 12L)),
            emptyMap(), autoMergeNewer = true)
        assertEquals(listOf("a.flac"), plan.conflicts.map { it.file })
    }

    @Test
    fun pushMakesThePiAnExactCopy() {
        // A full overwrite: every phone file is uploaded (newer Pi copies and identical ones too) and
        // Pi-only files are removed, even with no manifest at all.
        val local = mapOf("a.flac" to (t to 10L), "same.flac" to (t to 5L), "new.flac" to (t to 7L))
        val remote = mapOf("a.flac" to (t + 500 to 11L), "same.flac" to (t to 5L), "piOnly.flac" to (t to 9L))
        val plan = planSync(SyncMode.PUSH, local, remote, emptyMap())
        assertEquals(setOf("a.flac", "same.flac", "new.flac"), plan.toUpload.toSet())
        assertEquals(listOf("piOnly.flac"), plan.deleteRemote)
        assertTrue(plan.toDownload.isEmpty() && plan.deleteLocal.isEmpty() && plan.conflicts.isEmpty())
    }

    @Test
    fun pullMakesThePhoneAnExactCopy() {
        val local = mapOf("a.flac" to (t + 500 to 11L), "same.flac" to (t to 5L), "phoneOnly.flac" to (t to 9L))
        val remote = mapOf("a.flac" to (t to 10L), "same.flac" to (t to 5L), "new.flac" to (t to 7L))
        val plan = planSync(SyncMode.PULL, local, remote, emptyMap())
        assertEquals(setOf("a.flac", "same.flac", "new.flac"), plan.toDownload.toSet())
        assertEquals(listOf("phoneOnly.flac"), plan.deleteLocal)
        assertTrue(plan.toUpload.isEmpty() && plan.deleteRemote.isEmpty())
    }

    @Test
    fun pushOverwritesFilesRecordedAsInSyncAndMovedFiles() {
        val manifest = synced("a.flac" to (t to 10L), "Old/b.flac" to (t to 20L))
        val local = mapOf("a.flac" to (t to 10L), "New/b.flac" to (t to 20L))
        val remote = mapOf("a.flac" to (t to 10L), "Old/b.flac" to (t to 20L))
        val push = planSync(SyncMode.PUSH, local, remote, manifest)
        assertEquals(setOf("a.flac", "New/b.flac"), push.toUpload.toSet())
        assertEquals(listOf("Old/b.flac"), push.deleteRemote)
        assertTrue(push.renameRemote.isEmpty())
        val pull = planSync(SyncMode.PULL, local, remote, manifest)
        assertEquals(setOf("a.flac", "Old/b.flac"), pull.toDownload.toSet())
        assertEquals(listOf("New/b.flac"), pull.deleteLocal)
        assertTrue(pull.renameLocal.isEmpty())
    }

    @Test
    fun editedOnBothSidesIsAConflict() {
        val manifest = synced("a.flac" to (t to 10L))
        val plan = planSync(SyncMode.MERGE, mapOf("a.flac" to (t + 60 to 11L)), mapOf("a.flac" to (t + 90 to 12L)), manifest)
        assertEquals(listOf("a.flac"), plan.conflicts.map { it.file })
    }

    @Test
    fun unchangedOutOfSyncTimestampsAreLeftAlone() {
        // e.g. an SD-card copy whose mtime couldn't be set, recorded as-is at the last sync
        val manifest = mapOf("a.flac" to ManifestEntry(t + 500, 10L, t, 10L))
        val plan = planSync(SyncMode.MERGE, mapOf("a.flac" to (t + 500 to 10L)), mapOf("a.flac" to (t to 10L)), manifest)
        assertTrue(plan.conflicts.isEmpty() && plan.toUpload.isEmpty() && plan.toDownload.isEmpty())
    }

    @Test
    fun moveOnPhoneBecomesRenameOnPi() {
        val manifest = synced("Old/a.flac" to (t to 10L))
        val plan = planSync(SyncMode.MERGE, mapOf("New/a.flac" to (t to 10L)), mapOf("Old/a.flac" to (t to 10L)), manifest)
        assertEquals(listOf(Rename("Old/a.flac", "New/a.flac")), plan.renameRemote)
        assertTrue(plan.toUpload.isEmpty() && plan.deleteRemote.isEmpty())
    }

    @Test
    fun moveOnPiBecomesRenameOnPhoneUnlessSaf() {
        val manifest = synced("Old/a.flac" to (t to 10L))
        val local = mapOf("Old/a.flac" to (t to 10L))
        val remote = mapOf("New/a.flac" to (t to 10L))
        assertEquals(listOf(Rename("Old/a.flac", "New/a.flac")), planSync(SyncMode.MERGE, local, remote, manifest).renameLocal)
        val saf = planSync(SyncMode.MERGE, local, remote, manifest, canRenameLocal = false)
        assertTrue(saf.renameLocal.isEmpty())
        assertEquals(listOf("New/a.flac"), saf.toDownload)
        assertEquals(listOf("Old/a.flac"), saf.deleteLocal)
    }

    @Test
    fun ambiguousMovesAreNotRenames() {
        val manifest = synced("a.flac" to (t to 10L), "b.flac" to (t to 10L))
        val plan = planSync(SyncMode.MERGE, mapOf("c.flac" to (t to 10L)), mapOf("a.flac" to (t to 10L), "b.flac" to (t to 10L)), manifest)
        assertTrue(plan.renameRemote.isEmpty())
        assertEquals(listOf("c.flac"), plan.toUpload)
        assertEquals(setOf("a.flac", "b.flac"), plan.deleteRemote.toSet())
    }

    @Test
    fun manifestLeavesOutUnresolvedConflicts() {
        val previous = synced("a.flac" to (t to 10L), "b.flac" to (t to 10L))
        val local = mapOf("a.flac" to (t + 60 to 11L), "b.flac" to (t to 10L), "c.flac" to (t to 5L))
        val remote = mapOf("a.flac" to (t + 90 to 12L), "b.flac" to (t to 10L), "c.flac" to (t to 5L))
        val result = buildManifest(local, remote, previous, transferred = emptySet())
        assertEquals(setOf("b.flac", "c.flac"), result.keys)
    }

    @Test
    fun ignoredNames() {
        assertTrue(isIgnoredName(".trash") && isIgnoredName(".nomedia") && isIgnoredName("song.flac.tmp"))
        assertTrue(!isIgnoredName("song.flac"))
    }
}
