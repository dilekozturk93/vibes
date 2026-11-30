package be.vibes.testgeneration.experiment.v3;

import be.vibes.fexpression.Feature;
import be.vibes.fexpression.configuration.Configuration;
import be.vibes.fexpression.configuration.SimpleConfiguration;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;

/**
 * The products of a software product line as the event-based engine lists them
 * ({@code <abbreviation>_products.txt}, one line per product:
 * {@code P0001: <f1, f2, ...>:n features}). Reading the list instead of enumerating the
 * feature model gives every product the same identifier in both studies and in every
 * file of a run, whatever the order in which a solver returns its solutions.
 */
public final class ProductList {

    /** One product: its identifier, its selected features and the configuration built from them. */
    public static final class Product {
        public final int index;
        public final String id;
        public final List<String> features;
        public final Configuration configuration;

        Product(int index, String id, List<String> features, Configuration configuration) {
            this.index = index;
            this.id = id;
            this.features = features;
            this.configuration = configuration;
        }

        /** The selected features in alphabetical order, separated by spaces. */
        public String featureSet() {
            return String.join(" ", new TreeSet<>(features));
        }
    }

    private ProductList() {
    }

    public static List<Product> load(String resource) throws IOException {
        InputStream stream = ProductList.class.getClassLoader().getResourceAsStream(resource);
        if (stream == null) {
            throw new IOException("Product list not found on the classpath: " + resource);
        }
        List<Product> products = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                int open = line.indexOf('<');
                int close = line.indexOf('>');
                int colon = line.indexOf(':');
                if (!line.startsWith("P") || open < 0 || close < open || colon < 0 || colon > open) {
                    continue;
                }
                List<String> features = new ArrayList<>();
                SimpleConfiguration configuration = new SimpleConfiguration();
                for (String name : line.substring(open + 1, close).split(",")) {
                    String feature = name.trim();
                    if (!feature.isEmpty()) {
                        features.add(feature);
                        configuration.selectFeature(Feature.feature(feature));
                    }
                }
                products.add(new Product(products.size() + 1, line.substring(0, colon).trim(),
                        Collections.unmodifiableList(features), configuration));
            }
        }
        if (products.isEmpty()) {
            throw new IOException("No product in " + resource);
        }
        return products;
    }
}
