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

import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Tests that each service call runs on a new thread that the dispatching thread waits for.
 */
public class ServiceDispatcherTest {

    @Test
    public void testCallRunsOnANewVirtualThread() {
        AtomicReference<Thread> callThread = new AtomicReference<>();
        ServiceDispatcher.CallOutcome outcome = ServiceDispatcher.callOnNewThread(() -> {
            callThread.set(Thread.currentThread());
            return "done";
        });
        Assert.assertEquals(outcome.result(), "done");
        Assert.assertNull(outcome.failure());
        Assert.assertNotSame(callThread.get(), Thread.currentThread());
        Assert.assertTrue(callThread.get().isVirtual());
        Assert.assertFalse(callThread.get().isAlive(), "the dispatching thread waits for the call");
    }

    @Test
    public void testEveryCallGetsItsOwnThread() {
        AtomicReference<Thread> first = new AtomicReference<>();
        AtomicReference<Thread> second = new AtomicReference<>();
        ServiceDispatcher.callOnNewThread(() -> {
            first.set(Thread.currentThread());
            return null;
        });
        ServiceDispatcher.callOnNewThread(() -> {
            second.set(Thread.currentThread());
            return null;
        });
        Assert.assertNotSame(first.get(), second.get());
    }

    @Test
    public void testWhatTheCallThrowsIsReturnedUnchanged() {
        IllegalStateException panic = new IllegalStateException("panic");
        ServiceDispatcher.CallOutcome outcome = ServiceDispatcher.callOnNewThread(() -> {
            throw panic;
        });
        Assert.assertNull(outcome.result());
        Assert.assertSame(outcome.failure(), panic);

        StackOverflowError error = new StackOverflowError();
        Assert.assertSame(ServiceDispatcher.callOnNewThread(() -> {
            throw error;
        }).failure(), error);
    }

    @Test
    public void testAnInterruptWaitsForTheCallAndIsKept() {
        Thread.currentThread().interrupt();
        ServiceDispatcher.CallOutcome outcome = ServiceDispatcher.callOnNewThread(() -> {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                return "interrupted";
            }
            return "finished";
        });
        Assert.assertEquals(outcome.result(), "finished");
        Assert.assertTrue(Thread.interrupted(), "the interrupt is kept for the dispatching thread");
    }
}
