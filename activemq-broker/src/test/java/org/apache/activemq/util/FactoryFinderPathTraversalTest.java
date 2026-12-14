/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.activemq.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.net.URI;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ServerSocketFactory;

import org.apache.activemq.broker.BrokerFactory;
import org.apache.activemq.broker.BrokerFactoryHandler;
import org.apache.activemq.broker.DefaultBrokerFactory;
import org.apache.activemq.broker.region.group.CachedMessageGroupMapFactory;
import org.apache.activemq.broker.region.group.GroupFactoryFinder;
import org.apache.activemq.broker.region.group.MessageGroupMapFactory;
import org.apache.activemq.broker.region.group.SimpleMessageGroupMapFactory;
import org.apache.activemq.openwire.OpenWireFormatFactory;
import org.apache.activemq.transport.LogWriter;
import org.apache.activemq.transport.TransportFactory;
import org.apache.activemq.transport.auto.AutoTcpTransportFactory;
import org.apache.activemq.transport.auto.AutoTcpTransportServer;
import org.apache.activemq.transport.logwriters.DefaultLogWriter;
import org.apache.activemq.transport.tcp.TcpTransportFactory;
import org.apache.activemq.wireformat.WireFormatFactory;
import org.junit.Before;
import org.junit.Test;

/**
 * Verifies that the FactoryFinder lookups of the broker can not be used to load
 * a service file outside of their configured directory, and never instantiate
 * a class that is not of the required type.
 */
public class FactoryFinderPathTraversalTest {

    // resolves to META-INF/services/org/apache/activemq/traversal-test/gadget from any
    // of the broker, groups, transport and wireformat service directories
    private static final String TRAVERSAL_KEY = "../traversal-test/gadget";
    private static final String BACKSLASH_TRAVERSAL_KEY = "..\\traversal-test\\gadget";
    // a service file inside of the service directories naming a class of the wrong type
    private static final String WRONG_TYPE_KEY = "gadget-test";

    private static final String SEPARATORS_MESSAGE = "Provided key may not contain path separators";
    private static final String ESCAPES_MESSAGE = "Provided key escapes the FactoryFinder configured directory";

    @Before
    public void setUp() {
        Gadget.INSTANCES.set(0);
    }

    @Test
    public void testBrokerFactoryPathTraversal() throws Exception {
        assertBrokerFactoryRejected(TRAVERSAL_KEY, SEPARATORS_MESSAGE);
        assertBrokerFactoryRejected(BACKSLASH_TRAVERSAL_KEY, SEPARATORS_MESSAGE);
        assertBrokerFactoryRejected("..", ESCAPES_MESSAGE);
    }

    @Test
    public void testBrokerFactoryRequiredType() throws Exception {
        assertBrokerFactoryRejected(WRONG_TYPE_KEY,
                "is not assignable to interface " + BrokerFactoryHandler.class.getName());
        assertTrue(BrokerFactory.createBrokerFactoryHandler("broker") instanceof DefaultBrokerFactory);
    }

    @Test
    public void testGroupFactoryFinderPathTraversal() throws Exception {
        assertGroupFactoryRejected(TRAVERSAL_KEY, SEPARATORS_MESSAGE);
        assertGroupFactoryRejected(BACKSLASH_TRAVERSAL_KEY, SEPARATORS_MESSAGE);
        assertGroupFactoryRejected("..", ESCAPES_MESSAGE);
    }

    @Test
    public void testGroupFactoryFinderRequiredType() throws Exception {
        assertGroupFactoryRejected(WRONG_TYPE_KEY,
                "is not assignable to interface " + MessageGroupMapFactory.class.getName());
        assertTrue(GroupFactoryFinder.createMessageGroupMapFactory("simple") instanceof SimpleMessageGroupMapFactory);
        assertTrue(GroupFactoryFinder.createMessageGroupMapFactory("cached?cacheSize=10")
                instanceof CachedMessageGroupMapFactory);
    }

    @Test
    public void testAutoTransportWireFormatPathTraversal() throws Exception {
        AutoTcpTransportServer server = createAutoServer();
        assertWireFormatRejected(server, TRAVERSAL_KEY, SEPARATORS_MESSAGE);
        assertWireFormatRejected(server, BACKSLASH_TRAVERSAL_KEY, SEPARATORS_MESSAGE);
        assertWireFormatRejected(server, "..", ESCAPES_MESSAGE);
        assertWireFormatRejected(server, WRONG_TYPE_KEY,
                "is not assignable to interface " + WireFormatFactory.class.getName());
        assertTrue(server.findWireFormatFactory("default", null) instanceof OpenWireFormatFactory);
    }

    @Test
    public void testAutoTransportTransportFactoryPathTraversal() throws Exception {
        AutoTcpTransportServer server = createAutoServer();
        assertTransportFactoryRejected(server, TRAVERSAL_KEY, SEPARATORS_MESSAGE);
        assertTransportFactoryRejected(server, BACKSLASH_TRAVERSAL_KEY, SEPARATORS_MESSAGE);
        assertTransportFactoryRejected(server, "..", ESCAPES_MESSAGE);
        assertTransportFactoryRejected(server, WRONG_TYPE_KEY,
                "is not assignable to class " + TransportFactory.class.getName());
        assertTrue(server.findTransportFactory("", null) instanceof TcpTransportFactory);
    }

    @Test
    public void testLogWriterFinderPathTraversal() throws Exception {
        LogWriterFinder finder = new LogWriterFinder("META-INF/services/org/apache/activemq/transport/logwriters/");
        assertLogWriterRejected(finder, "../" + TRAVERSAL_KEY, SEPARATORS_MESSAGE);
        assertLogWriterRejected(finder, "..\\" + BACKSLASH_TRAVERSAL_KEY, SEPARATORS_MESSAGE);
        assertLogWriterRejected(finder, "..", ESCAPES_MESSAGE);
        assertTrue(finder.newInstance("default") instanceof DefaultLogWriter);
    }

    @Test
    public void testLogWriterFinderRequiredType() throws Exception {
        LogWriterFinder finder = new LogWriterFinder("META-INF/services/org/apache/activemq/broker/");
        assertLogWriterRejected(finder, WRONG_TYPE_KEY, "is not assignable to interface " + LogWriter.class.getName());
    }

    private static AutoTcpTransportServer createAutoServer() throws Exception {
        // the server is never bound, only its factory lookups are used
        return new AutoTcpTransportServer(new AutoTcpTransportFactory(), new URI("auto://localhost:0"),
                ServerSocketFactory.getDefault(), null, null);
    }

    private static void assertBrokerFactoryRejected(String key, String message) {
        try {
            BrokerFactory.createBrokerFactoryHandler(key);
            fail("Should not have loaded: " + key);
        } catch (IOException e) {
            assertRejected(e, message);
        }
    }

    private static void assertGroupFactoryRejected(String key, String message) {
        try {
            GroupFactoryFinder.createMessageGroupMapFactory(key);
            fail("Should not have loaded: " + key);
        } catch (IOException e) {
            assertRejected(e, message);
        }
    }

    private static void assertWireFormatRejected(AutoTcpTransportServer server, String key, String message) {
        try {
            server.findWireFormatFactory(key, null);
            fail("Should not have loaded: " + key);
        } catch (IOException e) {
            assertRejected(e, message);
        }
    }

    private static void assertTransportFactoryRejected(AutoTcpTransportServer server, String key, String message) {
        try {
            server.findTransportFactory(key, null);
            fail("Should not have loaded: " + key);
        } catch (IOException e) {
            assertRejected(e, message);
        }
    }

    private static void assertLogWriterRejected(LogWriterFinder finder, String key, String message) throws Exception {
        try {
            finder.newInstance(key);
            fail("Should not have loaded: " + key);
        } catch (InstantiationException e) {
            assertRejected(e, message);
        }
    }

    /**
     * Asserts the lookup failed because of the key/class validation, and that the
     * class named by the service file was never instantiated.
     */
    public static void assertRejected(Throwable error, String message) {
        Throwable cause = error;
        while (cause != null && !(cause instanceof InstantiationException)) {
            cause = cause.getCause();
        }
        if (cause == null) {
            throw new AssertionError("Expected an InstantiationException but got: " + error, error);
        }
        assertTrue("Unexpected message: " + cause.getMessage(), cause.getMessage().contains(message));
        assertEquals("The class must not be instantiated", 0, Gadget.INSTANCES.get());
    }

    // A class that does not implement any of the factory types and records its creation
    public static class Gadget {
        public static final AtomicInteger INSTANCES = new AtomicInteger();

        public Gadget() {
            INSTANCES.incrementAndGet();
        }
    }
}
