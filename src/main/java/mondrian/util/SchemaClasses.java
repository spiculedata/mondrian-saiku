/*
* This software is subject to the terms of the Eclipse Public License v1.0
* Agreement, available at the following URL:
* http://www.eclipse.org/legal/epl-v10.html.
* You must accept the terms of that agreement to use this software.
*
* Copyright (c) 2027 Spicule LTD
* All Rights Reserved.
*/
package mondrian.util;

import mondrian.olap.MondrianProperties;
import mondrian.olap.Util;

import java.util.regex.Pattern;

/**
 * Loads the classes, and checks the scripts and addresses, that a schema or a
 * connect string names.
 *
 * <p>Whoever writes a schema is not necessarily allowed to run code in this
 * process. So a class is looked up without running its static initializer, is
 * refused unless it implements what the schema needs at that place, and only
 * then initialized.</p>
 */
public final class SchemaClasses {
    private static final Pattern SCHEME =
        Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]+:.*", Pattern.DOTALL);

    private SchemaClasses() {
    }

    /**
     * Returns the class called {@code className}, initialized.
     *
     * @param className Name from a schema or a connect string
     * @param expected The class must extend or implement one of these
     * @throws ClassNotFoundException if there is no such class
     * @throws RuntimeException if the class is not of an expected type, or is
     *   not allowed by {@link MondrianProperties#SchemaAllowedClasses}
     */
    public static Class<?> load(String className, Class<?>... expected)
        throws ClassNotFoundException
    {
        final Class<?> clazz =
            ClassResolver.INSTANCE.forName(className, false);
        if (!isOneOf(clazz, expected)) {
            throw new ClassCastException(
                "class " + className + " is not a "
                + expected[0].getName());
        }
        if (!isAllowed(
                className,
                MondrianProperties.instance().SchemaAllowedClasses.get()))
        {
            throw Util.newError(
                "Class '" + className + "' is not allowed; see property "
                + MondrianProperties.instance().SchemaAllowedClasses
                    .getPath());
        }
        return ClassResolver.INSTANCE.forName(className, true);
    }

    /** As {@link #load}, and calls the public constructor without arguments. */
    public static <T> T instantiate(String className, Class<T> expected) {
        try {
            return expected.cast(
                load(className, expected).getConstructor().newInstance());
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static boolean isOneOf(Class<?> clazz, Class<?>[] expected) {
        for (Class<?> c : expected) {
            if (c.isAssignableFrom(clazz)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns whether a comma-separated list of class names and packages
     * ({@code com.example.*}, which includes sub-packages) has the class. Our
     * own classes are always allowed, and an empty list allows every class.
     */
    static boolean isAllowed(String className, String list) {
        return list == null
            || list.trim().isEmpty()
            || className.startsWith("mondrian.")
            || matches(className, list);
    }

    /**
     * Returns whether a query may read the value of a connection property or a
     * Mondrian property.
     */
    public static boolean isReadable(String propertyName) {
        return !propertyName.equalsIgnoreCase("Jdbc")
            && matches(
                propertyName,
                MondrianProperties.instance().ReadableParameters.get());
    }

    private static boolean matches(String className, String list) {
        if (list == null) {
            return false;
        }
        for (String entry : list.split(",")) {
            entry = entry.trim();
            if (entry.equals(className)
                || entry.endsWith(".*")
                && className.startsWith(
                    entry.substring(0, entry.length() - 1)))
            {
                return true;
            }
        }
        return false;
    }

    /** Throws unless scripts in schemas are switched on. */
    public static void checkScriptAllowed() {
        if (!MondrianProperties.instance().SchemaAllowScripts.get()) {
            throw Util.newError(
                "Scripts are not allowed in a schema; see property "
                + MondrianProperties.instance().SchemaAllowScripts.getPath());
        }
    }

    /**
     * Throws unless every scheme in a virtual file name is allowed by
     * {@link MondrianProperties#SchemaAllowedSchemes}. A name such as
     * {@code zip:http://host/x.zip!/y} has two. A plain path has none.
     */
    public static void checkScheme(String url) {
        final String allowed =
            "," + MondrianProperties.instance().SchemaAllowedSchemes.get()
                .replaceAll("\\s", "").toLowerCase() + ",";
        String rest = url.trim();
        while (SCHEME.matcher(rest).matches()) {
            final int colon = rest.indexOf(':');
            final String scheme = rest.substring(0, colon).toLowerCase();
            if (!allowed.contains("," + scheme + ",")) {
                throw Util.newError(
                    "Cannot read '" + url + "': scheme '" + scheme
                    + "' is not allowed; see property "
                    + MondrianProperties.instance().SchemaAllowedSchemes
                        .getPath());
            }
            rest = rest.substring(colon + 1);
        }
    }

    /**
     * Throws unless a resource path is inside the directory of the catalog.
     *
     * @param path Path, with the directory in front if it was relative
     * @param catalogDirUrl Directory of the catalog, ending in '/'
     */
    public static void checkInsideCatalogDir(
        String path,
        String catalogDirUrl)
    {
        if (MondrianProperties.instance().SchemaAllowAnyTranslationPath.get()) {
            return;
        }
        final String rest =
            path.startsWith(catalogDirUrl)
                ? path.substring(catalogDirUrl.length())
                    .replace('\\', '/')
                    .replaceAll("(?i)%2e", ".")
                    .replaceAll("(?i)%2f|%5c", "/")
                : null;
        if (rest == null
            || rest.startsWith("/")
            || SCHEME.matcher(rest).matches()
            || ("/" + rest + "/").contains("/../"))
        {
            throw Util.newError(
                "Path '" + path + "' is outside the directory of the catalog;"
                + " see property "
                + MondrianProperties.instance().SchemaAllowAnyTranslationPath
                    .getPath());
        }
    }

    /** Throws if a JNDI name is an address rather than a local name. */
    public static void checkJndiName(String name) {
        if (SCHEME.matcher(name.trim()).matches()
            && !name.trim().startsWith("java:"))
        {
            throw Util.newError(
                "Data source name '" + name + "' must not be a URL");
        }
    }
}

// End SchemaClasses.java
