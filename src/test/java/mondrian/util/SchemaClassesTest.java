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

import mondrian.olap.Util;
import mondrian.rolap.RolapUtil;
import mondrian.spi.impl.ApacheVfs2VirtualFileHandler;
import mondrian.spi.impl.JavaNetVirtualFileHandler;
import mondrian.spi.impl.JndiDataSourceResolver;
import mondrian.test.FoodMartTestCase;
import mondrian.test.TestContext;

import java.io.File;

/**
 * What a schema or a connect string may name (mondrian-saiku#154). Each marker
 * class writes down that its static initializer, or its constructor, has run.
 */
public class SchemaClassesTest extends FoodMartTestCase {
    private static final String RAN = "mondrian.test.ran.";

    public static class ForUdf {
        static {
            System.setProperty(RAN + "udf", "yes");
        }
        public ForUdf(String name) {
        }
        public ForUdf() {
        }
    }

    public static class ForRole {
        static {
            System.setProperty(RAN + "role", "yes");
        }
    }

    public static class ForFormatter {
        static {
            System.setProperty(RAN + "formatter", "yes");
        }
    }

    public static class ForReader {
        static {
            System.setProperty(RAN + "reader", "yes");
        }
        public ForReader(
            mondrian.rolap.RolapHierarchy h, java.util.Properties p)
        {
        }
    }

    public static class ForDriver {
        static {
            System.setProperty(RAN + "driver", "yes");
        }
    }

    public static class ForProcessor {
        static {
            System.setProperty(RAN + "processor", "yes");
        }
    }

    public static class ForDialect {
        static {
            System.setProperty(RAN + "dialect", "yes");
        }
    }

    private static void assertDidNotRun(String what) {
        assertNull(
            "code of the " + what + " class ran",
            System.getProperty(RAN + what));
    }

    private static String messages(Throwable e) {
        final StringBuilder buf = new StringBuilder();
        for (; e != null; e = e.getCause()) {
            buf.append(e).append('\n');
        }
        return buf.toString();
    }

    private static void assertFails(TestContext context, String message) {
        try {
            context.executeQuery("select from [Sales]");
        } catch (Throwable e) {
            final String all = messages(e);
            assertTrue(all, all.contains(message));
            return;
        }
        fail("expected: " + message);
    }

    public void testUdfOfAnotherType() {
        assertFails(
            getTestContext().create(
                null, null, null, null,
                "<UserDefinedFunction name='F' className='"
                + ForUdf.class.getName() + "'/>\n",
                null),
            "does not implement the required interface");
        assertDidNotRun("udf");
    }

    public void testRoleOfAnotherType() {
        assertFails(
            getTestContext().create(
                null, null, null, null, null,
                "<Role name='R' className='" + ForRole.class.getName()
                + "'/>\n").withRole("R"),
            ForRole.class.getName());
        assertDidNotRun("role");
    }

    public void testFormatterOfAnotherType() {
        final TestContext context = getTestContext().createSubstitutingCube(
            "Sales",
            null,
            "<CalculatedMember name='X' dimension='Measures' formula='1'>"
            + "<CellFormatter className='" + ForFormatter.class.getName()
            + "'/></CalculatedMember>");
        try {
            context.executeQuery("select [Measures].[X] on 0 from [Sales]");
            fail("expected an error");
        } catch (Throwable e) {
            assertTrue(
                messages(e), messages(e).contains("Failed to load formatter"));
        }
        assertDidNotRun("formatter");
    }

    public void testDriverOfAnotherType() {
        RolapUtil.loadDrivers(ForDriver.class.getName());
        assertDidNotRun("driver");
    }

    public void testProcessorOfAnotherType() {
        final Util.PropertyList list =
            getTestContext().getConnectionProperties().clone();
        list.put("DynamicSchemaProcessor", ForProcessor.class.getName());
        list.remove("CatalogContent");
        if (list.get("Catalog") == null) {
            list.put("Catalog", "file:does-not-matter.xml");
        }
        try {
            mondrian.olap.DriverManager.getConnection(list, null);
            fail("expected an error");
        } catch (Throwable e) {
            assertTrue(
                messages(e), messages(e).contains("DynamicSchemaProcessor"));
        }
        assertDidNotRun("processor");
    }

    public void testReaderAndDialectOfAnotherType() throws Exception {
        final Class<?>[][] cases = {
            {ForReader.class, mondrian.rolap.MemberReader.class},
            {ForDialect.class, mondrian.spi.Dialect.class}};
        for (Class<?>[] c : cases) {
            try {
                SchemaClasses.load(c[0].getName(), c[1]);
                fail("expected an error");
            } catch (ClassCastException e) {
                assertTrue(e.toString(), e.toString().contains("is not a"));
            }
        }
        assertDidNotRun("reader");
        assertDidNotRun("dialect");
    }

    public void testScriptsAreOffByDefault() {
        assertFails(
            getTestContext().create(
                null, null, null, null,
                "<UserDefinedFunction name='F'><Script language='JavaScript'>"
                + "return 1;</Script></UserDefinedFunction>\n",
                null),
            "Scripts are not allowed");
    }

    public void testAllowedClasses() {
        final String name = "com.example.fmt.Money";
        assertTrue(SchemaClasses.isAllowed(name, ""));
        assertTrue(SchemaClasses.isAllowed(name, "a.B, com.example.*"));
        assertTrue(SchemaClasses.isAllowed(name, name));
        assertFalse(SchemaClasses.isAllowed(name, "com.example"));
        assertFalse(SchemaClasses.isAllowed(name, "com.ex.*"));
        assertFalse(SchemaClasses.isAllowed("com.examples.X", "com.example.*"));
        assertTrue(SchemaClasses.isAllowed("mondrian.udf.InUdf", "a.B"));

        propSaver.set(propSaver.props.SchemaAllowedClasses, "a.B");
        try {
            SchemaClasses.load("java.util.ArrayList", java.util.List.class);
            fail("expected an error");
        } catch (Exception e) {
            assertTrue(e.toString(), e.toString().contains("is not allowed"));
        }
    }

    public void testVirtualFilesFromOtherSchemesAreRefused() throws Exception {
        for (String url : new String[] {
            "http://127.0.0.1:9/x", "http4://127.0.0.1:9/x", "HTTP://h/x",
            "ftp://h/x", "sftp://h/x", "zip:http://h/x.zip!/y",
            "jar:file:/x.jar!/y", "tmp://x", " https://h/x"})
        {
            try {
                new ApacheVfs2VirtualFileHandler().readVirtualFile(url);
                fail(url);
            } catch (Exception e) {
                assertTrue(e.toString(), e.toString().contains("not allowed"));
            }
            try {
                new JavaNetVirtualFileHandler().readVirtualFile(url);
                fail(url);
            } catch (Exception e) {
                assertTrue(e.toString(), e.toString().contains("not allowed"));
            }
        }
        final File pom = new File("pom.xml");
        new ApacheVfs2VirtualFileHandler().readVirtualFile("pom.xml").close();
        new ApacheVfs2VirtualFileHandler()
            .readVirtualFile(pom.toURI().toString()).close();
        SchemaClasses.checkScheme("C:\\schemas\\x.xml");
        propSaver.set(
            propSaver.props.SchemaAllowedSchemes, "file, http");
        SchemaClasses.checkScheme("http://h/x");
    }

    public void testTranslationOutsideTheCatalogDirectory() {
        final String dir = "file:/srv/schemas/";
        SchemaClasses.checkInsideCatalogDir(dir + "a/b_fr.properties", dir);
        SchemaClasses.checkInsideCatalogDir(dir + "a..b.properties", dir);
        for (String path : new String[] {
            "http4://h/x", "/etc/passwd", "file:/etc/passwd",
            dir + "../secret", dir + "a/../../secret", dir + "%2e%2E/secret",
            dir + "..\\secret", dir + "..%2fsecret", dir + "/etc/passwd"})
        {
            try {
                SchemaClasses.checkInsideCatalogDir(path, dir);
            } catch (Exception e) {
                assertTrue(
                    e.toString(), e.toString().contains("outside the dir"));
                continue;
            }
            fail(path);
        }
    }

    public void testDataSourceNameMustBeLocal() throws Exception {
        for (String name : new String[] {
            "ldap://127.0.0.1:9/x", "rmi://h/x", "dns:x", " LDAP://h/x",
            "iiop://h/x"})
        {
            try {
                new JndiDataSourceResolver().lookup(name);
                fail(name);
            } catch (RuntimeException e) {
                assertTrue(
                    e.toString(), e.toString().contains("must not be a URL"));
            }
        }
        SchemaClasses.checkJndiName("java:comp/env/jdbc/x");
        SchemaClasses.checkJndiName("jdbc/x");
    }
}

// End SchemaClassesTest.java
