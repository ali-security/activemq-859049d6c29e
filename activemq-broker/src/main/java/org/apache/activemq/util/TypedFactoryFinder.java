/**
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

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.stream.Collectors;

/**
 * A {@link FactoryFinder} that validates the requested key and the loaded class.
 *
 * The key may not contain path separators and may not resolve outside of the
 * configured directory, and the class named by the service file must be
 * assignable to the required type (and be one of the allowed implementations,
 * when configured) before it is instantiated.
 *
 * @param <T> the type of the objects created by this finder
 *
 * @see <a href="https://www.cve.org/CVERecord?id=CVE-2026-33227">CVE-2026-33227</a>
 */
public class TypedFactoryFinder<T> extends FactoryFinder {

    /**
     * An {@link ObjectFactory} that is able to validate the class it loads against
     * the required type and the allowed implementations before creating an instance.
     */
    public interface TypedObjectFactory extends ObjectFactory {

        /**
         * This method loads objects by searching for classes in the given path.
         * A requiredType and Set of allowed implementations are provided for
         * implementations to use for validation.
         *
         * @param path the full service path
         * @param requiredType the requiredType any objects must implement
         * @param allowedImpls The set of allowed impls, null if all impls of the requiredType are allowed
         * @return a newly created instance
         */
        <T> T create(String path, Class<T> requiredType, Set<Class<? extends T>> allowedImpls)
                throws IllegalAccessException, InstantiationException, IOException, ClassNotFoundException;
    }

    private static final ConcurrentMap<String, Class<?>> CLASS_MAP = new ConcurrentHashMap<String, Class<?>>();

    private final String path;
    private final Class<T> requiredType;
    private final Set<Class<? extends T>> allowedImpls;

    /**
     *
     * @param path The path to search for impls
     * @param requiredType Required interface type that any impl must implement
     * @param allowedImpls The list of allowed implementations. If null or asterisk
     * then all impls of the requiredType are allowed.
     */
    public TypedFactoryFinder(String path, Class<T> requiredType, String allowedImpls) {
        super(Objects.requireNonNull(path));
        this.path = path;
        this.requiredType = Objects.requireNonNull(requiredType);
        this.allowedImpls = loadAllowedImpls(requiredType, allowedImpls);
    }

    @SuppressWarnings("unchecked")
    private static <T> Set<Class<? extends T>> loadAllowedImpls(final Class<T> requiredType, String allowedImpls) {
        // If allowedImpls is either null or an asterisk (allow all wild card) then set to null so we don't filter
        // If allowedImpls is only an empty string we return an empty set meaning allow none
        // Otherwise split/trim all values
        if (allowedImpls == null || allowedImpls.equals("*")) {
            return null;
        }
        Set<Class<? extends T>> impls = Arrays.stream(allowedImpls.split("\\s*,\\s*"))
            .filter(s -> !s.isEmpty())
            .<Class<? extends T>>map(s -> {
                try {
                    final Class<?> clazz = loadClass(s);
                    if (!requiredType.isAssignableFrom(clazz)) {
                        throw new IllegalArgumentException(
                                "Class " + clazz + " is not assignable to " + requiredType);
                    }
                    return (Class<? extends T>) clazz;
                } catch (ClassNotFoundException | IOException e) {
                    throw new IllegalArgumentException(e);
                }
            }).collect(Collectors.toSet());
        return Collections.unmodifiableSet(impls);
    }

    /**
     * Creates a new instance of the given key
     *
     * @param key is the key to add to the path to find a text file containing
     *                the factory name
     * @return a newly created instance
     */
    @Override
    public T newInstance(String key) throws IllegalAccessException, InstantiationException, IOException, ClassNotFoundException {
        final String resolvedPath = resolvePath(key);
        final ObjectFactory objectFactory = getObjectFactory();

        if (objectFactory instanceof TypedObjectFactory) {
            return ((TypedObjectFactory) objectFactory).create(resolvedPath, requiredType, allowedImpls);
        }

        if (objectFactory.getClass() == StandaloneObjectFactory.class) {
            return createStandalone(resolvedPath);
        }

        // A custom ObjectFactory has no knowledge of the required type, so the
        // created object can only be validated after it was created.
        final Object instance = objectFactory.create(resolvedPath);
        if (instance != null) {
            validateClass(instance.getClass(), requiredType, allowedImpls);
        }
        return requiredType.cast(instance);
    }

    @SuppressWarnings("unchecked")
    private T createStandalone(String resolvedPath) throws IllegalAccessException, InstantiationException, IOException, ClassNotFoundException {
        Class<?> clazz = CLASS_MAP.get(resolvedPath);
        if (clazz == null) {
            clazz = loadClass(StandaloneObjectFactory.loadProperties(resolvedPath).getProperty("class"));
            // no reason to cache if invalid so validate before caching
            validateClass(clazz, requiredType, allowedImpls);
            CLASS_MAP.put(resolvedPath, clazz);
        } else {
            // Validate again (even for previously cached classes) in case
            // a path is re-used with a different requiredType.
            validateClass(clazz, requiredType, allowedImpls);
        }
        return (T) clazz.newInstance();
    }

    Set<Class<? extends T>> getAllowedImpls() {
        return allowedImpls;
    }

    Class<T> getRequiredType() {
        return requiredType;
    }

    String resolvePath(final String key) throws InstantiationException {
        return resolvePath(path, key);
    }

    /**
     * Resolves the given key against the given directory, making sure the key does not
     * contain path separators and does not escape the directory.
     *
     * @param path the directory the key is resolved against
     * @param key the key provided by the caller
     * @return the resolved path, always using forward slashes
     * @throws InstantiationException if the key is not valid
     */
    static String resolvePath(final String path, final String key) throws InstantiationException {
        // Validate the key has no path separators
        if (containsPathSeparators(key)) {
            throw new InstantiationException("Provided key may not contain path separators");
        }

        // Normalize the base path with the given key. This
        // will resolve/remove any relative ".." sections of the path.
        // Example: "/dir1/dir2/dir3/../file" becomes "/dir1/dir2/file"
        final Path resolvedPath;
        try {
            resolvedPath = Paths.get(path).resolve(key).normalize();
        } catch (InvalidPathException e) {
            throw new InstantiationException("Provided key is not a valid path: " + e.getMessage());
        }

        // Validate the resolved path is still within the original defined
        // root path and throw an error of it is not.
        if (!resolvedPath.startsWith(path)) {
            throw new InstantiationException("Provided key escapes the FactoryFinder configured directory");
        }

        // replace any backslashes with forward slashes (may happen in some Windows versions)
        return resolvedPath.toString().replace("\\", "/");
    }

    public static boolean containsPathSeparators(String str) {
        // Check for forward and backslash
        return str.contains("/") || str.contains("\\");
    }

    public static String buildAllowedImpls(Class<?>...classes) {
        return Arrays.stream(Objects.requireNonNull(classes, "List of allowed classes may not be null"))
                .map(Class::getName).collect(Collectors.joining(","));
    }

    public static <T> void validateClass(Class<?> clazz, Class<T> requiredType,
            Set<Class<? extends T>> allowedImpls) throws InstantiationException {
        // Validate the loaded class is an allowed impl
        if (allowedImpls != null && !allowedImpls.contains(clazz)) {
            throw new InstantiationException("Class " + clazz + " is not an allowed implementation "
                    + "of type " + requiredType);
        }
        // Validate the loaded class is a subclass of the right type
        // The allowedImpls may not be used so also check requiredType. Even if set
        // generics can be erased and this is an extra safety check
        if (!requiredType.isAssignableFrom(clazz)) {
            throw new InstantiationException("Class " + clazz + " is not assignable to " + requiredType);
        }
    }

    static Class<?> loadClass(String className) throws ClassNotFoundException, IOException {
        if (className == null) {
            throw new IOException("Expected property is missing: class");
        }
        Class<?> clazz = null;
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        if (loader != null) {
            try {
                clazz = loader.loadClass(className);
            } catch (ClassNotFoundException e) {
                // ignore
            }
        }
        if (clazz == null) {
            clazz = FactoryFinder.class.getClassLoader().loadClass(className);
        }

        return clazz;
    }
}
