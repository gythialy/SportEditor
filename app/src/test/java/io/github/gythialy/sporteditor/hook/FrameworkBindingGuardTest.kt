package io.github.gythialy.sporteditor.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameworkBindingGuardTest {

    private val published = mutableListOf<FakeBinder?>()
    private val guard = FrameworkBindingGuard<FakeBinder> { published += it }

    @Test
    fun diedBetweenValidationAndPublicationCannotReviveService() {
        val binder = FakeBinder()
        val identity = ReentrantIdentity(binder) { guard.died(binder) }

        guard.bind(identity, binder) { binder }

        assertEquals(listOf<FakeBinder?>(null), published)
        assertFalse(guard.current.bound)
        assertFalse(guard.current.connected)
        assertNull(guard.current.value)
    }

    @Test
    fun staleFailureCannotPublishAfterDied() {
        val binder = FakeBinder()
        val identity = ReentrantIdentity(binder) { guard.died(binder) }

        guard.bind(identity, binder) { error("binder died") }

        assertEquals(listOf<FakeBinder?>(null), published)
        assertNull(guard.current.error)
        assertFalse(guard.current.connected)
        assertNull(guard.current.value)
    }

    @Test
    fun diedWhileLoadIsRunningCannotPublishConnected() {
        val binder = FakeBinder()

        guard.bind(Identity(binder), binder) {
            guard.died(binder)
            binder
        }

        assertEquals(listOf<FakeBinder?>(null), published)
        assertNull(guard.current.value)
    }

    @Test
    fun staleDiedCannotDisconnectNewerBinding() {
        val first = FakeBinder()
        val second = FakeBinder()

        guard.bind(Identity(first), first) { first }
        guard.bind(Identity(second), second) { second }
        assertFalse(guard.died(first))

        assertEquals(listOf<FakeBinder?>(first, second), published)
        assertTrue(guard.current.connected)
        assertSame(second, guard.current.value)
    }

    @Test
    fun emptyScopeDisconnectKeepsBinderButReportsDisconnected() {
        val binder = FakeBinder()

        guard.bind(Identity(binder), binder) { binder }
        assertTrue(guard.disconnect(binder, keepValue = true))

        assertEquals(listOf<FakeBinder?>(binder, null), published)
        assertFalse(guard.current.connected)
        assertSame(binder, guard.current.value)
    }

    @Test
    fun staleResultAfterScopeDisconnectCannotReconnect() {
        val binder = FakeBinder()

        guard.bind(Identity(binder), binder) {
            guard.disconnect(binder, keepValue = true)
            binder
        }

        assertEquals(listOf<FakeBinder?>(null), published)
        assertFalse(guard.current.connected)
        assertSame(binder, guard.current.value)
    }

    @Test
    fun deadBinderDisconnectClearsIdentity() {
        val binder = FakeBinder()

        guard.bind(Identity(binder), binder) { binder }
        assertTrue(guard.disconnect(binder, keepValue = false))

        assertNull(guard.current.value)
        assertFalse(guard.died(binder))
    }

    private class FakeBinder

    private open class Identity(override val token: Any) : BindingIdentity

    private class ReentrantIdentity(binder: FakeBinder, private val onSecondRead: () -> Unit) : Identity(binder) {
        private var reads = 0

        override val token: Any
            get() {
                reads++
                if (reads == 2) onSecondRead()
                return super.token
            }
    }
}
