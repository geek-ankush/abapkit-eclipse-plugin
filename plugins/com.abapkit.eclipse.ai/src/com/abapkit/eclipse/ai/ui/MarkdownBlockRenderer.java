package com.abapkit.eclipse.ai.ui;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.StyleRange;
import org.eclipse.swt.custom.StyledText;
import org.eclipse.swt.dnd.Clipboard;
import org.eclipse.swt.dnd.TextTransfer;
import org.eclipse.swt.dnd.Transfer;
import org.eclipse.swt.graphics.Color;
import org.eclipse.swt.graphics.Font;
import org.eclipse.swt.graphics.GC;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Canvas;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;

/**
 * Pure-SWT Markdown + rounded ABAP/CDS/SQL code-card renderer with
 * bold/italic/nested-inline-code/headings/bullets and custom pill Copy buttons.
 */
final class MarkdownBlockRenderer {
    private static final Pattern FENCE = Pattern.compile("```([a-zA-Z0-9_+-]*)\\r?\\n([\\s\\S]*?)```");
    private static final Pattern INLINE_TOKEN = Pattern.compile("(\\[[^\\]]+\\]\\([^)]+\\)|\\*\\*`[^`]+`\\*\\*|\\*\\*[^*]+\\*\\*|`[^`]+`|\\*[^*\\n]+\\*)");
    private static final Pattern LINK_TOKEN = Pattern.compile("^\\[([^\\]]+)\\]\\(([^)]+)\\)$");
    private static final Pattern WORD = Pattern.compile("\\b([A-Za-z_][A-Za-z0-9_]*)\\b");

    private static final Set<String> ABAP_KEYWORDS = Set.of(
            "CLASS", "ENDCLASS", "DEFINITION", "IMPLEMENTATION", "PUBLIC", "PRIVATE", "PROTECTED",
            "SECTION", "FINAL", "CREATE", "METHOD", "ENDMETHOD", "METHODS", "CLASS-METHODS",
            "INTERFACES", "DATA", "TYPES", "CONSTANTS", "FIELD-SYMBOLS", "TYPE", "REF", "TO",
            "VALUE", "INTO", "TABLE", "SELECT", "FROM", "WHERE", "SINGLE", "FIELDS", "INNER",
            "LEFT", "JOIN", "ON", "GROUP", "ORDER", "BY", "UP", "ROWS", "LOOP", "AT", "ENDLOOP",
            "IF", "ELSEIF", "ELSE", "ENDIF", "CASE", "WHEN", "OTHERS", "ENDCASE", "TRY", "CATCH",
            "ENDTRY", "CLEANUP", "RAISE", "EXCEPTION", "RETURN", "CLEAR", "APPEND", "INSERT",
            "MODIFY", "DELETE", "READ", "SORT", "CALL", "FUNCTION", "EXPORTING", "IMPORTING",
            "CHANGING", "TABLES", "RETURNING", "EXCEPTIONS", "DEFINE", "VIEW", "ENTITY", "AS",
            "ROOT", "PROJECTION", "ASSOCIATION", "COMPOSITION", "BEHAVIOR", "FOR", "MANAGED",
            "UNMANAGED", "WITH", "DRAFT", "ACTION", "DETERMINATION", "VALIDATION",
            "UPDATE", "CHECK", "EXIT", "CONTINUE", "WRITE", "NEW", "CONV", "COND",
            "SWITCH", "CORRESPONDING", "LET", "IN", "ENDFORM", "FORM", "REPORT", "AND",
            "OR", "NOT", "IS", "INITIAL", "BOUND", "ASSIGNED", "EQ", "NE", "LT", "GT", "LE", "GE",
            "PROVIDER", "CONTRACT", "TRANSACTIONAL_QUERY", "TRANSACTIONAL_INTERFACE",
            "STRICT", "ETAG", "USE", "ALIAS", "SERVICE", "EXPOSE", "ENTITIES", "KEY",
            "REDIRECTED", "EXTENSIBLE", "LOCK", "MASTER", "DEPENDENT", "AUTHORIZATION"
    );

    record Palette(
            Color cardBg,
            Color codeBg,
            Color codeHeaderBg,
            Color border,
            Color hoverBg,
            Color fgPrimary,
            Color fgMuted,
            Color kwColor,
            Color strColor,
            Color commentColor,
            Font normalFont,
            Font boldFont,
            Font italicFont,
            Font monoFont,
            Font smallFont
    ) {}

    private MarkdownBlockRenderer() {}

    static void renderInto(Composite parent, String markdown, Palette p, int horizontalSpan, Runnable onCopyNote) {
        renderInto(parent, markdown, p, horizontalSpan, onCopyNote, null);
    }

    static void renderInto(
            Composite parent,
            String markdown,
            Palette p,
            int horizontalSpan,
            Runnable onCopyNote,
            java.util.function.Consumer<String> onApplyCode
    ) {
        String text = markdown == null ? "" : markdown;
        Matcher m = FENCE.matcher(text);
        int cursor = 0;

        while (m.find()) {
            if (m.start() > cursor) {
                String prose = text.substring(cursor, m.start()).trim();
                if (!prose.isEmpty()) {
                    addProseBlock(parent, prose, p, horizontalSpan);
                }
            }
            String lang = m.group(1) == null || m.group(1).isBlank() ? "CODE" : m.group(1).toUpperCase();
            String code = m.group(2).replaceAll("\\r?\\n$", "");
            addCodeCard(parent, lang, code, p, horizontalSpan, onCopyNote, onApplyCode);
            cursor = m.end();
        }

        if (cursor < text.length()) {
            String tail = text.substring(cursor).trim();
            if (!tail.isEmpty()) {
                addProseBlock(parent, tail, p, horizontalSpan);
            }
        }
    }

    private static void addProseBlock(Composite parent, String rawProse, Palette p, int horizontalSpan) {
        String[] lines = rawProse.split("\\r?\\n");
        StringBuilder proseBuf = new StringBuilder();
        int i = 0;
        while (i < lines.length) {
            String line = lines[i];
            String trimmed = line.trim();

            // Horizontal rule (---, ***, ___)
            if (trimmed.matches("^(-{3,}|\\*{3,}|_{3,})$")) {
                flushProseBuffer(parent, proseBuf, p, horizontalSpan);
                Composite rule = new Composite(parent, SWT.NONE);
                rule.setBackground(p.border());
                GridData rgd = new GridData(GridData.FILL_HORIZONTAL);
                rgd.horizontalSpan = horizontalSpan;
                rgd.heightHint = 1;
                rgd.verticalIndent = 4;
                rule.setLayoutData(rgd);
                i++;
                continue;
            }

            // Markdown table (| h1 | h2 | followed by | --- | --- |)
            if (trimmed.startsWith("|") && i + 1 < lines.length && isTableSeparator(lines[i + 1])) {
                flushProseBuffer(parent, proseBuf, p, horizontalSpan);
                List<String> tableLines = new ArrayList<>();
                while (i < lines.length && lines[i].trim().startsWith("|")) {
                    tableLines.add(lines[i].trim());
                    i++;
                }
                addTableCard(parent, tableLines, p, horizontalSpan);
                continue;
            }

            if (proseBuf.length() > 0) proseBuf.append('\n');
            proseBuf.append(line);
            i++;
        }
        flushProseBuffer(parent, proseBuf, p, horizontalSpan);
    }

    private static boolean isTableSeparator(String line) {
        String t = line.trim();
        return t.startsWith("|") && t.replaceAll("[\\s|:\\-]", "").isEmpty() && t.contains("-");
    }

    private static String[] splitTableRow(String row) {
        String trimmed = row.trim();
        if (trimmed.startsWith("|")) trimmed = trimmed.substring(1);
        if (trimmed.endsWith("|")) trimmed = trimmed.substring(0, trimmed.length() - 1);
        String[] cells = trimmed.split("\\|");
        for (int c = 0; c < cells.length; c++) cells[c] = cells[c].trim();
        return cells;
    }

    private static void addTableCard(Composite parent, List<String> tableLines, Palette p, int horizontalSpan) {
        if (tableLines.size() < 2) return;
        String[] headers = splitTableRow(tableLines.get(0));
        int cols = Math.max(1, headers.length);

        Composite frame = new Composite(parent, SWT.BORDER);
        frame.setBackground(p.codeBg());
        GridData fgd = new GridData(GridData.FILL_HORIZONTAL);
        fgd.horizontalSpan = horizontalSpan;
        fgd.verticalIndent = 3;
        frame.setLayoutData(fgd);
        GridLayout gl = new GridLayout(cols, false);
        gl.marginWidth = 0;
        gl.marginHeight = 0;
        gl.horizontalSpacing = 1;
        gl.verticalSpacing = 1;
        frame.setLayout(gl);

        for (int c = 0; c < cols; c++) {
            Label hdr = new Label(frame, SWT.WRAP);
            hdr.setText(c < headers.length ? headers[c].replaceAll("\\*\\*|`", "") : "");
            hdr.setFont(p.boldFont());
            hdr.setBackground(p.codeHeaderBg());
            hdr.setForeground(p.fgPrimary());
            GridData gd = new GridData(GridData.FILL_HORIZONTAL);
            hdr.setLayoutData(gd);
        }

        for (int r = 2; r < tableLines.size(); r++) {
            String[] row = splitTableRow(tableLines.get(r));
            for (int c = 0; c < cols; c++) {
                Label cell = new Label(frame, SWT.WRAP);
                cell.setText(c < row.length ? row[c].replaceAll("\\*\\*|`", "") : "");
                cell.setFont(p.smallFont());
                cell.setBackground(p.codeBg());
                cell.setForeground(p.fgPrimary());
                cell.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
            }
        }
    }

    private static void flushProseBuffer(Composite parent, StringBuilder proseBuf, Palette p, int horizontalSpan) {
        String rawProse = proseBuf.toString().trim();
        proseBuf.setLength(0);
        if (rawProse.isEmpty()) return;

        StringBuilder out = new StringBuilder();
        List<StyleRange> styles = new ArrayList<>();

        String[] lines = rawProse.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) out.append('\n');
            String line = lines[i];

            if (line.matches("^#{1,4}\\s+.*")) {
                String heading = line.replaceFirst("^#{1,4}\\s+", "");
                int start = out.length();
                appendInline(out, styles, heading, p);
                StyleRange sr = new StyleRange();
                sr.start = start;
                sr.length = out.length() - start;
                sr.font = p.boldFont();
                sr.foreground = p.fgPrimary();
                styles.add(sr);
                continue;
            }

            if (line.matches("^\\s*>\\s?.*")) {
                String quote = line.replaceFirst("^\\s*>\\s?", "▎ ");
                int start = out.length();
                appendInline(out, styles, quote, p);
                StyleRange sr = new StyleRange();
                sr.start = start;
                sr.length = out.length() - start;
                sr.foreground = p.fgMuted();
                sr.font = p.italicFont();
                styles.add(sr);
                continue;
            }

            if (line.matches("^\\s{2,}[-*]\\s+.*")) {
                String item = line.replaceFirst("^\\s*[-*]\\s+", "    ◦ ");
                appendInline(out, styles, item, p);
                continue;
            }

            if (line.matches("^\\s*[-*]\\s+.*")) {
                String item = line.replaceFirst("^\\s*[-*]\\s+", "• ");
                appendInline(out, styles, item, p);
                continue;
            }

            if (line.matches("^\\s*\\d+\\.\\s+.*")) {
                Matcher nm = Pattern.compile("^(\\s*\\d+\\.\\s+)(.*)$").matcher(line);
                if (nm.matches()) {
                    int start = out.length();
                    String prefix = nm.group(1);
                    out.append(prefix);
                    StyleRange sr = new StyleRange();
                    sr.start = start;
                    sr.length = prefix.length();
                    sr.font = p.boldFont();
                    sr.foreground = p.kwColor();
                    styles.add(sr);
                    appendInline(out, styles, nm.group(2), p);
                    continue;
                }
            }

            appendInline(out, styles, line, p);
        }

        StyledText st = new StyledText(parent, SWT.MULTI | SWT.WRAP | SWT.READ_ONLY);
        st.setText(out.toString());
        st.setBackground(p.cardBg());
        st.setForeground(p.fgPrimary());
        st.setFont(p.normalFont());
        st.setEditable(false);
        st.setCaret(null);
        for (StyleRange sr : styles) {
            if (sr.start >= 0 && sr.length > 0 && sr.start + sr.length <= st.getCharCount()) {
                st.setStyleRange(sr);
            }
        }
        GridData gd = new GridData(GridData.FILL_HORIZONTAL);
        gd.horizontalSpan = horizontalSpan;
        st.setLayoutData(gd);
    }

    private static void appendInline(StringBuilder out, List<StyleRange> styles, String line, Palette p) {
        Matcher m = INLINE_TOKEN.matcher(line);
        int idx = 0;
        while (m.find()) {
            if (m.start() > idx) {
                out.append(line, idx, m.start());
            }
            String token = m.group(1);
            int start = out.length();
            if (token.startsWith("[") && token.contains("](") && token.endsWith(")")) {
                Matcher lm = LINK_TOKEN.matcher(token);
                if (lm.matches()) {
                    String label = lm.group(1);
                    out.append(label);
                    StyleRange sr = new StyleRange();
                    sr.start = start;
                    sr.length = label.length();
                    sr.foreground = p.kwColor();
                    sr.underline = true;
                    styles.add(sr);
                } else {
                    out.append(token);
                }
            } else if (token.startsWith("**`") && token.endsWith("`**")) {
                String inner = token.substring(3, token.length() - 3);
                out.append(inner);
                StyleRange sr = new StyleRange();
                sr.start = start;
                sr.length = inner.length();
                sr.font = p.monoFont();
                sr.fontStyle = SWT.BOLD;
                sr.background = p.codeBg();
                sr.foreground = p.kwColor();
                styles.add(sr);
            } else if (token.startsWith("**") && token.endsWith("**")) {
                String inner = token.substring(2, token.length() - 2);
                // Strip nested backticks inside bold if any
                if (inner.contains("`")) {
                    appendInline(out, styles, inner, p);
                    StyleRange boldOverlay = new StyleRange();
                    boldOverlay.start = start;
                    boldOverlay.length = out.length() - start;
                    boldOverlay.font = p.boldFont();
                    boldOverlay.foreground = p.fgPrimary();
                    styles.add(boldOverlay);
                } else {
                    out.append(inner);
                    StyleRange sr = new StyleRange();
                    sr.start = start;
                    sr.length = inner.length();
                    sr.font = p.boldFont();
                    sr.foreground = p.fgPrimary();
                    styles.add(sr);
                }
            } else if (token.startsWith("`") && token.endsWith("`")) {
                String inner = token.substring(1, token.length() - 1);
                out.append(inner);
                StyleRange sr = new StyleRange();
                sr.start = start;
                sr.length = inner.length();
                sr.font = p.monoFont();
                sr.background = p.codeBg();
                sr.foreground = p.kwColor();
                styles.add(sr);
            } else if (token.startsWith("*") && token.endsWith("*")) {
                String inner = token.substring(1, token.length() - 1);
                out.append(inner);
                StyleRange sr = new StyleRange();
                sr.start = start;
                sr.length = inner.length();
                sr.font = p.italicFont();
                sr.foreground = p.fgPrimary();
                styles.add(sr);
            }
            idx = m.end();
        }
        if (idx < line.length()) {
            out.append(line.substring(idx));
        }
    }

    private static void addCodeCard(
            Composite parent,
            String lang,
            String code,
            Palette p,
            int horizontalSpan,
            Runnable onCopyNote,
            java.util.function.Consumer<String> onApplyCode
    ) {
        Composite frame = new Composite(parent, SWT.NONE);
        frame.setBackground(p.cardBg());
        GridData fgd = new GridData(GridData.FILL_HORIZONTAL);
        fgd.horizontalSpan = horizontalSpan;
        fgd.verticalIndent = 4;
        frame.setLayoutData(fgd);
        GridLayout fl = new GridLayout(1, false);
        fl.marginWidth = 1;
        fl.marginHeight = 1;
        fl.verticalSpacing = 0;
        frame.setLayout(fl);
        frame.addListener(SWT.Paint, e -> {
            GC gc = e.gc;
            gc.setAntialias(SWT.ON);
            Point sz = frame.getSize();
            gc.setBackground(p.codeBg());
            gc.fillRoundRectangle(0, 0, sz.x - 1, sz.y - 1, 8, 8);
            gc.setForeground(p.border());
            gc.drawRoundRectangle(0, 0, sz.x - 1, sz.y - 1, 8, 8);
        });

        Composite header = new Composite(frame, SWT.NONE);
        header.setBackground(p.codeHeaderBg());
        header.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        GridLayout hl = new GridLayout(onApplyCode != null ? 3 : 2, false);
        hl.marginWidth = 10;
        hl.marginHeight = 5;
        hl.horizontalSpacing = 5;
        header.setLayout(hl);

        Label langLbl = new Label(header, SWT.NONE);
        langLbl.setText(lang);
        langLbl.setFont(p.smallFont());
        langLbl.setBackground(p.codeHeaderBg());
        langLbl.setForeground(p.fgMuted());
        langLbl.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));

        if (onApplyCode != null) {
            Canvas applyPill = new Canvas(header, SWT.DOUBLE_BUFFERED);
            final boolean[] applyHover = {false};
            applyPill.setCursor(Display.getDefault().getSystemCursor(SWT.CURSOR_HAND));
            applyPill.setLayoutData(new GridData(54, 21));
            applyPill.addListener(SWT.Paint, e -> {
                GC gc = e.gc;
                gc.setAntialias(SWT.ON);
                gc.setFont(p.smallFont());
                Point sz = applyPill.getSize();
                gc.setBackground(p.codeHeaderBg());
                gc.fillRectangle(0, 0, sz.x, sz.y);
                gc.setBackground(applyHover[0] ? p.hoverBg() : p.codeBg());
                gc.fillRoundRectangle(0, 0, sz.x - 1, sz.y - 1, 6, 6);
                gc.setForeground(p.kwColor());
                gc.drawRoundRectangle(0, 0, sz.x - 1, sz.y - 1, 6, 6);
                gc.setForeground(p.kwColor());
                Point te = gc.textExtent("Apply");
                gc.drawText("Apply", (sz.x - te.x) / 2, (sz.y - te.y) / 2, true);
            });
            applyPill.addListener(SWT.MouseEnter, e -> { applyHover[0] = true; applyPill.redraw(); });
            applyPill.addListener(SWT.MouseExit, e -> { applyHover[0] = false; applyPill.redraw(); });
            applyPill.addListener(SWT.MouseUp, e -> {
                if (e.button == 1) onApplyCode.accept(code);
            });
        }

        // Sleek rounded pill Copy button (matches rest of UI)
        Canvas copyPill = new Canvas(header, SWT.DOUBLE_BUFFERED);
        final String[] labelRef = {"Copy"};
        final boolean[] hover = {false};
        copyPill.setCursor(Display.getDefault().getSystemCursor(SWT.CURSOR_HAND));
        copyPill.setLayoutData(new GridData(54, 21));
        copyPill.addListener(SWT.Paint, e -> {
            GC gc = e.gc;
            gc.setAntialias(SWT.ON);
            gc.setFont(p.smallFont());
            Point sz = copyPill.getSize();
            gc.setBackground(p.codeHeaderBg());
            gc.fillRectangle(0, 0, sz.x, sz.y);
            gc.setBackground(hover[0] ? p.hoverBg() : p.codeBg());
            gc.fillRoundRectangle(0, 0, sz.x - 1, sz.y - 1, 6, 6);
            gc.setForeground(p.border());
            gc.drawRoundRectangle(0, 0, sz.x - 1, sz.y - 1, 6, 6);
            gc.setForeground(p.fgPrimary());
            Point te = gc.textExtent(labelRef[0]);
            gc.drawText(labelRef[0], (sz.x - te.x) / 2, (sz.y - te.y) / 2, true);
        });
        copyPill.addListener(SWT.MouseEnter, e -> { hover[0] = true; copyPill.redraw(); });
        copyPill.addListener(SWT.MouseExit, e -> { hover[0] = false; copyPill.redraw(); });
        copyPill.addListener(SWT.MouseUp, e -> {
            if (e.button == 1) {
                Clipboard cb = new Clipboard(Display.getDefault());
                cb.setContents(new Object[]{code}, new Transfer[]{TextTransfer.getInstance()});
                cb.dispose();
                labelRef[0] = "Copied";
                copyPill.redraw();
                if (onCopyNote != null) onCopyNote.run();
            }
        });

        // Thin divider
        Composite div = new Composite(frame, SWT.NONE);
        div.setBackground(p.border());
        GridData dgd = new GridData(GridData.FILL_HORIZONTAL);
        dgd.heightHint = 1;
        div.setLayoutData(dgd);

        // Clean wrapped monospace code block (NO ugly oversized horizontal scrollbar strip)
        StyledText codeText = new StyledText(frame, SWT.MULTI | SWT.WRAP | SWT.READ_ONLY);
        codeText.setText(code);
        codeText.setFont(p.monoFont());
        codeText.setBackground(p.codeBg());
        codeText.setForeground(p.fgPrimary());
        codeText.setEditable(false);
        codeText.setCaret(null);
        codeText.setMargins(10, 8, 10, 8);
        codeText.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));

        if (lang.contains("ABAP") || lang.contains("CDS") || lang.contains("SQL") || lang.contains("BDEF")) {
            highlightAbap(codeText, code, p);
        }
    }

    private static void highlightAbap(StyledText st, String code, Palette p) {
        int offset = 0;
        for (String line : code.split("\\r?\\n", -1)) {
            String trimmed = line.trim();
            if (trimmed.startsWith("*") || trimmed.startsWith("\"")) {
                st.setStyleRange(new StyleRange(offset, line.length(), p.commentColor(), null));
                offset += line.length() + 1;
                continue;
            }
            Matcher wm = WORD.matcher(line);
            while (wm.find()) {
                if (ABAP_KEYWORDS.contains(wm.group(1).toUpperCase())) {
                    st.setStyleRange(new StyleRange(offset + wm.start(), wm.end() - wm.start(), p.kwColor(), null, SWT.BOLD));
                }
            }
            boolean inStr = false;
            int strStart = -1;
            for (int i = 0; i < line.length(); i++) {
                char c = line.charAt(i);
                if (c == '\'' && !inStr) {
                    inStr = true;
                    strStart = i;
                } else if (c == '\'' && inStr) {
                    inStr = false;
                    st.setStyleRange(new StyleRange(offset + strStart, i - strStart + 1, p.strColor(), null));
                } else if (c == '"' && !inStr) {
                    st.setStyleRange(new StyleRange(offset + i, line.length() - i, p.commentColor(), null));
                    break;
                }
            }
            offset += line.length() + 1;
        }
    }
}
