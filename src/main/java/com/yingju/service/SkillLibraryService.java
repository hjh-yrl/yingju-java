package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.AiSkill;
import com.yingju.entity.AiSkillVersion;
import com.yingju.mapper.AiSkillMapper;
import com.yingju.mapper.AiSkillVersionMapper;
import com.yingju.mapper.ProjectSkillMapper;
import com.yingju.util.Secure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * [v271] skill 库：后台 CRUD + .md 导入 + 三条校验 + 渲染注入。
 *
 * <h3>为什么要有这个东西</h3>
 * 系统的「能力」是 62 个 Java 工具（编译期固化），「口径」却一直在代码里写死 ——
 * 分镜要什么景别词、台词按什么语速计时、双人对话要不要反应镜，这些是**内容方法论**，
 * 不是功能。它们需要被运营改、需要按项目切换、需要能回滚，所以要从代码里搬出来。
 *
 * <h3>与 prompt_templates 的分工</h3>
 * <ul>
 *   <li>{@code prompt_templates}：**一个节点一条**，管「这个节点怎么写」（结构、占位符）。</li>
 *   <li>{@code ai_skills}：**一个节点可挂多条**，管「用什么方法论写」（词库、规则、自检）。</li>
 * </ul>
 * 两者最终都在 {@code ShotGenService} 这类调用点拼在一起，先模板后 skill。
 * 回退语义一致：没启用就什么都不注入，行为与改造前完全一样。
 *
 * <h3>三条校验（比「能加载」值钱得多）</h3>
 * <ol>
 *   <li><b>节点合法性</b>：node 必须是 {@code PromptTemplateService.NODE_*} 之一。
 *       写中文「分镜生成」→ 保存成功、开关能打开、但永远不生效，是最难查的一种错。</li>
 *   <li><b>词库冲突</b>：同节点两个 skill 都定义景别却枚举不同 → 模型收到两套矛盾词库，输出随机。</li>
 *   <li><b>字段名白名单</b>：正文里出现 {@code shot_size} 这类列名 → 改版就与后端脱钩。
 *       只允许写中文业务词，中文→字段的映射由后端做。</li>
 * </ol>
 */
@Slf4j
@Service
public class SkillLibraryService {

    /** 一个节点最多挂几条 skill —— 再多会挤掉工具说明，模型开始选错工具 */
    private static final int MAX_SKILLS_PER_NODE = 2;

    /**
     * 同节点注入的总字符上限。
     *
     * <p>依据：62 个工具已占约 15K 输入 token，系统提示词还有 1200 字。
     * 8000 字中文 ≈ 8K token 左右，再往上加就要开始丢工具说明。
     */
    private static final int MAX_TOTAL_CHARS = 8000;

    /** 参与冲突检测的词库字段（skill 正文里的小节名） */
    private static final List<String> ENUM_FIELDS = List.of(
            "景别", "运镜", "构图", "转场", "漫画特效", "光影色调");

    /** 疑似数据库列名：xxx_yyy */
    private static final Pattern COLUMN_LIKE = Pattern.compile("\\b[a-z][a-z0-9]*(?:_[a-z0-9]+)+\\b");

    /** code 只允许小写字母、数字、连字符 */
    private static final Pattern CODE_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9-]{1,63}$");

    private final AiSkillMapper skillMapper;
    private final AiSkillVersionMapper versionMapper;
    private final ProjectSkillMapper projectSkillMapper;

    public SkillLibraryService(AiSkillMapper skillMapper,
                               AiSkillVersionMapper versionMapper,
                               ProjectSkillMapper projectSkillMapper) {
        this.skillMapper = skillMapper;
        this.versionMapper = versionMapper;
        this.projectSkillMapper = projectSkillMapper;
    }

    /* ==================== 查询 ==================== */

    /** 列表：按 node 优先级 + 节点 + priority 排序；不含正文 */
    public Dtos.SkillListResp list(String node) {
        LambdaQueryWrapper<AiSkill> qw = new LambdaQueryWrapper<AiSkill>()
                .orderByAsc(AiSkill::getNode)
                .orderByAsc(AiSkill::getPriority)
                .orderByDesc(AiSkill::getCreatedAt);
        if (node != null && !node.isBlank()) {
            qw.eq(AiSkill::getNode, node.trim());
        }
        List<Dtos.SkillDto> out = new ArrayList<>();
        for (AiSkill s : skillMapper.selectList(qw)) {
            out.add(toDto(s));
        }
        return new Dtos.SkillListResp(out);
    }

    /** 详情：正文 + 版本历史 + 已绑定项目 */
    public Dtos.SkillDetailResp detail(String id) {
        AiSkill s = mustGet(id);
        List<Dtos.SkillVersionDto> versions = new ArrayList<>();
        for (AiSkillVersion v : versionMapper.selectList(new LambdaQueryWrapper<AiSkillVersion>()
                .eq(AiSkillVersion::getSkillId, id)
                .orderByDesc(AiSkillVersion::getCreatedAt))) {
            versions.add(new Dtos.SkillVersionDto(v.getId(), v.getVersion(), v.getName(),
                    v.getNote(), fmt(v.getCreatedAt())));
        }
        return new Dtos.SkillDetailResp(toDto(s), s.getBody(), versions, List.of());
    }

    /* ==================== 保存 / 删除 ==================== */

    /** 新建或更新。更新会写一条版本历史（回滚用）。 */
    public Dtos.SkillDto save(Dtos.SkillSaveReq req) {
        if (req == null) {
            throw ApiException.badRequest("参数为空");
        }
        String node = trim(req.node());
        String code = trim(req.code());
        String name = trim(req.name());
        /**
         * 🔴 [v271] {@code body == null} 与 {@code body == ""} 必须区分开：
         * <ul>
         *   <li>{@code null} = 本次不涉及正文（例如只翻一次开关）→ **保留原正文**</li>
         *   <li>{@code ""} = 用户主动清空 → 真的清空</li>
         * </ul>
         * 不区分的话，前端翻开关时传一个空字符串，就把几千字的 skill 正文静默删了。
         * 这种「点一下开关丢掉全部内容」的 bug 上线后极难复现（因为之后列表里字数变成 0 才会被发现）。
         */
        boolean bodyProvided = req.body() != null;
        String body = bodyProvided ? req.body() : "";

        if (node.isEmpty()) {
            throw ApiException.badRequest("请选择绑定节点");
        }
        if (!PromptTemplateService.allNodes().contains(node)) {
            throw ApiException.badRequest("节点码不合法：" + node + "（必须取 NODE_* 常量值）");
        }
        if (code.isEmpty() || !CODE_PATTERN.matcher(code).matches()) {
            throw ApiException.badRequest("code 只能用小写字母、数字、连字符，2~64 位");
        }
        if (name.isEmpty()) {
            throw ApiException.badRequest("请填写名称");
        }
        if (bodyProvided && !body.isBlank()) {
            Dtos.SkillValidateResp v = validate(node, body, req.id());
            if (!v.errors().isEmpty()) {
                throw ApiException.badRequest(v.errors().get(0));
            }
        }

        AiSkill s;
        boolean isNew = req.id() == null || req.id().isBlank();
        if (isNew) {
            s = new AiSkill();
            s.setId(Secure.uuid());
            s.setSource("upload");
            s.setCreatedAt(new Date());
        } else {
            s = mustGet(req.id());
            /* 未提供正文 → 用库里的原值，后续 setBody 写回同一份，不会丢内容 */
            if (!bodyProvided) {
                body = s.getBody() == null ? "" : s.getBody();
            }
        }
        s.setCode(code);
        s.setName(name);
        s.setDescription(req.description());
        s.setNode(node);
        s.setVersion(req.version() == null || req.version().isBlank() ? s.getVersion() : req.version().trim());
        s.setBody(body);
        /* enabled 为 null = 本次不涉及（例如只改正文）→ 保留原值，新建时才默认停用 */
        s.setEnabled(req.enabled() == null ? (isNew ? 0 : (s.getEnabled() == null ? 0 : s.getEnabled()))
                : (req.enabled() == 1 ? 1 : 0));
        s.setScope(req.scope() == null || req.scope().isBlank()
                ? (isNew ? "global" : s.getScope()) : req.scope().trim());
        s.setPriority(req.priority() == null ? (isNew ? 100 : s.getPriority()) : req.priority());
        s.setCharCount(stripFrontmatter(body).length());
        s.setUpdatedAt(new Date());
        if (s.getVersion() == null || s.getVersion().isBlank()) {
            s.setVersion("v1.0");
        }

        /* 唯一键 (scope, tenant_id, code) 冲突检查：给中文提示，别让用户看 MySQL 的 1062 */
        LambdaQueryWrapper<AiSkill> dup = new LambdaQueryWrapper<AiSkill>()
                .eq(AiSkill::getCode, code)
                .eq(AiSkill::getScope, s.getScope())
                .eq(AiSkill::getTenantId, s.getTenantId() == null ? "" : s.getTenantId());
        if (!isNew) {
            dup.ne(AiSkill::getId, s.getId());
        }
        if (skillMapper.selectCount(dup) > 0) {
            throw ApiException.badRequest("code「" + code + "」在该范围内已存在");
        }

        if (isNew) {
            skillMapper.insert(s);
        } else {
            skillMapper.updateById(s);
        }
        writeVersion(s, req.note() == null ? (isNew ? "新建" : "编辑") : req.note());
        return toDto(s);
    }

    /** 删除：连带删绑定关系；版本历史保留（skill 删了历史仍可追） */
    public void delete(String id) {
        mustGet(id);
        projectSkillMapper.deleteBySkill(id);
        skillMapper.deleteById(id);
    }

    /**
     * 从 .md 文本导入。
     *
     * <p>frontmatter 的 {@code name} 写进 code（标准 SKILL.md 的 name 就是标识），
     * {@code description} 原样保留给模型看。节点由调用方传入，不从文件里猜。
     */
    public Dtos.SkillDto importMd(Dtos.SkillImportReq req) {
        if (req == null || req.content() == null || req.content().isBlank()) {
            throw ApiException.badRequest("文件内容为空");
        }
        Map<String, String> fm = parseFrontmatter(req.content());
        String code = trim(fm.get("name"));
        if (code.isEmpty()) {
            /* 兜底：拿文件名当 code，去掉扩展名 */
            String fn = trim(req.filename());
            int dot = fn.lastIndexOf('.');
            code = (dot > 0 ? fn.substring(0, dot) : fn).toLowerCase().replaceAll("[^a-z0-9-]", "-");
        }
        if (code.isEmpty() || !CODE_PATTERN.matcher(code).matches()) {
            throw ApiException.badRequest("无法从文件推断 code：frontmatter 缺 name，文件名也不合法");
        }
        String name = trim(fm.get("name"));
        Dtos.SkillSaveReq save = new Dtos.SkillSaveReq(
                null, code,
                name.isEmpty() ? code : name,
                fm.get("description"),
                req.node(),
                trim(fm.get("version")).isEmpty() ? "v1.0" : fm.get("version"),
                0,                       /* 导入后默认停用：先看校验结果，再手动开 */
                "global", 100,
                req.content(),
                "导入 " + trim(req.filename()));
        return save(save);
    }

    /* ==================== 校验 ==================== */

    /**
     * 三条校验。errors 阻塞保存，warnings 只提示。
     *
     * @param excludeId 编辑时传入自身 id，避免和自己比出「冲突」
     */
    public Dtos.SkillValidateResp validate(String node, String body, String excludeId) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        /* ① 节点合法性 */
        if (node == null || !PromptTemplateService.allNodes().contains(node.trim())) {
            errors.add("绑定节点不合法：" + node + "。必须是 NODE_* 常量值（如 storyboard）");
        }

        /* ② 预算 */
        int chars = stripFrontmatter(body == null ? "" : body).length();
        if (chars > MAX_TOTAL_CHARS) {
            errors.add("正文 " + chars + " 字，超过单节点上限 " + MAX_TOTAL_CHARS + " 字");
        }
        List<AiSkill> siblings = enabledSiblings(node, excludeId);
        if (siblings.size() >= MAX_SKILLS_PER_NODE) {
            errors.add("该节点已启用 " + siblings.size() + " 个 skill，上限 " + MAX_SKILLS_PER_NODE
                    + " 个。再启用会挤占工具说明，模型会开始选错工具");
        }
        int used = chars;
        for (AiSkill s : siblings) {
            used += s.getCharCount() == null ? 0 : s.getCharCount();
        }
        if (used > MAX_TOTAL_CHARS) {
            errors.add("该节点已启用 skill 合计 " + used + " 字，超过上限 " + MAX_TOTAL_CHARS
                    + " 字（本条约 " + chars + " 字）");
        }

        /* ③ 词库冲突：同节点、同字段、枚举不一致 */
        Map<String, Set<String>> mine = extractEnums(body);
        for (AiSkill s : siblings) {
            Map<String, Set<String>> other = extractEnums(s.getBody());
            for (Map.Entry<String, Set<String>> e : mine.entrySet()) {
                Set<String> theirs = other.get(e.getKey());
                if (theirs == null || theirs.size() < 3 || e.getValue().size() < 3) {
                    continue;
                }
                if (!theirs.equals(e.getValue())) {
                    errors.add("与已启用的「" + s.getName() + "」词库冲突："
                            + e.getKey() + " 一边是 " + e.getValue() + "，另一边是 " + theirs
                            + "。两套矛盾词库会让模型输出随机，请先停用其中一个");
                }
            }
        }

        /* ④ 字段名白名单：只警告不拦（正文里可能出现正常英文复合词） */
        Set<String> cols = new LinkedHashSet<>();
        Matcher m = COLUMN_LIKE.matcher(body == null ? "" : body);
        while (m.find()) {
            String w = m.group();
            /* 过滤掉明显不是列名的常见英文词 */
            if (w.length() >= 6 && !w.startsWith("http")) {
                cols.add(w);
            }
        }
        if (!cols.isEmpty()) {
            warnings.add("正文疑似直接写了数据库列名 " + cols
                    + "。skill 只应写中文业务词（景别/运镜/语速），中文→字段的映射由后端做，否则改版就与后端脱钩");
        }

        return new Dtos.SkillValidateResp(errors.isEmpty(), errors, warnings);
    }

    /* ==================== 渲染（调用点用这个） ==================== */

    /**
     * 按节点取要注入的 skill 正文，拼成一段纯文本；没有可用 skill 时返回 {@code null}。
     *
     * <p>选择顺序（两条路互斥）：
     * <ol>
     *   <li>项目绑定了 skill → **只用绑定的**（且必须 enabled=1、节点匹配）</li>
     *   <li>项目没绑定 → 用该节点的全局默认（scope=global 或本租户自建，enabled=1）</li>
     * </ol>
     * 语义：清空绑定 = 回到全局默认。这样后台开一个开关就能全局灰度。
     *
     * <p>🔴 返回的正文**已剥掉 frontmatter**：frontmatter 是给系统做索引的（name/description），
     * 塞给模型纯属浪费 token。
     */
    public String renderForNode(String node, String projectId, String tenantId) {
        if (node == null || node.isBlank()) {
            return null;
        }
        List<AiSkill> picked = new ArrayList<>();

        if (projectId != null && !projectId.isBlank()) {
            List<String> bound = projectSkillMapper.selectSkillIds(projectId);
            if (!bound.isEmpty()) {
                for (AiSkill s : skillMapper.selectList(new LambdaQueryWrapper<AiSkill>()
                        .in(AiSkill::getId, bound)
                        .eq(AiSkill::getEnabled, 1))) {
                    if (node.equals(s.getNode())) {
                        picked.add(s);
                    }
                }
            }
        }

        if (picked.isEmpty()) {
            picked.addAll(skillMapper.selectList(new LambdaQueryWrapper<AiSkill>()
                    .eq(AiSkill::getNode, node)
                    .eq(AiSkill::getEnabled, 1)
                    .orderByAsc(AiSkill::getPriority)));
            /* 租户隔离：全局的 + 本租户自建的；别的租户的一律不给 */
            picked.removeIf(s -> "tenant".equals(s.getScope())
                    && (tenantId == null || !tenantId.equals(s.getTenantId())));
        }

        if (picked.isEmpty()) {
            return null;
        }
        picked.sort((a, b) -> Integer.compare(
                a.getPriority() == null ? 100 : a.getPriority(),
                b.getPriority() == null ? 100 : b.getPriority()));

        StringBuilder sb = new StringBuilder();
        int budget = MAX_TOTAL_CHARS;
        int used = 0;
        for (AiSkill s : picked) {
            if (used >= MAX_SKILLS_PER_NODE) {
                log.warn("[skill] 节点 {} 启用超过 {} 个 skill，多余的忽略", node, MAX_SKILLS_PER_NODE);
                break;
            }
            String text = stripFrontmatter(s.getBody());
            if (text.isBlank()) {
                continue;
            }
            if (sb.length() > 0 && text.length() > budget) {
                log.warn("[skill] 节点 {} 字符预算用尽，跳过 {}", node, s.getCode());
                continue;
            }
            sb.append("\n\n===== 技能：").append(s.getName())
                    .append("（").append(s.getVersion()).append("）=====\n")
                    .append(text.trim());
            budget -= text.length();
            used++;
        }
        if (sb.length() == 0) {
            return null;
        }
        log.info("[skill] 节点 {} 注入 {} 个 skill，共 {} 字（projectId={}）",
                node, used, sb.length(), projectId);
        return sb.toString();
    }

    /* ==================== 项目绑定 ==================== */

    public Dtos.SkillBindResp bindProject(String projectId, List<String> skillIds) {
        if (projectId == null || projectId.isBlank()) {
            throw ApiException.badRequest("缺少 projectId");
        }
        /* 先按 id 校验存在性，避免绑上一堆死 id（前端渲染时查不到会显示空白） */
        List<String> clean = new ArrayList<>();
        if (skillIds != null) {
            for (String id : skillIds) {
                if (id == null || id.isBlank()) {
                    continue;
                }
                AiSkill s = skillMapper.selectById(id);
                if (s == null) {
                    throw ApiException.badRequest("skill 不存在：" + id);
                }
                clean.add(id);
            }
        }
        projectSkillMapper.deleteByProject(projectId);
        for (String id : clean) {
            projectSkillMapper.insertIgnore(projectId, id);
        }
        return new Dtos.SkillBindResp(clean);
    }

    public Dtos.SkillBindResp listProjectSkills(String projectId) {
        return new Dtos.SkillBindResp(projectSkillMapper.selectSkillIds(projectId));
    }

    /* ==================== 版本回滚 ==================== */

    public Dtos.SkillDto rollback(String skillId, String versionId) {
        AiSkill s = mustGet(skillId);
        AiSkillVersion v = versionMapper.selectById(versionId);
        if (v == null || !skillId.equals(v.getSkillId())) {
            throw ApiException.badRequest("版本不存在或不属于该 skill");
        }
        s.setBody(v.getBody());
        s.setName(v.getName() == null || v.getName().isBlank() ? s.getName() : v.getName());
        s.setNode(v.getNode() == null || v.getNode().isBlank() ? s.getNode() : v.getNode());
        s.setVersion(v.getVersion());
        s.setCharCount(stripFrontmatter(v.getBody()).length());
        s.setUpdatedAt(new Date());
        skillMapper.updateById(s);
        writeVersion(s, "回滚自 " + v.getVersion());
        return toDto(s);
    }

    /* ==================== 内部工具 ==================== */

    private AiSkill mustGet(String id) {
        AiSkill s = id == null ? null : skillMapper.selectById(id);
        if (s == null) {
            throw ApiException.notFound("skill 不存在");
        }
        return s;
    }

    /** 同节点、已启用、排除自身的其他 skill */
    private List<AiSkill> enabledSiblings(String node, String excludeId) {
        if (node == null || node.isBlank()) {
            return List.of();
        }
        LambdaQueryWrapper<AiSkill> qw = new LambdaQueryWrapper<AiSkill>()
                .eq(AiSkill::getNode, node.trim())
                .eq(AiSkill::getEnabled, 1);
        if (excludeId != null && !excludeId.isBlank()) {
            qw.ne(AiSkill::getId, excludeId);
        }
        return skillMapper.selectList(qw);
    }

    private void writeVersion(AiSkill s, String note) {
        AiSkillVersion v = new AiSkillVersion();
        v.setId(Secure.uuid());
        v.setSkillId(s.getId());
        v.setCode(s.getCode());
        v.setVersion(s.getVersion());
        v.setName(s.getName());
        v.setNode(s.getNode());
        v.setBody(s.getBody());
        v.setNote(note == null ? "" : note);
        v.setCreatedAt(new Date());
        versionMapper.insert(v);
    }

    /**
     * 解析 markdown frontmatter（{@code ---} 包裹的 key: value 块）。
     *
     * <p>不引 yaml 库：SKILL.md 的 frontmatter 只有 name / description 两个键，
     * 值为单行字符串，手写解析比引入依赖划算。description 里可能有冒号，
     * 所以只按**第一个**冒号切分。
     */
    static Map<String, String> parseFrontmatter(String md) {
        Map<String, String> out = new LinkedHashMap<>();
        if (md == null) {
            return out;
        }
        String text = md.startsWith("\uFEFF") ? md.substring(1) : md;
        String trimmed = text.stripLeading();
        if (!trimmed.startsWith("---")) {
            return out;
        }
        int start = trimmed.indexOf('\n');
        if (start < 0) {
            return out;
        }
        int end = trimmed.indexOf("\n---", start);
        if (end < 0) {
            return out;
        }
        String block = trimmed.substring(start + 1, end);
        for (String line : block.split("\n")) {
            int c = line.indexOf(':');
            if (c <= 0) {
                continue;
            }
            out.put(line.substring(0, c).trim(), line.substring(c + 1).trim());
        }
        return out;
    }

    /** 去掉 frontmatter，返回正文（注入给模型的就是这段） */
    static String stripFrontmatter(String md) {
        if (md == null) {
            return "";
        }
        String text = md.startsWith("\uFEFF") ? md.substring(1) : md;
        String trimmed = text.stripLeading();
        if (!trimmed.startsWith("---")) {
            return text;
        }
        int start = trimmed.indexOf('\n');
        if (start < 0) {
            return text;
        }
        int end = trimmed.indexOf("\n---", start);
        if (end < 0) {
            return text;
        }
        int bodyStart = trimmed.indexOf('\n', end + 4);
        return bodyStart < 0 ? "" : trimmed.substring(bodyStart + 1);
    }

    /**
     * 抽取正文里的词库枚举（景别/运镜/构图/转场/漫画特效/光影色调）。
     *
     * <p>做法：逐行找含字段名的行，把该行与后两行合并，按 {@code /} 和 {@code 、} 切词，
     * 只保留 2~8 字的中文片段。**宁可漏检也不误报** —— 误报会让正常 skill 存不进去。
     */
    static Map<String, Set<String>> extractEnums(String body) {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        if (body == null || body.isBlank()) {
            return out;
        }
        String[] lines = body.split("\n");
        for (int i = 0; i < lines.length; i++) {
            for (String field : ENUM_FIELDS) {
                if (!lines[i].contains(field) || out.containsKey(field)) {
                    continue;
                }
                StringBuilder chunk = new StringBuilder(lines[i]);
                for (int k = 1; k <= 2 && i + k < lines.length; k++) {
                    chunk.append(' ').append(lines[i + k]);
                }
                Set<String> words = new LinkedHashSet<>();
                for (String raw : chunk.toString().split("[/、]")) {
                    String w = raw.replaceAll("[\\s\\p{Punct}（）()【】\\[\\]]", "")
                            .replace("可只能选以下", "")
                            .replace("只能选以下", "");
                    if (w.length() >= 2 && w.length() <= 8 && w.matches(".*[\\u4e00-\\u9fa5].*")) {
                        words.add(w);
                    }
                }
                if (words.size() >= 3) {
                    out.put(field, words);
                }
            }
        }
        return out;
    }

    private Dtos.SkillDto toDto(AiSkill s) {
        return new Dtos.SkillDto(s.getId(), s.getCode(), s.getName(), s.getDescription(),
                s.getNode(), s.getVersion(), s.getSource(), s.getEnabled(), s.getScope(),
                s.getTenantId(), s.getPriority(), s.getCharCount(),
                fmt(s.getCreatedAt()), fmt(s.getUpdatedAt()));
    }

    private static String fmt(Date d) {
        return d == null ? null : new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(d);
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }
}
