package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [v184-剧本五阶段工作流] 阶段清单（script_workflow_stages）。
 *
 * <p>《爆款短剧 AI 编剧五阶段工作流》接入剧本生成：把「一次调用出全部」拆成五步串行，
 * 每一步的**顺序 / 开关 / 步骤名 / 挂哪个模型 / 是否按集循环**都由本表驱动（后台可配）。
 *
 * <p>🔴 本表同时是**总开关**：当 effective() 返回空（表为空或全部 enabled=0）时，
 * {@link com.yingju.service.ScriptWorkflowService} 自动回退旧的「单次调用生成剧本」路径，
 * 行为与改造前 100% 一致 —— 这是本次大改动的天然回退入口。
 */
@Data
@TableName("script_workflow_stages")
public class ScriptWorkflowStage {

    @TableId(type = IdType.INPUT)
    private String id;

    /** 阶段编码：brainstorm / outline / beat_sheet / draft / polish（唯一，代码按此分派落库逻辑） */
    private String stageCode;

    /** 后台显示的步骤名（可改，仅影响展示） */
    private String stageName;

    /** 对应 prompt_templates.node（可改，但占位符契约须与代码一致） */
    private String promptNode;

    /** 一句话说明（后台列表副标题） */
    private String stageDesc;

    /** 执行顺序，升序 */
    private Integer sortNo;

    /** 1=启用 0=跳过该步 */
    private Integer enabled;

    /** 该步指定模型 code；空=跟随 script 节点默认模型 */
    private String modelCode;

    /** 1=按集循环调用（Step3/Step4），0=整项目一次 */
    private Integer perEpisode;

    private Date createdAt;
    private Date updatedAt;
}
