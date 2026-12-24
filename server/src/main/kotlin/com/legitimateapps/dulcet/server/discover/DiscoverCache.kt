package com.legitimateapps.dulcet.server.discover

import com.legitimateapps.dulcet.server.db.Db
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

class UpstreamNotFound : RuntimeException("Discovery item not found")
data class Cached<T>(val value:T,val age:CacheAge,val generation:String,val dependencies:Map<String,String> = emptyMap())
data class CacheKey(val baseUrl:String,val path:String,val query:Map<String,String>,val parserVersion:Int=1) {
    internal fun digest():String {
        // Length framing avoids collisions between delimiters inside query values.
        val parts=listOf(baseUrl,path,parserVersion.toString())+query.toSortedMap().flatMap { listOf(it.key,it.value) }
        return MessageDigest.getInstance("SHA-256").digest(parts.joinToString("") { "${it.toByteArray().size}:$it" }.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
/**
 * In the context of an answer a person waits for: all sources together get [PATIENCE], then the answer goes out with what is
 * there. Without it, as in work nobody sees, a source may take as long as it does.
 */
class SomebodyWaits:AbstractCoroutineContextElement(Key) {
    companion object Key:CoroutineContext.Key<SomebodyWaits> { const val PATIENCE=4_000L }
    private val until=System.nanoTime()+PATIENCE*1_000_000
    /** Never nothing, so that what is stored is still read after a slow source. */
    fun left()=((until-System.nanoTime())/1_000_000).coerceAtLeast(250)
}
class DiscoverCache(private val db:Db,private val clock:DiscoverClock=SystemDiscoverClock,private val byteBudget:Long=256L*1024*1024,private val diagnostics:DiscoverDiagnostics=DiscoverDiagnostics.shared) {
    companion object {
        const val HOUR=3_600_000L
        const val DAY=24*HOUR
        const val MAX_AGE=90*DAY
        /** How long a person waits for something newer than what is stored, and when to ask again for what is not. */
        private const val RENEW_PATIENCE=700L
        private const val COME_BACK=3_000L
        private const val ACCESS_TOUCH_INTERVAL=60_000L
    }
    // Fixed stripes bound memory even under arbitrarily many search strings. So many of them that a page
    // hardly ever shares one with a picture that is slow to come.
    private val locks=Array(4096) { Mutex() }
    init {
        require(byteBudget>0)
        db.write {
            execute("CREATE TABLE IF NOT EXISTS discover_cache (key TEXT PRIMARY KEY,status INTEGER NOT NULL,body BLOB NOT NULL,fetched INTEGER NOT NULL,accessed INTEGER NOT NULL,generation TEXT NOT NULL,bytes INTEGER NOT NULL)")
            // Holds all that [pruneIn] asks for: the sizes come after the bodies in a row, and adding
            // them up from the table read every stored answer on each new one.
            execute("CREATE INDEX IF NOT EXISTS discover_cache_size ON discover_cache(accessed,key,bytes)")
            execute("DROP INDEX IF EXISTS discover_cache_lru")
            execute("CREATE INDEX IF NOT EXISTS discover_cache_fetched ON discover_cache(fetched)")
        }
    }
    private data class Entry(val status:Int,val body:ByteArray,val fetched:Long,val accessed:Long,val generation:String)
    private val background=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val running=ConcurrentHashMap<String,Deferred<Cached<*>>>()
    fun close() { background.cancel() }
    /**
     * What is stored, or else what [fetch] brings. Where [SomebodyWaits], a source that takes longer goes on without them:
     * they get the expired answer if there is one, or are told to come back, and find the new one then.
     */
    suspend fun <T> read(key:CacheKey,ttlMillis:Long,decode:(ByteArray)->T,fetch:suspend ()->UpstreamResponse):Cached<T> {
        val waits=currentCoroutineContext()[SomebodyWaits] ?: return fetched(key,ttlMillis,decode,fetch)
        val digest=key.digest()
        @Suppress("UNCHECKED_CAST")
        val answer=running.computeIfAbsent(digest) { background.async { try { fetched(key,ttlMillis,decode,fetch) } finally { running.remove(digest) } } } as Deferred<Cached<T>>
        val left=waits.left()
        withTimeoutOrNull(minOf(left,RENEW_PATIENCE)) { answer.await() }?.let { return it }
        expired(digest,decode)?.let { return it }
        return withTimeoutOrNull((left-RENEW_PATIENCE).coerceAtLeast(1)) { answer.await() } ?: throw UpstreamUnavailable(COME_BACK)
    }
    private fun <T> expired(digest:String,decode:(ByteArray)->T):Cached<T>? {
        val now=clock.wallMillis()
        val entry=stored(digest)?.takeIf { it.status==200 && now-it.fetched<=MAX_AGE } ?: return null
        val value=try { decode(entry.body) } catch(_:Exception) { return null }
        return Cached(value,CacheAge(entry.fetched,(now-entry.fetched).coerceAtLeast(0)/1000,true),entry.generation,mapOf(digest to entry.generation))
    }
    private fun stored(digest:String)=db.read { single("SELECT status,body,fetched,accessed,generation FROM discover_cache WHERE key=?",digest) { Entry(it.int("status"),it.bytes("body")!!,it.long("fetched"),it.long("accessed"),it.string("generation")) } }
    private suspend fun <T> fetched(key:CacheKey,ttlMillis:Long,decode:(ByteArray)->T,fetch:suspend ()->UpstreamResponse):Cached<T> {
        require(ttlMillis>0)
        val digest=key.digest()
        return locks[(digest.hashCode() and Int.MAX_VALUE)%locks.size].withLock {
            val now=clock.wallMillis()
            val entry=stored(digest)?.takeIf { (now-it.fetched).coerceAtLeast(0)<=MAX_AGE }
            val age=entry?.let { (now-it.fetched).coerceAtLeast(0) }
            val previous=if(entry?.status==200) try { decode(entry.body) } catch(e:CancellationException) { throw e } catch(_:Exception) { null } else null
            if(entry!=null && age!! < if(entry.status==404) DAY else ttlMillis) {
                if(entry.status==404) throw UpstreamNotFound()
                if(previous!=null) {
                    if (now - entry.accessed >= ACCESS_TOUCH_INTERVAL) {
                        db.write { execute("UPDATE discover_cache SET accessed=? WHERE key=?",now,digest) }
                    }
                    return@withLock Cached(previous,CacheAge(entry.fetched,age/1000,false),entry.generation,mapOf(digest to entry.generation))
                }
            }
            val refreshStarted=clock.monotonicNanos()
            var storing=false
            try {
                val response=fetch()
                if(response.status!=200 && response.status!=404) throw UpstreamUnavailable(reason=UpstreamFailure.HttpStatus)
                val value=if(response.status==200) try { decode(response.body) } catch(e:CancellationException) { throw e } catch(_:Exception) { diagnostics.parseFailure(key.baseUrl); throw UpstreamUnavailable(reason=UpstreamFailure.Parse) } else null
                val fetched=clock.wallMillis(); val generation=UUID.randomUUID().toString()
                storing=true
                db.write {
                    execute("INSERT OR REPLACE INTO discover_cache(key,status,body,fetched,accessed,generation,bytes) VALUES(?,?,?,?,?,?,?)",digest,response.status,response.body,fetched,fetched,generation,response.body.size)
                    pruneIn(this,fetched)
                }
                if(response.status==404) throw UpstreamNotFound()
                @Suppress("UNCHECKED_CAST")
                Cached(value as T,CacheAge(fetched,0,false),generation,mapOf(digest to generation))
            } catch(e:CancellationException) { throw e }
              catch(e:UpstreamNotFound) { throw e }
              catch(e:Exception) {
                val reason=if(storing)UpstreamFailure.CacheWrite else (e as? UpstreamUnavailable)?.reason ?: UpstreamFailure.Unavailable
                // A deliberately cache-only lookup never attempted an upstream refresh.
                if(reason!=UpstreamFailure.CacheOnly) diagnostics.refreshFailure(key.baseUrl,reason,clock.monotonicNanos()-refreshStarted)
                if(previous!=null && entry!=null && clock.wallMillis()-entry.fetched<=MAX_AGE) {
                    diagnostics.stale(key.baseUrl,reason)
                    Cached(previous,CacheAge(entry.fetched,(clock.wallMillis()-entry.fetched).coerceAtLeast(0)/1000,true),entry.generation,mapOf(digest to entry.generation))
                }
                else throw (e as? UpstreamUnavailable ?: UpstreamUnavailable())
            }
        }
    }
    /** A stored answer without taking the key's refresh lock or calling upstream, so it is safe while the caller
     * holds the database lock. Positives are returned up to [MAX_AGE], negatives for their day; age in milliseconds. */
    fun peek(key:CacheKey):Peeked? = peek(key.digest())
    fun peek(digest:String):Peeked? = db.read {
        single("SELECT status,body,fetched FROM discover_cache WHERE key=?",digest) { Peeked(it.int("status"),it.bytes("body")!!,(clock.wallMillis()-it.long("fetched")).coerceAtLeast(0)) }
    }?.takeIf { (it.status==200 && it.ageMillis<=MAX_AGE) || (it.status==404 && it.ageMillis<DAY) }
    /** Stores [body] under [key] as a positive (200) or a negative (404), replacing any earlier answer. */
    fun put(key:CacheKey,status:Int,body:ByteArray) {
        require(status==200 || status==404)
        val now=clock.wallMillis()
        db.write {
            execute("INSERT OR REPLACE INTO discover_cache(key,status,body,fetched,accessed,generation,bytes) VALUES(?,?,?,?,?,?,?)",key.digest(),status,body,now,now,UUID.randomUUID().toString(),body.size)
            pruneIn(this,now)
        }
    }
    class Peeked(val status:Int,val body:ByteArray,val ageMillis:Long)
    /**
     * The stored answer without taking the key's lock or touching the network, so a request never
     * queues behind a refresh in flight. Older than [ttlMillis] is returned marked stale; past
     * [MAX_AGE], not stored, not a 200, or unreadable, null.
     */
    fun <T> peek(key:CacheKey,ttlMillis:Long,decode:(ByteArray)->T):Cached<T>? {
        val digest=key.digest(); val now=clock.wallMillis()
        val entry=db.read { single("SELECT status,body,fetched,accessed,generation FROM discover_cache WHERE key=?",digest) { Entry(it.int("status"),it.bytes("body")!!,it.long("fetched"),it.long("accessed"),it.string("generation")) } } ?: return null
        val age=(now-entry.fetched).coerceAtLeast(0)
        if(entry.status!=200 || age>MAX_AGE) return null
        val value=try { decode(entry.body) } catch(e:CancellationException) { throw e } catch(_:Exception) { return null }
        return Cached(value,CacheAge(entry.fetched,age/1000,age>=ttlMillis),entry.generation,mapOf(digest to entry.generation))
    }
    fun contains(dependencies:Map<String,String>):Boolean = db.read {
        dependencies.all { (key,generation) -> long("SELECT count(*) FROM discover_cache WHERE key=? AND generation=? AND fetched>=?",key,generation,clock.wallMillis()-MAX_AGE)==1L }
    }
    fun prune() { db.write { pruneIn(this,clock.wallMillis()) } }
    private fun pruneIn(session:Db.Session,now:Long) = with(session) {
        execute("DELETE FROM discover_cache WHERE fetched<?",now-MAX_AGE)
        var size=long("SELECT coalesce(sum(bytes),0) FROM discover_cache")
        val snapshotBytes=if(long("SELECT count(*) FROM sqlite_master WHERE name='discover_snapshot'")>0)long("SELECT coalesce(sum(length(CAST(data AS BLOB))+length(CAST(dependencies AS BLOB))),0) FROM discover_snapshot") else 0L
        val available=(byteBudget-snapshotBytes).coerceAtLeast(0)
        if(size>available) for((key,bytes) in query("SELECT key,bytes FROM discover_cache ORDER BY accessed,key") { it.string("key") to it.long("bytes") }) {
            execute("DELETE FROM discover_cache WHERE key=?",key); size-=bytes
            if(size<=available) break
        }
    }
}
