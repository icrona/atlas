package dev.atlas.payments.integration;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import java.util.HashMap;
import java.util.Map;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.support.GenericApplicationContext;

/** OpenTelemetry that keeps its metrics in memory, in place of what the Java agent provides in the image. */
final class TestTelemetry {

    private final InMemoryMetricReader reader = InMemoryMetricReader.create();
    final OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
            .setMeterProvider(
                    SdkMeterProvider.builder().registerMetricReader(reader).build())
            .build();

    ApplicationContextInitializer<GenericApplicationContext> bean() {
        return context -> context.registerBean(OpenTelemetry.class, () -> sdk);
    }

    /** The values of a gauge, by the value of its one attribute, or by "" when it has none. Empty when not reported. */
    Map<String, Long> gauge(String name) {
        var values = new HashMap<String, Long>();
        reader.collectAllMetrics().stream()
                .filter(metric -> metric.getName().equals(name))
                .forEach(metric -> metric.getLongGaugeData()
                        .getPoints()
                        .forEach(point -> values.put(label(point), point.getValue())));
        return values;
    }

    /** The counts of a counter for one job. */
    long count(String name, String job) {
        return reader.collectAllMetrics().stream()
                .filter(metric -> metric.getName().equals(name))
                .flatMap(metric -> metric.getLongSumData().getPoints().stream())
                .filter(point -> job.equals(point.getAttributes().get(AttributeKey.stringKey("job"))))
                .mapToLong(LongPointData::getValue)
                .sum();
    }

    /** The counts of a counter by method and status, as "method status". */
    Map<String, Long> answers(String name) {
        var values = new HashMap<String, Long>();
        reader.collectAllMetrics().stream()
                .filter(metric -> metric.getName().equals(name))
                .flatMap(metric -> metric.getLongSumData().getPoints().stream())
                .forEach(point -> values.put(
                        point.getAttributes().get(AttributeKey.stringKey("method")) + " "
                                + point.getAttributes().get(AttributeKey.stringKey("status")),
                        point.getValue()));
        return values;
    }

    private static String label(LongPointData point) {
        return point.getAttributes().asMap().values().stream()
                .map(Object::toString)
                .findFirst()
                .orElse("");
    }
}
