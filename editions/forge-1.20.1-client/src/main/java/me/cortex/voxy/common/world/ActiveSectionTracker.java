package me.cortex.voxy.common.world;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.other.Mapper;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.StampedLock;

public final class ActiveSectionTracker {
    private static final IdleSectionCache SHARED_IDLE_CACHE = new IdleSectionCache(
            Runtime.getRuntime().maxMemory() >= (1L << 32) - (200L << 20) ? 2048 : 1024);

    //Deserialize into the supplied section, returns true on success, false on failure
    public interface SectionLoader {int load(WorldSection section);}

    static final class FreshLoad {
        // Left unset when an existing section was acquired, including another thread's load.
        int status = -1;
    }

    //Loaded section world cache, TODO: get rid of VolatileHolder and use something more sane
    private static final class VolatileHolder <T> {
        private static final VarHandle PRE_ACQUIRE_COUNT;
        private static final VarHandle POST_ACQUIRE_COUNT;
        static {
            try {
                PRE_ACQUIRE_COUNT = MethodHandles.lookup().findVarHandle(VolatileHolder.class, "preAcquireCount", int.class);
                POST_ACQUIRE_COUNT = MethodHandles.lookup().findVarHandle(VolatileHolder.class, "postAcquireCount", int.class);
            } catch (NoSuchFieldException | IllegalAccessException e) {
                throw new RuntimeException(e);
            }
        }
        public volatile int preAcquireCount;
        public volatile int postAcquireCount;
        public volatile T obj;
        public volatile Throwable failure;
    }

    private final AtomicInteger loadedSections = new AtomicInteger();
    private final Long2ObjectOpenHashMap<VolatileHolder<WorldSection>>[] loadedSectionCache;
    private final StampedLock[] locks;
    private final SectionLoader loader;
    // Each flag is protected by the corresponding slice lock.
    private final boolean[] closedSlices;
    private final AtomicReference<Runnable> afterDrain = new AtomicReference<>();

    private final IdleSectionCache idleCache;
    // Accessed under the idle cache's monitor.
    int idleSections;
    private final LongAdder activeHits = new LongAdder();
    private final LongAdder idleHits = new LongAdder();
    private final LongAdder storageLoads = new LongAdder();

    @Nullable
    public final WorldEngine engine;

    ActiveSectionTracker(int numSlicesBits, SectionLoader loader, WorldEngine engine) {
        this(numSlicesBits, loader, engine, SHARED_IDLE_CACHE);
    }

    @SuppressWarnings("unchecked")
    ActiveSectionTracker(int numSlicesBits, SectionLoader loader, @Nullable WorldEngine engine, IdleSectionCache idleCache) {
        this.engine = engine;

        this.loader = loader;
        this.loadedSectionCache = new Long2ObjectOpenHashMap[1<<numSlicesBits];
        this.idleCache = idleCache;
        this.locks = new StampedLock[1<<numSlicesBits];
        this.closedSlices = new boolean[this.locks.length];
        for (int i = 0; i < this.loadedSectionCache.length; i++) {
            this.loadedSectionCache[i] = new Long2ObjectOpenHashMap<>(1024);
            this.locks[i] = new StampedLock();
        }
    }

    public WorldSection acquire(int lvl, int x, int y, int z, boolean nullOnEmpty) {
        return this.acquire(WorldEngine.getWorldSectionId(lvl, x, y, z), nullOnEmpty);
    }

    /** 只借用仍由当前 holder 发布的脏区段，不加载或复活旧缓存对象。 */
    WorldSection acquireForSaveRetry(WorldSection candidate) {
        int index = this.getCacheArrayIndex(candidate.key);
        var lock = this.locks[index];
        long stamp = lock.readLock();
        try {
            var holder = this.loadedSectionCache[index].get(candidate.key);
            return holder != null && holder.obj == candidate && candidate.shouldSave()
                    && candidate.tryAcquire() ? candidate : null;
        } finally {
            lock.unlockRead(stamp);
        }
    }

    public WorldSection acquire(long key, boolean nullOnEmpty) {
        return this.acquire(key, nullOnEmpty, null);
    }

    WorldSection acquire(long key, boolean nullOnEmpty, @Nullable FreshLoad freshLoad) {
        //TODO: add optional verification check to ensure this (or other critical systems) arnt being called on the render or server thread
        if (this.engine != null) this.engine.lastActiveTime = System.currentTimeMillis();
        int index = this.getCacheArrayIndex(key);
        var cache = this.loadedSectionCache[index];
        final var lock = this.locks[index];
        VolatileHolder<WorldSection> holder = null;
        boolean isLoader = false;
        WorldSection section = null;

        {
            long stamp = lock.readLock();
            try {
                if (this.closedSlices[index]) throw new IllegalStateException("Terrain reader is closed");
                holder = cache.get(key);
                if (holder != null) {//Return already loaded entry
                    section = holder.obj;
                    if (section != null) {
                        section.acquire();
                        this.activeHits.increment();
                        lock.unlockRead(stamp);
                        stamp = 0;
                        return section;
                    }
                    lock.unlockRead(stamp);
                    stamp = 0;
                } else {//Try to create holder
                    holder = new VolatileHolder<>();
                    long ws = lock.tryConvertToWriteLock(stamp);
                    if (ws == 0) {//Failed to convert, unlock read and get write
                        lock.unlockRead(stamp);
                        stamp = lock.writeLock();
                    } else {
                        stamp = ws;
                    }
                    if (this.closedSlices[index]) throw new IllegalStateException("Terrain reader is closed");
                    var eHolder = cache.putIfAbsent(key, holder);//We put if absent because on failure to convert to write, it leaves race condition
                    if (eHolder == null) this.loadedSections.incrementAndGet();
                    lock.unlockWrite(stamp);
                    stamp = 0;
                    if (eHolder == null) {//We are the loader
                        isLoader = true;
                    } else {
                        holder = eHolder;
                    }
                }
            } finally {
                if (stamp != 0) {
                    lock.unlock(stamp);
                }
            }
        }

        if (!isLoader) {
            VolatileHolder.PRE_ACQUIRE_COUNT.getAndAdd(holder, 1);
            boolean interrupted = false;
            try {
                // 等待发布结果，不占用 CPU；失败也必须唤醒所有等待者。
                synchronized (holder) {
                    while (holder.obj == null && holder.failure == null) {
                        try {
                            holder.wait();
                        } catch (InterruptedException ignored) {
                            interrupted = true;
                        }
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
            if (holder.failure != null) {
                if (holder.failure instanceof Error error) throw error;
                throw (RuntimeException) holder.failure;
            }
            section = holder.obj;
            if ((int) VolatileHolder.POST_ACQUIRE_COUNT.getAndAdd(holder, -1) > 0) {
                this.activeHits.increment();
                return section;
            }
            // 迟到等待者须核对 holder 身份，避免拿到下一轮尚未发布的 LRU 复用对象。
            long stamp = lock.readLock();
            try {
                if (cache.get(key) == holder && section.tryAcquire()) {
                    this.activeHits.increment();
                    return section;
                }
            } finally {
                lock.unlockRead(stamp);
            }
            return this.acquire(key, nullOnEmpty, freshLoad);
        }

        try {
            section = this.idleCache.take(this, key);

            int status = 0;
            if (section != null) {
                section.primeForReuse();
                this.idleHits.increment();
            } else {
                section = new WorldSection(WorldEngine.getLevel(key), WorldEngine.getX(key),
                        WorldEngine.getY(key), WorldEngine.getZ(key), this);
                this.storageLoads.increment();
                status = this.loader.load(section);
                if (status < 0) {
                    Logger.error("Unable to load section " + section.key + " setting to air");
                    status = 1;
                }
                if (status == 1) {
                    Arrays.fill(section.data, Mapper.composeMappingId((byte) 15, 0, 0));
                }
                if (freshLoad != null) freshLoad.status = status;
                section.acquire(1);
            }
            int preAcquireCount = (int) VolatileHolder.PRE_ACQUIRE_COUNT.getAndSet(holder, 0);
            section.acquire(preAcquireCount);
            VolatileHolder.POST_ACQUIRE_COUNT.set(holder, preAcquireCount);
            synchronized (holder) {
                holder.obj = section;
                holder.notifyAll();
            }
            if (nullOnEmpty && status == 1) {
                section.release();
                return null;
            }
            return section;
        } catch (RuntimeException | Error failure) {
            // 仅移除本次未发布的 holder，允许后续调用重新加载。
            if (holder.obj == null) {
                long stamp = lock.writeLock();
                try {
                    cache.remove(key, holder);
                    synchronized (holder) {
                        holder.failure = failure;
                        holder.notifyAll();
                    }
                } finally {
                    lock.unlockWrite(stamp);
                }
                if (section != null) section._releaseArray();
                this.sectionUnloaded();
            }
            throw failure;
        }
    }

    void tryUnload(WorldSection section, int hints) {
        if (this.engine != null) this.engine.lastActiveTime = System.currentTimeMillis();
        if (section.shouldSave()&&this.engine!=null) {
            if (section.tryAcquire()) {
                VarHandle.loadLoadFence();
                if (section.shouldSave()) {//If we should try enqueue
                    if (!this.engine.saveSection(section, false, true)) {
                        //we didnt enqueue the section in the save queue so we must unload it manually
                        Logger.info("section raced to into save queue, we lost");
                        section.release(true, hints);//We need to try unload cause else we may loose state
                    } else {
                        //section is queued, and we gave it the acquired section, so we can just return
                        return;//We just return
                    }
                } else {
                    Logger.warn("section raced to save queue, we lost");
                    section.release(true, hints);//Unload cause we need to retry the whole thing again
                }
            } else {
                if (section.shouldSave()) {
                    //This is bad
                    Logger.error("failed to acquire section, but we need to save, this is really bad");
                } else {
                    Logger.info("raced section");
                }
            }
            return;//If we reach here, we need to just return, unload pipeline will be taken care of elsewhere
        }

        if (section.getRefCount() != 0) {
            return;
        }
        int index = this.getCacheArrayIndex(section.key);
        final var cache = this.loadedSectionCache[index];
        WorldSection sec = null;
        final var lock = this.locks[index];
        long stamp = lock.writeLock();
        // 保存、校验或缓存操作抛错时也要释放锁。
        try {
            if (section.getRefCount() != 0) {
                lock.unlockWrite(stamp);
                stamp = 0;
                return;
            }
            boolean shouldRetryExit = false;
            {
                VarHandle.loadLoadFence();
                if (this.engine != null && section.shouldSave()) {//Last call for saving
                    if (section.tryAcquire()) {
                        if (!this.engine.saveSection(section, true, true)) {//not allowed to block as we are in a lock
                            //We didnt enqueue the save here, so we must unload
                            // but unload in a recursive
                            //VarHandle.fullFence();
                            //shouldRetryExit |= section.getRefCount()!=1;//if we arnt the only ref
                            //VarHandle.fullFence();
                            //shouldRetryExit |= section.isDirty;//or if the section is now dirty, note this must go AFTER the ref check, since you can only mark live sections as dirty

                            shouldRetryExit |= true;//Always force retry when/if we hit this case
                            section.release(false, hints);//Special, we cannot unload here else we deadlock
                            //we can do a no-unload since we are guarenteed to retry
                        }


                        //NOTE: think have since fixed this issue
                        //In theory there can be a race condition here, where if this thread is paused
                        // the save queue fully finishes, the state is dirty == false inSaveQueue == false
                        // but the acquire count is at least 1
                        //if another thread marks this chunk as dirty (it would have acquired it after the inital `section.getRefCount() != 0`
                        // return check) and releases it, since the acquire count is still 1 (acquired here)
                        // then it doesnt trigger a save attempt but the dirty flag is set
                        //then this code continues and it causes badness cause its now in an invalid state
                    } else {
                        throw new IllegalStateException("Section was dirty but is also unloaded, this is very bad");
                    }
                }

                //This is a painful case, we need to abort here if there was a funky thing that happened
                if (shouldRetryExit) {
                    lock.unlockWrite(stamp);
                    stamp = 0;
                    //retry
                    this.tryUnload(section, hints);
                    return;
                }

                if (section.getRefCount() == 0 && section.trySetFreed()) {
                    var cached = cache.remove(section.key);
                    var obj = cached.obj;
                    if (obj == null) {
                        throw new IllegalStateException("This should be impossible: " + WorldEngine.pprintPos(section.key) + " secObj: " + System.identityHashCode(section));
                    }
                    if (obj != section) {
                        throw new IllegalStateException("Removed section not the same as the referenced section in the cache: cached: " + obj + " got: " + section + " A: " + WorldSection.ATOMIC_STATE_HANDLE.get(obj) + " B: " +WorldSection.ATOMIC_STATE_HANDLE.get(section));
                    }
                    sec = section;
                }
            }

            if (sec != null) {
                // Keep the slice locked until the section is visible in the shared cache.
                if ((hints & WorldSection.RELEASE_HINT_DONT_CACHE) == 0) {
                    this.idleCache.add(sec);
                } else {
                    sec._releaseArray();
                }
            }
        } finally {
            if (stamp != 0) {
                lock.unlockWrite(stamp);
            }
        }
        if (sec != null) this.sectionUnloaded();
    }

    // A reader can outlive its renderer while a terrain consumer holds sampled sections.
    void closeWhenDrained(Runnable cleanup) {
        for (int index = 0; index < this.locks.length; index++) {
            var lock = this.locks[index];
            long stamp = lock.writeLock();
            try {
                this.closedSlices[index] = true;
            } finally {
                lock.unlockWrite(stamp);
            }
        }
        this.afterDrain.set(cleanup);
        this.finishIfDrained();
    }

    private void sectionUnloaded() {
        if (this.loadedSections.decrementAndGet() == 0 && this.afterDrain.get() != null) {
            this.finishIfDrained();
        }
    }

    private void finishIfDrained() {
        if (this.loadedSections.get() == 0) {
            Runnable cleanup = this.afterDrain.getAndSet(null);
            if (cleanup != null) cleanup.run();
        }
    }

    private int getCacheArrayIndex(long pos) {
        return (int) (mixStafford13(pos) & (this.loadedSectionCache.length-1));
    }

    public static long mixStafford13(long seed) {
        seed = (seed ^ seed >>> 30) * -4658895280553007687L;
        seed = (seed ^ seed >>> 27) * -7723592293110705685L;
        return seed ^ seed >>> 31;
    }

    public int getLoadedCacheCount() {
        return this.loadedSections.get();
    }

    void clearIdleSections() {
        this.idleCache.removeAll(this);
    }

    WorldEngine.SectionCacheStats cacheStats() {
        return new WorldEngine.SectionCacheStats(this.getLoadedCacheCount(),
                this.idleCache.size(this), this.idleCache.size(), this.idleCache.capacity(),
                WorldSection.getPooledArrayCount(), this.activeHits.sum(), this.idleHits.sum(), this.storageLoads.sum());
    }
}
