package org.autoplot.servlet;

import java.io.IOException;
import java.io.PrintWriter;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.autoplot.jythonsupport.Param;
import org.das2.datum.DatumRange;
import org.das2.datum.DatumRangeUtil;

/** Presents script parameter metadata without executing the script. */
final class ScriptParameterEditor {

    private ScriptParameterEditor() {
    }

    private static String html(Object value) {
        return String.valueOf(value == null ? "" : value)
                .replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    /** Render one independently resettable parameter. */
    static void write(PrintWriter out, Param p, boolean checkbox) {
        String name = html(p.name);
        String value = html(p.value == null ? p.deft : p.value);
        String defaultValue = html(p.deft);
        boolean timeRange = p.type == 'T' || "timerange".equals(p.name);
        String label = "<label for='param-" + name + "'>" + name
                + " <em>" + html(p.doc) + "</em></label>";
        out.println("<div class='script-param" + (checkbox ? " boolean-param" : "")
                + "' data-default='" + defaultValue + "'>");
        if (!checkbox) {
            out.println(label);
        }
        out.println("<div class='param-controls'>");
        String attrs = " id='param-" + name + "' name='" + name + "' class='param-value'";
        if (checkbox) {
            // Submit the declared value even when the checkbox is unchecked.
            String trueValue = p.type == 'F' ? "1" : "T";
            String falseValue = p.type == 'F' ? "0" : "F";
            boolean checked = trueValue.equals(value) || "on".equals(value);
            out.println("<input type='checkbox' id='param-" + name
                    + "' class='param-checkbox' data-true='" + trueValue
                    + "' data-false='" + falseValue + "'"
                    + (checked ? " checked" : "") + ">");
            out.println(label);
            out.println("<input type='hidden' name='" + name
                    + "' class='param-value' value='"
                    + (checked ? trueValue : falseValue) + "'>");
        } else if (p.enums != null) {
            out.println("<select" + attrs + ">");
            for (Object item : p.enums) {
                String option = html(item);
                out.println("<option value='" + option + "'"
                        + (option.equals(value) ? " selected" : "") + ">" + option + "</option>");
            }
            out.println("</select>");
        } else {
            boolean examples = p.examples != null && !p.examples.isEmpty();
            String list = timeRange || examples ? " list='examples-" + name + "'" : "";
            out.println("<input type='text'" + attrs + list + constraintAttributes(p) + " value='" + value + "'>");
            if (timeRange || examples) {
                out.println("<datalist id='examples-" + name + "'>");
                if (examples) {
                    for (Object example : p.examples) {
                        out.println("<option value='" + html(example) + "'></option>");
                    }
                }
                out.println("</datalist>");
            }
            if (timeRange) {
                out.println("<span class='range-buttons'>");
                out.println("<button type='button' data-action='calendar' title='Calendar'>📅</button>");
                out.println("<button type='button' data-action='previous' title='Previous interval'>⏪</button>");
                out.println("<button type='button' data-action='next' title='Next interval'>⏩</button></span>");
            }
        }
        // Preserve the desktop convention for short defaults.
        boolean compact = timeRange || String.valueOf(p.deft).length() > 12;
        String resetLabel = defaultValue;
        if (checkbox) {
            resetLabel = ("1".equals(defaultValue) || "T".equals(defaultValue)) ? "T" : "F";
        }
        String resetDescription = "Restore default: " + resetLabel;
        String resetTooltip = resetDescription + constraintTooltip(p);
        out.println("<button type='button' class='param-reset"
                + (compact ? " param-reset-icon" : "") + "' data-action='reset'"
                + " title='" + resetTooltip + "'"
                + " aria-label='" + resetDescription + "'>"
                + (compact ? "<span aria-hidden='true'>&#8634;</span>" : resetLabel)
                + "</button></div>");
        if (timeRange) {
            out.println("<input type='date' class='range-calendar' hidden>");
        }
        out.println("<div class='param-error' role='status'></div></div>");
    }

    /** List all declared constraints, including those not enforced by the browser. */
    private static String constraintTooltip(Param p) {
        StringBuilder tooltip = new StringBuilder();
        if (p.constraints != null && !p.constraints.isEmpty()) {
            tooltip.append("&#10;Constraints:");
            for (Object key : p.constraints.keySet()) {
                tooltip.append("&#10;").append(html(key)).append(": ")
                        .append(html(p.constraints.get(key)));
            }
        }
        if (p.enums != null && !p.enums.isEmpty()
                && (p.constraints == null || !p.constraints.containsKey("values"))) {
            tooltip.append("&#10;Allowed values: ").append(html(p.enums));
        }
        return tooltip.toString();
    }

    /** Export constraints for the browser without changing the text control. */
    private static String constraintAttributes(Param p) {
        if (p.constraints == null) {
            return "";
        }
        StringBuilder attrs = new StringBuilder();
        for (String key : new String[]{"min", "max", "regex"}) {
            Object value = p.constraints.get(key);
            if (value == null || (!"regex".equals(key) && p.type != 'F')) {
                continue;
            }
            attrs.append(" data-").append(key).append("='").append(html(value)).append("'");
        }
        if (p.type == 'F' && attrs.length() > 0) {
            attrs.append(" data-numeric='true'");
            if (p.deft instanceof Integer || p.deft instanceof Long) {
                attrs.append(" data-integer='true'");
            }
        }
        return attrs.toString();
    }

    /** Use the same range arithmetic as the desktop application. */
    static void navigate(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setContentType("text/plain;charset=UTF-8");
        response.setHeader("Cache-Control", "no-store");
        String action = request.getParameter("rangeAction");
        String value = request.getParameter("range");
        if (value == null || value.length() > 512 || value.startsWith("orbit:")) {
            response.sendError(400, "Unsupported time range");
            return;
        }
        try {
            DatumRange range = DatumRangeUtil.parseTimeRange(value);
            if ("previous".equals(action)) {
                range = range.previous();
            } else if ("next".equals(action)) {
                range = range.next();
            } else {
                response.sendError(400, "Unknown range action");
                return;
            }
            response.getWriter().print(range.toString());
        } catch (Exception ex) {
            response.sendError(400, "Invalid time range");
        }
    }
}
