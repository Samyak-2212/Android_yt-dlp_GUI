package com.ytdlp.android.e2e

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import com.ytdlp.android.data.model.DownloadStatus
import com.ytdlp.android.data.model.DownloadTask
import com.ytdlp.android.data.model.VideoQuality
import com.ytdlp.android.data.preferences.PreferencesManager
import com.ytdlp.android.data.repository.DownloadRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

/**
 * E2E and concurrency stress tests for:
 * - Feature F3: DownloadRepository Mutex thread-safety, deduplication & DataStore persistence
 */
class DownloadRepositoryConcurrencyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val scopes = mutableListOf<CoroutineScope>()
    private lateinit var dsFile: File

    @Before
    fun setUp() {
        val dir = tempFolder.newFolder("repo_ds_${UUID.randomUUID()}")
        dsFile = File(dir, "ytdlp_settings.preferences_pb")
    }

    @After
    fun tearDown() = runBlocking {
        closeActiveDataStores()
    }

    private suspend fun closeActiveDataStores() {
        scopes.forEach { it.coroutineContext[Job]?.cancelAndJoin() }
        scopes.clear()
    }

    private fun newDataStore(): DataStore<Preferences> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scopes += scope
        return PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { dsFile }
        )
    }

    private fun newRepository(dataStore: DataStore<Preferences> = newDataStore()): Pair<DownloadRepository, PreferencesManager> {
        val prefs = PreferencesManager(dataStore)
        val repo = DownloadRepository(preferencesManager = prefs)
        return repo to prefs
    }

    // =========================================================================
    // Tier 1 — Core Functional Equivalence (>= 5)
    // =========================================================================

    @Test
    fun f3_tier1_addTaskAndGetTaskById_insertsNewestFirstAndFindsTask() = runBlocking {
        val (repo, _) = newRepository()
        repo.awaitIdle()

        val t1 = DownloadTask(id = "t1", url = "https://example.com/1", title = "First")
        val t2 = DownloadTask(id = "t2", url = "https://example.com/2", title = "Second")

        repo.addTask(t1)
        repo.addTask(t2)

        val active = repo.activeTasks.value
        assertEquals(listOf("t2", "t1"), active.map { it.id })
        assertEquals("First", repo.getTaskById("t1")?.title)
        assertEquals("Second", repo.getTaskById("t2")?.title)
    }

    @Test
    fun f3_tier1_updateTaskProgress_updatesActiveWithoutWritingHistory() = runBlocking {
        val (repo, _) = newRepository()
        repo.awaitIdle()

        val initial = DownloadTask(id = "prog-1", url = "https://example.com/p", status = DownloadStatus.PENDING)
        repo.addTask(initial)

        repo.updateTask(
            initial.copy(
                status = DownloadStatus.DOWNLOADING,
                progress = 0.45f,
                downloadedBytes = 450,
                totalBytes = 1000
            )
        )
        repo.updateTask(
            initial.copy(
                status = DownloadStatus.MERGING,
                progress = 1.0f,
                downloadedBytes = 1000,
                totalBytes = 1000
            )
        )
        repo.awaitIdle()

        assertEquals(DownloadStatus.MERGING, repo.getTaskById("prog-1")?.status)
        assertTrue("Non-terminal updates must not populate history", repo.historyTasks.value.isEmpty())
    }

    @Test
    fun f3_tier1_terminalTransitions_persistToHistoryAndDataStore() = runBlocking {
        val ds = newDataStore()
        val (repo, prefs) = newRepository(ds)
        repo.awaitIdle()

        val tComplete = DownloadTask(id = "term-1", url = "https://example.com/1", status = DownloadStatus.PENDING)
        val tError = DownloadTask(id = "term-2", url = "https://example.com/2", status = DownloadStatus.PENDING)
        val tCancel = DownloadTask(id = "term-3", url = "https://example.com/3", status = DownloadStatus.PENDING)

        repo.addTask(tComplete)
        repo.addTask(tError)
        repo.addTask(tCancel)

        repo.updateTask(tComplete.copy(status = DownloadStatus.COMPLETE, filePath = "/tmp/1.mp4"))
        repo.updateTask(tError.copy(status = DownloadStatus.ERROR, error = "Network timeout"))
        repo.updateTask(tCancel.copy(status = DownloadStatus.CANCELLED))
        repo.awaitIdle()

        val historyIds = repo.historyTasks.value.map { it.id }.toSet()
        assertEquals(setOf("term-1", "term-2", "term-3"), historyIds)

        val persisted = prefs.downloadHistory.first()
        assertEquals(setOf("term-1", "term-2", "term-3"), persisted.map { it.id }.toSet())
    }

    @Test
    fun f3_tier1_deleteHistoryTaskAndClearHistory_updatesMemoryAndDataStore() = runBlocking {
        val ds = newDataStore()
        val (repo, prefs) = newRepository(ds)
        repo.awaitIdle()

        val t1 = DownloadTask(id = "h1", url = "https://example.com/1", status = DownloadStatus.COMPLETE)
        val t2 = DownloadTask(id = "h2", url = "https://example.com/2", status = DownloadStatus.COMPLETE)
        repo.updateTask(t1)
        repo.updateTask(t2)
        repo.awaitIdle()

        repo.deleteHistoryTask("h1")
        repo.awaitIdle()
        assertEquals(listOf("h2"), repo.historyTasks.value.map { it.id })
        assertEquals(listOf("h2"), prefs.downloadHistory.first().map { it.id })

        repo.clearHistory()
        repo.awaitIdle()
        assertTrue(repo.historyTasks.value.isEmpty())
        assertTrue(prefs.downloadHistory.first().isEmpty())
    }

    @Test
    fun f3_tier1_newRepositoryInstanceLoadsPersistedHistoryFromDisk() = runBlocking {
        val ds1 = newDataStore()
        val (repo1, _) = newRepository(ds1)
        repo1.awaitIdle()

        val saved = DownloadTask(
            id = "persist-1",
            url = "https://example.com/persist",
            title = "Saved Video",
            quality = VideoQuality.P1080,
            status = DownloadStatus.COMPLETE,
            filePath = "content://media/external/downloads/55"
        )
        repo1.updateTask(saved)
        repo1.awaitIdle()

        // Close ds1's scope before creating ds2 on the same .preferences_pb file (DataStore 1.1.2 single-active-instance)
        closeActiveDataStores()

        // Create a second DataStore + Repository pointing at the exact same .preferences_pb file
        val ds2 = newDataStore()
        val (repo2, _) = newRepository(ds2)
        repo2.awaitIdle()

        assertEquals(1, repo2.historyTasks.value.size)
        val loaded = repo2.getTaskById("persist-1")
        assertNotNull(loaded)
        assertEquals("Saved Video", loaded?.title)
        assertEquals("content://media/external/downloads/55", loaded?.filePath)
    }

    // =========================================================================
    // Tier 2 — Boundary, Negative & Edge Cases (>= 5)
    // =========================================================================

    @Test
    fun f3_tier2_duplicateIdsOnAddAndUpdate_neverCreateDuplicateEntries() = runBlocking {
        val (repo, _) = newRepository()
        repo.awaitIdle()

        val base = DownloadTask(id = "dup-1", url = "https://example.com/d", title = "V1")
        repo.addTask(base)
        repo.addTask(base.copy(title = "V2"))
        repo.updateTask(base.copy(title = "V3", status = DownloadStatus.COMPLETE))
        repo.updateTask(base.copy(title = "V4", status = DownloadStatus.COMPLETE))
        repo.awaitIdle()

        assertEquals(1, repo.activeTasks.value.count { it.id == "dup-1" })
        assertEquals("V4", repo.activeTasks.value.single { it.id == "dup-1" }.title)
        assertEquals(1, repo.historyTasks.value.count { it.id == "dup-1" })
        assertEquals("V4", repo.historyTasks.value.single { it.id == "dup-1" }.title)
    }

    @Test
    fun f3_tier2_corruptedHistoryJsonAndDuplicateIdsInDataStore_recoverCleanly() = runBlocking {
        // Case 1: Malformed JSON
        val dsBad = newDataStore()
        dsBad.edit { it[PreferencesManager.KEY_DOWNLOAD_HISTORY] = "{not-valid-json" }
        val (repoBad, _) = newRepository(dsBad)
        repoBad.awaitIdle()
        assertTrue(repoBad.historyTasks.value.isEmpty())

        // Case 2: Duplicate IDs stored in DataStore JSON
        val dir2 = tempFolder.newFolder("repo_dup_${UUID.randomUUID()}")
        val file2 = File(dir2, "dup.preferences_pb")
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scopes += scope2
        val dsDup = PreferenceDataStoreFactory.create(scope = scope2, produceFile = { file2 })
        val dupList = listOf(
            DownloadTask(id = "same", url = "https://example.com/1", title = "First", status = DownloadStatus.COMPLETE),
            DownloadTask(id = "same", url = "https://example.com/1", title = "Duplicate", status = DownloadStatus.COMPLETE),
            DownloadTask(id = "other", url = "https://example.com/2", title = "Other", status = DownloadStatus.ERROR)
        )
        dsDup.edit { it[PreferencesManager.KEY_DOWNLOAD_HISTORY] = Json.encodeToString(dupList) }

        val (repoDup, _) = newRepository(dsDup)
        repoDup.awaitIdle()

        val ids = repoDup.historyTasks.value.map { it.id }
        assertEquals(ids.distinct().size, ids.size)
        assertEquals(setOf("same", "other"), ids.toSet())
    }

    @Test
    fun f3_tier2_immediateMutationBeforeInitialLoadCompletes_preservesExistingHistory() = runBlocking {
        // Seed DataStore with 5 existing history tasks
        val dsSeed = newDataStore()
        val seedTasks = (1..5).map { i ->
            DownloadTask(id = "seed-$i", url = "https://example.com/$i", status = DownloadStatus.COMPLETE)
        }
        PreferencesManager(dsSeed).saveDownloadHistory(seedTasks)

        // Immediately construct fresh repository and mutate without awaiting init first
        val (repo, prefs) = newRepository(dsSeed)
        val immediateTask = DownloadTask(id = "new-6", url = "https://example.com/6", status = DownloadStatus.COMPLETE)
        repo.updateTask(immediateTask)
        repo.awaitIdle()

        val allIds = repo.historyTasks.value.map { it.id }.toSet()
        assertEquals(setOf("seed-1", "seed-2", "seed-3", "seed-4", "seed-5", "new-6"), allIds)
        assertEquals(allIds, prefs.downloadHistory.first().map { it.id }.toSet())
    }

    @Test
    fun f3_tier2_removeAndDeleteNonExistentIds_areSafeNoOps() = runBlocking {
        val (repo, _) = newRepository()
        repo.awaitIdle()

        val t = DownloadTask(id = "real-1", url = "https://example.com/r", status = DownloadStatus.COMPLETE)
        repo.addTask(t)
        repo.updateTask(t)
        repo.awaitIdle()

        repo.removeActiveTask("does-not-exist")
        repo.deleteHistoryTask("does-not-exist")
        repo.awaitIdle()

        assertEquals(listOf("real-1"), repo.activeTasks.value.map { it.id })
        assertEquals(listOf("real-1"), repo.historyTasks.value.map { it.id })
        assertNull(repo.getTaskById("does-not-exist"))
    }

    @Test
    fun f3_tier2_preferencesHistoryCapAt500Entries() = runBlocking {
        val ds = newDataStore()
        val prefs = PreferencesManager(ds)

        val oversized = (1..550).map { idx ->
            DownloadTask(
                id = "item-$idx",
                url = "https://example.com/$idx",
                status = DownloadStatus.COMPLETE,
                timestamp = idx.toLong()
            )
        }
        prefs.saveDownloadHistory(oversized)
        val loaded = prefs.downloadHistory.first()

        assertEquals(500, loaded.size)
        // First 500 entries retained (repository prepends newest at index 0)
        assertEquals("item-1", loaded.first().id)
        assertEquals("item-500", loaded.last().id)
    }

    // =========================================================================
    // Tier 3 — Parallel Coroutine Stress (32-64 Coroutines)
    // =========================================================================

    @Test
    fun f3_tier3_parallelCoroutineStress48Workers_maintainsNoDuplicatesAndDiskConsistency() = runBlocking {
        val ds = newDataStore()
        val (repo, prefs) = newRepository(ds)
        repo.awaitIdle()

        val workerCount = 48
        val opsPerWorker = 25

        coroutineScope {
            val jobs = (0 until workerCount).map { worker ->
                async(Dispatchers.Default) {
                    for (op in 0 until opsPerWorker) {
                        // Intentionally overlap IDs across workers to maximize contention
                        val sharedId = "task-${(worker + op) % 24}"
                        val base = DownloadTask(
                            id = sharedId,
                            url = "https://example.com/$sharedId",
                            title = "W$worker-$op"
                        )
                        when (op % 5) {
                            0 -> repo.addTask(base)
                            1 -> repo.updateTask(base.copy(status = DownloadStatus.DOWNLOADING, progress = 0.5f))
                            2 -> repo.updateTask(base.copy(status = DownloadStatus.COMPLETE, progress = 1.0f))
                            3 -> repo.removeActiveTask(sharedId)
                            4 -> if (worker % 4 == 0) repo.deleteHistoryTask(sharedId) else repo.updateTask(base.copy(status = DownloadStatus.ERROR, error = "err"))
                        }
                    }
                }
            }
            jobs.awaitAll()
        }

        repo.awaitIdle()

        val activeIds = repo.activeTasks.value.map { it.id }
        val historyIds = repo.historyTasks.value.map { it.id }
        assertEquals("activeTasks must have zero duplicate IDs", activeIds.distinct().size, activeIds.size)
        assertEquals("historyTasks must have zero duplicate IDs", historyIds.distinct().size, historyIds.size)

        val persistedHistory = prefs.downloadHistory.first()
        assertEquals("DataStore history must match in-memory history 1:1", repo.historyTasks.value, persistedHistory)
    }

    // =========================================================================
    // Tier 4 — Real-World Application Scenario
    // =========================================================================

    @Test
    fun f3_tier4_multiDownloadInterleavedLifecycleAndRestartPersistence() = runBlocking {
        val ds1 = newDataStore()
        val (repo1, _) = newRepository(ds1)
        repo1.awaitIdle()

        val t1 = DownloadTask(id = "dl-1", url = "https://example.com/1", title = "Complete 1")
        val t2 = DownloadTask(id = "dl-2", url = "https://example.com/2", title = "Complete 2")
        val t3 = DownloadTask(id = "dl-3", url = "https://example.com/3", title = "Error 3")
        val t4 = DownloadTask(id = "dl-4", url = "https://example.com/4", title = "Cancel 4")
        val t5 = DownloadTask(id = "dl-5", url = "https://example.com/5", title = "Active 5")

        coroutineScope {
            launch(Dispatchers.Default) {
                repo1.addTask(t1)
                repo1.updateTask(t1.copy(status = DownloadStatus.DOWNLOADING, progress = 0.7f))
                repo1.updateTask(t1.copy(status = DownloadStatus.COMPLETE, progress = 1.0f, filePath = "content://media/external/downloads/1"))
            }
            launch(Dispatchers.Default) {
                repo1.addTask(t2)
                delay(15)
                repo1.updateTask(t2.copy(status = DownloadStatus.COMPLETE, progress = 1.0f, filePath = "/data/user/0/app/files/2.mp4"))
            }
            launch(Dispatchers.Default) {
                repo1.addTask(t3)
                repo1.updateTask(t3.copy(status = DownloadStatus.ERROR, error = "403 Forbidden"))
            }
            launch(Dispatchers.Default) {
                repo1.addTask(t4)
                repo1.updateTask(t4.copy(status = DownloadStatus.CANCELLED))
            }
            launch(Dispatchers.Default) {
                repo1.addTask(t5)
                repo1.updateTask(t5.copy(status = DownloadStatus.MERGING, progress = 1.0f))
            }
        }
        repo1.awaitIdle()

        // User deletes error task dl-3 from history
        repo1.deleteHistoryTask("dl-3")
        repo1.awaitIdle()

        // Close ds1's scope before creating ds2 on the same .preferences_pb file (DataStore 1.1.2 single-active-instance)
        closeActiveDataStores()

        // Simulate app restart with new DataStore + DownloadRepository on same .preferences_pb file
        val ds2 = newDataStore()
        val (repo2, _) = newRepository(ds2)
        repo2.awaitIdle()

        val survivingIds = repo2.historyTasks.value.map { it.id }
        assertEquals(survivingIds.distinct().size, survivingIds.size)
        assertEquals(setOf("dl-1", "dl-2", "dl-4"), survivingIds.toSet())
        assertNull(repo2.getTaskById("dl-3"))
        // Active-only task dl-5 was never terminal so not persisted in history across process restart
        assertNull(repo2.getTaskById("dl-5"))
        assertEquals("content://media/external/downloads/1", repo2.getTaskById("dl-1")?.filePath)
        assertEquals(DownloadStatus.CANCELLED, repo2.getTaskById("dl-4")?.status)
    }

    // =========================================================================
    // Tier 5 — Adversarial Hardening (T5-11)
    // =========================================================================

    @Test
    fun f3_tier5_cancelledTaskCannotBeOverwrittenByCompleteOrProgress() = runBlocking {
        val ds = newDataStore()
        val (repo, prefs) = newRepository(ds)
        repo.awaitIdle()

        val pending = DownloadTask(
            id = "cancel-race-1",
            url = "https://example.com/race",
            title = "Cancel Race",
            status = DownloadStatus.PENDING
        )
        repo.addTask(pending)
        repo.updateTask(pending.copy(status = DownloadStatus.CANCELLED))

        // Simulate late DOWNLOADING, COMPLETE, and ERROR updates racing after CANCELLED
        repo.updateTask(pending.copy(status = DownloadStatus.DOWNLOADING, progress = 0.5f))
        repo.updateTask(pending.copy(status = DownloadStatus.COMPLETE, progress = 1.0f, filePath = "/tmp/stale.mp4"))
        repo.updateTask(pending.copy(status = DownloadStatus.ERROR, error = "Late error"))
        repo.awaitIdle()

        val task = repo.getTaskById("cancel-race-1")
        assertNotNull(task)
        assertEquals(DownloadStatus.CANCELLED, task?.status)
        assertEquals(1, repo.historyTasks.value.count { it.id == "cancel-race-1" })
        assertEquals(DownloadStatus.CANCELLED, repo.historyTasks.value.single { it.id == "cancel-race-1" }.status)
        assertEquals(DownloadStatus.CANCELLED, prefs.downloadHistory.first().single { it.id == "cancel-race-1" }.status)
    }
}
