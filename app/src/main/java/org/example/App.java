/*
 * Visual DJIA dashboard with JavaFX.
 *
 * - Line chart that updates every POLL_SECONDS (default 15s to respect AlphaVantage free tier).
 * - Uses AlphaVantage TIME_SERIES_INTRADAY for the DIA ETF (proxy for DJIA).
 * - On any API hiccup / throttle, it falls back *for that tick* to a random-walk price
 *   so the graph keeps moving, and annotates the header with "(degraded)".
 *
 * How to run (Gradle):
 *   gradle build
 *   gradle run
 *
 * Environment:
 *   export ALPHA_VANTAGE_API_KEY=YOUR_KEY
 *
 * Notes on AlphaVantage limits (free):
 *   ~5 requests/minute. With POLL_SECONDS=15, we stay within limits.
 */

package org.example;

import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.chart.CategoryAxis;
import javafx.scene.chart.LineChart;
import javafx.scene.chart.NumberAxis;
import javafx.scene.chart.XYChart;
import javafx.scene.control.Label;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.stage.Stage;
import javafx.util.Duration;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.text.DecimalFormat;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class App extends Application {

    // Poll every 15s to avoid AlphaVantage throttling
    private static final int POLL_SECONDS = 15;
    private static final int MAX_POINTS = 240;
    private static final ZoneId ZONE = ZoneId.systemDefault();

    private static final DateTimeFormatter TICK_FORMAT =
            DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZONE);
    private static final DecimalFormat PRICE_FMT = new DecimalFormat("#,##0.00");

    private final Deque<PriceTick> window = new ArrayDeque<>(MAX_POINTS);
    private final ObservableList<XYChart.Data<String, Number>> seriesData = FXCollections.observableArrayList();
    private ScheduledExecutorService scheduler;

    private Label latestLabel;
    private Label modeLabel;

    private PriceProvider liveProvider;
    private final PriceProvider fallbackProvider = new RandomWalkPriceProvider(new BigDecimal("390.00")); // DIA ~ $390

    @Override
    public void start(Stage stage) {
        liveProvider = buildAlphaVantageIntradayProvider();

        CategoryAxis xAxis = new CategoryAxis();
        xAxis.setLabel("Time");

        NumberAxis yAxis = new NumberAxis();
        yAxis.setLabel("DIA Price (proxy for DJIA)");

        LineChart<String, Number> chart = new LineChart<>(xAxis, yAxis);
        chart.setAnimated(false);
        chart.setLegendVisible(false);
        chart.setCreateSymbols(false);

        XYChart.Series<String, Number> series = new XYChart.Series<>(seriesData);
        chart.getData().add(series);

        latestLabel = new Label("—");
        Label title = new Label("Dow (via DIA) — Live");
        modeLabel = new Label(""); // will display "(degraded)" when falling back

        HBox header = new HBox(16, title, latestLabel, modeLabel);
        header.setPadding(new Insets(10));
        header.setStyle("-fx-alignment: center-left; -fx-font-size: 16px;");

        BorderPane root = new BorderPane(chart, header, null, null, null);
        root.setPadding(new Insets(10));

        Scene scene = new Scene(root, 900, 520);
        stage.setTitle("DJIA Live Dashboard");
        stage.setScene(scene);
        stage.show();

        scheduler = Executors.newSingleThreadScheduledExecutor();
        scheduler.scheduleAtFixedRate(this::pollOnce, 0, POLL_SECONDS, TimeUnit.SECONDS);

        Timeline refresher = new Timeline(new KeyFrame(Duration.seconds(1), e -> refreshSeriesFromWindow()));
        refresher.setCycleCount(Timeline.INDEFINITE);
        refresher.play();
    }

    private PriceProvider buildAlphaVantageIntradayProvider() {
        String key = System.getenv("ALPHA_VANTAGE_API_KEY");
        if (key == null || key.isBlank()) {
            return null;
        }
        // Use DIA as a tradable proxy for the Dow index. 1-minute interval for near-real-time.
        return new AlphaVantageIntradayProvider(key, "DIA", "1min");
    }

    private void pollOnce() {
        boolean degraded = false;
        BigDecimal px = null;
        try {
            if (liveProvider != null) {
                px = liveProvider.latest();
            }
        } catch (Exception ex) {
            System.err.println("Live price poll failed: " + ex.getMessage());
        }
        if (px == null) {
            // Fall back this tick
            degraded = true;
            try {
                px = fallbackProvider.latest();
            } catch (Exception ignore) {
                // shouldn't happen
            }
        }
        if (px != null) {
            final boolean d = degraded;
            final BigDecimal price = px;
            PriceTick tick = new PriceTick(Instant.now(), price);
            appendTick(tick, d);
        }
    }

    private void appendTick(PriceTick tick, boolean degraded) {
        synchronized (window) {
            if (window.size() == MAX_POINTS) {
                window.removeFirst();
            }
            window.addLast(tick);
        }
        Platform.runLater(() -> {
            latestLabel.setText("Latest: " + TICK_FORMAT.format(tick.timestamp()) + "  " + PRICE_FMT.format(tick.price()));
            modeLabel.setText(degraded ? "(degraded)" : "");
        });
    }

    private void refreshSeriesFromWindow() {
        final java.util.List<XYChart.Data<String, Number>> snapshot = new java.util.ArrayList<>();
        synchronized (window) {
            for (PriceTick t : window) {
                snapshot.add(new XYChart.Data<>(TICK_FORMAT.format(t.timestamp()), t.price()));
            }
        }
        seriesData.setAll(snapshot);
    }

    @Override
    public void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    // === Models / Providers ===

    private record PriceTick(Instant timestamp, BigDecimal price) {}

    private interface PriceProvider {
        BigDecimal latest() throws Exception;
    }

    /**
     * AlphaVantage TIME_SERIES_INTRADAY for most recent close of DIA.
     * Endpoint:
     *   https://www.alphavantage.co/query?function=TIME_SERIES_INTRADAY&symbol=DIA&interval=1min&apikey=KEY&outputsize=compact
     * We parse the first "4. close" under "Time Series (1min)".
     */
    private static final class AlphaVantageIntradayProvider implements PriceProvider {
        private final HttpClient client = HttpClient.newHttpClient();
        private final String apiKey;
        private final String symbol;
        private final String interval;

        AlphaVantageIntradayProvider(String apiKey, String symbol, String interval) {
            this.apiKey = Objects.requireNonNull(apiKey);
            this.symbol = Objects.requireNonNull(symbol);
            this.interval = Objects.requireNonNull(interval);
        }

        @Override
        public BigDecimal latest() throws IOException, InterruptedException {
            String url = "https://www.alphavantage.co/query?function=TIME_SERIES_INTRADAY"
                    + "&symbol=" + symbol
                    + "&interval=" + interval
                    + "&outputsize=compact"
                    + "&apikey=" + apiKey;
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(java.time.Duration.ofSeconds(10))
                    .GET().build();
            HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new IOException("HTTP " + resp.statusCode());
            }
            String body = resp.body();
            // Handle throttle: AlphaVantage returns { "Note": "Thank you for using..." }
            if (body.contains("\"Note\"") || body.contains("\"Information\"") || body.contains("higher API")) {
                throw new IOException("AlphaVantage throttle/Note");
            }
            // Find the Time Series block
            int seriesIdx = body.indexOf("\"Time Series (");
            if (seriesIdx < 0) {
                throw new IOException("Time Series missing");
            }
            // Find the first occurrence of "4. close": "<price>"
            int closeIdx = body.indexOf("\"4. close\"", seriesIdx);
            if (closeIdx < 0) {
                throw new IOException("close price missing");
            }
            int firstQuote = body.indexOf('"', closeIdx + 10);
            int secondQuote = body.indexOf('"', firstQuote + 1);
            String priceStr = body.substring(firstQuote + 1, secondQuote).trim();
            return new BigDecimal(priceStr).setScale(2, RoundingMode.HALF_UP);
        }
    }

    private static final class RandomWalkPriceProvider implements PriceProvider {
        private final SecureRandom rnd = new SecureRandom();
        private BigDecimal current;

        RandomWalkPriceProvider(BigDecimal base) {
            this.current = base;
        }

        @Override
        public BigDecimal latest() {
            double pct = (rnd.nextDouble() - 0.5) * 0.003;
            BigDecimal delta = current.multiply(BigDecimal.valueOf(pct));
            current = current.add(delta).setScale(2, RoundingMode.HALF_UP);
            return current;
        }
    }

    public static void main(String[] args) {
        launch(args);
    }
}
