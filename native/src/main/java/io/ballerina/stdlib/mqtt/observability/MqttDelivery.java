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

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One message a listener delivered: where it came from, and whether its fate has been counted. Its fate is counted
 * exactly once, by whichever of the settlement, the listener's stop or the QoS 0 delivery gets there first.
 */
public final class MqttDelivery {

    private final String destination;
    private final String consumerGroup;
    private final AtomicBoolean finished = new AtomicBoolean(false);
    // Whether the message counts in the inflight gauge; false once the tracking limit is reached
    private volatile boolean tracked;
    // Whether the message arrived past the tracking limit; such messages are only counted, so a stop can release them
    private volatile boolean overflow;
    // The connection it arrived on, counted by how many times the link came up: a lost connection releases only the
    // messages that arrived on it, not those of a reconnect that followed
    private volatile long connection;

    MqttDelivery(String destination, String consumerGroup) {
        this.destination = destination;
        this.consumerGroup = consumerGroup;
    }

    String getDestination() {
        return destination;
    }

    String getConsumerGroup() {
        return consumerGroup;
    }

    boolean isTracked() {
        return tracked;
    }

    void setTracked(boolean tracked) {
        this.tracked = tracked;
    }

    boolean isOverflow() {
        return overflow;
    }

    void setOverflow(boolean overflow) {
        this.overflow = overflow;
    }

    long getConnection() {
        return connection;
    }

    void setConnection(long connection) {
        this.connection = connection;
    }

    /**
     * Marks the delivery finished and returns whether this call did it, so only the first caller counts it.
     */
    boolean finish() {
        return finished.compareAndSet(false, true);
    }

    boolean isFinished() {
        return finished.get();
    }
}
