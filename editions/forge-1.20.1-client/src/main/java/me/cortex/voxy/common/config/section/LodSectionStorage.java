package me.cortex.voxy.common.config.section;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import me.cortex.voxy.common.world.LodSectionSnapshot;
import me.cortex.voxy.common.world.SurfaceDataCoverage;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import org.sqlite.Function;
import org.sqlite.SQLiteConfig;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/** One dimension's headless section store. Column coverage and its revised LODs commit together. */
public final class LodSectionStorage extends SectionStorage implements AutoCloseable {
    private static final int SECTION_IO_BUFFER_SIZE = 32 * 1024;

    public record Revision(long number, LodSectionSnapshot section) {}
    public record TileVersion(long revision, long content) {}
    public record WireTile(TileVersion version, byte[] data) {}

    // One decoded tile occupies about 256 KiB. Bound the per-dimension working set.
    private final LinkedHashMap<Long, StoredTile> recentReads = new LinkedHashMap<>(16, 0.75f, true);
    private final DecoderPool decoders = new DecoderPool();
    private final Connection db;

    private static final class StoredTile {
        final long revision;
        final byte[] encoded;
        private LodSectionSnapshot decoded;

        StoredTile(long revision, byte[] encoded) {
            this.revision = revision;
            this.encoded = encoded;
        }

        synchronized LodSectionSnapshot decodeOnce(long key, DecoderPool decoders) throws IOException {
            if (decoded == null) {
                DecoderScratch scratch = decoders.borrow();
                try {
                    decoded = decode(key, encoded, scratch);
                } finally {
                    decoders.release(scratch);
                }
            }
            return decoded;
        }
    }

    public static LodSectionStorage openReadOnly(Path path) throws SQLException {
        var config = new SQLiteConfig();
        config.setReadOnly(true);
        return new LodSectionStorage(DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath(),
                config.toProperties()));
    }

    private LodSectionStorage(Connection connection) {
        this.db = connection;
    }

    public LodSectionStorage(Path path) throws SQLException, ClassNotFoundException {
        Class.forName("org.sqlite.JDBC");
        Connection connection = DriverManager.getConnection("jdbc:sqlite:" + path.toAbsolutePath());
        try (var statement = connection.createStatement()) {
            Function.create(connection, "voxy_same_section", new Function() {
                @Override
                protected void xFunc() throws SQLException {
                    this.result(sameSectionContent(this.value_blob(0), this.value_blob(1)) ? 1 : 0);
                }
            }, 2, Function.FLAG_DETERMINISTIC);
            statement.execute("PRAGMA journal_mode=WAL");
            statement.execute("PRAGMA synchronous=FULL");
            statement.execute("CREATE TABLE IF NOT EXISTS mappings (id INTEGER PRIMARY KEY, data BLOB NOT NULL)");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS section_v1 (
                        id INTEGER PRIMARY KEY,
                        level INTEGER NOT NULL,
                        revision INTEGER NOT NULL,
                        data BLOB NOT NULL
                    )
                    """);
            statement.execute("CREATE INDEX IF NOT EXISTS section_v1_level ON section_v1(level)");
            statement.execute("CREATE TABLE IF NOT EXISTS completed_columns (id INTEGER PRIMARY KEY)");
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS remote_versions (
                        id INTEGER PRIMARY KEY, session TEXT NOT NULL, revision INTEGER NOT NULL,
                        content INTEGER NOT NULL, children INTEGER NOT NULL
                    )
                    """);
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS wire_tiles_v1 (
                        id INTEGER PRIMARY KEY, revision INTEGER NOT NULL, content INTEGER NOT NULL,
                        data BLOB NOT NULL
                    )
                    """);
            boolean legacyCache;
            try (var result = statement.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='remote_tiles'")) {
                legacyCache = result.next();
            }
            if (legacyCache) {
                statement.executeUpdate("""
                        INSERT OR IGNORE INTO remote_versions(id, session, revision, content, children)
                            SELECT cached.id, '00000000-0000-0000-0000-000000000000', cached.revision, 0,
                                cached.children FROM remote_tiles cached JOIN section_v1 section ON cached.id=section.id
                        """);
            }
        } catch (SQLException ex) {
            try {
                connection.close();
            } catch (SQLException closeFailure) {
                ex.addSuppressed(closeFailure);
            }
            throw ex;
        }
        this.db = connection;
    }

    public synchronized boolean hasColumn(long column) {
        try (var query = this.db.prepareStatement("SELECT 1 FROM completed_columns WHERE id=?")) {
            query.setLong(1, column);
            try (var result = query.executeQuery()) {
                return result.next();
            }
        } catch (SQLException ex) {
            throw storageFailure(ex);
        }
    }

    public record ColumnRange(long first, long last) {}

    /** Counts completed columns in disjoint, inclusive ranges of packed chunk keys. */
    public synchronized long countCompletedColumns(Collection<ColumnRange> ranges) throws SQLException {
        long count = 0;
        try (var query = this.db.prepareStatement("SELECT COUNT(*) FROM completed_columns WHERE id BETWEEN ? AND ?")) {
            for (var range : ranges) {
                query.setLong(1, range.first());
                query.setLong(2, range.last());
                try (var result = query.executeQuery()) {
                    if (result.next()) count += result.getLong(1);
                }
            }
        }
        return count;
    }

    public record RemoteTile(UUID session, TileVersion version, byte children) {
        public boolean needs(UUID session, TileVersion offered) {
            return offered.content() != this.version.content()
                    && (!session.equals(this.session) || offered.revision() > this.version.revision());
        }
    }

    public synchronized RemoteTile remoteTile(long key) {
        try (var query = this.db.prepareStatement("SELECT session, revision, content, children FROM remote_versions WHERE id=?")) {
            query.setLong(1, key);
            try (var result = query.executeQuery()) {
                return result.next() ? new RemoteTile(UUID.fromString(result.getString(1)),
                        new TileVersion(result.getLong(2), result.getLong(3)), result.getByte(4)) : null;
            }
        } catch (SQLException ex) {
            throw storageFailure(ex);
        }
    }

    public synchronized boolean needsRemote(long key, UUID session, TileVersion version) {
        var current = this.remoteTile(key);
        if (current == null || current.needs(session, version)) return true;
        if (session.equals(current.session()) && version.revision() > current.version().revision()) {
            // The decoded payload is already stored, so only advance the stale-packet fence.
            try (var update = this.db.prepareStatement("UPDATE remote_versions SET revision=? WHERE id=?")) {
                update.setLong(1, version.revision());
                update.setLong(2, key);
                update.executeUpdate();
            } catch (SQLException ex) {
                throw storageFailure(ex);
            }
        }
        return false;
    }

    public boolean commitRemote(LodSectionSnapshot section, UUID session, TileVersion version, byte children) {
        try {
            var bytes = encode(section);
            synchronized (this) {
                var current = this.remoteTile(section.key());
                if (current != null && !current.needs(session, version)) return false;
                this.writeTransaction(null, java.util.List.of(section), new byte[][]{bytes},
                        new RemoteTile(session, version, children));
                return true;
            }
        } catch (SQLException | IOException ex) {
            throw storageFailure(ex);
        }
    }

    public synchronized boolean forgetRemote(long key, UUID session) {
        var current = this.remoteTile(key);
        if (current == null || session.equals(current.session())) return false;
        try (var data = this.db.prepareStatement("DELETE FROM section_v1 WHERE id=?");
             var version = this.db.prepareStatement("DELETE FROM remote_versions WHERE id=?")) {
            this.db.setAutoCommit(false);
            try {
                data.setLong(1, key);
                data.executeUpdate();
                version.setLong(1, key);
                version.executeUpdate();
                this.db.commit();
                return true;
            } catch (SQLException failure) {
                try {
                    this.db.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            } finally {
                this.db.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw storageFailure(failure);
        }
    }

    public synchronized TileVersion wireVersion(long key) {
        try (var query = this.db.prepareStatement("""
                SELECT wire.revision, wire.content FROM wire_tiles_v1 wire JOIN section_v1 section
                    ON wire.id=section.id AND wire.revision=section.revision WHERE wire.id=?
                """)) {
            query.setLong(1, key);
            try (var result = query.executeQuery()) {
                return result.next() ? new TileVersion(result.getLong(1), result.getLong(2)) : null;
            }
        } catch (SQLException ex) {
            throw storageFailure(ex);
        }
    }

    public synchronized WireTile wireTile(long key) {
        try (var query = this.db.prepareStatement("""
                SELECT wire.revision, wire.content, wire.data FROM wire_tiles_v1 wire JOIN section_v1 section
                    ON wire.id=section.id AND wire.revision=section.revision WHERE wire.id=?
                """)) {
            query.setLong(1, key);
            try (var result = query.executeQuery()) {
                return result.next() ? new WireTile(new TileVersion(result.getLong(1), result.getLong(2)),
                        result.getBytes(3)) : null;
            }
        } catch (SQLException ex) {
            throw storageFailure(ex);
        }
    }

    public synchronized boolean cacheWireTile(long key, WireTile tile) {
        try (var query = this.db.prepareStatement("""
                INSERT OR REPLACE INTO wire_tiles_v1(id, revision, content, data)
                    SELECT id, revision, ?, ? FROM section_v1 WHERE id=? AND revision=?
                """)) {
            query.setLong(1, tile.version().content());
            query.setBytes(2, tile.data());
            query.setLong(3, key);
            query.setLong(4, tile.version().revision());
            return query.executeUpdate() != 0;
        } catch (SQLException ex) {
            throw storageFailure(ex);
        }
    }

    public synchronized long revision(long key) {
        try (var query = this.db.prepareStatement("SELECT revision FROM section_v1 WHERE id=?")) {
            query.setLong(1, key);
            try (var result = query.executeQuery()) {
                return result.next() ? result.getLong(1) : 0;
            }
        } catch (SQLException ex) {
            throw storageFailure(ex);
        }
    }

    public Revision read(long key) {
        Revision cached = this.readCached(key);
        return cached == null ? null : new Revision(cached.number(), cached.section().copy());
    }

    private Revision readCached(long key) {
        StoredTile tile;
        synchronized (this) {
            try (var query = this.db.prepareStatement("SELECT revision, data FROM section_v1 WHERE id=?")) {
                query.setLong(1, key);
                try (var result = query.executeQuery()) {
                    if (!result.next()) {
                        this.recentReads.remove(key);
                        return null;
                    }
                    long revision = result.getLong(1);
                    byte[] encoded = result.getBytes(2);
                    tile = this.recentReads.get(key);
                    // Another connection may delete and recreate revision 1 at the same key.
                    if (tile == null || tile.revision != revision || !Arrays.equals(tile.encoded, encoded)) {
                        tile = new StoredTile(revision, encoded);
                        if (this.recentReads.size() >= 8 && !this.recentReads.containsKey(key)) {
                            this.recentReads.remove(this.recentReads.keySet().iterator().next());
                        }
                        this.recentReads.put(key, tile);
                    }
                }
            } catch (SQLException ex) {
                throw storageFailure(ex);
            }
        }
        try {
            return new Revision(tile.revision, tile.decodeOnce(key, this.decoders));
        } catch (IOException ex) {
            throw storageFailure(ex);
        }
    }

    @Override
    public int loadSection(WorldSection into) {
        var stored = this.readCached(into.key);
        if (stored == null) return 1;
        stored.section().copyInto(into);
        return 0;
    }

    @Override
    public void saveSection(WorldSection section) {
        this.write(null, List.of(LodSectionSnapshot.capture(section)), () -> true, null);
    }

    public void commitColumn(long column, Collection<LodSectionSnapshot> sections) {
        this.commitColumns(new long[]{column}, sections, () -> true);
    }

    /** Makes column coverage visible only with its LOD sections, after rechecking edits under the write lock. */
    public boolean commitColumns(long[] columns, Collection<LodSectionSnapshot> sections, BooleanSupplier stillCurrent) {
        return this.write(columns, sections, stillCurrent, null);
    }

    public boolean commitPremeshedColumns(long[] columns, List<LodSectionSnapshot> sections, BooleanSupplier stillCurrent,
                                           ThreadPoolExecutor compression) {
        return this.write(columns, sections, stillCurrent, compression);
    }

    private boolean write(long[] columns, Collection<LodSectionSnapshot> sections, BooleanSupplier stillCurrent,
                          ThreadPoolExecutor compression) {
        if (!stillCurrent.getAsBoolean()) return false;
        var ordered = List.copyOf(sections);
        byte[][] data = new byte[ordered.size()][];
        if (data.length != 0) {
            int lanes = compression == null ? 1 : Math.min(data.length, compression.getCorePoolSize());
            if (lanes == 1) {
                encodeLane(ordered, data, 0, 1);
            } else {
                var tasks = new CompletableFuture<?>[lanes];
                for (int lane = 0; lane < lanes; lane++) {
                    int start = lane;
                    tasks[lane] = CompletableFuture.runAsync(() -> encodeLane(ordered, data, start, lanes), compression);
                }
                CompletableFuture.allOf(tasks).join();
            }
        }
        try {
            synchronized (this) {
                if (!stillCurrent.getAsBoolean()) return false;
                this.writeTransaction(columns, ordered, data, null);
                return true;
            }
        } catch (SQLException ex) {
            throw storageFailure(ex);
        }
    }

    private static void encodeLane(List<LodSectionSnapshot> sections, byte[][] data, int start, int stride) {
        try (var encoder = new SectionEncoder()) {
            for (int index = start; index < data.length; index += stride) data[index] = encoder.encode(sections.get(index));
        } catch (IOException ex) {
            throw storageFailure(ex);
        }
    }

    private synchronized void writeTransaction(long[] columns, Collection<LodSectionSnapshot> sections, byte[][] data,
            RemoteTile remote) throws SQLException {
        this.db.setAutoCommit(false);
        try {
            try (var update = this.db.prepareStatement("""
                    INSERT INTO section_v1(id, level, revision, data) VALUES(?, ?, 1, ?)
                    ON CONFLICT(id) DO UPDATE SET revision=revision+1, data=excluded.data
                    WHERE CASE
                        WHEN section_v1.data=excluded.data THEN 0
                        WHEN substr(section_v1.data,-4)<>substr(excluded.data,-4) THEN 1
                        ELSE NOT voxy_same_section(section_v1.data, excluded.data)
                    END
                    """)) {
                int index = 0;
                for (var section : sections) {
                    update.setLong(1, section.key());
                    update.setInt(2, WorldEngine.getLevel(section.key()));
                    update.setBytes(3, data[index++]);
                    update.addBatch();
                }
                update.executeBatch();
            }
            if (columns != null) {
                try (var done = this.db.prepareStatement("INSERT OR IGNORE INTO completed_columns(id) VALUES(?)")) {
                    for (long column : columns) {
                        done.setLong(1, column);
                        done.addBatch();
                    }
                    done.executeBatch();
                }
            }
            if (remote != null) {
                try (var put = this.db.prepareStatement("INSERT OR REPLACE INTO remote_versions VALUES(?, ?, ?, ?, ?)")) {
                    put.setLong(1, sections.iterator().next().key());
                    put.setString(2, remote.session().toString());
                    put.setLong(3, remote.version().revision());
                    put.setLong(4, remote.version().content());
                    put.setByte(5, remote.children());
                    put.executeUpdate();
                }
            }
            this.db.commit();
        } catch (SQLException | RuntimeException ex) {
            try {
                this.db.rollback();
            } catch (SQLException rollbackFailure) {
                ex.addSuppressed(rollbackFailure);
            }
            throw ex;
        } finally {
            this.db.setAutoCommit(true);
        }
    }

    @Override
    public synchronized void putIdMapping(int id, ByteBuffer data) {
        byte[] bytes = new byte[data.remaining()];
        data.duplicate().get(bytes);
        try (var update = this.db.prepareStatement("INSERT OR REPLACE INTO mappings(id, data) VALUES(?, ?)")) {
            update.setInt(1, id);
            update.setBytes(2, bytes);
            update.executeUpdate();
        } catch (SQLException ex) {
            throw storageFailure(ex);
        }
    }

    @Override
    public synchronized Int2ObjectOpenHashMap<byte[]> getIdMappingsData() {
        var mappings = new Int2ObjectOpenHashMap<byte[]>();
        try (var query = this.db.createStatement(); var result = query.executeQuery("SELECT id, data FROM mappings")) {
            while (result.next()) mappings.put(result.getInt(1), result.getBytes(2));
            return mappings;
        } catch (SQLException ex) {
            throw storageFailure(ex);
        }
    }

    @Override
    public synchronized void iteratePositions(int level, LongConsumer consumer) {
        try (var query = this.db.prepareStatement("SELECT id FROM section_v1 WHERE level=?")) {
            query.setInt(1, level);
            try (var result = query.executeQuery()) {
                while (result.next()) consumer.accept(result.getLong(1));
            }
        } catch (SQLException ex) {
            throw storageFailure(ex);
        }
    }

    @Override
    public void flush() {
        // SQLite synchronizes the WAL when a transaction commits.
    }

    @Override
    public synchronized void close() {
        try {
            this.recentReads.clear();
            this.decoders.close();
            this.db.close();
        } catch (SQLException ex) {
            throw storageFailure(ex);
        }
    }

    private static byte[] encode(LodSectionSnapshot section) throws IOException {
        try (var encoder = new SectionEncoder()) {
            return encoder.encode(section);
        }
    }

    private static final class SectionEncoder implements AutoCloseable {
        private final ByteBuffer words = ByteBuffer.allocate(SECTION_IO_BUFFER_SIZE);
        private final ByteArrayOutputStream encoded = new ByteArrayOutputStream();
        private final Deflater deflater = new Deflater(5);

        byte[] encode(LodSectionSnapshot section) throws IOException {
            encoded.reset();
            deflater.reset();
            words.clear();
            try (var output = new DeflaterOutputStream(encoded, deflater)) {
                var coverage = section.coverage();
                words.put(section.children()).put((byte) coverage.mode());
                for (int i = 0; i < coverage.serializedWordCount(); i++) {
                    if (words.remaining() < Long.BYTES) flushWords(output);
                    words.putLong(coverage.word(i));
                }

                long[] voxels = section.voxels();
                for (int offset = 0; offset < voxels.length; ) {
                    if (words.remaining() < Long.BYTES) flushWords(output);
                    int count = Math.min(voxels.length - offset, words.remaining() / Long.BYTES);
                    words.asLongBuffer().put(voxels, offset, count);
                    words.position(words.position() + count * Long.BYTES);
                    offset += count;
                }
                flushWords(output);
            }
            return encoded.toByteArray();
        }

        private void flushWords(DeflaterOutputStream output) throws IOException {
            // Keep the existing binary section layout and zlib stream framing.
            output.write(words.array(), 0, words.position());
            words.clear();
        }

        @Override
        public void close() {
            deflater.end();
        }
    }

    /** The Adler-32 trailer can rule out equality. An identical trailer still requires an exact check. */
    private static boolean sameSectionContent(byte[] previous, byte[] next) {
        try (var before = new InflaterInputStream(new ByteArrayInputStream(previous));
             var after = new InflaterInputStream(new ByteArrayInputStream(next))) {
            byte[] a = new byte[SECTION_IO_BUFFER_SIZE];
            byte[] b = new byte[SECTION_IO_BUFFER_SIZE];
            while (true) {
                int count = before.readNBytes(a, 0, a.length);
                if (count != after.readNBytes(b, 0, b.length) || !Arrays.equals(a, 0, count, b, 0, count)) return false;
                if (count == 0) return true;
            }
        } catch (IOException corruptSection) {
            // A valid replacement can repair a row that can no longer be decoded.
            return false;
        }
    }

    private static final class DecoderPool {
        // Retain at most 256 KiB per storage. Concurrent readers can always borrow more.
        private static final int MAX_IDLE = 8;
        private final ArrayDeque<DecoderScratch> idle = new ArrayDeque<>();
        private boolean closed;

        synchronized DecoderScratch borrow() {
            DecoderScratch scratch = idle.pollLast();
            return scratch == null ? new DecoderScratch() : scratch;
        }

        synchronized void release(DecoderScratch scratch) {
            if (!closed && idle.size() < MAX_IDLE) idle.addLast(scratch);
        }

        synchronized void close() {
            closed = true;
            idle.clear();
        }
    }

    private static final class DecoderScratch {
        final byte[] encoded = new byte[SECTION_IO_BUFFER_SIZE];
        final LongBuffer wordsView = ByteBuffer.wrap(encoded).asLongBuffer();
    }

    private static LodSectionSnapshot decode(long key, byte[] data, DecoderScratch scratch) throws IOException {
        try (var input = new DataInputStream(new InflaterInputStream(new ByteArrayInputStream(data)))) {
            int level = WorldEngine.getLevel(key);
            byte children = input.readByte();
            SurfaceDataCoverage coverage = switch (input.readUnsignedByte()) {
                case 0 -> SurfaceDataCoverage.legacy(level);
                case 1 -> SurfaceDataCoverage.raw(level);
                case 2 -> {
                    long[] words = new long[((1 << (3 * (level + 1))) + 63) / 64];
                    readLongs(input, scratch, words);
                    yield SurfaceDataCoverage.fromWords(level, words);
                }
                default -> throw new IOException("Unknown server section coverage mode");
            };
            long[] voxels = new long[WorldSection.SECTION_VOLUME];
            readLongs(input, scratch, voxels);
            if (input.read() != -1) throw new IOException("Unexpected data after stored Voxy section");
            return new LodSectionSnapshot(key, children, coverage, voxels);
        }
    }

    private static void readLongs(DataInputStream input, DecoderScratch scratch, long[] target)
            throws IOException {
        for (int offset = 0; offset < target.length; ) {
            int count = Math.min(scratch.wordsView.capacity(), target.length - offset);
            input.readFully(scratch.encoded, 0, count * Long.BYTES);
            scratch.wordsView.get(0, target, offset, count);
            offset += count;
        }
    }

    private static IllegalStateException storageFailure(Exception ex) {
        return new IllegalStateException("Voxy server section storage failed", ex);
    }
}
