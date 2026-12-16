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

import io.ballerina.runtime.observability.ObservabilityConstants;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.runtime.observability.tracer.BSpan;

import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The observer context of one listener handler run, which the runtime receives through the strand properties. The
 * runtime starts the handler span from it as a child of the span that published the message, and calls
 * {@link #setSpan(BSpan)}, which adds the message's tags to that span.
 */
class MqttDeliveryObserverContext extends ObserverContext {

    private static final Logger LOGGER = Logger.getLogger(MqttDeliveryObserverContext.class.getName());

    private final Map<String, String> spanTags;

    MqttDeliveryObserverContext(Map<String, String> spanTags, Map<String, String> publishContext) {
        this.spanTags = spanTags;
        if (publishContext != null && !publishContext.isEmpty()) {
            addProperty(ObservabilityConstants.PROPERTY_TRACE_PROPERTIES, publishContext);
        }
    }

    @Override
    public void setSpan(BSpan span) {
        super.setSpan(span);
        if (span == null) {
            return;
        }
        try {
            span.addTags(spanTags);
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to tag an MQTT handler span", t);
        }
    }
}
