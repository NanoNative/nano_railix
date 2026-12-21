package dev.nanonative.railix.creator;

import dev.nanonative.railix.core.project.Diagnostic;
import dev.nanonative.railix.core.step.StepCatalog;
import dev.nanonative.railix.core.step.StepDefinition;
import dev.nanonative.railix.core.value.RailixValue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Complete editor changes over materialized Steps. Reuse is an editing relationship only. */
final class CreatorChanges {
    private CreatorChanges() { }

    record Edit(RailixValue.ObjectValue project, RailixValue.ObjectValue creator, String selection) {
        /** The compiler stops at the first invalid pair. Show it where the shared program was edited. */
        List<Diagnostic> atSelection(final List<Diagnostic> issues) {
            if (selection.isEmpty() || issues.stream().noneMatch(issue -> issue.code().equals("PROJECT_NESTED_INPUT_INCOMPATIBLE")))
                return issues;
            for (final var value : array(creator, "reuse")) {
                final var family = object(value);
                final String input = text(family, "input");
                if (input.isEmpty()) continue;
                final Set<String> ids = new LinkedHashSet<>();
                array(family, "uses").forEach(item -> ids.addAll(memberIds(object(item))));
                if (!ids.contains(selection)) continue;
                final var nodes = array(project, "nodes");
                final Map<String, String> paths = new LinkedHashMap<>();
                for (int i = 0; i < nodes.size(); i++) {
                    final String id = text(object(nodes.get(i)), "id");
                    if (ids.contains(id)) paths.put(id, "nodes[" + i + "].inputs." + input + "[");
                }
                return issues.stream().map(issue -> {
                    if (!issue.code().equals("PROJECT_NESTED_INPUT_INCOMPATIBLE")) return issue;
                    for (final String prefix : paths.values()) {
                        if (!issue.path().startsWith(prefix)) continue;
                        final String suffix = issue.path().substring(prefix.length());
                        // The first input depends on this placement's own source.
                        if (suffix.matches("[1-9][0-9]*]\\.use"))
                            return Diagnostic.atPath(issue.code(), issue.message(), paths.get(selection) + suffix);
                    }
                    return issue;
                }).toList();
            }
            return issues;
        }
    }
    record Delta(RailixValue.ObjectValue changes, Map<String, Map<String, Integer>> positions) { }

    static Delta delta(final RailixValue.ObjectValue before, final RailixValue.ObjectValue after) {
        final Map<String, Map<String, Integer>> positions = new LinkedHashMap<>();
        for (final String field : List.of("nodes", "links", "groups")) {
            final Set<String> old = new LinkedHashSet<>();
            array(before, field).forEach(value -> old.add(entryId(object(value), field)));
            final Map<String, Integer> restored = new LinkedHashMap<>();
            final List<RailixValue> target = array(after, field);
            for (int index = 0; index < target.size(); index++) {
                final String id = entryId(object(target.get(index)), field);
                if (!old.contains(id)) restored.put(id, index);
            }
            if (!restored.isEmpty()) positions.put(field, restored);
        }
        return new Delta(diff(before, after), positions);
    }

    static RailixValue.ObjectValue restore(final RailixValue.ObjectValue document, final Delta delta, final boolean project) {
        var result = CreatorEditor.apply(document, delta.changes(), project);
        for (final var field : delta.positions().entrySet()) {
            final List<RailixValue> values = new ArrayList<>(array(result, field.getKey()));
            final Map<String, RailixValue> restored = new LinkedHashMap<>();
            values.removeIf(value -> {
                final String id = entryId(object(value), field.getKey());
                if (!field.getValue().containsKey(id)) return false;
                restored.put(id, value);
                return true;
            });
            field.getValue().entrySet().stream().sorted(Map.Entry.comparingByValue()).forEach(entry -> {
                if (restored.containsKey(entry.getKey())) values.add(Math.min(entry.getValue(), values.size()), restored.get(entry.getKey()));
            });
            result = with(result, field.getKey(), RailixValue.array(values));
        }
        return result;
    }

    private static String entryId(final RailixValue.ObjectValue value, final String field) {
        return field.equals("links") ? text(value, "from") + ">" + text(value, "to") : text(value, "id");
    }

    static Edit apply(final RailixValue.ObjectValue project, final RailixValue.ObjectValue creator,
                      final RailixValue.ObjectValue command, final StepCatalog catalog) {
        final String kind = text(command, "kind");
        for (final var field : command.values().entrySet()) {
            if (!Set.of("kind", "project", "creator", "node", "group", "from", "to", "id", "nodes", "start", "end", "name", "entry", "exit").contains(field.getKey())
                    && !(kind.equals("process") && field.getKey().equals("input")))
                throw new IllegalArgumentException("Unknown editor field: " + field.getKey() + ".");
            if (Set.of("project", "creator").contains(field.getKey())) {
                if (!(field.getValue() instanceof RailixValue.ObjectValue)) throw new IllegalArgumentException(field.getKey() + " must be an object.");
            } else if (field.getKey().equals("nodes")) {
                if (!(field.getValue() instanceof RailixValue.ArrayValue values)
                        || values.values().stream().anyMatch(value -> !(value instanceof RailixValue.StringValue)))
                    throw new IllegalArgumentException("nodes must contain Step IDs.");
            } else if (!(field.getValue() instanceof RailixValue.StringValue)) throw new IllegalArgumentException(field.getKey() + " must be text.");
        }
        if (kind.equals("patch")) {
            if (object(command, "creator").values().containsKey("reuse"))
                throw new IllegalArgumentException("Use Copy, Reuse or Detach to change editing relationships.");
            final var updated = CreatorEditor.apply(project, object(command, "project"), true);
            final var metadata = CreatorEditor.apply(creator, object(command, "creator"), false);
            final Edit structure = propagateStructure(project, updated, metadata);
            final var retained = prune(structure.creator(), structure.project());
            final var propagated = propagate(project, structure.project(), retained, catalog, command);
            final Set<String> known = new LinkedHashSet<>(keyed(array(project, "nodes"), "id").keySet());
            known.addAll(keyed(array(propagated.project(), "nodes"), "id").keySet());
            for (final String id : object(structure.creator(), "steps").values().keySet()) {
                if (!known.contains(id)) throw new IllegalArgumentException("Creator presentation references an unknown Step: " + id + ".");
            }
            return propagated;
        }
        final Map<String, RailixValue> nodes = keyed(array(project, "nodes"), "id");
        final Map<String, RailixValue> links = keyed(array(project, "links"), "from");
        final Map<String, RailixValue> groups = keyed(array(creator, "groups"), "id");
        final Map<String, RailixValue> styles = new LinkedHashMap<>(object(creator, "steps").values());
        final List<RailixValue> reuse = new ArrayList<>(array(creator, "reuse"));
        final String node = text(command, "node");
        final String group = text(command, "group");
        final String from = text(command, "from");
        final String id = text(command, "id");
        String selection = node;
        switch (kind) {
            case "delete" -> {
                ordinary(nodes, node, catalog);
                final var definition = catalog.find(text(object(nodes.get(node)), "use")).orElseThrow();
                final String primary = node + "." + definition.primaryOutcome();
                final String next = text(object(links.get(primary)), "to");
                if (outgoing(links, node).stream().map(CreatorChanges::object)
                        .anyMatch(edge -> !text(edge, "from").equals(primary) && !text(edge, "to").equals("end")))
                    throw new IllegalArgumentException("Reconnect the other outputs before deleting this Step.");
                for (final var edge : new ArrayList<>(links.entrySet())) {
                    if (owner(text(object(edge.getValue()), "from")).equals(node)) links.remove(edge.getKey());
                    else if (text(object(edge.getValue()), "to").equals(node)) {
                        links.put(edge.getKey(), link(text(object(edge.getValue()), "from"), next));
                        selection = owner(text(object(edge.getValue()), "from"));
                    }
                }
                nodes.remove(node); styles.remove(node);
            }
            case "connect" -> {
                if (!links.containsKey(from)) throw new IllegalArgumentException("Choose an existing output.");
                links.put(from, link(from, required(command, "to")));
            }
            case "group" -> {
                if (id.isEmpty() || groups.containsKey(id)) throw new IllegalArgumentException("A new group needs an unused ID.");
                final Set<String> members = new LinkedHashSet<>();
                for (final RailixValue value : array(command, "nodes")) members.add(((RailixValue.StringValue) value).value());
                if (!text(command, "start").isEmpty()) {
                    final Set<String> after = reachable(text(command, "start"), links, false);
                    after.retainAll(reachable(required(command, "end"), links, true));
                    if(after.isEmpty()) {
                        after.addAll(reachable(text(command, "end"), links, false));
                        after.retainAll(reachable(text(command, "start"), links, true));
                    }
                    if(after.isEmpty()) throw new IllegalArgumentException("The selected Steps do not share a directed path.");
                    members.addAll(after);
                }
                if (members.isEmpty() && !node.isEmpty()) members.add(node);
                if (members.isEmpty()) throw new IllegalArgumentException("Select Steps to group.");
                for (final String member : members) {
                    ordinary(nodes, member, catalog);
                    styles.put(member, with(object(styles.get(member)), "group", RailixValue.string(id)));
                }
                groups.put(id, RailixValue.object(Map.of("id", RailixValue.string(id), "name",
                        RailixValue.string(text(command, "name").isEmpty() ? "Group" : text(command, "name")))));
                selection = members.iterator().next();
            }
            case "copy", "reuse" -> {
                if (id.isEmpty() || !links.containsKey(from)) throw new IllegalArgumentException("Choose a destination belt.");
                final Map<String, RailixValue> originals = new LinkedHashMap<>();
                if (!group.isEmpty()) {
                    if (!groups.containsKey(group)) throw new IllegalArgumentException("Group is no longer available.");
                    nodes.forEach((key, value) -> {
                        if (group.equals(text(object(styles.get(key)), "group"))) originals.put(key, value);
                    });
                } else {
                    ordinary(nodes, node, catalog);
                    originals.put(node, nodes.get(node));
                }
                if (originals.isEmpty()) throw new IllegalArgumentException("The selected group is empty.");
                if (kind.equals("reuse")) for (final RailixValue relationship : reuse) {
                    for (final RailixValue value : array(object(relationship), "uses")) {
                        final Set<String> existing = memberIds(object(value));
                        if ((!existing.equals(originals.keySet()) || object(relationship).values().containsKey("input"))
                                && existing.stream().anyMatch(originals::containsKey))
                            throw new IllegalArgumentException("This selection contains another linked selection. Copy it, or detach that selection before reusing it as a whole.");
                    }
                }
                final Set<String> entries = new LinkedHashSet<>(originals.keySet());
                links.values().forEach(value -> {
                    final var edge = object(value);
                    if (originals.containsKey(owner(text(edge, "from")))) entries.remove(text(edge, "to"));
                });
                if (entries.size() > 1) throw new IllegalArgumentException("This group has several independent entrances. Place a single-entrance section instead. Multi-entrance placement is not supported yet.");
                String entry = text(command, "entry");
                if (entry.isEmpty() && entries.size() == 1) entry = entries.iterator().next();
                if (!entries.contains(entry)) throw new IllegalArgumentException("Choose a group entrance: " + String.join(", ", entries));
                final String continuation = text(object(links.get(from)), "to");
                final List<String> exits = links.values().stream().map(CreatorChanges::object)
                        .filter(edge -> originals.containsKey(owner(text(edge, "from"))) && !originals.containsKey(text(edge, "to")))
                        .map(edge -> text(edge, "from")).toList();
                String exit = text(command, "exit");
                if (exit.isEmpty() && exits.size() == 1) exit = exits.getFirst();
                if (exit.isEmpty() && group.isEmpty()) exit = node + "." + catalog.find(text(object(originals.get(node)), "use")).orElseThrow().primaryOutcome();
                if (!continuation.equals("end") && !exits.contains(exit)) {
                    throw new IllegalArgumentException("Choose which output continues this belt: " + String.join(", ", exits));
                }
                final Map<String, RailixValue> copied = new LinkedHashMap<>();
                originals.keySet().forEach(key -> copied.put(key, RailixValue.string(identity(id, key))));
                final String newGroup = group.isEmpty() ? "" : identity(id, "group");
                if (copied.values().stream().anyMatch(value -> nodes.containsKey(((RailixValue.StringValue) value).value()))
                        || !newGroup.isEmpty() && groups.containsKey(newGroup))
                    throw new IllegalArgumentException("This placement already exists. Start a new Copy or Reuse action.");
                if (!newGroup.isEmpty()) groups.put(newGroup, with(object(groups.get(group)), "id", RailixValue.string(newGroup)));
                for (final var original : originals.entrySet()) {
                    final String newId = ((RailixValue.StringValue) copied.get(original.getKey())).value();
                    nodes.put(newId, with(object(original.getValue()), "id", RailixValue.string(newId)));
                    final Map<String, RailixValue> style = new LinkedHashMap<>(object(styles.get(original.getKey())).values());
                    style.remove("group");
                    if (!newGroup.isEmpty()) style.put("group", RailixValue.string(newGroup));
                    if (!style.isEmpty()) styles.put(newId, RailixValue.object(style));
                }
                for (final RailixValue value : List.copyOf(links.values())) {
                    final var edge = object(value);
                    final String port = text(edge, "from");
                    if (!originals.containsKey(owner(port))) continue;
                    final String newPort = ((RailixValue.StringValue) copied.get(owner(port))).value() + port.substring(port.lastIndexOf('.'));
                    final String target = text(edge, "to");
                    final String newTarget = copied.containsKey(target) ? ((RailixValue.StringValue) copied.get(target)).value()
                            : port.equals(exit) ? continuation : "end";
                    links.put(newPort, link(newPort, newTarget));
                }
                selection = ((RailixValue.StringValue) copied.get(entry)).value();
                links.put(from, link(from, selection));
                if (kind.equals("reuse")) {
                    int family = -1;
                    RailixValue.ObjectValue sourceUse = null;
                    for (int index = 0; index < reuse.size() && family < 0; index++) {
                        for (final RailixValue value : array(object(reuse.get(index)), "uses")) {
                            final var use = object(value);
                            final Set<String> members = new LinkedHashSet<>();
                            object(use, "members").values().values().forEach(member -> members.add(((RailixValue.StringValue) member).value()));
                            if (members.equals(originals.keySet())) { family = index; sourceUse = use; break; }
                        }
                    }
                    final Map<String, RailixValue> originalMembers = new LinkedHashMap<>();
                    originals.keySet().forEach(key -> originalMembers.put(key, RailixValue.string(key)));
                    final List<RailixValue> uses = family < 0 ? new ArrayList<>(List.of(use(identity(id, "original"), group, originalMembers)))
                            : new ArrayList<>(array(object(reuse.get(family)), "uses"));
                    final Map<String, RailixValue> aliases = new LinkedHashMap<>();
                    final var sourceMembers = sourceUse == null ? originalMembers : object(sourceUse, "members").values();
                    sourceMembers.forEach((role, member) -> aliases.put(role, copied.get(((RailixValue.StringValue) member).value())));
                    uses.add(use(identity(id, "use"), newGroup, aliases));
                    final var relationship = RailixValue.object(Map.of("id", family < 0 ? RailixValue.string(identity(id, "reuse"))
                            : object(reuse.get(family)).values().get("id"), "uses", RailixValue.array(uses)));
                    if (family < 0) reuse.add(relationship); else reuse.set(family, relationship);
                }
            }
            case "detach", "process" -> {
                final boolean process = kind.equals("process");
                if (process) {
                    ordinary(nodes, node, catalog);
                    if (!group.isEmpty() || node.equals(from)) throw new IllegalArgumentException("Choose another Step's process.");
                }
                for (int index = reuse.size() - 1; index >= 0; index--) {
                    final var relationship = object(reuse.get(index));
                    if (process && !text(relationship, "input").equals(text(command, "input"))) {
                        if (array(relationship, "uses").stream().anyMatch(item -> object(object(item), "members")
                                .values().containsValue(RailixValue.string(node))))
                            throw new IllegalArgumentException("This Step already shares other settings.");
                        continue;
                    }
                    final List<RailixValue> uses = array(relationship, "uses").stream().filter(value -> {
                        final var use = object(value);
                        return group.isEmpty() ? !object(use, "members").values().containsValue(RailixValue.string(node))
                                : !group.equals(text(use, "group"));
                    }).toList();
                    if (uses.size() < 2) reuse.remove(index);
                    else reuse.set(index, with(relationship, "uses", RailixValue.array(uses)));
                }
                if (process) {
                    final String input = required(command, "input");
                    if (!command.values().containsKey("from")) throw new IllegalArgumentException("Choose a process.");
                    if (from.isEmpty()) {
                        replaceProcess(node, input, RailixValue.array(List.of()), nodes, links, catalog);
                        break;
                    }
                    ordinary(nodes, from, catalog);
                    final var source = object(nodes.get(from));
                    if (!text(source, "use").equals(text(object(nodes.get(node)), "use"))
                            || array(object(source, "inputs"), input).isEmpty())
                        throw new IllegalArgumentException("Choose a compatible process with at least one Step.");
                    int index = 0;
                    while (index < reuse.size() && array(object(reuse.get(index)), "uses").stream()
                            .noneMatch(item -> object(object(item), "members").values().containsValue(RailixValue.string(from)))) index++;
                    if (index == reuse.size()) {
                        final var first = use(from, "", Map.of(from, RailixValue.string(from)));
                        reuse.add(RailixValue.object(Map.of("id", RailixValue.string(required(command, "id")),
                                "input", RailixValue.string(input), "uses", RailixValue.array(List.of(first)))));
                    }
                    final var relationship = object(reuse.get(index));
                    if (!input.equals(text(relationship, "input")))
                        throw new IllegalArgumentException("Choose a Step with independent fields.");
                    final List<RailixValue> uses = new ArrayList<>(array(relationship, "uses"));
                    final String role = object(object(uses.getFirst()), "members").values().keySet().iterator().next();
                    uses.add(use(node, "", Map.of(role, RailixValue.string(node))));
                    reuse.set(index, with(relationship, "uses", RailixValue.array(uses)));
                    replaceProcess(node, input, object(source, "inputs").values().get(input), nodes, links, catalog);
                }
            }
            default -> throw new IllegalArgumentException("Unknown editor action: " + kind + ".");
        }
        final var updated = with(with(project, "nodes", RailixValue.array(new ArrayList<>(nodes.values()))),
                "links", RailixValue.array(new ArrayList<>(links.values())));
        var metadata = with(with(creator, "groups", RailixValue.array(new ArrayList<>(groups.values()))), "steps", RailixValue.object(styles));
        metadata = reuse.isEmpty() ? without(metadata, "reuse") : with(metadata, "reuse", RailixValue.array(reuse));
        if (kind.equals("process")) return propagate(project, updated, metadata, catalog, command);
        if (kind.equals("delete") || kind.equals("connect")) {
            final Edit structure = propagateStructure(project, updated, metadata);
            return new Edit(structure.project(), prune(structure.creator(), structure.project()), selection);
        }
        return new Edit(updated, metadata, selection);
    }

    static Edit propagate(final RailixValue.ObjectValue before, final RailixValue.ObjectValue after,
                          final RailixValue.ObjectValue creator, final StepCatalog catalog,
                          final RailixValue.ObjectValue command) {
        final String selection = text(command, "node");
        final boolean removed = text(command, "kind").equals("process") || object(object(command, "project"), "links").values().values().stream()
                .anyMatch(value -> value instanceof RailixValue.NullValue
                        || value instanceof RailixValue.ArrayValue list && list.values().isEmpty());
        if (before.equals(after) || !removed && array(creator, "reuse").isEmpty()) return new Edit(after, creator, selection);
        final Map<String, RailixValue> styles = new LinkedHashMap<>(object(creator, "steps").values());
        final Map<String, RailixValue> original = keyed(array(before, "nodes"), "id");
        final Map<String, RailixValue> nodes = keyed(array(after, "nodes"), "id");
        final Map<String, RailixValue> desired = new LinkedHashMap<>();
        final Map<String, Set<String>> related = counterparts(creator);
        final Map<String, RailixValue> links = keyed(array(after, "links"), "from");
        // Preserve malformed duplicate links for the compiler to diagnose instead of collapsing them.
        if (links.size() != array(after, "links").size()) return new Edit(after, creator, selection);
        final Map<String, RailixValue> oldLinks = keyed(array(before, "links"), "from");
        for (final var value : array(creator, "reuse")) {
            final var family = object(value);
            final String input = text(family, "input");
            if (input.isEmpty()) continue;
            final List<String> members = array(family, "uses").stream()
                    .map(item -> memberIds(object(item)).iterator().next()).toList();
            final Set<RailixValue> edits = new LinkedHashSet<>();
            for (final String member : members) {
                final var current = object(object(nodes.get(member)), "inputs");
                final var previous = object(object(original.get(member)), "inputs");
                if (!java.util.Objects.equals(previous.values().get(input), current.values().get(input)))
                    edits.add(current.values().getOrDefault(input, RailixValue.array(List.of())));
            }
            if (edits.isEmpty()) continue;
            if (edits.size() > 1) throw new IllegalArgumentException("Apply one change to the shared process.");
            final var program = edits.iterator().next();
            for (final String member : members) replaceProcess(member, input, program, nodes, links, catalog);
        }
        final Map<String, List<RailixValue>> oldOutgoing = outgoingIndex(oldLinks), newOutgoing = outgoingIndex(links);
        nodes.forEach((id, value) -> {
            if (original.containsKey(id) && !original.get(id).equals(value)) desired.put(id, without(object(value), "id"));
        });
        final Map<String, String> templates = new LinkedHashMap<>();
        desired.keySet().forEach(id -> templates.put(id, id));
        final ArrayDeque<String> pending = new ArrayDeque<>(desired.keySet());
        while (!pending.isEmpty()) {
            final String source = pending.removeFirst();
            final String template = templates.get(source);
            final var previousNode = object(original.get(source));
            final var currentNode = object(nodes.get(source));
            final String use = text(previousNode, "use");
            final Optional<StepDefinition> unchanged = use.equals(text(currentNode, "use")) ? catalog.find(use) : Optional.empty();
            final Set<String> retired = new LinkedHashSet<>();
            if (removed && unchanged.isPresent()) {
                final var definition = unchanged.orElseThrow();
                for (final var edge : oldOutgoing.getOrDefault(source, List.of())) {
                    final String port = text(object(edge), "from");
                    final String output = port.substring(source.length() + 1);
                    if (!links.containsKey(port) && nestedOutput(definition, previousNode, output)) retired.add(output);
                }
                if (!retired.isEmpty()) {
                    final String primary = source + "." + definition.primaryOutcome();
                    final Set<String> targets = new LinkedHashSet<>();
                    targets.add(text(object(links.get(primary)), "to"));
                    for (final String output : retired) targets.add(text(object(oldLinks.get(source + "." + output)), "to"));
                    targets.remove("end");
                    if (links.containsKey(primary) && !targets.isEmpty()) reconnect(primary, targets, nodes, links);
                    final var style = object(styles.get(source));
                    final var labels = new LinkedHashMap<>(object(style, "outcomes").values());
                    if (labels.keySet().removeAll(retired)) {
                        final var updated = labels.isEmpty() ? without(style, "outcomes")
                                : with(style, "outcomes", RailixValue.object(labels));
                        if (updated.values().isEmpty()) styles.remove(source);
                        else styles.put(source, updated);
                    }
                }
            }
            for (final String target : related.getOrDefault(source, Set.of())) {
                if (!nodes.containsKey(target)) continue;
                final RailixValue existing = desired.putIfAbsent(target, desired.get(source));
                if (existing != null && !existing.equals(desired.get(source))) {
                    throw new IllegalArgumentException("Linked uses contain conflicting edits. Apply one shared change.");
                }
                if (existing != null) continue;
                templates.put(target, template);
                pending.addLast(target);
                nodes.put(target, with(object(desired.get(source)), "id", RailixValue.string(target)));
                final Set<String> ports = new LinkedHashSet<>(), continued = new LinkedHashSet<>();
                for (final RailixValue edgeValue : newOutgoing.getOrDefault(template, List.of())) {
                    final var edge = object(edgeValue);
                    final String suffix = text(edge, "from").substring(template.length());
                    final String port = target + suffix;
                    ports.add(port);
                    if (links.containsKey(port)) continue;
                    if (unchanged.isPresent() && !oldLinks.containsKey(template + suffix)
                            && nestedOutput(unchanged.orElseThrow(), currentNode, suffix.substring(1))) {
                        links.put(port, link(port, "end"));
                        continue;
                    }
                    final Set<String> destinations = new LinkedHashSet<>();
                    for (final RailixValue previous : oldOutgoing.getOrDefault(template, List.of())) {
                        final var old = object(previous);
                        if (!text(edge, "to").equals(text(old, "to"))) continue;
                        final String oldPort = target + text(old, "from").substring(template.length());
                        if (oldLinks.containsKey(oldPort)) {
                            destinations.add(text(object(oldLinks.get(oldPort)), "to"));
                            continued.add(oldPort);
                        }
                    }
                    if (destinations.size() > 1) throw new IllegalArgumentException("Choose the continuation in every linked use before replacing its outputs.");
                    links.put(port, link(port, destinations.isEmpty() ? "end" : destinations.iterator().next()));
                }
                for (final RailixValue previous : oldOutgoing.getOrDefault(target, List.of())) {
                    final var edge = object(previous);
                    final String port = text(edge, "from");
                    if (ports.contains(port)) continue;
                    if (!text(edge, "to").equals("end") && !continued.contains(port)
                            && !retired.contains(port.substring(target.length() + 1)))
                        throw new IllegalArgumentException("Output " + port + " is connected in another use. Reconnect it or detach before removing it.");
                    links.remove(port);
                }
            }
        }
        final var project = with(with(after, "nodes", RailixValue.array(new ArrayList<>(nodes.values()))),
                "links", RailixValue.array(new ArrayList<>(links.values())));
        return new Edit(project, prune(with(creator, "steps", RailixValue.object(styles)), project), selection);
    }

    static Optional<StepDefinition.StepsInput> processInput(final StepDefinition step, final String input) {
        for (final var field : step.inputs()) {
            if (field.name().equals(input) && field.input() instanceof StepDefinition.StepsInput steps)
                return Optional.of(steps);
        }
        return Optional.empty();
    }

    /** Replace one program. Each placement keeps its own bindings and outgoing destinations. */
    static void replaceProcess(final String member, final String input, final RailixValue program,
                               final Map<String, RailixValue> nodes, final Map<String, RailixValue> links,
                               final StepCatalog catalog) {
        final var node = object(nodes.get(member));
        final var definition = catalog.find(text(node, "use")).orElseThrow(() -> new IllegalArgumentException("Unknown Step."));
        final var declaration = processInput(definition, input)
                .orElseThrow(() -> new IllegalArgumentException("Choose a process input."));
        final var inputs = object(node, "inputs");
        if (program.equals(inputs.values().get(input))) return;
        final var updated = with(inputs, input, program);
        nodes.put(member, with(node, "inputs", updated));
        if (!declaration.propagatesOutcomes()) return;
        final Set<String> outputs = new LinkedHashSet<>();
        for (final var field : definition.inputs()) {
            if (field.input() instanceof StepDefinition.StepsInput steps && steps.propagatesOutcomes())
                outputs.addAll(processOutputs(updated, field.name(), catalog));
        }
        for (final String name : processOutputs(inputs, input, catalog))
            if (!outputs.contains(name) && nestedOutput(definition, node, name)) links.remove(member + "." + name);
        for (final String name : outputs) {
            final String port = member + "." + name;
            links.putIfAbsent(port, link(port, "end"));
        }
    }

    static Set<String> processOutputs(final RailixValue.ObjectValue inputs, final String input, final StepCatalog catalog) {
        final Set<String> outputs = new LinkedHashSet<>();
        for (final var item : array(inputs, input)) catalog.find(text(object(item), "use")).ifPresent(step ->
                step.outcomes().stream().filter(name -> !name.equals(step.primaryOutcome())).forEach(outputs::add));
        return outputs;
    }

    // The compiler combines fixed outputs, authored cases and the remaining nested outputs.
    static boolean nestedOutput(final StepDefinition step, final RailixValue.ObjectValue node, final String name) {
        if (step.outcomes().contains(name)) return false;
        for (final var field : step.inputs()) {
            if (field.input() instanceof StepDefinition.CandidatesInput cases && cases.authoredOutcomes()
                    || field.input() instanceof StepDefinition.MatcherGroupsInput routes && routes.authoredOutcomes()) {
                for (final var item : array(object(node, "inputs"), field.name()))
                    if (name.equals(text(object(item), "outcome"))) return false;
            }
        }
        return true;
    }

    static void reconnect(final String primary, final Set<String> targets,
                          final Map<String, RailixValue> nodes, final Map<String, RailixValue> links) {
        if (targets.size() == 1) {
            links.put(primary, link(primary, targets.iterator().next()));
            return;
        }
        int index = 0;
        String id;
        do {
            id = identity(primary, "branch-" + ++index);
        } while (nodes.containsKey(id));
        final List<RailixValue> routes = new ArrayList<>();
        final var empty = RailixValue.object(Map.of());
        for (final String target : targets) {
            final String outcome = "route-" + (routes.size() + 1);
            routes.add(RailixValue.object(Map.of("outcome", RailixValue.string(outcome),
                    "groups", RailixValue.array(List.of()), "inputs", empty)));
            links.put(id + "." + outcome, link(id + "." + outcome, target));
        }
        final var selection = RailixValue.object(Map.of("option", RailixValue.string("all"), "inputs", empty));
        final var inputs = RailixValue.object(Map.of("routes", RailixValue.array(routes), "selection", selection));
        nodes.put(id, RailixValue.object(Map.of("id", RailixValue.string(id),
                "use", RailixValue.string("railix.branch"), "inputs", inputs)));
        links.put(id + ".otherwise", link(id + ".otherwise", "end"));
        links.put(primary, link(primary, id));
    }

    private static Edit propagateStructure(final RailixValue.ObjectValue before, final RailixValue.ObjectValue after,
                                            final RailixValue.ObjectValue metadata) {
        if (before.equals(after) || array(metadata, "reuse").isEmpty()) return new Edit(after, metadata, "");
        final Map<String, RailixValue> oldNodes = keyed(array(before, "nodes"), "id");
        final Map<String, RailixValue> nodes = keyed(array(after, "nodes"), "id");
        final Map<String, RailixValue> oldLinks = keyed(array(before, "links"), "from");
        final Map<String, RailixValue> links = keyed(array(after, "links"), "from");
        final Map<String, RailixValue> sourceLinks = Map.copyOf(links);
        final Map<String, List<RailixValue>> oldOutgoing = outgoingIndex(oldLinks), newOutgoing = outgoingIndex(links);
        final Map<String, RailixValue> styles = new LinkedHashMap<>(object(metadata, "steps").values());
        final Map<String, List<String>> additions = new LinkedHashMap<>();
        nodes.keySet().stream().filter(id -> !oldNodes.containsKey(id)).forEach(id ->
                additions.computeIfAbsent(text(object(styles.get(id)), "group"), ignored -> new ArrayList<>()).add(id));
        final List<RailixValue> families = new ArrayList<>();
        for (final RailixValue value : array(metadata, "reuse")) {
            final var family = object(value);
            if (family.values().containsKey("input")) {
                families.add(value);
                continue;
            }
            final List<RailixValue> uses = new ArrayList<>(array(family, "uses"));
            RailixValue.ObjectValue source = null;
            Map<String, RailixValue> members = Map.of();
            for (final RailixValue candidate : uses) {
                final var use = object(candidate);
                final Map<String, RailixValue> current = new LinkedHashMap<>(object(use, "members").values());
                current.entrySet().removeIf(entry -> !nodes.containsKey(((RailixValue.StringValue) entry.getValue()).value()));
                // Removing a whole occurrence does not remove the shared processing from the others.
                if (current.isEmpty()) continue;
                if (text(use, "group").isEmpty() && current.size() == object(use, "members").values().size()) continue;
                if (!text(use, "group").isEmpty()) additions.getOrDefault(text(use, "group"), List.of())
                        .forEach(id -> current.put(id, RailixValue.string(id)));
                final Set<String> oldIds = memberIds(use);
                final boolean structural = !current.equals(object(use, "members").values())
                        || oldIds.stream().anyMatch(id -> !oldOutgoing.getOrDefault(id, List.of()).equals(newOutgoing.getOrDefault(id, List.of())));
                if (!structural) continue;
                // External rewiring is local. Only topology inside the occurrence is shared.
                if (current.equals(object(use, "members").values()) && oldIds.stream().allMatch(id ->
                        oldOutgoing.getOrDefault(id, List.of()).stream().filter(edge -> oldIds.contains(text(object(edge), "to")))
                                .collect(java.util.stream.Collectors.toSet()).equals(newOutgoing.getOrDefault(id, List.of()).stream()
                                        .filter(edge -> oldIds.contains(text(object(edge), "to"))).collect(java.util.stream.Collectors.toSet())))) continue;
                if (source != null) throw new IllegalArgumentException("Change one linked occurrence at a time.");
                source = use;
                members = current;
            }
            if (source == null) { families.add(value); continue; }
            final Map<String, String> sourceRoles = new LinkedHashMap<>();
            members.forEach((role, id) -> sourceRoles.put(((RailixValue.StringValue) id).value(), role));
            final var origin = source;
            for (int index = 0; index < uses.size(); index++) {
                final var target = object(uses.get(index));
                if (target.equals(source)) { uses.set(index, with(source, "members", RailixValue.object(members))); continue; }
                final Set<String> targetMembers = memberIds(target);
                if (targetMembers.stream().noneMatch(nodes::containsKey)) continue;
                final Map<String, RailixValue> aliases = new LinkedHashMap<>();
                for (final var member : members.entrySet()) aliases.put(member.getKey(), object(target, "members").values()
                        .getOrDefault(member.getKey(), RailixValue.string(identity(text(target, "id"), member.getKey()))));
                final Set<String> removed = new LinkedHashSet<>(targetMembers);
                aliases.values().forEach(id -> removed.remove(((RailixValue.StringValue) id).value()));
                removed.forEach(id -> { nodes.remove(id); styles.remove(id); });
                final Set<String> ports = members.entrySet().stream().flatMap(member ->
                        newOutgoing.getOrDefault(((RailixValue.StringValue)member.getValue()).value(),List.of()).stream().map(edge -> {
                            final String port = text(object(edge),"from");
                            return ((RailixValue.StringValue)aliases.get(member.getKey())).value() + port.substring(port.lastIndexOf('.'));
                        })).collect(java.util.stream.Collectors.toSet());
                links.entrySet().removeIf(entry -> targetMembers.contains(owner(text(object(entry.getValue()), "from")))
                        && !ports.contains(text(object(entry.getValue()),"from")));
                for (final var member : members.entrySet()) {
                    final String sourceId = ((RailixValue.StringValue) member.getValue()).value();
                    final String targetId = ((RailixValue.StringValue) aliases.get(member.getKey())).value();
                    nodes.put(targetId, with(object(nodes.get(sourceId)), "id", RailixValue.string(targetId)));
                    if (!oldNodes.containsKey(targetId)) {
                        final var presentation = text(target,"group").isEmpty() ? without(object(styles.get(sourceId)),"group")
                                : with(object(styles.get(sourceId)),"group",target.values().get("group"));
                        if (!presentation.values().isEmpty()) styles.put(targetId,presentation);
                    }
                    for (final RailixValue edgeValue : newOutgoing.getOrDefault(sourceId, List.of())) {
                        final var edge = object(edgeValue);
                        final String sourcePort = text(edge, "from"), destination = text(edge, "to");
                        final String targetPort = targetId + sourcePort.substring(sourcePort.lastIndexOf('.'));
                        final String role = sourceRoles.get(destination);
                        String mapped = role == null ? destination : ((RailixValue.StringValue) aliases.get(role)).value();
                        if (role == null) {
                            // Preserve the corresponding external continuation, including when a deleted last member is bypassed.
                            final List<String> boundary = new ArrayList<>();
                            for (final var old : object(origin, "members").values().entrySet()) {
                                final String oldId = ((RailixValue.StringValue) old.getValue()).value();
                                for (final RailixValue oldEdge : oldOutgoing.getOrDefault(oldId, List.of())) if (destination.equals(text(object(oldEdge), "to"))) {
                                    final RailixValue targetMember = object(target, "members").values().get(old.getKey());
                                    final String port = ((RailixValue.StringValue) targetMember).value()
                                            + text(object(oldEdge), "from").substring(text(object(oldEdge), "from").lastIndexOf('.'));
                                    if (oldLinks.containsKey(port)) boundary.add(text(object(oldLinks.get(port)), "to"));
                                }
                            }
                            if (boundary.stream().distinct().count() > 1) throw new IllegalArgumentException("Choose the affected external output before changing this linked group.");
                            if (!boundary.isEmpty()) mapped = boundary.getFirst();
                        }
                        links.put(targetPort, link(targetPort, mapped));
                    }
                }
                // Arrivals into a removed entrance follow the same bypass as the edited occurrence.
                for (final var entry : new ArrayList<>(links.entrySet())) {
                    final var edge = object(entry.getValue());
                    if (!removed.contains(text(edge, "to"))) continue;
                    final String role = object(target, "members").values().entrySet().stream()
                            .filter(member -> member.getValue().equals(edge.values().get("to"))).map(Map.Entry::getKey).findFirst().orElseThrow();
                    final String removedSource = ((RailixValue.StringValue) object(origin, "members").values().get(role)).value();
                    final List<String> bypasses = oldLinks.values().stream().map(CreatorChanges::object)
                            .filter(old -> removedSource.equals(text(old, "to"))).map(old -> sourceLinks.get(text(old, "from")))
                            .filter(java.util.Objects::nonNull).map(CreatorChanges::object).map(afterEdge -> text(afterEdge, "to"))
                            .distinct().toList();
                    if (bypasses.size() != 1 || !sourceRoles.containsKey(bypasses.getFirst()))
                        throw new IllegalArgumentException("Choose a remaining entrance before deleting this linked Step, or detach this use.");
                    links.put(entry.getKey(), link(text(edge, "from"), ((RailixValue.StringValue) aliases.get(sourceRoles.get(bypasses.getFirst()))).value()));
                }
                uses.set(index, with(target, "members", RailixValue.object(aliases)));
            }
            families.add(with(family, "uses", RailixValue.array(uses)));
        }
        var result = with(with(after, "nodes", RailixValue.array(new ArrayList<>(nodes.values()))), "links", RailixValue.array(new ArrayList<>(links.values())));
        return new Edit(result, with(with(metadata, "steps", RailixValue.object(styles)), "reuse", RailixValue.array(families)), "");
    }

    private static List<RailixValue> outgoing(final Map<String, RailixValue> links, final String id) {
        return links.values().stream().filter(value -> owner(text(object(value), "from")).equals(id)).toList();
    }
    private static Map<String, List<RailixValue>> outgoingIndex(final Map<String, RailixValue> links) {
        final Map<String, List<RailixValue>> result = new LinkedHashMap<>();
        links.values().forEach(value -> result.computeIfAbsent(owner(text(object(value), "from")), ignored -> new ArrayList<>()).add(value));
        return result;
    }
    private static Set<String> memberIds(final RailixValue.ObjectValue use) {
        final Set<String> result = new LinkedHashSet<>();
        object(use, "members").values().values().forEach(value -> result.add(((RailixValue.StringValue) value).value()));
        return result;
    }

    private static Map<String, Set<String>> counterparts(final RailixValue.ObjectValue creator) {
        final Map<String, Set<String>> result = new LinkedHashMap<>();
        for (final RailixValue value : array(creator, "reuse")) {
            if (object(value).values().containsKey("input")) continue;
            final List<RailixValue> uses = array(object(value), "uses");
            final var first = object(object(uses.getFirst()), "members");
            for (final var member : first.values().entrySet()) for (int index = 1; index < uses.size(); index++) {
                final String a = ((RailixValue.StringValue) member.getValue()).value();
                final String b = ((RailixValue.StringValue) object(object(uses.get(index)), "members").values().get(member.getKey())).value();
                result.computeIfAbsent(a, ignored -> new LinkedHashSet<>()).add(b);
                result.computeIfAbsent(b, ignored -> new LinkedHashSet<>()).add(a);
            }
        }
        return result;
    }

    static RailixValue.ObjectValue prune(final RailixValue.ObjectValue creator, final RailixValue.ObjectValue project) {
        final Set<String> nodes = keyed(array(project, "nodes"), "id").keySet();
        final Set<String> groups = keyed(array(creator,"groups"),"id").keySet();
        final Map<String, RailixValue> styles = new LinkedHashMap<>(object(creator, "steps").values());
        styles.keySet().retainAll(nodes);
        final List<RailixValue> relationships = new ArrayList<>();
        for (final RailixValue value : array(creator, "reuse")) {
            final List<RailixValue> uses = new ArrayList<>();
            for (final RailixValue item : array(object(value), "uses")) {
                final var use = object(item);
                if (object(use, "members").values().values().stream().allMatch(member -> nodes.contains(((RailixValue.StringValue) member).value())))
                    uses.add(use.values().containsKey("group") && !groups.contains(text(use,"group")) ? without(use,"group") : use);
            }
            if (uses.size() > 1) relationships.add(with(object(value), "uses", RailixValue.array(uses)));
        }
        var result = with(creator, "steps", RailixValue.object(styles));
        return relationships.isEmpty() ? without(result, "reuse") : with(result, "reuse", RailixValue.array(relationships));
    }

    static RailixValue.ObjectValue diff(final RailixValue.ObjectValue before, final RailixValue.ObjectValue after) {
        final Map<String, RailixValue> changes = new LinkedHashMap<>();
        final Set<String> fields = new LinkedHashSet<>(before.values().keySet());
        fields.addAll(after.values().keySet());
        for (final String field : fields) {
            final RailixValue left = before.values().get(field), right = after.values().get(field);
            if (java.util.Objects.equals(left, right)) continue;
            if (Set.of("nodes", "links", "groups", "steps", "configuration").contains(field)) {
                final Map<String, RailixValue> a = index(before, field);
                final Map<String, RailixValue> b = index(after, field);
                final Map<String, RailixValue> entries = new LinkedHashMap<>();
                final Set<String> keys = new LinkedHashSet<>(a.keySet());
                keys.addAll(b.keySet());
                for (final String key : keys) if (!java.util.Objects.equals(a.get(key), b.get(key))) {
                    final RailixValue value = b.getOrDefault(key, RailixValue.nullValue());
                    entries.put(key, value);
                }
                changes.put(field, RailixValue.object(entries));
            } else changes.put(field, right == null ? RailixValue.nullValue() : right);
        }
        return RailixValue.object(changes);
    }

    private static Set<String> reachable(final String start, final Map<String, RailixValue> links, final boolean reverse) {
        final Map<String, List<String>> edges = new LinkedHashMap<>();
        links.values().forEach(value -> {
            final var edge = object(value);
            final String from = owner(text(edge, "from")), to = text(edge, "to");
            if (!to.equals("end")) edges.computeIfAbsent(reverse ? to : from, ignored -> new ArrayList<>()).add(reverse ? from : to);
        });
        final Set<String> result = new LinkedHashSet<>();
        final ArrayDeque<String> pending = new ArrayDeque<>(List.of(start));
        while (!pending.isEmpty()) {
            final String next = pending.removeFirst();
            if (result.add(next)) pending.addAll(edges.getOrDefault(next, List.of()));
        }
        return result;
    }

    private static RailixValue.ObjectValue use(final String id, final String group, final Map<String, RailixValue> members) {
        final Map<String, RailixValue> result = new LinkedHashMap<>();
        result.put("id", RailixValue.string(id));
        result.put("members", RailixValue.object(members));
        if (!group.isEmpty()) result.put("group", RailixValue.string(group));
        return RailixValue.object(result);
    }

    private static RailixValue.ObjectValue link(final String from, final String to) {
        return RailixValue.object(Map.of("from", RailixValue.string(from), "to", RailixValue.string(to)));
    }

    private static String identity(final String seed, final String role) {
        return "n" + UUID.nameUUIDFromBytes((seed + ":" + role).getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
    }

    private static String owner(final String port) {
        final int separator = port.lastIndexOf('.');
        if (separator < 1 || separator == port.length() - 1) throw new IllegalArgumentException("Choose a Step output.");
        return port.substring(0, separator);
    }
    private static void ordinary(final Map<String, RailixValue> nodes, final String id, final StepCatalog catalog) {
        if (!nodes.containsKey(id) || catalog.find(text(object(nodes.get(id)), "use")).orElseThrow().kind() != StepDefinition.Kind.STEP)
            throw new IllegalArgumentException("Select an ordinary Step.");
    }
    static RailixValue.ObjectValue object(final RailixValue value) {
        return value instanceof RailixValue.ObjectValue object ? object : RailixValue.object(Map.of());
    }
    static RailixValue.ObjectValue object(final RailixValue.ObjectValue value, final String key) { return object(value.values().get(key)); }
    static List<RailixValue> array(final RailixValue.ObjectValue value, final String key) {
        return value.values().get(key) instanceof RailixValue.ArrayValue array ? array.values() : List.of();
    }
    static String text(final RailixValue.ObjectValue value, final String key) {
        return value.values().get(key) instanceof RailixValue.StringValue text ? text.value() : "";
    }
    private static String required(final RailixValue.ObjectValue value, final String key) {
        final String result = text(value, key);
        if (result.isEmpty()) throw new IllegalArgumentException("Missing " + key + ".");
        return result;
    }
    private static Map<String, RailixValue> keyed(final List<RailixValue> entries, final String key) {
        final Map<String, RailixValue> result = new LinkedHashMap<>();
        entries.forEach(value -> {
            final String id = text(object(value), key);
            result.put(key.equals("from") && id.equals("app.start") ? id + ">" + text(object(value), "to") : id, value);
        });
        return result;
    }
    private static Map<String, RailixValue> index(final RailixValue.ObjectValue document, final String field) {
        if (field.equals("steps") || field.equals("configuration")) return object(document, field).values();
        if (!field.equals("links")) return keyed(array(document, field), "id");
        final Map<String, List<RailixValue>> byPort = new LinkedHashMap<>();
        array(document, field).forEach(value -> byPort.computeIfAbsent(text(object(value), "from"), ignored -> new ArrayList<>()).add(value));
        final Map<String, RailixValue> result = new LinkedHashMap<>();
        byPort.forEach((port, values) -> result.put(port, RailixValue.array(values)));
        return result;
    }
    static RailixValue.ObjectValue with(final RailixValue.ObjectValue value, final String key, final RailixValue field) {
        final Map<String, RailixValue> result = new LinkedHashMap<>(value.values());
        result.put(key, field);
        return RailixValue.object(result);
    }
    private static RailixValue.ObjectValue without(final RailixValue.ObjectValue value, final String key) {
        final Map<String, RailixValue> result = new LinkedHashMap<>(value.values());
        result.remove(key);
        return RailixValue.object(result);
    }
}
