package dev.blackhole

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Test

class SelectionListTest {
    @Test fun selectionCanCollapseWithUnknownOrUnreadableVideos() {
        fun clip(name: String, size: Long?) = Clip(
            Uri.parse("content://test/$name"), name,
            size?.let { Source(640, 360, 10.0, 30, true, it) })
        val clips = listOf(clip("small", 100), clip("unknown", null),
            clip("large", 1000), clip("medium", 500))
        val sorted = clips.sortedByOriginalSize()
        assertEquals(listOf("large", "medium", "small", "unknown"), sorted.map { it.name })
        assertEquals(sorted, sorted.visibleSelection(true))
        assertEquals(listOf("large", "medium"), sorted.visibleSelection(false).map { it.name })
        assertEquals(sorted, sorted.visibleSelection(true))
        assertEquals(2, sorted.visibleSelection(false).size)
    }
    @Test fun cancelOneWaitingJobDoesNotAffectOthersOrRunningJob() {
        val before = Queue.clips.value
        val first = Clip(Uri.parse("content://test/first"), "first", phase = Phase.WAITING)
        val second = Clip(Uri.parse("content://test/second"), "second", phase = Phase.WAITING)
        val running = Clip(Uri.parse("content://test/running"), "running", phase = Phase.RUNNING)
        try {
            Queue.clips.value = listOf(first, second, running)
            Queue.cancelWaiting(first.uri)
            assertEquals(Phase.FAILED, Queue.clips.value[0].phase)
            assertEquals("Cancelled", Queue.clips.value[0].status)
            assertEquals(second, Queue.clips.value[1])
            Queue.cancelWaiting(running.uri)
            assertEquals(running, Queue.clips.value[2])
        } finally { Queue.clips.value = before }
    }
}
