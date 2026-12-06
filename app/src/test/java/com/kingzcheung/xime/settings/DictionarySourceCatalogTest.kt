package com.kingzcheung.xime.settings

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DictionarySourceCatalogTest {
    @get:Rule val temp = TemporaryFolder()
    private val root = "https://source.test/catalog/index.json"
    private val a = "https://source.test/catalog/a.dict.yaml"
    private val b = "https://source.test/catalog/b.dict.yaml"
    private val first = "---\nname: a\n...\n旧词条\tjiu ci tiao\t1200\n".toByteArray()
    private val second = "---\nname: a\n...\n新词条\txin ci tiao\t30\n".toByteArray()

    private fun manifest(vararg pairs: Pair<String, ByteArray>): ByteArray = Json.encodeToString(
        DictionarySourceManifest.serializer(), DictionarySourceManifest(DictionarySourceCatalog.FORMAT, "我的来源",
            pairs.map { (id, bytes) -> DictionarySourceFile(id, "词库 $id", "$id.dict.yaml", CellDictionaryStore.digest(bytes)) })).toByteArray()

    @Test fun jsonAndYamlResolveRelativeFilesAndRetainVersionPins() {
        val parsed = DictionarySourceCatalog.parse(manifest("a" to first), root)
        assertEquals(a, parsed.dictionaries.single().url)
        assertEquals(CellDictionaryStore.digest(first), parsed.dictionaries.single().sha256)
        val yaml = """
            format: cyime.dictionary-source.v1
            name: 我的来源
            future: ignored
            dictionaries:
              - id: a
                name: 词库 a
                url: a.dict.yaml
                version: "2026-12-06"
        """.trimIndent().toByteArray()
        val other = DictionarySourceCatalog.parse(yaml, root)
        assertEquals(a, other.dictionaries.single().url)
        assertEquals("2026-12-06", other.dictionaries.single().version)
    }

    @Test fun invalidCatalogsAndUnsafeSchemesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { DictionarySourceCatalog.url("file:///tmp/words") }
        assertThrows(IllegalArgumentException::class.java) { DictionarySourceCatalog.url("http://source.test/words") }
        assertThrows(IllegalArgumentException::class.java) { DictionarySourceCatalog.url("https://account:password@source.test/words") }
        assertThrows(IllegalArgumentException::class.java) { DictionarySourceCatalog.parse(manifest("a" to first, "a" to first), root) }
        assertThrows(IllegalArgumentException::class.java) {
            DictionarySourceCatalog.parse(String(manifest("a" to first)).replace("a.dict.yaml", "http://other.test/a").toByteArray(), root)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DictionarySourceCatalog.parse(String(manifest("a" to first)).replace("source.v1", "source.v9").toByteArray(), root)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DictionarySourceCatalog.parse(ByteArray(DictionarySourceCatalog.MAX_BYTES + 1), root)
        }
    }

    @Test fun discoveringACatalogDoesNotDownloadOrEnableItsDictionaries() = runBlocking {
        val store = CellDictionaryStore(temp.newFolder())
        val source = DictionarySubscriptionStore(store).add("", root, DictionarySubscription.MANIFEST)
        val bodies = mutableMapOf(root to manifest("a" to first, "b" to second), a to first, b to second)
        val calls = mutableListOf<String>()
        val manager = manager(store, bodies, calls)
        manager.sync(source.id)
        assertEquals(listOf(root), calls)
        assertEquals(2, store.read().subscriptions.single().entries.size)
        assertTrue(store.read().installed.isEmpty())
        manager.sync(source.id, requestedKey = "a", selectNew = true)
        assertFalse(b in calls)
        assertEquals(1, store.read().installed.size)
        assertEquals(1, store.read().selected.size)
        assertTrue(store.read().subscriptions.single().entries.first { it.key == "b" }.dictionaryId.isEmpty())
    }

    @Test fun checksumFailureInOneDownloadedFileRollsBackTheWholeSourceUpdate() = runBlocking {
        val store = CellDictionaryStore(temp.newFolder())
        val source = DictionarySubscriptionStore(store).add("测试", root, DictionarySubscription.MANIFEST)
        val bodies = mutableMapOf(root to manifest("a" to first, "b" to first), a to first, b to first)
        val manager = manager(store, bodies)
        manager.sync(source.id, "a", selectNew = true)
        manager.sync(source.id, "b", selectNew = true)
        store.activate(store.read().selected, false) { _, _, _ -> }
        val old = store.read()
        val files = old.applied.associateWith { store.dictionaryFile(it).readBytes() }
        bodies[root] = manifest("a" to second, "b" to second)
        bodies[a] = second
        // The second body does not match the updated manifest.
        assertThrows(IllegalStateException::class.java) { runBlocking { manager.sync(source.id) } }
        assertEquals(old.selected, store.read().selected)
        assertEquals(old.applied, store.read().applied)
        assertEquals(old.installed, store.read().installed)
        assertEquals(old.subscriptions.single().entries, store.read().subscriptions.single().entries)
        files.forEach { (id, bytes) -> assertArrayEquals(bytes, store.dictionaryFile(id).readBytes()) }
        assertEquals(2, store.directory.listFiles().orEmpty().count { it.name.endsWith(".dict.yaml") })
    }

    @Test fun withdrawnEntriesKeepTheirInstalledWordsAndSelections() = runBlocking {
        val store = CellDictionaryStore(temp.newFolder())
        val source = DictionarySubscriptionStore(store).add("测试", root, DictionarySubscription.MANIFEST)
        val bodies = mutableMapOf(root to manifest("a" to first), a to first)
        val manager = manager(store, bodies)
        manager.sync(source.id, "a", selectNew = true)
        store.activate(store.read().selected, false) { _, _, _ -> }
        val old = store.read()
        bodies[root] = manifest()
        manager.sync(source.id)
        assertEquals(old.applied, store.read().applied)
        assertFalse(store.read().subscriptions.single().entries.single().available)
        assertTrue(store.dictionaryFile(old.applied.single()).isFile)
        assertFalse(store.read().pending)
    }

    private fun manager(store: CellDictionaryStore, bodies: Map<String, ByteArray>, calls: MutableList<String> = mutableListOf()) =
        DictionarySubscriptionManager(store, DictionarySourceFetcher { url, _, _, target, _, _ ->
            calls += url
            val bytes = requireNotNull(bodies[url])
            target.writeBytes(bytes)
            DictionarySourceResponse(false, "", "", CellDictionaryStore.digest(bytes))
        })
}
