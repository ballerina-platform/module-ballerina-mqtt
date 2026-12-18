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

import io.ballerina.runtime.api.creators.TypeCreator;
import io.ballerina.runtime.api.creators.ValueCreator;
import io.ballerina.runtime.api.types.PredefinedTypes;
import io.ballerina.runtime.api.utils.StringUtils;
import io.ballerina.runtime.api.values.BArray;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.observability.metrics.Metric;
import io.ballerina.stdlib.mqtt.utils.MqttConstants;
import org.eclipse.paho.mqttv5.client.MqttClientException;
import org.eclipse.paho.mqttv5.common.MqttException;
import org.eclipse.paho.mqttv5.common.MqttMessage;
import org.eclipse.paho.mqttv5.common.packet.MqttProperties;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.ballerina.stdlib.mqtt.observability.ObservabilityTestSupport.counter;
import static io.ballerina.stdlib.mqtt.observability.ObservabilityTestSupport.gauge;
import static io.ballerina.stdlib.mqtt.observability.ObservabilityTestSupport.metrics;
import static io.ballerina.stdlib.mqtt.observability.ObservabilityTestSupport.tagsOf;

/**
 * Tests the {@code event_*} metrics and the bookkeeping of the MQTT event observer.
 */
public class MqttEventObserverTest {

    private static final String EVENTS = "event_total";
    private static final String INPROGRESS = "event_inprogress";
    private static final String LINKS = "event_links_active";
    private static final String BYTES = "event_bytes_transferred_total";
    private static final Set<String> EVENT_TOTAL_TAGS = Set.of("module", "protocol", "type", "server.address",
            "server.port", "destination.template", "destination.kind", "consumer.group", "destination.partition",
            "event.stage", "event.outcome", "event.outcome_reason", "handler.name", "event.type", "event.backfill");

    @BeforeMethod
    public void enableMetrics() {
        ObservabilityTestSupport.enableMetrics();
    }

    @AfterMethod
    public void disableMetrics() {
        ObservabilityTestSupport.disableMetrics();
    }

    @Test
    public void testParsesServerUris() {
        Assert.assertEquals(MqttEventObserver.parseServerUri("tcp://Broker.Example.com:1884"),
                new String[]{"broker.example.com", "1884"});
        Assert.assertEquals(MqttEventObserver.parseServerUri("ssl://broker"), new String[]{"broker", "8883"});
        Assert.assertEquals(MqttEventObserver.parseServerUri("mqtts://broker"), new String[]{"broker", "8883"});
        Assert.assertEquals(MqttEventObserver.parseServerUri("ws://broker/mqtt"), new String[]{"broker", "80"});
        Assert.assertEquals(MqttEventObserver.parseServerUri("wss://user:secret@broker?x=1"),
                new String[]{"broker", "443"});
        Assert.assertEquals(MqttEventObserver.parseServerUri("tcp://[::1]:1883"), new String[]{"::1", "1883"});
        Assert.assertEquals(MqttEventObserver.parseServerUri("tcp://[::1]"), new String[]{"::1", "1883"});
        Assert.assertEquals(MqttEventObserver.parseServerUri("localhost"), new String[]{"localhost", "1883"});
        Assert.assertEquals(MqttEventObserver.parseServerUri("local://broker"), new String[]{"broker", "none"});
        Assert.assertEquals(MqttEventObserver.parseServerUri("tcp://broker:"), new String[]{"broker", "1883"});
        Assert.assertEquals(MqttEventObserver.parseServerUri("tcp://[::1"), new String[]{"none", "none"});
        Assert.assertEquals(MqttEventObserver.parseServerUri("tcp://:1883"), new String[]{"none", "none"});
        Assert.assertEquals(MqttEventObserver.parseServerUri(" "), new String[]{"none", "none"});
        Assert.assertEquals(MqttEventObserver.parseServerUri(null), new String[]{"none", "none"});
    }

    @Test
    public void testAttachUsesTheFirstConfiguredServerUri() {
        BObject client = ObservabilityTestSupport.nativeDataObject();
        BMap<BString, Object> connectionConfig = ValueCreator.createMapValue();
        connectionConfig.put(MqttConstants.SERVER_URIS, ValueCreator.createArrayValue(new BString[]{
                StringUtils.fromString("ssl://first.example.com"), StringUtils.fromString("tcp://second:1883")}));
        BMap<BString, Object> configuration = ValueCreator.createMapValue();
        configuration.put(MqttConstants.CONNECTION_CONFIGURATION, connectionConfig);

        MqttEventObserver.attachToClient(client, StringUtils.fromString("tcp://ignored:1883"), configuration);

        MqttEventObserver observer = MqttEventObserver.of(client);
        Assert.assertTrue(observer.isEnabled());
        Assert.assertEquals(observer.getServerAddress(), "first.example.com");
        Assert.assertEquals(observer.getServerPort(), "8883");
        Assert.assertEquals(observer.getType(), MqttObservabilityConstants.TYPE_CLIENT);
        // The link series exists at 0 before the first connection
        Assert.assertEquals(metrics(LINKS, Map.of("type", "client")).size(), 1);
        Assert.assertEquals(gauge(LINKS, Map.of("type", "client")), 0.0);
    }

    @Test
    public void testAttachListenerWithoutServerUris() {
        BObject listener = ObservabilityTestSupport.nativeDataObject();
        MqttEventObserver.attachToListener(listener, StringUtils.fromString("tcp://broker:1885"),
                ValueCreator.createMapValue());
        MqttEventObserver observer = MqttEventObserver.of(listener);
        Assert.assertEquals(observer.getServerAddress(), "broker");
        Assert.assertEquals(observer.getServerPort(), "1885");
        Assert.assertEquals(observer.getType(), MqttObservabilityConstants.TYPE_LISTENER);

        BObject caller = ObservabilityTestSupport.nativeDataObject();
        observer.shareWith(caller);
        Assert.assertSame(MqttEventObserver.of(caller), observer);
    }

    @Test
    public void testNothingIsAttachedWhenMetricsAreDisabled() {
        ObservabilityTestSupport.disableMetrics();
        BObject client = ObservabilityTestSupport.nativeDataObject();
        MqttEventObserver.attachToClient(client, StringUtils.fromString("tcp://broker"), null);
        MqttEventObserver observer = MqttEventObserver.of(client);
        Assert.assertFalse(observer.isEnabled());
        Assert.assertSame(observer, MqttEventObserver.of(null));
        Assert.assertFalse(MqttEventObserver.of(ObservabilityTestSupport.nativeDataObject()).isEnabled());
    }

    @Test
    public void testDisabledObserverRecordsNothing() {
        MqttEventObserver observer = MqttEventObserver.of(null);
        MqttDelivery delivery = observer.received(message(1, "payload"), "topic");
        Assert.assertNotNull(delivery);
        observer.settled(delivery, null);
        observer.autoSettled(delivery, MqttObservabilityConstants.NONE);
        observer.skipped(delivery, MqttObservabilityConstants.REASON_NO_HANDLER_MATCHED);
        observer.published("topic", true, 10);
        observer.clientReceived(message(1, "payload"), "topic", record("topic"));
        observer.unbuffered(record("topic"));
        observer.subscribeFailed(observer.subscribed(subscriptions("topic")));
        observer.subscribed(subscriptions("topic"));
        observer.linkState(true);
        observer.failed(new IOException("down"));
        observer.closed();
        observer.shareWith(ObservabilityTestSupport.nativeDataObject());
        Assert.assertEquals(metrics(EVENTS, Map.of()).size(), 0);
        Assert.assertEquals(metrics(LINKS, Map.of()).size(), 0);
    }

    @Test
    public void testListenerDeliveryIsInFlightUntilSettled() {
        MqttEventObserver observer = listener();
        observer.subscribed(subscriptions("sensors/+/temp"));

        MqttDelivery delivery = observer.received(message(1, "21.5"), "sensors/1/temp");

        Map<String, String> destination = Map.of("destination.template", "sensors/+/temp");
        Assert.assertEquals(counter(EVENTS, with(destination, "event.stage", "received", "event.outcome",
                "success")), 1);
        Assert.assertEquals(counter(BYTES, with(destination, "direction", "inbound")), 4);
        Assert.assertEquals(gauge(INPROGRESS, with(destination, "inprogress.kind", "inflight")), 1.0);
        Assert.assertEquals(observer.inflight(), 1);

        observer.settled(delivery, null);
        observer.settled(delivery, null);
        observer.autoSettled(delivery, MqttObservabilityConstants.NONE);

        Assert.assertEquals(counter(EVENTS, with(destination, "event.stage", "settled", "event.outcome", "accepted",
                "handler.name", "onMessage")), 1);
        Assert.assertEquals(gauge(INPROGRESS, with(destination, "inprogress.kind", "inflight")), 0.0);
        Assert.assertEquals(observer.inflight(), 0);
    }

    @Test
    public void testQosZeroDeliveryIsSettledOnArrival() {
        MqttEventObserver observer = listener();
        MqttDelivery delivery = observer.received(message(0, "x"), "events");

        Assert.assertTrue(delivery.isFinished());
        Assert.assertFalse(delivery.isTracked());
        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled", "event.outcome", "accepted")), 1);
        Assert.assertEquals(observer.inflight(), 0);

        // A later complete through the Caller is not counted again
        observer.settled(delivery, null);
        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled")), 1);
    }

    @Test
    public void testFailedAcknowledgementIsReleased() {
        MqttEventObserver observer = listener();
        observer.linkState(true);
        MqttDelivery delivery = observer.received(message(1, "x"), "events");

        observer.settled(delivery, new MqttException(MqttClientException.REASON_CODE_CLIENT_NOT_CONNECTED));

        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled", "event.outcome", "released",
                "event.outcome_reason", "ack_failed")), 1);
        Assert.assertEquals(observer.inflight(), 0);
        Assert.assertEquals(gauge(LINKS, Map.of("type", "listener")), 0.0);
    }

    @Test
    public void testCloseReleasesUnsettledDeliveriesOnce() {
        MqttEventObserver observer = listener();
        observer.linkState(true);
        MqttDelivery first = observer.received(message(1, "a"), "events");
        observer.received(message(2, "b"), "events");

        observer.closed();
        observer.closed();
        // A Caller settling after the stop is not counted again
        observer.settled(first, null);

        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled", "event.outcome", "released")), 2);
        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled", "event.outcome", "accepted")), 0);
        Assert.assertEquals(gauge(INPROGRESS, Map.of("inprogress.kind", "inflight")), 0.0);
        Assert.assertEquals(gauge(LINKS, Map.of("type", "listener")), 0.0);

        // A message arriving after the stop is counted but not tracked
        MqttDelivery late = observer.received(message(1, "c"), "events");
        Assert.assertFalse(late.isTracked());
        observer.settled(late, null);
        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled", "event.outcome", "accepted")), 1);
    }

    @Test
    public void testUntrackedDeliveriesAreStillCounted() {
        MqttEventObserver observer = listener();
        List<MqttDelivery> deliveries = new ArrayList<>();
        for (int i = 0; i <= MqttObservabilityConstants.MAX_TRACKED_MESSAGES; i++) {
            deliveries.add(observer.received(message(1, "x"), "events"));
        }
        MqttDelivery untracked = deliveries.get(deliveries.size() - 1);
        Assert.assertFalse(untracked.isTracked());
        Assert.assertEquals(observer.inflight(), MqttObservabilityConstants.MAX_TRACKED_MESSAGES);

        observer.settled(untracked, null);

        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled", "event.outcome", "accepted")), 1);
        Assert.assertEquals(observer.inflight(), MqttObservabilityConstants.MAX_TRACKED_MESSAGES);
        Assert.assertEquals(gauge(INPROGRESS, Map.of("inprogress.kind", "inflight")),
                (double) MqttObservabilityConstants.MAX_TRACKED_MESSAGES);
    }

    @Test
    public void testStopReleasesDeliveriesPastTheTrackingLimit() {
        MqttEventObserver observer = listener();
        List<MqttDelivery> deliveries = new ArrayList<>();
        for (int i = 0; i < MqttObservabilityConstants.MAX_TRACKED_MESSAGES + 3; i++) {
            deliveries.add(observer.received(message(1, "x"), "events"));
        }
        MqttDelivery overflow = deliveries.get(deliveries.size() - 1);
        Assert.assertTrue(overflow.isOverflow());
        // One past the limit is settled before the stop, the other two are released by it
        observer.settled(deliveries.get(deliveries.size() - 2), null);

        observer.closed();
        observer.settled(overflow, null);

        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled", "event.outcome", "released",
                "destination.template", "events")), MqttObservabilityConstants.MAX_TRACKED_MESSAGES + 2);
        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled", "event.outcome", "accepted")), 1);
        Assert.assertEquals(gauge(INPROGRESS, Map.of("inprogress.kind", "inflight")), 0.0);
    }

    @Test
    public void testMessageWithoutHandlerIsSkippedAndLeavesTheInFlightCount() {
        MqttEventObserver observer = listener();
        MqttDelivery delivery = observer.received(message(1, "x"), "events");

        observer.skipped(delivery, MqttObservabilityConstants.REASON_NO_HANDLER_MATCHED);
        observer.autoSettled(delivery, MqttObservabilityConstants.NONE);
        observer.closed();

        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "received", "event.outcome", "skipped",
                "event.outcome_reason", "no_handler_matched")), 1);
        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled")), 0);
        Assert.assertEquals(observer.inflight(), 0);
        Assert.assertEquals(gauge(INPROGRESS, Map.of("inprogress.kind", "inflight")), 0.0);
    }

    @Test
    public void testDestinationsAreTheMatchingTopicFilters() {
        MqttEventObserver observer = listener();
        observer.subscribed(subscriptions("$share/workers/orders/#", "sensors/+/temp", "sensors/+/temp"));

        Assert.assertEquals(observer.destinationOf("orders/eu/1"), "orders/#");
        Assert.assertEquals(observer.consumerGroupOf("orders/eu/1"), "workers");
        Assert.assertEquals(observer.destinationOf("sensors/7/temp"), "sensors/+/temp");
        Assert.assertEquals(observer.consumerGroupOf("sensors/7/temp"), "none");
        Assert.assertEquals(observer.destinationOf("other"), "other");
        Assert.assertEquals(observer.destinationOf(null), "none");
        Assert.assertEquals(observer.subscribedDestinations(), "orders/#,sensors/+/temp");
        Assert.assertEquals(listener().subscribedDestinations(), "none");

        observer.received(message(1, "x"), "orders/eu/1");
        Assert.assertEquals(counter(EVENTS, Map.of("destination.template", "orders/#", "consumer.group", "workers",
                "event.stage", "received")), 1);
    }

    @Test
    public void testSharedSubscriptionParsing() {
        Assert.assertEquals(MqttEventObserver.Subscription.parse("$share/g/a/b"),
                new MqttEventObserver.Subscription("a/b", "g"));
        Assert.assertEquals(MqttEventObserver.Subscription.parse("$share/g/"),
                new MqttEventObserver.Subscription("$share/g/", "none"));
        Assert.assertEquals(MqttEventObserver.Subscription.parse("$share//a"),
                new MqttEventObserver.Subscription("$share//a", "none"));
        Assert.assertFalse(new MqttEventObserver.Subscription("a/#/b", "none").matches("a/x/b"));
    }

    @Test
    public void testClientMessagesAreSettledOnArrivalAndBufferedUntilTaken() {
        MqttEventObserver observer = client();
        observer.subscribed(subscriptions("replies/#"));

        BMap<BString, Object> first = record("replies/1");
        observer.clientReceived(message(1, "abc"), "replies/1", first);
        observer.clientReceived(message(1, "def"), "replies/2", record("replies/2"));

        Map<String, String> destination = Map.of("destination.template", "replies/#", "type", "client");
        Assert.assertEquals(counter(EVENTS, with(destination, "event.stage", "received", "handler.name", "none")), 2);
        Assert.assertEquals(counter(EVENTS, with(destination, "event.stage", "settled", "event.outcome",
                "accepted")), 2);
        Assert.assertEquals(counter(BYTES, with(destination, "direction", "inbound")), 6);
        Assert.assertEquals(gauge(INPROGRESS, with(destination, "inprogress.kind", "buffered")), 2.0);

        observer.unbuffered(first);
        Assert.assertEquals(observer.buffered(), 1);
        Assert.assertEquals(gauge(INPROGRESS, with(destination, "inprogress.kind", "buffered")), 1.0);

        observer.closed();
        observer.unbuffered(record("replies/2"));
        observer.clientReceived(message(1, "ghi"), "replies/3", record("replies/3"));
        Assert.assertEquals(observer.buffered(), 0);
        Assert.assertEquals(gauge(INPROGRESS, with(destination, "inprogress.kind", "buffered")), 0.0);
    }

    @Test
    public void testUnbufferedNeverGoesBelowZero() {
        MqttEventObserver observer = client();
        observer.unbuffered(record("never-received"));
        observer.unbuffered("not a record");
        BMap<BString, Object> queued = record("a");
        observer.clientReceived(message(1, "x"), "a", queued);
        observer.unbuffered(queued);
        observer.unbuffered(queued);
        Assert.assertEquals(observer.buffered(), 0);
        Assert.assertEquals(gauge(INPROGRESS, Map.of("inprogress.kind", "buffered")), 0.0);
    }

    @Test
    public void testQueuedMessageLeavesTheSeriesItWasCountedIn() {
        MqttEventObserver observer = client();
        observer.subscribed(subscriptions("a/1"));
        BMap<BString, Object> queued = record("a/1");
        observer.clientReceived(message(1, "x"), "a/1", queued);
        // A later subscribe that sorts first now matches the topic
        observer.subscribed(subscriptions("a/+"));
        Assert.assertEquals(observer.destinationOf("a/1"), "a/+");

        observer.unbuffered(queued);

        Assert.assertEquals(gauge(INPROGRESS, Map.of("inprogress.kind", "buffered", "destination.template", "a/1")),
                0.0);
        Assert.assertEquals(observer.buffered(), 0);
    }

    @Test
    public void testTopicMatchingFollowsTheBroker() {
        MqttEventObserver.Subscription levels = new MqttEventObserver.Subscription("sensors/+/room", "none");
        Assert.assertTrue(levels.matches("sensors/a/room"));
        Assert.assertTrue(levels.matches("sensors//room"), "+ matches an empty level");
        Assert.assertFalse(levels.matches("sensors/a/b/room"));
        Assert.assertFalse(levels.matches("sensors/room"));
        MqttEventObserver.Subscription multi = new MqttEventObserver.Subscription("sensors/#", "none");
        Assert.assertTrue(multi.matches("sensors"), "# matches the parent level");
        Assert.assertTrue(multi.matches("sensors/a/b"));
        Assert.assertFalse(multi.matches("other/a"));
        Assert.assertTrue(new MqttEventObserver.Subscription("+/x", "none").matches("/x"));
        Assert.assertFalse(new MqttEventObserver.Subscription("#", "none").matches("$SYS/broker"));
        Assert.assertFalse(new MqttEventObserver.Subscription("+/broker", "none").matches("$SYS/broker"));
        Assert.assertTrue(new MqttEventObserver.Subscription("$SYS/#", "none").matches("$SYS/broker"));
        Assert.assertFalse(levels.matches(null));
    }

    @Test
    public void testRefusedAndFailedSubscriptionsAreTakenOut() {
        MqttEventObserver observer = listener();
        BArray earlier = subscriptions("kept/#");
        observer.subscribeAcknowledged(earlier, new int[]{1}, observer.subscribed(earlier));
        BArray sent = subscriptions("sensors/#", "sensors/+/temp", "kept/#");
        Object added = observer.subscribed(sent);
        Assert.assertEquals(observer.destinationOf("sensors/a/temp"), "sensors/#");

        // The broker refuses sensors/# (0x87) and kept/# (0x80), grants sensors/+/temp
        observer.subscribeAcknowledged(sent, new int[]{0x87, 1, 0x80}, added);

        Assert.assertEquals(observer.destinationOf("sensors/a/temp"), "sensors/+/temp");
        Assert.assertEquals(observer.destinationOf("sensors/a/other"), "sensors/a/other");
        // kept/# was subscribed before, so this refusal does not take it out
        Assert.assertEquals(observer.destinationOf("kept/1"), "kept/#");

        BArray failedSent = subscriptions("failed/+", "kept/#");
        Object failedAdded = observer.subscribed(failedSent);
        observer.subscribeFailed(failedAdded);
        Assert.assertEquals(observer.destinationOf("failed/1"), "failed/1");
        Assert.assertEquals(observer.destinationOf("kept/1"), "kept/#");

        // Reason codes that do not line up with the filters count as granted
        Object mismatched = observer.subscribed(subscriptions("x/#"));
        observer.subscribeAcknowledged(subscriptions("x/#"), new int[]{0x80, 0x80}, mismatched);
        Object withoutCodes = observer.subscribed(subscriptions("y/#"));
        observer.subscribeAcknowledged(subscriptions("y/#"), null, withoutCodes);
        observer.subscribeFailed("not a list");
        Assert.assertEquals(observer.destinationOf("x/1"), "x/#");
        Assert.assertEquals(observer.destinationOf("y/1"), "y/#");
    }

    @Test
    public void testFilterGrantedForAnyEntryIsKept() {
        MqttEventObserver observer = listener();
        // The same filter twice with different QoS: the broker refuses the first entry and grants the second
        BArray sent = subscriptions("dup/#", "dup/#");
        observer.subscribeAcknowledged(sent, new int[]{0x87, 1}, observer.subscribed(sent));
        Assert.assertEquals(observer.destinationOf("dup/1"), "dup/#");
    }

    @Test
    public void testOverlappingSubscribesKeepWhatTheOtherConfirmed() {
        MqttEventObserver observer = listener();
        BArray first = subscriptions("shared/#");
        BArray second = subscriptions("shared/#", "only-second/#");
        Object firstNamed = observer.subscribed(first);
        Object secondNamed = observer.subscribed(second);

        // The second subscribe succeeds, then the first one fails
        observer.subscribeAcknowledged(second, new int[]{1, 1}, secondNamed);
        observer.subscribeFailed(firstNamed);
        Assert.assertEquals(observer.destinationOf("shared/1"), "shared/#");

        // A failure while another subscribe naming the filter is still in progress keeps it, until that one fails too
        BArray third = subscriptions("pending/#");
        Object thirdNamed = observer.subscribed(third);
        Object fourthNamed = observer.subscribed(third);
        observer.subscribeFailed(thirdNamed);
        Assert.assertEquals(observer.destinationOf("pending/1"), "pending/#");
        observer.subscribeFailed(fourthNamed);
        Assert.assertEquals(observer.destinationOf("pending/1"), "pending/1");
    }

    @Test
    public void testRefusedPublishAcknowledgement() {
        Assert.assertTrue(MqttEventObserver.isFailure(new int[]{0x87}));
        Assert.assertTrue(MqttEventObserver.isFailure(new int[]{0, 0x80}));
        Assert.assertFalse(MqttEventObserver.isFailure(new int[]{0x10}));
        Assert.assertFalse(MqttEventObserver.isFailure(null));
    }

    @Test
    public void testStopFailuresAndReconnect() {
        MqttEventObserver observer = listener();
        Map<String, String> link = Map.of("type", "listener");
        observer.linkState(true);
        MqttDelivery first = observer.received(message(1, "x"), "events");

        // A refused close of a connected client keeps observing it
        stopFailed(observer, MqttClientException.REASON_CODE_CLIENT_CONNECTED);
        Assert.assertEquals(observer.inflight(), 1);
        Assert.assertEquals(gauge(LINKS, link), 1.0);

        // Already disconnected, with automatic reconnect possibly pending: released and down, but still observed
        stopFailed(observer, MqttClientException.REASON_CODE_CLIENT_ALREADY_DISCONNECTED);
        Assert.assertEquals(observer.inflight(), 0);
        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled", "event.outcome", "released")), 1);
        Assert.assertEquals(gauge(LINKS, link), 0.0);
        // A late complete of the released delivery is not counted again
        observer.settled(first, null);
        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled", "event.outcome", "accepted")), 0);

        // The reconnect brings the link back and new deliveries are tracked
        observer.linkState(true);
        Assert.assertEquals(gauge(LINKS, link), 1.0);
        MqttDelivery second = observer.received(message(1, "y"), "events");
        Assert.assertTrue(second.isTracked());
        Assert.assertEquals(observer.inflight(), 1);

        // Already closed: nothing more can happen, so the observer is retired
        stopFailed(observer, MqttClientException.REASON_CODE_CLIENT_CLOSED);
        Assert.assertEquals(observer.inflight(), 0);
        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled", "event.outcome", "released")), 2);
        observer.linkState(true);
        Assert.assertEquals(gauge(LINKS, link), 0.0);

        MqttEventObserver.of(null).stopFailed(new IOException("ignored when observing nothing"), 0);
    }

    @Test
    public void testLostConnectionReleasesDeliveriesPastTheTrackingLimitOnce() {
        MqttEventObserver observer = listener();
        List<MqttDelivery> deliveries = new ArrayList<>();
        for (int i = 0; i <= MqttObservabilityConstants.MAX_TRACKED_MESSAGES; i++) {
            deliveries.add(observer.received(message(1, "x"), "events"));
        }
        MqttDelivery overflow = deliveries.get(deliveries.size() - 1);
        Assert.assertTrue(overflow.isOverflow());

        stopFailed(observer, MqttClientException.REASON_CODE_CLIENT_ALREADY_DISCONNECTED);
        observer.settled(overflow, null);

        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled", "event.outcome", "released")),
                MqttObservabilityConstants.MAX_TRACKED_MESSAGES + 1);
        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled", "event.outcome", "accepted")), 0);
    }

    @Test
    public void testMessageWithoutHandlerIsNeverSettled() {
        MqttEventObserver observer = listener();
        for (int qos = 0; qos <= 1; qos++) {
            MqttDelivery delivery = observer.received(message(qos, "x"), "events", false);
            observer.skipped(delivery, MqttObservabilityConstants.REASON_NO_HANDLER_MATCHED);
        }
        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "received", "event.outcome", "success")), 2);
        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "received", "event.outcome", "skipped")), 2);
        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled")), 0, "a QoS 0 one is not settled either");
        Assert.assertEquals(observer.inflight(), 0);
    }

    @Test
    public void testLostConnectionReleasesItsDeliveries() {
        MqttEventObserver observer = listener();
        Map<String, String> link = Map.of("type", "listener");
        observer.linkState(true);
        MqttDelivery lost = observer.received(message(1, "x"), "events");

        // The disconnected callback: the unacknowledged delivery is released and the link is down
        observer.connectionLost();
        Assert.assertTrue(lost.isFinished());
        Assert.assertEquals(observer.inflight(), 0);
        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled", "event.outcome", "released")), 1);
        Assert.assertEquals(gauge(LINKS, link), 0.0);

        // After the reconnect the broker sends it again: counted in flight once, not twice
        observer.linkState(true);
        observer.received(message(1, "x"), "events");
        Assert.assertEquals(observer.inflight(), 1);
        Assert.assertEquals(gauge(INPROGRESS, Map.of("inprogress.kind", "inflight")), 1.0);
        // A late complete of the lost one is not counted
        observer.settled(lost, null);
        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled", "event.outcome", "accepted")), 0);
        MqttEventObserver.of(null).connectionLost();
    }

    @Test
    public void testReconnectDuringAFailedStopKeepsTheLinkAndItsDeliveries() {
        MqttEventObserver observer = listener();
        Map<String, String> link = Map.of("type", "listener");
        observer.linkState(true);
        MqttDelivery before = observer.received(message(1, "x"), "events");
        // The stop reads the connection, then the connection drops and automatic reconnect completes before the
        // MQTT client reports the stop failed
        long connectionAtStop = observer.connectionGeneration();
        observer.linkState(false);
        observer.linkState(true);
        MqttDelivery after = observer.received(message(1, "y"), "events");

        observer.stopFailed(new MqttException(MqttClientException.REASON_CODE_CLIENT_ALREADY_DISCONNECTED),
                connectionAtStop);

        Assert.assertEquals(gauge(LINKS, link), 1.0, "the completed reconnect is not overwritten by a stale down");
        Assert.assertTrue(before.isFinished(), "the delivery of the lost connection is released");
        Assert.assertFalse(after.isFinished(), "the delivery of the new connection is still in flight");
        Assert.assertEquals(observer.inflight(), 1);
        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled", "event.outcome", "released")), 1);
    }

    @Test
    public void testDeliveriesPastTheTrackingLimitStaySeparateAcrossReconnects() {
        MqttEventObserver observer = listener();
        observer.linkState(true);
        MqttDelivery oldOverflow = fillPastTheTrackingLimit(observer);
        stopFailed(observer, MqttClientException.REASON_CODE_CLIENT_ALREADY_DISCONNECTED);

        // After the reconnect, the new connection has its own delivery past the limit
        observer.linkState(true);
        MqttDelivery newOverflow = fillPastTheTrackingLimit(observer);
        Assert.assertTrue(newOverflow.isOverflow());

        // A late settlement from the old connection was already released and takes nothing from the new one
        observer.settled(oldOverflow, null);
        observer.closed();

        int perConnection = MqttObservabilityConstants.MAX_TRACKED_MESSAGES + 1;
        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled", "event.outcome", "released")),
                2L * perConnection, "the stop releases the new connection's delivery past the limit too");
        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled", "event.outcome", "accepted")), 0);
    }

    private static MqttDelivery fillPastTheTrackingLimit(MqttEventObserver observer) {
        MqttDelivery last = null;
        for (int i = 0; i <= MqttObservabilityConstants.MAX_TRACKED_MESSAGES; i++) {
            last = observer.received(message(1, "x"), "events");
        }
        Assert.assertNotNull(last);
        Assert.assertTrue(last.isOverflow());
        return last;
    }

    private static void stopFailed(MqttEventObserver observer, int reasonCode) {
        observer.stopFailed(new MqttException(reasonCode), observer.connectionGeneration());
    }

    @Test
    public void testSettlementRacingTheStopLeavesNothingInFlight() {
        MqttEventObserver observer = listener();
        MqttDelivery delivery = observer.received(message(1, "x"), "events");
        // A settlement has finished the delivery but not yet taken it out when the listener stops
        Assert.assertTrue(delivery.finish());

        observer.closed();

        Assert.assertEquals(gauge(INPROGRESS, Map.of("inprogress.kind", "inflight")), 0.0);
        Assert.assertEquals(counter(EVENTS, Map.of("event.stage", "settled", "event.outcome", "released")), 0);
        Assert.assertEquals(observer.inflight(), 0);
    }

    @Test
    public void testTracingAloneAttachesTheObserver() {
        ObservabilityTestSupport.disableMetrics();
        MqttTracingUtil.setTracingEnabledCheck(() -> true);
        try {
            BObject listener = ObservabilityTestSupport.nativeDataObject();
            MqttEventObserver.attachToListener(listener, StringUtils.fromString("tcp://broker:1883"), null);
            MqttEventObserver observer = MqttEventObserver.of(listener);
            Assert.assertTrue(observer.isEnabled());
            Assert.assertEquals(observer.getType(), MqttObservabilityConstants.TYPE_LISTENER);
            Assert.assertEquals(observer.getServerAddress(), "broker");
        } finally {
            MqttTracingUtil.setTracingEnabledCheck(io.ballerina.runtime.observability.ObserveUtils::isTracingEnabled);
        }
    }

    private static BMap<BString, Object> record(String topic) {
        BMap<BString, Object> record = ValueCreator.createMapValue();
        record.put(MqttConstants.TOPIC, StringUtils.fromString(topic));
        return record;
    }

    @Test
    public void testPublishOutcomes() {
        MqttEventObserver observer = client();
        observer.published("orders/1", true, 12);
        observer.published("orders/1", false, 12);

        Map<String, String> destination = Map.of("destination.template", "orders/1", "consumer.group", "none");
        Assert.assertEquals(counter(EVENTS, with(destination, "event.stage", "published", "event.outcome",
                "success")), 1);
        Assert.assertEquals(counter(EVENTS, with(destination, "event.stage", "published", "event.outcome",
                "failure")), 1);
        Assert.assertEquals(counter(BYTES, Map.of("direction", "outbound")), 12);
    }

    @Test
    public void testEveryEventSeriesHasTheSameTags() {
        MqttEventObserver observer = listener();
        observer.subscribed(subscriptions("$share/g/a/#"));
        observer.published("a/1", true, 1);
        MqttDelivery delivery = observer.received(message(1, "x"), "a/1");
        observer.skipped(delivery, MqttObservabilityConstants.REASON_NO_HANDLER_MATCHED);
        observer.settled(delivery, null);
        observer.received(message(0, "y"), "a/2");

        List<Metric> series = metrics(EVENTS, Map.of());
        Assert.assertFalse(series.isEmpty());
        for (Metric metric : series) {
            Map<String, String> tags = tagsOf(metric);
            Assert.assertEquals(tags.keySet(), EVENT_TOTAL_TAGS);
            Assert.assertEquals(tags.get("module"), "mqtt");
            Assert.assertEquals(tags.get("protocol"), "mqtt");
            Assert.assertEquals(tags.get("server.address"), "localhost");
            Assert.assertEquals(tags.get("server.port"), "1883");
            Assert.assertEquals(tags.get("destination.kind"), "topic");
            Assert.assertEquals(tags.get("destination.partition"), "none");
            Assert.assertEquals(tags.get("event.type"), "message");
            Assert.assertEquals(tags.get("event.backfill"), "none");
        }
        for (Metric metric : metrics(INPROGRESS, Map.of())) {
            Assert.assertEquals(tagsOf(metric).keySet(), Set.of("module", "protocol", "type", "server.address",
                    "server.port", "destination.template", "destination.kind", "consumer.group",
                    "destination.partition", "inprogress.kind"));
        }
        for (Metric metric : metrics(BYTES, Map.of())) {
            Assert.assertEquals(tagsOf(metric).keySet(), Set.of("module", "protocol", "type", "server.address",
                    "server.port", "destination.template", "destination.kind", "direction"));
        }
    }

    @Test
    public void testLinkStateTransitions() {
        MqttEventObserver observer = listener();
        Map<String, String> link = Map.of("type", "listener", "link.kind", "connection",
                "destination.template", "none");

        observer.linkState(true);
        observer.linkState(true);
        Assert.assertEquals(gauge(LINKS, link), 1.0);

        observer.failed(new IllegalStateException("not about the link"));
        Assert.assertEquals(gauge(LINKS, link), 1.0);

        observer.failed(new MqttException(MqttClientException.REASON_CODE_CONNECTION_LOST));
        observer.linkState(false);
        Assert.assertEquals(gauge(LINKS, link), 0.0);

        observer.linkState(true);
        Assert.assertEquals(gauge(LINKS, link), 1.0);

        observer.closed();
        observer.linkState(true);
        Assert.assertEquals(gauge(LINKS, link), 0.0);
    }

    @Test
    public void testCloseBeforeTheLinkWasUp() {
        MqttEventObserver observer = listener();
        observer.closed();
        Assert.assertEquals(gauge(LINKS, Map.of("type", "listener")), 0.0);
    }

    @Test
    public void testConnectionErrors() {
        Assert.assertTrue(MqttEventObserver.isConnectionError(
                new MqttException(MqttClientException.REASON_CODE_CLIENT_NOT_CONNECTED)));
        Assert.assertTrue(MqttEventObserver.isConnectionError(
                new MqttException(MqttClientException.REASON_CODE_SERVER_CONNECT_ERROR)));
        Assert.assertTrue(MqttEventObserver.isConnectionError(new MqttException(136)));
        Assert.assertTrue(MqttEventObserver.isConnectionError(new RuntimeException(new IOException("reset"))));
        Assert.assertFalse(MqttEventObserver.isConnectionError(new MqttException(135)));
        Assert.assertFalse(MqttEventObserver.isConnectionError(new RuntimeException("other")));
        Assert.assertFalse(MqttEventObserver.isConnectionError(null));
    }

    @Test
    public void testErrorTypes() {
        Assert.assertEquals(MqttEventObserver.errorType(null), "none");
        Assert.assertEquals(MqttEventObserver.errorType(new IOException("x")), "IOException");
        Assert.assertEquals(MqttEventObserver.errorType(new RuntimeException() { }), "_OTHER");
    }

    @Test
    public void testSizeOfMessages() {
        Assert.assertEquals(MqttEventObserver.sizeOf(message(1, "four")), 4);
        Assert.assertEquals(MqttEventObserver.sizeOf(new MqttMessage()), 0);
        Assert.assertEquals(MqttEventObserver.sizeOf(null), 0);
    }

    private static MqttEventObserver listener() {
        return new MqttEventObserver(true, MqttObservabilityConstants.TYPE_LISTENER, "tcp://localhost:1883");
    }

    private static MqttEventObserver client() {
        return new MqttEventObserver(true, MqttObservabilityConstants.TYPE_CLIENT, "tcp://localhost:1883");
    }

    static MqttMessage message(int qos, String payload) {
        MqttMessage message = new MqttMessage(payload.getBytes(StandardCharsets.UTF_8));
        message.setQos(qos);
        // As the connector's messages and the MQTT client's received messages have
        message.setProperties(new MqttProperties());
        return message;
    }

    static BArray subscriptions(String... topics) {
        BArray array = ValueCreator.createArrayValue(TypeCreator.createArrayType(PredefinedTypes.TYPE_ANY));
        for (String topic : topics) {
            BMap<BString, Object> subscription = ValueCreator.createMapValue();
            subscription.put(MqttConstants.TOPIC, StringUtils.fromString(topic));
            array.append(subscription);
        }
        return array;
    }

    private static Map<String, String> with(Map<String, String> base, String... keyValues) {
        Map<String, String> tags = new java.util.HashMap<>(base);
        for (int i = 0; i < keyValues.length; i += 2) {
            tags.put(keyValues[i], keyValues[i + 1]);
        }
        return tags;
    }
}
