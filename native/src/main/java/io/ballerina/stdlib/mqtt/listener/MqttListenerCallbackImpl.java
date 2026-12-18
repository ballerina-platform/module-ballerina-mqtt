/*
 * Copyright (c) 2023, WSO2 LLC. (https://www.wso2.com) All Rights Reserved.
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

import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.Runtime;
import io.ballerina.runtime.api.creators.ValueCreator;
import io.ballerina.runtime.api.types.RemoteMethodType;
import io.ballerina.runtime.api.types.ServiceType;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.stdlib.mqtt.observability.MqttDelivery;
import io.ballerina.stdlib.mqtt.observability.MqttEventObserver;
import io.ballerina.stdlib.mqtt.observability.MqttObservabilityConstants;
import io.ballerina.stdlib.mqtt.observability.MqttTracingUtil;
import io.ballerina.stdlib.mqtt.utils.MqttConstants;
import io.ballerina.stdlib.mqtt.utils.MqttUtils;
import org.eclipse.paho.mqttv5.client.IMqttToken;
import org.eclipse.paho.mqttv5.client.MqttCallback;
import org.eclipse.paho.mqttv5.client.MqttClient;
import org.eclipse.paho.mqttv5.client.MqttDisconnectResponse;
import org.eclipse.paho.mqttv5.common.MqttException;
import org.eclipse.paho.mqttv5.common.MqttMessage;
import org.eclipse.paho.mqttv5.common.packet.MqttProperties;

import java.util.Objects;
import java.util.Optional;

import static io.ballerina.stdlib.mqtt.utils.ModuleUtils.getModule;
import static io.ballerina.stdlib.mqtt.utils.MqttConstants.MESSAGE_ID;
import static io.ballerina.stdlib.mqtt.utils.MqttUtils.getBMqttMessage;
import static io.ballerina.stdlib.mqtt.utils.MqttUtils.getMqttDeliveryToken;

/**
 * Class containing the callback of Mqtt subscriber.
 */
public class MqttListenerCallbackImpl implements MqttCallback {

    private final Runtime runtime;
    private final BObject service;
    private final MqttClient subscriber;
    private final MqttEventObserver observer;
    private final boolean manualAcks;

    public MqttListenerCallbackImpl(Environment environment, BObject service, MqttClient subscriber,
                                    MqttEventObserver observer, boolean manualAcks) {
        this.runtime = environment.getRuntime();
        this.service = service;
        this.subscriber = subscriber;
        this.observer = observer;
        this.manualAcks = manualAcks;
    }

    @Override
    public void disconnected(MqttDisconnectResponse disconnectResponse) {
        // Messages handed out on this connection and not acknowledged go back to the broker
        observer.connectionLost();
        BError mqttError = MqttUtils.createMqttError(disconnectResponse.getException());
        invokeOnError(mqttError);
    }

    @Override
    public void mqttErrorOccurred(MqttException exception) {
        observer.failed(exception);
        BError mqttError = MqttUtils.createMqttError(exception);
        invokeOnError(mqttError);
    }

    @Override
    public void messageArrived(String topic, MqttMessage message) {
        invokeOnMessage(message, topic);
    }

    @Override
    public void connectComplete(boolean reconnect, String serverURI) {
        observer.linkState(true);
    }

    @Override
    public void authPacketArrived(int reasonCode, MqttProperties properties) {}

    @Override
    public void deliveryComplete(IMqttToken token) {
        invokeOnComplete(token);
    }

    private void invokeOnMessage(MqttMessage message, String topic) {
        boolean handled = isMethodImplemented(MqttConstants.ONMESSAGE);
        MqttDelivery delivery = observer.received(message, topic, handled);
        observer.linkState(true);
        BMap<BString, Object> bMqttMessage = getBMqttMessage(message, topic);
        boolean callerExists = isCallerAvailable();
        if (!handled) {
            // Never handed to the application: counted skipped and taken out of the in-flight count
            observer.skipped(delivery, MqttObservabilityConstants.REASON_NO_HANDLER_MATCHED);
            invokeOnError(MqttUtils.createMqttError(new NoSuchMethodException("method onMessage not found")));
            return;
        }
        ObserverContext handlerContext = MqttTracingUtil.createHandlerContext(observer, message, topic,
                MqttObservabilityConstants.HANDLER_ON_MESSAGE);
        ServiceDispatcher.CallOutcome outcome;
        if (callerExists) {
            BObject callerObject = ValueCreator.createObjectValue(getModule(), MqttConstants.CALLER);
            callerObject.addNativeData(MqttConstants.SUBSCRIBER, subscriber);
            callerObject.addNativeData(MESSAGE_ID, message.getId());
            callerObject.addNativeData(MqttConstants.QOS, message.getQos());
            if (Objects.nonNull(message.getProperties().getResponseTopic())) {
                callerObject.addNativeData(MqttConstants.RESPONSE_TOPIC.getValue(),
                        message.getProperties().getResponseTopic());
            }
            if (Objects.nonNull(message.getProperties().getCorrelationData())) {
                callerObject.addNativeData(MqttConstants.CORRELATION_DATA,
                        message.getProperties().getCorrelationData());
            }
            observer.shareWith(callerObject);
            MqttTracingUtil.rememberDelivery(callerObject, delivery, handlerContext, message);
            outcome = ServiceDispatcher.callMethod(runtime, service, MqttConstants.ONMESSAGE, handlerContext,
                    bMqttMessage, callerObject);
        } else {
            outcome = ServiceDispatcher.callMethod(runtime, service, MqttConstants.ONMESSAGE, handlerContext,
                    bMqttMessage);
        }
        handleOutcome(outcome);
        // Without manual acknowledgements, the MQTT client acknowledges the message when this callback returns
        // normally, even after the handler returned an error or panicked. Counted after handleOutcome, which throws
        // only what makes the callback fail, in which case there is no acknowledgement and the message stays in
        // flight until the listener stops.
        if (!manualAcks) {
            observer.autoSettled(delivery, MqttObservabilityConstants.NONE);
        }
    }

    private void invokeOnError(BError bError) {
        if (!isMethodImplemented(MqttConstants.ONERROR)) {
            bError.printStackTrace();
            return;
        }
        ObserverContext handlerContext = MqttTracingUtil.createHandlerContext(observer, null, null,
                MqttObservabilityConstants.HANDLER_ON_ERROR);
        ServiceDispatcher.CallOutcome outcome = ServiceDispatcher.callMethod(runtime, service,
                MqttConstants.ONERROR, handlerContext, bError);
        if (outcome.failure() instanceof BError) {
            bError.printStackTrace();
            return;
        }
        handleOutcome(outcome);
    }

    private void invokeOnComplete(IMqttToken token) {
        if (!isMethodImplemented(MqttConstants.ONCOMPLETE)) {
            return;
        }
        BMap<BString, Object> bMqttToken;
        bMqttToken = getMqttDeliveryToken(token);
        String topic = token.getTopics() == null || token.getTopics().length == 0 ? null : token.getTopics()[0];
        ObserverContext handlerContext = MqttTracingUtil.createHandlerContext(observer, null, topic,
                MqttObservabilityConstants.HANDLER_ON_COMPLETE);
        handleOutcome(ServiceDispatcher.callMethod(runtime, service, MqttConstants.ONCOMPLETE, handlerContext,
                bMqttToken));
    }

    // A returned error or a panic is printed, as before; an unchecked exception or an error the call threw is thrown
    // again, as it was when the service was called on this thread
    private static void handleOutcome(ServiceDispatcher.CallOutcome outcome) {
        if (outcome.result() instanceof BError error) {
            error.printStackTrace();
        }
        Throwable thrown = outcome.failure();
        if (thrown instanceof BError bError) {
            bError.printStackTrace();
        } else if (thrown instanceof RuntimeException runtimeException) {
            throw runtimeException;
        } else if (thrown instanceof Error error) {
            throw error;
        } else if (thrown != null) {
            thrown.printStackTrace();
        }
    }

    private boolean isMethodImplemented(String methodName) {
        Optional<RemoteMethodType> methodType = getRemoteMethodType(methodName);
        return methodType.isPresent();
    }

    private boolean isCallerAvailable() {
        Optional<RemoteMethodType> onMessageMethodType = getRemoteMethodType(MqttConstants.ONMESSAGE);
        return onMessageMethodType.isPresent() && onMessageMethodType.get().getType().getParameters().length == 2;
    }

    private Optional<RemoteMethodType> getRemoteMethodType(String methodName) {
        RemoteMethodType[] methodTypes = ((ServiceType) service.getOriginalType()).getRemoteMethods();
        for (RemoteMethodType methodType: methodTypes) {
            if (methodType.getName().equals(methodName)) {
                return Optional.of(methodType);
            }
        }
        return Optional.empty();
    }
}
