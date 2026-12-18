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

import io.ballerina.runtime.api.creators.ValueCreator;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.observability.ObservabilityConstants;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.runtime.observability.metrics.Tag;
import io.ballerina.runtime.observability.tracer.BSpan;
import io.ballerina.runtime.observability.tracer.TracingUtils;
import io.ballerina.stdlib.mqtt.observability.ObservabilityTestSupport.RecordedSpan;
import org.eclipse.paho.mqttv5.common.MqttMessage;
import org.eclipse.paho.mqttv5.common.packet.MqttProperties;
import org.eclipse.paho.mqttv5.common.packet.UserProperty;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.ballerina.stdlib.mqtt.observability.MqttEventObserverTest.message;
import static io.ballerina.stdlib.mqtt.observability.MqttEventObserverTest.subscriptions;

/**
 * Tests the tracing of the MQTT connector against a tracer whose spans record what is set on them.
 */
public class MqttTracingUtilTest {

    private static final String PUBLISHER = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    @BeforeMethod
    public void enableTracing() {
        ObservabilityTestSupport.enableTracing();
    }

    @AfterMethod
    public void disableObservability() {
        ObservabilityTestSupport.disableTracing();
        ObservabilityTestSupport.disableMetrics();
        MqttSpanLink.setSupported(true);
    }

    @Test
    public void testReadsTraceContextFromUserProperties() {
        MqttProperties properties = new MqttProperties();
        properties.setUserProperties(List.of(new UserProperty("traceparent", PUBLISHER),
                new UserProperty("tracestate", "a=b"), new UserProperty("other", "x"),
                new UserProperty("traceparent", "ignored-duplicate")));
        Assert.assertEquals(MqttTracingUtil.traceHeadersOf(properties),
                Map.of("traceparent", PUBLISHER, "tracestate", "a=b"));

        MqttProperties withoutParent = new MqttProperties();
        withoutParent.setUserProperties(List.of(new UserProperty("tracestate", "a=b")));
        Assert.assertTrue(MqttTracingUtil.traceHeadersOf(withoutParent).isEmpty());
        Assert.assertTrue(MqttTracingUtil.traceHeadersOf(new MqttProperties()).isEmpty());
        Assert.assertTrue(MqttTracingUtil.traceHeadersOf(null).isEmpty());
    }

    @Test
    public void testPublishCarriesTheTraceContextOfItsSpan() {
        ObserverContext context = observedCall("ballerina/mqtt/Client:publish");
        MqttMessage message = message(1, "hello");
        message.getProperties().setCorrelationData("req-1".getBytes(StandardCharsets.UTF_8));

        MqttTracingUtil.tracePublish(context, message);

        RecordedSpan span = lastSpan();
        Assert.assertEquals(MqttTracingUtil.traceHeadersOf(message.getProperties()).get("traceparent"),
                span.traceparent());
        Assert.assertEquals(span.attributes.get("event.size"), "5");
        Assert.assertEquals(span.attributes.get("event.correlation_id"), "req-1");
    }

    @Test
    public void testUserSetTraceContextWins() {
        ObserverContext context = observedCall("ballerina/mqtt/Client:publish");
        MqttMessage message = message(1, "hello");
        message.getProperties().setUserProperties(List.of(new UserProperty("traceparent", PUBLISHER)));

        MqttTracingUtil.tracePublish(context, message);

        List<UserProperty> userProperties = message.getProperties().getUserProperties();
        Assert.assertEquals(userProperties.stream().filter(p -> p.getKey().equals("traceparent")).count(), 1);
        Assert.assertEquals(MqttTracingUtil.traceHeadersOf(message.getProperties()).get("traceparent"), PUBLISHER);
    }

    @Test
    public void testPublishWithoutPropertiesGetsThem() {
        ObserverContext context = observedCall("ballerina/mqtt/Client:publish");
        MqttMessage message = message(0, "x");
        message.setProperties(null);

        MqttTracingUtil.tracePublish(context, message);

        Assert.assertNotNull(message.getProperties());
        Assert.assertFalse(MqttTracingUtil.traceHeadersOf(message.getProperties()).isEmpty());
        Assert.assertNull(lastSpan().attributes.get("event.position"));
    }

    @Test
    public void testNothingIsTracedWhenTracingIsOff() {
        ObserverContext context = observedCall("ballerina/mqtt/Client:publish");
        ObservabilityTestSupport.disableTracing();
        MqttMessage message = message(1, "hello");

        MqttTracingUtil.tracePublish(context, message);
        MqttTracingUtil.tracePublish(null, message);
        MqttTracingUtil.rememberMessage(ValueCreator.createMapValue(), message, "t");
        MqttTracingUtil.traceClientReceive(null, observer(), ValueCreator.createMapValue(), "t");

        Assert.assertTrue(MqttTracingUtil.traceHeadersOf(message.getProperties()).isEmpty());
        Assert.assertNull(MqttTracingUtil.createHandlerContext(observer(), message, "t", "onMessage"));
        Assert.assertNull(MqttTracingUtil.currentContext(null));
    }

    @Test
    public void testHandlerContextContinuesThePublisherTrace() {
        MqttEventObserver observer = observer();
        observer.subscribed(subscriptions("$share/g/orders/#"));
        MqttMessage message = message(1, "hello");
        message.setId(42);
        message.getProperties().setUserProperties(List.of(new UserProperty("traceparent", PUBLISHER)));

        ObserverContext context = MqttTracingUtil.createHandlerContext(observer, message, "orders/1", "onMessage");

        Assert.assertTrue(context instanceof MqttDeliveryObserverContext);
        Assert.assertEquals(context.getProperty(ObservabilityConstants.PROPERTY_TRACE_PROPERTIES),
                Map.of("traceparent", PUBLISHER));
        Map<String, String> runtimeTags = tags(context);
        Assert.assertEquals(runtimeTags.get("module"), "mqtt");
        Assert.assertEquals(runtimeTags.get("protocol"), "mqtt");
        Assert.assertEquals(runtimeTags.get("type"), "listener");
        Assert.assertEquals(runtimeTags.get("destination.template"), "orders/#");
        Assert.assertEquals(runtimeTags.get("handler.name"), "onMessage");
        Assert.assertNull(runtimeTags.get("event.position"), "per-message values never reach metric tags");

        BSpan handlerSpan = BSpan.start("svc", "onMessage", false);
        context.setSpan(handlerSpan);
        RecordedSpan span = lastSpan();
        Assert.assertEquals(span.attributes.get("event.position"), "42");
        Assert.assertEquals(span.attributes.get("destination.name"), "orders/1");
        Assert.assertEquals(span.attributes.get("consumer.group"), "g");
        Assert.assertEquals(span.attributes.get("server.address"), "localhost");
        Assert.assertEquals(span.attributes.get("handler.name"), "onMessage");
        context.setSpan(null);
    }

    @Test
    public void testRuntimeStartsTheHandlerSpanAsThePublishersChild() {
        // The publisher: a publish span whose context goes into the message
        ObserverContext publish = observedCall("ballerina/mqtt/Client:publish");
        RecordedSpan publishSpan = lastSpan();
        MqttMessage message = message(1, "hello");
        MqttTracingUtil.tracePublish(publish, message);

        // The listener: the runtime starts the handler span from the context the connector hands it
        ObserverContext handler = MqttTracingUtil.createHandlerContext(observer(), message, "t", "onMessage");
        handler.setServiceName("svc");
        handler.setOperationName("svc:onMessage");
        TracingUtils.startObservation(handler, false);

        RecordedSpan handlerSpan = lastSpan();
        Assert.assertEquals(handlerSpan.context.getTraceId(), publishSpan.context.getTraceId());
        Assert.assertEquals(handlerSpan.parentSpanId, publishSpan.context.getSpanId());
        Assert.assertEquals(handlerSpan.attributes.get("handler.name"), "onMessage");

        // A message without a trace context starts a new trace
        ObserverContext orphan = MqttTracingUtil.createHandlerContext(observer(), message(1, "x"), "t", "onMessage");
        orphan.setServiceName("svc");
        orphan.setOperationName("svc:onMessage");
        TracingUtils.startObservation(orphan, false);
        Assert.assertNull(lastSpan().parentSpanId);
    }

    @Test
    public void testHandlerContextWithoutAMessage() {
        ObserverContext context = MqttTracingUtil.createHandlerContext(observer(), null, null, "onError");
        Assert.assertNotNull(context);
        Assert.assertNull(context.getProperty(ObservabilityConstants.PROPERTY_TRACE_PROPERTIES));
        Assert.assertEquals(tags(context).get("destination.template"), "none");
    }

    @Test
    public void testHandlerContextWithOnlyMetrics() {
        ObservabilityTestSupport.disableTracing();
        ObservabilityTestSupport.enableMetrics();
        ObserverContext context = MqttTracingUtil.createHandlerContext(observer(), message(1, "x"), "t",
                "onMessage");
        Assert.assertNotNull(context);
        Assert.assertFalse(context instanceof MqttDeliveryObserverContext);
        Assert.assertEquals(tags(context).get("handler.name"), "onMessage");
    }

    @Test
    public void testSettlementLinksToThePublisherAndToTheHandlerWhenNotItsParent() {
        MqttEventObserver observer = observer();
        MqttMessage message = message(1, "x");
        message.setId(7);
        message.getProperties().setUserProperties(List.of(new UserProperty("traceparent", PUBLISHER)));
        ObserverContext handlerContext = MqttTracingUtil.createHandlerContext(observer, message, "t", "onMessage");
        handlerContext.setSpan(BSpan.start("svc", "onMessage", false));
        RecordedSpan handlerSpan = lastSpan();
        BObject caller = ObservabilityTestSupport.nativeDataObject();
        MqttDelivery delivery = observer.received(message, "t");
        MqttTracingUtil.rememberDelivery(caller, delivery, handlerContext, message);
        Assert.assertSame(MqttTracingUtil.deliveryOf(caller), delivery);

        // Settled later, outside the handler: the settlement span's parent is some other span
        ObserverContext settlement = observedCall("ballerina/mqtt/Caller:complete");
        settlement.setParent(observedCall("elsewhere"));
        RecordedSpan settlementSpan = spans().get(spans().size() - 2);
        MqttTracingUtil.traceSettlement(settlement, caller);
        // The call returns before the acknowledgement is sent: the outcome is on the acknowledgement's span
        Assert.assertNull(settlementSpan.attributes.get("event.outcome"));

        Assert.assertEquals(settlementSpan.attributes.get("event.stage"), "settled");
        Assert.assertEquals(settlementSpan.attributes.get("event.position"), "7");
        Assert.assertEquals(settlementSpan.links.size(), 2);
        Assert.assertEquals(settlementSpan.links.get(0).getTraceId(), "4bf92f3577b34da6a3ce929d0e0e4736");
        Assert.assertEquals(settlementSpan.links.get(1).getSpanId(), handlerSpan.context.getSpanId());
        Assert.assertEquals(settlementSpan.linkAttributes.get(0).get("event.position"), "7");
    }

    @Test
    public void testSettlementInsideTheHandlerDoesNotLinkToItsParent() {
        MqttEventObserver observer = observer();
        MqttMessage message = message(1, "x");
        ObserverContext handlerContext = MqttTracingUtil.createHandlerContext(observer, message, "t", "onMessage");
        handlerContext.setSpan(BSpan.start("svc", "onMessage", false));
        BObject caller = ObservabilityTestSupport.nativeDataObject();
        MqttTracingUtil.rememberDelivery(caller, observer.received(message, "t"), handlerContext, message);

        ObserverContext settlement = observedCall("ballerina/mqtt/Caller:complete");
        settlement.setParent(handlerContext);
        MqttTracingUtil.traceSettlement(settlement, caller);

        // The message had no publisher context and the handler span is the parent: nothing to link
        Assert.assertTrue(lastSpan().links.isEmpty());
        Assert.assertEquals(lastSpan().attributes.get("event.stage"), "settled");
    }

    @Test
    public void testSettlementWithoutKeptDelivery() {
        ObserverContext settlement = observedCall("ballerina/mqtt/Caller:complete");
        MqttTracingUtil.traceSettlement(settlement, ObservabilityTestSupport.nativeDataObject());
        MqttTracingUtil.traceSettlement(settlement, null);
        MqttTracingUtil.traceSettlement(null, ObservabilityTestSupport.nativeDataObject());
        MqttTracingUtil.rememberDelivery(null, null, null, null);
        Assert.assertNull(MqttTracingUtil.deliveryOf(null));
        Assert.assertEquals(lastSpan().attributes.get("event.stage"), "settled");
        Assert.assertTrue(lastSpan().links.isEmpty());
    }

    @Test
    public void testAcknowledgementSpanCarriesTheOutcome() {
        ObserverContext settlement = observedCall("ballerina/mqtt/Caller:complete");
        settlement.setServiceName("orders");
        RecordedSpan completeSpan = lastSpan();

        BSpan accepted = MqttTracingUtil.startAcknowledgementSpan(settlement, observer());
        RecordedSpan acceptedSpan = lastSpan();
        Assert.assertFalse(acceptedSpan.ended, "open until the acknowledgement is sent");
        MqttTracingUtil.finishAcknowledgementSpan(accepted, null);

        Assert.assertEquals(acceptedSpan.name, "ballerina/mqtt/Caller:acknowledge");
        Assert.assertEquals(acceptedSpan.parentSpanId, completeSpan.context.getSpanId());
        Assert.assertTrue(acceptedSpan.ended);
        Assert.assertEquals(acceptedSpan.attributes.get("event.stage"), "settled");
        Assert.assertEquals(acceptedSpan.attributes.get("event.outcome"), "accepted");
        Assert.assertEquals(acceptedSpan.attributes.get("module"), "mqtt");
        Assert.assertEquals(acceptedSpan.attributes.get("type"), "listener");

        // A failed acknowledgement agrees with the metric: released, ack_failed, and an error
        BSpan failed = MqttTracingUtil.startAcknowledgementSpan(observedCall("complete"), observer());
        RecordedSpan failedSpan = lastSpan();
        MqttTracingUtil.finishAcknowledgementSpan(failed, new IllegalStateException("not connected"));
        Assert.assertEquals(failedSpan.attributes.get("event.outcome"), "released");
        Assert.assertEquals(failedSpan.attributes.get("event.outcome_reason"), "ack_failed");
        Assert.assertEquals(failedSpan.attributes.get(ObservabilityConstants.TAG_KEY_ERROR),
                ObservabilityConstants.TAG_TRUE_VALUE);

        // Not traced: nothing to start or finish
        Assert.assertNull(MqttTracingUtil.startAcknowledgementSpan(null, observer()));
        MqttTracingUtil.finishAcknowledgementSpan(null, null);
    }

    @Test
    public void testClientReceiveSpanLinksToThePublisher() {
        MqttEventObserver observer = new MqttEventObserver(true, MqttObservabilityConstants.TYPE_CLIENT,
                "tcp://localhost:1883");
        observer.subscribed(subscriptions("replies/#"));
        MqttMessage message = message(1, "abc");
        message.setId(3);
        message.getProperties().setUserProperties(List.of(new UserProperty("traceparent", PUBLISHER)));
        BMap<BString, Object> record = ValueCreator.createMapValue();
        MqttTracingUtil.rememberMessage(record, message, "replies/9");

        MqttTracingUtil.traceClientReceive(null, observer, record, "replies/9");

        RecordedSpan span = lastSpan();
        Assert.assertEquals(span.name, "ballerina/mqtt/Client:receive");
        Assert.assertTrue(span.ended);
        Assert.assertEquals(span.attributes.get("module"), "mqtt");
        Assert.assertEquals(span.attributes.get("type"), "client");
        Assert.assertEquals(span.attributes.get("destination.template"), "replies/#");
        Assert.assertEquals(span.attributes.get("destination.name"), "replies/9");
        Assert.assertEquals(span.attributes.get("event.stage"), "received");
        Assert.assertEquals(span.attributes.get("event.position"), "3");
        Assert.assertEquals(span.links.size(), 1);
        Assert.assertEquals(span.linkAttributes.get(0).get("event.position"), "3");
    }

    @Test
    public void testClientReceiveSpanIsAChildOfTheCaller() {
        ObserverContext caller = observedCall("caller");
        MqttTracingUtil.traceClientReceive(caller, observer(), ValueCreator.createMapValue(), null);
        RecordedSpan span = lastSpan();
        Assert.assertEquals(span.name, "ballerina/mqtt/Client:receive");
        Assert.assertTrue(span.links.isEmpty());
        MqttTracingUtil.traceClientReceive(caller, observer(), null, null);
    }

    @Test
    public void testSpanLinksAreSkippedWhereUnsupported() {
        MqttSpanLink.setSupported(false);
        BSpan span = BSpan.start("svc", "op", true);
        new MqttSpanLink(Map.of("traceparent", PUBLISHER), Map.of()).addTo(span);
        Assert.assertTrue(lastSpan().links.isEmpty());
        Assert.assertFalse(MqttSpanLink.isSupported());
    }

    @Test
    public void testSameSpan() {
        String other = "00-4bf92f3577b34da6a3ce929d0e0e4736-1111111111111111-01";
        Assert.assertTrue(MqttSpanLink.sameSpan(Map.of("traceparent", PUBLISHER), Map.of("traceparent", PUBLISHER)));
        Assert.assertFalse(MqttSpanLink.sameSpan(Map.of("traceparent", PUBLISHER), Map.of("traceparent", other)));
        Assert.assertFalse(MqttSpanLink.sameSpan(Map.of("traceparent", PUBLISHER), Map.of()));
        Assert.assertFalse(MqttSpanLink.sameSpan(null, Map.of("traceparent", PUBLISHER)));
        Assert.assertFalse(MqttSpanLink.sameSpan(Map.of("traceparent", "bad"), Map.of("traceparent", "bad")));
    }

    @Test
    public void testFinishSpanMarksFailures() {
        MqttTracingUtil.finishSpan(BSpan.start("svc", "op", true), true);
        Assert.assertEquals(lastSpan().attributes.get(ObservabilityConstants.TAG_KEY_ERROR),
                ObservabilityConstants.TAG_TRUE_VALUE);
        Assert.assertTrue(lastSpan().ended);
        MqttTracingUtil.finishSpan(null, true);
    }

    @Test
    public void testOperationNameWithoutAModule() {
        Assert.assertEquals(MqttTracingUtil.operationName("Client", "receive"), "ballerina/mqtt/Client:receive");
    }

    private static MqttEventObserver observer() {
        return new MqttEventObserver(true, MqttObservabilityConstants.TYPE_LISTENER, "tcp://localhost:1883");
    }

    private static ObserverContext observedCall(String operation) {
        ObserverContext context = new ObserverContext();
        context.setSpan(BSpan.start("svc", operation, true));
        return context;
    }

    private static List<RecordedSpan> spans() {
        return ObservabilityTestSupport.spans();
    }

    private static RecordedSpan lastSpan() {
        List<RecordedSpan> spans = spans();
        return spans.get(spans.size() - 1);
    }

    private static Map<String, String> tags(ObserverContext context) {
        Map<String, String> tags = new HashMap<>();
        for (Tag tag : context.getAllTags()) {
            tags.put(tag.getKey(), tag.getValue());
        }
        return tags;
    }
}
