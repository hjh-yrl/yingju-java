package com.yingju.util;

import java.io.ByteArrayOutputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 极简 .docx 生成（B5 批，script/template 用）：
 * 以最小 OOXML（[Content_Types].xml + _rels/.rels + word/document.xml）打包段落文本，
 * Word/WPS 均可打开；内容与线上 buildScriptTemplateDocx 一致：标题 + 格式规则 + 2 集示例。
 */
public final class DocxTemplate {

    private DocxTemplate() {
    }

    public static byte[] build() {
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
        parts.put("word/document.xml", documentXml());
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (ZipOutputStream zos = new ZipOutputStream(bos)) {
                for (Map.Entry<String, String> e : parts.entrySet()) {
                    zos.putNextEntry(new ZipEntry(e.getKey()));
                    zos.write(e.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    zos.closeEntry();
                }
            }
            return bos.toByteArray();
        } catch (Exception e) {
            throw new RuntimeException("生成模板失败", e);
        }
    }

    private static String documentXml() {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n")
                .append("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">")
                .append("<w:body>");
        p(sb, "映剧AI 剧本导入模板", true);
        p(sb, "按以下结构填写后，在「剧本管理 → 导入剧本」上传（支持 .docx / .md / .txt，≤5MB）", false);
        p(sb, "", false);
        p(sb, "格式规则", true);
        p(sb, "1. 「第N集」或「EP N」行首 → 新的一集（集号按 N 解析）", false);
        p(sb, "2. 「场景：xxx」行首 → 该集内新场景（场景号集内自增）", false);
        p(sb, "3. 「人物名：台词」→ 对白条目（归属当前场景）", false);
        p(sb, "4. 「（旁白）内容」行首 → 旁白条目", false);
        p(sb, "5. 其余未识别行 → 归入\"未分类\"（预览可见，导入时保留到场景内容）", false);
        p(sb, "6. 可选标记：「人物：张三、李四」「道具：手机」出现在场景行下时自动提取角色/道具", false);
        p(sb, "", false);
        p(sb, "示例剧本（可直接修改使用）", true);
        p(sb, "第1集 雨夜重逢", true);
        p(sb, "场景：雨夜城市街头，霓虹灯闪烁，林小雨撑伞快步走过", false);
        p(sb, "人物：林小雨", false);
        p(sb, "（旁白）三年后的重逢，谁也没想到会是在这样一个雨夜。", false);
        p(sb, "林小雨：是你？你怎么会在这里……", false);
        p(sb, "陈默：我一直都在，只是你从来没有回头。", false);
        p(sb, "场景：街角咖啡店内，暖黄灯光，两人对坐无言", false);
        p(sb, "道具：一杯已经凉掉的拿铁", false);
        p(sb, "第2集 隐瞒的真相", true);
        p(sb, "场景：医院走廊，深夜，惨白的灯光", false);
        p(sb, "林小雨：病历上的名字……为什么是他？", false);
        p(sb, "陈默：因为那个人，是我爸。", false);
        sb.append("</w:body></w:document>");
        return sb.toString();
    }

    private static void p(StringBuilder sb, String text, boolean bold) {
        sb.append("<w:p>");
        if (bold) {
            sb.append("<w:pPr><w:pStyle w:val=\"Heading1\"/></w:pPr>");
        }
        sb.append("<w:r><w:t xml:space=\"preserve\">")
                .append(escape(text))
                .append("</w:t></w:r></w:p>");
    }

    private static String escape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }
}
