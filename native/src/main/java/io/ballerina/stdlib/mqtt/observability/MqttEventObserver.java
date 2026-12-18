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

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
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
    // Native data of a queued client message: the subscription its buffered count is in
    private static final String NATIVE_BUFFERED_KEY = "MqttBufferedSubscription";
    private static final MqttEventObserver DISABLED = new MqttEventObserver(false,
            MqttObservabilityConstants.TYPE_CLIENT, null);

    private enum LinkState { NEW, UP, DOWN, CLOSED }

    private final boolean enabled;
    private final String type;
    private final String serverAddress;
    private final String serverPort;

    // The topic filters subscribed to, without a $share/<group>/ prefix, each with its consumer group
    private volatile List<Subscription> subscriptions = List.of();
    // Guarded by trackingLock: filters the broker granted, and how many subscribes in progress name each filter. A
    // filter is taken out only when the broker did not grant it and no subscribe in progress names it.
    private final Set<Subscription> grantedSubscriptions = new HashSet<>();
    private final Map<Subscription, Integer> pendingSubscriptions = new HashMap<>();
    private LinkState linkState = LinkState.NEW;

    // Messages a listener handed to the application and that are not settled yet
    private final Set<MqttDelivery> unsettled = ConcurrentHashMap.newKeySet();
    // Messages a client received and holds in its queue until the application takes them, per destination
    private final Map<Subscription, AtomicLong> buffered = new ConcurrentHashMap<>();
    private final Object trackingLock = new Object();
    // Guarded by trackingLock, so a message arriving while the client or listener closes is either drained or not
    // tracked
    private boolean closed = false;
    // Counts of unsettled messages that arrived past the tracking limit, per topic filter and group, guarded by
    // trackingLock: a stop releases them too
    private final Map<OverflowKey, Long> overflowUnsettled = new HashMap<>();
    // How many times the link came up, guarded by this observer's monitor: the connection a delivery arrived on
    private long connectionGeneration = 0;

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
            // Tracing alone needs the observer too, for the identity and the topic filters it puts on spans; every
            // metric it reports is a no-op while metrics are off
            if (object == null || (!MqttMetricsUtil.isMetricsEnabled() && !MqttTracingUtil.isTracingEnabled())) {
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
     * them rather than against the topic, which can have unbounded cardinality. Call it before subscribing, so the
     * first messages (retained ones arrive at once) are matched, and then {@link #subscribeAcknowledged} or
     * {@link #subscribeFailed} with what it returns.
     *
     * @return the filters this call names, to pass on when its outcome is known
     */
    public Object subscribed(BArray bSubscriptions) {
        List<Subscription> named = new ArrayList<>();
        if (!enabled || bSubscriptions == null) {
            return named;
        }
        try {
            synchronized (trackingLock) {
                List<Subscription> all = new ArrayList<>(subscriptions);
                for (Subscription parsed : parse(bSubscriptions)) {
                    if (parsed == null) {
                        continue;
                    }
                    named.add(parsed);
                    pendingSubscriptions.merge(parsed, 1, Integer::sum);
                    if (!all.contains(parsed)) {
                        all.add(parsed);
                    }
                }
                Collections.sort(all);
                subscriptions = List.copyOf(all);
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record an MQTT subscription", t);
        }
        return named;
    }

    /**
     * Records a subscribe that failed: the filters it named are taken out, unless the broker granted them before or
     * another subscribe still in progress names them.
     */
    public void subscribeFailed(Object named) {
        if (!enabled || !(named instanceof List<?> list) || list.isEmpty()) {
            return;
        }
        try {
            settleSubscriptions(list, List.of());
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to take out a failed MQTT subscription", t);
        }
    }

    /**
     * Records the broker's SUBACK, one reason code per filter in the order they were sent: a filter is granted when
     * any of its entries has a code below 0x80. A filter that was not granted is taken out unless the broker granted
     * it before or another subscribe still in progress names it. The MQTT client reports a refusal in the reason
     * codes without failing the call. Without reason codes that line up with the filters, all count as granted.
     */
    public void subscribeAcknowledged(BArray bSubscriptions, int[] reasonCodes, Object named) {
        if (!enabled || !(named instanceof List<?> list) || list.isEmpty()) {
            return;
        }
        try {
            List<Subscription> sent = parse(bSubscriptions);
            List<Object> granted = new ArrayList<>();
            if (reasonCodes == null || sent.size() != reasonCodes.length) {
                granted.addAll(list);
            } else {
                for (int i = 0; i < reasonCodes.length; i++) {
                    if (!isFailureCode(reasonCodes[i]) && sent.get(i) != null) {
                        granted.add(sent.get(i));
                    }
                }
            }
            settleSubscriptions(list, granted);
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to reconcile an MQTT subscription", t);
        }
    }

    // Ends one subscribe's claim on the filters it named, and takes out those nobody holds any more
    private void settleSubscriptions(List<?> named, List<?> granted) {
        synchronized (trackingLock) {
            for (Object subscription : granted) {
                if (subscription instanceof Subscription grantedSubscription) {
                    grantedSubscriptions.add(grantedSubscription);
                }
            }
            for (Object subscription : named) {
                if (subscription instanceof Subscription namedSubscription) {
                    pendingSubscriptions.computeIfPresent(namedSubscription, (key, count) -> count > 1 ? count - 1
                            : null);
                }
            }
            List<Subscription> all = new ArrayList<>(subscriptions);
            all.removeIf(subscription -> named.contains(subscription)
                    && !grantedSubscriptions.contains(subscription)
                    && !pendingSubscriptions.containsKey(subscription));
            subscriptions = List.copyOf(all);
        }
    }

    private static List<Subscription> parse(BArray bSubscriptions) {
        List<Subscription> parsed = new ArrayList<>();
        for (int i = 0; i < bSubscriptions.size(); i++) {
            Object value = bSubscriptions.get(i);
            Object topic = value instanceof BMap<?, ?> subscription ? subscription.get(MqttConstants.TOPIC) : null;
            parsed.add(topic == null ? null : Subscription.parse(topic.toString()));
        }
        return parsed;
    }

    /**
     * Returns whether MQTT 5 reason codes report a failure: any code of 0x80 (128) or more.
     */
    public static boolean isFailure(int[] reasonCodes) {
        if (reasonCodes == null) {
            return false;
        }
        for (int reasonCode : reasonCodes) {
            if (isFailureCode(reasonCode)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isFailureCode(int reasonCode) {
        return reasonCode >= MqttReturnCode.RETURN_CODE_UNSPECIFIED_ERROR;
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
        return received(message, topic, true);
    }

    /**
     * Records one message a listener received, as {@link #received(MqttMessage, String)} does. A message that will
     * not be handed to the application (no handler for it) is only counted received: it is neither settled on
     * delivery nor tracked in flight, and {@link #skipped} counts what happened to it.
     *
     * @param handedOut whether the message is handed to the application
     */
    public MqttDelivery received(MqttMessage message, String topic, boolean handedOut) {
        MqttDelivery delivery = new MqttDelivery(NONE, NONE);
        if (!enabled || message == null) {
            return delivery;
        }
        try {
            Subscription subscription = subscriptionOf(topic);
            delivery = new MqttDelivery(subscription.filter(), subscription.group());
            delivery.setConnection(connectionGeneration());
            MqttMetricsUtil.reportEventStage(eventContext(delivery.getDestination(), delivery.getConsumerGroup()),
                    MqttObservabilityConstants.STAGE_RECEIVED, MqttObservabilityConstants.OUTCOME_SUCCESS, NONE,
                    NONE, 1);
            MqttMetricsUtil.reportBytesTransferred(destinationContext(delivery.getDestination()),
                    MqttObservabilityConstants.DIRECTION_INBOUND, sizeOf(message));
            if (!handedOut) {
                return delivery;
            }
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
                overflowUnsettled.merge(overflowKeyOf(delivery), 1L, Long::sum);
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
                // Nothing to take out when a stop or a lost connection already released it. The count is kept per
                // connection, so a delivery from a connection already released never takes a later one's count.
                OverflowKey key = overflowKeyOf(delivery);
                Long count = overflowUnsettled.get(key);
                if (closed || count == null) {
                    return false;
                }
                if (count > 1) {
                    overflowUnsettled.put(key, count - 1);
                } else {
                    overflowUnsettled.remove(key);
                }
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
    public void clientReceived(MqttMessage message, String topic, BMap<?, ?> record) {
        if (!enabled || message == null) {
            return;
        }
        try {
            Subscription subscription = subscriptionOf(topic);
            // Kept with the queued message, so taking it out updates the series it was counted in even when a later
            // subscribe changes which filter its topic matches
            if (record != null) {
                record.addNativeData(NATIVE_BUFFERED_KEY, subscription);
            }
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
                    buffered.computeIfAbsent(subscription, key -> new AtomicLong()).incrementAndGet();
                    reportBuffered(subscription, 1);
                }
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record an MQTT client delivery", t);
        }
    }

    /**
     * Records the application taking a message from the client's queue, or the queue discarding it.
     *
     * @param message the queued Ballerina message record
     */
    public void unbuffered(Object message) {
        if (!enabled || !(message instanceof BMap<?, ?> record)) {
            return;
        }
        try {
            Subscription subscription;
            if (record.getNativeData(NATIVE_BUFFERED_KEY) instanceof Subscription kept) {
                subscription = kept;
            } else {
                Object topic = record.get(MqttConstants.TOPIC);
                subscription = subscriptionOf(topic == null ? null : topic.toString());
            }
            synchronized (trackingLock) {
                AtomicLong count = buffered.get(subscription);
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
            Unsettled unsettledNow;
            Map<Subscription, Long> discarded = new HashMap<>();
            synchronized (trackingLock) {
                if (closed) {
                    return;
                }
                closed = true;
                unsettledNow = takeUnsettled(Long.MAX_VALUE);
                buffered.forEach((subscription, count) -> discarded.put(subscription, count.getAndSet(0)));
            }
            reportReleased(unsettledNow);
            discarded.forEach((subscription, count) -> {
                if (count > 0) {
                    reportBuffered(subscription, -count);
                }
            });
            linkClosed();
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record an MQTT close", t);
        }
    }

    /**
     * Records the connection being gone without the client being closed (a stop that found it already
     * disconnected, while automatic reconnect may still bring it back). The messages handed out on that connection
     * can no longer be acknowledged, so they are released; the observer keeps observing, so a reconnect brings the
     * link back up and new deliveries are tracked.
     */
    private void connectionGone(long connection) {
        try {
            Unsettled unsettledNow;
            synchronized (trackingLock) {
                unsettledNow = takeUnsettled(connection);
            }
            reportReleased(unsettledNow);
            linkDownUnlessReconnectedSince(connection);
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record a lost MQTT connection", t);
        }
    }

    /**
     * Records the connection dropping (the MQTT client's disconnected callback). The messages handed out on it and
     * not acknowledged can no longer be acknowledged: they are released, as the broker delivers them again, so a
     * redelivery after a reconnect is not counted in flight twice. The link goes down.
     */
    public void connectionLost() {
        if (enabled) {
            connectionGone(connectionGeneration());
        }
    }

    // A reconnect that completed after the stop began is not overwritten by the stale link-down
    private synchronized void linkDownUnlessReconnectedSince(long connection) {
        if (connectionGeneration == connection) {
            linkState(false);
        }
    }

    /**
     * Returns the connection the link is on now, counted by how many times it came up. A stop reads it before it
     * calls the MQTT client and passes it to {@link #stopFailed}.
     */
    public synchronized long connectionGeneration() {
        return connectionGeneration;
    }

    // Called with trackingLock held. Takes out the unsettled deliveries that arrived on the given connection or an
    // earlier one. Whoever removes a delivery owns its in-flight decrement: a settlement that finished it but has
    // not removed it yet counts its own outcome, and then finds nothing to remove.
    private Unsettled takeUnsettled(long upToConnection) {
        List<MqttDelivery> removed = new ArrayList<>();
        List<MqttDelivery> released = new ArrayList<>();
        for (MqttDelivery delivery : unsettled) {
            if (delivery.getConnection() <= upToConnection && unsettled.remove(delivery)) {
                removed.add(delivery);
                if (delivery.finish()) {
                    released.add(delivery);
                }
            }
        }
        Map<Subscription, Long> overflow = new HashMap<>();
        overflowUnsettled.entrySet().removeIf(entry -> {
            if (entry.getKey().connection() > upToConnection) {
                return false;
            }
            overflow.merge(entry.getKey().subscription(), entry.getValue(), Long::sum);
            return true;
        });
        return new Unsettled(removed, released, overflow);
    }

    private static OverflowKey overflowKeyOf(MqttDelivery delivery) {
        return new OverflowKey(subscriptionOf(delivery), delivery.getConnection());
    }

    /**
     * What the count of unsettled deliveries past the tracking limit is kept by.
     *
     * @param subscription the topic filter and group they arrived through
     * @param connection   the connection they arrived on
     */
    private record OverflowKey(Subscription subscription, long connection) {
    }

    private void reportReleased(Unsettled unsettledNow) {
        for (MqttDelivery delivery : unsettledNow.released()) {
            reportSettled(delivery, MqttObservabilityConstants.OUTCOME_RELEASED, NONE);
        }
        for (MqttDelivery delivery : unsettledNow.removed()) {
            reportInflight(delivery, -1);
        }
        unsettledNow.overflow().forEach((subscription, count) -> MqttMetricsUtil.reportEventStage(
                eventContext(subscription.filter(), subscription.group()),
                MqttObservabilityConstants.STAGE_SETTLED, MqttObservabilityConstants.OUTCOME_RELEASED, NONE,
                handlerName(), count));
    }

    /**
     * Deliveries taken out of the unsettled bookkeeping.
     *
     * @param removed  tracked deliveries removed, each owing an in-flight decrement
     * @param released those of them whose fate this removal decided, to count released
     * @param overflow counts of unsettled deliveries past the tracking limit, per subscription
     */
    private record Unsettled(List<MqttDelivery> removed, List<MqttDelivery> released,
                             Map<Subscription, Long> overflow) {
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
                // A new connection, counted before anything that can fail
                connectionGeneration++;
                linkState = LinkState.UP;
                MqttMetricsUtil.reportLinksActive(context(), 1);
            } else if (!up && linkState == LinkState.UP) {
                MqttMetricsUtil.reportLinksActive(context(), -1);
                linkState = LinkState.DOWN;
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "Failed to record the MQTT link state", t);
        }
    }

    /**
     * Records a stop, detach or close that failed:
     * <ul>
     *     <li>the client is already closed: nothing more can happen, so the observer is closed as if the stop had
     *     succeeded;</li>
     *     <li>the client is already disconnected: the unsettled messages are released and the link is down, but the
     *     observer keeps observing, as automatic reconnect can still bring the connection back;</li>
     *     <li>otherwise the connection may still be usable, and only a connection error takes the link down.</li>
     * </ul>
     *
     * @param connection the {@link #connectionGeneration()} read before the stop called the MQTT client: only the
     *                   messages of that connection are released, and a reconnect since keeps the link up
     */
    public void stopFailed(Throwable error, long connection) {
        if (!enabled) {
            return;
        }
        int reasonCode = error instanceof MqttException mqttException ? mqttException.getReasonCode() : -1;
        if (reasonCode == MqttClientException.REASON_CODE_CLIENT_CLOSED) {
            closed();
        } else if (reasonCode == MqttClientException.REASON_CODE_CLIENT_ALREADY_DISCONNECTED) {
            connectionGone(connection);
        } else {
            failed(error);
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

        /**
         * Matches a topic name against this filter level by level, as the broker does: {@code +} matches exactly
         * one level, including an empty one ({@code sensors/+/room} matches {@code sensors//room}), {@code #} matches
         * the parent level and any number of levels below it, and a filter starting with a wildcard does not match
         * a topic starting with {@code $}. The MQTT client's own matcher does not match empty levels.
         */
        boolean matches(String topic) {
            if (topic == null) {
                return false;
            }
            String[] filterLevels = filter.split("/", -1);
            String[] topicLevels = topic.split("/", -1);
            if (topic.startsWith("$") && (filterLevels[0].equals("+") || filterLevels[0].equals("#"))) {
                return false;
            }
            for (int i = 0; i < filterLevels.length; i++) {
                String level = filterLevels[i];
                if (level.equals("#")) {
                    return i == filterLevels.length - 1;
                }
                if (i >= topicLevels.length) {
                    return false;
                }
                if (!level.equals("+") && !level.equals(topicLevels[i])) {
                    return false;
                }
            }
            return filterLevels.length == topicLevels.length;
        }

        @Override
        public int compareTo(Subscription other) {
            int byFilter = filter.compareTo(other.filter);
            return byFilter != 0 ? byFilter : group.compareTo(other.group);
        }
    }
}
