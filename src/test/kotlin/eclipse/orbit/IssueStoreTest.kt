package eclipse.orbit

import io.ktor.http.HttpStatusCode
import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.util.UUID
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IssueStoreTest {
    private fun withStore(block: (Store, Path) -> Unit) {
        val directory = createTempDirectory("orbit-issue-test")
        try {
            block(Store(directory), directory)
        } finally {
            Files.walk(directory).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
            }
        }
    }

    private fun uuid() = UUID.randomUUID().toString()

    @Test
    fun `reports upsert by device, user and code`() = withStore { store, _ ->
        val (tv, _) = store.addDevice("TV", "Model")
        val (other, _) = store.addDevice("Other", "Model")
        val profile = uuid()
        val id = requireNotNull(store.reportIssue(tv.id, profile, "Sam", "conflict", "first"))
        val first = store.issues().single()
        assertEquals("open", first.status)
        assertEquals(first.firstSeen, first.lastSeen)
        Thread.sleep(5)
        assertEquals(id, store.reportIssue(tv.id, profile, "Samuel", "conflict", "second"))
        val updated = store.issues().single()
        assertEquals("second", updated.message)
        assertEquals("Samuel", updated.userName)
        assertEquals(first.firstSeen, updated.firstSeen)
        assertTrue(updated.lastSeen > first.lastSeen)

        assertNotEquals(id, store.reportIssue(tv.id, profile, "Sam", "needs-setup", "other code"))
        assertNotEquals(id, store.reportIssue(tv.id, null, null, "conflict", "no user"))
        assertNotEquals(id, store.reportIssue(other.id, profile, "Sam", "conflict", "other device"))
        assertEquals(4, store.issues().size)
        assertNull(store.reportIssue("missing", null, null, "conflict", "x"))
    }

    @Test
    fun `dismissed issues stay dismissed and pending resolutions survive re-reports`() = withStore { store, _ ->
        val (tv, _) = store.addDevice("TV", "Model")
        val dismissed = requireNotNull(store.reportIssue(tv.id, null, null, "passphrase", "not set"))
        assertTrue(store.dismissIssue(dismissed))
        store.reportIssue(tv.id, null, null, "passphrase", "still not set")
        assertEquals("dismissed", store.issues().single().status)
        assertEquals("still not set", store.issues().single().message)
        assertTrue(store.reopenIssue(dismissed))
        assertEquals("open", store.issues().single().status)

        val conflict = requireNotNull(store.reportIssue(tv.id, null, null, "conflict", "two TVs"))
        assertEquals(ResolveIssueResult.Requested, store.requestResolution(conflict, "use-orbit"))
        store.reportIssue(tv.id, null, null, "conflict", "two TVs again")
        assertEquals("use-orbit", store.issues().first { it.id == conflict }.resolution?.action)
        assertTrue(store.dismissIssue(conflict))
        assertNull(store.issues().first { it.id == conflict }.resolution)
        assertFalse(store.dismissIssue("missing"))
    }

    @Test
    fun `per device cap drops the oldest dismissed issue first, then the oldest`() = withStore { store, _ ->
        val (tv, _) = store.addDevice("TV", "Model")
        val (other, _) = store.addDevice("Other", "Model")
        store.reportIssue(other.id, null, null, "keep", "other device")
        val ids = (1..MAX_ISSUES_PER_DEVICE).map {
            Thread.sleep(1)
            requireNotNull(store.reportIssue(tv.id, null, null, "code-$it", "m"))
        }
        assertTrue(store.dismissIssue(ids[5]))
        assertTrue(store.dismissIssue(ids[9]))
        Thread.sleep(1)
        store.reportIssue(tv.id, null, null, "extra-1", "m")
        val remaining = store.issues().filter { it.deviceId == tv.id }.map { it.id }
        assertEquals(MAX_ISSUES_PER_DEVICE, remaining.size)
        assertTrue(ids[5] !in remaining && ids[9] in remaining && ids[0] in remaining)

        assertTrue(store.dismissIssue(ids[9]))
        store.reportIssue(tv.id, null, null, "extra-2", "m")
        assertTrue(ids[9] !in store.issues().map { it.id })

        Thread.sleep(1)
        store.reportIssue(tv.id, null, null, "extra-3", "m")
        val after = store.issues().filter { it.deviceId == tv.id }.map { it.id }
        assertEquals(MAX_ISSUES_PER_DEVICE, after.size)
        assertTrue(ids[0] !in after)
        assertEquals(1, store.issues().count { it.deviceId == other.id })
    }

    @Test
    fun `devices clear their own issues by user and code`() = withStore { store, _ ->
        val (tv, _) = store.addDevice("TV", "Model")
        val (other, _) = store.addDevice("Other", "Model")
        val a = uuid()
        val b = uuid()
        store.reportIssue(tv.id, a, null, "conflict", "m")
        store.reportIssue(tv.id, a, null, "needs-setup", "m")
        store.reportIssue(tv.id, b, null, "conflict", "m")
        store.reportIssue(other.id, a, null, "conflict", "m")
        assertEquals(1, store.clearIssues(tv.id, a, "conflict"))
        assertEquals(1, store.clearIssues(tv.id, a, null))
        assertEquals(0, store.clearIssues(tv.id, a, null))
        assertEquals(1, store.clearIssues(tv.id, null, "conflict"))
        assertEquals(listOf(other.id), store.issues().map { it.deviceId })
    }

    @Test
    fun `resolutions are requested for resolvable open issues and finished by the owning device`() = withStore { store, _ ->
        val (tv, _) = store.addDevice("TV", "Model")
        val (other, _) = store.addDevice("Other", "Model")
        val conflict = requireNotNull(store.reportIssue(tv.id, uuid(), null, "conflict", "m"))
        val setup = requireNotNull(store.reportIssue(tv.id, null, null, "needs-setup", "m"))
        val inconsistent = requireNotNull(store.reportIssue(tv.id, null, null, "inconsistent-revision", "m"))
        assertEquals(ResolveIssueResult.NotResolvable, store.requestResolution(inconsistent, "use-orbit"))
        assertEquals(ResolveIssueResult.NotFound, store.requestResolution("missing", "use-orbit"))
        assertEquals(emptyList(), store.pendingResolutions(tv.id))

        assertEquals(ResolveIssueResult.Requested, store.requestResolution(conflict, "use-this-tv"))
        assertEquals(ResolveIssueResult.Requested, store.requestResolution(setup, "use-orbit"))
        assertEquals(setOf(conflict, setup), store.pendingResolutions(tv.id).map { it.id }.toSet())
        assertEquals(emptyList(), store.pendingResolutions(other.id))
        assertNotNull(store.issues().first { it.id == conflict }.resolution?.requestedAt)

        assertFalse(store.finishIssue(other.id, conflict, true, null))
        assertFalse(store.finishIssue(tv.id, "missing", true, null))
        assertTrue(store.finishIssue(tv.id, conflict, false, "Could not apply"))
        val failed = store.issues().first { it.id == conflict }
        assertNull(failed.resolution)
        assertEquals("Could not apply", failed.message)
        assertEquals("open", failed.status)
        assertTrue(store.finishIssue(tv.id, setup, true, null))
        assertEquals(setOf(conflict, inconsistent), store.issues().map { it.id }.toSet())

        store.dismissIssue(conflict)
        assertEquals(ResolveIssueResult.NotResolvable, store.requestResolution(conflict, "use-orbit"))
    }

    @Test
    fun `admin removal and clearing dismissed only touch the intended issues`() = withStore { store, _ ->
        val (tv, _) = store.addDevice("TV", "Model")
        val a = requireNotNull(store.reportIssue(tv.id, null, null, "a", "m"))
        val b = requireNotNull(store.reportIssue(tv.id, null, null, "b", "m"))
        val c = requireNotNull(store.reportIssue(tv.id, null, null, "c", "m"))
        store.dismissIssue(a)
        store.dismissIssue(b)
        assertEquals(2, store.clearDismissedIssues())
        assertEquals(0, store.clearDismissedIssues())
        assertTrue(store.removeIssue(c))
        assertFalse(store.removeIssue(c))
        assertEquals(emptyList(), store.issues())
    }

    @Test
    fun `issues survive restart, device removal deletes them and profile removal keeps them`() = withStore { store, directory ->
        val (tv, _) = store.addDevice("TV", "Model")
        val (other, _) = store.addDevice("Other", "Model")
        val profile = store.addProfile("Sam")
        val id = requireNotNull(store.reportIssue(tv.id, profile.id, "Sam", "conflict", "m"))
        store.reportIssue(other.id, null, null, "needs-setup", "m")
        store.requestResolution(id, "use-orbit")
        assertEquals(store.issues(), Store(directory).issues())
        assertEquals("use-orbit", Store(directory).issues().first { it.id == id }.resolution?.action)

        store.removeProfile(profile.id)
        assertEquals(2, Store(directory).issues().size)

        store.removeDevice(tv.id)
        assertEquals(listOf(other.id), Store(directory).issues().map { it.deviceId })
    }

    @Test
    fun `state files written before issues existed still load`() = withStore { _, directory ->
        val legacy = Files.readString(directory.resolve("state.json")).lines().filterNot { it.contains("\"issues\"") }
        Files.writeString(directory.resolve("state.json"), legacy.joinToString("\n").replace(",\n}", "\n}"))
        assertEquals(emptyList(), Store(directory).issues())
    }

    @Test
    fun `validation rejects malformed issue fields`() {
        assertEquals("conflict", validIssueCode("conflict"))
        assertEquals("needs-setup2", validIssueCode("needs-setup2"))
        listOf("", "Conflict", "has space", "under_score", "a".repeat(41)).forEach {
            assertEquals(HttpStatusCode.BadRequest, assertFailsWith<HttpError> { validIssueCode(it) }.status)
        }
        assertEquals("trimmed", validIssueMessage("  trimmed "))
        assertEquals(300, validIssueMessage("x".repeat(300)).length)
        listOf("", "   ", "x".repeat(301)).forEach {
            assertFailsWith<HttpError> { validIssueMessage(it) }
        }
        assertNull(validIssueUserName(null))
        assertEquals("Sam", validIssueUserName(" Sam "))
        listOf("", "  ", "x".repeat(61)).forEach { assertFailsWith<HttpError> { validIssueUserName(it) } }
        assertNull(validIssueProfileId(null))
        val id = uuid()
        assertEquals(id, validIssueProfileId(id))
        listOf("", "not-a-uuid", "$id-extra", "x".repeat(65)).forEach { assertFailsWith<HttpError> { validIssueProfileId(it) } }
    }
}
