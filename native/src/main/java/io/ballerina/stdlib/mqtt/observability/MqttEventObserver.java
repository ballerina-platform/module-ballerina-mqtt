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
import io.ballerina.runtime.api.utils.TypeUtils;
import io.ballerina.runtime.api.values.BArray;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.observability.ObserveUtils;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.stdlib.mqtt.utils.MqttConstants;
import org.eclipse.paho.mqttv5.client.MqttClientException;
import org.eclipse.paho.mqttv5.common.MqttException;
import org.eclipse.paho.mqttv5.common.MqttMessage;
import org.eclipse.paho.mqttv5.common.packet.MqttReturnCode;
import org.eclipse.paho.mqttv5.common.util.MqttTopicValidator;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

import static io.ballerina.stdlib.mqtt.observability.MqttObservabilityConstants.NONE;

/**
 * Records the {@code event_*} metrics of one MQTT client or listener. One instance is attached to each Ballerina
 * client or listener object; {@link #of(BObject)} returns one that records nothing when none is attached, so call
 * sites never check for null. Every public method catches what it throws, so observability never breaks messaging.
 */
public final class MqttEventObserver {

    private static final Logger LOGGER = Logger.getLogger(MqttEventObserver.class.getName());
    private static final String NATIVE_DATA_KEY = "MqttEventObserver";
    private static final MqttEventObserver DISABLED = new MqttEventObserver(false,
            MqttObservabilityConstants.TYPE_CLIENT, null);

    private enum LinkState { NEW, UP, DOWN, CLOSED }

    private final boolean enabled;
    private final String type;
    private final String serverAddress;
    private final String serverPort;

    // The topic filters subscribed to, without a $share/<group>/ prefix, each with its consumer group
    private volatile List<Subscription> subscriptions = List.of();
    private LinkState linkState = LinkState.NEW;

    // Messages a listener handed to the application and that are not settled yet
    private final Set<MqttDelivery> unsettled = ConcurrentHashMap.newKeySet();
    // Messages a client received and holds in its queue until the application takes them, per destination
    private final Map<String, AtomicLong> buffered = new ConcurrentHashMap<>();
    private final Object trackingLock = new Object();
    // Guarded by trackingLock, so a message arriving while the client or listener closes is either drained or not
    // tracked
    private boolean closed = false;
    // Counts of unsettled messages that arrived past the tracking limit, per topic filter and group, guarded by
    // trackingLock: a stop releases them too
    private final Map<Subscription, Long> overflowUnsettled = new HashMap<>();

    MqttEventObserver(boolean enabled, String type, String serverUri) {
        this.enabled = enabled;
        this.type = type;
        String[] server = parseServerUri(serverUri);
        this.serverAddress = server[0];
        this.serverPort = server[1];
    }

    /**
     * Creates the observer of a client and attaches it to the Ballerina client object.
     */
    public static void attachToClient(BObject client, BString serverUri, BMap<BString, Object> configuration) {
        attach(client, MqttObservabilityConstants.TYPE_CLIENT, serverUri, configuration);
    }

    /**
     * Creates the observer of a listener and attaches it to the Ballerina listener object.
     */
    public static void attachToListener(BObject listener, BString serverUri, BMap<BString, Object> configuration) {
        attach(listener, MqttObservabilityConstants.TYPE_LISTENER, serverUri, configuration);
    }

    private static void attach(BObject object, String type, BString serverUri,
                               BMap<BString, Object> configuration) {
        try {
            if (object == null || !MqttMetricsUtil.isMetricsEnabled()) {
                return;
            }
            MqttEventObserver observer = new MqttEventObserver(true, type,
                    firstServerUri(serverUri, configuration));
            observer.registerLink();
            object.addNativeData(NATIVE_DATA_KEY, observer);
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to attach the MQTT event observer", t);
        }
    }

    /**
     * Returns the observer attached to a Ballerina object, or one that records nothing.
     */
    public static MqttEventObserver of(BObject object) {
        Object observer = object == null ? null : object.getNativeData(NATIVE_DATA_KEY);
        return observer instanceof MqttEventObserver mqttEventObserver ? mqttEventObserver : DISABLED;
    }

    /**
     * Attaches this observer to another Ballerina object, such as the Caller of a listener handler.
     */
    public void shareWith(BObject object) {
        if (enabled && object != null) {
            object.addNativeData(NATIVE_DATA_KEY, this);
        }
    }

    /**
     * Records the topic filters of a subscribe, so received messages are counted against the filter that matched
     * them rather than against the topic, which can have unbounded cardinality.
     */
    public void subscribed(BArray bSubscriptions) {
        if (!enabled || bSubscriptions == null) {
            return;
        }
        try {
            List<Subscription> all = new ArrayList<>(subscriptions);
            for (int i = 0; i < bSubscriptions.size(); i++) {
                Object value = bSubscriptions.get(i);
                if (value instanceof BMap<?, ?> subscription) {
                    Object topic = subscription.get(MqttConstants.TOPIC);
                    if (topic != null) {
                        Subscription parsed = Subscription.parse(topic.toString());
                        if (!all.contains(parsed)) {
                            all.add(parsed);
                        }
                    }
                }
            }
            Collections.sort(all);
            subscriptions = List.copyOf(all);
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record an MQTT subscription", t);
        }
    }

    String getType() {
        return type;
    }

    String getServerAddress() {
        return serverAddress;
    }

    String getServerPort() {
        return serverPort;
    }

    boolean isEnabled() {
        return enabled;
    }

    private boolean isListener() {
        return MqttObservabilityConstants.TYPE_LISTENER.equals(type);
    }

    private String handlerName() {
        return isListener() ? MqttObservabilityConstants.HANDLER_ON_MESSAGE : NONE;
    }

    /**
     * Records the outcome of a publish (a client's publish or a Caller's respond).
     */
    public void published(String topic, boolean success, long bytes) {
        if (!enabled) {
            return;
        }
        try {
            MqttMetricsUtil.reportEventStage(eventContext(topic, NONE),
                    MqttObservabilityConstants.STAGE_PUBLISHED,
                    success ? MqttObservabilityConstants.OUTCOME_SUCCESS : MqttObservabilityConstants.OUTCOME_FAILURE,
                    NONE, NONE, 1);
            if (success) {
                MqttMetricsUtil.reportBytesTransferred(destinationContext(topic),
                        MqttObservabilityConstants.DIRECTION_OUTBOUND, bytes);
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record an MQTT publish", t);
        }
    }

    /**
     * Records one message a listener received. A QoS 0 message has no acknowledgement, so it is settled on delivery;
     * a QoS 1 or 2 message stays in flight until it is acknowledged or the listener stops.
     *
     * @return the delivery, to be passed to its settlement; never {@code null}
     */
    public MqttDelivery received(MqttMessage message, String topic) {
        MqttDelivery delivery = new MqttDelivery(NONE, NONE);
        if (!enabled || message == null) {
            return delivery;
        }
        try {
            Subscription subscription = subscriptionOf(topic);
            delivery = new MqttDelivery(subscription.filter(), subscription.group());
            MqttMetricsUtil.reportEventStage(eventContext(delivery.getDestination(), delivery.getConsumerGroup()),
                    MqttObservabilityConstants.STAGE_RECEIVED, MqttObservabilityConstants.OUTCOME_SUCCESS, NONE,
                    NONE, 1);
            MqttMetricsUtil.reportBytesTransferred(destinationContext(delivery.getDestination()),
                    MqttObservabilityConstants.DIRECTION_INBOUND, sizeOf(message));
            if (message.getQos() == 0) {
                delivery.finish();
                reportSettled(delivery, MqttObservabilityConstants.OUTCOME_ACCEPTED, NONE);
                return delivery;
            }
            track(delivery);
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record an MQTT delivery", t);
        }
        return delivery;
    }

    void track(MqttDelivery delivery) {
        synchronized (trackingLock) {
            if (closed) {
                return;
            }
            if (unsettled.size() >= MqttObservabilityConstants.MAX_TRACKED_MESSAGES) {
                delivery.setOverflow(true);
                overflowUnsettled.merge(subscriptionOf(delivery), 1L, Long::sum);
                return;
            }
            unsettled.add(delivery);
            delivery.setTracked(true);
            reportInflight(delivery, 1);
        }
    }

    /**
     * Records a message the listener could not give to the application, as a second received increment. It was
     * never handed out, so it leaves the in-flight count, and no settlement is counted for it.
     */
    public void skipped(MqttDelivery delivery, String reason) {
        if (!enabled || delivery == null) {
            return;
        }
        try {
            MqttMetricsUtil.reportEventStage(eventContext(delivery.getDestination(), delivery.getConsumerGroup()),
                    MqttObservabilityConstants.STAGE_RECEIVED, MqttObservabilityConstants.OUTCOME_SKIPPED, reason,
                    NONE, 1);
            if (delivery.finish()) {
                untrack(delivery);
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record a skipped MQTT delivery", t);
        }
    }

    /**
     * Records the acknowledgement the MQTT client sends by itself when the handler returns and manual
     * acknowledgements are off. It is sent whether the handler succeeded or not, so the message is accepted.
     */
    public void autoSettled(MqttDelivery delivery, String reason) {
        settle(delivery, null, reason);
    }

    /**
     * Records the outcome of a Caller's complete. A failed acknowledgement leaves the message with the broker, which
     * delivers it again, so it counts as released.
     */
    public void settled(MqttDelivery delivery, Throwable error) {
        settle(delivery, error, NONE);
    }

    private void settle(MqttDelivery delivery, Throwable error, String reason) {
        if (!enabled || delivery == null) {
            return;
        }
        try {
            // A delivery already counted, settled on delivery (QoS 0), settled before or released when the listener
            // stopped, is not counted again
            if (!delivery.finish() || !untrack(delivery)) {
                return;
            }
            if (error == null) {
                reportSettled(delivery, MqttObservabilityConstants.OUTCOME_ACCEPTED, reason);
            } else {
                reportSettled(delivery, MqttObservabilityConstants.OUTCOME_RELEASED,
                        MqttObservabilityConstants.REASON_ACK_FAILED);
                failed(error);
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record an MQTT settlement", t);
        }
    }

    // Takes a finished delivery out of the in-flight bookkeeping. Returns false for a delivery past the tracking limit
    // that a stop already released, so it is not counted again.
    private boolean untrack(MqttDelivery delivery) {
        if (delivery.isOverflow()) {
            synchronized (trackingLock) {
                if (closed) {
                    return false;
                }
                overflowUnsettled.computeIfPresent(subscriptionOf(delivery), (key, count) -> count > 1 ? count - 1
                        : null);
            }
        } else if (delivery.isTracked() && unsettled.remove(delivery)) {
            reportInflight(delivery, -1);
        }
        return true;
    }

    private void reportSettled(MqttDelivery delivery, String outcome, String reason) {
        MqttMetricsUtil.reportEventStage(eventContext(delivery.getDestination(), delivery.getConsumerGroup()),
                MqttObservabilityConstants.STAGE_SETTLED, outcome, reason, handlerName(), 1);
    }

    /**
     * Records one message a client received into its queue. The client acknowledges a message as soon as it is
     * queued, so it is settled on arrival, and is buffered until the application takes it from a stream.
     */
    public void clientReceived(MqttMessage message, String topic) {
        if (!enabled || message == null) {
            return;
        }
        try {
            Subscription subscription = subscriptionOf(topic);
            MqttEventObserverContext received = eventContext(subscription.filter(), subscription.group());
            MqttMetricsUtil.reportEventStage(received, MqttObservabilityConstants.STAGE_RECEIVED,
                    MqttObservabilityConstants.OUTCOME_SUCCESS, NONE, NONE, 1);
            MqttMetricsUtil.reportBytesTransferred(destinationContext(subscription.filter()),
                    MqttObservabilityConstants.DIRECTION_INBOUND, sizeOf(message));
            MqttMetricsUtil.reportEventStage(eventContext(subscription.filter(), subscription.group()),
                    MqttObservabilityConstants.STAGE_SETTLED, MqttObservabilityConstants.OUTCOME_ACCEPTED, NONE,
                    NONE, 1);
            synchronized (trackingLock) {
                if (!closed) {
                    buffered.computeIfAbsent(subscription.filter(), key -> new AtomicLong()).incrementAndGet();
                    reportBuffered(subscription, 1);
                }
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record an MQTT client delivery", t);
        }
    }

    /**
     * Records the application taking a message from the client's queue, or the queue discarding it.
     */
    public void unbuffered(String topic) {
        if (!enabled) {
            return;
        }
        try {
            Subscription subscription = subscriptionOf(topic);
            synchronized (trackingLock) {
                AtomicLong count = buffered.get(subscription.filter());
                if (count != null && count.get() > 0) {
                    count.decrementAndGet();
                    reportBuffered(subscription, -1);
                }
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record an MQTT message leaving the queue", t);
        }
    }

    /**
     * Records the client or listener being closed. Messages a listener did not settle go back to the broker; the
     * messages a client still had queued were already acknowledged, so only its buffered gauge is reset.
     */
    public void closed() {
        if (!enabled) {
            return;
        }
        try {
            List<MqttDelivery> released = new ArrayList<>();
            Map<String, Long> discarded = new HashMap<>();
            Map<Subscription, Long> overflowReleased;
            synchronized (trackingLock) {
                if (closed) {
                    return;
                }
                closed = true;
                overflowReleased = new HashMap<>(overflowUnsettled);
                overflowUnsettled.clear();
                for (MqttDelivery delivery : unsettled) {
                    if (unsettled.remove(delivery) && delivery.finish()) {
                        released.add(delivery);
                    }
                }
                buffered.forEach((destination, count) -> discarded.put(destination, count.getAndSet(0)));
            }
            for (MqttDelivery delivery : released) {
                reportSettled(delivery, MqttObservabilityConstants.OUTCOME_RELEASED, NONE);
                reportInflight(delivery, -1);
            }
            overflowReleased.forEach((subscription, count) -> MqttMetricsUtil.reportEventStage(
                    eventContext(subscription.filter(), subscription.group()),
                    MqttObservabilityConstants.STAGE_SETTLED, MqttObservabilityConstants.OUTCOME_RELEASED, NONE,
                    handlerName(), count));
            discarded.forEach((destination, count) -> {
                if (count > 0) {
                    reportBuffered(subscriptionOf(destination), -count);
                }
            });
            linkClosed();
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record an MQTT close", t);
        }
    }

    int inflight() {
        return unsettled.size();
    }

    long buffered() {
        return buffered.values().stream().mapToLong(AtomicLong::get).sum();
    }

    // A delta, not a value: several clients on one topic filter share the series
    private void reportInflight(MqttDelivery delivery, int delta) {
        MqttEventObserverContext observerContext = destinationContext(delivery.getDestination());
        observerContext.addTag(MqttObservabilityConstants.TAG_CONSUMER_GROUP, delivery.getConsumerGroup());
        observerContext.addTag(MqttObservabilityConstants.TAG_DESTINATION_PARTITION, NONE);
        MqttMetricsUtil.reportInProgress(observerContext, MqttObservabilityConstants.INPROGRESS_INFLIGHT, delta);
    }

    private void reportBuffered(Subscription subscription, long delta) {
        MqttEventObserverContext observerContext = destinationContext(subscription.filter());
        observerContext.addTag(MqttObservabilityConstants.TAG_CONSUMER_GROUP, subscription.group());
        observerContext.addTag(MqttObservabilityConstants.TAG_DESTINATION_PARTITION, NONE);
        MqttMetricsUtil.reportInProgress(observerContext, MqttObservabilityConstants.INPROGRESS_BUFFERED, delta);
    }

    /**
     * Records the link going up (connected, reconnected, an operation that reached the broker) or down.
     */
    public synchronized void linkState(boolean up) {
        if (!enabled || linkState == LinkState.CLOSED) {
            return;
        }
        try {
            if (up && linkState != LinkState.UP) {
                MqttMetricsUtil.reportLinksActive(context(), 1);
                linkState = LinkState.UP;
            } else if (!up && linkState == LinkState.UP) {
                MqttMetricsUtil.reportLinksActive(context(), -1);
                linkState = LinkState.DOWN;
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record the MQTT link state", t);
        }
    }

    /**
     * Records a failed operation; the link goes down when the error says the broker cannot be reached.
     */
    public void failed(Throwable error) {
        try {
            if (isConnectionError(error)) {
                linkState(false);
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record an MQTT failure", t);
        }
    }

    private synchronized void linkClosed() {
        if (!enabled || linkState == LinkState.CLOSED) {
            return;
        }
        if (linkState == LinkState.UP) {
            MqttMetricsUtil.reportLinksActive(context(), -1);
        }
        linkState = LinkState.CLOSED;
    }

    private void registerLink() {
        MqttMetricsUtil.reportLinksActive(context(), 0);
    }

    private MqttEventObserverContext context() {
        return new MqttEventObserverContext(type, serverAddress, serverPort);
    }

    private MqttEventObserverContext destinationContext(String destination) {
        return new MqttEventObserverContext(type, serverAddress, serverPort, destination);
    }

    private MqttEventObserverContext eventContext(String destination, String consumerGroup) {
        MqttEventObserverContext observerContext = destinationContext(destination);
        observerContext.addTag(MqttObservabilityConstants.TAG_CONSUMER_GROUP, consumerGroup);
        // MQTT topics have no partitions
        observerContext.addTag(MqttObservabilityConstants.TAG_DESTINATION_PARTITION, NONE);
        return observerContext;
    }

    /**
     * Returns the destination tag of a topic: the subscribed topic filter that matches it, or the topic itself.
     */
    String destinationOf(String topic) {
        return subscriptionOf(topic).filter();
    }

    /**
     * Returns the destination tag of an operation that spans every subscription: the sorted, comma-joined filters.
     */
    String subscribedDestinations() {
        List<Subscription> current = subscriptions;
        if (current.isEmpty()) {
            return NONE;
        }
        return String.join(",", current.stream().map(Subscription::filter).distinct().toList());
    }

    String consumerGroupOf(String topic) {
        return subscriptionOf(topic).group();
    }

    private static Subscription subscriptionOf(MqttDelivery delivery) {
        return new Subscription(delivery.getDestination(), delivery.getConsumerGroup());
    }

    private Subscription subscriptionOf(String topic) {
        if (topic == null || topic.isEmpty()) {
            return new Subscription(NONE, NONE);
        }
        for (Subscription subscription : subscriptions) {
            if (subscription.filter().equals(topic) || subscription.matches(topic)) {
                return subscription;
            }
        }
        return new Subscription(topic, NONE);
    }

    /**
     * Adds the standard tags to the runtime's observer context of a handler run or client call, so the runtime's
     * own metrics can be filtered like the {@code event_*} metrics.
     */
    void tagRuntimeContext(ObserverContext context, String destination) {
        if (context == null) {
            return;
        }
        context.addTag(MqttObservabilityConstants.TAG_MODULE, MqttObservabilityConstants.MODULE_MQTT);
        context.addTag(MqttObservabilityConstants.TAG_PROTOCOL, MqttObservabilityConstants.PROTOCOL_MQTT);
        context.addTag(MqttObservabilityConstants.TAG_TYPE, type);
        context.addTag(MqttObservabilityConstants.TAG_DESTINATION_TEMPLATE,
                destination == null || destination.isEmpty() ? NONE : destination);
        String instanceUrl = MqttMetricsUtil.getInstanceUrl();
        if (instanceUrl != null) {
            context.addTag(MqttObservabilityConstants.TAG_INSTANCE_URL, instanceUrl);
        }
    }

    /**
     * Tags the observer context of the client call running now and returns it, or {@code null} when the call is
     * not observed. A context is never created here.
     */
    ObserverContext tagRuntimeCall(Environment env, String destination) {
        if (!ObserveUtils.isObservabilityEnabled() || env == null) {
            return null;
        }
        try {
            ObserverContext context = ObserveUtils.getObserverContextOfCurrentFrame(env);
            tagRuntimeContext(context, destination);
            return context;
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to tag an MQTT call", t);
            return null;
        }
    }

    static int sizeOf(MqttMessage message) {
        try {
            byte[] payload = message.getPayload();
            return payload == null ? 0 : payload.length;
        } catch (Throwable t) {
            return 0;
        }
    }

    static String errorType(Throwable error) {
        if (error == null) {
            return NONE;
        }
        if (error instanceof BError bError) {
            String name = TypeUtils.getType(bError).getName();
            return name == null || name.isEmpty() ? MqttObservabilityConstants.OTHER_ERROR : name;
        }
        String name = error.getClass().getSimpleName();
        return name.isEmpty() ? MqttObservabilityConstants.OTHER_ERROR : name;
    }

    /**
     * Returns whether an error says the broker cannot be reached: the connection was lost or refused, or the client
     * is not connected.
     */
    static boolean isConnectionError(Throwable error) {
        Throwable cause = error;
        for (int depth = 0; cause != null && depth < 10; depth++) {
            if (cause instanceof MqttException mqttException) {
                int reasonCode = mqttException.getReasonCode();
                return reasonCode == MqttClientException.REASON_CODE_CONNECTION_LOST
                        || reasonCode == MqttClientException.REASON_CODE_CLIENT_NOT_CONNECTED
                        || reasonCode == MqttClientException.REASON_CODE_SERVER_CONNECT_ERROR
                        || reasonCode == MqttClientException.REASON_CODE_SERVER_DISCONNECTED
                        || reasonCode == MqttClientException.REASON_CODE_CLIENT_TIMEOUT
                        || reasonCode == MqttReturnCode.RETURN_CODE_SERVER_UNAVAILABLE
                        || reasonCode == MqttReturnCode.RETURN_CODE_SERVER_SHUTTING_DOWN;
            }
            if (cause instanceof IOException) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    // The client connects to the first of connectionConfig.serverUris when they are given, else to serverUri
    private static String firstServerUri(BString serverUri, BMap<BString, Object> configuration) {
        if (configuration != null) {
            Object connectionConfig = configuration.get(MqttConstants.CONNECTION_CONFIGURATION);
            if (connectionConfig instanceof BMap<?, ?> connection) {
                Object serverUris = connection.get(MqttConstants.SERVER_URIS);
                if (serverUris instanceof BArray uris && uris.size() > 0) {
                    return uris.getBString(0).getValue();
                }
            }
        }
        return serverUri == null ? null : serverUri.getValue();
    }

    /**
     * Returns the lower-cased host and the port of a broker URI ({@code tcp://}, {@code ssl://}, {@code ws://},
     * {@code wss://}), with the protocol's default port when none is given. User info and paths are dropped, so no
     * credential reaches a tag.
     */
    static String[] parseServerUri(String uri) {
        if (uri == null || uri.isBlank()) {
            return new String[]{NONE, NONE};
        }
        String rest = uri.trim();
        String scheme = "tcp";
        int schemeEnd = rest.indexOf("://");
        if (schemeEnd >= 0) {
            scheme = rest.substring(0, schemeEnd).toLowerCase(Locale.ROOT);
            rest = rest.substring(schemeEnd + 3);
        }
        int pathStart = indexOfAny(rest, '/', '?', '#');
        if (pathStart >= 0) {
            rest = rest.substring(0, pathStart);
        }
        int userInfoEnd = rest.lastIndexOf('@');
        if (userInfoEnd >= 0) {
            rest = rest.substring(userInfoEnd + 1);
        }
        String host;
        String port = null;
        if (rest.startsWith("[")) {
            int close = rest.indexOf(']');
            if (close < 0) {
                return new String[]{NONE, NONE};
            }
            host = rest.substring(1, close);
            if (rest.length() > close + 1 && rest.charAt(close + 1) == ':') {
                port = rest.substring(close + 2);
            }
        } else {
            int colon = rest.lastIndexOf(':');
            if (colon >= 0) {
                host = rest.substring(0, colon);
                port = rest.substring(colon + 1);
            } else {
                host = rest;
            }
        }
        if (host.isEmpty()) {
            return new String[]{NONE, NONE};
        }
        if (port == null || port.isEmpty()) {
            port = defaultPort(scheme);
        }
        return new String[]{host.toLowerCase(Locale.ROOT), port};
    }

    private static String defaultPort(String scheme) {
        return switch (scheme) {
            case "ssl", "tls", "mqtts" -> MqttObservabilityConstants.PORT_SSL;
            case "ws" -> MqttObservabilityConstants.PORT_WS;
            case "wss" -> MqttObservabilityConstants.PORT_WSS;
            case "tcp", "mqtt" -> MqttObservabilityConstants.PORT_TCP;
            default -> NONE;
        };
    }

    private static int indexOfAny(String value, char... characters) {
        int first = -1;
        for (char character : characters) {
            int index = value.indexOf(character);
            if (index >= 0 && (first < 0 || index < first)) {
                first = index;
            }
        }
        return first;
    }

    /**
     * A subscribed topic filter and its consumer group.
     *
     * @param filter the topic filter, without the {@code $share/<group>/} prefix of a shared subscription
     * @param group  the group of a shared subscription ({@code $share/<group>/<filter>}), {@code none} otherwise
     */
    record Subscription(String filter, String group) implements Comparable<Subscription> {

        static Subscription parse(String topic) {
            if (topic.startsWith(MqttObservabilityConstants.SHARED_SUBSCRIPTION_PREFIX)) {
                String shared = topic.substring(MqttObservabilityConstants.SHARED_SUBSCRIPTION_PREFIX.length());
                int separator = shared.indexOf('/');
                if (separator > 0 && separator < shared.length() - 1) {
                    return new Subscription(shared.substring(separator + 1), shared.substring(0, separator));
                }
            }
            return new Subscription(topic, NONE);
        }

        boolean matches(String topic) {
            try {
                return MqttTopicValidator.isMatched(filter, topic);
            } catch (Throwable t) {
                return false;
            }
        }

        @Override
        public int compareTo(Subscription other) {
            int byFilter = filter.compareTo(other.filter);
            return byFilter != 0 ? byFilter : group.compareTo(other.group);
        }
    }
}
