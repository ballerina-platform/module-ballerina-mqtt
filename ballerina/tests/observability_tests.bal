// Copyright (c) 2026, WSO2 LLC. (https://www.wso2.com) All Rights Reserved.
//
// WSO2 LLC. licenses this file to you under the Apache License,
// Version 2.0 (the "License"); you may not use this file except
// in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing,
// software distributed under the License is distributed on an
// "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
// KIND, either express or implied. See the License for the
// specific language governing permissions and limitations
// under the License.

import ballerina/lang.runtime;
import ballerina/observe;
import ballerina/observe.mockextension;
import ballerina/test;
import ballerina/uuid;

// Observability is turned on for the whole test run in tests/Config.toml. These tests use their own topics, so the
// series they assert on are not shared with the other tests.
const OBS_AUTO_FILTER = "mqtt/observability/auto/+";
const OBS_AUTO_TOPIC = "mqtt/observability/auto/data";
const OBS_MANUAL_TOPIC = "mqtt/observability/manual";
const OBS_UNSETTLED_TOPIC = "mqtt/observability/unsettled";
const OBS_QOS0_TOPIC = "mqtt/observability/qos0";
const OBS_CLIENT_FILTER = "mqtt/observability/client/#";
const OBS_CLIENT_TOPIC = "mqtt/observability/client/replies";
const OBS_FAILED_TOPIC = "mqtt/observability/failed";
const OBS_SPAN_RECEIVE_TOPIC = "mqtt/observability/span-receive";
const OBS_RESPOND_TOPIC = "mqtt/observability/respond";
const OBS_RESPONSE_TOPIC = "mqtt/observability/response";
const OBS_TAKEOVER_TOPIC = "mqtt/observability/takeover";
// The attach point of the service below: a service declared with a string attach point is traced under that name
const OBS_SERVICE_NAME = "mqtt-observability-auto";

const EVENT_TOTAL = "event_total";
const EVENT_BYTES = "event_bytes_transferred_total";
const EVENT_INPROGRESS = "event_inprogress";
const EVENT_LINKS = "event_links_active";

final string[] & readonly EVENT_TOTAL_TAGS = ["module", "protocol", "type", "server.address", "server.port",
    "destination.template", "destination.kind", "consumer.group", "destination.partition", "event.stage",
    "event.outcome", "event.outcome_reason", "handler.name", "event.type", "event.backfill"];
final readonly & map<string[]> EXPECTED_TAGS = {
    [EVENT_TOTAL]: EVENT_TOTAL_TAGS,
    [EVENT_BYTES]: ["module", "protocol", "type", "server.address", "server.port", "destination.template",
        "destination.kind", "direction"],
    [EVENT_INPROGRESS]: ["module", "protocol", "type", "server.address", "server.port", "destination.template",
        "destination.kind", "consumer.group", "destination.partition", "inprogress.kind"],
    [EVENT_LINKS]: ["module", "protocol", "type", "server.address", "server.port", "link.kind",
        "destination.template"]
};
final string[] & readonly EVENT_SCOPED_TAGS = ["event.id", "event.position", "event.size", "event.created",
    "event.key", "event.correlation_id", "destination.name"];

isolated string[] obsAutoReceived = [];
isolated string[] obsManualReceived = [];
isolated int obsPanicsLeft = 0;
isolated Caller[] obsKeptCallers = [];

listener Listener obsAutoListener = new (NO_AUTH_ENDPOINT, uuid:createType1AsString(),
    {topic: OBS_AUTO_FILTER, qos: 1});

service "mqtt-observability-auto" on obsAutoListener {
    remote function onMessage(Message message) returns error? {
        string payload = check string:fromBytes(message.payload);
        lock {
            obsAutoReceived.push(payload);
        }
        if payload.startsWith("error") {
            return error("The handler failed on purpose");
        }
        boolean shouldPanic = false;
        lock {
            if payload.startsWith("panic") && obsPanicsLeft > 0 {
                obsPanicsLeft -= 1;
                shouldPanic = true;
            }
        }
        if shouldPanic {
            panic error("The handler panicked on purpose");
        }
    }
}

listener Listener obsManualListener = new (NO_AUTH_ENDPOINT, uuid:createType1AsString(),
    {topic: OBS_MANUAL_TOPIC, qos: 1}, manualAcks = true);

service "mqtt-observability-manual" on obsManualListener {
    remote function onMessage(Message message, Caller caller) returns error? {
        string payload = check string:fromBytes(message.payload);
        lock {
            obsManualReceived.push(payload);
        }
        check caller->complete();
    }
}

@test:Config {groups: ["observability"]}
function testListenerAndPublishMetrics() returns error? {
    map<string> listenerTags = {"type": "listener", "destination.template": OBS_AUTO_FILTER};
    map<string> publishTags = {"type": "client", "destination.template": OBS_AUTO_TOPIC};
    int receivedBefore = counterValue(EVENT_TOTAL, listenerTags, {"event.stage": "received"});
    int settledBefore = counterValue(EVENT_TOTAL, listenerTags, {"event.stage": "settled",
        "event.outcome": "accepted", "handler.name": "onMessage"});
    int publishedBefore = counterValue(EVENT_TOTAL, publishTags, {"event.stage": "published",
        "event.outcome": "success"});
    int inboundBefore = counterValue(EVENT_BYTES, listenerTags, {"direction": "inbound"});
    int outboundBefore = counterValue(EVENT_BYTES, publishTags, {"direction": "outbound"});

    Client 'client = check new (NO_AUTH_ENDPOINT, uuid:createType1AsString());
    foreach int i in 1 ... 3 {
        _ = check 'client->publish(OBS_AUTO_TOPIC, {payload: string `metrics-${i}`.toBytes(), qos: 1});
    }
    check waitUntil(() => autoReceivedCount("metrics-") == 3, "the listener did not receive 3 messages");
    check waitUntil(() => counterValue(EVENT_TOTAL, listenerTags, {"event.stage": "settled",
        "event.outcome": "accepted", "handler.name": "onMessage"}) - settledBefore == 3,
        "3 messages were not settled");

    test:assertEquals(counterValue(EVENT_TOTAL, listenerTags, {"event.stage": "received",
        "event.outcome": "success"}) - receivedBefore, 3);
    test:assertEquals(counterValue(EVENT_TOTAL, publishTags, {"event.stage": "published",
        "event.outcome": "success", "consumer.group": "none"}) - publishedBefore, 3);
    test:assertTrue(counterValue(EVENT_BYTES, listenerTags, {"direction": "inbound"}) > inboundBefore);
    test:assertTrue(counterValue(EVENT_BYTES, publishTags, {"direction": "outbound"}) > outboundBefore);
    test:assertEquals(gaugeValue(EVENT_INPROGRESS, listenerTags, {"inprogress.kind": "inflight"}), 0.0);
    test:assertTrue(gaugeValue(EVENT_LINKS, {"type": "listener", "link.kind": "connection"}) >= 1.0);
    check 'client->disconnect();
    check 'client->close();
}

@test:Config {groups: ["observability"], dependsOn: [testListenerAndPublishMetrics]}
function testEventMetricsCarryExactlyTheirTags() {
    foreach observe:Metric metric in observe:getAllMetrics() {
        if !metric.name.startsWith("event_") || metric.tags["module"] != "mqtt" {
            continue;
        }
        foreach string tag in EVENT_SCOPED_TAGS {
            test:assertFalse(metric.tags.hasKey(tag), string `${metric.name} carries the event-scoped tag ${tag}`);
        }
        string[] expectedTags = [...EXPECTED_TAGS.get(metric.name)];
        string[] actualTags = metric.tags.keys();
        test:assertEquals(actualTags.sort(), expectedTags.sort(), string `the tags of a ${metric.name} series`);
        test:assertEquals(metric.tags["protocol"], "mqtt");
        test:assertEquals(metric.tags["server.address"], "localhost");
        if metric.name == EVENT_TOTAL {
            test:assertEquals(metric.tags["event.type"], "message");
        } else if metric.name == EVENT_LINKS {
            test:assertEquals(metric.tags["destination.template"], "none");
            test:assertEquals(metric.tags["link.kind"], "connection");
        }
    }
}

@test:Config {groups: ["observability"], dependsOn: [testListenerAndPublishMetrics]}
function testRuntimeMetricsCarryTheConnectorTags() returns error? {
    Client 'client = check new (NO_AUTH_ENDPOINT, uuid:createType1AsString());
    _ = check 'client->publish(OBS_AUTO_TOPIC, {payload: "runtime-tags".toBytes()});
    check waitUntil(() => autoReceivedCount("runtime-tags") == 1, "the listener did not receive the message");
    check 'client->disconnect();
    check 'client->close();

    boolean publishTagged = false;
    boolean handlerTagged = false;
    foreach observe:Metric metric in observe:getAllMetrics() {
        if metric.name != "requests_total" || metric.tags["module"] != "mqtt" {
            continue;
        }
        test:assertEquals(metric.tags["protocol"], "mqtt");
        test:assertTrue(metric.tags.hasKey("type"));
        test:assertTrue(metric.tags.hasKey("destination.template"));
        test:assertTrue(metric.tags.hasKey("host"));
        if metric.tags["type"] == "client" && metric.tags["destination.template"] == OBS_AUTO_TOPIC {
            publishTagged = true;
        }
        if metric.tags["type"] == "listener" && metric.tags["handler.name"] == "onMessage"
                && metric.tags["destination.template"] == OBS_AUTO_FILTER {
            handlerTagged = true;
        }
    }
    test:assertTrue(publishTagged, "the runtime's publish metrics do not carry the connector's tags");
    test:assertTrue(handlerTagged, "the runtime's handler metrics do not carry the connector's tags");
}

@test:Config {groups: ["observability"]}
function testHandlerFailuresAreStillAcknowledged() returns error? {
    map<string> settled = {"type": "listener", "destination.template": OBS_AUTO_FILTER, "event.stage": "settled",
        "event.outcome": "accepted"};
    int settledBefore = counterValue(EVENT_TOTAL, settled);
    lock {
        obsPanicsLeft = 1;
    }
    Client 'client = check new (NO_AUTH_ENDPOINT, uuid:createType1AsString());
    _ = check 'client->publish(OBS_AUTO_TOPIC, {payload: "error-1".toBytes()});
    _ = check 'client->publish(OBS_AUTO_TOPIC, {payload: "panic-1".toBytes()});
    _ = check 'client->publish(OBS_AUTO_TOPIC, {payload: "after-failures".toBytes()});
    check waitUntil(() => autoReceivedCount("after-failures") == 1, "the listener stopped after a failure");
    check waitUntil(() => counterValue(EVENT_TOTAL, settled) - settledBefore == 3,
        "a failed handler's message was not acknowledged");
    test:assertEquals(gaugeValue(EVENT_INPROGRESS, {"type": "listener", "destination.template": OBS_AUTO_FILTER,
        "inprogress.kind": "inflight"}), 0.0);
    check 'client->disconnect();
    check 'client->close();
}

@test:Config {groups: ["observability"]}
function testCallerCompleteSettlesTheMessage() returns error? {
    map<string> listenerTags = {"type": "listener", "destination.template": OBS_MANUAL_TOPIC};
    int settledBefore = counterValue(EVENT_TOTAL, listenerTags, {"event.stage": "settled",
        "event.outcome": "accepted"});
    Client 'client = check new (NO_AUTH_ENDPOINT, uuid:createType1AsString());
    _ = check 'client->publish(OBS_MANUAL_TOPIC, {payload: "manual-1".toBytes(), qos: 1});
    _ = check 'client->publish(OBS_MANUAL_TOPIC, {payload: "manual-2".toBytes(), qos: 2});
    check waitUntil(() => manualReceivedCount() >= 2, "the manual listener did not receive 2 messages");
    check waitUntil(() => counterValue(EVENT_TOTAL, listenerTags, {"event.stage": "settled",
        "event.outcome": "accepted"}) - settledBefore == 2, "Caller->complete() did not settle 2 messages");
    check waitUntil(() => gaugeValue(EVENT_INPROGRESS, listenerTags, {"inprogress.kind": "inflight"}) == 0.0,
        "settled messages are still in flight");
    check 'client->disconnect();
    check 'client->close();
}

@test:Config {groups: ["observability"]}
function testUnsettledMessagesAreReleasedOnStop() returns error? {
    map<string> listenerTags = {"type": "listener", "destination.template": OBS_UNSETTLED_TOPIC};
    Listener 'listener = check new (NO_AUTH_ENDPOINT, uuid:createType1AsString(), {topic: OBS_UNSETTLED_TOPIC,
        qos: 1}, manualAcks = true);
    Service unsettledService = service object {
        // With manual acknowledgements and no Caller, the message is never acknowledged
        remote function onMessage(Message message) returns error? {
            _ = check string:fromBytes(message.payload);
        }
    };
    check 'listener.attach(unsettledService);
    check 'listener.'start();
    int releasedBefore = counterValue(EVENT_TOTAL, listenerTags, {"event.stage": "settled",
        "event.outcome": "released"});

    Client 'client = check new (NO_AUTH_ENDPOINT, uuid:createType1AsString());
    _ = check 'client->publish(OBS_UNSETTLED_TOPIC, {payload: "unsettled-1".toBytes(), qos: 1});
    _ = check 'client->publish(OBS_UNSETTLED_TOPIC, {payload: "unsettled-2".toBytes(), qos: 1});
    check waitUntil(() => gaugeValue(EVENT_INPROGRESS, listenerTags, {"inprogress.kind": "inflight"}) == 2.0,
        "2 unacknowledged messages are not in flight");

    check 'listener.gracefulStop();

    test:assertEquals(counterValue(EVENT_TOTAL, listenerTags, {"event.stage": "settled",
        "event.outcome": "released"}) - releasedBefore, 2);
    test:assertEquals(gaugeValue(EVENT_INPROGRESS, listenerTags, {"inprogress.kind": "inflight"}), 0.0);
    check 'client->disconnect();
    check 'client->close();
}

@test:Config {groups: ["observability"]}
function testQosZeroMessagesAreSettledOnDelivery() returns error? {
    map<string> listenerTags = {"type": "listener", "destination.template": OBS_QOS0_TOPIC};
    Listener 'listener = check new (NO_AUTH_ENDPOINT, uuid:createType1AsString(), {topic: OBS_QOS0_TOPIC, qos: 0},
        manualAcks = true);
    Service qos0Service = service object {
        remote function onMessage(Message message) returns error? {
            _ = check string:fromBytes(message.payload);
        }
    };
    check 'listener.attach(qos0Service);
    check 'listener.'start();
    int settledBefore = counterValue(EVENT_TOTAL, listenerTags, {"event.stage": "settled",
        "event.outcome": "accepted"});

    Client 'client = check new (NO_AUTH_ENDPOINT, uuid:createType1AsString());
    _ = check 'client->publish(OBS_QOS0_TOPIC, {payload: "qos0".toBytes(), qos: 0});
    check waitUntil(() => counterValue(EVENT_TOTAL, listenerTags, {"event.stage": "settled",
        "event.outcome": "accepted"}) - settledBefore == 1, "the QoS 0 message was not settled on delivery");
    test:assertEquals(gaugeValue(EVENT_INPROGRESS, listenerTags, {"inprogress.kind": "inflight"}), 0.0);

    float linksBefore = gaugeValue(EVENT_LINKS, {"type": "listener", "link.kind": "connection"});
    check 'listener.gracefulStop();
    test:assertEquals(gaugeValue(EVENT_LINKS, {"type": "listener", "link.kind": "connection"}), linksBefore - 1.0);
    check 'client->disconnect();
    check 'client->close();
}

@test:Config {groups: ["observability"]}
function testClientReceiveBuffersUntilTaken() returns error? {
    map<string> clientTags = {"type": "client", "destination.template": OBS_CLIENT_FILTER};
    Client receiver = check new (NO_AUTH_ENDPOINT, uuid:createType1AsString());
    check receiver->subscribe({topic: OBS_CLIENT_FILTER, qos: 1});
    int receivedBefore = counterValue(EVENT_TOTAL, clientTags, {"event.stage": "received",
        "handler.name": "none"});
    int settledBefore = counterValue(EVENT_TOTAL, clientTags, {"event.stage": "settled",
        "event.outcome": "accepted"});

    Client sender = check new (NO_AUTH_ENDPOINT, uuid:createType1AsString());
    float linksBefore = gaugeValue(EVENT_LINKS, {"type": "client", "link.kind": "connection"});
    _ = check sender->publish(OBS_CLIENT_TOPIC, {payload: "reply-1".toBytes(), qos: 1});
    check waitUntil(() => gaugeValue(EVENT_INPROGRESS, clientTags, {"inprogress.kind": "buffered"}) == 1.0,
        "the received message is not buffered");

    stream<Message, error?> messages = check receiver->receive();
    record {|Message value;|}? next = check messages.next();
    if next is () {
        test:assertFail("the stream returned no message");
    }
    test:assertEquals(check string:fromBytes(next.value.payload), "reply-1");

    test:assertEquals(gaugeValue(EVENT_INPROGRESS, clientTags, {"inprogress.kind": "buffered"}), 0.0);
    test:assertEquals(counterValue(EVENT_TOTAL, clientTags, {"event.stage": "received"}) - receivedBefore, 1);
    test:assertEquals(counterValue(EVENT_TOTAL, clientTags, {"event.stage": "settled",
        "event.outcome": "accepted"}) - settledBefore, 1);

    check receiver->disconnect();
    check receiver->close();
    test:assertEquals(gaugeValue(EVENT_LINKS, {"type": "client", "link.kind": "connection"}), linksBefore - 1.0);
    check sender->disconnect();
    check sender->close();
}

@test:Config {groups: ["observability"]}
function testFailedPublishIsCounted() returns error? {
    map<string> publishTags = {"type": "client", "destination.template": OBS_FAILED_TOPIC};
    int failedBefore = counterValue(EVENT_TOTAL, publishTags, {"event.stage": "published", "event.outcome": "failure"});
    int outboundBefore = counterValue(EVENT_BYTES, publishTags, {"direction": "outbound"});
    Client 'client = check new (NO_AUTH_ENDPOINT, uuid:createType1AsString());
    check 'client->disconnect();
    check 'client->close();

    DeliveryToken|Error result = 'client->publish(OBS_FAILED_TOPIC, {payload: "lost".toBytes()});

    test:assertTrue(result is Error);
    test:assertEquals(counterValue(EVENT_TOTAL, publishTags, {"event.stage": "published", "event.outcome": "failure"})
        - failedBefore, 1);
    test:assertEquals(counterValue(EVENT_BYTES, publishTags, {"direction": "outbound"}), outboundBefore);
}

@test:Config {groups: ["observability"]}
function testClientOperationsOnALostConnection() returns error? {
    Client 'client = check new (NO_AUTH_ENDPOINT, uuid:createType1AsString());
    float linksConnected = gaugeValue(EVENT_LINKS, {"type": "client", "link.kind": "connection"});
    check 'client->disconnect();
    test:assertEquals(gaugeValue(EVENT_LINKS, {"type": "client", "link.kind": "connection"}), linksConnected - 1.0);

    // Each fails with an error
    Error? subscribed = 'client->subscribe({topic: "mqtt/observability/never/+"});
    test:assertTrue(subscribed is Error, "subscribing without a connection did not fail");
    Error? disconnectedAgain = 'client->disconnect();
    test:assertTrue(disconnectedAgain is Error, "disconnecting twice did not fail");
    check 'client->close();
    Error? reconnected = 'client->reconnect();
    test:assertTrue(reconnected is Error, "reconnecting a closed client did not fail");
    test:assertEquals(gaugeValue(EVENT_LINKS, {"type": "client", "link.kind": "connection"}), linksConnected - 1.0);
}

@test:Config {groups: ["observability"]}
function testListenerOperationsOnALostConnection() returns error? {
    Listener 'listener = check new (NO_AUTH_ENDPOINT, uuid:createType1AsString(),
        {topic: "mqtt/observability/lost", qos: 1});
    Service lostService = service object {
        remote function onMessage(Message message) returns error? {
            _ = check string:fromBytes(message.payload);
        }
    };
    check 'listener.attach(lostService);
    check 'listener.'start();

    check 'listener.detach(lostService);
    // Already disconnected: each of these fails with an error
    test:assertTrue('listener.detach(lostService) is Error);
    test:assertTrue('listener.'start() is Error);
    check 'listener.immediateStop();
}

@test:Config {groups: ["observability"]}
function testFailedRespondIsCounted() returns error? {
    Listener 'listener = check new (NO_AUTH_ENDPOINT, uuid:createType1AsString(),
        {topic: OBS_RESPOND_TOPIC, qos: 1});
    Service respondService = service object {
        remote function onMessage(Message message, Caller caller) returns error? {
            lock {
                obsKeptCallers.push(caller);
            }
            _ = check string:fromBytes(message.payload);
        }
    };
    check 'listener.attach(respondService);
    check 'listener.'start();
    Client 'client = check new (NO_AUTH_ENDPOINT, uuid:createType1AsString());
    _ = check 'client->publish(OBS_RESPOND_TOPIC, {payload: "request".toBytes(),
        properties: {responseTopic: OBS_RESPONSE_TOPIC}});
    check waitUntil(() => keptCallerCount() == 1, "the request did not reach the service");
    check 'listener.gracefulStop();

    map<string> failedTags = {"type": "listener", "destination.template": OBS_RESPONSE_TOPIC,
        "event.stage": "published", "event.outcome": "failure"};
    int failedBefore = counterValue(EVENT_TOTAL, failedTags);
    Caller kept;
    lock {
        kept = obsKeptCallers[0];
    }
    // The reply is sent on a separate thread, so the call itself succeeds and the failure shows in the metric
    check kept->respond({payload: "too late".toBytes()});
    check waitUntil(() => counterValue(EVENT_TOTAL, failedTags) - failedBefore == 1,
        "a reply that could not be sent was not counted as a failed publish");
    check 'client->disconnect();
    check 'client->close();
}

@test:Config {groups: ["observability"]}
function testSessionTakeoverReleasesWhatWasInFlight() returns error? {
    map<string> listenerLink = {"type": "listener", "link.kind": "connection"};
    map<string> takeoverTags = {"type": "listener", "destination.template": OBS_TAKEOVER_TOPIC};
    float linksBefore = gaugeValue(EVENT_LINKS, listenerLink);
    int releasedBefore = counterValue(EVENT_TOTAL, takeoverTags, {"event.stage": "settled",
        "event.outcome": "released"});

    // A manual-ack listener that never acknowledges, so the message it receives stays in flight
    string listenerId = "obs-takeover-listener-" + uuid:createType1AsString();
    Listener 'listener = check new (NO_AUTH_ENDPOINT, listenerId, {topic: OBS_TAKEOVER_TOPIC, qos: 1},
        manualAcks = true);
    Service takeoverService = service object {
        remote function onMessage(Message message) returns error? {
            _ = check string:fromBytes(message.payload);
        }
    };
    check 'listener.attach(takeoverService);
    check 'listener.'start();
    test:assertEquals(gaugeValue(EVENT_LINKS, listenerLink), linksBefore + 1.0);
    Client sender = check new (NO_AUTH_ENDPOINT, uuid:createType1AsString());
    _ = check sender->publish(OBS_TAKEOVER_TOPIC, {payload: "held".toBytes(), qos: 1});
    check waitUntil(() => gaugeValue(EVENT_INPROGRESS, takeoverTags, {"inprogress.kind": "inflight"}) == 1.0,
        "the unacknowledged message is not in flight");

    // A second connection with the same client id takes the session over: the broker disconnects the listener, so
    // its link goes down and the message it can no longer acknowledge is released
    Client takeover = check new (NO_AUTH_ENDPOINT, listenerId);
    check waitUntil(() => gaugeValue(EVENT_LINKS, listenerLink) == linksBefore,
        "the listener's link did not go down when its session was taken over");
    check waitUntil(() => gaugeValue(EVENT_INPROGRESS, takeoverTags, {"inprogress.kind": "inflight"}) == 0.0,
        "the message handed out on the lost connection is still in flight");
    test:assertEquals(counterValue(EVENT_TOTAL, takeoverTags, {"event.stage": "settled",
        "event.outcome": "released"}) - releasedBefore, 1);

    // The same for a client
    string clientId = "obs-takeover-client-" + uuid:createType1AsString();
    Client first = check new (NO_AUTH_ENDPOINT, clientId);
    float clientLinks = gaugeValue(EVENT_LINKS, {"type": "client", "link.kind": "connection"});
    Client second = check new (NO_AUTH_ENDPOINT, clientId);
    check waitUntil(() => gaugeValue(EVENT_LINKS, {"type": "client", "link.kind": "connection"}) == clientLinks,
        "the first client's link did not go down when its session was taken over");

    check takeover->disconnect();
    check takeover->close();
    check second->disconnect();
    check second->close();
    check first->close();
    check sender->disconnect();
    check sender->close();
    // The listener lost its session, so its stop may fail; either way nothing of it stays counted
    Error? stopped = 'listener.immediateStop();
    string stopOutcome = stopped is () ? "succeeded" : "failed";
    test:assertEquals(gaugeValue(EVENT_LINKS, listenerLink), linksBefore,
        string `the listener's link is counted after its stop ${stopOutcome}`);
    test:assertEquals(gaugeValue(EVENT_INPROGRESS, takeoverTags, {"inprogress.kind": "inflight"}), 0.0,
        string `a message is in flight after the listener's stop ${stopOutcome}`);
}

// The mock tracer keeps spans by service: the manual-ack service is declared with this attach point
const OBS_MANUAL_SERVICE_NAME = "mqtt-observability-manual";

@test:Config {groups: ["observability-spans"]}
function testCallerCompleteSpanAndItsAcknowledgement() returns error? {
    Client 'client = check new (NO_AUTH_ENDPOINT, uuid:createType1AsString());
    _ = check 'client->publish(OBS_MANUAL_TOPIC, {payload: "span-ack".toBytes(), qos: 1});
    check waitUntil(() => acknowledgementSpans().length() >= 1, "the acknowledgement span did not finish");
    check 'client->disconnect();
    check 'client->close();

    mockextension:Span[] completeSpans = mockextension:getFinishedSpans(OBS_MANUAL_SERVICE_NAME).filter(span =>
        span.operationName == "ballerina/mqtt/Caller:complete");
    test:assertTrue(completeSpans.length() >= 1, "no span for Caller->complete()");
    mockextension:Span complete = completeSpans[completeSpans.length() - 1];
    test:assertEquals(complete.tags["event.stage"], "settled");
    test:assertEquals(complete.tags["module"], "mqtt");
    test:assertEquals(complete.tags["destination.template"], OBS_MANUAL_TOPIC);

    // The acknowledgement is sent after complete() returns: its outcome is on a child span
    mockextension:Span[] acknowledgements = acknowledgementSpans().filter(span => completeSpans.some(parent =>
        parent.spanId == span.parentId));
    test:assertTrue(acknowledgements.length() >= 1, "the acknowledgement span is not a child of a complete span");
    test:assertEquals(acknowledgements[0].tags["event.stage"], "settled");
    test:assertEquals(acknowledgements[0].tags["event.outcome"], "accepted");
}

isolated function acknowledgementSpans() returns mockextension:Span[] {
    return mockextension:getFinishedSpans(OBS_MANUAL_SERVICE_NAME).filter(span =>
        span.operationName == "ballerina/mqtt/Caller:acknowledge");
}

isolated function keptCallerCount() returns int {
    lock {
        return obsKeptCallers.length();
    }
}

@test:Config {groups: ["observability-spans"]}
function testClientReceiveSpanLinksTheMessage() returns error? {
    Client receiver = check new (NO_AUTH_ENDPOINT, uuid:createType1AsString());
    check receiver->subscribe({topic: OBS_SPAN_RECEIVE_TOPIC, qos: 1});
    Client sender = check new (NO_AUTH_ENDPOINT, uuid:createType1AsString());
    _ = check sender->publish(OBS_SPAN_RECEIVE_TOPIC, {payload: "pulled".toBytes(), qos: 1});
    stream<Message, error?> messages = check receiver->receive();
    _ = check messages.next();
    check receiver->disconnect();
    check receiver->close();
    check sender->disconnect();
    check sender->close();

    // Taken outside any observed code, so the span is a root span under the connector's own service name
    mockextension:Span[] spans = mockextension:getFinishedSpans("mqtt").filter(span =>
        span.operationName == "ballerina/mqtt/Client:receive" && span.tags["destination.name"] ==
        OBS_SPAN_RECEIVE_TOPIC);
    test:assertEquals(spans.length(), 1);
    mockextension:Span span = spans[0];
    test:assertEquals(span.tags["module"], "mqtt");
    test:assertEquals(span.tags["type"], "client");
    test:assertEquals(span.tags["destination.template"], OBS_SPAN_RECEIVE_TOPIC);
    test:assertEquals(span.tags["event.stage"], "received");
    test:assertEquals(span.tags["event.size"], "6");
    test:assertTrue(span.tags.hasKey("event.position"));
}

// The mock tracer's propagators are no-ops, so no trace context travels in the messages here: that the handler span
// is the publisher's child is tested in the native tests (MqttTracingUtilTest) and checked against Jaeger.
@test:Config {groups: ["observability-spans"]}
function testEveryHandlerSpanCarriesTheConnectorTags() returns error? {
    Client 'client = check new (NO_AUTH_ENDPOINT, uuid:createType1AsString());
    foreach int i in 1 ... 3 {
        _ = check 'client->publish(OBS_AUTO_TOPIC, {payload: string `traced-${i}`.toBytes(), qos: 1});
    }
    check waitUntil(() => autoReceivedCount("traced-") == 3, "the listener did not receive 3 traced messages");
    check waitUntil(() => tracedHandlerSpans().length() >= 3, "3 handler spans did not finish");
    check 'client->disconnect();
    check 'client->close();

    // Calls made outside a service are traced under the runtime's default service name
    mockextension:Span[] publishSpans = mockextension:getFinishedSpans("Ballerina").filter(span =>
        span.operationName == "ballerina/mqtt/Client:publish" && span.tags["destination.name"] == OBS_AUTO_TOPIC
        && isTracedPayloadSpan(span));
    test:assertEquals(publishSpans.length(), 3);
    foreach mockextension:Span span in publishSpans {
        test:assertEquals(span.tags["module"], "mqtt");
        test:assertEquals(span.tags["type"], "client");
        test:assertEquals(span.tags["destination.template"], OBS_AUTO_TOPIC);
        test:assertEquals(span.tags["server.address"], "localhost");
    }

    mockextension:Span[] handlerSpans = tracedHandlerSpans();
    string[] traceIds = [];
    foreach mockextension:Span span in handlerSpans {
        // Every delivery, not only the first, carries the connector's tags
        test:assertEquals(span.tags["module"], "mqtt");
        test:assertEquals(span.tags["protocol"], "mqtt");
        test:assertEquals(span.tags["destination.name"], OBS_AUTO_TOPIC);
        test:assertEquals(span.tags["destination.template"], OBS_AUTO_FILTER);
        test:assertEquals(span.tags["server.address"], "localhost");
        test:assertEquals(span.tags["server.port"], "1883");
        test:assertEquals(span.tags["handler.name"], "onMessage");
        test:assertEquals(span.tags["event.type"], "message");
        test:assertTrue(span.tags.hasKey("event.size"));
        test:assertTrue(span.tags.hasKey("event.position"));
        traceIds.push(span.traceId);
    }
    // Each delivery is its own handler run
    test:assertEquals(traceIds.length(), 3);
    test:assertTrue(traceIds[0] != traceIds[1] && traceIds[1] != traceIds[2] && traceIds[0] != traceIds[2]);
}

isolated function tracedHandlerSpans() returns mockextension:Span[] {
    return mockextension:getFinishedSpans(OBS_SERVICE_NAME).filter(span => span.tags["destination.name"] ==
        OBS_AUTO_TOPIC && isTracedPayloadSpan(span));
}

isolated function isTracedPayloadSpan(mockextension:Span span) returns boolean {
    // The traced messages are 8 bytes long ("traced-1"); the spans of the other tests' messages are not
    return span.tags["event.size"] == "8";
}

isolated function autoReceivedCount(string prefix) returns int {
    lock {
        return obsAutoReceived.filter(payload => payload.startsWith(prefix)).length();
    }
}

isolated function manualReceivedCount() returns int {
    lock {
        return obsManualReceived.length();
    }
}

// The sum of the counters of a metric whose tags include all the given ones
isolated function counterValue(string name, map<string> tags, map<string> moreTags = {}) returns int {
    int total = 0;
    foreach observe:Metric metric in observe:getAllMetrics() {
        int|float value = metric.value;
        if metric.name == name && hasTags(metric.tags, tags) && hasTags(metric.tags, moreTags) && value is int {
            total += value;
        }
    }
    return total;
}

// The sum of the gauges of a metric whose tags include all the given ones
isolated function gaugeValue(string name, map<string> tags, map<string> moreTags = {}) returns float {
    float total = 0.0;
    foreach observe:Metric metric in observe:getAllMetrics() {
        int|float value = metric.value;
        if metric.name == name && hasTags(metric.tags, tags) && hasTags(metric.tags, moreTags) {
            total += value is float ? value : <float>value;
        }
    }
    return total;
}

isolated function hasTags(map<string> actual, map<string> expected) returns boolean {
    foreach [string, string] [key, value] in expected.entries() {
        if actual[key] != value {
            return false;
        }
    }
    return true;
}

function waitUntil(function () returns boolean condition, string failure) returns error? {
    foreach int _ in 0 ..< 100 {
        if condition() {
            return;
        }
        runtime:sleep(0.1);
    }
    return error(failure);
}
