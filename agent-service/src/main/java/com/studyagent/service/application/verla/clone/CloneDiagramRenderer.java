package com.studyagent.service.application.verla.clone;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** clone 的示意图 scene 渲染与兜底卡片（diagram.py 的确定性部分）。 */
public final class CloneDiagramRenderer {

    private static final String FONT = "font-family=\"'Kaiti SC',STKaiti,KaiTi,serif\" font-weight=\"600\"";
    private static final Pattern FULL_CANVAS_RECT = Pattern.compile("<rect\\b[^>]*?/?>");
    private static final Pattern ATTR = Pattern.compile("(x|y|width|height|rx|ry)=\"([0-9.]+)\"");

    private CloneDiagramRenderer() {
    }

    static String color(JsonObject item) {
        String raw = item.has("color") && !item.get("color").isJsonNull()
                ? item.get("color").getAsString() : "ink";
        return switch (raw) {
            case "blue", "red", "green", "purple", "sun", "gray", "ink" -> switch (raw) {
                case "blue" -> "#2852AC";
                case "red" -> "#AB432D";
                case "green" -> "#317463";
                case "purple" -> "#69528C";
                case "sun" -> "#996117";
                case "gray" -> "#716B62";
                default -> "#30394B";
            };
            default -> raw.startsWith("#") && (raw.length() == 4 || raw.length() == 7) ? raw : "#30394B";
        };
    }

    /**
     * A compact chain has no ambiguous edge routing. A repeated final label
     * closes the loop. Leave complex branching and longer descriptions to the illustrator.
     */
    static String flow(String prompt) {
        if (prompt.startsWith("层级图：")) return LayeredDiagram.render(prompt.substring(4));
        if (prompt.startsWith("复检图：")) return RetryDiagram.render(prompt.substring(4).split("｜", -1));
        if (prompt.startsWith("闭环图：") || prompt.startsWith("对比图：") || prompt.startsWith("策略图："))
            return LessonDiagramTemplates.render(prompt);
        if (prompt.startsWith("判断图：")) return decision(prompt.substring(4));
        if (!prompt.startsWith("流程图：")) return "";
        List<String> steps = new ArrayList<>();
        for (String part : prompt.substring(4).split("→", -1)) {
            String label = part.strip();
            if (label.isEmpty() || label.codePointCount(0, label.length()) > 11
                    || label.matches("(?s).*[↔←↓↑;；:：\\n].*")) return "";
            steps.add(label);
        }
        if (steps.size() < 2 || steps.size() > 7) return "";
        int last = steps.size() - 1;
        int loop = steps.subList(0, last).indexOf(steps.get(last));
        if (loop >= 0) steps.remove(last);
        if (steps.size() > 6 || loop == steps.size() - 1 || steps.stream().distinct().count() != steps.size()) return "";

        int gap = 84;
        int height = steps.size() * gap;
        int x = loop < 0 ? 55 : 26;
        int right = x + 330;
        StringBuilder svg = new StringBuilder("""
                <svg xmlns="http://www.w3.org/2000/svg" data-name="lesson-flow" width="440" height="%d" viewBox="0 0 440 %d" font-family="system-ui,sans-serif" font-weight="600">
                """.formatted(height, height));
        for (int i = 0; i < steps.size(); i++) {
            int y = i * gap + 42;
            boolean accent = i == (loop >= 0 ? loop : steps.size() - 1);
            String ink = accent ? "#116E62" : "#182F36";
            if (i > 0) {
                svg.append("""
                        <path d="M%d %d v22 m-6 -6 l6 7 6 -7" fill="none" stroke="#575F70" stroke-width="2.4" stroke-linejoin="round" stroke-linecap="round"/>
                        """.formatted(x + 165, y - 55));
            }
            svg.append("""
                    <g>
                    <rect x="%d" y="%d" width="330" height="52" rx="10" fill="%s" stroke="%s" stroke-width="2"/>
                    <circle cx="%d" cy="%d" r="16" fill="%s"/>
                    <text x="%d" y="%d" text-anchor="middle" font-size="16" font-weight="700" fill="#FFFFFF">%d</text>
                    <text x="%d" y="%d" text-anchor="middle" font-size="21" font-weight="600" fill="%s">%s</text>
                    </g>
                    """.formatted(x, y - 26, accent ? "#DAEEE5" : "#FFFEFA", accent ? ink : "#92939B",
                    x + 30, y, ink, x + 30, y + 6, i + 1, x + 187, y + 7, ink, esc(steps.get(i))));
        }
        if (loop >= 0) {
            svg.append("""
                    <path d="M%d %d H390 Q408 %d 408 %d V%d Q408 %d 390 %d H%d m7 -6 l-7 6 7 6"
                    fill="none" stroke="#247667" stroke-width="3" stroke-linejoin="round" stroke-linecap="round"/>
                    """.formatted(right, height - 42, height - 42, height - 60,
                    loop * gap + 60, loop * gap + 42, loop * gap + 42, right + 5));
        }
        return svg.append("</svg>").toString();
    }

    // Two-way decisions use independent lanes for the conditions and outcomes.
    private static String decision(String source) {
        String[] parts = source.split("｜", -1);
        if (parts.length != 5) return "";
        for (int i = 0; i < parts.length; i++) {
            String text = parts[i].strip();
            int limit = i == 0 ? 12 : i % 2 == 1 ? 5 : 8;
            if (text.isEmpty() || text.contains("\n") || text.codePointCount(0, text.length()) > limit) return "";
            parts[i] = esc(text);
        }
        return """
                <svg xmlns="http://www.w3.org/2000/svg" data-name="lesson-flow" width="440" height="268" viewBox="0 0 440 268"
                  font-family="system-ui,sans-serif" font-weight="600" font-size="19" fill="#182F36" text-anchor="middle">
                  <g>
                    <rect x="60" y="14" width="320" height="60" rx="30" stroke="#116E62" stroke-width="2" fill="#DAEEE5"/>
                    <text x="220" y="52" fill="#116E62" font-size="21">%s</text>
                  </g>
                  <path d="M220 74V105 M108 178V121Q108 105 124 105H316Q332 105 332 121V178
                    M101 171l7 7 7 -7 M325 171l7 7 7 -7" stroke="#575F70" stroke-width="2.6" stroke-linejoin="round" fill="none"/>
                  <g>
                    <rect x="49" y="124" width="118" height="34" rx="17" fill="#DAEEE5"/>
                    <text x="108" y="148" fill="#116E62">%s</text>
                    <rect x="12" y="186" width="192" height="64" rx="14" stroke="#116E62" stroke-width="2" fill="#FFFEFA"/>
                    <text x="108" y="225">%s</text>
                  </g>
                  <g>
                    <rect x="273" y="124" width="118" height="34" rx="17" fill="#F5E9D3"/>
                    <text x="332" y="148" fill="#247667">%s</text>
                    <rect x="236" y="186" width="192" height="64" rx="14" stroke="#247667" stroke-width="2" fill="#FFFEFA"/>
                    <text x="332" y="225">%s</text>
                  </g>
                </svg>""".formatted((Object[]) parts);
    }

    public static String renderScene(JsonObject scene) {
        int width = 440;
        int height = 330;
        JsonArray items = scene.has("items") && scene.get("items").isJsonArray()
                ? scene.getAsJsonArray("items") : new JsonArray();
        List<String> colors = new ArrayList<>();
        colors.add("#30394B");
        for (JsonElement element : items) {
            if (element.isJsonObject()) {
                String c = color(element.getAsJsonObject());
                if (!colors.contains(c)) {
                    colors.add(c);
                }
            }
        }
        colors.sort(String::compareTo);

        StringBuilder out = new StringBuilder();
        out.append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"").append(width).append("\" height=\"")
                .append(height).append("\" viewBox=\"0 0 ").append(width).append(' ').append(height)
                .append("\" data-name=\"scene-diagram\"><defs>");
        for (int i = 0; i < colors.size(); i += 1) {
            String c = colors.get(i);
            out.append("<marker id=\"arr").append(i).append("\" data-color=\"").append(c)
                    .append("\" viewBox=\"0 0 10 10\" refX=\"8\" refY=\"5\" markerWidth=\"6\" markerHeight=\"6\" ")
                    .append("orient=\"auto-start-reverse\"><path d=\"M1 1L9 5L1 9\" fill=\"none\" stroke=\"")
                    .append(c).append("\" stroke-width=\"2\" stroke-linecap=\"round\"/></marker>");
        }
        out.append("</defs>");
        String title = scene.has("title") && !scene.get("title").isJsonNull()
                ? scene.get("title").getAsString().trim() : "";
        if (!title.isEmpty()) {
            out.append("<text x=\"22\" y=\"30\" ").append(FONT)
                    .append(" font-size=\"20\" fill=\"#30394B\">").append(esc(title)).append("</text>");
        }
        for (int i = 0; i < Math.min(12, items.size()); i++) {
            if (!items.get(i).isJsonObject()) continue;
            JsonObject item = items.get(i).getAsJsonObject();
            if ("wash".equals(str(item, "type", ""))) appendWash(out, item);
        }
        int used = 0;
        for (JsonElement element : items) {
            if (used >= 12 || !element.isJsonObject()) {
                continue;
            }
            JsonObject item = element.getAsJsonObject();
            used += 1;
            String kind = str(item, "type", "");
            String c = color(item);
            switch (kind) {
                case "box" -> {
                    double x = num(item, "x", 40);
                    double y = num(item, "y", 60);
                    boolean marked = "marker".equals(str(item, "mark", ""));
                    double w = clamp(num(item, "w", 120), 40, 380);
                    double h = clamp(num(item, "h", 56), 34, 200);
                    out.append("<rect x=\"").append(f(x)).append("\" y=\"").append(f(y)).append("\" width=\"")
                            .append(f(w)).append("\" height=\"").append(f(h))
                            .append("\" rx=\"11\" fill=\"").append(marked ? "#FBE39A" : "#FFFBF0")
                            .append("\" stroke=\"").append(c)
                            .append("\" stroke-width=\"2.2\"/>");
                    List<String> lines = wrap(str(item, "text", ""), Math.max(2, (int) ((w - 10) / 17)));
                    double lineH = 18;
                    double startY = y + h / 2 - (lines.size() - 1) * lineH / 2 + 6;
                    for (int i = 0; i < lines.size(); i += 1) {
                        out.append("<text x=\"").append(f(x + w / 2)).append("\" y=\"")
                                .append(f(startY + i * lineH))
                                .append("\" text-anchor=\"middle\" ").append(FONT)
                                .append(" font-size=\"17\" fill=\"#30394B\">").append(esc(lines.get(i)))
                                .append("</text>");
                    }
                }
                case "circle" -> {
                    double cx = num(item, "cx", 220);
                    double cy = num(item, "cy", 170);
                    double r = clamp(num(item, "r", 44), 20, 80);
                    out.append("<circle cx=\"").append(f(cx)).append("\" cy=\"").append(f(cy))
                            .append("\" r=\"").append(f(r))
                            .append("\" fill=\"#FFFBF0\" stroke=\"").append(c)
                            .append("\" stroke-width=\"3\"/>");
                    out.append("<text x=\"").append(f(cx)).append("\" y=\"").append(f(cy + r + 22))
                            .append("\" text-anchor=\"middle\" ").append(FONT)
                            .append(" font-size=\"17\" fill=\"#30394B\">")
                            .append(esc(trunc(str(item, "text", ""), 12))).append("</text>");
                }
                case "arrow" -> {
                    double x1 = num(item, "x1", 0);
                    double y1 = num(item, "y1", 0);
                    double x2 = num(item, "x2", 0);
                    double y2 = num(item, "y2", 0);
                    String marker = "arr" + Math.max(0, colors.indexOf(c));
                    String dash = item.has("dashed") && item.get("dashed").getAsBoolean()
                            ? " stroke-dasharray=\"6 6\"" : "";
                    out.append("<line x1=\"").append(f(x1)).append("\" y1=\"").append(f(y1)).append("\" x2=\"")
                            .append(f(x2)).append("\" y2=\"").append(f(y2))
                            .append("\" stroke=\"").append(c)
                            .append("\" stroke-width=\"3\" stroke-linecap=\"round\" marker-end=\"url(#")
                            .append(marker).append(")\"").append(dash).append("/>");
                    String label = str(item, "label", "");
                    if (!label.isEmpty()) {
                        out.append("<text x=\"").append(f((x1 + x2) / 2)).append("\" y=\"")
                                .append(f((y1 + y2) / 2 - 8))
                                .append("\" text-anchor=\"middle\" ").append(FONT)
                                .append(" font-size=\"15\" fill=\"").append(c).append("\">")
                                .append(esc(trunc(label, 12))).append("</text>");
                    }
                }
                case "line" -> {
                    double x1 = num(item, "x1", 0);
                    double y1 = num(item, "y1", 0);
                    double x2 = num(item, "x2", 0);
                    double y2 = num(item, "y2", 0);
                    String dash = item.has("dashed") && item.get("dashed").getAsBoolean()
                            ? " stroke-dasharray=\"6 6\"" : "";
                    out.append("<line x1=\"").append(f(x1)).append("\" y1=\"").append(f(y1)).append("\" x2=\"")
                            .append(f(x2)).append("\" y2=\"").append(f(y2)).append("\" stroke=\"").append(c)
                            .append("\" stroke-linecap=\"round\" stroke-width=\"2.6\"").append(dash).append("/>");
                }
                case "label" -> {
                    double x = num(item, "x", 40);
                    double y = num(item, "y", 40);
                    int size = (int) clamp(num(item, "size", 18), 11, 22);
                    String text = trunc(str(item, "text", ""), 20);
                    String mark = str(item, "mark", "");
                    double labelWidth = text.codePoints().mapToDouble(CloneDiagramRenderer::advance).sum() * size;
                    appendPenMark(out, mark, labelWidth, x, y, size);
                    out.append("<text x=\"").append(f(x)).append("\" y=\"").append(f(y)).append("\" ")
                            .append(FONT).append(" font-size=\"").append(size).append("\" fill=\"").append(c).append('"');
                    // Keep the stroke aligned when a different fallback font is used on the student's device.
                    if ("marker".equals(mark) && labelWidth > 0) {
                        out.append(" textLength=\"").append(f(labelWidth)).append("\" lengthAdjust=\"spacingAndGlyphs\"");
                    }
                    out.append('>').append(esc(text)).append("</text>");
                }
                default -> {
                    // 未知元素忽略
                }
            }
        }
        out.append("</svg>");
        return out.toString();
    }

    // A light wash under existing edges. The three points are the vertex and two ray ends.
    private static void appendWash(StringBuilder out, JsonObject item) {
        double x = num(item, "x", 0), y = num(item, "y", 0);
        double ax = num(item, "x1", x), ay = num(item, "y1", y);
        double bx = num(item, "x2", x), by = num(item, "y2", y);
        double a = Math.hypot(ax - x, ay - y), b = Math.hypot(bx - x, by - y);
        if (!(a > 0 && b > 0)) return;
        String fill = switch (str(item, "color", "sun")) {
            case "blue" -> "#DFE8FA";
            case "red" -> "#FAE0D4";
            default -> "#FBF1CE";
        };
        double radius = Math.min(num(item, "radius", 0), Math.min(a, b));
        String edge = " L";
        if (radius > 0) {
            int sweep = (ax - x) * (by - y) > (ay - y) * (bx - x) ? 1 : 0;
            ax = x + (ax - x) * radius / a;
            ay = y + (ay - y) * radius / a;
            bx = x + (bx - x) * radius / b;
            by = y + (by - y) * radius / b;
            edge = " A" + f(radius) + " " + f(radius) + " 0 0 " + sweep + " ";
        }
        out.append("<path fill=\"").append(fill).append("\" d=\"M").append(f(x)).append(' ').append(f(y))
                .append(" L").append(f(ax)).append(' ').append(f(ay)).append(edge)
                .append(f(bx)).append(' ').append(f(by)).append(" Z\"/>");
    }

    // Approximate em advances without a platform-specific font dependency on the server.
    private static double advance(int cp) {
        if (Character.isWhitespace(cp)) return 0.28;
        if ((cp >= 0x2070 && cp <= 0x209F) || cp == '²' || cp == '³') return 0.34;
        if (cp < 128 || Character.UnicodeScript.of(cp) == Character.UnicodeScript.GREEK) return 0.55;
        return 1;
    }

    // Only accent labels requested by the lesson. Geometry stays on the original coordinates.
    private static void appendPenMark(StringBuilder out, String mark, double width, double x, double y, int size) {
        if (width <= 0 || mark.isBlank()) return;
        if ("marker".equals(mark)) {
            out.append("<path d=\"M").append(f(x - 2)).append(' ').append(f(y - size * 0.2))
                    .append(" q").append(f(width * 0.55)).append(" -4 ").append(f(width + 4))
                    .append(" -2\" fill=\"none\" stroke=\"#FBE39A\" stroke-width=\"")
                    .append(f(size * 0.68)).append("\" stroke-linecap=\"round\"/>");
        } else if ("circle".equals(mark)) {
            double cx = x + width / 2;
            double cy = y - size * 0.34;
            out.append("<ellipse cx=\"").append(f(cx)).append("\" cy=\"").append(f(cy))
                    .append("\" rx=\"").append(f(width / 2 + 8)).append("\" ry=\"").append(f(size * 0.8))
                    .append("\" transform=\"rotate(-5 ").append(f(cx)).append(' ').append(f(cy))
                    .append(")\" fill=\"none\" stroke=\"#AB432D\" stroke-width=\"2\"/>");
        }
    }

    public static String fallback(String text, String title) {
        List<String> lines = wrap(text, 18);
        if (lines.size() > 4) {
            lines = lines.subList(0, 4);
        }
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < lines.size(); i += 1) {
            body.append("<text x=\"220\" y=\"").append(170 + i * 24)
                    .append("\" text-anchor=\"middle\" ").append(FONT)
                    .append(" font-size=\"14\" fill=\"#716B62\">").append(esc(lines.get(i))).append("</text>");
        }
        return "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"440\" height=\"330\" viewBox=\"0 0 440 330\" "
                + "data-name=\"diagram-fallback\"><rect x=\"16\" y=\"16\" width=\"408\" height=\"298\" rx=\"18\" "
                + "fill=\"#FFFBF0\" stroke=\"#30394B\" stroke-width=\"2\" stroke-dasharray=\"7 7\"/>"
                + "<text x=\"220\" y=\"120\" text-anchor=\"middle\" " + FONT
                + " font-size=\"22\" fill=\"#30394B\">" + esc(title) + "</text>" + body + "</svg>";
    }

    public static String stripFullCanvasFrames(String svg) {
        Matcher matcher = FULL_CANVAS_RECT.matcher(svg);
        StringBuffer out = new StringBuffer();
        while (matcher.find()) {
            String tag = matcher.group();
            Matcher attrs = ATTR.matcher(tag);
            double x = 0, y = 0, w = 0, h = 0;
            while (attrs.find()) {
                double v;
                try {
                    v = Double.parseDouble(attrs.group(2));
                } catch (NumberFormatException e) {
                    v = 0;
                }
                switch (attrs.group(1)) {
                    case "x" -> x = v;
                    case "y" -> y = v;
                    case "width" -> w = v;
                    case "height" -> h = v;
                    default -> {
                        // rx/ry 不参与判断
                    }
                }
            }
            matcher.appendReplacement(out, w >= 400 && h >= 285 && x <= 20 && y <= 20 ? "" : Matcher.quoteReplacement(tag));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    public static boolean valid(String svg) {
        if (svg == null) {
            return false;
        }
        String low = svg.toLowerCase(Locale.ROOT);
        return low.startsWith("<svg") && low.contains("</svg>")
                && !low.contains("<script") && !low.contains("<foreignobject")
                && !low.contains("href=\"http") && !low.contains("xlink:href=\"http")
                && svg.length() <= 60000;
    }

    static List<String> wrap(String text, int width) {
        List<String> lines = new ArrayList<>();
        for (String part : (text == null ? "" : text).split("\n")) {
            if (part.isEmpty()) {
                lines.add("");
                continue;
            }
            StringBuilder line = new StringBuilder();
            double used = 0;
            for (int i = 0; i < part.length();) {
                int cp = part.codePointAt(i);
                i += Character.charCount(cp);
                double em = advance(cp);
                if (used + em > width && line.length() > 0) {
                    lines.add(line.toString());
                    line.setLength(0);
                    used = 0;
                }
                line.appendCodePoint(cp);
                used += em;
            }
            if (line.length() > 0) {
                lines.add(line.toString());
            }
        }
        return lines.isEmpty() ? List.of("") : lines;
    }

    private static double num(JsonObject obj, String key, double fallback) {
        if (obj.has(key) && !obj.get(key).isJsonNull()) {
            try {
                return obj.get(key).getAsDouble();
            } catch (Exception ignored) {
                // fallthrough
            }
        }
        return fallback;
    }

    private static String str(JsonObject obj, String key, String fallback) {
        if (obj.has(key) && !obj.get(key).isJsonNull()) {
            try {
                return obj.get(key).getAsString();
            } catch (Exception ignored) {
                // fallthrough
            }
        }
        return fallback;
    }

    private static String trunc(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max);
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static String f(double v) {
        return String.format(Locale.ROOT, "%.1f", v);
    }

    static String esc(String text) {
        return text == null ? "" : text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
}
