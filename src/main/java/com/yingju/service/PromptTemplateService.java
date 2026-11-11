package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.PromptTemplate;
import com.yingju.mapper.PromptTemplateMapper;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;

/** [v78] 任务提示词模板：admin 后台 CRUD + 生成链路渲染（render）。
 *  [v79] 按资产类型拆节点：asset_character/asset_location/asset_prop（旧 image 兼容回退）；
 *  purpose 双用途：generate=生成拼接模板、expand=提示词提取输出格式模板。
 *  render(node, vars)：取该节点首个启用模板，替换 {kind}{name}{enName}{content}{style} 占位符；
 *  无启用模板时返回 null，调用方回退内置拼接（保持旧行为）。 */
@Service
public class PromptTemplateService {

    private static final Logger log = LoggerFactory.getLogger(PromptTemplateService.class);

    private final PromptTemplateMapper mapper;

    public PromptTemplateService(PromptTemplateMapper mapper) {
        this.mapper = mapper;
    }

    /** [v79] 资产类型(kind) -> 模板节点 */
    public static String kindToNode(String kind) {
        if (kind == null || kind.isBlank()) {
            return "asset_prop";
        }
        return switch (kind) {
            case "character", "人物" -> "asset_character";
            case "location", "场地" -> "asset_location";
            default -> "asset_prop";
        };
    }

    /* ================= [v174-需求9] 任务级提示词节点 =================
     * 用户需求：「整理现在系统所有用到提示词生成的东西，模板化的东西都提取到后台任务管理提示词」。
     * 原先后台只能配「资产图像提示词」（asset_character/location/prop + image），
     * 而**真正决定内容质量的**这些任务级提示词全部硬编码在 Java 里（剧本/分镜/镜头/拆解/优化…），
     * 现统一抽成模板：每个 node 一条 generate 模板，用 {占位符} 注入动态内容，
     * 调用点一律走 {@link #applyOrDefault}（有启用模板用模板，否则回退内置文案，行为不变）。 */
    /** 剧本：大纲 / 逐集生成 */
    public static final String NODE_SCRIPT_GENERATE = "script_generate";
    /** 剧本：角色小传（通读剧本写人物描述 + 立绘提示词） */
    public static final String NODE_SCRIPT_CHARACTER = "script_character";
    /** 剧本：单集重写 */
    public static final String NODE_SCRIPT_REWRITE = "script_rewrite";
    /** 分镜脚本生成（剧本 → 分镜） */
    public static final String NODE_STORYBOARD = "storyboard";
    /** 分镜镜头生成（分镜 → 镜头） */
    public static final String NODE_LENS = "lens_generate";
    /** 视频拆解：视觉理解指令（JSON schema 必须与解析代码对齐） */
    public static final String NODE_VIDEO_REVERSE = "video_reverse";
    /** 提示词提取：分镜视频提示词的固定骨架 */
    public static final String NODE_PROMPT_EXPAND = "prompt_expand";
    /** 提示词优化（LLM 精炼既有提示词） */
    public static final String NODE_PROMPT_OPTIMIZE = "prompt_optimize";
    /** 视频提示词的「风格层兜底 + 固定尾段」 */
    public static final String NODE_STYLE_LAYER = "style_layer";
    /** 资产提示词提取：批量富化的指令外壳 */
    public static final String NODE_ASSET_EXTRACT = "asset_extract";

    /* [v228] 造型反推：「看图 → 反推出单品图」三个类目各一个独立节点。
       为什么不复用 asset_prop / asset_character：`applyOrDefault` 的语义是「库里有启用模板就整体替换内置文案」，
       而 asset_* 那三条是给「整张资产图」写的（要求全身/海报/图上名称文字），套到「只画一件衣服」上会互相打架。
       复用 = 把新 prompt 的生死交给后台一张表（v192 铁律），所以各给独立节点码。 */
    /** 造型反推：服饰单品图 */
    public static final String NODE_ASSET_REVERSE_OUTFIT = "asset_reverse_outfit";
    /** 造型反推：发型单品图 */
    public static final String NODE_ASSET_REVERSE_HAIR = "asset_reverse_hair";
    /** 造型反推：鞋子单品图 */
    public static final String NODE_ASSET_REVERSE_SHOES = "asset_reverse_shoes";

    /* [v308] 形象换装：三个类目各一个**独立**节点码（同样遵守 v192 铁律）。
       不复用上面的 asset_reverse_* ：那三条问的是「把身上这件**抠出来做成单品图**」，
       这里问的是「把单品**穿回照片里这个人身上**」——方向相反，共用节点会互相覆盖内置文案。 */
    /** 形象换装：换服饰 */
    public static final String NODE_FIGURE_DRESS_OUTFIT = "figure_dress_outfit";
    /** 形象换装：换发型 */
    public static final String NODE_FIGURE_DRESS_HAIR = "figure_dress_hair";
    /** 形象换装：换鞋子 */
    public static final String NODE_FIGURE_DRESS_SHOES = "figure_dress_shoes";

    /* [v268] 跳舞复刻：两个档位各一个**独立**节点码。
       为什么不共用一个节点再靠占位符切分支：`applyOrDefault` 的语义是「库里有启用模板就整体替换内置文案」，
       共用一个节点 = 用户在后台改「标准」会连「增强」一起改掉，两个档位就没区别了（v192 铁律：
       同一阶段 N 种语义必须 N 个独立节点码）。与口播 `narration_prompt_15/30` 同一口径。 */
    /** 跳舞复刻：标准模式提示词 */
    public static final String NODE_REPLICA_PROMPT_STANDARD = "replica_prompt_standard";
    /** 跳舞复刻：增强模式提示词 */
    public static final String NODE_REPLICA_PROMPT_ENHANCE = "replica_prompt_enhance";

    /**
     * [v271] 合法的节点码全集 —— skill 库绑定节点时必须落在这个集合里。
     *
     * <p>🔴 为什么要有这个校验：外部导入的 skill 如果把 node 写成中文「分镜生成」，
     * 保存能成功、列表也看得见、开关也打得开，**但永远不会被渲染到**。
     * 用户会以为启用了，实际一个字都没生效 —— 这种「静默不生效」比报错难查十倍。
     * 所以宁可导入时就拒收，也不要让它带着错值入库。
     *
     * <p>🔴 节点码分散在两处：本类（资产/剧本/分镜/提示词）+ {@code ScriptWorkflowService}
     * （剧本五阶段）。**漏掉后一半，五阶段节点会被判成非法** —— 这个集合必须两边都覆盖，
     * 新增节点时两边都要来加一次。
     */
    public static java.util.Set<String> allNodes() {
        return java.util.Set.of(
                /* 本类 */
                NODE_SCRIPT_GENERATE, NODE_SCRIPT_CHARACTER, NODE_SCRIPT_REWRITE,
                NODE_STORYBOARD, NODE_LENS,
                NODE_VIDEO_REVERSE, NODE_PROMPT_EXPAND, NODE_PROMPT_OPTIMIZE, NODE_STYLE_LAYER,
                NODE_ASSET_EXTRACT,
                NODE_ASSET_REVERSE_OUTFIT, NODE_ASSET_REVERSE_HAIR, NODE_ASSET_REVERSE_SHOES,
                NODE_FIGURE_DRESS_OUTFIT, NODE_FIGURE_DRESS_HAIR, NODE_FIGURE_DRESS_SHOES,
                NODE_REPLICA_PROMPT_STANDARD, NODE_REPLICA_PROMPT_ENHANCE,
                /* [v271] ScriptWorkflowService 里的五阶段 + 角色描绘 */
                com.yingju.service.workflow.ScriptWorkflowService.NODE_BRAINSTORM,
                com.yingju.service.workflow.ScriptWorkflowService.NODE_OUTLINE,
                com.yingju.service.workflow.ScriptWorkflowService.NODE_BEAT_SHEET,
                com.yingju.service.workflow.ScriptWorkflowService.NODE_DRAFT,
                com.yingju.service.workflow.ScriptWorkflowService.NODE_POLISH,
                com.yingju.service.workflow.ScriptWorkflowService.NODE_CAST_PROFILE,
                com.yingju.service.workflow.ScriptWorkflowService.NODE_CAST_PROFILE_EXTRA);
    }

    /* ================= admin CRUD ================= */

    /** 列表：全部节点（可按 node / purpose 过滤），按 node + sort_no 排序 */
    public Dtos.PromptTemplateListResp list(String node, String purpose) {
        LambdaQueryWrapper<PromptTemplate> qw = new LambdaQueryWrapper<PromptTemplate>()
                .orderByAsc(PromptTemplate::getNode)
                .orderByAsc(PromptTemplate::getPurpose)
                .orderByAsc(PromptTemplate::getSortNo)
                .orderByDesc(PromptTemplate::getCreatedAt);
        if (node != null && !node.trim().isEmpty()) {
            qw.eq(PromptTemplate::getNode, node.trim());
        }
        if (purpose != null && !purpose.trim().isEmpty()) {
            qw.eq(PromptTemplate::getPurpose, purpose.trim());
        }
        List<Dtos.PromptTemplateDto> out = new ArrayList<>();
        for (PromptTemplate t : mapper.selectList(qw)) {
            out.add(toDto(t));
        }
        return new Dtos.PromptTemplateListResp(out);
    }

    /** 新增模板：node/name/template 必填，purpose 缺省 generate */
    public Dtos.PromptTemplateDto create(Dtos.PromptTemplateSaveReq req) {
        String node = req == null || req.node() == null ? "" : req.node().trim();
        String purpose = req == null || req.purpose() == null || req.purpose().isBlank() ? "generate" : req.purpose().trim();
        String name = req == null || req.name() == null ? "" : req.name().trim();
        String template = req == null || req.template() == null ? "" : req.template().trim();
        if (node.isEmpty()) {
            throw ApiException.badRequest("请选择任务节点");
        }
        if (name.isEmpty()) {
            throw ApiException.badRequest("请填写模板名称");
        }
        if (template.isEmpty()) {
            throw ApiException.badRequest("请填写模板内容");
        }
        PromptTemplate t = new PromptTemplate();
        t.setId(Secure.uuid());
        t.setNode(node);
        t.setPurpose(purpose);
        t.setName(name);
        t.setTemplate(template);
        t.setEnabled(req.enabled() == null ? 1 : (req.enabled() == 1 ? 1 : 0));
        t.setSortNo(req.sortNo() == null ? 0 : req.sortNo());
        Date now = new Date();
        t.setCreatedAt(now);
        t.setUpdatedAt(now);
        mapper.insert(t);
        return toDto(t);
    }

    /** 更新模板：按 id 全量更新字段 */
    public Dtos.PromptTemplateDto update(String id, Dtos.PromptTemplateSaveReq req) {
        PromptTemplate t = mapper.selectById(id);
        if (t == null) {
            throw ApiException.notFound("模板不存在");
        }
        String node = req == null || req.node() == null ? "" : req.node().trim();
        String purpose = req == null || req.purpose() == null || req.purpose().isBlank() ? "generate" : req.purpose().trim();
        String name = req == null || req.name() == null ? "" : req.name().trim();
        String template = req == null || req.template() == null ? "" : req.template().trim();
        if (node.isEmpty()) {
            throw ApiException.badRequest("请选择任务节点");
        }
        if (name.isEmpty()) {
            throw ApiException.badRequest("请填写模板名称");
        }
        if (template.isEmpty()) {
            throw ApiException.badRequest("请填写模板内容");
        }
        t.setNode(node);
        t.setPurpose(purpose);
        t.setName(name);
        t.setTemplate(template);
        t.setEnabled(req.enabled() == null ? t.getEnabled() : (req.enabled() == 1 ? 1 : 0));
        t.setSortNo(req.sortNo() == null ? t.getSortNo() : req.sortNo());
        t.setUpdatedAt(new Date());
        mapper.updateById(t);
        return toDto(t);
    }

    /** 删除模板 */
    public Dtos.TnVoidResp delete(String id) {
        PromptTemplate t = mapper.selectById(id);
        if (t == null) {
            throw ApiException.notFound("模板不存在");
        }
        mapper.deleteById(id);
        return new Dtos.TnVoidResp(true, 1);
    }

    /* ================= 生成链路渲染 ================= */

    /**
     * 按节点渲染模板。vars: kind（人物/场地/道具）、name、enName、content、style（视觉风格定义，含前缀）。
     * 返回 null 表示该节点无启用模板（调用方回退内置拼接）。
     */
    public String render(String node, Vars vars) {
        return renderByPurpose(node, "generate", vars);
    }

    /**
     * [v79] 提示词提取的输出格式模板（expand purpose）。返回 null 表示无启用模板。
     *  vars 里 name/enName 用于替换「图像左上角名称文字」占位符。
     */
    public String renderExpand(String node, Vars vars) {
        return renderByPurpose(node, "expand", vars);
    }

    private String renderByPurpose(String node, String purpose, Vars vars) {
        try {
            List<PromptTemplate> rows = mapper.selectList(new LambdaQueryWrapper<PromptTemplate>()
                    /* [v174] 原默认值 "image"（旧节点）已下线，改为与 kindToNode 的兜底一致 */
                    .eq(PromptTemplate::getNode, node == null || node.isBlank() ? "asset_prop" : node)
                    .eq(PromptTemplate::getPurpose, purpose == null || purpose.isBlank() ? "generate" : purpose)
                    .eq(PromptTemplate::getEnabled, 1)
                    .orderByAsc(PromptTemplate::getSortNo)
                    .orderByAsc(PromptTemplate::getCreatedAt)
                    .last("limit 1"));
            if (rows.isEmpty()) {
                return null;
            }
            String tpl = rows.get(0).getTemplate();
            if (tpl == null || tpl.isBlank()) {
                return null;
            }
            String out = tpl;
            String content = nvl(vars == null ? "" : vars.content());
            /* [v80g] 用户 description 已是完整提示词（含固定段落关键词，如「请在图像左上角/多视图/比例协调」）
             *  → 原样透传用户内容 + 视觉风格，完全不再套生成模板（含 {name} 占位、固定尾部），
             *  避免「主造型」名称被模板替换、固定段落重复叠加。用户怎么写就怎么发给 AI。
             *  [v80k] 仅对 generate（生成拼接）生效：expand（提取输出格式）必须永远走模板骨架——
             *  提取的本质就是「把资产信息按模板格式输出」，description 无论是否含固定段都不能跳过模板。 */
            if (hasFixedTail(content) && !"expand".equalsIgnoreCase(purpose)) {
                String style = nvl(vars == null ? "" : vars.style());
                return style.isBlank() ? content : (content + style);
            }
            if (vars != null) {
                out = out.replace("{kind}", nvl(vars.kind()))
                        .replace("{name}", nvl(vars.name()))
                        .replace("{enName}", nvl(vars.enName()))
                        .replace("{content}", content)
                        .replace("{style}", nvl(vars.style()));
            }
            return out;
        } catch (Exception e) {
            log.warn("[prompt-template] render fail node={} purpose={} err={}", node, purpose, e.toString());
            return null;
        }
    }

    /** 渲染变量 */
    public record Vars(String kind, String name, String enName, String content, String style) {
        public Vars(String kind, String name, String content, String style) {
            this(kind, name, "", content, style);
        }
    }

    /* ================= [v174-需求9] 任务级提示词：通用渲染 ================= */

    /**
     * 通用模板渲染（任意 node、任意占位符）。
     *
     * <p>与 {@link #render} / {@link #renderExpand} 的区别：那两个是**资产图像提示词**专用
     * （固定 {kind}{name}{enName}{content}{style} 五个占位符 + hasFixedTail 特殊透传规则）；
     * 本方法服务**任务级提示词**（剧本 / 分镜 / 镜头 / 视频拆解理解指令 / 提示词提取优化 / 风格层），
     * 占位符由各调用点自行定义，因此按传入的 vars 逐个替换。
     *
     * <p>⚠️ 占位符写法是 `{key}`（花括号内只有单词字符）。模板里的 JSON 片段如 `{"shots":[...]}`
     * 不会被误替换（`{"` 不构成 `{key}`）。
     *
     * @return 渲染结果；该 node **没有启用模板**时返回 {@code null}（调用方回退内置文案，行为与改造前一致）
     */
    public String renderCustom(String node, Map<String, String> vars) {
        try {
            List<PromptTemplate> rows = mapper.selectList(new LambdaQueryWrapper<PromptTemplate>()
                    .eq(PromptTemplate::getNode, node)
                    .eq(PromptTemplate::getPurpose, "generate")
                    .eq(PromptTemplate::getEnabled, 1)
                    .orderByAsc(PromptTemplate::getSortNo)
                    .orderByAsc(PromptTemplate::getCreatedAt)
                    .last("limit 1"));
            if (rows.isEmpty() || rows.get(0).getTemplate() == null || rows.get(0).getTemplate().isBlank()) {
                return null;
            }
            String out = rows.get(0).getTemplate();
            if (vars != null) {
                for (Map.Entry<String, String> e : vars.entrySet()) {
                    out = out.replace("{" + e.getKey() + "}", nvl(e.getValue()));
                }
            }
            return out;
        } catch (Exception e) {
            log.warn("[prompt-template] renderCustom fail node={} err={}", node, e.toString());
            return null;
        }
    }

    /**
     * 「有后台模板就用模板渲染，否则用内置文案」—— 各调用点的统一接线口。
     *
     * <p>这样接线的意义：**改造前后行为完全一致**（默认模板就是内置文案的逐字搬运），
     * 用户改模板才改变输出；模板渲染异常/未启用时自动回退，不影响主流程。
     *
     * @param node        提示词节点（见 NODE_* 常量）
     * @param defaultText 内置文案（原硬编码 prompt）
     * @param vars        模板占位符 → 值
     */
    public String applyOrDefault(String node, String defaultText, Map<String, String> vars) {
        String t = renderCustom(node, vars);
        return (t == null || t.isBlank()) ? defaultText : t;
    }

    /* [v80g] 生成模板固定尾部去重：
     *  content（用户 description）若已含模板尾部固定段落关键词，说明用户填的是完整提示词 →
     *  hasFixedTail 命中后由 stripTailFromTemplate 把模板自带的尾部段落整段删掉，只保留用户原句。 */
    private static final String[] FIXED_TAIL_MARKS = {
            "请在图像左上角", "两行角色名称文字", "中文字号较大",
            "多视图", "比例协调", "纯白背景，无阴影无杂物", "正面全身站姿"
    };

    static boolean hasFixedTail(String content) {
        if (content == null || content.isBlank()) {
            return false;
        }
        for (String t : FIXED_TAIL_MARKS) {
            if (content.contains(t)) {
                return true;
            }
        }
        return false;
    }

    private static String nvl(String s) {
        return s == null ? "" : s;
    }

    private Dtos.PromptTemplateDto toDto(PromptTemplate t) {
        return new Dtos.PromptTemplateDto(t.getId(), t.getNode(), t.getPurpose(), t.getName(), t.getTemplate(),
                t.getEnabled(), t.getSortNo(),
                t.getCreatedAt() == null ? "" : new java.text.SimpleDateFormat("yyyy/M/d HH:mm:ss").format(t.getCreatedAt()),
                t.getUpdatedAt() == null ? "" : new java.text.SimpleDateFormat("yyyy/M/d HH:mm:ss").format(t.getUpdatedAt()));
    }
}
