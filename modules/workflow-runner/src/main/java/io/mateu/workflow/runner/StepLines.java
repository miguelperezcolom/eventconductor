package io.mateu.workflow.runner;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;

import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Where each step of a definition file is written: the line of its {@code id} and the lines its item spans in
 * {@code steps}. A breakpoint on any line of a step's item is a breakpoint on that step; a stack frame of a step
 * points at its {@code id} line. YAML or JSON (JSON is YAML): the composed node tree keeps every node's position.
 * Lines are 1-based.
 */
final class StepLines {

    /** One step's place in the file. */
    record Place(String stepId, int idLine, int firstLine, int lastLine) {
        boolean contains(int line) {
            return line >= firstLine && line <= lastLine;
        }
    }

    private final Path file;
    private final List<Place> places;

    private StepLines(Path file, List<Place> places) {
        this.file = file;
        this.places = places;
    }

    static StepLines of(Path file) {
        try {
            return parse(file, Files.readString(file));
        } catch (IOException | RuntimeException unreadable) {
            return new StepLines(file, List.of());
        }
    }

    static StepLines parse(Path file, String text) {
        var places = new ArrayList<Place>();
        Node root = new Yaml(new LoaderOptions()).compose(new StringReader(text));
        if (root instanceof MappingNode mapping) {
            for (var entry : mapping.getValue()) {
                if (entry.getKeyNode() instanceof ScalarNode key && "steps".equals(key.getValue())
                        && entry.getValueNode() instanceof SequenceNode steps) {
                    for (var item : steps.getValue()) {
                        place(item).ifPresent(places::add);
                    }
                }
            }
        }
        return new StepLines(file, List.copyOf(places));
    }

    private static Optional<Place> place(Node item) {
        if (!(item instanceof MappingNode step)) {
            return Optional.empty();
        }
        for (var entry : step.getValue()) {
            if (entry.getKeyNode() instanceof ScalarNode key && "id".equals(key.getValue())
                    && entry.getValueNode() instanceof ScalarNode id) {
                var first = item.getStartMark().getLine() + 1;
                // The end mark of a block item is the start of what follows it: its last line is the one before,
                // unless it ends on its own line (a flow mapping, the last item of the file).
                var end = item.getEndMark();
                // A flow mapping ({ … }) ends right after its brace, on its own last line. A block mapping ends where
                // what follows it begins — the next item, the end of the file: its last line is the one before.
                var flow = step.getFlowStyle() == org.yaml.snakeyaml.DumperOptions.FlowStyle.FLOW;
                var last = !flow && end.getLine() > item.getStartMark().getLine() ? end.getLine() : end.getLine() + 1;
                return Optional.of(new Place(id.getValue(), key.getStartMark().getLine() + 1, first, Math.max(first, last)));
            }
        }
        return Optional.empty();
    }

    Path file() {
        return file;
    }

    List<Place> places() {
        return places;
    }

    /** The step written on {@code line}, if any. */
    Optional<Place> at(int line) {
        return places.stream().filter(place -> place.contains(line)).findFirst();
    }

    /** The line of {@code stepId}'s {@code id}, or 0. */
    int lineOf(String stepId) {
        return places.stream().filter(place -> place.stepId().equals(stepId)).mapToInt(Place::idLine).findFirst().orElse(0);
    }

    Map<String, Integer> idLines() {
        var lines = new LinkedHashMap<String, Integer>();
        places.forEach(place -> lines.put(place.stepId(), place.idLine()));
        return lines;
    }
}
