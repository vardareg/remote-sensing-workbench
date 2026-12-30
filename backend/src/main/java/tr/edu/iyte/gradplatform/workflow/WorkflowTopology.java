package tr.edu.iyte.gradplatform.workflow;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import tr.edu.iyte.gradplatform.workflow.WorkflowValidator.Issue;

import static tr.edu.iyte.gradplatform.workflow.WorkflowValidator.segment;

/** Per-inspection adjacency. Only the validator adds resolved edges, in definition order. */
public final class WorkflowTopology {
    private final PipelineDefinition definition;
    private final Map<String, PipelineStage> byId = new HashMap<>();
    private final Map<String, List<PipelineEdge>> outgoing = new HashMap<>();
    private final Map<String, List<PipelineEdge>> incoming = new HashMap<>();
    private final Map<String, List<Integer>> inputPositions = new HashMap<>();
    private final List<Issue> selfCycles = new ArrayList<>();

    WorkflowTopology(PipelineDefinition definition) {
        this.definition = definition;
        for (var stage : definition.stages()) byId.put(stage.id(), stage);
        for (int i = 0; i < definition.inputs().size(); i++) {
            var stage = definition.inputs().get(i).target().stageId();
            inputPositions.computeIfAbsent(stage, key -> new ArrayList<>()).add(i);
        }
    }

    void connect(PipelineEdge edge) {
        var from = edge.source().stageId();
        var to = edge.target().stageId();
        if (from.equals(to)) {
            selfCycles.add(new Issue("SELF_CYCLE", "edges/" + segment(edge.id()), "A stage cannot depend on itself"));
            return;
        }
        outgoing.computeIfAbsent(from, key -> new ArrayList<>()).add(edge);
        incoming.computeIfAbsent(to, key -> new ArrayList<>()).add(edge);
    }

    public List<PipelineStage> stages() { return definition.stages(); }
    public List<PipelineInput> inputs() { return definition.inputs(); }
    public PipelineStage stage(String id) { return byId.get(id); }
    public List<PipelineEdge> outgoing(String id) { return outgoing.getOrDefault(id, List.of()); }

    /** A validated port has at most one upstream stage. An external or omitted input has none. */
    public PipelineStage producer(PortReference target) {
        for (var edge : incoming.getOrDefault(target.stageId(), List.of())) {
            if (edge.target().equals(target)) return stage(edge.source().stageId());
        }
        return null;
    }

    /** Preserve the external input declaration order, even when two paths meet in reverse order. */
    public List<PipelineInput> upstreamInputs(String stage) {
        var pending = new ArrayDeque<String>();
        var visited = new HashSet<String>();
        var positions = new BitSet();
        pending.add(stage);
        while (!pending.isEmpty()) {
            var next = pending.remove();
            if (!visited.add(next)) continue;
            for (var position : inputPositions.getOrDefault(next, List.of())) positions.set(position);
            for (var edge : incoming.getOrDefault(next, List.of())) pending.add(edge.source().stageId());
        }
        var selected = new ArrayList<PipelineInput>();
        for (int i = positions.nextSetBit(0); i >= 0; i = positions.nextSetBit(i + 1)) {
            selected.add(inputs().get(i));
        }
        return selected;
    }

    void check(Set<String> stages, Set<String> starts, Set<String> ends, List<Issue> issues) {
        // Defer self-edge errors until after the ordinary port and binding diagnostics.
        issues.addAll(selfCycles);
        outgoing.replaceAll((id, edges) -> List.copyOf(edges));
        checkCycles(stages, outgoing, issues);

        var reachable = visit(starts, outgoing, PipelineEdge::target);
        var contributing = visit(ends, incoming, PipelineEdge::source);
        for (var stage : stages) {
            if (!starts.isEmpty() && !reachable.contains(stage)) {
                issues.add(new Issue("UNREACHABLE_STAGE", "stages/" + segment(stage), "No path from a pipeline input"));
            }
            if (!ends.isEmpty() && !contributing.contains(stage)) {
                issues.add(new Issue("UNUSED_STAGE", "stages/" + segment(stage), "No path to a declared result"));
            }
        }
    }

    private static Set<String> visit(Set<String> roots, Map<String, List<PipelineEdge>> adjacency,
                                     Function<PipelineEdge, PortReference> next) {
        var seen = new HashSet<>(roots);
        var queue = new ArrayDeque<>(seen);
        while (!queue.isEmpty()) {
            for (var edge : adjacency.getOrDefault(queue.remove(), List.of())) {
                var neighbor = next.apply(edge).stageId();
                if (seen.add(neighbor)) {
                    queue.add(neighbor);
                }
            }
        }
        return seen;
    }

    private record Frame(String stage, Iterator<PipelineEdge> edges) {}

    // Iterative DFS keeps long user-defined chains off the call stack. Only a
    // back edge to the current path closes a cycle, so a shared join is safe.
    private static void checkCycles(Set<String> stages, Map<String, List<PipelineEdge>> outgoing, List<Issue> issues) {
        var seen = new HashSet<String>();
        var active = new HashSet<String>();
        var stack = new ArrayDeque<Frame>();
        for (var root : stages) {
            if (!seen.add(root)) {
                continue;
            }
            active.add(root);
            stack.push(new Frame(root, outgoing.getOrDefault(root, List.of()).iterator()));
            while (!stack.isEmpty()) {
                var frame = stack.peek();
                if (!frame.edges().hasNext()) {
                    active.remove(stack.pop().stage());
                    continue;
                }
                var edge = frame.edges().next();
                var next = edge.target().stageId();
                if (active.contains(next)) {
                    issues.add(new Issue("CYCLE", "edges/" + segment(edge.id()), "Dependency cycle through " + next));
                } else if (seen.add(next)) {
                    active.add(next);
                    stack.push(new Frame(next, outgoing.getOrDefault(next, List.of()).iterator()));
                }
            }
        }
    }
}
