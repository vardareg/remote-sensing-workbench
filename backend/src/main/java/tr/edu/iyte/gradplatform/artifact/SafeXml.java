package tr.edu.iyte.gradplatform.artifact;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import org.w3c.dom.Element;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import static tr.edu.iyte.gradplatform.artifact.UnsupportedProduct.require;

/** Read only bounded, self-contained metadata. Schema hints are inert. */
record SafeXml(Element node) {
    static SafeXml read(byte[] bytes, String root) {
        try {
            var factory = DocumentBuilderFactory.newDefaultNSInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            factory.setAttribute("jdk.xml.maxElementDepth", "40");
            factory.setXIncludeAware(false);
            var parser = factory.newDocumentBuilder();
            parser.setErrorHandler(new DefaultHandler());
            var document = parser.parse(new ByteArrayInputStream(bytes));
            var element = document.getDocumentElement();
            require(root.equals(element.getLocalName()), "INVALID_METADATA");
            var nodes = document.getElementsByTagName("*");
            require(nodes.getLength() <= 12000, "INVALID_METADATA");
            for (int i = 0; i < nodes.getLength(); i++) {
                var child = (Element) nodes.item(i);
                require(!"http://www.w3.org/2001/XInclude".equals(child.getNamespaceURI()), "EXTERNAL_REFERENCE");
                var attributes = child.getAttributes();
                for (int a = 0; a < attributes.getLength(); a++) {
                    var attr = attributes.item(a);
                    if ("href".equals(attr.getLocalName())) {
                        require(child.getLocalName().equals("fileLocation") && attr.getNodeName().equals("href")
                                && attr.getNodeValue().matches("\\./[A-Za-z0-9_./-]+")
                                && !attr.getNodeValue().contains(".."), "EXTERNAL_REFERENCE");
                    }
                }
            }
            return new SafeXml(element);
        } catch (SAXException | java.io.IOException malformed) {
            throw new UnsupportedProduct("INVALID_METADATA");
        } catch (ParserConfigurationException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    List<SafeXml> children(String key) {
        var found = new ArrayList<SafeXml>();
        for (var child = node.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element element && key.equals(element.getLocalName())) {
                found.add(new SafeXml(element));
            }
        }
        return found;
    }

    SafeXml one(String key) {
        var found = children(key);
        require(found.size() == 1, "INVALID_METADATA");
        return found.getFirst();
    }

    String attr(String key) {
        String value = node.getAttribute(key);
        require(!value.isBlank(), "INVALID_METADATA");
        return value;
    }

    String text() {
        require(node.getElementsByTagName("*").getLength() == 0, "INVALID_METADATA");
        return node.getTextContent().strip();
    }

    String value(String key) {
        return one(key).text();
    }

    int number(String key) {
        return Integer.parseInt(value(key));
    }
}
