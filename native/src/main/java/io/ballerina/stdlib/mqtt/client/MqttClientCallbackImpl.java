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

import io.ballerina.runtime.api.values.BMap;
import io.ballerina.runtime.api.values.BString;
import io.ballerina.stdlib.mqtt.observability.MqttEventObserver;
import io.ballerina.stdlib.mqtt.observability.MqttTracingUtil;
import org.eclipse.paho.mqttv5.client.IMqttToken;
import org.eclipse.paho.mqttv5.client.MqttCallback;
import org.eclipse.paho.mqttv5.client.MqttDisconnectResponse;
import org.eclipse.paho.mqttv5.common.MqttException;
import org.eclipse.paho.mqttv5.common.MqttMessage;
import org.eclipse.paho.mqttv5.common.packet.MqttProperties;

import java.util.concurrent.LinkedBlockingQueue;

import static io.ballerina.stdlib.mqtt.utils.MqttUtils.getBMqttMessage;
import static io.ballerina.stdlib.mqtt.utils.MqttUtils.getMqttDeliveryToken;

/**
 * Class containing the callback of Mqtt client.
 */
public class MqttClientCallbackImpl implements MqttCallback {

    private final LinkedBlockingQueue blockingQueue;
    private final LinkedBlockingQueue deliveryTokenQueue;
    private final MqttEventObserver observer;

    public MqttClientCallbackImpl(LinkedBlockingQueue blockingQueue, LinkedBlockingQueue deliveryTokenQueue,
                                  MqttEventObserver observer) {
        this.blockingQueue = blockingQueue;
        this.deliveryTokenQueue = deliveryTokenQueue;
        this.observer = observer;
    }

    public void disconnected(MqttDisconnectResponse disconnectResponse) {
        observer.linkState(false);
    }

    @Override
    public void mqttErrorOccurred(MqttException exception) {
        observer.failed(exception);
    }

    @Override
    public void messageArrived(String topic, MqttMessage message) throws Exception {
        BMap<BString, Object> bMqttMessage = getBMqttMessage(message, topic);
        MqttTracingUtil.rememberMessage(bMqttMessage, message, topic);
        // Counted before it is queued, so a stream that takes it at once never finds the buffered count at zero
        observer.clientReceived(message, topic, bMqttMessage);
        observer.linkState(true);
        try {
            blockingQueue.put(bMqttMessage);
        } catch (InterruptedException e) {
            observer.unbuffered(bMqttMessage);
            throw e;
        }
    }

    @Override
    public void deliveryComplete(IMqttToken token) {
        BMap<BString, Object> bMqttToken = getMqttDeliveryToken(token);
        // The broker can refuse a QoS 1 or 2 publish with a reason code in its PUBACK or PUBREC, which the MQTT client
        // reports here without an error, with the message that was published
        try {
            observer.acknowledged(token.getMessage(), token.getReasonCodes());
        } catch (MqttException e) {
            // The token always carries its message; nothing to record without it
        }
        try {
            deliveryTokenQueue.put(bMqttToken);
        } catch (InterruptedException exception) {
            exception.printStackTrace();
        }
    }

    @Override
    public void connectComplete(boolean reconnect, String serverURI) {
        observer.linkState(true);
    }

    @Override
    public void authPacketArrived(int reasonCode, MqttProperties properties) {}
}
