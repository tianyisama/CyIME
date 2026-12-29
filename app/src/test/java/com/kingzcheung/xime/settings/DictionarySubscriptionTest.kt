package com.kingzcheung.xime.settings

import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DictionarySubscriptionTest {
    @get:Rule val temp = TemporaryFolder()
    private val fileUrl = "https://dictionary.test/words.dict.yaml"
    private fun words(vararg rows: String) = ("---\nname: sample\nversion: \"1\"\n...\n" + rows.joinToString("\n", postfix = "\n")).toByteArray()
    private val first = words("测试词\tce shi ci\t5000", "旧词条\tjiu ci tiao\t30")
    private val second = words("测试词\tce shi ci\t3", "新词条\txin ci tiao\t70")

    private class Transport : DictionarySourceFetcher {
        data class Reply(val bytes: ByteArray, val etag: String = "", val error: Exception? = null)
        val replies = mutableMapOf<String, Reply>()
        val calls = mutableListOf<Triple<String, String, String>>()
        var beforeReply: (() -> Unit)? = null
        override suspend fun fetch(url: String, etag: String, lastModified: String, target: File, maxBytes: Long,
            progress: (Long, Long) -> Unit): DictionarySourceResponse {
            calls += Triple(url, etag, lastModified)
            beforeReply?.invoke()
            val reply = replies[url] ?: throw IOException("No test resource")
            reply.error?.let { throw it }
            if (reply.etag.isNotBlank() && etag == reply.etag) return DictionarySourceResponse(true, etag, "")
            require(reply.bytes.size <= maxBytes)
            target.writeBytes(reply.bytes)
            progress(reply.bytes.size.toLong(), reply.bytes.size.toLong())
            return DictionarySourceResponse(false, reply.etag, "", CellDictionaryStore.digest(reply.bytes))
        }
    }

    private fun activate(store: CellDictionaryStore) = store.activate(store.read().selected, store.read().selectedEnglish) { _, _, _ -> }

    @Test fun subscribedMixedWordsSurviveRollbackAndRetireWithTheirVersion() = runBlocking {
        val store = CellDictionaryStore(temp.newFolder())
        val source = DictionarySubscriptionStore(store).add("测试", fileUrl, DictionarySubscription.FILE)
        val mixed = "# Rime user dictionary\nU盘\tu pan \tc=0 d=0 t=1\n".toByteArray()
        val transport = Transport().apply { replies[fileUrl] = Transport.Reply(mixed, "v1") }
        val manager = DictionarySubscriptionManager(store, transport)
        manager.sync(source.id, selectNew = true)
        val old = store.read().selected.single()
        activate(store)
        assertTrue(store.mixedWordsFile(old).readText().contains("U盘"))
        transport.replies[fileUrl] = Transport.Reply(second, "v2")
        manager.sync(source.id)
        store.updateState { it.copy(builtinUpdatePending = true) }
        assertThrows(IOException::class.java) {
            store.activate(setOf(old), true) { ids, _, _ -> if (old !in ids) throw IOException("deploy") }
        }
        assertTrue(store.mixedWordsFile(old).exists())
        assertTrue(CellWordAutoUpdate.shouldApply(store.read()))
        activate(store)
        assertFalse(store.mixedWordsFile(old).exists())
        assertFalse(store.read().pending)
    }

    @Test fun directSubscriptionKeepsItsIdentityAndReplacesWordsOnlyAfterDeployment() = runBlocking {
        val store = CellDictionaryStore(temp.newFolder())
        val sources = DictionarySubscriptionStore(store)
        val source = sources.add("测试", fileUrl, DictionarySubscription.FILE)
        val transport = Transport().apply { replies[fileUrl] = Transport.Reply(first, "v1") }
        val manager = DictionarySubscriptionManager(store, transport)
        manager.sync(source.id, selectNew = true)
        val oldId = store.read().subscriptions.single().entries.single().dictionaryId
        activate(store)
        transport.replies[fileUrl] = Transport.Reply(second, "v2")
        manager.sync(source.id)
        val entry = store.read().subscriptions.single().entries.single()
        assertEquals(source.id, store.read().subscriptions.single().id)
        assertEquals(oldId, entry.dictionaryId)
        assertNotEquals(oldId, entry.pendingDictionaryId)
        assertEquals(setOf(oldId), store.read().selected)
        assertEquals(setOf(oldId), store.read().applied)
        assertTrue(store.dictionaryFile(oldId).readText().contains("旧词条"))
        assertTrue(store.read().subscriptionUpdatesPending)
        assertTrue(CellWordAutoUpdate.shouldApply(store.read()))
        activate(store)
        val newId = store.read().subscriptions.single().entries.single().dictionaryId
        assertEquals(entry.pendingDictionaryId, newId)
        assertEquals(setOf(newId), store.read().applied)
        assertEquals(setOf(newId), store.read().selected)
        assertFalse(store.read().pending)
        assertFalse(store.dictionaryFile(oldId).exists())
        val actual = store.dictionaryFile(newId).readText()
        assertTrue(actual.contains("name: cell_$newId\n"))
        assertTrue(actual.contains("测试词\tce shi ci\t3"))
        assertTrue(actual.contains("新词条"))
        assertFalse(actual.contains("旧词条"))
    }

    @Test fun failedDeploymentRestoresTheLastAppliedFilesAndKeepsTheValidatedUpdateForRetry() = runBlocking {
        val store = CellDictionaryStore(temp.newFolder())
        val source = DictionarySubscriptionStore(store).add("测试", fileUrl, DictionarySubscription.FILE)
        val transport = Transport().apply { replies[fileUrl] = Transport.Reply(first) }
        val manager = DictionarySubscriptionManager(store, transport)
        manager.sync(source.id, selectNew = true)
        activate(store)
        val old = store.read()
        transport.replies[fileUrl] = Transport.Reply(second)
        manager.sync(source.id)
        val pending = store.read().subscriptions.single().entries.single().pendingDictionaryId
        val attempted = mutableListOf<Set<String>>()
        assertThrows(IllegalStateException::class.java) {
            store.activate(store.read().selected, false) { ids, _, _ ->
                attempted += ids
                if (attempted.size == 1) error("Deployment failed")
                assertTrue(store.dictionaryFile(ids.single()).readText().contains("旧词条"))
            }
        }
        assertEquals(listOf(setOf(pending), old.applied), attempted)
        assertEquals(old.applied, store.read().applied)
        assertEquals(old.selected, store.read().selected)
        assertTrue(store.read().pending)
        assertTrue(store.dictionaryFile(pending).isFile)
        activate(store)
        assertFalse(store.read().pending)
    }

    @Test fun networkAndInvalidDataFailuresLeaveTheEnabledDictionaryUntouched() = runBlocking {
        val store = CellDictionaryStore(temp.newFolder())
        val source = DictionarySubscriptionStore(store).add("测试", fileUrl, DictionarySubscription.FILE)
        val transport = Transport().apply { replies[fileUrl] = Transport.Reply(first) }
        val manager = DictionarySubscriptionManager(store, transport)
        manager.sync(source.id, selectNew = true)
        activate(store)
        val old = store.read()
        val file = store.dictionaryFile(old.applied.single()).readBytes()
        for (reply in listOf(Transport.Reply(byteArrayOf(), error = IOException("offline")), Transport.Reply(byteArrayOf(1, 2)))) {
            transport.replies[fileUrl] = reply
            assertThrows(Exception::class.java) { runBlocking { manager.sync(source.id) } }
            assertEquals(old.applied, store.read().applied)
            assertEquals(old.subscriptions.single().entries, store.read().subscriptions.single().entries)
            assertArrayEquals(file, store.dictionaryFile(old.applied.single()).readBytes())
            assertTrue(store.read().subscriptions.single().error.isNotBlank())
        }
    }

    @Test fun conditionalRequestsAndIdenticalBytesDoNotCreateNewVersions() = runBlocking {
        val store = CellDictionaryStore(temp.newFolder())
        val source = DictionarySubscriptionStore(store).add("测试", fileUrl, DictionarySubscription.FILE)
        val transport = Transport().apply { replies[fileUrl] = Transport.Reply(first, "tag") }
        val manager = DictionarySubscriptionManager(store, transport)
        manager.sync(source.id, selectNew = true)
        activate(store)
        val old = store.read()
        assertFalse(manager.sync(source.id).changed)
        assertEquals("tag", transport.calls.last().second)
        transport.replies[fileUrl] = Transport.Reply(first)
        assertFalse(manager.sync(source.id).changed)
        assertEquals(old.installed, store.read().installed)
        assertFalse(store.read().pending)
        assertEquals("", store.read().subscriptions.single().entries.single().etag)
    }

    @Test fun editingTheUrlPreservesSelectionAndRejectsAnInFlightOldResponse() = runBlocking {
        val store = CellDictionaryStore(temp.newFolder())
        val sources = DictionarySubscriptionStore(store)
        val source = sources.add("测试", fileUrl, DictionarySubscription.FILE)
        val transport = Transport().apply { replies[fileUrl] = Transport.Reply(first, "tag") }
        val manager = DictionarySubscriptionManager(store, transport)
        manager.sync(source.id, selectNew = true)
        activate(store)
        val old = store.read()
        val replacement = "https://mirror.test/new.dict.yaml"
        transport.replies[fileUrl] = Transport.Reply(second, "changed")
        transport.beforeReply = { sources.edit(source.id, "新名称", replacement, DictionarySubscription.FILE, true, 6) }
        assertThrows(SubscriptionChanged::class.java) { runBlocking { manager.sync(source.id) } }
        assertEquals(old.applied, store.read().applied)
        assertEquals(replacement, store.read().subscriptions.single().url)
        assertEquals("", store.read().subscriptions.single().error)
        transport.beforeReply = null
        transport.replies[replacement] = Transport.Reply(first)
        manager.sync(source.id)
        assertEquals(old.applied, store.read().applied)
        assertEquals("", transport.calls.last().second)
        assertEquals(source.id, store.read().subscriptions.single().id)
        assertFalse(store.read().pending)
    }

    @Test fun deletingASourceDuringDownloadDoesNotResurrectIt() = runBlocking {
        val store = CellDictionaryStore(temp.newFolder())
        val sources = DictionarySubscriptionStore(store)
        val source = sources.add("测试", fileUrl, DictionarySubscription.FILE)
        val transport = Transport().apply {
            replies[fileUrl] = Transport.Reply(first)
            beforeReply = { sources.remove(source.id) }
        }
        assertThrows(SubscriptionChanged::class.java) { runBlocking { DictionarySubscriptionManager(store, transport).sync(source.id) } }
        assertTrue(store.read().subscriptions.isEmpty())
        assertTrue(store.read().installed.isEmpty())
    }

    @Test fun sourceVersionsNeverOverwriteOrDeleteAnIndependentLocalImport() = runBlocking {
        val store = CellDictionaryStore(temp.newFolder())
        val local = store.installFile(first.inputStream())
        val sources = DictionarySubscriptionStore(store)
        val source = sources.add("测试", fileUrl, DictionarySubscription.FILE)
        val transport = Transport().apply { replies[fileUrl] = Transport.Reply(first) }
        val manager = DictionarySubscriptionManager(store, transport)
        manager.sync(source.id, selectNew = true)
        val subscribed = store.read().subscriptions.single().entries.single().dictionaryId
        assertNotEquals(local.id, subscribed)
        activate(store)
        transport.replies[fileUrl] = Transport.Reply(second)
        manager.sync(source.id)
        activate(store)
        sources.remove(source.id)
        assertTrue(store.dictionaryFile(local.id).readText().contains("旧词条"))
        assertTrue(store.read().subscriptions.isEmpty())
        assertEquals(2, store.read().installed.size)
    }

    @Test fun userSelectionsMadeDuringDeploymentRemainPending() = runBlocking {
        val store = CellDictionaryStore(temp.newFolder())
        val source = DictionarySubscriptionStore(store).add("测试", fileUrl, DictionarySubscription.FILE)
        val transport = Transport().apply { replies[fileUrl] = Transport.Reply(first) }
        val manager = DictionarySubscriptionManager(store, transport)
        manager.sync(source.id, selectNew = true)
        activate(store)
        val extra = store.installFile(words("另外词\tling wai ci\t200").inputStream())
        transport.replies[fileUrl] = Transport.Reply(second)
        manager.sync(source.id)
        store.activate(store.read().selected, false) { _, _, _ -> store.select(extra.id, true) }
        assertTrue(extra.id in store.read().selected)
        assertFalse(extra.id in store.read().applied)
        assertTrue(store.read().pending)
    }

    @Test fun retryScheduleHandlesFailuresRestartsAndClockChanges() {
        val source = DictionarySubscription("x", "测试", fileUrl, lastAttemptAt = 10_000, lastSuccessAt = 10_000)
        assertFalse(source.due(10_001))
        assertTrue(source.due(10_000 + 24L * 60 * 60 * 1000))
        val failed = source.copy(lastAttemptAt = 20_000)
        assertFalse(failed.due(20_001))
        assertTrue(failed.due(20_000 + DictionarySubscription.RETRY_MS))
        assertTrue(failed.due(100))
    }

    @Test fun oldStateWithoutSubscriptionsStillLoads() {
        val store = CellDictionaryStore(temp.newFolder())
        File(store.directory, "state.json").writeText("{\"installed\":[],\"selected\":[],\"applied\":[]}")
        assertTrue(store.read().subscriptions.isEmpty())
        assertFalse(store.read().pending)
    }

    @Test fun cancellingAfterDownloadCannotPublishANewVersion() = runBlocking {
        val store = CellDictionaryStore(temp.newFolder())
        val source = DictionarySubscriptionStore(store).add("测试", fileUrl, DictionarySubscription.FILE)
        val transport = Transport().apply { replies[fileUrl] = Transport.Reply(first) }
        DictionarySubscriptionManager(store, transport).sync(source.id, selectNew = true)
        activate(store)
        val old = store.read()
        val cancelled = DictionarySourceFetcher { _, _, _, target, _, _ ->
            target.writeBytes(second)
            currentCoroutineContext().cancel()
            DictionarySourceResponse(false, "", "", CellDictionaryStore.digest(second))
        }
        assertThrows(CancellationException::class.java) {
            runBlocking { DictionarySubscriptionManager(store, cancelled).sync(source.id) }
        }
        assertEquals(old.applied, store.read().applied)
        assertEquals(old.subscriptions.single().entries, store.read().subscriptions.single().entries)
        assertEquals(old.installed, store.read().installed)
    }

    @Test fun aSourceWithAutomaticUpdatesDisabledKeepsManualUpdatesPending() = runBlocking {
        val store = CellDictionaryStore(temp.newFolder())
        val source = DictionarySubscriptionStore(store).add("测试", fileUrl, DictionarySubscription.FILE, autoUpdate = false)
        val transport = Transport().apply { replies[fileUrl] = Transport.Reply(first) }
        val manager = DictionarySubscriptionManager(store, transport)
        manager.sync(source.id, selectNew = true)
        activate(store)
        transport.replies[fileUrl] = Transport.Reply(second)
        manager.sync(source.id)
        assertTrue(store.read().pending)
        assertFalse(CellWordAutoUpdate.shouldApply(store.read()))
    }

    @Test fun anInterruptedFilePublicationLeavesNoPartiallyInstalledVersion() = runBlocking {
        val store = CellDictionaryStore(temp.newFolder())
        val sources = DictionarySubscriptionStore(store)
        val source = sources.add("测试", fileUrl, DictionarySubscription.FILE)
        val id = "local_" + "c".repeat(24)
        val converted = temp.newFile().apply { writeText("name: cell_$id\n...\n测试词\tce shi ci\t100\n") }
        val english = temp.newFile().apply { writeText("example\n") }
        File(store.directory, "cell_$id.en.txt").mkdirs()
        val stage = StagedSubscribedDictionary("file", InstalledCellDictionary(id, "测试", "订阅词库", 1,
            sha256 = "test", english = 1), converted, english, null)
        assertThrows(Exception::class.java) {
            sources.publish(source, "测试", listOf(SubscribedDictionary("file", "测试", fileUrl)),
                listOf(stage), "", "", 1, true)
        }
        assertTrue(store.read().installed.isEmpty())
        assertTrue(store.read().selected.isEmpty())
        assertFalse(store.dictionaryFile(id).exists())
    }

    @Test fun backupsContainSourceConfigurationAndBothVersionsButNeverTemporaryDownloads() = runBlocking {
        val root = temp.newFolder()
        File(root, "rime").mkdirs()
        val store = CellDictionaryStore(File(root, BackupManager.CELLS_DIR))
        val source = DictionarySubscriptionStore(store).add("测试", fileUrl, DictionarySubscription.FILE)
        val transport = Transport().apply { replies[fileUrl] = Transport.Reply(first) }
        val manager = DictionarySubscriptionManager(store, transport)
        manager.sync(source.id, selectNew = true)
        activate(store)
        transport.replies[fileUrl] = Transport.Reply(second)
        manager.sync(source.id)
        File(store.directory, ".subscription-unfinished").mkdirs()
        File(store.directory, ".subscription-unfinished/body").writeText("partial download")
        val snapshot = BackupManager.localBackupFiles(root, false).map { it.first }
        assertTrue(snapshot.any { it.endsWith("cells/state.json") })
        store.read().installed.forEach { dictionary ->
            assertTrue(snapshot.any { it.endsWith("cells/cell_${dictionary.id}.dict.yaml") })
        }
        assertFalse(snapshot.any { it.contains("subscription-unfinished") })
        assertTrue(BackupManager.isCellEntry("cell_local_${"a".repeat(24)}.stroke.txt"))
        val restored = CellDictionaryStore(File(root, BackupManager.CELLS_DIR)).read()
        assertEquals(source.id, restored.subscriptions.single().id)
        assertEquals(fileUrl, restored.subscriptions.single().url)
        assertTrue(restored.subscriptionUpdatesPending)
    }
}
