package me.cortex.voxy.client.core.rendering.building;

import it.unimi.dsi.fastutil.longs.LongSet;
import me.cortex.voxy.client.core.rendering.LodStageScheduler;
import me.cortex.voxy.common.world.WorldEngine;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.function.ToLongFunction;

final class DirectMeshQueues<Task> {
    private static final int BACKGROUND = WorldEngine.MAX_LOD_LAYER + 1;
    private final List<PriorityQueue<Task>> queues = new ArrayList<>(BACKGROUND + 1);
    private final ToLongFunction<Task> position;
    private LongSet visible = LongSet.of();
    private int admittedDetail;
    private boolean lookahead;
    private int primaryStarts;

    DirectMeshQueues(Comparator<Task> priority, ToLongFunction<Task> position) {
        this.position = position;
        for (int index = 0; index <= BACKGROUND; index++) this.queues.add(new PriorityQueue<>(64, priority));
    }

    List<PriorityQueue<Task>> queues() {
        return this.queues;
    }

    void setView(LongSet visible) {
        this.visible = visible;
        for (var queue : this.queues) {
            var tasks = queue.iterator();
            while (tasks.hasNext()) {
                var task = tasks.next();
                var destination = this.queueFor(task);
                if (destination == queue) continue;
                tasks.remove();
                destination.add(task);
            }
        }
    }

    private PriorityQueue<Task> queueFor(Task task) {
        long key = this.position.applyAsLong(task);
        return this.queues.get(this.visible.contains(key) ? WorldEngine.getLevel(key) : BACKGROUND);
    }

    void add(Task task) {
        this.queueFor(task).add(task);
    }

    boolean admit(int detail, boolean lookahead) {
        if (this.admittedDetail == detail && this.lookahead == lookahead) return false;
        if (this.admittedDetail != detail) this.primaryStarts = 0;
        this.admittedDetail = detail;
        this.lookahead = lookahead;
        return true;
    }

    int schedulable() {
        int count = this.queues.get(BACKGROUND).size();
        int limit = this.admittedDetail + (this.lookahead ? 1 : 0);
        for (int detail = 0; detail <= limit; detail++) count += this.queues.get(detail).size();
        return count;
    }

    Task poll() {
        int detail = 0;
        while (detail <= this.admittedDetail && this.queues.get(detail).isEmpty()) detail++;
        if (this.lookahead && (detail > this.admittedDetail || this.primaryStarts >= LodStageScheduler.PRIMARY_BURST)) {
            var preview = this.queues.get(this.admittedDetail + 1).poll();
            if (preview != null) {
                this.primaryStarts = 0;
                return preview;
            }
        }
        if (detail > this.admittedDetail) return this.queues.get(BACKGROUND).poll();
        if (this.primaryStarts < LodStageScheduler.PRIMARY_BURST) this.primaryStarts++;
        return this.queues.get(detail).remove();
    }
}
