package com.studyagent.service.application.verla.clone;

/** Geometry and typography are fixed. Only escaped text comes from the lesson. */
final class LessonDiagramTemplates {
    private LessonDiagramTemplates() {}

    static String render(String prompt) {
        int[] limits;
        String type = prompt.substring(0, 4);
        switch (type) {
            case "闭环图：" -> limits = new int[]{6,6,6,6,6,6,6,6,6};
            case "对比图：" -> limits = new int[]{20,9,9,9,9,9,9,9,9,9,9};
            case "策略图：" -> limits = new int[]{20,6,14,6,14,6,14,6,20,20};
            default -> { return ""; }
        }
        String[] labels = prompt.substring(4).split("｜", -1);
        if (labels.length != limits.length) return "";
        for (int i = 0; i < labels.length; i++) {
            String label = labels[i].strip();
            if (label.isEmpty() || label.codePointCount(0, label.length()) > limits[i]
                    || label.codePoints().anyMatch(Character::isISOControl)) return "";
            labels[i] = CloneDiagramRenderer.esc(label);
        }
        String body = switch (type) {
            case "闭环图：" -> cycle(labels);
            case "对比图：" -> compare(labels);
            default -> strategies(labels);
        };
        return """
            <svg xmlns="http://www.w3.org/2000/svg" data-name="lesson-flow" width="440" height="330"
              viewBox="0 0 440 330" font-family="system-ui,sans-serif" font-weight="500" text-anchor="middle" fill="#182F36">
            """ + body + "</svg>";
    }

    private static String label(int x, int y, int size, String text) {
        return "<text x=\"" + x + "\" y=\"" + y + "\" font-size=\"" + size + "\">" + text + "</text>";
    }

    private static String cycle(String[] a) {
        return """
            <g fill="none" stroke="#247667" stroke-width="2" stroke-linejoin="round">
              <path d="M220 39V72m-5 -6l5 6 5 -6"/>
              <path d="M164 144V177H78V208m-5 -6l5 6 5 -6 M276 144V177H362V208m-5 -6l5 6 5 -6"/>
              <path d="M78 264V292Q78 305 91 305H207Q220 305 220 292V150m-5 6l5 -6 5 6"/>
            </g>
            <rect x="126" y="76" width="188" height="68" rx="10" fill="#DAEEE5"/>
            <rect x="8" y="213" width="140" height="51" rx="9" fill="#EDF1EC"/>
            <rect x="292" y="213" width="140" height="51" rx="9" fill="#F5E9D3"/>
            """ + label(220,29,20,a[0]) + label(220,104,20,a[1]) + label(220,130,17,a[2])
                + label(92,165,17,a[3]) + label(78,245,19,a[4]) + label(149,288,17,a[5])
                + label(348,165,17,a[6]) + label(362,245,19,a[7]) + label(362,298,17,a[8]);
    }

    private static String compare(String[] a) {
        StringBuilder body = new StringBuilder(label(220,35,19,a[0]));
        int[] baseline = {99,151,191,222,285};
        for (int side = 0; side < 2; side++) {
            int x = 10 + 216 * side;
            body.append("""
                <g transform="translate(%d 0)">
                  <rect y="62" width="204" height="246" rx="10" fill="%s"/>
                  <path d="M22 119H182M22 250H182" stroke="#A7B8AF"/>
                """.formatted(x, side == 0 ? "#F6EEE3" : "#E5F1EB"));
            for (int i = 0; i < baseline.length; i++)
                body.append(label(102, baseline[i], i == 0 ? 19 : 17, a[1 + side * 5 + i]));
            body.append("</g>");
        }
        return body.toString();
    }

    private static String strategies(String[] a) {
        StringBuilder body = new StringBuilder(label(220,29,19,a[0]));
        for (int i = 0; i < 3; i++) {
            int y = 52 + i * 51;
            body.append("<rect x=\"14\" y=\"").append(y).append("\" width=\"412\" height=\"44\" rx=\"9\" fill=\"#EDF1EC\"/>")
                .append("<g fill=\"#116E62\">").append(label(76,y+29,17,a[1+i*2])).append("</g>")
                .append(label(279,y+29,17,a[2+i*2]));
        }
        return body + """
            <path d="M220 201V228m-5 -6l5 6 5 -6" fill="none" stroke="#247667" stroke-width="2"/>
            <rect x="14" y="234" width="412" height="82" rx="9" fill="#DAEEE5"/>
            """ + label(292,219,16,a[7]) + label(220,265,19,a[8]) + label(220,295,17,a[9]);
    }
}
