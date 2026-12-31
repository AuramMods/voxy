package me.cortex.voxy.server;

import me.cortex.voxy.common.config.section.LodSectionStorage;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.world.WorldEngine;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderOwner;
import net.minecraft.core.IdMapper;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

class ServerColumnWriterTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void heapPressureDrainsExistingWritesAndAdmitsWaitingColumnsOneAtATime(@TempDir Path temp) throws Exception {
        var admission = new PremeshAdmission(() -> 0.90);
        long second = TimeUnit.SECONDS.toNanos(1);
        int columns = admission.beginTick(0, 16, 0);
        assertEquals(16, columns);
        try (var fixture = new Fixture(temp.resolve("pressure.sqlite"))) {
            try (var gate = new DrainGate(fixture)) {
                for (int x = 0; x < 4; x++) {
                    assertTrue(admission.tryStartConversion());
                    gate.submit(fixture.prepare(x, 0, 1), () -> true);
                }
                admission.beginTick(second, columns, 4);
                assertEquals(1, admission.beginTick(2 * second, columns, 4));
                assertFalse(admission.tryStartConversion());
                var writes = gate.finish();
                assertEquals(4, writes.size());
                for (var changed : writes) assertNotNull(changed);
            }

            int paused = ServerLodGenerator.admissionLimit(columns, true, false);
            assertEquals(0, admission.beginTick(3 * second, paused, 0));
            assertFalse(admission.tryStartConversion());
            for (int x = 4; x < columns; x++) {
                assertEquals(1, admission.beginTick(x * second, columns, 0));
                assertTrue(admission.tryStartConversion());
                assertFalse(admission.tryStartConversion());
                var write = new CompletableFuture<long[]>();
                fixture.writer.premesh(fixture.prepare(x, 0, 1), () -> true, write);
                assertNotNull(write.get(1, TimeUnit.SECONDS));
            }
            for (int x = 0; x < columns; x++) assertTrue(fixture.storage.hasColumn(ChunkPos.asLong(x, 0)));
        }
    }

    @Test
    void mergesSharedSectionsAndSkipsCoveredColumns(@TempDir Path temp) throws Exception {
        try (var fixture = new Fixture(temp.resolve("voxy.sqlite"))) {
            var first = fixture.prepare(0, 0, 1);
            var second = fixture.prepare(1, 0, 1);
            long[] expected = {first.sections()[0].get(0, 3, 7, 9), second.sections()[0].get(0, 3, 7, 9)};
            var results = queuedTogether(fixture, first, () -> true, second, () -> true);
            long base = WorldEngine.getWorldSectionId(0, 0, 0, 0);
            long parent = WorldEngine.getWorldSectionId(4, 0, 0, 0);
            for (int chunkX = 0; chunkX < 2; chunkX++) {
                assertTrue(Arrays.stream(results[chunkX]).anyMatch(key -> key == parent));
                assertTrue(fixture.storage.hasColumn(ChunkPos.asLong(chunkX, 0)));
            }
            var stored = fixture.storage.read(base);
            assertEquals(1, stored.number());
            assertEquals(1, fixture.storage.revision(parent));
            assertTrue(stored.section().coverage().isKnownVoxel(0));
            assertTrue(stored.section().coverage().isKnownVoxel(16));
            for (int chunkX = 0; chunkX < 2; chunkX++) {
                assertEquals(expected[chunkX], stored.section().voxels()[(7 << 10) | (9 << 5) | (3 + chunkX * 16)]);
            }
            var duplicate = new CompletableFuture<long[]>();
            fixture.writer.premesh(fixture.prepare(1, 0, 1), () -> true, duplicate);
            assertNull(duplicate.join());
            assertEquals(1, fixture.storage.revision(parent));
            assertEquals(3, fixture.buffers.size());
        }
    }

    @Test
    void retainsTheFoldedSampleWhenTheOwnerHasNoCoverage(@TempDir Path temp) throws Exception {
        try (var fixture = new Fixture(temp.resolve("planet.sqlite"))) {
            long here = BlockPos.asLong(4, 7, 9);
            long owner = BlockPos.asLong(67, 7, 9);
            long stone;
            try (var input = fixture.prepare(4, 0, 1)) {
                stone = input.sections()[0].get(0, 3, 7, 9);
                assertNotNull(fixture.writer.commit(input, false, () -> true));
            }
            var missing = new java.util.concurrent.atomic.AtomicBoolean();
            var writer = new ServerColumnWriter(fixture.world, fixture.storage, fixture.compression,
                    section -> pos -> pos != here ? pos : missing.get() ? BlockPos.asLong(4099, 7, 9) : owner, null);
            for (boolean unavailable : new boolean[]{false, true}) {
                missing.set(unavailable);
                try (var input = fixture.prepare(0, 0, 1)) {
                    assertNotEquals(stone, input.sections()[0].get(0, 4, 7, 9));
                    assertNotNull(writer.commit(input, false, () -> true));
                    assertEquals(stone, input.sections()[0].get(0, 4, 7, 9));
                    assertEquals(2, input.sections()[0].lvl0NonAirCount);
                }
            }
        }
    }

    @Test
    void publishesPreviouslyMissingPaddingWithItsOwner(@TempDir Path temp) throws Exception {
        try (var fixture = new Fixture(temp.resolve("planet.sqlite"))) {
            long here = BlockPos.asLong(4, 7, 9), owner = BlockPos.asLong(67, 7, 9);
            long target = net.minecraft.core.SectionPos.blockToSection(here);
            var writer = new ServerColumnWriter(fixture.world, fixture.storage, fixture.compression,
                    section -> pos -> pos == here ? owner : pos,
                    (section, emit) -> { if (section == net.minecraft.core.SectionPos.blockToSection(owner)) emit.accept(target); });
            long base = WorldEngine.getWorldSectionId(0, 0, 0, 0);
            int index = me.cortex.voxy.common.world.WorldSection.getIndex(4, 7, 9);
            long before;
            try (var neighbor = fixture.prepare(0, 0, 1)) {
                writer.commit(neighbor, true, () -> true);
                before = fixture.storage.read(base).section().voxels()[index];
            }
            try (var source = fixture.prepare(4, 0, 1)) {
                long value = source.sections()[0].get(0, 3, 7, 9);
                assertNotEquals(before, value);
                var keys = writer.commit(source, true, () -> true);
                assertTrue(Arrays.stream(keys).anyMatch(key -> key == base));
                assertEquals(value, fixture.storage.read(base).section().voxels()[index]);
            }
        }
    }

    @Test
    void discardsSupersededMutationAndStillCommitsItsNeighbor(@TempDir Path temp) throws Exception {
        try (var fixture = new Fixture(temp.resolve("voxy.sqlite"))) {
            var checks = new AtomicInteger();
            var results = queuedTogether(fixture, fixture.prepare(0, 0, 1), () -> checks.getAndIncrement() == 0,
                    fixture.prepare(1, 0, 1), () -> true);
            assertNull(results[0]);
            assertNotNull(results[1]);
            assertFalse(fixture.storage.hasColumn(ChunkPos.asLong(0, 0)));
            assertTrue(fixture.storage.hasColumn(ChunkPos.asLong(1, 0)));
            var stored = fixture.storage.read(WorldEngine.getWorldSectionId(0, 0, 0, 0));
            assertFalse(stored.section().coverage().isKnownVoxel(0));
            assertTrue(stored.section().coverage().isKnownVoxel(16));
            try (var replacement = fixture.prepare(0, 0, 1)) {
                assertNotNull(fixture.writer.commit(replacement, false, () -> true));
            }
            assertTrue(fixture.storage.hasColumn(ChunkPos.asLong(0, 0)));
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "VOXY_BENCH_PREMESH", matches = "1")
    void benchmarkAdjacentColumnWrites(@TempDir Path temp) throws Exception {
        for (int run = 0; run < 4; run++) {
            for (int lanes : new int[]{0, 1, 4, 8}) {
                try (var fixture = new Fixture(temp.resolve(run + "-" + lanes + ".sqlite"), Math.max(1, lanes))) {
                    var chunks = new ArrayList<ServerChunkSnapshot.Prepared>();
                    for (int index = 0; index < 96; index++) chunks.add(fixture.prepare(index % 12, index / 12, 24));
                    long elapsed;
                    if (lanes != 0) {
                        try (var gate = new DrainGate(fixture)) {
                            for (var chunk : chunks) gate.submit(chunk, () -> true);
                            long start = System.nanoTime();
                            gate.finish();
                            elapsed = System.nanoTime() - start;
                        }
                    } else {
                        long start = System.nanoTime();
                        for (var chunk : chunks) {
                            try (chunk) {
                                assertNotNull(fixture.writer.commit(chunk, true, () -> true));
                            }
                        }
                        elapsed = System.nanoTime() - start;
                    }
                    for (var chunk : chunks) assertTrue(fixture.storage.hasColumn(chunk.position().toLong()));
                    System.out.printf("%s: %.1f columns/s%n", lanes == 0 ? "individual" : "batched, " + lanes + " lanes",
                            96e9 / elapsed);
                }
            }
        }
    }

    private static long[][] queuedTogether(Fixture fixture, ServerChunkSnapshot.Prepared first, BooleanSupplier firstCurrent,
            ServerChunkSnapshot.Prepared second, BooleanSupplier secondCurrent) throws Exception {
        try (var gate = new DrainGate(fixture)) {
            gate.submit(first, firstCurrent);
            gate.submit(second, secondCurrent);
            var results = gate.finish();
            return results.toArray(long[][]::new);
        }
    }

    private static final class DrainGate implements AutoCloseable {
        final CountDownLatch release = new CountDownLatch(1);
        final ArrayList<CompletableFuture<long[]>> results = new ArrayList<>();
        final Fixture fixture;
        final CompletableFuture<Void> worker;

        DrainGate(Fixture fixture) throws Exception {
            this.fixture = fixture;
            var entered = new CountDownLatch(1);
            var sentinel = new CompletableFuture<long[]>();
            var chunk = fixture.prepare(32, 32, 1);
            this.worker = CompletableFuture.runAsync(() -> fixture.writer.premesh(chunk, () -> {
                entered.countDown();
                try {
                    if (!this.release.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("Test drain not released");
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
                return false;
            }, sentinel));
            assertTrue(entered.await(10, TimeUnit.SECONDS));
        }

        void submit(ServerChunkSnapshot.Prepared chunk, BooleanSupplier current) {
            var future = new CompletableFuture<long[]>();
            this.results.add(future);
            this.fixture.writer.premesh(chunk, current, future);
            assertFalse(future.isDone());
        }

        ArrayList<long[]> finish() throws Exception {
            this.release.countDown();
            this.worker.get(30, TimeUnit.SECONDS);
            var changes = new ArrayList<long[]>();
            for (var result : this.results) changes.add(result.get(1, TimeUnit.SECONDS));
            return changes;
        }

        @Override
        public void close() throws Exception {
            this.release.countDown();
            this.worker.get(30, TimeUnit.SECONDS);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final LodSectionStorage storage;
        final WorldEngine world;
        final ServerColumnWriter writer;
        final ThreadPoolExecutor compression;
        final ArrayBlockingQueue<VoxelizedSection> buffers = new ArrayBlockingQueue<>(32);
        final ServerChunkSnapshot.Section template;

        Fixture(Path path) throws Exception {
            this(path, 4);
        }

        Fixture(Path path, int lanes) throws Exception {
            this.storage = new LodSectionStorage(path);
            this.world = new WorldEngine(this.storage);
            this.compression = new ThreadPoolExecutor(lanes, lanes, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
            this.writer = new ServerColumnWriter(this.world, this.storage, this.compression);
            Holder<Biome> plains = Holder.Reference.createStandAlone(new HolderOwner<>() {}, Biomes.PLAINS);
            var biomeIds = new IdMapper<Holder<Biome>>();
            biomeIds.add(plains);
            var biomes = new PalettedContainer<>(biomeIds, plains, PalettedContainer.Strategy.SECTION_BIOMES);
            var blocks = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(),
                    PalettedContainer.Strategy.SECTION_STATES);
            blocks.set(3, 7, 9, Blocks.STONE.defaultBlockState());
            this.template = new ServerChunkSnapshot.Section(blocks, biomes,
                    (blockX, blockY, blockZ) -> (byte) (blockX ^ (blockY << 4)));
        }

        ServerChunkSnapshot.Prepared prepare(int chunkX, int chunkZ, int height) {
            var sections = new ServerChunkSnapshot.Section[height];
            Arrays.fill(sections, this.template);
            return new ServerChunkSnapshot(new ChunkPos(chunkX, chunkZ), 0, sections)
                    .voxelize(this.world.getMapper(), this.buffers);
        }

        @Override
        public void close() {
            this.compression.shutdown();
            this.world.free();
        }
    }
}
