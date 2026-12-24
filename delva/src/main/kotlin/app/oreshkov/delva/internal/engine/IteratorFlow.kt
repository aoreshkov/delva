package app.oreshkov.delva.internal.engine

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * A cold flow over what [iterator] gives, read on the collector's thread; each collection asks for a new iterator. How
 * the results' blocking iterators become the flows of the API.
 *
 * [setCheckpoint] gives the result what to run while it looks for the next element, however long that takes, so that a
 * cancelled collection ends there; it's taken back when the collection ends.
 */
internal fun <T> iteratorFlow(setCheckpoint: (() -> Unit) -> Unit, iterator: () -> Iterator<T>): Flow<T> = flow {
    // Null in a coroutine without a Job, such as `suspend fun main`, which can't be cancelled.
    val collector = currentCoroutineContext()[Job]
    setCheckpoint { collector?.ensureActive() }
    try {
        for (element in iterator()) emit(element)
    } finally {
        setCheckpoint {}
    }
}
