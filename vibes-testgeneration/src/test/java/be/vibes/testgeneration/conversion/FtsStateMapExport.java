package be.vibes.testgeneration.conversion;

import be.vibes.dsl.io.Xml;
import be.vibes.ts.FeaturedTransitionSystem;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Test-scope helper for the FTS4VMC cross-check: exposes the vertex-to-state
 * map that {@link MxeToFtsConverter} computes, without changing what the
 * converter outputs. The converter's own private steps (parse, terminal
 * detection, partition refinement, state naming) are called by reflection, in
 * the order of {@code buildFts}; nothing is reimplemented except that order.
 *
 * <p>Writes, for one .mxe file, into the output directory:
 * <ul>
 * <li>{@code <abbr>.fts.xml}: the converter's output for the file
 * ({@code convert} and {@code Xml.print}, as the converter's CLI does);</li>
 * <li>{@code <abbr>_vertices.csv}: every vertex cell in document order, with
 * its role, class and state;</li>
 * <li>{@code <abbr>_edges.csv}: every edge cell in document order, with the
 * transition it becomes (source state, action, feature expression, target
 * state), or {@code __end__} for an edge to "]" of a mixed-terminal vertex.</li>
 * </ul>
 *
 * <p>Usage: {@code FtsStateMapExport <input.mxe> <abbr> <outputDir>}.
 */
public final class FtsStateMapExport {

    private FtsStateMapExport() {
    }

    public static void main(String[] args) throws Exception {
        File mxe = new File(args[0]);
        String abbr = args[1];
        File out = new File(args[2]);
        out.mkdirs();

        MxeToFtsConverter converter = new MxeToFtsConverter();
        FeaturedTransitionSystem fts = converter.convert(mxe);
        try (PrintStream xml = new PrintStream(new File(out, abbr + ".fts.xml"), "UTF-8")) {
            Xml.print(fts, xml);
        }

        Object esg = invoke(converter, "parse", new Class<?>[] { File.class }, mxe);
        @SuppressWarnings("unchecked")
        Map<String, Object> byId = (Map<String, Object>) field(esg, "vertices");
        @SuppressWarnings("unchecked")
        List<Object> edges = (List<Object>) field(esg, "edges");
        String startId = (String) invoke(esg, "findVertexIdByName", new Class<?>[] { String.class }, "[");
        String endId = (String) invoke(esg, "findVertexIdByName", new Class<?>[] { String.class }, "]");

        // The steps of buildFts, in its order.
        Map<String, List<Object>> outgoing = new HashMap<>();
        for (Object e : edges) {
            outgoing.computeIfAbsent((String) field(e, "source"), k -> new ArrayList<>()).add(e);
        }
        @SuppressWarnings("unchecked")
        Set<String> terminalIds = (Set<String>) invoke(null, "detectTerminalVertices",
                new Class<?>[] { Map.class, String.class, String.class }, outgoing, startId, endId);
        Set<String> initMembers = new HashSet<>();
        initMembers.add(startId);
        if (endId != null) {
            initMembers.add(endId);
        }
        initMembers.addAll(terminalIds);
        List<String> nonInitIds = new ArrayList<>();
        for (String vid : byId.keySet()) {
            if (!initMembers.contains(vid)) {
                nonInitIds.add(vid);
            }
        }
        Map<String, Boolean> hasEndEdge = new HashMap<>();
        for (String vid : nonInitIds) {
            boolean has = false;
            for (Object e : outgoing.getOrDefault(vid, Collections.emptyList())) {
                if (endId != null && field(e, "target").equals(endId)) {
                    has = true;
                    break;
                }
            }
            hasEndEdge.put(vid, has);
        }
        @SuppressWarnings("unchecked")
        Map<String, Integer> classOf = (Map<String, Integer>) invoke(converter, "partitionRefine",
                new Class<?>[] { List.class, Map.class, Map.class, Set.class, String.class, Map.class },
                nonInitIds, outgoing, byId, initMembers, endId, hasEndEdge);
        int initClass = 0;
        Map<Integer, String> classRepresentative = new LinkedHashMap<>();
        classRepresentative.put(initClass, startId);
        for (String vid : nonInitIds) {
            classRepresentative.putIfAbsent(classOf.get(vid), vid);
        }
        @SuppressWarnings("unchecked")
        Map<Integer, String> classToStateName = (Map<Integer, String>) invoke(converter,
                "assignSequentialStateNames",
                new Class<?>[] { Map.class, Map.class, Map.class, Set.class, String.class, Map.class },
                classRepresentative, outgoing, classOf, initMembers, endId, byId);

        // Document order of the cells, read independently of the converter's maps.
        Document doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(mxe);
        NodeList cells = doc.getElementsByTagName("mxCell");
        List<String> vertexOrder = new ArrayList<>();
        for (int i = 0; i < cells.getLength(); i++) {
            Element cell = (Element) cells.item(i);
            if ("1".equals(cell.getAttribute("vertex"))
                    && cell.getElementsByTagName("de.upb.adt.tsd.EventNode").getLength() > 0) {
                vertexOrder.add(cell.getAttribute("id"));
            }
        }

        try (PrintWriter w = new PrintWriter(new File(out, abbr + "_vertices.csv"), "UTF-8")) {
            w.println("index,cell_id,raw_name,role,class,state,representative");
            for (int i = 0; i < vertexOrder.size(); i++) {
                String vid = vertexOrder.get(i);
                String role = vid.equals(startId) ? "start" : vid.equals(endId) ? "end"
                        : terminalIds.contains(vid) ? "terminal"
                        : Boolean.TRUE.equals(hasEndEdge.get(vid)) ? "mixed-terminal" : "inner";
                int cls = initMembers.contains(vid) ? initClass : classOf.get(vid);
                String state = classToStateName.get(cls);
                w.println(String.join(",", Integer.toString(i), vid, csv(rawName(byId.get(vid))), role,
                        Integer.toString(cls), state == null ? "" : state,
                        Boolean.toString(vid.equals(classRepresentative.get(cls)))));
            }
        }

        try (PrintWriter w = new PrintWriter(new File(out, abbr + "_edges.csv"), "UTF-8")) {
            w.println("index,source_id,target_id,source_state,action,fexpression,target_state,kind");
            for (int i = 0; i < edges.size(); i++) {
                Object e = edges.get(i);
                String source = (String) field(e, "source");
                String target = (String) field(e, "target");
                int sourceClass = initMembers.contains(source) ? initClass : classOf.get(source);
                String sourceState = classToStateName.get(sourceClass);
                if (target.equals(endId)) {
                    boolean mixed = Boolean.TRUE.equals(hasEndEdge.get(source));
                    w.println(String.join(",", Integer.toString(i), source, target, nz(sourceState),
                            mixed ? MxeToFtsConverter.END_ACTION : "", mixed ? "True" : "",
                            mixed ? nz(classToStateName.get(initClass)) : "", mixed ? "end" : "end-dropped"));
                    continue;
                }
                MxeToFtsConverter.EventLabel label = MxeToFtsConverter.parseEventLabel(rawName(byId.get(target)));
                int targetClass = initMembers.contains(target) ? initClass : classOf.get(target);
                w.println(String.join(",", Integer.toString(i), source, target, nz(sourceState),
                        csv(label.action), csv(label.fexpr.toString()), nz(classToStateName.get(targetClass)),
                        "inner"));
            }
        }
        System.out.println(abbr + ": " + vertexOrder.size() + " vertices, " + edges.size() + " edges, "
                + classToStateName.size() + " states");
    }

    private static String rawName(Object vertex) throws Exception {
        return (String) field(vertex, "rawName");
    }

    private static String nz(String value) {
        return value == null ? "" : value;
    }

    private static String csv(String value) {
        if (value.contains(",") || value.contains("\"") || value.contains("\n") || value.contains("\r")) {
            return "\"" + value.replace("\"", "\"\"") + "\"";
        }
        return value;
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static Object invoke(Object target, String name, Class<?>[] types, Object... args) throws Exception {
        Class<?> type = target == null ? MxeToFtsConverter.class : target.getClass();
        Method m = type.getDeclaredMethod(name, types);
        m.setAccessible(true);
        return m.invoke(target, args);
    }
}
