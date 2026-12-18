/*
 * Copyright (c) 2026, WSO2 LLC. (https://www.wso2.com) All Rights Reserved.
 *
 * WSO2 LLC. licenses this file to you under the Apache License,
 * Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package io.ballerina.stdlib.mqtt.observability;

import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.metrics.Counter;
import io.ballerina.runtime.observability.metrics.DefaultMetricRegistry;
import io.ballerina.runtime.observability.metrics.Gauge;
import io.ballerina.runtime.observability.metrics.Metric;
import io.ballerina.runtime.observability.metrics.MetricId;
import io.ballerina.runtime.observability.metrics.MetricRegistry;
import io.ballerina.runtime.observability.metrics.PolledGauge;
import io.ballerina.runtime.observability.metrics.Snapshot;
import io.ballerina.runtime.observability.metrics.StatisticConfig;
import io.ballerina.runtime.observability.metrics.Tag;
import io.ballerina.runtime.observability.metrics.spi.MetricProvider;
import io.ballerina.runtime.observability.tracer.TracersStore;
import io.ballerina.runtime.observability.tracer.spi.TracerProvider;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.ContextPropagators;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.ToDoubleFunction;

/**
 * Test support: a metric registry that keeps its values in memory, a tracer whose spans record their attributes and
 * links, and stand-ins for Ballerina objects.
 */
public final class ObservabilityTestSupport {

    private static boolean registryInstalled;
    private static final List<RecordedSpan> SPANS = new ArrayList<>();
    // Failures to inject, so tests can show observability failures never reach messaging
    private static volatile boolean failingRegistry;
    private static volatile boolean failingSpans;
    private static volatile boolean linksUnsupported;

    /**
     * Makes the metric registry throw when it creates a new series.
     */
    public static void failRegistry(boolean fail) {
        failingRegistry = fail;
    }

    /**
     * Makes spans throw when an attribute is set on them or they end.
     */
    public static void failSpans(boolean fail) {
        failingSpans = fail;
    }

    /**
     * Makes spans throw {@code NoSuchMethodError} on {@code addLink}, as a runtime without span links does.
     */
    public static void unsupportLinks(boolean unsupported) {
        linksUnsupported = unsupported;
    }
    private static final AtomicLong SPAN_IDS = new AtomicLong(1);

    private ObservabilityTestSupport() {
    }

    /**
     * Turns metrics on with an in-memory registry. The runtime lets the default registry be set once per JVM, so it
     * is installed once and its values are reset here.
     */
    public static synchronized void enableMetrics() {
        if (!registryInstalled) {
            DefaultMetricRegistry.setInstance(new MetricRegistry(new RecordingProvider()));
            registryInstalled = true;
        }
        for (Metric metric : DefaultMetricRegistry.getInstance().getAllMetrics()) {
            if (metric instanceof Counter counter) {
                DefaultMetricRegistry.getInstance().unregister(counter);
            } else if (metric instanceof Gauge gauge) {
                DefaultMetricRegistry.getInstance().unregister(gauge);
            }
        }
        MqttMetricsUtil.setMetricsEnabledCheck(() -> true);
    }

    /**
     * Restores the runtime's own metrics setting.
     */
    public static void disableMetrics() {
        MqttMetricsUtil.setMetricsEnabledCheck(ObserveUtils::isMetricsEnabled);
    }

    /**
     * Turns tracing on with a tracer whose spans record what is set on them, propagated as W3C trace context.
     */
    public static synchronized void enableTracing() {
        SPANS.clear();
        TracersStore.getInstance().setTracerGenerator(new TracerProvider() {
            @Override
            public String getName() {
                return "recording";
            }

            @Override
            public void init() {
            }

            @Override
            public Tracer getTracer(String serviceName) {
                return recordingTracer();
            }

            @Override
            public ContextPropagators getPropagators() {
                return ContextPropagators.create(W3CTraceContextPropagator.getInstance());
            }
        });
        MqttTracingUtil.setTracingEnabledCheck(() -> true);
    }

    /**
     * Restores the runtime's own tracing setting.
     */
    public static void disableTracing() {
        MqttTracingUtil.setTracingEnabledCheck(ObserveUtils::isTracingEnabled);
        TracersStore.getInstance().setTracerGenerator(null);
    }

    /**
     * The spans started since tracing was enabled, oldest first.
     */
    public static synchronized List<RecordedSpan> spans() {
        return new ArrayList<>(SPANS);
    }

    /**
     * The value of the counters of one metric whose tags include all the given ones.
     */
    public static long counter(String name, Map<String, String> tags) {
        long total = 0;
        for (Metric metric : metrics(name, tags)) {
            if (metric instanceof Counter counter) {
                total += counter.getValue();
            }
        }
        return total;
    }

    /**
     * The sum of the gauges of one metric whose tags include all the given ones.
     */
    public static double gauge(String name, Map<String, String> tags) {
        double total = 0;
        for (Metric metric : metrics(name, tags)) {
            if (metric instanceof Gauge gauge) {
                total += gauge.getValue();
            }
        }
        return total;
    }

    /**
     * Every recorded series of a metric whose tags include all the given ones.
     */
    public static List<Metric> metrics(String name, Map<String, String> tags) {
        List<Metric> matching = new ArrayList<>();
        for (Metric metric : DefaultMetricRegistry.getInstance().getAllMetrics()) {
            if (metric.getId().getName().equals(name) && tagsOf(metric).entrySet().containsAll(tags.entrySet())) {
                matching.add(metric);
            }
        }
        return matching;
    }

    /**
     * The tags of a metric series.
     */
    public static Map<String, String> tagsOf(Metric metric) {
        Map<String, String> tags = new HashMap<>();
        for (Tag tag : metric.getId().getTags()) {
            tags.put(tag.getKey(), tag.getValue());
        }
        return tags;
    }

    /**
     * A Ballerina object that keeps native data, as the connector's clients, listeners and Callers do.
     */
    public static BObject nativeDataObject() {
        Map<String, Object> nativeData = new ConcurrentHashMap<>();
        return stub(BObject.class, (proxy, method, args) -> switch (method.getName()) {
            case "addNativeData" -> {
                if (args[1] == null) {
                    nativeData.remove((String) args[0]);
                } else {
                    nativeData.put((String) args[0], args[1]);
                }
                yield null;
            }
            case "getNativeData" -> args != null && args.length == 1 ? nativeData.get((String) args[0]) : null;
            default -> defaultValue(method.getReturnType());
        });
    }

    /**
     * A stand-in for an interface: the handler answers the calls a test cares about.
     */
    public static <T> T stub(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(ObservabilityTestSupport.class.getClassLoader(),
                new Class<?>[]{type}, handler));
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == double.class) {
            return 0.0;
        }
        return null;
    }

    private static Tracer recordingTracer() {
        return stub(Tracer.class, (tracer, tracerMethod, tracerArgs) -> {
            if (!"spanBuilder".equals(tracerMethod.getName())) {
                return defaultValue(tracerMethod.getReturnType());
            }
            String spanName = (String) tracerArgs[0];
            AtomicReference<SpanContext> parent = new AtomicReference<>(SpanContext.getInvalid());
            return stub(io.opentelemetry.api.trace.SpanBuilder.class, (builder, method, args) -> {
                if ("startSpan".equals(method.getName())) {
                    return startSpan(spanName, parent.get());
                }
                if ("setParent".equals(method.getName()) && args[0] instanceof Context context) {
                    parent.set(Span.fromContext(context).getSpanContext());
                }
                return method.getReturnType().isInstance(builder) ? builder : defaultValue(method.getReturnType());
            });
        });
    }

    // A child continues its parent's trace, as an SDK tracer does
    private static synchronized Span startSpan(String name, SpanContext parent) {
        String traceId = parent.isValid() ? parent.getTraceId() : String.format("%032x", SPAN_IDS.get());
        String spanId = String.format("%016x", SPAN_IDS.getAndIncrement());
        RecordedSpan recorded = new RecordedSpan(name, SpanContext.create(traceId, spanId, TraceFlags.getSampled(),
                TraceState.getDefault()), parent.isValid() ? parent.getSpanId() : null);
        SPANS.add(recorded);
        return stub(Span.class, (span, method, args) -> switch (method.getName()) {
            case "getSpanContext" -> recorded.context;
            case "setAttribute" -> {
                if (failingSpans) {
                    throw new IllegalStateException("The span rejected an attribute");
                }
                if (args.length == 2 && args[0] instanceof String key) {
                    recorded.attributes.put(key, String.valueOf(args[1]));
                }
                yield span;
            }
            case "addLink" -> {
                if (linksUnsupported) {
                    // What a runtime without span links throws
                    throw new NoSuchMethodError("addLink");
                }
                recorded.links.add((SpanContext) args[0]);
                if (args.length > 1 && args[1] instanceof Attributes attributes) {
                    Map<String, String> linkAttributes = new HashMap<>();
                    attributes.forEach((key, value) -> linkAttributes.put(key.getKey(), String.valueOf(value)));
                    recorded.linkAttributes.add(linkAttributes);
                }
                yield span;
            }
            case "end" -> {
                if (failingSpans) {
                    throw new IllegalStateException("The span could not end");
                }
                recorded.ended = true;
                yield null;
            }
            case "isRecording" -> true;
            default -> method.isDefault() ? InvocationHandler.invokeDefault(span, method, args)
                    : method.getReturnType().isInstance(span) ? span : defaultValue(method.getReturnType());
        });
    }

    /**
     * What was set on a span the recording tracer started.
     */
    public static final class RecordedSpan {

        final String name;
        final SpanContext context;
        // The span id of the parent, or null for a root span
        final String parentSpanId;
        final Map<String, String> attributes = new ConcurrentHashMap<>();
        final List<SpanContext> links = new ArrayList<>();
        final List<Map<String, String>> linkAttributes = new ArrayList<>();
        volatile boolean ended;

        RecordedSpan(String name, SpanContext context, String parentSpanId) {
            this.name = name;
            this.context = context;
            this.parentSpanId = parentSpanId;
        }

        String traceparent() {
            return "00-" + context.getTraceId() + "-" + context.getSpanId() + "-01";
        }
    }

    private static final class RecordingProvider implements MetricProvider {

        @Override
        public String getName() {
            return "recording";
        }

        @Override
        public void init() {
        }

        @Override
        public Counter newCounter(MetricId metricId) {
            if (failingRegistry) {
                throw new IllegalStateException("The registry rejected a counter");
            }
            return new RecordingCounter(metricId);
        }

        @Override
        public Gauge newGauge(MetricId metricId, StatisticConfig... statisticConfigs) {
            if (failingRegistry) {
                throw new IllegalStateException("The registry rejected a gauge");
            }
            return new RecordingGauge(metricId, statisticConfigs);
        }

        @Override
        public <T> PolledGauge newPolledGauge(MetricId metricId, T obj, ToDoubleFunction<T> toDoubleFunction) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class RecordingCounter implements Counter {

        private final MetricId id;
        private final AtomicLong value = new AtomicLong();

        RecordingCounter(MetricId id) {
            this.id = id;
        }

        @Override
        public MetricId getId() {
            return id;
        }

        @Override
        public void reset() {
            value.set(0);
        }

        @Override
        public void increment(long amount) {
            value.addAndGet(amount);
        }

        @Override
        public long getValue() {
            return value.get();
        }

        @Override
        public long getValueThenReset() {
            return value.getAndSet(0);
        }
    }

    private static final class RecordingGauge implements Gauge {

        private final MetricId id;
        private final StatisticConfig[] statisticConfigs;
        private double value;
        private long count;
        private double sum;

        RecordingGauge(MetricId id, StatisticConfig[] statisticConfigs) {
            this.id = id;
            this.statisticConfigs = statisticConfigs;
        }

        @Override
        public MetricId getId() {
            return id;
        }

        @Override
        public synchronized void increment(double amount) {
            setValue(value + amount);
        }

        @Override
        public synchronized void decrement(double amount) {
            setValue(value - amount);
        }

        @Override
        public synchronized void setValue(double newValue) {
            value = newValue;
            count++;
            sum += newValue;
        }

        @Override
        public synchronized double getValue() {
            return value;
        }

        @Override
        public synchronized long getCount() {
            return count;
        }

        @Override
        public synchronized double getSum() {
            return sum;
        }

        @Override
        public Snapshot[] getSnapshots() {
            return new Snapshot[0];
        }

        @Override
        public StatisticConfig[] getStatisticsConfig() {
            return statisticConfigs;
        }
    }
}
