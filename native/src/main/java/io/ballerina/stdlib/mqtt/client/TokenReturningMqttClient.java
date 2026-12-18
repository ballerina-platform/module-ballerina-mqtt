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

package io.ballerina.stdlib.mqtt.client;

import org.eclipse.paho.mqttv5.client.IMqttToken;
import org.eclipse.paho.mqttv5.client.MqttClient;
import org.eclipse.paho.mqttv5.client.MqttClientPersistence;
import org.eclipse.paho.mqttv5.common.MqttException;
import org.eclipse.paho.mqttv5.common.MqttMessage;

/**
 * An MQTT client whose publish returns the token of that publish. {@link MqttClient#publish(String, MqttMessage)}
 * waits for the token and discards it, so the reason codes of the broker's acknowledgement (a refusal comes as a
 * reason code of 0x80 or more, without an error) cannot be read for that publish. The publish itself is unchanged.
 */
public class TokenReturningMqttClient extends MqttClient {

    public TokenReturningMqttClient(String serverUri, String clientId, MqttClientPersistence persistence)
            throws MqttException {
        super(serverUri, clientId, persistence);
    }

    /**
     * Publishes as {@link MqttClient#publish(String, MqttMessage)} does, and returns the completed token.
     */
    public IMqttToken publishAndReturnToken(String topic, MqttMessage message) throws MqttException {
        IMqttToken token = aClient.publish(topic, message, null, null);
        token.waitForCompletion(getTimeToWait());
        return token;
    }
}
