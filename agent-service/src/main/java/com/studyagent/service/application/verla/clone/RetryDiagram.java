package com.studyagent.service.application.verla.clone;

import java.io.StringReader;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.helpers.DefaultHandler;

/** Single decision with a retry lane. Edge labels have their own space outside the nodes. */
final class RetryDiagram {
    private RetryDiagram() {}

    static String render(String... labels) {
        int[] limit = {9, 9, 9, 3, 7, 3, 9};
        if (labels.length != limit.length) return "";
        String[] args = new String[labels.length];
        for (int i = 0; i < labels.length; i++) {
            String s = labels[i].strip();
            if (s.isEmpty() || s.codePointCount(0, s.length()) > limit[i]
                    || s.codePoints().anyMatch(Character::isISOControl)) return "";
            args[i] = CloneDiagramRenderer.esc(s);
        }
        if (args[3].equals(args[5])) return "";
        return """
            <svg xmlns="http://www.w3.org/2000/svg" data-name="lesson-flow" data-layout="retry"
                 viewBox="0 0 440 376" width="440" height="376" font-family="system-ui,sans-serif"
                 text-anchor="middle" font-size="18" fill="#182F36">
              <g fill="none" stroke="#38645D" stroke-width="2" stroke-linejoin="round" stroke-linecap="round">
                <path d="M118 69V98m-5 -6l5 6 5 -6"/>
                <path d="M118 159V195m-5 -6l5 6 5 -6"/>
                <path d="M220 230H276m-6 -5l6 5 -6 5"/>
                <path d="M354 197V145Q354 130 339 130H222m6 -5l-6 5 6 5"/>
                <path d="M118 263V298m-5 -6l5 6 5 -6"/>
              </g>
              <g>
                <rect x="20" y="14" width="196" height="52" rx="12" fill="#EFF2ED" stroke="#C5D3CD"/>
                <text x="118" y="46">%s</text>
              </g>
              <g>
                <rect x="20" y="104" width="196" height="52" rx="12" fill="#EFF2ED" stroke="#C5D3CD"/>
                <text x="118" y="136">%s</text>
              </g>
              <g>
                <rect x="20" y="200" width="196" height="60" rx="15" fill="#F8E9CB" stroke="#C29956"/>
                <text x="118" y="237" font-size="19">%s</text>
              </g>
              <g>
                <text x="249" y="214" font-size="16" fill="#885917">%s</text>
                <rect x="282" y="204" width="144" height="52" rx="12" fill="#FFFEFA" stroke="#74988E"/>
                <text x="354" y="236" font-size="17">%s</text>
              </g>
              <g>
                <text x="157" y="286" font-size="16" fill="#116E62">%s</text>
                <rect x="20" y="304" width="196" height="56" rx="13" fill="#116E62"/>
                <text x="118" y="339" font-size="19" fill="#FFFFFF">%s</text>
              </g>
            </svg>""".formatted((Object[]) args);
    }

    // Only collapse the old two-column pattern with matching questions, paired
    // branch captions and a retry action above the second decision. Unknown SVGs pass through.
    static String reflow(String svg) {
        if (svg.length() > 65536 || svg.contains("data-name=") || svg.contains("<!DOCTYPE")
                || !svg.contains("marker-end")
                || svg.indexOf("<rect") == svg.lastIndexOf("<rect") || (!svg.contains("？") && !svg.contains("?"))) return svg;
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            var parser = factory.newDocumentBuilder();
            parser.setErrorHandler(new DefaultHandler());
            Element root = parser.parse(new InputSource(new StringReader(svg))).getDocumentElement();
            NodeList boxes = root.getElementsByTagName("rect");
            NodeList texts = root.getElementsByTagName("text");
            if (!root.getTagName().equals("svg") || boxes.getLength() != 6 || texts.getLength() != 10
                    || root.getElementsByTagName("g").getLength() != 0) return svg;
            String[] labels = new String[10];
            for (int i = 0; i < labels.length; i++) labels[i] = texts.item(i).getTextContent().strip();
            if (!labels[2].equals(labels[5]) || !labels[3].equals(labels[6]) || !labels[7].equals(labels[9])
                    || !labels[2].matches(".*[?？]")) return svg;
            int[] nodeLabels = {0, 1, 2, 4, 5, 8};
            double[] x = new double[6], y = new double[6];
            for (int i = 0; i < 6; i++) {
                Element box = (Element) boxes.item(i);
                Element title = (Element) texts.item(nodeLabels[i]);
                x[i] = number(box, "x") + number(box, "width") / 2;
                y[i] = number(box, "y") + number(box, "height") / 2;
                if (Math.abs(number(title, "x") - x[i]) > 6 || Math.abs(number(title, "y") - y[i]) > 12) return svg;
            }
            if (!(y[0] < y[1] && y[1] < y[2] && y[2] < y[5] && x[3] > x[2]
                    && Math.abs(x[0]-x[1]) < 12 && Math.abs(x[1]-x[2]) < 12 && Math.abs(x[2]-x[5]) < 12
                    && Math.abs(x[3]-x[4]) < 12 && Math.abs(y[2]-y[3]) < 12 && Math.abs(y[4]-y[5]) < 12)) return svg;
            String layout = render(labels[0], labels[1], labels[2], labels[3], labels[4], labels[7], labels[8]);
            return layout.isEmpty() ? svg : layout;
        } catch (Exception ignored) {
            return svg;
        }
    }

    private static double number(Element el, String name) {
        double value = Double.parseDouble(el.getAttribute(name));
        if (!Double.isFinite(value)) throw new IllegalArgumentException();
        return value;
    }
}
