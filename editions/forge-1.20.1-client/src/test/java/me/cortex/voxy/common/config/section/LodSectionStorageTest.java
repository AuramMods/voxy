package me.cortex.voxy.common.config.section;

import me.cortex.voxy.common.world.LodSectionSnapshot;
import me.cortex.voxy.common.world.SurfaceDataCoverage;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.List;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

import static org.junit.jupiter.api.Assertions.*;

class LodSectionStorageTest {
    @Test
    void keepsTheRevisionForOldEncodingsAndDetectsAnAdlerCollision(@TempDir Path temp) throws Exception {
        Path path = temp.resolve("lod.sqlite");
        long key = WorldEngine.getWorldSectionId(0, -14, 2, 8);
        long column = -56;
        long[] voxels = new long[WorldSection.SECTION_VOLUME];
        voxels[0] = 0x20406080a0b0c0d0L;
        var coverage = SurfaceDataCoverage.raw(0);
        var initial = new LodSectionSnapshot(key, (byte) 0, coverage, voxels);
        byte[] legacy;

        try (var storage = new LodSectionStorage(path)) {
            storage.commitColumn(column, List.of(initial));
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + path);
                 var query = db.prepareStatement("SELECT data FROM section_v1 WHERE id=?")) {
                query.setLong(1, key);
                byte[] current;
                try (var result = query.executeQuery()) {
                    assertTrue(result.next());
                    current = result.getBytes(1);
                }

                var bytes = new ByteArrayOutputStream();
                try (var input = new InflaterInputStream(new ByteArrayInputStream(current));
                     var output = new DeflaterOutputStream(bytes)) {
                    input.transferTo(output);
                }
                legacy = bytes.toByteArray();
                assertFalse(Arrays.equals(current, legacy));
                try (var update = db.prepareStatement("UPDATE section_v1 SET data=? WHERE id=?")) {
                    update.setBytes(1, legacy);
                    update.setLong(2, key);
                    assertEquals(1, update.executeUpdate());
                }
            }

            storage.commitColumn(column, List.of(initial));
            assertEquals(1, storage.revision(key));
            assertTrue(storage.hasColumn(column));

            // Changing three consecutive bytes by +1, -2, +1 preserves both Adler-32 sums.
            long[] colliding = voxels.clone();
            colliding[0] = 0x213e6180a0b0c0d0L;
            var changed = new LodSectionSnapshot(key, (byte) 0, coverage, colliding);
            storage.commitColumn(column, List.of(changed));
            assertEquals(2, storage.revision(key));
            storage.commitColumn(column, List.of(changed));
            assertEquals(2, storage.revision(key));
        }

        try (var storage = LodSectionStorage.openReadOnly(path);
             var db = DriverManager.getConnection("jdbc:sqlite:" + path);
             var query = db.prepareStatement("SELECT data FROM section_v1 WHERE id=?")) {
            assertTrue(storage.hasColumn(column));
            assertEquals(2, storage.revision(key));
            query.setLong(1, key);
            try (var result = query.executeQuery()) {
                assertTrue(result.next());
                byte[] changed = result.getBytes(1);
                assertArrayEquals(Arrays.copyOfRange(legacy, legacy.length - 4, legacy.length),
                        Arrays.copyOfRange(changed, changed.length - 4, changed.length));
            }
        }
    }
}
