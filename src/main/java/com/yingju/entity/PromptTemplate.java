package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** [v78] 任务提示词模板表 prompt_templates
 *  node 任务节点：asset_character=角色资产 / asset_location=场地资产 / asset_prop=道具资产，
 *                旧值 image=资产生图（兼容回退）/ video=视频生成 / script=剧本生成 / storyboard=分镜生成 / prompt_expand=提示词扩写 / voice=配音。
 *  purpose 用途：generate=生成拼接模板（{kind}{name}{content}{style}{enName} 占位符）、expand=提示词提取输出格式模板（few-shot）。
 *  template 支持占位符：{kind} 资产类型（人物/场地/道具）、{name} 资产名、{enName} 资产英文名、{content} 用户描述/剧情内容、{style} 视觉风格定义。
 *  enabled=1 时该节点取首个启用模板渲染；enabled=0 停用回退内置默认拼接。 */
@Data
@TableName("prompt_templates")
public class PromptTemplate {

    @TableId(type = IdType.INPUT)
    private String id;

    private String node;

    /** [v79] 用途：generate=生成拼接 / expand=提取输出格式 */
    private String purpose;
    private String name;
    private String template;
    private Integer enabled;
    private Integer sortNo;
    private Date createdAt;
    private Date updatedAt;
}
