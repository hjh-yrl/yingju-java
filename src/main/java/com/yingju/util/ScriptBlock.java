package com.yingju.util;

/**
 * [v274] 剧本导出的中间表示 —— docx 与 pdf 两个 writer 共用这一套「行」模型，
 * 保证两种格式的内容与顺序完全一致（否则用户会发现导出的 Word 和 PDF 对不上）。
 *
 * @param kind 行类型，决定字号/加粗/缩进
 * @param text 纯文本（不含换行，台词里的换行已在装配阶段压成单行）
 */
public record ScriptBlock(Kind kind, String text) {

    public enum Kind {
        /** 文档主标题（项目名），居中大字 */
        TITLE,
        /** 集标题「第N集 标题」，加粗 */
        EPISODE,
        /** 场景标题「场景：xxx」，加粗 */
        SCENE,
        /** 信息行「人物：…」「道具：…」 */
        META,
        /** 对白「角色：台词」 */
        DIALOGUE,
        /** 旁白「（旁白）…」，斜体 */
        NARRATION,
        /** 空行 */
        BLANK
    }

    public static ScriptBlock of(Kind kind, String text) {
        return new ScriptBlock(kind, text == null ? "" : text);
    }

    public static ScriptBlock blank() {
        return new ScriptBlock(Kind.BLANK, "");
    }
}
