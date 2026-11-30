package be.vibes.testgeneration.experiment.v3;

import be.vibes.fexpression.FExpression;
import be.vibes.fexpression.configuration.Configuration;
import be.vibes.fexpression.DimacsModel;
import be.vibes.selection.random.RandomTestCaseSelector;
import be.vibes.solver.Sat4JSolverFacade;
import be.vibes.testgeneration.coverage.baseline.AllStatesGenerator;
import be.vibes.ts.Action;
import be.vibes.ts.FeaturedTransitionSystem;
import be.vibes.ts.TestCase;
import be.vibes.ts.Transition;
import be.vibes.ts.exception.TransitionSystenExecutionException;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * The family-level suites: generated once per software product line from the Featured
 * Transition System, stored as a file, and specialised for a product by cutting every
 * abstract test case at the first transition the product cannot take.
 *
 * <p>Three generators. All-states is the generator of Devroey et al. (2014) as ported in
 * {@link AllStatesGenerator}. All-actions follows the generator of the first VIBeS
 * release ({@code DummyAllActionsGenerator}, commit f856c90): random test cases of at most
 * one and a half times the number of states are drawn, and a test case is kept when it
 * takes an action that no kept test case takes. Random draws test cases with the rules of
 * the random selector of VIBeS (see {@link ValidWalks}); a test case starts and ends in the
 * initial state and some product can take all of its steps.
 */
final class FamilySuites {

    static final String ALL_STATES = "allstates";
    static final String ALL_ACTIONS = "allactions";
    static final String RANDOM_CASES = "random-cases";
    static final String RANDOM_ACTIONS = "random-actions";
    /** Random with, for seed s, as many steps as the all-actions suite of seed s. */
    static final String RANDOM_LIKE_ALL_ACTIONS = "random-like-allactions";

    /**
     * The first VIBeS release draws test cases until every action is taken, without a limit.
     * An action that no test case of the allowed length takes would keep it drawing for ever,
     * so the generation stops after this many test cases in a row that add no action (the
     * number of attempts the random selector of VIBeS allows for one test case).
     */
    static final int MAX_REJECTED_IN_A_ROW = RandomTestCaseSelector.DEFAULT_MAX_NUMBER_TRY;

    private FamilySuites() {
    }

    /** Outcome of one generation: the test cases and why the generation ended. */
    static final class Generated {
        final List<TestCase> suite = new ArrayList<>();
        String termination = "completed";
        int rejectedTestCases;
    }

    static Generated allStates(FeaturedTransitionSystem fts, Sat4JSolverFacade solver, String id) {
        Generated result = new Generated();
        result.suite.addAll(AllStatesGenerator.generateForFts(fts, solver, id));
        return result;
    }

    static Generated allActions(FeaturedTransitionSystem fts, DimacsModel model, long seed) {
        Generated result = new Generated();
        Set<String> toCover = new HashSet<>();
        Iterator<Action> actions = fts.actions();
        while (actions.hasNext()) {
            String name = actions.next().getName();
            if (!name.startsWith("__") && !name.equals(Action.EPSILON_ACTION)) {
                toCover.add(name);
            }
        }
        int maxLength = fts.getStatesCount() + fts.getStatesCount() / 2;
        ValidWalks walks = new ValidWalks(fts, model, seed);
        int rejectedInARow = 0;
        while (!toCover.isEmpty() && !Thread.currentThread().isInterrupted()) {
            if (rejectedInARow >= MAX_REJECTED_IN_A_ROW) {
                result.termination = "uncovered actions after " + MAX_REJECTED_IN_A_ROW
                        + " rejected test cases in a row: " + new java.util.TreeSet<>(toCover);
                break;
            }
            TestCase candidate = walks.next(maxLength, RandomTestCaseSelector.DEFAULT_MAX_NUMBER_TRY);
            if (candidate == null) {
                result.termination = "no test case within the attempts; uncovered actions: "
                        + new java.util.TreeSet<>(toCover);
                break;
            }
            boolean covers = false;
            for (Transition t : candidate) {
                covers = toCover.remove(t.getAction().getName()) || covers;
            }
            if (covers) {
                result.suite.add(candidate);
                rejectedInARow = 0;
            } else {
                result.rejectedTestCases++;
                rejectedInARow++;
            }
        }
        return result;
    }

    /** Random test cases until the suite has {@code cases} test cases or {@code steps} steps (the other is 0). */
    static Generated random(FeaturedTransitionSystem fts, DimacsModel model, long seed, int cases, int steps) {
        Generated result = new Generated();
        ValidWalks walks = new ValidWalks(fts, model, seed);
        int taken = 0;
        while (!Thread.currentThread().isInterrupted()
                && (cases > 0 ? result.suite.size() < cases : taken < steps)) {
            TestCase testCase = walks.next(RandomTestCaseSelector.DEFAULT_MAX_LENGTH,
                    RandomTestCaseSelector.DEFAULT_MAX_NUMBER_TRY);
            if (testCase == null) {
                result.termination = "no test case within the attempts";
                break;
            }
            result.suite.add(testCase);
            taken += length(testCase);
        }
        return result;
    }

    /** Steps of a test case without the synthetic transitions back to the initial state. */
    static int length(TestCase testCase) {
        return V3Runner.steps(java.util.Collections.singletonList(testCase));
    }

    // ------------------------------------------------------------- suite files

    /** Writes a suite: one line per step, "test case index;source;action;target". */
    static void write(File file, List<TestCase> suite, String comment) throws IOException {
        file.getParentFile().mkdirs();
        try (PrintWriter writer = new PrintWriter(Files.newBufferedWriter(file.toPath(), StandardCharsets.UTF_8))) {
            writer.println("# " + escape(comment));
            int index = 0;
            for (TestCase testCase : suite) {
                for (Transition t : testCase) {
                    writer.println(index + ";" + escape(t.getSource().getName()) + ";"
                            + escape(t.getAction().getName()) + ";" + escape(t.getTarget().getName()));
                }
                index++;
            }
        }
    }

    /** Names contain line breaks and may contain the separator; both are written as escapes. */
    static String escape(String name) {
        return name.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r").replace(";", "\\s");
    }

    static String unescape(String text) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' && i + 1 < text.length()) {
                char next = text.charAt(++i);
                out.append(next == 'n' ? '\n' : next == 'r' ? '\r' : next == 's' ? ';' : next);
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** Reads a suite written by {@link #write} back onto the transitions of {@code fts}. */
    static List<TestCase> read(File file, FeaturedTransitionSystem fts) throws IOException {
        List<TestCase> suite = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(file.toPath(), StandardCharsets.UTF_8)) {
            String line;
            int current = -1;
            TestCase testCase = null;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("#") || line.isEmpty()) {
                    continue;
                }
                String[] parts = line.split(";", -1);
                if (parts.length != 4) {
                    throw new IOException("Malformed step in " + file + ": " + line);
                }
                int index = Integer.parseInt(parts[0]);
                if (index != current) {
                    current = index;
                    testCase = new TestCase(file.getName() + "_" + index);
                    suite.add(testCase);
                }
                Iterator<Transition> found = fts.getTransitions(unescape(parts[1]), unescape(parts[2]),
                        unescape(parts[3]));
                if (found == null || !found.hasNext()) {
                    throw new IOException("Step of " + file + " is not a transition of the model: " + line);
                }
                try {
                    testCase.enqueue(found.next());
                } catch (TransitionSystenExecutionException e) {
                    throw new IOException("Steps of " + file + " do not follow each other at: " + line, e);
                }
            }
        }
        return suite;
    }

    // -------------------------------------------------------------- projection

    /** A family-level suite specialised for one product. */
    static final class Projected {
        final List<TestCase> suite = new ArrayList<>();
        /** Abstract test cases the product can take to their end. */
        int completeTestCases;
        /** Abstract test cases of which the product cannot take the first transition. */
        int emptyTestCases;
    }

    /**
     * Cuts every abstract test case at the first transition whose feature expression the
     * configuration does not satisfy; the executable prefix is the test case of the product.
     */
    static Projected project(List<TestCase> familySuite, FeaturedTransitionSystem fts, Configuration configuration) {
        Projected result = new Projected();
        for (TestCase familyCase : familySuite) {
            TestCase prefix = new TestCase(familyCase.getId() + "_proj");
            int kept = 0;
            boolean cut = false;
            try {
                for (Transition t : familyCase) {
                    FExpression expression = fts.getFExpression(t);
                    if (expression == null || expression.assign(configuration).applySimplification().isTrue()) {
                        prefix.enqueue(t);
                        kept++;
                    } else {
                        cut = true;
                        break;
                    }
                }
            } catch (TransitionSystenExecutionException e) {
                throw new IllegalStateException("Steps of " + familyCase.getId() + " do not follow each other", e);
            }
            if (kept == 0) {
                result.emptyTestCases++;
            } else {
                result.suite.add(prefix);
                if (!cut) {
                    result.completeTestCases++;
                }
            }
        }
        return result;
    }
}
