package com.yingju.service.figure;

import com.yingju.service.PromptTemplateService;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * [v308] 形象换装-提示词装配。
 *
 * <p><b>核心机制：图序即语义。</b>下发给上游的是 {@code [原照片, 单品1, 单品2, ...]}，
 * 模型只能靠「第几张图」来区分「本人」和「要穿的东西」。所以：
 * <ul>
 *   <li>原照片**永远排第 1 张**，提示词里称「图1」；</li>
 *   <li>单品按 {@link #SLOT_ORDER} 的固定顺序追加（服饰 → 发型 → 鞋子），
 *       提示词里的图号必须与追加顺序**逐一对上**，不能各写各的。</li>
 * </ul>
 * 顺序一旦错位，最常见的结果是「把单品图里的人脸贴到原照片上」——看起来像换脸而不是换装。
 *
 * <p><b>三个类目各一个独立节点码</b>（v192 铁律：同一阶段 N 种语义必须 N 个独立节点码）。
 * 不复用 {@code asset_reverse_*}：那三条问的是「把身上的件抠成单品图」，方向相反。
 */
@Service
public class FigurePromptService {

    /** 单品槽位固定顺序，必须与 {@link FigureDressService#buildRefs} 的追加顺序一致 */
    public static final List<String> SLOT_ORDER = List.of("服饰", "发型", "鞋子");

    private static final String DRESS_OUTFIT_DEFAULT =
            "把图1这个人的衣服换成{{ref}}里的那件服装。"
            + "服装的版型、长度、领口、袖型、颜色、花纹、材质与所有细节必须与{{ref}}一致，"
            + "并按真实的人体结构穿在身上：有自然的褶皱、垂坠、贴合与遮挡关系，肩线与袖口位置合理。";

    private static final String DRESS_HAIR_DEFAULT =
            "把图1这个人的发型换成{{ref}}里的发型。"
            + "发型的长度、卷直、刘海、发色、分缝与层次必须与{{ref}}一致，"
            + "发丝要有真实的光影与蓬松度，发际线与额头、鬓角、耳后的衔接要自然。";

    private static final String DRESS_SHOES_DEFAULT =
            "把图1这个人脚上的鞋换成{{ref}}里的那双鞋。"
            + "鞋型、鞋跟高度、鞋面材质、颜色、鞋带与装饰必须与{{ref}}一致，"
            + "并自然贴合脚部与地面，左右两只都要正确；若原照片里脚部被裁掉或被遮挡，"
            + "则该区域保持原样，**不要凭空补画脚或腿**。";

    /** 收尾约束：三个类目共用，避免各写一遍还不一致 */
    private static final String INVARIANT =
            "\n【必须保持不变】图1这个人的脸（五官、肤色、脸型、表情、年龄感）、性别、体型、姿势、手部动作、"
            + "背景与场景、光线方向与色温、镜头角度、画幅比例与人物在画面中的位置。"
            + "\n【禁止】不得换人、不得改变或美化脸、不得磨皮换脸、不得改变背景与姿势、"
            + "不得添加文字、水印、边框、贴纸、拼图或多视图排版。"
            + "\n【输出】一张真实照片质感的成品图，清晰度不低于图1，人物与服装之间不能有拼接感、白边或贴纸感。";

    private final PromptTemplateService templates;

    public FigurePromptService(PromptTemplateService templates) {
        this.templates = templates;
    }

    /** 取某个类目的换装指令（后台配了启用模板就用模板，否则用内置文案） */
    public String slotInstruction(String category, String refLabel) {
        String node;
        String def;
        switch (category == null ? "" : category) {
            case "服饰" -> {
                node = PromptTemplateService.NODE_FIGURE_DRESS_OUTFIT;
                def = DRESS_OUTFIT_DEFAULT;
            }
            case "发型" -> {
                node = PromptTemplateService.NODE_FIGURE_DRESS_HAIR;
                def = DRESS_HAIR_DEFAULT;
            }
            case "鞋子" -> {
                node = PromptTemplateService.NODE_FIGURE_DRESS_SHOES;
                def = DRESS_SHOES_DEFAULT;
            }
            default -> throw new IllegalArgumentException("不支持的换装类目：" + category);
        }
        String tpl = templates.applyOrDefault(node, def, Map.of());
        /* 图号用占位符替换而不是在模板里写死「图2」：只换服饰时它是图2，
           同时换三类时鞋子就是图4 —— 模板作者不可能预知组合。 */
        return tpl.replace("{{ref}}", refLabel);
    }

    /**
     * 拼装整条提示词。
     *
     * @param slots 与下发图序一致的槽位（不含图1原照片），
     *              元素为 {@code [类目, 图号标签]}，例如 {@code ["服饰","图2"], ["鞋子","图3"]}
     */
    public String compose(List<String[]> slots) {
        StringBuilder sb = new StringBuilder();
        sb.append("以图1的人物照片为底图，只做以下局部替换，其余一切保持不变。\n");
        List<String> lines = new ArrayList<>();
        for (String[] s : slots) {
            lines.add("- " + slotInstruction(s[0], s[1]));
        }
        sb.append(String.join("\n", lines));
        sb.append(INVARIANT);
        return sb.toString();
    }
}
