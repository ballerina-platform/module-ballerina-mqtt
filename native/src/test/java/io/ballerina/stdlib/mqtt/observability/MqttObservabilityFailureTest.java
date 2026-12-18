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
import io.ballerina.runtime.api.Runtime;
import io.ballerina.runtime.api.creators.ValueCreator;
import io.ballerina.runtime.api.repository.Repository;
import io.ballerina.runtime.api.types.Parameter;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.values.BArray;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.runtime.observability.tracer.BSpan;
import io.ballerina.stdlib.mqtt.utils.ModuleUtils;
import io.ballerina.stdlib.mqtt.utils.MqttConstants;
import org.eclipse.paho.mqttv5.client.MqttClientException;
import org.eclipse.paho.mqttv5.common.MqttException;
import org.eclipse.paho.mqttv5.common.MqttMessage;
import org.eclipse.paho.mqttv5.common.packet.MqttProperties;
import org.eclipse.paho.mqttv5.common.packet.UserProperty;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.AbstractList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static io.ballerina.stdlib.mqtt.observability.MqttEventObserverTest.message;
import static io.ballerina.stdlib.mqtt.observability.MqttEventObserverTest.subscriptions;
import static io.ballerina.stdlib.mqtt.observability.ObservabilityTestSupport.counter;
import static io.ballerina.stdlib.mqtt.observability.ObservabilityTestSupport.stub;

/**
 * Tests that a failure inside observability, in the metric registry, a span or the values it reads, never reaches
 * messaging: every entry point the connector calls returns normally.
 */
public class MqttObservabilityFailureTest {

    private static final String TRACEPARENT = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

    @BeforeMethod
    public void enableObservability() {
        ObservabilityTestSupport.enableMetrics();
        ObservabilityTestSupport.enableTracing();
    }

    @AfterMethod
    public void restore() {
        ObservabilityTestSupport.failRegistry(false);
        ObservabilityTestSupport.failSpans(false);
        ObservabilityTestSupport.unsupportLinks(false);
        MqttSpanLink.setSupported(true);
        ObservabilityTestSupport.disableTracing();
        ObservabilityTestSupport.disableMetrics();
        ModuleUtils.setModule(environment(null));
    }

    @Test
    public void testObserverEntryPointsSurviveAFailingMetricsCheck() {
        MqttEventObserver listener = listener();
        MqttDelivery tracked = listener.received(message(1, "x"), "events");
        MqttEventObserver lostConnection = listener();
        lostConnection.received(message(1, "x"), "events");
        MqttEventObserver client = client();
        BMap<BString, Object> queued = record("replies/1");
        client.clientReceived(message(1, "x"), "replies/1", queued);

        MqttMetricsUtil.setMetricsEnabledCheck(() -> {
            throw new IllegalStateException("The metrics setting could not be read");
        });

        listener.published("t", true, 1);
        MqttDelivery delivery = listener.received(message(1, "y"), "events");
        Assert.assertNotNull(delivery);
        listener.skipped(delivery, MqttObservabilityConstants.REASON_NO_HANDLER_MATCHED);
        listener.settled(tracked, null);
        listener.autoSettled(listener.received(message(1, "z"), "events"), MqttObservabilityConstants.NONE);
        listener.linkState(true);
        client.clientReceived(message(1, "x"), "replies/2", record("replies/2"));
        client.unbuffered(queued);
        lostConnection.stopFailed(new MqttException(MqttClientException.REASON_CODE_CLIENT_ALREADY_DISCONNECTED),
                lostConnection.connectionGeneration());
        listener.closed();
        BObject attached = ObservabilityTestSupport.nativeDataObject();
        MqttEventObserver.attachToListener(attached, StringUtils.fromString("tcp://broker"), null);
        Assert.assertFalse(MqttEventObserver.of(attached).isEnabled(), "nothing is attached when attaching fails");
        Assert.assertEquals(listener.inflight(), 0);
    }

    @Test
    public void testSubscriptionBookkeepingSurvivesBrokenInputs() {
        MqttEventObserver observer = listener();
        BArray broken = stub(BArray.class, (proxy, method, args) -> {
            throw new IllegalStateException("The subscriptions could not be read");
        });
        Object named = observer.subscribed(broken);
        Assert.assertTrue(named instanceof List<?> list && list.isEmpty());
        observer.subscribeAcknowledged(broken, new int[]{0}, List.of(new MqttEventObserver.Subscription("a", "none")));
        List<Object> unreadable = new AbstractList<>() {
            @Override
            public Object get(int index) {
                throw new IllegalStateException("The filters could not be read");
            }

            @Override
            public int size() {
                return 1;
            }
        };
        observer.subscribeFailed(unreadable);
        Assert.assertEquals(observer.subscribedDestinations(), "none");
    }

    @Test
    public void testFailedOperationWithAnUnreadableCause() {
        MqttEventObserver observer = listener();
        observer.linkState(true);
        observer.failed(new RuntimeException("outer") {
            @Override
            public synchronized Throwable getCause() {
                throw new IllegalStateException("The cause could not be read");
            }
        });
        Assert.assertEquals(ObservabilityTestSupport.gauge("event_links_active", Map.of("type", "listener")), 1.0);
    }

    @Test
    public void testMetricsSurviveAFailingRegistry() {
        // A new server gives new series, which the failing registry refuses to create
        MqttEventObserver observer = new MqttEventObserver(true, MqttObservabilityConstants.TYPE_LISTENER,
                "tcp://failing-registry:1883");
        ObservabilityTestSupport.failRegistry(true);

        MqttDelivery delivery = observer.received(message(1, "payload"), "events");
        observer.published("events", true, 7);
        observer.linkState(true);
        observer.settled(delivery, null);
        observer.closed();

        ObservabilityTestSupport.failRegistry(false);
        Assert.assertEquals(counter("event_total", Map.of("server.address", "failing-registry")), 0);
        Assert.assertTrue(delivery.isFinished());
    }

    @Test
    public void testMetricsIgnoreWhatHasNothingToCount() {
        MqttEventObserverContext context = new MqttEventObserverContext(
                MqttObservabilityConstants.TYPE_CLIENT, null, null, "");
        MqttMetricsUtil.reportEventStage(context, "received", "success", null, null, 0);
        MqttMetricsUtil.reportEventStage(context, "received", "success", null, null, 1);
        MqttMetricsUtil.reportBytesTransferred(context, "inbound", 0);
        Map<String, String> tags = Map.of("module", "mqtt", "server.address", "none", "server.port", "none",
                "destination.template", "none", "event.outcome_reason", "none", "handler.name", "none");
        Assert.assertEquals(counter("event_total", tags), 1);
        Assert.assertEquals(counter("event_bytes_transferred_total", Map.of("server.address", "none")), 0);

        MqttMetricsUtil.setMetricsEnabledCheck(() -> false);
        MqttMetricsUtil.reportEventStage(context, "received", "success", null, null, 1);
        MqttMetricsUtil.reportBytesTransferred(context, "inbound", 5);
        MqttMetricsUtil.reportLinksActive(context, 1);
        MqttMetricsUtil.reportInProgress(context, "inflight", 1);
        Assert.assertEquals(counter("event_total", tags), 1);
    }

    @Test
    public void testTracingSurvivesFailingSpans() {
        MqttEventObserver observer = listener();
        ObserverContext call = new ObserverContext();
        call.setSpan(BSpan.start("svc", "ballerina/mqtt/Client:publish", true));
        MqttMessage published = message(1, "x");
        published.getProperties().setUserProperties(List.of(new UserProperty("traceparent", TRACEPARENT)));
        ObserverContext handler = MqttTracingUtil.createHandlerContext(observer, published, "t", "onMessage");
        BObject caller = ObservabilityTestSupport.nativeDataObject();
        MqttTracingUtil.rememberDelivery(caller, observer.received(published, "t"), handler, published);
        BMap<BString, Object> pulled = ValueCreator.createMapValue();
        MqttTracingUtil.rememberMessage(pulled, published, "t");

        ObservabilityTestSupport.failSpans(true);

        MqttTracingUtil.tracePublish(call, message(1, "y"));
        handler.setSpan(BSpan.start("svc", "onMessage", false));
        MqttTracingUtil.traceSettlement(call, caller);
        Assert.assertNull(MqttTracingUtil.startAcknowledgementSpan(call, observer));
        MqttTracingUtil.finishAcknowledgementSpan(BSpan.start("svc", "acknowledge", true), null);
        MqttTracingUtil.traceClientReceive(null, observer, pulled, "t");
        MqttTracingUtil.finishSpan(BSpan.start("svc", "op", true), true);
        Assert.assertNotNull(handler.getSpan());
    }

    @Test
    public void testTracingSurvivesUnreadableValues() {
        MqttEventObserver observer = listener();
        MqttMessage unreadable = new MqttMessage("x".getBytes()) {
            @Override
            public MqttProperties getProperties() {
                throw new IllegalStateException("The properties could not be read");
            }
        };
        Assert.assertNull(MqttTracingUtil.createHandlerContext(observer, unreadable, "t", "onMessage"));

        BObject brokenCaller = stub(BObject.class, (proxy, method, args) -> {
            throw new IllegalStateException("The Caller could not keep native data");
        });
        MqttTracingUtil.rememberDelivery(brokenCaller, observer.received(message(1, "x"), "t"), null, null);

        BMap<?, ?> brokenRecord = stub(BMap.class, (proxy, method, args) -> {
            throw new IllegalStateException("The record could not keep native data");
        });
        MqttTracingUtil.rememberMessage(brokenRecord, message(1, "x"), "t");
        Assert.assertNull(MqttTracingUtil.deliveryOf(ObservabilityTestSupport.nativeDataObject()));
    }

    @Test
    public void testSpanLinksStopOnARuntimeWithoutThem() {
        ObservabilityTestSupport.unsupportLinks(true);
        MqttSpanLink link = new MqttSpanLink(Map.of("traceparent", TRACEPARENT), Map.of());
        link.addTo(BSpan.start("svc", "op", true));
        Assert.assertFalse(MqttSpanLink.isSupported(), "the first NoSuchMethodError turns links off");
        // Later links are skipped without calling the runtime
        link.addTo(BSpan.start("svc", "op", true));
        Assert.assertFalse(MqttSpanLink.sameSpan(Map.of("traceparent", TRACEPARENT), null));
    }

    @Test
    public void testHandlerContextWithoutPublisherAndFailingSpan() {
        MqttDeliveryObserverContext context = new MqttDeliveryObserverContext(Map.of("k", "v"), null);
        ObservabilityTestSupport.failSpans(true);
        context.setSpan(BSpan.start("svc", "onMessage", false));
        Assert.assertNotNull(context.getSpan());
    }

    @Test
    public void testTracingEdgeValues() {
        MqttEventObserver observer = listener();
        // A delivery kept without a handler span or a message
        BObject caller = ObservabilityTestSupport.nativeDataObject();
        MqttTracingUtil.rememberDelivery(caller, null, new ObserverContext(), null);
        Assert.assertNull(MqttTracingUtil.deliveryOf(caller));

        // A message kept without a topic, then taken by observed code that names its service
        BMap<BString, Object> pulled = ValueCreator.createMapValue();
        MqttTracingUtil.rememberMessage(pulled, message(1, "x"), null);
        ObserverContext current = new ObserverContext();
        current.setServiceName("orders");
        current.setSpan(BSpan.start("orders", "process", false));
        MqttTracingUtil.traceClientReceive(current, observer, pulled, null);
        List<ObservabilityTestSupport.RecordedSpan> spans = ObservabilityTestSupport.spans();
        ObservabilityTestSupport.RecordedSpan receive = spans.get(spans.size() - 1);
        Assert.assertEquals(receive.name, "ballerina/mqtt/Client:receive");
        Assert.assertTrue(receive.links.isEmpty(), "a message without trace context has nothing to link to");

        // Trace headers with missing keys and values, and no correlation data
        MqttProperties properties = new MqttProperties();
        properties.setUserProperties(List.of(new UserProperty("traceparent", TRACEPARENT),
                new UserProperty("baggage", "")));
        Assert.assertEquals(MqttTracingUtil.traceHeadersOf(properties),
                Map.of("traceparent", TRACEPARENT, "baggage", ""));
        Assert.assertFalse(MqttTracingUtil.messageTags(message(0, "x")).containsKey("event.correlation_id"));

        // The span name follows the module's organization and name once the module is known
        ModuleUtils.setModule(environment(new Module("ballerina", "mqtt", "1")));
        Assert.assertEquals(MqttTracingUtil.operationName("Client", "receive"), "ballerina/mqtt/Client:receive");
    }

    @Test
    public void testSettlementLinkSkipsAPublisherThatIsItsParent() {
        MqttEventObserver observer = listener();
        ObserverContext publisher = new ObserverContext();
        publisher.setSpan(BSpan.start("svc", "publish", true));
        List<ObservabilityTestSupport.RecordedSpan> spans = ObservabilityTestSupport.spans();
        String publisherParent = spans.get(spans.size() - 1).traceparent();
        MqttMessage published = message(1, "x");
        published.getProperties().setUserProperties(List.of(new UserProperty("traceparent", publisherParent)));
        BObject caller = ObservabilityTestSupport.nativeDataObject();
        MqttTracingUtil.rememberDelivery(caller, observer.received(published, "t"), null, published);

        // Settled in the publisher's own trace, directly under the publish span
        ObserverContext settlement = new ObserverContext();
        settlement.setSpan(BSpan.start("svc", "ballerina/mqtt/Caller:complete", true));
        settlement.setParent(publisher);
        MqttTracingUtil.traceSettlement(settlement, caller);

        spans = ObservabilityTestSupport.spans();
        Assert.assertTrue(spans.get(spans.size() - 1).links.isEmpty(), "no link to a span that is the parent");
    }

    @Test
    public void testAttachWithNothingToObserve() {
        MqttMetricsUtil.setMetricsEnabledCheck(() -> false);
        MqttTracingUtil.setTracingEnabledCheck(() -> false);
        BObject client = ObservabilityTestSupport.nativeDataObject();
        MqttEventObserver.attachToClient(client, StringUtils.fromString("tcp://broker"), null);
        MqttEventObserver.attachToClient(null, StringUtils.fromString("tcp://broker"), null);
        Assert.assertFalse(MqttEventObserver.of(client).isEnabled());
        MqttTracingUtil.setTracingEnabledCheck(ObserveUtils::isTracingEnabled);
    }

    @Test
    public void testObserverIgnoresMissingValues() {
        MqttEventObserver observer = listener();
        Assert.assertNotNull(observer.received(null, "t"));
        observer.skipped(null, MqttObservabilityConstants.REASON_NO_HANDLER_MATCHED);
        observer.settled(null, null);
        observer.clientReceived(null, "t", null);
        observer.clientReceived(message(1, "x"), "t", null);
        observer.subscribed(null);
        observer.subscribeAcknowledged(subscriptions("a"), new int[]{0}, List.of());
        observer.shareWith(null);
        observer.tagRuntimeContext(null, "t");
        ObserverContext context = new ObserverContext();
        observer.tagRuntimeContext(context, "");
        Assert.assertEquals(context.getTag("destination.template").getValue(), "none");
        Assert.assertNull(observer.tagRuntimeCall(null, "t"));
        Assert.assertEquals(observer.inflight(), 0);
    }

    private static MqttEventObserver listener() {
        return new MqttEventObserver(true, MqttObservabilityConstants.TYPE_LISTENER, "tcp://localhost:1883");
    }

    private static MqttEventObserver client() {
        return new MqttEventObserver(true, MqttObservabilityConstants.TYPE_CLIENT, "tcp://localhost:1883");
    }

    private static BMap<BString, Object> record(String topic) {
        BMap<BString, Object> record = ValueCreator.createMapValue();
        record.put(MqttConstants.TOPIC, StringUtils.fromString(topic));
        return record;
    }

    // An environment whose only use is to name the current module
    private static Environment environment(Module module) {
        return new Environment() {
            @Override
            public String getFunctionName() {
                return null;
            }

            @Override
            public Parameter[] getFunctionPathParameters() {
                return new Parameter[0];
            }

            @Override
            public <T> T yieldAndRun(Supplier<T> supplier) {
                return supplier.get();
            }

            @Override
            public Runtime getRuntime() {
                return null;
            }

            @Override
            public Module getCurrentModule() {
                return module;
            }

            @Override
            public int getStrandId() {
                return 0;
            }

            @Override
            public String getStrandName() {
                return null;
            }

            @Override
            public void setStrandLocal(String key, Object value) {
            }

            @Override
            public Object getStrandLocal(String key) {
                return null;
            }

            @Override
            public Repository getRepository() {
                return null;
            }
        };
    }
}
