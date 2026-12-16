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

package io.ballerina.stdlib.mqtt.client;

import io.ballerina.runtime.api.Environment;
import io.ballerina.runtime.api.creators.TypeCreator;
import io.ballerina.runtime.api.creators.ValueCreator;
import io.ballerina.runtime.api.types.StreamType;
import io.ballerina.runtime.api.values.BArray;
import io.ballerina.runtime.api.values.BError;
import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BObject;
import io.ballerina.runtime.api.values.BStream;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.runtime.api.values.BTypedesc;
import io.ballerina.runtime.observability.ObserverContext;
import io.ballerina.stdlib.mqtt.observability.MqttEventObserver;
import io.ballerina.stdlib.mqtt.observability.MqttTracingUtil;
import io.ballerina.stdlib.mqtt.utils.MqttConstants;
import io.ballerina.stdlib.mqtt.utils.MqttUtils;
import org.eclipse.paho.mqttv5.client.IMqttToken;
import org.eclipse.paho.mqttv5.client.MqttClient;
import org.eclipse.paho.mqttv5.client.MqttConnectionOptions;
import org.eclipse.paho.mqttv5.client.persist.MemoryPersistence;
import org.eclipse.paho.mqttv5.common.MqttException;
import org.eclipse.paho.mqttv5.common.MqttMessage;
import org.eclipse.paho.mqttv5.common.MqttSubscription;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;

import static io.ballerina.stdlib.mqtt.utils.ModuleUtils.getModule;
import static io.ballerina.stdlib.mqtt.utils.MqttConstants.CLIENT_EXECUTOR_SERVICES;
import static io.ballerina.stdlib.mqtt.utils.MqttConstants.DELIVERY_TOKEN_QUEUE;
import static io.ballerina.stdlib.mqtt.utils.MqttConstants.DESTINATION_TOPIC;
import static io.ballerina.stdlib.mqtt.utils.MqttConstants.RESPONSE_EXECUTOR_SERVICE;
import static io.ballerina.stdlib.mqtt.utils.MqttConstants.RESPONSE_QUEUE;
import static io.ballerina.stdlib.mqtt.utils.MqttConstants.STREAM_ITERATOR;
import static io.ballerina.stdlib.mqtt.utils.MqttConstants.WILL_DETAILS;
import static io.ballerina.stdlib.mqtt.utils.MqttConstants.WILL_MESSAGE;
import static io.ballerina.stdlib.mqtt.utils.MqttUtils.generateMqttMessage;

/**
 * Class containing the external methods of the publisher.
 */
public final class ClientActions {

    private ClientActions() {}

    private static final ExecutorService publishExecutorService =
            Executors.newCachedThreadPool(new ClientThreadFactory());

    public static Object externInit(BObject clientObject, BString serverUri, BString clientId,
                                    BMap<BString, Object> clientConfiguration) {
        try {
            // Publishes as MqttClient does, but returns each publish's token, so its acknowledgement can be read
            MqttClient publisher = new TokenReturningMqttClient(serverUri.getValue(), clientId.getValue(),
                    new MemoryPersistence());
            MqttConnectionOptions options = MqttUtils.getMqttConnectOptions(clientConfiguration);
            setWillMessage(clientConfiguration, options);
            MqttEventObserver.attachToClient(clientObject, serverUri, clientConfiguration);
            MqttEventObserver observer = MqttEventObserver.of(clientObject);
            try {
                publisher.connect(options);
            } catch (MqttException e) {
                observer.failed(e);
                throw e;
            }
            observer.linkState(true);
            LinkedBlockingQueue blockingQueue = new LinkedBlockingQueue<>();
            LinkedBlockingQueue deliveryTokenQueue = new LinkedBlockingQueue<>();
            clientObject.addNativeData(RESPONSE_QUEUE, blockingQueue);
            clientObject.addNativeData(DELIVERY_TOKEN_QUEUE, deliveryTokenQueue);
            clientObject.addNativeData(MqttConstants.MQTT_CLIENT, publisher);
            clientObject.addNativeData(CLIENT_EXECUTOR_SERVICES, new ArrayList<ExecutorService>());
            publisher.setCallback(new MqttClientCallbackImpl(blockingQueue, deliveryTokenQueue, observer));
        } catch (BError e) {
            return e;
        } catch (Exception e) {
            return MqttUtils.createMqttError(e);
        }
        return null;
    }

    public static Object externSubscribe(Environment env, BObject clientObject, BArray subscriptions) {
        MqttClient publisher = (MqttClient) clientObject.getNativeData(MqttConstants.MQTT_CLIENT);
        MqttSubscription[] mqttSubscriptions = new MqttSubscription[subscriptions.size()];
        for (int i = 0; i < subscriptions.size(); i++) {
            BMap topicSubscription = (BMap) subscriptions.getValues()[i];
            mqttSubscriptions[i] = new MqttSubscription(topicSubscription.getStringValue(MqttConstants.TOPIC)
                    .getValue(), topicSubscription.getIntValue(MqttConstants.BQOS).intValue());
        }
        MqttEventObserver observer = MqttEventObserver.of(clientObject);
        // Recorded before subscribing, so the first messages are counted against their topic filter, then
        // reconciled with what the broker accepted
        Object added = observer.subscribed(subscriptions);
        MqttTracingUtil.startCall(env, observer, null);
        try {
            IMqttToken token = publisher.subscribe(mqttSubscriptions);
            observer.subscribeAcknowledged(subscriptions, token == null ? null : token.getReasonCodes(), added);
            observer.linkState(true);
        } catch (MqttException e) {
            observer.subscribeFailed(added);
            observer.failed(e);
            return MqttUtils.createMqttError(e);
        }
        return null;
    }

    public static Object externPublish(Environment env, BObject clientObject, BString topic, BMap message) {
        MqttClient publisher = (MqttClient) clientObject.getNativeData(MqttConstants.MQTT_CLIENT);
        MqttMessage mqttMessage = generateMqttMessage(message);
        MqttEventObserver observer = MqttEventObserver.of(clientObject);
        ObserverContext observerContext = MqttTracingUtil.startCall(env, observer, topic.getValue());
        MqttTracingUtil.tracePublish(observerContext, mqttMessage);
        return env.yieldAndRun(() -> {
            try {
                // A refusal in the broker's acknowledgement (a reason code of 0x80 or more) is a failed publish,
                // though the call itself succeeds. It is read from this publish's own token, not from the shared
                // token queue below, which publishes running at the same time share.
                boolean refused = false;
                if (publisher instanceof TokenReturningMqttClient tokenReturningClient) {
                    IMqttToken token = tokenReturningClient.publishAndReturnToken(topic.getValue(), mqttMessage);
                    refused = MqttEventObserver.isFailure(token.getReasonCodes());
                } else {
                    publisher.publish(topic.getValue(), mqttMessage);
                }
                LinkedBlockingQueue deliveryTokenQueue = (LinkedBlockingQueue) clientObject
                        .getNativeData(DELIVERY_TOKEN_QUEUE);
                Object deliveryToken = deliveryTokenQueue.take();
                observer.published(topic.getValue(), !refused, mqttMessage.getPayload().length);
                observer.linkState(true);
                return deliveryToken;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                observer.published(topic.getValue(), false, 0);
                return MqttUtils.createMqttError(e);
            } catch (MqttException e) {
                observer.published(topic.getValue(), false, 0);
                observer.failed(e);
                return MqttUtils.createMqttError(e);
            }
        });
    }

    public static Object externReceive(Environment env, BObject clientObject, BTypedesc bTypedesc) {
        LinkedBlockingQueue blockingQueue = (LinkedBlockingQueue) clientObject.getNativeData(RESPONSE_QUEUE);
        ExecutorService responseExecutorService = Executors.newCachedThreadPool(new ClientThreadFactory());
        BObject streamIterator = ValueCreator.createObjectValue(getModule(), STREAM_ITERATOR);
        MqttEventObserver observer = MqttEventObserver.of(clientObject);
        MqttTracingUtil.startCall(env, observer, null);
        observer.shareWith(streamIterator);
        streamIterator.addNativeData(RESPONSE_QUEUE, blockingQueue);
        streamIterator.addNativeData(RESPONSE_EXECUTOR_SERVICE, responseExecutorService);
        ((ArrayList<ExecutorService>) clientObject.getNativeData(CLIENT_EXECUTOR_SERVICES))
                .add(responseExecutorService);
        StreamType streamType = (StreamType) bTypedesc.getDescribingType();
        BStream bStream = ValueCreator.createStreamValue(TypeCreator.createStreamType(
                streamType.getConstrainedType(), streamType.getCompletionType()), streamIterator);
        return bStream;
    }

    public static Object externClose(Environment env, BObject clientObject) {
        MqttClient publisher = (MqttClient) clientObject.getNativeData(MqttConstants.MQTT_CLIENT);
        MqttEventObserver observer = MqttEventObserver.of(clientObject);
        MqttTracingUtil.startCall(env, observer, null);
        ((ArrayList<ExecutorService>) clientObject.getNativeData(CLIENT_EXECUTOR_SERVICES))
                .forEach(ExecutorService::shutdown);
        try {
            publisher.close();
        } catch (MqttException e) {
            // Close refuses a client that is still connected, which keeps working, so the observer keeps observing
            // it; it is retired only when the error says no connection is left
            observer.stopFailed(e);
            return MqttUtils.createMqttError(e);
        }
        observer.closed();
        return null;
    }

    public static Object externIsConnected(Environment env, BObject clientObject) {
        MqttClient publisher = (MqttClient) clientObject.getNativeData(MqttConstants.MQTT_CLIENT);
        MqttTracingUtil.startCall(env, MqttEventObserver.of(clientObject), null);
        return publisher.isConnected();
    }

    public static Object externDisconnect(Environment env, BObject clientObject) {
        MqttClient publisher = (MqttClient) clientObject.getNativeData(MqttConstants.MQTT_CLIENT);
        MqttEventObserver observer = MqttEventObserver.of(clientObject);
        MqttTracingUtil.startCall(env, observer, null);
        try {
            publisher.disconnect();
        } catch (MqttException e) {
            observer.failed(e);
            return MqttUtils.createMqttError(e);
        }
        observer.linkState(false);
        return null;
    }

    public static Object externReconnect(Environment env, BObject clientObject) {
        MqttClient publisher = (MqttClient) clientObject.getNativeData(MqttConstants.MQTT_CLIENT);
        MqttEventObserver observer = MqttEventObserver.of(clientObject);
        MqttTracingUtil.startCall(env, observer, null);
        try {
            publisher.reconnect();
        } catch (MqttException e) {
            observer.failed(e);
            return MqttUtils.createMqttError(e);
        }
        return null;
    }

    public static Object nextResult(Environment env, BObject streamIterator) {
        BlockingQueue<?> messageQueue = (BlockingQueue<?>) streamIterator.getNativeData(RESPONSE_QUEUE);
        MqttEventObserver observer = MqttEventObserver.of(streamIterator);
        // Read before the call yields, as the context belongs to the calling strand
        ObserverContext caller = MqttTracingUtil.currentContext(env);
        return env.yieldAndRun(() -> {
            try {
                BMap message = (BMap) messageQueue.take();
                observer.unbuffered(message);
                MqttTracingUtil.traceClientReceive(caller, observer, message, topicOf(message));
                return message;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return MqttUtils.createMqttError(e);
            }
        });
    }

    public static void closeStream(BObject streamIterator) {
        BlockingQueue<?> messageQueue = (BlockingQueue<?>) streamIterator.getNativeData(RESPONSE_QUEUE);
        ExecutorService executor = (ExecutorService) streamIterator.getNativeData(RESPONSE_EXECUTOR_SERVICE);
        List<Object> discarded = new ArrayList<>();
        messageQueue.drainTo(discarded);
        MqttEventObserver observer = MqttEventObserver.of(streamIterator);
        discarded.forEach(observer::unbuffered);
        executor.shutdown();
        streamIterator.addNativeData(RESPONSE_QUEUE, null);
    }

    private static String topicOf(Object message) {
        if (message instanceof BMap<?, ?> record) {
            Object topic = record.get(MqttConstants.TOPIC);
            return topic == null ? null : topic.toString();
        }
        return null;
    }

    private static void setWillMessage(BMap<BString, Object> clientConfiguration, MqttConnectionOptions options) {
        if (clientConfiguration.containsKey(WILL_DETAILS)) {
            BMap willDetails = (BMap) clientConfiguration.get(WILL_DETAILS);
            String destinationTopic = willDetails.getStringValue(DESTINATION_TOPIC).getValue();
            MqttMessage willMessage = generateMqttMessage(willDetails.getMapValue(WILL_MESSAGE));
            options.setWill(destinationTopic, willMessage);
        }
    }
}
