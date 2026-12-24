package app.oreshkov.delva.internal.hash

import java.security.SecureRandom

/**
 * The seed of the hash tables that hold bytes of documents, drawn once per process. With a known seed, a document could
 * be made of keys or values that all fall into one slot, and looking each of them up would step over all the others.
 *
 * Only for tables in memory whose order nothing depends on: what is hashed with it must never be stored.
 */
internal object HashSeed {
    val value: Long = SecureRandom().nextLong()
}
