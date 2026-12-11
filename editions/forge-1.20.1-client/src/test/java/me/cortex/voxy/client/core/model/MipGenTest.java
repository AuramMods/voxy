package me.cortex.voxy.client.core.model;

import me.cortex.voxy.common.util.MemoryBuffer;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;

import java.util.Arrays;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static me.cortex.voxy.client.core.model.ModelFactory.MODEL_TEXTURE_SIZE;
import static org.junit.jupiter.api.Assertions.assertEquals;

class MipGenTest {
    @Test
    void concurrentBakersKeepTheirTransparentTexturePaddingIndependent() throws Exception {
        var workers = Executors.newFixedThreadPool(2);
        var ready = new CyclicBarrier(2);
        try {
            var first = workers.submit(() -> {
                bakeTextures(ready, 0, 0x000000B4);
                return null;
            });
            var second = workers.submit(() -> {
                bakeTextures(ready, MODEL_TEXTURE_SIZE * MODEL_TEXTURE_SIZE - 1, 0x00C40000);
                return null;
            });
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        } finally {
            workers.shutdownNow();
        }
    }

    private static void bakeTextures(CyclicBarrier ready, int opaquePixel, int rgb) throws Exception {
        int size = MODEL_TEXTURE_SIZE;
        int[] colours = new int[size * size];
        colours[opaquePixel] = 0xFF000000 | rgb;
        var face = new ColourDepthTextureData(colours, new int[colours.length], size, size);
        var faces = new ColourDepthTextureData[6];
        Arrays.fill(faces, face);

        long atlasBytes = 0;
        for (int levelSize = size; levelSize != 0; levelSize >>= 1) {
            atlasBytes += 6L * levelSize * levelSize * Integer.BYTES;
        }
        var atlas = new MemoryBuffer(atlasBytes);
        var generator = new MipGen();
        try {
            for (int bake = 0; bake < 64; bake++) {
                ready.await(5, TimeUnit.SECONDS);
                generator.putTextures(false, faces, atlas);

                int atlasWidth = size * 3;
                int atlasHeight = size * 2;
                for (int y = 0; y < atlasHeight; y++) {
                    for (int x = 0; x < atlasWidth; x++) {
                        int facePixel = x % size + y % size * size;
                        int expected = facePixel == opaquePixel ? 0xFE000000 | rgb : rgb;
                        assertEquals(expected, MemoryUtil.memGetInt(atlas.address + (x + y * atlasWidth) * 4L));
                    }
                }
            }
        } finally {
            atlas.free();
        }
    }
}
