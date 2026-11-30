package be.vibes.testgeneration.experiment.v3;

import be.vibes.fexpression.DimacsModel;
import be.vibes.fexpression.configuration.Configuration;
import be.vibes.solver.Sat4JSolverFacade;
import be.vibes.testgeneration.conversion.MxeToFtsConverter;
import be.vibes.testgeneration.coverage.RandomBaselineGenerator;
import be.vibes.testgeneration.coverage.StateCoverageGenerator;
import be.vibes.testgeneration.coverage.TransitionCoverageGenerator;
import be.vibes.testgeneration.coverage.TransitionPairCoverageGenerator;
import be.vibes.testgeneration.experiment.MetricsCollector;
import be.vibes.testgeneration.experiment.SamplesConfigurationLoader;
import be.vibes.testgeneration.experiment.TestExecution;
import be.vibes.testgeneration.experiment.v3.ProductList.Product;
import be.vibes.testgeneration.graph.EulerianBalancer;
import be.vibes.testgeneration.graph.InitialSccFilter;
import be.vibes.testgeneration.mutation.ActionExchange;
import be.vibes.testgeneration.mutation.FaultDetector;
import be.vibes.testgeneration.mutation.StateMissing;
import be.vibes.testgeneration.mutation.TransitionDestinationExchange;
import be.vibes.testgeneration.mutation.TransitionMissing;
import be.vibes.testgeneration.product.FExpressionPreservingProjection;
import be.vibes.ts.FeaturedTransitionSystem;
import be.vibes.ts.State;
import be.vibes.ts.TestCase;
import be.vibes.ts.Transition;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The experiments of the state-based study, one task per Java process.
 *
 * <pre>
 * V3Runner family   &lt;SPL&gt;   one family-level generator on the Featured Transition System
 * V3Runner rq1      &lt;SPL&gt;   cost of the product-level suites and of the random suites
 * V3Runner randomcoverage &lt;SPL&gt;  random suites grown until they reach a coverage criterion
 * V3Runner mutation &lt;SPL&gt;   every suite against every mutant of every product
 * V3Runner familycheck &lt;SPL&gt;  every stored family-level test case checked against the feature model
 * V3Runner papermap &lt;SPL&gt;   the products of the earlier runs as products of the list
 * </pre>
 *
 * <p>Products come from the list of {@link ProductList} and are identified by its
 * identifiers in every record. Environment: {@code OUT_DIR}; {@code runID};
 * {@code SHARD}, {@code FIRST_PRODUCT}, {@code LAST_PRODUCT} (positions in the list, from 1,
 * both included); {@code SEEDS} (product-level random suites per budget, default 100);
 * {@code WARM_REPEATS} (unrecorded repetitions of a product before the recorded one);
 * {@code FAMILY_DIR} (the stored family-level suites); for the task family
 * {@code FAMILY_GENERATOR}, {@code SEED_FIRST}, {@code SEED_LAST},
 * {@code FAMILY_TIMEOUT_MINUTES} (default 120).
 */
public final class V3Runner {

    private static final String[][] SUBJECTS = {
            // name, folder, abbreviation, sampled in the earlier runs
            {"SVM", "SodaVendingMachine", "SVM", "no"},
            {"eMail", "eMail", "eM", "no"},
            {"Elevator", "Elevator", "El", "no"},
            {"BankAccountv2", "BankAccountv2", "BAv2", "no"},
            {"StudentAttendanceSystem", "StudentAttendanceSystem", "SAS", "no"},
            {"Syngovia", "Syngovia", "Svia", "yes"},
            {"Tesla", "Tesla", "Te", "yes"},
            {"HockertyShirts", "HockertyShirts", "HS", "yes"},
    };

    private static final String[] LEVELS = {"state", "transition", "pair"};
    private static final String[] OPERATORS = {"TransitionMissing", "ActionExchange", "StateMissing",
            "TransitionDestinationExchange"};

    private static final File OUT = new File(System.getenv().getOrDefault("OUT_DIR", "results-v3"));
    private static final int RUN_ID = intEnv("runID", 1);
    private static final String SHARD = System.getenv().getOrDefault("SHARD", "00");
    private static final int FIRST = intEnv("FIRST_PRODUCT", 1);
    private static final int LAST = intEnv("LAST_PRODUCT", Integer.MAX_VALUE);
    private static final int SEEDS = intEnv("SEEDS", 100);
    private static final int WARM_REPEATS = intEnv("WARM_REPEATS", 0);
    private static final int MAX_STEPS_MULTIPLIER = intEnv("RANDOM_MAX_STEPS_MULTIPLIER", 2);
    private static final String FEATURE_MODEL = System.getenv().getOrDefault("FEATURE_MODEL", "corrected");
    /**
     * With the corrected feature model the budget of a random suite is counted in the steps a
     * test framework takes; with "earlier" everything is as in the earlier runs, where the
     * synthetic transitions back to the initial state count against the budget.
     */
    private static final boolean REAL_STEP_BUDGET = !FEATURE_MODEL.equals("earlier");
    private static final int UNTIL_SEEDS = intEnv("UNTIL_SEEDS", 100);
    private static final int UNTIL_MAX_FACTOR = intEnv("UNTIL_MAX_FACTOR", 50);
    private static final int LONG_SUITE_STEPS = intEnv("LONG_SUITE_STEPS", 100_000);

    private final String name;
    private final String folder;
    private final String abbreviation;
    private final boolean sampledBefore;
    private final FeaturedTransitionSystem fts;

    private V3Runner(String[] subject) throws Exception {
        this.name = subject[0];
        this.folder = subject[1];
        this.abbreviation = subject[2];
        this.sampledBefore = subject[3].equals("yes");
        this.fts = new MxeToFtsConverter().convert(resource("cases/" + folder + "/" + abbreviation + "_ESGFx.mxe"));
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("USAGE: V3Runner <family|familycheck|rq1|randomcoverage|mutation|papermap> <SPL>");
            System.exit(2);
        }
        String[] subject = null;
        for (String[] candidate : SUBJECTS) {
            if (candidate[0].equals(args[1])) {
                subject = candidate;
            }
        }
        if (subject == null) {
            throw new IllegalArgumentException("Unknown software product line: " + args[1]);
        }
        V3Runner runner = new V3Runner(subject);
        switch (args[0]) {
            case "family":
                runner.family();
                break;
            case "rq1":
                runner.rq1();
                break;
            case "mutation":
                runner.mutation();
                break;
            case "papermap":
                runner.paperMap();
                break;
            case "randomcoverage":
                runner.randomCoverage();
                break;
            case "pipeline":
                runner.pipeline();
                break;
            case "familycheck":
                runner.familyCheck();
                break;
            default:
                throw new IllegalArgumentException("Unknown task: " + args[0]);
        }
        // A generation that ran out of time leaves its thread behind.
        System.exit(0);
    }

    // =================================================================== RQ1

    private static final String RQ1_HEADER = "RunID;SPL;Product;Level;States;Transitions;TestCases;Steps;"
            + "StepsWithoutRepeats;CompletedTestCases;StateCoverage(%);TransitionCoverage(%);PairCoverage(%);"
            + "Projection(us);Generation(us);PairGraph(us);Balancing(us);EulerCycle(us);Translation(us);"
            + "Execution(us);GenerationPeakAboveStart(kB);ExecutionPeakAboveStart(kB)";
    private static final String RQ1_RANDOM_HEADER = "RunID;SPL;Product;Budget;BudgetSteps;Seed;TestCases;Steps;"
            + "AbortedWalks;Generation(us);Execution(us);PeakAboveStartOfBudget(kB)";
    private static final String PRODUCTS_HEADER = "SPL;Product;Features;ProjectedStates;ProjectedTransitions;"
            + "States;Transitions;StatesWithTwoTransitionsOfOneAction;InitialState";

    private void rq1() throws Exception {
        List<Product> products = ProductList.load(productsResource());
        File folderOut = new File(OUT, "rq1");
        String tag = name + "_run" + RUN_ID + "_shard" + SHARD;
        int handled = 0;
        int failed = 0;
        int first = Math.max(1, FIRST);
        int last = Math.min(products.size(), LAST);
        try (PrintWriter rows = Records.open(new File(folderOut, "rq1_" + tag + ".csv"), RQ1_HEADER);
             PrintWriter random = Records.open(new File(folderOut, "rq1-random_" + tag + ".csv.gz"),
                     RQ1_RANDOM_HEADER);
             PrintWriter productRows = RUN_ID == 1
                     ? Records.open(new File(folderOut, "products_" + name + "_shard" + SHARD + ".csv"),
                     PRODUCTS_HEADER) : null) {
            for (int position = first; position <= last; position++) {
                Product product = products.get(position - 1);
                try {
                    for (int repeat = 0; repeat < WARM_REPEATS; repeat++) {
                        rq1Product(product, null, null, null);
                    }
                    rq1Product(product, rows, random, productRows);
                    handled++;
                } catch (Exception | OutOfMemoryError e) {
                    failed++;
                    System.err.println("FAILED " + name + " " + product.id + ": " + e);
                    e.printStackTrace();
                }
                rows.flush();
            }
        }
        Records.writeJvmRow(OUT, "rq1", name, RUN_ID, SHARD, first, last, handled, failed,
                "seeds=" + SEEDS + " warmRepeats=" + WARM_REPEATS);
        if (failed > 0) {
            System.exit(1);
        }
    }

    private void rq1Product(Product product, PrintWriter rows, PrintWriter random, PrintWriter productRows) {
        long p0 = System.nanoTime();
        FeaturedTransitionSystem projected = FExpressionPreservingProjection.project(fts, product.configuration);
        FeaturedTransitionSystem repaired = InitialSccFilter.keepInitialScc(projected);
        long projection = System.nanoTime() - p0;

        if (productRows != null) {
            productRows.println(name + ";" + product.id + ";" + product.featureSet() + ";"
                    + projected.getStatesCount() + ";" + projected.getTransitionsCount() + ";"
                    + repaired.getStatesCount() + ";" + repaired.getTransitionsCount() + ";"
                    + statesWithRepeatedAction(repaired) + ";" + repaired.getInitialState().getName());
        }
        int[] budgets = new int[LEVELS.length];
        for (int level = 0; level < LEVELS.length; level++) {
            String id = name + "_" + product.id + "_" + LEVELS[level];
            TransitionPairCoverageGenerator.Timings timings = new TransitionPairCoverageGenerator.Timings();
            long memory = Records.startMemory();
            long g0 = System.nanoTime();
            List<TestCase> suite;
            if (level == 0) {
                suite = StateCoverageGenerator.generateForProduct(repaired, id);
            } else if (level == 1) {
                suite = TransitionCoverageGenerator.generateForProduct(repaired, id);
            } else {
                suite = TransitionPairCoverageGenerator.generateForProduct(repaired, id, timings);
            }
            long generation = System.nanoTime() - g0;
            long generationPeak = Records.peakAboveStartKb(memory);

            memory = Records.startMemory();
            long e0 = System.nanoTime();
            TestExecution.SuiteExecutionResult execution = TestExecution.executeSuite(suite, repaired);
            long executionTime = System.nanoTime() - e0;
            long executionPeak = Records.peakAboveStartKb(memory);

            budgets[level] = Math.max(1, steps(suite));
            if (rows != null) {
                String coverage = RUN_ID == 1
                        ? Records.percent(MetricsCollector.stateCoveragePercentageOfSuite(repaired, suite) * 100) + ";"
                        + Records.percent(MetricsCollector.transitionCoveragePercentageOfSuite(repaired, suite) * 100)
                        + ";" + Records.percent(MetricsCollector.pairCoveragePercentageOfSuite(repaired, suite) * 100)
                        : ";;";
                rows.println(RUN_ID + ";" + name + ";" + product.id + ";" + LEVELS[level] + ";"
                        + repaired.getStatesCount() + ";" + repaired.getTransitionsCount() + ";" + suite.size() + ";"
                        + execution.getTotalRealTransitions() + ";" + MetricsCollector.totalSuiteTransitions(suite)
                        + ";" + execution.getCompletedTestCases() + ";" + coverage + ";" + Records.us(projection)
                        + ";" + Records.us(generation) + ";"
                        + (level == 2 ? Records.us(timings.pairGraphConstructionNanos) + ";"
                        + Records.us(timings.balancingNanos) + ";" + Records.us(timings.hierholzerEulerNanos) + ";"
                        + Records.us(timings.translationAndDedupeNanos) : ";;;")
                        + ";" + Records.us(executionTime) + ";" + generationPeak + ";" + executionPeak);
            }
        }
        int maxSteps = RandomBaselineGenerator.modelRelativeMaxSteps(repaired.getTransitionsCount(),
                MAX_STEPS_MULTIPLIER);
        for (int level = 0; level < LEVELS.length; level++) {
            String[] lines = new String[SEEDS];
            long memory = Records.startMemory();
            for (int seed = 0; seed < SEEDS; seed++) {
                long g0 = System.nanoTime();
                RandomBaselineGenerator.Result result = RandomBaselineGenerator.generate(repaired,
                        name + "_" + product.id + "_rb_" + LEVELS[level], budgets[level], maxSteps, seed, REAL_STEP_BUDGET);
                long generation = System.nanoTime() - g0;
                long e0 = System.nanoTime();
                TestExecution.SuiteExecutionResult execution = TestExecution.executeSuite(result.getSuite(), repaired);
                long executionTime = System.nanoTime() - e0;
                lines[seed] = RUN_ID + ";" + name + ";" + product.id + ";" + LEVELS[level] + ";" + budgets[level]
                        + ";" + seed + ";" + result.getSuite().size() + ";" + execution.getTotalRealTransitions()
                        + ";" + result.getAbortedWalks() + ";" + Records.us(generation) + ";"
                        + Records.us(executionTime);
            }
            long peak = Records.peakAboveStartKb(memory);
            if (random != null) {
                for (String line : lines) {
                    random.println(line + ";" + peak);
                }
            }
        }
    }

    // ============================================================== mutation

    private static final String MUTANTS_HEADER = "SPL;Product;Operator;Index;Mutant;StatesWithTwoTransitionsOfOneAction";
    private static final String SUITES_HEADER = "SPL;Product;Suite;Budget;Seed;TestCases;Steps;CompletedTestCases;"
            + "StateCoverage(%);TransitionCoverage(%);PairCoverage(%);AbortedWalks;BudgetStepsOrOutcome;"
            + "FamilyTestCases;FamilyCompleteTestCases;FamilyEmptyTestCases";
    private static final String KILLS_HEADER = "SPL;Product;Suite;Budget;Seed;Operator;Mutants;Killed;KilledMutants";

    private void mutation() throws Exception {
        List<Product> products = ProductList.load(productsResource());
        File folderOut = new File(OUT, "mutation");
        String tag = name + "_shard" + SHARD;
        int first = Math.max(1, FIRST);
        int last = Math.min(products.size(), LAST);
        int handled = 0;
        int failed = 0;

        ActionExchange actionExchange = new ActionExchange(solver());
        TransitionDestinationExchange destinationExchange = new TransitionDestinationExchange(solver());
        Map<String, List<TestCase>> familySuites = loadFamilySuites();

        try (PrintWriter mutantRows = Records.open(new File(folderOut, "mutants_" + tag + ".csv.gz"), MUTANTS_HEADER);
             PrintWriter suiteRows = Records.open(new File(folderOut, "suites_" + tag + ".csv.gz"), SUITES_HEADER);
             PrintWriter killRows = Records.open(new File(folderOut, "kills_" + tag + ".csv.gz"), KILLS_HEADER)) {
            for (int position = first; position <= last; position++) {
                Product product = products.get(position - 1);
                try {
                    mutationProduct(product, actionExchange, destinationExchange, familySuites, mutantRows,
                            suiteRows, killRows);
                    handled++;
                } catch (Exception | OutOfMemoryError e) {
                    failed++;
                    System.err.println("FAILED " + name + " " + product.id + ": " + e);
                    e.printStackTrace();
                }
                mutantRows.flush();
                suiteRows.flush();
                killRows.flush();
            }
        }
        Records.writeJvmRow(OUT, "mutation", name, RUN_ID, SHARD, first, last, handled, failed,
                "seeds=" + SEEDS + " familySuites=" + familySuites.size() + " featureModel=" + FEATURE_MODEL);
        if (failed > 0) {
            System.exit(1);
        }
    }

    private void mutationProduct(Product product, ActionExchange actionExchange,
                                 TransitionDestinationExchange destinationExchange,
                                 Map<String, List<TestCase>> familySuites, PrintWriter mutantRows,
                                 PrintWriter suiteRows, PrintWriter killRows) {
        FeaturedTransitionSystem repaired = InitialSccFilter.keepInitialScc(
                FExpressionPreservingProjection.project(fts, product.configuration));

        TransitionMissing transitionMissing = new TransitionMissing();
        transitionMissing.generateMutants(repaired);
        actionExchange.generateMutants(repaired);
        StateMissing stateMissing = new StateMissing();
        stateMissing.generateMutants(repaired);
        destinationExchange.generateMutants(repaired);
        List<Map<String, FeaturedTransitionSystem>> mutants = new ArrayList<>();
        mutants.add(realMutants(transitionMissing.getMutants()));
        mutants.add(realMutants(actionExchange.getMutants()));
        mutants.add(realMutants(stateMissing.getMutants()));
        mutants.add(realMutants(destinationExchange.getMutants()));
        for (int operator = 0; operator < OPERATORS.length; operator++) {
            int index = 0;
            for (Map.Entry<String, FeaturedTransitionSystem> mutant : mutants.get(operator).entrySet()) {
                mutantRows.println(name + ";" + product.id + ";" + OPERATORS[operator] + ";" + index++ + ";"
                        + FamilySuites.escape(mutant.getKey()) + ";" + statesWithRepeatedAction(mutant.getValue()));
            }
        }
        String prefix = name + ";" + product.id + ";";

        int[] budgets = new int[LEVELS.length];
        for (int level = 0; level < LEVELS.length; level++) {
            String id = name + "_" + product.id + "_" + LEVELS[level];
            List<TestCase> suite = level == 0 ? StateCoverageGenerator.generateForProduct(repaired, id)
                    : level == 1 ? TransitionCoverageGenerator.generateForProduct(repaired, id)
                    : TransitionPairCoverageGenerator.generateForProduct(repaired, id, null);
            budgets[level] = Math.max(1, steps(suite));
            record(prefix + LEVELS[level] + ";;", suite, repaired, mutants, suiteRows, killRows, ";;;;");
        }
        int maxSteps = RandomBaselineGenerator.modelRelativeMaxSteps(repaired.getTransitionsCount(),
                MAX_STEPS_MULTIPLIER);
        for (int level = 0; level < LEVELS.length; level++) {
            for (int seed = 0; seed < SEEDS; seed++) {
                RandomBaselineGenerator.Result result = RandomBaselineGenerator.generate(repaired,
                        name + "_" + product.id + "_rb_" + LEVELS[level], budgets[level], maxSteps, seed, REAL_STEP_BUDGET);
                record(prefix + "random;" + LEVELS[level] + ";" + seed, result.getSuite(), repaired, mutants,
                        suiteRows, killRows, result.getAbortedWalks() + ";" + budgets[level] + ";;;");
            }
        }
        // Random suites grown until they reach the coverage of the level. A suite longer than
        // UNTIL_MAX_FACTOR times the product-level suite of that level is recorded but not run
        // against the mutants.
        // Here the suite is grown to at most UNTIL_MAX_FACTOR times the steps of the
        // product-level suite of the level; a seed that needs more is recorded as not reached
        // within that length and is not run against the mutants. How long random needs
        // without this bound is measured by the task randomcoverage.
        Targets targets = new Targets(repaired);
        for (int level = 0; level < LEVELS.length; level++) {
            long limit = (long) UNTIL_MAX_FACTOR * budgets[level];
            for (int seed = 0; seed < UNTIL_SEEDS; seed++) {
                Grown grown = growUntilCoverage(repaired, targets, name + "_" + product.id + "_ru_" + LEVELS[level],
                        level, seed, maxSteps, limit);
                if (grown.reached) {
                    record(prefix + "random-until;" + LEVELS[level] + ";" + seed, grown.suite, repaired, mutants,
                            suiteRows, killRows, ";reached;;;");
                } else {
                    suiteRows.println(prefix + "random-until;" + LEVELS[level] + ";" + seed + ";;;;;;;;not reached within "
                            + limit + " steps;;;");
                }
            }
        }
        for (Map.Entry<String, List<TestCase>> family : familySuites.entrySet()) {
            FamilySuites.Projected projectedSuite = FamilySuites.project(family.getValue(), fts,
                    product.configuration);
            // The key is "generator" or "generator;seed".
            String[] key = family.getKey().split(";", -1);
            record(prefix + "family-" + key[0] + ";;" + (key.length > 1 ? key[1] : ""), projectedSuite.suite,
                    repaired, mutants, suiteRows, killRows, ";;" + family.getValue().size() + ";"
                            + projectedSuite.completeTestCases + ";" + projectedSuite.emptyTestCases);
        }
    }

    /** One row for the suite and one row per operator with the mutants it kills. */
    private void record(String suiteKey, List<TestCase> suite, FeaturedTransitionSystem repaired,
                        List<Map<String, FeaturedTransitionSystem>> mutants, PrintWriter suiteRows,
                        PrintWriter killRows, String extra) {
        TestExecution.SuiteExecutionResult execution = TestExecution.executeSuite(suite, repaired);
        suiteRows.println(suiteKey + ";" + suite.size() + ";" + execution.getTotalRealTransitions() + ";"
                + execution.getCompletedTestCases() + ";"
                + Records.percent(MetricsCollector.stateCoveragePercentageOfSuite(repaired, suite) * 100) + ";"
                + Records.percent(MetricsCollector.transitionCoveragePercentageOfSuite(repaired, suite) * 100) + ";"
                + Records.percent(MetricsCollector.pairCoveragePercentageOfSuite(repaired, suite) * 100) + ";"
                + extra);
        if (mutants == null) {
            return;
        }
        for (int operator = 0; operator < OPERATORS.length; operator++) {
            Map<String, FeaturedTransitionSystem> operatorMutants = mutants.get(operator);
            Set<String> survivors = new HashSet<>(
                    FaultDetector.scoreSuiteDynamic(suite, operatorMutants).getSurvivors());
            StringBuilder killed = new StringBuilder();
            int count = 0;
            int index = 0;
            for (String key : operatorMutants.keySet()) {
                if (!survivors.contains(key)) {
                    killed.append(count == 0 ? "" : " ").append(index);
                    count++;
                }
                index++;
            }
            killRows.println(suiteKey + ";" + OPERATORS[operator] + ";" + operatorMutants.size() + ";" + count + ";"
                    + killed);
        }
    }

    private static Map<String, FeaturedTransitionSystem> realMutants(Map<String, FeaturedTransitionSystem> raw) {
        Map<String, FeaturedTransitionSystem> out = new LinkedHashMap<>();
        for (Map.Entry<String, FeaturedTransitionSystem> entry : raw.entrySet()) {
            String key = entry.getKey();
            if (!key.contains("__end__") && !key.contains(EulerianBalancer.SYNTHETIC_ACTION_PREFIX)
                    && !key.contains(EulerianBalancer.DUPLICATE_ACTION_INFIX)) {
                out.put(key, entry.getValue());
            }
        }
        return out;
    }

    /** The stored family-level suites of this line: "generator" or "generator;seed" to test cases. */
    private Map<String, List<TestCase>> loadFamilySuites() throws IOException {
        Map<String, List<TestCase>> suites = new LinkedHashMap<>();
        String directory = System.getenv("FAMILY_DIR");
        if (directory == null || directory.isEmpty()) {
            return suites;
        }
        File[] files = new File(directory).listFiles();
        if (files == null) {
            throw new IOException("FAMILY_DIR is not a folder: " + directory);
        }
        Arrays.sort(files);
        for (File file : files) {
            String fileName = file.getName();
            if (!fileName.startsWith(name + "_") || !fileName.endsWith(".suite")) {
                continue;
            }
            String rest = fileName.substring(name.length() + 1, fileName.length() - ".suite".length());
            int seedAt = rest.lastIndexOf("_seed");
            String key = seedAt < 0 ? rest : rest.substring(0, seedAt) + ";" + rest.substring(seedAt + 5);
            suites.put(key, FamilySuites.read(file, fts));
        }
        return suites;
    }

    // ================================================================ family

    private static final String FAMILY_HEADER = "SPL;Generator;Seed;RunID;BudgetTestCases;BudgetSteps;TestCases;"
            + "Steps;RejectedTestCases;Time(ms);PeakAboveStart(kB);Termination";

    private void family() throws Exception {
        String generator = System.getenv().getOrDefault("FAMILY_GENERATOR", FamilySuites.ALL_STATES);
        int seedFirst = intEnv("SEED_FIRST", 0);
        int seedLast = generator.equals(FamilySuites.ALL_STATES) ? seedFirst : intEnv("SEED_LAST", seedFirst);
        long budgetMs = TimeUnit.MINUTES.toMillis(intEnv("FAMILY_TIMEOUT_MINUTES", 120));
        File familyDir = new File(System.getenv().getOrDefault("FAMILY_DIR", new File(OUT, "family").getPath()));
        familyDir.mkdirs();

        int budgetCases = 0;
        int budgetSteps = 0;
        boolean likeAllActions = generator.equals(FamilySuites.RANDOM_LIKE_ALL_ACTIONS);
        if (generator.startsWith("random") && !likeAllActions) {
            File reference = new File(familyDir, name + "_" + FamilySuites.ALL_STATES + ".suite");
            int referenceCases = intEnv("FAMILY_RANDOM_TEST_CASES", -1);
            int referenceSteps = intEnv("FAMILY_RANDOM_STEPS", -1);
            if (referenceCases < 0 || referenceSteps < 0) {
                if (!reference.exists()) {
                    writeFamilyRow(generator, "", 0, 0, null, 0, 0, "no-reference-suite");
                    return;
                }
                List<TestCase> allStates = FamilySuites.read(reference, fts);
                referenceCases = allStates.size();
                referenceSteps = steps(allStates);
            }
            budgetCases = generator.equals(FamilySuites.RANDOM_CASES) ? referenceCases : 0;
            budgetSteps = generator.equals(FamilySuites.RANDOM_ACTIONS) ? referenceSteps : 0;
            if (budgetCases + budgetSteps == 0) {
                writeFamilyRow(generator, "", 0, 0, null, 0, 0, "empty-reference-suite");
                return;
            }
        }
        ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "family-generation");
            thread.setDaemon(true);
            return thread;
        });
        long deadline = System.currentTimeMillis() + budgetMs;
        for (int seed = seedFirst; seed <= seedLast; seed++) {
            final long currentSeed = seed;
            if (likeAllActions) {
                // The budget of seed s is the number of steps of the all-actions suite of seed s.
                File reference = new File(familyDir, name + "_" + FamilySuites.ALL_ACTIONS + "_seed" + seed
                        + ".suite");
                if (!reference.exists()) {
                    writeFamilyRow(generator, String.valueOf(seed), 0, 0, null, 0, 0, "no-reference-suite");
                    continue;
                }
                budgetSteps = steps(FamilySuites.read(reference, fts));
                if (budgetSteps == 0) {
                    writeFamilyRow(generator, String.valueOf(seed), 0, 0, null, 0, 0, "empty-reference-suite");
                    continue;
                }
            }
            final int cases = budgetCases;
            final int stepBudget = budgetSteps;
            String seedText = generator.equals(FamilySuites.ALL_STATES) ? "" : String.valueOf(seed);
            long memory = Records.startMemory();
            long t0 = System.nanoTime();
            Future<FamilySuites.Generated> future = executor.submit(() -> {
                switch (generator) {
                    case FamilySuites.ALL_STATES:
                        return FamilySuites.allStates(fts, solver(), name + "_family");
                    case FamilySuites.ALL_ACTIONS:
                        return FamilySuites.allActions(fts, dimacsModel(), currentSeed);
                    case FamilySuites.RANDOM_CASES:
                    case FamilySuites.RANDOM_ACTIONS:
                    case FamilySuites.RANDOM_LIKE_ALL_ACTIONS:
                        return FamilySuites.random(fts, dimacsModel(), currentSeed, cases, stepBudget);
                    default:
                        throw new IllegalArgumentException("Unknown family-level generator: " + generator);
                }
            });
            FamilySuites.Generated generated = null;
            String termination;
            try {
                generated = future.get(Math.max(1, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS);
                termination = generated.termination;
            } catch (TimeoutException e) {
                future.cancel(true);
                termination = "timeout";
            } catch (java.util.concurrent.ExecutionException e) {
                Throwable cause = e.getCause();
                termination = cause instanceof OutOfMemoryError ? "out-of-memory"
                        : "exception: " + cause.getClass().getSimpleName();
                cause.printStackTrace();
            }
            long time = System.nanoTime() - t0;
            long peak = Records.peakAboveStartKb(memory);
            writeFamilyRow(generator, seedText, budgetCases, budgetSteps, generated, time, peak, termination);
            if (generated != null && RUN_ID == 1) {
                FamilySuites.write(new File(familyDir, name + "_" + generator
                                + (seedText.isEmpty() ? "" : "_seed" + seedText) + ".suite"), generated.suite,
                        name + " " + generator + " seed " + seedText + " termination " + termination);
            }
            if (generated == null) {
                // The abandoned generation still runs; nothing more is measured in this process.
                break;
            }
        }
        Records.writeJvmRow(OUT, "family-" + generator, name, RUN_ID, SHARD, seedFirst, seedLast, 0, 0,
                "timeoutMinutes=" + intEnv("FAMILY_TIMEOUT_MINUTES", 120) + " featureModel=" + FEATURE_MODEL);
    }

    private void writeFamilyRow(String generator, String seed, int budgetCases, int budgetSteps,
                                FamilySuites.Generated generated, long nanos, long peakKb, String termination)
            throws IOException {
        // One file per generator and run: the generators of a line run side by side.
        try (PrintWriter rows = Records.open(new File(new File(OUT, "family"), "family_" + name + "_" + generator
                + "_run" + RUN_ID + ".csv"), FAMILY_HEADER)) {
            rows.println(name + ";" + generator + ";" + seed + ";" + RUN_ID + ";" + budgetCases + ";" + budgetSteps
                    + ";" + (generated == null ? "" : generated.suite.size()) + ";"
                    + (generated == null ? "" : steps(generated.suite)) + ";"
                    + (generated == null ? "" : generated.rejectedTestCases) + ";"
                    + String.format(Locale.ROOT, "%.3f", nanos / 1_000_000.0) + ";" + peakKb + ";"
                    + FamilySuites.escape(termination));
        }
    }

    // ============================================================== pipeline

    /**
     * The whole pipeline for the products of the range, timed as one block per level:
     * projection, generation and execution of every product, with nothing measured in between.
     * WARM_REPEATS unrecorded passes come first.
     */
    private void pipeline() throws Exception {
        List<Product> products = ProductList.load(productsResource());
        int first = Math.max(1, FIRST);
        int last = Math.min(products.size(), LAST);
        try (PrintWriter rows = Records.open(new File(new File(OUT, "pipeline"), "pipeline_" + name + "_shard"
                + SHARD + ".csv"), "RunID;SPL;Level;FirstProduct;LastProduct;Products;TestCases;Steps;Elapsed(ms)")) {
            for (int pass = 0; pass <= WARM_REPEATS; pass++) {
                for (int level = 0; level < LEVELS.length; level++) {
                    long cases = 0;
                    long taken = 0;
                    long t0 = System.nanoTime();
                    for (int position = first; position <= last; position++) {
                        Product product = products.get(position - 1);
                        FeaturedTransitionSystem repaired = InitialSccFilter.keepInitialScc(
                                FExpressionPreservingProjection.project(fts, product.configuration));
                        String id = name + "_" + product.id + "_" + LEVELS[level];
                        List<TestCase> suite = level == 0 ? StateCoverageGenerator.generateForProduct(repaired, id)
                                : level == 1 ? TransitionCoverageGenerator.generateForProduct(repaired, id)
                                : TransitionPairCoverageGenerator.generateForProduct(repaired, id, null);
                        taken += TestExecution.executeSuite(suite, repaired).getTotalRealTransitions();
                        cases += suite.size();
                    }
                    long elapsed = System.nanoTime() - t0;
                    if (pass == WARM_REPEATS) {
                        rows.println(RUN_ID + ";" + name + ";" + LEVELS[level] + ";" + first + ";" + last + ";"
                                + (last - first + 1) + ";" + cases + ";" + taken + ";"
                                + String.format(Locale.ROOT, "%.3f", elapsed / 1_000_000.0));
                    }
                }
            }
        }
        Records.writeJvmRow(OUT, "pipeline", name, RUN_ID, SHARD, first, last, last - first + 1, 0,
                "warmRepeats=" + WARM_REPEATS);
    }

    // ======================================================= random to coverage

    private static final String RANDOM_COVERAGE_HEADER = "SPL;Product;Criterion;Seed;Reached;TestCases;Steps;"
            + "AbortedWalks;StepLimit;Repeat;Generation(us);Execution(us)";

    /**
     * How long a random suite must grow to reach all-states, all-transitions and
     * all-transition-pairs coverage of the product-level model. The random generator gives,
     * for one seed, the same walks whatever the budget, so a suite for a larger budget starts
     * with the suite for a smaller one; the budget is doubled until the suite reaches the
     * criterion or the step limit, and the shortest prefix that reaches it is the result. The
     * step limit is min(5 |T|^3, 2,000,000) steps for a model with |T| transitions. The prefix
     * is then generated and executed {@code REPEATS} times (default 11) for its times.
     */
    private void randomCoverage() throws Exception {
        List<Product> products = ProductList.load(productsResource());
        int first = Math.max(1, FIRST);
        int last = Math.min(products.size(), LAST);
        int repeats = intEnv("REPEATS", 11);
        int handled = 0;
        int failed = 0;
        try (PrintWriter rows = Records.open(new File(new File(OUT, "randomcoverage"),
                "random-coverage_" + name + "_shard" + SHARD + ".csv.gz"), RANDOM_COVERAGE_HEADER)) {
            for (int position = first; position <= last; position++) {
                Product product = products.get(position - 1);
                try {
                    FeaturedTransitionSystem repaired = InitialSccFilter.keepInitialScc(
                            FExpressionPreservingProjection.project(fts, product.configuration));
                    int transitions = repaired.getTransitionsCount();
                    int maxSteps = RandomBaselineGenerator.modelRelativeMaxSteps(transitions, MAX_STEPS_MULTIPLIER);
                    long limit = Math.min(5L * transitions * transitions * transitions, 2_000_000L);
                    String id = name + "_" + product.id + "_rc";
                    Targets targets = new Targets(repaired);
                    for (int seed = 0; seed < SEEDS; seed++) {
                        for (int level = 0; level < LEVELS.length; level++) {
                            Grown grown = growUntilCoverage(repaired, targets, id, level, seed, maxSteps, limit);
                            boolean reached = grown.reached;
                            List<TestCase> prefix = grown.suite;
                            int cases = prefix.size();
                            int prefixSteps = Math.max(1, REAL_STEP_BUDGET ? steps(prefix) : allSteps(prefix));
                            // A suite of more than LONG_SUITE_STEPS steps is timed once.
                            int timed = prefixSteps > LONG_SUITE_STEPS ? 1 : repeats;
                            for (int repeat = 1; repeat <= timed; repeat++) {
                                long g0 = System.nanoTime();
                                RandomBaselineGenerator.Result result = RandomBaselineGenerator.generate(repaired, id,
                                        prefixSteps, maxSteps, seed, REAL_STEP_BUDGET);
                                long generation = System.nanoTime() - g0;
                                long e0 = System.nanoTime();
                                TestExecution.executeSuite(result.getSuite(), repaired);
                                long execution = System.nanoTime() - e0;
                                if (result.getSuite().size() != cases) {
                                    throw new IllegalStateException("The random suite of seed " + seed
                                            + " is not the same for the budget of its prefix");
                                }
                                rows.println(name + ";" + product.id + ";" + LEVELS[level] + ";" + seed + ";" + reached
                                        + ";" + cases + ";" + prefixSteps + ";" + result.getAbortedWalks() + ";"
                                        + limit + ";" + repeat + ";" + Records.us(generation) + ";"
                                        + Records.us(execution));
                            }
                        }
                    }
                    handled++;
                } catch (Exception | OutOfMemoryError e) {
                    failed++;
                    System.err.println("FAILED " + name + " " + product.id + ": " + e);
                    e.printStackTrace();
                }
                rows.flush();
            }
        }
        Records.writeJvmRow(OUT, "randomcoverage", name, RUN_ID, SHARD, first, last, handled, failed,
                "seeds=" + SEEDS + " repeats=" + repeats);
        if (failed > 0) {
            System.exit(1);
        }
    }

    /** A random suite grown until it reaches the criterion of {@code level}, and whether it reached it. */
    private static final class Grown {
        List<TestCase> suite;
        boolean reached;
    }

    /**
     * What a suite must cover on one product-level model, with the definitions of
     * {@link MetricsCollector}: every state; every transition that is not synthetic; every
     * pair of such transitions that follow each other, except a pair that passes through the
     * initial state (it lies on the boundary between two test cases).
     */
    private static final class Targets {
        final State initial;
        final int states;
        final Set<String> transitions = new HashSet<>();
        final Set<String> pairs = new HashSet<>();

        Targets(FeaturedTransitionSystem repaired) {
            initial = repaired.getInitialState();
            states = repaired.getStatesCount();
            List<Transition> real = new ArrayList<>();
            Iterator<Transition> iterator = repaired.transitions();
            while (iterator.hasNext()) {
                Transition t = iterator.next();
                if (!EulerianBalancer.isSyntheticAction(t.getAction())) {
                    real.add(t);
                    transitions.add(key(t));
                }
            }
            for (Transition first : real) {
                for (Transition second : real) {
                    if (first.getTarget().equals(second.getSource()) && !first.getTarget().equals(initial)) {
                        pairs.add(key(first) + ">>" + key(second));
                    }
                }
            }
        }

        static String key(Transition t) {
            return t.getSource().getName() + "/" + t.getAction().getName() + "/" + t.getTarget().getName();
        }

        /** The number of test cases after which the suite covers the level, or -1. */
        int casesToCover(List<TestCase> suite, int level) {
            Set<Object> covered = new HashSet<>();
            int needed = level == 0 ? states : level == 1 ? transitions.size() : pairs.size();
            if (level == 0) {
                covered.add(initial);
            }
            if (covered.size() >= needed) {
                return suite.isEmpty() ? 0 : 1;
            }
            int cases = 0;
            for (TestCase testCase : suite) {
                cases++;
                Transition previous = null;
                for (Transition t : testCase) {
                    if (level == 0) {
                        covered.add(t.getSource());
                        covered.add(t.getTarget());
                        continue;
                    }
                    if (EulerianBalancer.isSyntheticAction(t.getAction())) {
                        continue;
                    }
                    if (level == 1) {
                        if (transitions.contains(key(t))) {
                            covered.add(key(t));
                        }
                    } else {
                        if (previous != null && !previous.getTarget().equals(initial)) {
                            String pair = key(previous) + ">>" + key(t);
                            if (pairs.contains(pair)) {
                                covered.add(pair);
                            }
                        }
                        previous = t;
                    }
                }
                if (covered.size() >= needed) {
                    return cases;
                }
            }
            return -1;
        }
    }

    /**
     * Grows the random suite of a seed until it covers the level or has {@code limit} steps.
     * The budget is doubled; the suite of a larger budget starts with the suite of a smaller
     * one, so the result is the shortest prefix that covers the level.
     */
    private Grown growUntilCoverage(FeaturedTransitionSystem repaired, Targets targets, String id, int level,
                                    int seed, int maxSteps, long limit) {
        long budget = Math.min(limit, Math.max(16, repaired.getTransitionsCount()));
        List<TestCase> suite;
        int cases;
        while (true) {
            suite = RandomBaselineGenerator.generate(repaired, id, (int) budget, maxSteps, seed,
                    REAL_STEP_BUDGET).getSuite();
            cases = targets.casesToCover(suite, level);
            if (cases >= 0 || budget >= limit) {
                break;
            }
            budget = Math.min(limit, budget * 2);
        }
        Grown grown = new Grown();
        grown.reached = cases >= 0;
        grown.suite = new ArrayList<>(suite.subList(0, cases >= 0 ? cases : suite.size()));
        // The count above and the coverage measure of the records must agree.
        if (steps(grown.suite) <= 300_000 && covers(repaired, grown.suite, level) != grown.reached) {
            throw new IllegalStateException("Coverage of the grown random suite disagrees with the coverage measure");
        }
        return grown;
    }

    private static boolean covers(FeaturedTransitionSystem repaired, List<TestCase> suite, int level) {
        double coverage = level == 0 ? MetricsCollector.stateCoveragePercentageOfSuite(repaired, suite)
                : level == 1 ? MetricsCollector.transitionCoveragePercentageOfSuite(repaired, suite)
                : MetricsCollector.pairCoveragePercentageOfSuite(repaired, suite);
        return coverage >= 1.0 - 1e-12;
    }

    // ============================================================ family check

    /**
     * Checks every stored family-level test case on its own, without the generator's solver:
     * its steps follow each other from the initial state back to the initial state, the
     * conjunction of its feature expressions is satisfiable with the feature model, and how
     * many products of the list can take all of its steps.
     */
    private void familyCheck() throws Exception {
        List<Product> products = ProductList.load(productsResource());
        Map<String, List<TestCase>> suites = loadFamilySuites();
        DimacsModel model = dimacsModel();
        try (PrintWriter rows = Records.open(new File(new File(OUT, "family"), "family-check_" + name + ".csv"),
                "SPL;Suite;Seed;TestCases;NotFromInitialToInitial;NotValidForAnyProduct;"
                        + "WithoutProductOfTheListTakingAllSteps;FeatureModel")) {
            for (Map.Entry<String, List<TestCase>> entry : suites.entrySet()) {
                int badShape = 0;
                int unsatisfiable = 0;
                int noListedProduct = 0;
                for (TestCase testCase : entry.getValue()) {
                    Transition firstStep = null;
                    Transition lastStep = null;
                    org.sat4j.specs.ISolver solver = org.sat4j.minisat.SolverFactory.newDefault();
                    solver.setTimeoutOnConflicts(Integer.MAX_VALUE);
                    solver.newVar(model.getFeaturesCount());
                    boolean satisfiable = true;
                    try {
                        for (int[] clause : model.getDimacsFD()) {
                            solver.addClause(new org.sat4j.core.VecInt(clause));
                        }
                        for (Transition t : testCase) {
                            firstStep = firstStep == null ? t : firstStep;
                            lastStep = t;
                            be.vibes.fexpression.FExpression expression = fts.getFExpression(t);
                            if (expression != null && !expression.isTrue()) {
                                for (int[] clause : be.vibes.fexpression.DimacsFormatter.format(expression,
                                        model.getFeatureMapping())) {
                                    solver.addClause(new org.sat4j.core.VecInt(clause));
                                }
                            }
                        }
                        satisfiable = solver.isSatisfiable();
                    } catch (org.sat4j.specs.ContradictionException e) {
                        satisfiable = false;
                    }
                    if (firstStep == null || !firstStep.getSource().equals(fts.getInitialState())
                            || !lastStep.getTarget().equals(fts.getInitialState())) {
                        badShape++;
                    }
                    if (!satisfiable) {
                        unsatisfiable++;
                    }
                    boolean listed = false;
                    for (Product product : products) {
                        FamilySuites.Projected projected = FamilySuites.project(
                                java.util.Collections.singletonList(testCase), fts, product.configuration);
                        if (projected.completeTestCases == 1) {
                            listed = true;
                            break;
                        }
                    }
                    if (!listed) {
                        noListedProduct++;
                    }
                }
                String[] key = entry.getKey().split(";", -1);
                rows.println(name + ";" + key[0] + ";" + (key.length > 1 ? key[1] : "") + ";"
                        + entry.getValue().size() + ";" + badShape + ";" + unsatisfiable + ";" + noListedProduct
                        + ";" + FEATURE_MODEL);
            }
        }
    }

    // ============================================================== paper map

    /**
     * Writes, for every configuration of the earlier runs (the solutions of the feature model
     * file of this repository, or the sample file), the product of the list with the same
     * product-level model. The earlier tables are recomputed over these rows.
     */
    private void paperMap() throws Exception {
        Map<String, String> bySignature = new LinkedHashMap<>();
        for (Product product : ProductList.load(productsResource())) {
            String previous = bySignature.put(signature(product.configuration), product.id);
            if (previous != null) {
                throw new IllegalStateException(previous + " and " + product.id + " have the same product-level model");
            }
        }
        Iterator<Configuration> configurations = sampledBefore
                ? SamplesConfigurationLoader.loadAsIterator(
                resource("cases/" + folder + "/configs/" + abbreviation + "_400.samples"),
                resource("cases/" + folder + "/configs/" + abbreviation + "_dimacsmapping.txt"))
                : new Sat4JSolverFacade(earlierDimacsModel()).getSolutions();
        try (PrintWriter rows = Records.open(new File(new File(OUT, "papermap"), "earlier-products_" + name + ".csv"),
                "SPL;EarlierPosition;Product")) {
            int position = 0;
            while (configurations.hasNext()) {
                String product = bySignature.get(signature(configurations.next()));
                position++;
                if (product == null) {
                    throw new IllegalStateException("Configuration " + position + " of the earlier runs of " + name
                            + " has no product in the list");
                }
                rows.println(name + ";" + position + ";" + product);
            }
        }
    }

    private String signature(Configuration configuration) {
        FeaturedTransitionSystem repaired = InitialSccFilter.keepInitialScc(
                FExpressionPreservingProjection.project(fts, configuration));
        TreeSet<String> transitions = new TreeSet<>();
        Iterator<Transition> iterator = repaired.transitions();
        while (iterator.hasNext()) {
            Transition t = iterator.next();
            transitions.add(t.getSource().getName() + "|" + t.getAction().getName() + "|" + t.getTarget().getName());
        }
        return repaired.getInitialState().getName() + "#" + String.join(";", transitions);
    }

    // ================================================================ helpers

    /** Steps of a suite as a test framework takes them: a repeated transition counts, a synthetic one does not. */
    static int steps(List<TestCase> suite) {
        int n = 0;
        for (TestCase testCase : suite) {
            for (Transition t : testCase) {
                String action = t.getAction().getName();
                if (!action.startsWith(EulerianBalancer.SYNTHETIC_ACTION_PREFIX) && !action.startsWith("__end__")) {
                    n++;
                }
            }
        }
        return n;
    }

    private static int allSteps(List<TestCase> suite) {
        int n = 0;
        for (TestCase testCase : suite) {
            for (Transition ignored : testCase) {
                n++;
            }
        }
        return n;
    }

    private static int statesWithRepeatedAction(FeaturedTransitionSystem system) {
        int n = 0;
        Iterator<State> states = system.states();
        while (states.hasNext()) {
            Set<String> seen = new HashSet<>();
            boolean repeated = false;
            Iterator<Transition> outgoing = system.getOutgoing(states.next());
            while (outgoing.hasNext()) {
                repeated = !seen.add(outgoing.next().getAction().getName()) || repeated;
            }
            if (repeated) {
                n++;
            }
        }
        return n;
    }

    private String productsResource() {
        return "cases/" + folder + "/configs/" + abbreviation + "_products.txt";
    }

    private Sat4JSolverFacade solver() throws Exception {
        return new Sat4JSolverFacade(dimacsModel());
    }

    /**
     * The feature model the solver answers for: "corrected" (default) is the feature model with
     * its standard semantics as the event-based engine exports it, with Accents mandatory in
     * Hockerty Shirts; "earlier" is the file of the earlier runs of this repository.
     */
    private DimacsModel dimacsModel() throws Exception {
        return FEATURE_MODEL.equals("earlier") ? earlierDimacsModel()
                : DimacsModel.createFromTvlParserGeneratedFiles(
                resource("cases/" + folder + "/configs/" + abbreviation + "_fm_dimacsmapping.txt"),
                resource("cases/" + folder + "/configs/" + abbreviation + "_fm.dimacs"));
    }

    private DimacsModel earlierDimacsModel() throws Exception {
        return DimacsModel.createFromTvlParserGeneratedFiles(
                resource("cases/" + folder + "/configs/" + abbreviation + "_dimacsmapping.txt"),
                resource("cases/" + folder + "/configs/" + abbreviation + ".dimacs"));
    }

    private static File resource(String path) throws Exception {
        URL url = V3Runner.class.getClassLoader().getResource(path);
        if (url == null) {
            throw new IOException("Resource not found on the classpath: " + path);
        }
        return new File(url.toURI());
    }

    private static int intEnv(String name, int defaultValue) {
        String value = System.getenv(name);
        if (value == null || value.isEmpty()) {
            return defaultValue;
        }
        return Integer.parseInt(value.trim());
    }
}
