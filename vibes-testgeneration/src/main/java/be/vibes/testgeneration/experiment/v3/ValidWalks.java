package be.vibes.testgeneration.experiment.v3;

import be.vibes.fexpression.DimacsFormatter;
import be.vibes.fexpression.DimacsModel;
import be.vibes.fexpression.FExpression;
import be.vibes.fexpression.exception.DimacsFormatException;
import be.vibes.ts.FeaturedTransitionSystem;
import be.vibes.ts.State;
import be.vibes.ts.TestCase;
import be.vibes.ts.Transition;
import be.vibes.ts.exception.TransitionSystenExecutionException;
import org.sat4j.core.VecInt;
import org.sat4j.minisat.SolverFactory;
import org.sat4j.specs.ContradictionException;
import org.sat4j.specs.ISolver;
import org.sat4j.specs.TimeoutException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Random test cases of a Featured Transition System, with the rules of the random selector
 * of VIBeS ({@code RandomTestCaseSelector} and {@code FtsRandomTestCaseSelector}): a walk
 * starts in the initial state, takes at each step one of the outgoing transitions that some
 * product can still take after the steps so far, chosen uniformly, and is a test case when
 * it returns to the initial state within the maximal length. A walk that reaches a state
 * without such a transition, or the maximal length, is dropped and another walk is tried,
 * up to a number of attempts.
 *
 * <p>The selector of VIBeS is not used itself for two reasons. When adding the feature
 * expression of one outgoing transition contradicts the steps so far, it gives up all the
 * outgoing transitions of that state that it has not examined yet, so the walk ends as if
 * the state had none; in the Soda Vending Machine no walk then takes the actions open and
 * close. And its solver facade starts a timer thread for every satisfiability question,
 * which exhausts the threads of the process over a long generation. Here a transition whose
 * feature expression contradicts the steps so far is simply not a candidate, and the
 * solver counts conflicts instead of time.
 *
 * <p>Satisfiability: the clauses of the feature model are loaded once. The clauses of each
 * distinct feature expression are added once, each extended with the negation of a fresh
 * selector variable; a set of feature expressions is then satisfiable with the feature
 * model exactly when the solver is satisfiable under the assumption of their selectors.
 */
final class ValidWalks {

    private final FeaturedTransitionSystem fts;
    private final DimacsModel model;
    private final ISolver solver;
    private final Random random;
    private final Map<String, Integer> selectors = new HashMap<>();
    private int nextVariable;
    private int counter;

    ValidWalks(FeaturedTransitionSystem fts, DimacsModel model, long seed) {
        this.fts = fts;
        this.model = model;
        this.random = new Random(seed);
        this.solver = SolverFactory.newDefault();
        this.solver.setTimeoutOnConflicts(Integer.MAX_VALUE);
        // Room for one selector per transition on top of the feature variables.
        this.nextVariable = model.getFeaturesCount() + 1;
        this.solver.newVar(model.getFeaturesCount() + fts.getTransitionsCount() + 1);
        try {
            for (int[] clause : model.getDimacsFD()) {
                solver.addClause(new VecInt(clause));
            }
        } catch (ContradictionException e) {
            throw new IllegalStateException("The feature model has no product", e);
        }
    }

    /** A test case, or null when none of the attempts returned to the initial state. */
    TestCase next(int maxLength, int maxAttempts) {
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            if (Thread.currentThread().isInterrupted()) {
                return null;
            }
            TestCase testCase = attempt(maxLength);
            if (testCase != null) {
                return testCase;
            }
        }
        return null;
    }

    private TestCase attempt(int maxLength) {
        State initial = fts.getInitialState();
        TestCase testCase = new TestCase("random" + (counter++));
        VecInt assumptions = new VecInt();
        State current = initial;
        int length = 0;
        try {
            do {
                List<Transition> candidates = new ArrayList<>();
                List<Integer> candidateSelectors = new ArrayList<>();
                Iterator<Transition> outgoing = fts.getOutgoing(current);
                while (outgoing.hasNext()) {
                    Transition transition = outgoing.next();
                    int selector = selector(fts.getFExpression(transition));
                    if (selector == 0) {
                        candidates.add(transition);
                        candidateSelectors.add(0);
                        continue;
                    }
                    assumptions.push(selector);
                    boolean satisfiable = solver.isSatisfiable(assumptions);
                    assumptions.pop();
                    if (satisfiable) {
                        candidates.add(transition);
                        candidateSelectors.add(selector);
                    }
                }
                if (candidates.isEmpty()) {
                    return null;
                }
                int choice = random.nextInt(candidates.size());
                Transition taken = candidates.get(choice);
                testCase.enqueue(taken);
                if (candidateSelectors.get(choice) != 0 && !assumptions.contains(candidateSelectors.get(choice))) {
                    assumptions.push(candidateSelectors.get(choice));
                }
                current = taken.getTarget();
                length++;
            } while (!current.equals(initial) && length < maxLength);
        } catch (TimeoutException | TransitionSystenExecutionException e) {
            throw new IllegalStateException("Random walk failed", e);
        }
        return current.equals(initial) ? testCase : null;
    }

    /** The selector variable of a feature expression; 0 for an expression that is always true. */
    private int selector(FExpression expression) {
        if (expression == null || expression.isTrue()) {
            return 0;
        }
        String key = expression.toString();
        Integer known = selectors.get(key);
        if (known != null) {
            return known;
        }
        int selector = nextVariable++;
        try {
            for (int[] clause : DimacsFormatter.format(expression, model.getFeatureMapping())) {
                int[] extended = java.util.Arrays.copyOf(clause, clause.length + 1);
                extended[clause.length] = -selector;
                solver.addClause(new VecInt(extended));
            }
        } catch (DimacsFormatException | ContradictionException e) {
            throw new IllegalStateException("Feature expression cannot be given to the solver: " + key, e);
        }
        selectors.put(key, selector);
        return selector;
    }
}
