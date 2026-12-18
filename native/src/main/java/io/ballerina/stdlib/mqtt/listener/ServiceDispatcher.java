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

package io.ballerina.stdlib.mqtt.listener;

import io.ballerina.runtime.api.Runtime;
import io.ballerina.runtime.api.concurrent.StrandMetadata;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.observability.ObservabilityConstants;
import io.ballerina.runtime.observability.ObserverContext;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Calls the service methods of a listener, each from a new virtual thread that the dispatching thread waits for.
 * When a service method is called again from the same native thread, the runtime reuses that thread's strand and
 * ignores the observer context in the strand properties, so only the first handler span would continue its
 * publisher's trace. Waiting for the call keeps the order in which the MQTT client delivers messages and its
 * back-pressure.
 */
final class ServiceDispatcher {

    private ServiceDispatcher() {
    }

    /**
     * Calls a service method with the observer context the runtime starts its span and metrics from.
     *
     * @param observerContext the handler's observer context, or {@code null} when it is not observed
     */
    static CallOutcome callMethod(Runtime runtime, BObject service, String method, ObserverContext observerContext,
                                  Object... args) {
        Map<String, Object> properties = new HashMap<>();
        if (observerContext != null) {
            properties.put(ObservabilityConstants.KEY_OBSERVER_CONTEXT, observerContext);
        }
        // Not concurrent safe, as the listener called the service before: calls run one at a time
        StrandMetadata metadata = new StrandMetadata(false, properties);
        return callOnNewThread(() -> runtime.callMethod(service, method, metadata, args));
    }

    /**
     * Runs a call on a new virtual thread and waits for it, keeping its result or what it threw.
     */
    static CallOutcome callOnNewThread(Supplier<Object> call) {
        AtomicReference<CallOutcome> outcome = new AtomicReference<>();
        Thread thread = Thread.ofVirtual().name("mqtt-listener-call").start(() -> {
            try {
                outcome.set(new CallOutcome(call.get(), null));
            } catch (Throwable t) {
                outcome.set(new CallOutcome(null, t));
            }
        });
        boolean interrupted = false;
        while (true) {
            try {
                thread.join();
                break;
            } catch (InterruptedException e) {
                // The call is still running and owns the message; wait for it, as the dispatching thread did
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        return outcome.get();
    }

    /**
     * What a service call returned, or what it threw.
     *
     * @param result  the value the service method returned
     * @param failure what the call threw, such as a panic of the service, or {@code null}
     */
    record CallOutcome(Object result, Throwable failure) {
    }
}
