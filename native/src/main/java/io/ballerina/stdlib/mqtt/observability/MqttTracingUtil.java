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

import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.Module;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.observability.ObservabilityConstants;
import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.runtime.observability.tracer.BSpan;
import io.ballerina.stdlib.mqtt.utils.ModuleUtils;
import io.opentelemetry.api.trace.StatusCode;
import org.eclipse.paho.mqttv5.common.MqttMessage;
import org.eclipse.paho.mqttv5.common.packet.MqttProperties;
import org.eclipse.paho.mqttv5.common.packet.UserProperty;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import static io.ballerina.stdlib.mqtt.observability.MqttObservabilityConstants.NONE;

/**
 * Tracing of the MQTT connector: tags on the runtime's spans, W3C trace context in the MQTT 5 user properties of
 * every published message, the handler span as the publisher's child, and links from settlements and client
 * receives to the messages they concern. Every method is a no-op when tracing is disabled and never throws.
 */
public final class MqttTracingUtil {

    private static final Logger LOGGER = Logger.getLogger(MqttTracingUtil.class.getName());

    private static final List<String> TRACE_HEADERS = List.of(MqttObservabilityConstants.TRACEPARENT, "tracestate",
            "baggage");
    // Native data of the Caller of a handler run
    private static final String NATIVE_HANDLER_CONTEXT = "MqttHandlerContext";
    private static final String NATIVE_PUBLISH_CONTEXT = "MqttPublishContext";
    private static final String NATIVE_DELIVERY = "MqttDelivery";
    private static final String NATIVE_SPAN_TAGS = "MqttSpanTags";

    // The runtime's setting; replaced only by tests
    private static volatile BooleanSupplier tracingEnabledCheck = ObserveUtils::isTracingEnabled;

    private MqttTracingUtil() {
    }

    static boolean isTracingEnabled() {
        return tracingEnabledCheck.getAsBoolean();
    }

    static void setTracingEnabledCheck(BooleanSupplier check) {
        tracingEnabledCheck = check;
    }

    /**
     * Tags the call that is running now and returns its observer context. Call it before the call yields, as the
     * context belongs to the calling strand.
     */
    public static ObserverContext startCall(Environment env, MqttEventObserver observer, String topic) {
        ObserverContext context = observer.tagRuntimeCall(env, topic == null ? observer.subscribedDestinations()
                : observer.destinationOf(topic));
        BSpan span = spanOf(context);
        if (span != null) {
            try {
                span.addTags(standardSpanTags(observer, topic));
            } catch (Throwable t) {
                LOGGER.log(Level.FINE, "Failed to tag an MQTT call", t);
            }
        }
        return context;
    }

    /**
     * Tags a publish (a client's publish or a Caller's respond) that is running now and returns its observer context.
     * Its destination is the topic published to, as on the {@code event_total} published count, even when the
     * client also subscribes to a filter that matches it.
     */
    public static ObserverContext startPublishCall(Environment env, MqttEventObserver observer, String topic) {
        ObserverContext context = observer.tagRuntimeCall(env, topic);
        BSpan span = spanOf(context);
        if (span != null) {
            try {
                Map<String, String> tags = standardSpanTags(observer, topic);
                // A publish is not consumed through a subscription
                tags.remove(MqttObservabilityConstants.TAG_CONSUMER_GROUP);
                span.addTags(tags);
            } catch (Throwable t) {
                LOGGER.log(Level.FINE, "Failed to tag an MQTT publish", t);
            }
        }
        return context;
    }

    /**
     * Returns the observer context of the code running now, or {@code null} when tracing is off or it is not
     * observed. Read it before the call yields.
     */
    public static ObserverContext currentContext(Environment env) {
        if (env == null || !isTracingEnabled()) {
            return null;
        }
        try {
            return ObserveUtils.getObserverContextOfCurrentFrame(env);
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to read the current MQTT observer context", t);
            return null;
        }
    }

    /**
     * Tags a settlement call that is running now with the destination of the delivery it settles, and returns its
     * observer context.
     */
    public static ObserverContext startSettlementCall(Environment env, MqttEventObserver observer,
                                                      MqttDelivery delivery) {
        String destination = delivery == null ? observer.subscribedDestinations() : delivery.getDestination();
        ObserverContext context = observer.tagRuntimeCall(env, destination);
        BSpan span = spanOf(context);
        if (span != null) {
            try {
                Map<String, String> tags = standardSpanTags(observer, null);
                if (delivery != null && !NONE.equals(delivery.getConsumerGroup())) {
                    tags.put(MqttObservabilityConstants.TAG_CONSUMER_GROUP, delivery.getConsumerGroup());
                }
                span.addTags(tags);
            } catch (Throwable t) {
                LOGGER.log(Level.FINE, "Failed to tag an MQTT settlement", t);
            }
        }
        return context;
    }

    /**
     * Adds the trace context of the call to the user properties of an outgoing message, and tags the call's span
     * with the message. A user property the application set wins.
     */
    public static void tracePublish(ObserverContext context, MqttMessage message) {
        BSpan span = spanOf(context);
        if (span == null || message == null) {
            return;
        }
        try {
            MqttProperties properties = message.getProperties();
            if (properties == null) {
                properties = new MqttProperties();
                message.setProperties(properties);
            }
            List<UserProperty> userProperties = properties.getUserProperties() == null ? new ArrayList<>()
                    : new ArrayList<>(properties.getUserProperties());
            for (Map.Entry<String, String> header : span.extractContextAsHttpHeaders().entrySet()) {
                boolean present = userProperties.stream().anyMatch(property -> header.getKey().equals(
                        property.getKey()));
                if (!present) {
                    userProperties.add(new UserProperty(header.getKey(), header.getValue()));
                }
            }
            properties.setUserProperties(userProperties);
            span.addTags(messageTags(message));
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to inject the trace context into an MQTT message", t);
        }
    }

    /**
     * Creates the observer context of a listener handler run, for the strand properties under
     * {@link ObservabilityConstants#KEY_OBSERVER_CONTEXT}. With tracing on, the runtime starts the handler span from
     * it as a child of the span that published the message; with only metrics on, it carries the connector's tags to
     * the runtime's handler metrics.
     *
     * @param message the message handed to the handler, or {@code null} for a handler that gets none
     */
    public static ObserverContext createHandlerContext(MqttEventObserver observer, MqttMessage message,
                                                       String topic, String handlerName) {
        if (!isTracingEnabled() && !MqttMetricsUtil.isMetricsEnabled()) {
            return null;
        }
        try {
            ObserverContext context;
            if (isTracingEnabled()) {
                Map<String, String> tags = standardSpanTags(observer, topic);
                tags.put(MqttObservabilityConstants.TAG_HANDLER_NAME, handlerName);
                if (message != null) {
                    tags.putAll(messageTags(message));
                }
                context = new MqttDeliveryObserverContext(tags,
                        message == null ? Map.of() : traceHeadersOf(message.getProperties()));
            } else {
                context = new ObserverContext();
            }
            observer.tagRuntimeContext(context, topic == null ? observer.subscribedDestinations()
                    : observer.destinationOf(topic));
            context.addTag(MqttObservabilityConstants.TAG_HANDLER_NAME, handlerName);
            return context;
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to create the observer context of an MQTT handler", t);
            return null;
        }
    }

    /**
     * Keeps what a settlement through the Caller needs: the delivery, the handler context (whose span it links to)
     * and the message's publish context.
     */
    public static void rememberDelivery(BObject caller, MqttDelivery delivery, ObserverContext handlerContext,
                                        MqttMessage message) {
        if (caller == null) {
            return;
        }
        try {
            if (delivery != null) {
                caller.addNativeData(NATIVE_DELIVERY, delivery);
            }
            if (handlerContext instanceof MqttDeliveryObserverContext) {
                caller.addNativeData(NATIVE_HANDLER_CONTEXT, handlerContext);
            }
            if (message != null && isTracingEnabled()) {
                caller.addNativeData(NATIVE_PUBLISH_CONTEXT, traceHeadersOf(message.getProperties()));
                caller.addNativeData(NATIVE_SPAN_TAGS, linkAttributes(message));
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to keep an MQTT delivery on its Caller", t);
        }
    }

    /**
     * Returns the delivery kept on a Caller, or {@code null}.
     */
    public static MqttDelivery deliveryOf(BObject caller) {
        Object delivery = caller == null ? null : caller.getNativeData(NATIVE_DELIVERY);
        return delivery instanceof MqttDelivery mqttDelivery ? mqttDelivery : null;
    }

    /**
     * Tags the span of a Caller's complete and links it to the span that published the message and to the handler
     * span, unless one of them is already its parent.
     */
    @SuppressWarnings("unchecked")
    public static void traceSettlement(ObserverContext context, BObject caller) {
        BSpan span = spanOf(context);
        if (span == null || caller == null) {
            return;
        }
        try {
            Object attributesValue = caller.getNativeData(NATIVE_SPAN_TAGS);
            Map<String, String> attributes = attributesValue instanceof Map<?, ?> map
                    ? (Map<String, String>) map : Map.of();
            Map<String, String> tags = new HashMap<>(attributes);
            tags.put(MqttObservabilityConstants.TAG_EVENT_STAGE, MqttObservabilityConstants.STAGE_SETTLED);
            span.addTags(tags);
            Map<String, String> parentContext = traceContextOfParent(context);
            Object publishValue = caller.getNativeData(NATIVE_PUBLISH_CONTEXT);
            if (publishValue instanceof Map<?, ?> publishContext && !publishContext.isEmpty()
                    && !MqttSpanLink.sameSpan((Map<String, String>) publishContext, parentContext)) {
                new MqttSpanLink((Map<String, String>) publishContext, attributes).addTo(span);
            }
            Object handlerValue = caller.getNativeData(NATIVE_HANDLER_CONTEXT);
            if (handlerValue instanceof ObserverContext handlerContext && handlerContext.getSpan() != null) {
                Map<String, String> handlerSpanContext = handlerContext.getSpan().extractContextAsHttpHeaders();
                if (!handlerSpanContext.isEmpty() && !MqttSpanLink.sameSpan(handlerSpanContext, parentContext)) {
                    new MqttSpanLink(handlerSpanContext, attributes).addTo(span);
                }
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to trace an MQTT settlement", t);
        }
    }

    /**
     * Starts the span of the acknowledgement a Caller's complete sends on a separate thread, as a child of the
     * complete call's span. The call returns before the acknowledgement is sent, so its own span cannot carry the
     * outcome; this span does, when {@link #finishAcknowledgementSpan} ends it.
     *
     * @return the span, or {@code null} when the call is not traced
     */
    public static BSpan startAcknowledgementSpan(ObserverContext settlementContext, MqttEventObserver observer) {
        BSpan parent = spanOf(settlementContext);
        if (parent == null) {
            return null;
        }
        try {
            String serviceName = settlementContext.getServiceName();
            BSpan span = BSpan.start(parent, serviceName == null ? MqttObservabilityConstants.SERVICE_NAME
                    : serviceName, operationName(MqttObservabilityConstants.OBJECT_CALLER,
                    MqttObservabilityConstants.ACTION_ACKNOWLEDGE), true);
            Map<String, String> tags = standardSpanTags(observer, null);
            tags.put(MqttObservabilityConstants.TAG_MODULE, MqttObservabilityConstants.MODULE_MQTT);
            tags.put(MqttObservabilityConstants.TAG_PROTOCOL, MqttObservabilityConstants.PROTOCOL_MQTT);
            tags.put(MqttObservabilityConstants.TAG_TYPE, observer.getType());
            tags.put(MqttObservabilityConstants.TAG_EVENT_STAGE, MqttObservabilityConstants.STAGE_SETTLED);
            span.addTags(tags);
            return span;
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to start the span of an MQTT acknowledgement", t);
            return null;
        }
    }

    /**
     * Ends the span of an acknowledgement with its outcome: accepted, or released with ack_failed, as the
     * {@code event_total} settled count records it.
     */
    public static void finishAcknowledgementSpan(BSpan span, Throwable error) {
        if (span == null) {
            return;
        }
        try {
            if (error == null) {
                span.addTag(MqttObservabilityConstants.TAG_EVENT_OUTCOME, MqttObservabilityConstants.OUTCOME_ACCEPTED);
            } else {
                span.addTag(MqttObservabilityConstants.TAG_EVENT_OUTCOME, MqttObservabilityConstants.OUTCOME_RELEASED);
                span.addTag(MqttObservabilityConstants.TAG_EVENT_OUTCOME_REASON,
                        MqttObservabilityConstants.REASON_ACK_FAILED);
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to tag the outcome of an MQTT acknowledgement", t);
        }
        finishSpan(span, error != null);
    }

    /**
     * Keeps the publish context and the tags of a message a client received on its Ballerina record, for the span
     * that records the application taking it from a stream.
     */
    public static void rememberMessage(BMap<?, ?> record, MqttMessage message, String topic) {
        if (record == null || message == null || !isTracingEnabled()) {
            return;
        }
        try {
            Map<String, String> tags = messageTags(message);
            if (topic != null) {
                tags.put(MqttObservabilityConstants.TAG_DESTINATION_NAME, topic);
            }
            record.addNativeData(NATIVE_SPAN_TAGS, tags);
            record.addNativeData(NATIVE_PUBLISH_CONTEXT, traceHeadersOf(message.getProperties()));
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to keep the trace context of an MQTT message", t);
        }
    }

    /**
     * Records the application taking a message from a client's stream as a {@code <org>/mqtt/Client:receive} span,
     * a child of the code that took it, linked to the span that published the message. No runtime span covers
     * taking a message from a stream, so the connector starts this one.
     */
    @SuppressWarnings("unchecked")
    public static void traceClientReceive(ObserverContext current, MqttEventObserver observer, BMap<?, ?> record,
                                          String topic) {
        if (!isTracingEnabled() || record == null) {
            return;
        }
        BSpan span = null;
        try {
            BSpan parent = spanOf(current);
            String operationName = operationName(MqttObservabilityConstants.OBJECT_CLIENT,
                    MqttObservabilityConstants.ACTION_RECEIVE);
            String serviceName = current == null || current.getServiceName() == null
                    ? MqttObservabilityConstants.SERVICE_NAME : current.getServiceName();
            span = parent != null ? BSpan.start(parent, serviceName, operationName, true)
                    : BSpan.start(serviceName, operationName, true);
            Map<String, String> tags = standardSpanTags(observer, topic);
            tags.put(MqttObservabilityConstants.TAG_MODULE, MqttObservabilityConstants.MODULE_MQTT);
            tags.put(MqttObservabilityConstants.TAG_PROTOCOL, MqttObservabilityConstants.PROTOCOL_MQTT);
            tags.put(MqttObservabilityConstants.TAG_TYPE, observer.getType());
            tags.put(MqttObservabilityConstants.TAG_DESTINATION_TEMPLATE, observer.destinationOf(topic));
            tags.put(MqttObservabilityConstants.TAG_EVENT_STAGE, MqttObservabilityConstants.STAGE_RECEIVED);
            Object tagsValue = record.getNativeData(NATIVE_SPAN_TAGS);
            Map<String, String> messageTags = tagsValue instanceof Map<?, ?> map ? (Map<String, String>) map
                    : Map.of();
            tags.putAll(messageTags);
            span.addTags(tags);
            Object publishValue = record.getNativeData(NATIVE_PUBLISH_CONTEXT);
            if (publishValue instanceof Map<?, ?> publishContext && !publishContext.isEmpty()) {
                Map<String, String> attributes = new HashMap<>();
                putIfPresent(attributes, MqttObservabilityConstants.TAG_EVENT_POSITION,
                        messageTags.get(MqttObservabilityConstants.TAG_EVENT_POSITION));
                new MqttSpanLink((Map<String, String>) publishContext, attributes).addTo(span);
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to trace an MQTT client receive", t);
        } finally {
            finishSpan(span, false);
        }
    }

    /**
     * Finishes a span the connector started.
     */
    static void finishSpan(BSpan span, boolean failed) {
        if (span == null) {
            return;
        }
        try {
            if (failed) {
                span.addTag(ObservabilityConstants.TAG_KEY_ERROR, ObservabilityConstants.TAG_TRUE_VALUE);
                span.setStatus(StatusCode.ERROR);
            }
            span.finishSpan();
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to finish an MQTT span", t);
        }
    }

    static Map<String, String> standardSpanTags(MqttEventObserver observer, String topic) {
        Map<String, String> tags = new HashMap<>();
        tags.put(MqttObservabilityConstants.TAG_SERVER_ADDRESS, observer.getServerAddress());
        tags.put(MqttObservabilityConstants.TAG_SERVER_PORT, observer.getServerPort());
        tags.put(MqttObservabilityConstants.TAG_DESTINATION_KIND, MqttObservabilityConstants.DESTINATION_KIND_TOPIC);
        if (topic != null && !topic.isEmpty()) {
            tags.put(MqttObservabilityConstants.TAG_DESTINATION_NAME, topic);
            String consumerGroup = observer.consumerGroupOf(topic);
            if (!NONE.equals(consumerGroup)) {
                tags.put(MqttObservabilityConstants.TAG_CONSUMER_GROUP, consumerGroup);
            }
        }
        tags.put(MqttObservabilityConstants.TAG_EVENT_TYPE, MqttObservabilityConstants.EVENT_TYPE_MESSAGE);
        return tags;
    }

    static Map<String, String> messageTags(MqttMessage message) {
        Map<String, String> tags = new HashMap<>();
        tags.put(MqttObservabilityConstants.TAG_EVENT_SIZE, String.valueOf(MqttEventObserver.sizeOf(message)));
        // The packet identifier; QoS 0 messages have none
        if (message.getId() > 0) {
            tags.put(MqttObservabilityConstants.TAG_EVENT_POSITION, String.valueOf(message.getId()));
        }
        MqttProperties properties = message.getProperties();
        if (properties != null && properties.getCorrelationData() != null) {
            putIfPresent(tags, MqttObservabilityConstants.TAG_EVENT_CORRELATION_ID,
                    new String(properties.getCorrelationData(), StandardCharsets.UTF_8));
        }
        return tags;
    }

    /**
     * Returns the W3C trace context carried in a message's user properties, or an empty map when it has no
     * {@code traceparent}.
     */
    static Map<String, String> traceHeadersOf(MqttProperties properties) {
        Map<String, String> traceHeaders = new HashMap<>();
        if (properties == null || properties.getUserProperties() == null) {
            return traceHeaders;
        }
        for (UserProperty property : properties.getUserProperties()) {
            if (property != null && TRACE_HEADERS.contains(property.getKey()) && property.getValue() != null) {
                traceHeaders.putIfAbsent(property.getKey(), property.getValue());
            }
        }
        if (!traceHeaders.containsKey(MqttObservabilityConstants.TRACEPARENT)) {
            traceHeaders.clear();
        }
        return traceHeaders;
    }

    static String operationName(String objectName, String action) {
        Module module = ModuleUtils.getModule();
        String prefix = module == null ? "ballerina/" + MqttObservabilityConstants.MODULE_MQTT
                : module.getOrg() + "/" + module.getName();
        return prefix + "/" + objectName + ":" + action;
    }

    private static Map<String, String> linkAttributes(MqttMessage message) {
        Map<String, String> attributes = new HashMap<>();
        if (message.getId() > 0) {
            attributes.put(MqttObservabilityConstants.TAG_EVENT_POSITION, String.valueOf(message.getId()));
        }
        return attributes;
    }

    private static void putIfPresent(Map<String, String> tags, String key, String value) {
        if (value != null && !value.isEmpty()) {
            tags.put(key, value);
        }
    }

    private static Map<String, String> traceContextOfParent(ObserverContext context) {
        BSpan parentSpan = spanOf(context.getParent());
        return parentSpan == null ? Map.of() : parentSpan.extractContextAsHttpHeaders();
    }

    // Null when tracing is off or the call is not observed. A new context is never created: one without a span
    // becomes the parent of the next observed call on the strand, which then fails to start.
    private static BSpan spanOf(ObserverContext context) {
        return context == null || !isTracingEnabled() ? null : context.getSpan();
    }
}
