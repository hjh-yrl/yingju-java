package com.yingju.util;

import com.yingju.util.ScriptBlock.Kind;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * [v274] 剧本导出 Word（.docx）—— 手写最小 OOXML，不引 POI（一个 8MB 的依赖只为拼几段文字不值）。
 *
 * <p>与已有的 {@link DocxTemplate}（导入模板，只有「一行粗体/一行普通」两档）不同，
 * 这里需要分档字号、中文字体、A4 页面与页边距，所以单开一个类，模板那个不动。
 *
 * <p>⚠️ 中文字体必须显式写 {@code w:rFonts w:eastAsia}：只写 w:ascii 的话，Word 会给中文
 * 套一个默认宋体/等线，字号看着对但字重和行高都会跑偏（实测同一份文档两种打开方式观感不同）。
 */
public final class ScriptDocxWriter {

    /** Word 里的中文字体名。Windows 的 Word / WPS 都有；Mac 缺失时 Word 会自动回退，不会乱码。 */
    private static final String EAST_ASIA_FONT = "微软雅黑";
    private static final String LATIN_FONT = "Microsoft YaHei";

    private ScriptDocxWriter() {
    }

    public static byte[] write(List<ScriptBlock> blocks) {
        Map<String, String> parts = new LinkedHashMap<>();
        parts.put("[Content_Types].xml",
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                        + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                        + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                        + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                        + "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>"
                        + "</Types>");
        parts.put("_rels/.rels",
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                        + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                        + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/>"
                        + "</Relationships>");
        parts.put("word/document.xml", documentXml(blocks));

        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (ZipOutputStream zos = new ZipOutputStream(bos)) {
                for (Map.Entry<String, String> e : parts.entrySet()) {
                    zos.putNextEntry(new ZipEntry(e.getKey()));
                    zos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                    zos.closeEntry();
                }
            }
            return bos.toByteArray();
        } catch (Exception e) {
            throw new IllegalStateException("生成剧本 Word 失败", e);
        }
    }

    private static String documentXml(List<ScriptBlock> blocks) {
        StringBuilder sb = new StringBuilder(8192);
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n")
                .append("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">")
                .append("<w:body>");
        for (ScriptBlock b : blocks) {
            paragraph(sb, b);
        }
        /* A4：11906 x 16838 twips；上下 2cm(1134)，左右 2.5cm(1418) */
        sb.append("<w:sectPr>")
                .append("<w:pgSz w:w=\"11906\" w:h=\"16838\"/>")
                .append("<w:pgMar w:top=\"1134\" w:right=\"1418\" w:bottom=\"1134\" w:left=\"1418\"")
                .append(" w:header=\"851\" w:footer=\"992\" w:gutter=\"0\"/>")
                .append("</w:sectPr>");
        sb.append("</w:body></w:document>");
        return sb.toString();
    }

    private static void paragraph(StringBuilder sb, ScriptBlock b) {
        Kind kind = b.kind();
        String text = b.text() == null ? "" : b.text();

        int halfPt = switch (kind) {
            case TITLE -> 36;       // 18pt
            case EPISODE -> 28;     // 14pt
            case SCENE -> 24;       // 12pt
            case META -> 21;        // 10.5pt
            default -> 22;          // 11pt 正文/对白/旁白
        };
        boolean bold = kind == Kind.TITLE || kind == Kind.EPISODE || kind == Kind.SCENE;
        boolean italic = kind == Kind.NARRATION;

        sb.append("<w:p><w:pPr>");
        if (kind == Kind.TITLE) {
            sb.append("<w:jc w:val=\"center\"/>");
        }
        /* 段前段后（twips，1pt = 20twips）：集/场景之间留白，正文紧凑 */
        int before = switch (kind) {
            case TITLE -> 0;
            case EPISODE -> 240;
            case SCENE -> 180;
            case BLANK -> 0;
            default -> 40;
        };
        int after = switch (kind) {
            case TITLE -> 240;
            case EPISODE -> 120;
            case SCENE -> 80;
            default -> 40;
        };
        sb.append("<w:spacing w:before=\"").append(before).append("\" w:after=\"").append(after)
                .append("\" w:line=\"300\" w:lineRule=\"auto\"/>");
        sb.append("</w:pPr>");

        if (kind == Kind.BLANK || text.isEmpty()) {
            sb.append("</w:p>");
            return;
        }

        sb.append("<w:r><w:rPr>")
                .append("<w:rFonts w:ascii=\"").append(LATIN_FONT).append("\" w:hAnsi=\"").append(LATIN_FONT)
                .append("\" w:eastAsia=\"").append(EAST_ASIA_FONT).append("\" w:cs=\"").append(LATIN_FONT).append("\"/>");
        if (bold) {
            sb.append("<w:b/><w:bCs/>");
        }
        if (italic) {
            sb.append("<w:i/><w:iCs/>");
        }
        sb.append("<w:sz w:val=\"").append(halfPt).append("\"/>")
                .append("<w:szCs w:val=\"").append(halfPt).append("\"/>")
                .append("</w:rPr>")
                .append("<w:t xml:space=\"preserve\">").append(escape(text)).append("</w:t></w:r></w:p>");
    }

    /**
     * XML 转义 + 剔除 XML 1.0 非法控制字符。
     * 剧本正文里偶尔会带 0x0B/0x1F 这类从别处粘贴进来的控制符，
     * Word 打开会直接报「文件已损坏」而不是忽略 —— 必须在写之前清掉。
     */
    static String escape(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&apos;");
                default -> {
                    if (c == '\t') {
                        out.append(c);
                    } else if (c < 0x20) {
                        /* XML 1.0 不允许的控制字符，直接丢弃 */
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }
}
