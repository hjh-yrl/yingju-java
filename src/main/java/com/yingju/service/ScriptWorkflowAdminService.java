package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.ScriptWorkflowStage;
import com.yingju.mapper.ScriptWorkflowStageMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * [v184-剧本五阶段工作流] 阶段清单的后台管理。
 *
 * <p>能力边界（**故意不做**的部分，写在最前面免得被当成 bug）：
 * <ul>
 *   <li>**不支持新增/删除阶段**：每个 {@code stage_code} 对应后端一段写死的落库分派逻辑
 *       （brainstorm 写项目、beat_sheet 写集、draft/polish 写幕与四个精修列），
 *       新加一个阶段后端不知道产物往哪写 —— 会变成一个「能配但没用」的空壳。</li>
 *   <li>**不支持改 prompt_node**：改了会与占位符契约对不上（每个节点的占位符由代码注入），
 *       表现为模板渲染出来带一堆未替换的 {@code {xxx}}。</li>
 *   <li>支持改的：步骤名、说明、顺序、开关、该步模型、是否按集循环 —— 这些才是真正影响运行的旋钮。</li>
 * </ul>
 *
 * <p>🔴 全部停用 = 回退：{@code enabled} 全置 0 后 {@code ScriptGenOrchestrator.enabled()} 返回 false，
 * 剧本生成自动走旧的单次调用路径。
 */
@Service
public class ScriptWorkflowAdminService {

    private static final Logger log = LoggerFactory.getLogger(ScriptWorkflowAdminService.class);

    private final ScriptWorkflowStageMapper mapper;

    public ScriptWorkflowAdminService(ScriptWorkflowStageMapper mapper) {
        this.mapper = mapper;
    }

    public Dtos.WorkflowStageListResp list() {
        List<ScriptWorkflowStage> rows = mapper.selectList(new LambdaQueryWrapper<ScriptWorkflowStage>()
                .orderByAsc(ScriptWorkflowStage::getSortNo));
        List<Dtos.WorkflowStageDto> out = new ArrayList<>();
        for (ScriptWorkflowStage s : rows) {
            out.add(toDto(s));
        }
        return new Dtos.WorkflowStageListResp(out);
    }

    /** 按 id 更新阶段（null 字段保持原值，避免前端局部提交把其它字段清空） */
    public Dtos.WorkflowStageDto update(String id, Dtos.WorkflowStageSaveReq req) {
        ScriptWorkflowStage s = mapper.selectById(id);
        if (s == null) {
            throw ApiException.notFound("阶段不存在");
        }
        if (req == null) {
            throw ApiException.badRequest("缺少请求体");
        }
        if (req.stageName() != null) {
            String v = req.stageName().trim();
            if (v.isEmpty()) {
                throw ApiException.badRequest("步骤名不能为空");
            }
            s.setStageName(v);
        }
        if (req.stageDesc() != null) {
            s.setStageDesc(req.stageDesc().trim());
        }
        if (req.sortNo() != null) {
            s.setSortNo(req.sortNo());
        }
        if (req.enabled() != null) {
            s.setEnabled(req.enabled() == 1 ? 1 : 0);
        }
        if (req.modelCode() != null) {
            s.setModelCode(req.modelCode().trim().isEmpty() ? null : req.modelCode().trim());
        }
        if (req.perEpisode() != null) {
            s.setPerEpisode(req.perEpisode() == 1 ? 1 : 0);
        }
        s.setUpdatedAt(new Date());
        mapper.updateById(s);
        log.info("[v184] 阶段已更新 code={} enabled={} sort={} model={}",
                s.getStageCode(), s.getEnabled(), s.getSortNo(), s.getModelCode());
        return toDto(s);
    }

    private Dtos.WorkflowStageDto toDto(ScriptWorkflowStage s) {
        return new Dtos.WorkflowStageDto(s.getId(), s.getStageCode(), s.getStageName(), s.getPromptNode(),
                s.getStageDesc(), s.getSortNo(), s.getEnabled(), s.getModelCode(), s.getPerEpisode());
    }
}
