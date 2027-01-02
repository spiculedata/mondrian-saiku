/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
*/
package mondrian.xmla.impl;

import mondrian.xmla.XmlaException;

import junit.framework.TestCase;

import org.w3c.dom.Element;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import javax.xml.parsers.DocumentBuilderFactory;

import static org.mockito.Mockito.*;

/** Tests how {@link MondrianXmlaServlet} reads a SOAP message. */
public class MondrianXmlaServletSoapTest extends TestCase {
    private static final String NS =
        "http://schemas.xmlsoap.org/soap/envelope/";

    private static Element[] parse(MondrianXmlaServlet servlet, String xml)
        throws IOException
    {
        final InputStream bytes =
            new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8));
        final HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getInputStream()).thenReturn(
            new ServletInputStream() {
                public int read() throws IOException {
                    return bytes.read();
                }
                public boolean isFinished() {
                    return false;
                }
                public boolean isReady() {
                    return true;
                }
                public void setReadListener(ReadListener listener) {
                }
            });
        final Element[] parts = new Element[2];
        init(servlet);
        servlet.unmarshallSoapMessage(request, parts);
        return parts;
    }

    /** Sets what the base class would use; its init needs a container. */
    private static void init(MondrianXmlaServlet servlet) {
        try {
            final java.lang.reflect.Field field =
                DefaultXmlaServlet.class.getDeclaredField("domFactory");
            field.setAccessible(true);
            final DocumentBuilderFactory factory =
                DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            field.set(servlet, factory);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static String envelope(String content) {
        return "<e:Envelope xmlns:e='" + NS + "'>" + content + "</e:Envelope>";
    }

    private static void assertRefused(String xml, String expected)
        throws IOException
    {
        for (MondrianXmlaServlet servlet : new MondrianXmlaServlet[] {
            new MondrianXmlaServlet(), new DynamicDatasourceXmlaServlet()})
        {
            try {
                final Element[] parts = parse(servlet, xml);
                fail("accepted: " + parts[1].getTextContent());
            } catch (XmlaException e) {
                assertEquals("Client", e.getFaultCode());
                final String message = String.valueOf(e.getCause());
                assertTrue(message, message.contains(expected));
            }
        }
    }

    public void testFileIsNotRead() throws IOException {
        final File file = File.createTempFile("secret", ".txt");
        try {
            Files.write(
                file.toPath(), "secret".getBytes(StandardCharsets.UTF_8));
            assertRefused(
                "<!DOCTYPE x [<!ENTITY f SYSTEM '" + file.toURI() + "'>]>"
                + envelope("<e:Body><a>&f;</a></e:Body>"),
                "DOCTYPE");
        } finally {
            file.delete();
        }
    }

    public void testEntityIsNotExpanded() throws IOException {
        assertRefused(
            "<!DOCTYPE x [<!ENTITY a 'aaaa'><!ENTITY b '&a;&a;'>]>"
            + envelope("<e:Body><a>&b;</a></e:Body>"),
            "DOCTYPE");
    }

    public void testMessage() throws IOException {
        Element[] parts =
            parse(
                new MondrianXmlaServlet(),
                envelope("<e:Header/><e:Body><a>1</a></e:Body>"));
        assertEquals("Header", parts[0].getLocalName());
        assertEquals("1", parts[1].getTextContent());
        parts =
            parse(new MondrianXmlaServlet(), envelope("<e:Body>2</e:Body>"));
        assertNull(parts[0]);
        assertEquals("2", parts[1].getTextContent());
    }

    public void testInvalidMessage() throws IOException {
        assertRefused("<a/>", "Top element not Envelope");
        assertRefused("<Envelope/>", "not in SOAP namespace");
        assertRefused(envelope(""), "one Body element");
        assertRefused(envelope("<e:Body/><e:Body/>"), "one Body element");
        assertRefused(
            envelope("<e:Header/><e:Header/><e:Body/>"), "More than one");
        assertRefused("<a>", "a");
    }
}

// End MondrianXmlaServletSoapTest.java
