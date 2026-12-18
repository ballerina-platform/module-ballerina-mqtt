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

import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.metrics.DefaultMetricRegistry;
import io.ballerina.runtime.observability.metrics.Gauge;
import io.ballerina.runtime.observability.metrics.MetricId;
import io.ballerina.runtime.observability.metrics.StatisticConfig;

import java.net.InetAddress;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import static io.ballerina.stdlib.mqtt.observability.MqttObservabilityConstants.NONE;

/**
 * Reports the {@code event_*} metrics. Every method is a no-op when metrics are disabled and never throws.
 */
final class MqttMetricsUtil {

    private static final Logger LOGGER = Logger.getLogger(MqttMetricsUtil.class.getName());

    // A gauge built with no statistic config is emitted as one series; the default config emits twelve
    private static final StatisticConfig[] NO_STATISTICS = new StatisticConfig[0];

    private static volatile String instanceUrl;
    private static volatile boolean instanceUrlResolved;
    // The runtime's setting; replaced only by tests
    private static volatile BooleanSupplier metricsEnabledCheck = ObserveUtils::isMetricsEnabled;

    private MqttMetricsUtil() {
    }

    static boolean isMetricsEnabled() {
        return metricsEnabledCheck.getAsBoolean();
    }

    static void setMetricsEnabledCheck(BooleanSupplier check) {
        metricsEnabledCheck = check;
    }

    static String getInstanceUrl() {
        if (!instanceUrlResolved) {
            try {
                instanceUrl = InetAddress.getLocalHost().getHostName();
            } catch (Exception e) {
                instanceUrl = null;
            }
            instanceUrlResolved = true;
        }
        return instanceUrl;
    }

    // event_total carries every key at every stage, with none where a key does not apply
    static void reportEventStage(MqttEventObserverContext observerContext, String stage, String outcome,
                                 String reason, String handlerName, long count) {
        if (!isMetricsEnabled() || count <= 0) {
            return;
        }
        try {
            observerContext.addTag(MqttObservabilityConstants.TAG_EVENT_STAGE, stage);
            observerContext.addTag(MqttObservabilityConstants.TAG_EVENT_OUTCOME, outcome);
            observerContext.addTag(MqttObservabilityConstants.TAG_EVENT_OUTCOME_REASON, reason != null ? reason : NONE);
            observerContext.addTag(MqttObservabilityConstants.TAG_HANDLER_NAME,
                    handlerName != null ? handlerName : NONE);
            observerContext.addTag(MqttObservabilityConstants.TAG_EVENT_TYPE,
                    MqttObservabilityConstants.EVENT_TYPE_MESSAGE);
            observerContext.addTag(MqttObservabilityConstants.TAG_EVENT_BACKFILL, NONE);
            DefaultMetricRegistry.getInstance().counter(new MetricId(MqttObservabilityConstants.METRIC_EVENTS[0],
                    MqttObservabilityConstants.METRIC_EVENTS[1], observerContext.getAllTags())).increment(count);
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to report the event stage metric", t);
        }
    }

    static void reportBytesTransferred(MqttEventObserverContext observerContext, String direction, long bytes) {
        if (!isMetricsEnabled() || bytes <= 0) {
            return;
        }
        try {
            observerContext.addTag(MqttObservabilityConstants.TAG_DIRECTION, direction);
            DefaultMetricRegistry.getInstance().counter(new MetricId(
                    MqttObservabilityConstants.METRIC_EVENT_BYTES_TRANSFERRED[0],
                    MqttObservabilityConstants.METRIC_EVENT_BYTES_TRANSFERRED[1],
                    observerContext.getAllTags())).increment(bytes);
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to report the bytes transferred metric", t);
        }
    }

    static void reportLinksActive(MqttEventObserverContext observerContext, int delta) {
        if (!isMetricsEnabled()) {
            return;
        }
        try {
            observerContext.addTag(MqttObservabilityConstants.TAG_LINK_KIND,
                    MqttObservabilityConstants.LINK_CONNECTION);
            // A connection is to the broker, not to one topic
            observerContext.addTag(MqttObservabilityConstants.TAG_DESTINATION_TEMPLATE, NONE);
            Gauge gauge = DefaultMetricRegistry.getInstance().gauge(new MetricId(
                    MqttObservabilityConstants.METRIC_LINKS_ACTIVE[0],
                    MqttObservabilityConstants.METRIC_LINKS_ACTIVE[1], observerContext.getAllTags()), NO_STATISTICS);
            if (delta > 0) {
                gauge.increment();
            } else if (delta < 0) {
                gauge.decrement();
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to report the links active metric", t);
        }
    }

    static void reportInProgress(MqttEventObserverContext observerContext, String inprogressKind, long delta) {
        if (!isMetricsEnabled()) {
            return;
        }
        try {
            observerContext.addTag(MqttObservabilityConstants.TAG_INPROGRESS_KIND, inprogressKind);
            DefaultMetricRegistry.getInstance().gauge(new MetricId(MqttObservabilityConstants.METRIC_INPROGRESS[0],
                    MqttObservabilityConstants.METRIC_INPROGRESS[1], observerContext.getAllTags()), NO_STATISTICS)
                    .increment(delta);
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to report the in-progress metric", t);
        }
    }
}
