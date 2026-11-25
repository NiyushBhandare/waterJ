package water.convert;

import java.io.ByteArrayInputStream;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * A streaming XML reader that cannot be turned against us: no DTDs, so no entity expansion
 * (no "billion laughs") and no external entities (no reading local files or fetching URLs).
 */
final class Xml {
    private Xml() {}

    private static final XMLInputFactory FACTORY = XMLInputFactory.newFactory();
    static {
        FACTORY.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        FACTORY.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        FACTORY.setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, false);
        FACTORY.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, true);
        FACTORY.setProperty(XMLInputFactory.IS_COALESCING, true);
        FACTORY.setXMLResolver((publicId, systemId, base, ns) -> {
            throw new XMLStreamException("external resources are never loaded");
        });
    }

    static XMLStreamReader reader(byte[] xml) throws Converter.Unsupported {
        try {
            synchronized (FACTORY) {
                return FACTORY.createXMLStreamReader(new ByteArrayInputStream(xml));
            }
        } catch (XMLStreamException e) {
            throw new Converter.Unsupported("a document with damaged XML inside");
        }
    }
}
