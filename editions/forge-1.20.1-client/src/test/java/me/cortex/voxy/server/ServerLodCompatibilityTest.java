package me.cortex.voxy.server;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;

import java.io.IOException;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ServerLodCompatibilityTest {
    @Test
    void serverTickInvokesTheGenerationBudgetHookWrappedByAuramCore() throws IOException {
        var service = new ClassNode();
        try (var bytecode = ServerLodService.class.getResourceAsStream("ServerLodService.class")) {
            new ClassReader(bytecode).accept(service, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        }
        var serverTick = service.methods.stream()
                .filter(method -> method.name.equals("onTick")
                        && method.desc.equals("(Lnet/minecraftforge/event/TickEvent$ServerTickEvent;)V"))
                .findFirst().orElseThrow();
        var matchingCalls = Arrays.stream(serverTick.instructions.toArray())
                .filter(MethodInsnNode.class::isInstance).map(MethodInsnNode.class::cast)
                .filter(call -> call.owner.equals("me/cortex/voxy/server/ServerLodGenerator")
                        && call.name.equals("tick") && call.desc.equals("(ZI)V"))
                .count();
        assertEquals(1L, matchingCalls);
    }
}
