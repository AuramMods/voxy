package me.cortex.voxy.server;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BackgroundViewTest {
    @Test
    void backgroundDoesNotReplacePortalsOrDuplicateTheirCenters() {
        var home = new ResourceLocation("test:home");
        var other = new ResourceLocation("test:other");
        var a = new ChunkPos(-3, 5);
        var b = new ChunkPos(9, 2);
        var portals = Map.of(home, List.of(a, b), other, List.of(a));
        var result = ServerLodStreams.combine(portals, new ServerLodStreams.Background(home, b));
        assertEquals(List.of(b, a), result.get(home));
        assertEquals(List.of(a), result.get(other));
        assertEquals(List.of(a, b), ServerLodStreams.combine(portals, null).get(home));
    }

    @Test
    void backgroundSharesTheExistingWorldLimitAndReleasesItsSlotOnExit() {
        var portals = new LinkedHashMap<ResourceLocation, List<ChunkPos>>();
        for (int i = 0; i < 8; i++) portals.put(new ResourceLocation("test:w" + i), List.of(new ChunkPos(i, 0)));
        var background = new ServerLodStreams.Background(new ResourceLocation("test:outside"), new ChunkPos(0, 0));
        var views = ServerLodStreams.combine(portals, background);
        assertEquals(8, views.size());
        assertTrue(views.containsKey(background.dimension()));
        assertSame(portals, ServerLodStreams.combine(portals, null));
    }
}
