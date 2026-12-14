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
package org.apache.activemq.util.osgi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.activemq.broker.BrokerFactory;
import org.apache.activemq.broker.BrokerFactoryHandler;
import org.apache.activemq.broker.DefaultBrokerFactory;
import org.apache.activemq.broker.PropertiesBrokerFactory;
import org.apache.activemq.transport.tcp.TcpTransportFactory;
import org.apache.activemq.util.FactoryFinder;
import org.apache.activemq.util.FactoryFinder.ObjectFactory;
import org.apache.activemq.util.FactoryFinderPathTraversalTest;
import org.apache.activemq.util.FactoryFinderPathTraversalTest.Gadget;
import org.apache.activemq.util.TypedFactoryFinder;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.osgi.framework.Bundle;
import org.osgi.framework.BundleContext;
import org.osgi.framework.wiring.BundleWiring;

/**
 * Tests the validation done by the OSGi {@link Activator} when it is used as the
 * {@link FactoryFinder} object factory.
 */
public class ActivatorTest {

    private static final String BROKER_PATH = "META-INF/services/org/apache/activemq/broker/";
    private static final String TRANSPORT_PATH = "META-INF/services/org/apache/activemq/transport/";

    private final AtomicInteger resourceLookups = new AtomicInteger();
    private ObjectFactory originalObjectFactory;
    private BundleContext bundleContext;
    private Activator activator;

    @Before
    public void setUp() throws Exception {
        Gadget.INSTANCES.set(0);
        originalObjectFactory = FactoryFinder.getObjectFactory();

        final ClassLoader loader = ActivatorTest.class.getClassLoader();
        final BundleWiring wiring = proxy(BundleWiring.class, new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) {
                if (method.getName().equals("getCapabilities")) {
                    return Collections.emptyList();
                }
                return objectMethod(proxy, method, args);
            }
        });
        final Bundle bundle = proxy(Bundle.class, new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) throws Exception {
                switch (method.getName()) {
                    case "getBundleId":
                        return 1L;
                    case "getState":
                        return Bundle.ACTIVE;
                    case "getResource":
                        resourceLookups.incrementAndGet();
                        return loader.getResource((String) args[0]);
                    case "loadClass":
                        return loader.loadClass((String) args[0]);
                    case "adapt":
                        return wiring;
                    default:
                        return objectMethod(proxy, method, args);
                }
            }
        });
        bundleContext = proxy(BundleContext.class, new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) {
                switch (method.getName()) {
                    case "getBundle":
                        return bundle;
                    case "getBundles":
                        return new Bundle[] {bundle};
                    default:
                        return objectMethod(proxy, method, args);
                }
            }
        });

        activator = new Activator();
        activator.start(bundleContext);
        assertSame(activator, FactoryFinder.getObjectFactory());
    }

    @After
    public void tearDown() throws Exception {
        try {
            activator.stop(bundleContext);
        } finally {
            FactoryFinder.setObjectFactory(originalObjectFactory);
        }
    }

    @Test
    public void testCreateRequiredType() throws Exception {
        assertTrue(activator.create(BROKER_PATH + "broker", BrokerFactoryHandler.class, null)
                instanceof DefaultBrokerFactory);
    }

    @Test
    public void testCreateWrongTypeIsNotInstantiated() throws Exception {
        try {
            activator.create(BROKER_PATH + "gadget-test", BrokerFactoryHandler.class, null);
            fail("should have failed instantiation");
        } catch (InstantiationException e) {
            FactoryFinderPathTraversalTest.assertRejected(e,
                    "is not assignable to interface " + BrokerFactoryHandler.class.getName());
        }
    }

    // Validate again (even for previously cached classes) in case
    // a path is re-used with a different requiredType
    @Test
    public void testCachedClassIsValidatedAgain() throws Exception {
        assertTrue(activator.create(BROKER_PATH + "gadget-test") instanceof Gadget);
        assertEquals(1, Gadget.INSTANCES.get());
        Gadget.INSTANCES.set(0);

        try {
            activator.create(BROKER_PATH + "gadget-test", BrokerFactoryHandler.class, null);
            fail("should have failed instantiation");
        } catch (InstantiationException e) {
            FactoryFinderPathTraversalTest.assertRejected(e,
                    "is not assignable to interface " + BrokerFactoryHandler.class.getName());
        }
    }

    @Test
    public void testCreateAllowedImpls() throws Exception {
        try {
            activator.create(BROKER_PATH + "broker", BrokerFactoryHandler.class,
                    Collections.<Class<? extends BrokerFactoryHandler>>singleton(PropertiesBrokerFactory.class));
            fail("should have failed instantiation");
        } catch (InstantiationException e) {
            assertTrue(e.getMessage().contains("is not an allowed implementation of type"));
        }
        assertTrue(activator.create(BROKER_PATH + "properties", BrokerFactoryHandler.class,
                Collections.<Class<? extends BrokerFactoryHandler>>singleton(PropertiesBrokerFactory.class))
                instanceof PropertiesBrokerFactory);
    }

    // Lookups done by the FactoryFinder of the client library only provide the path
    @Test
    public void testCreatePathTraversal() throws Exception {
        assertCreateRejected(BROKER_PATH + "../traversal-test/gadget",
                "Provided key escapes the FactoryFinder configured directory");
        assertCreateRejected(BROKER_PATH + "..\\traversal-test\\gadget",
                "Provided key may not contain path separators");
        assertCreateRejected(BROKER_PATH + "..",
                "Provided key escapes the FactoryFinder configured directory");

        // the lookups of the client library still work
        assertTrue(new FactoryFinder(TRANSPORT_PATH).newInstance("tcp") instanceof TcpTransportFactory);
        try {
            new FactoryFinder(BROKER_PATH).newInstance("../traversal-test/gadget");
            fail("should have failed instantiation");
        } catch (InstantiationException e) {
            FactoryFinderPathTraversalTest.assertRejected(e,
                    "Provided key escapes the FactoryFinder configured directory");
        }
    }

    // The broker lookups use the typed create method of the activator
    @Test
    public void testTypedFactoryFinder() throws Exception {
        TypedFactoryFinder<BrokerFactoryHandler> finder =
                new TypedFactoryFinder<>(BROKER_PATH, BrokerFactoryHandler.class, null);

        try {
            finder.newInstance("../traversal-test/gadget");
            fail("should have failed instantiation");
        } catch (InstantiationException e) {
            FactoryFinderPathTraversalTest.assertRejected(e, "Provided key may not contain path separators");
        }

        try {
            finder.newInstance("gadget-test");
            fail("should have failed instantiation");
        } catch (InstantiationException e) {
            FactoryFinderPathTraversalTest.assertRejected(e,
                    "is not assignable to interface " + BrokerFactoryHandler.class.getName());
        }

        try {
            BrokerFactory.createBrokerFactoryHandler("gadget-test");
            fail("should have failed instantiation");
        } catch (IOException e) {
            FactoryFinderPathTraversalTest.assertRejected(e,
                    "is not assignable to interface " + BrokerFactoryHandler.class.getName());
        }

        resourceLookups.set(0);
        assertTrue(BrokerFactory.createBrokerFactoryHandler("broker") instanceof DefaultBrokerFactory);
        assertTrue("broker lookup should use the OSGi bundle", resourceLookups.get() > 0);
    }

    private void assertCreateRejected(String path, String message) throws Exception {
        try {
            activator.create(path);
            fail("should have failed instantiation: " + path);
        } catch (InstantiationException e) {
            FactoryFinderPathTraversalTest.assertRejected(e, message);
        }
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(ActivatorTest.class.getClassLoader(), new Class<?>[] {type}, handler));
    }

    private static Object objectMethod(Object proxy, Method method, Object[] args) {
        switch (method.getName()) {
            case "hashCode":
                return System.identityHashCode(proxy);
            case "equals":
                return proxy == args[0];
            case "toString":
                return "ActivatorTest-" + method.getDeclaringClass().getSimpleName();
            default:
                return null;
        }
    }
}
