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

/**
 * Metric names, tag keys and tag values of the MQTT connector's observability, shared by every event connector.
 */
public final class MqttObservabilityConstants {

    // No module prefix: the module is a tag, so one query spans every event connector
    static final String[] METRIC_EVENTS = {"event_total", "Events finishing each stage of their lifecycle"};
    static final String[] METRIC_EVENT_BYTES_TRANSFERRED = {
            "event_bytes_transferred_total", "Total payload bytes moved"};
    static final String[] METRIC_INPROGRESS = {
            "event_inprogress", "Events taken from the source but not yet finished"};
    static final String[] METRIC_LINKS_ACTIVE = {
            "event_links_active", "Links to the MQTT broker that are currently up"};

    // Universal tags
    static final String TAG_SERVER_ADDRESS = "server.address";
    static final String TAG_SERVER_PORT = "server.port";

    // Identity tags
    static final String TAG_MODULE = "module";
    static final String TAG_PROTOCOL = "protocol";
    static final String TAG_TYPE = "type";
    static final String TAG_DIRECTION = "direction";
    static final String TAG_INSTANCE_URL = "host";

    // Destination tags
    static final String TAG_DESTINATION_TEMPLATE = "destination.template";
    static final String TAG_DESTINATION_KIND = "destination.kind";
    static final String TAG_DESTINATION_NAME = "destination.name";
    static final String TAG_CONSUMER_GROUP = "consumer.group";
    static final String TAG_DESTINATION_PARTITION = "destination.partition";

    // Classification tags
    static final String TAG_EVENT_STAGE = "event.stage";
    static final String TAG_EVENT_OUTCOME = "event.outcome";
    static final String TAG_EVENT_OUTCOME_REASON = "event.outcome_reason";
    static final String TAG_HANDLER_NAME = "handler.name";
    static final String TAG_EVENT_TYPE = "event.type";
    static final String TAG_INPROGRESS_KIND = "inprogress.kind";
    static final String TAG_LINK_KIND = "link.kind";
    static final String TAG_EVENT_BACKFILL = "event.backfill";

    // Event-scoped tags, recorded on spans only
    static final String TAG_EVENT_CORRELATION_ID = "event.correlation_id";
    static final String TAG_EVENT_SIZE = "event.size";
    static final String TAG_EVENT_POSITION = "event.position";

    /** Value of a tag that does not apply, so every increment of a metric has the same keys. */
    public static final String NONE = "none";
    static final String OTHER_ERROR = "_OTHER";

    static final String MODULE_MQTT = "mqtt";
    static final String PROTOCOL_MQTT = "mqtt";
    public static final String TYPE_CLIENT = "client";
    public static final String TYPE_LISTENER = "listener";
    static final String DESTINATION_KIND_TOPIC = "topic";
    static final String EVENT_TYPE_MESSAGE = "message";
    public static final String HANDLER_ON_MESSAGE = "onMessage";
    public static final String HANDLER_ON_ERROR = "onError";
    public static final String HANDLER_ON_COMPLETE = "onComplete";

    static final String DIRECTION_INBOUND = "inbound";
    static final String DIRECTION_OUTBOUND = "outbound";

    static final String STAGE_RECEIVED = "received";
    static final String STAGE_PUBLISHED = "published";
    static final String STAGE_SETTLED = "settled";

    static final String OUTCOME_SUCCESS = "success";
    static final String OUTCOME_FAILURE = "failure";
    static final String OUTCOME_SKIPPED = "skipped";
    // AMQP 1.0 terminal outcomes. MQTT has only an acknowledgement (PUBACK or PUBREC), which maps to accepted.
    static final String OUTCOME_ACCEPTED = "accepted";
    static final String OUTCOME_RELEASED = "released";

    static final String REASON_ACK_FAILED = "ack_failed";
    public static final String REASON_NO_HANDLER_MATCHED = "no_handler_matched";

    static final String INPROGRESS_INFLIGHT = "inflight";
    static final String INPROGRESS_BUFFERED = "buffered";
    static final String LINK_CONNECTION = "connection";

    // A shared subscription is $share/<group>/<topic filter>; the group is the consumer group
    static final String SHARED_SUBSCRIPTION_PREFIX = "$share/";

    // Tracing
    static final String OBJECT_CLIENT = "Client";
    static final String ACTION_RECEIVE = "receive";
    static final String OBJECT_CALLER = "Caller";
    static final String ACTION_ACKNOWLEDGE = "acknowledge";
    static final String SERVICE_NAME = "mqtt";
    static final String TRACEPARENT = "traceparent";
    static final int MAX_TRACKED_MESSAGES = 10000;

    static final String PORT_TCP = "1883";
    static final String PORT_SSL = "8883";
    static final String PORT_WS = "80";
    static final String PORT_WSS = "443";

    private MqttObservabilityConstants() {
    }
}
