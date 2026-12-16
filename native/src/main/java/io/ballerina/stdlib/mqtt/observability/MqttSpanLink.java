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

import io.ballerina.runtime.observability.tracer.BSpan;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A link from a span to the span of a message. Span links need Ballerina 2201.14.2 or later; on an earlier runtime
 * they are skipped. MQTT delivers one message at a time and settles one at a time, so a span gets at most two links
 * (the publisher and the handler) and no per-span link cap is needed.
 */
final class MqttSpanLink {

    // BSpan.addLink exists from Ballerina 2201.14.2; on earlier runtimes links are skipped
    private static final AtomicBoolean SUPPORTED = new AtomicBoolean(true);

    private final Map<String, String> traceContext;
    private final Map<String, String> attributes;

    MqttSpanLink(Map<String, String> traceContext, Map<String, String> attributes) {
        this.traceContext = Map.copyOf(traceContext);
        this.attributes = Map.copyOf(attributes);
    }

    void addTo(BSpan span) {
        if (!SUPPORTED.get()) {
            return;
        }
        try {
            span.addLink(traceContext, attributes);
        } catch (NoSuchMethodError e) {
            SUPPORTED.set(false);
        }
    }

    static boolean isSupported() {
        return SUPPORTED.get();
    }

    static void setSupported(boolean supported) {
        SUPPORTED.set(supported);
    }

    /**
     * Returns whether two W3C trace contexts name the same span: same trace id and same span id.
     */
    static boolean sameSpan(Map<String, String> context, Map<String, String> otherContext) {
        String traceParent = context == null ? null : context.get(MqttObservabilityConstants.TRACEPARENT);
        String otherTraceParent = otherContext == null ? null
                : otherContext.get(MqttObservabilityConstants.TRACEPARENT);
        if (traceParent == null || otherTraceParent == null) {
            return false;
        }
        String[] ids = traceParent.split("-");
        String[] otherIds = otherTraceParent.split("-");
        return ids.length > 2 && otherIds.length > 2 && ids[1].equals(otherIds[1]) && ids[2].equals(otherIds[2]);
    }
}
