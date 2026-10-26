package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [v162e-4] 通用系统配置表 sys_configs。
 *
 * <p>背景（用户反馈）：「后台系统管理有个配置可以配置线程池数量」——
 * 原先生图并发度、上游 key 并发度都是**代码里硬编码的常量**（RESUME_BATCH_SIZE=3、
 * KeyGate 同 key 并发=1），调一次要改代码重新发版。现改为落库 + 后台可改 + 热生效。
 *
 * <p>取值规则：{@link ConfigKey} 里声明默认值；本表无该行时用默认值，
 * 有该行则以库里的值为准（管理员改完立即生效，无需重启）。
 */
@Data
@TableName("sys_configs")
public class SysConfig {

    /** 配置键，如 asset.image.batchSize（主键，业务语义键）。 */
    @TableId(type = IdType.INPUT)
    private String configKey;

    /** 配置值。统一按字符串存，读取时按需转 int/long/bool。 */
    private String configValue;

    /** 分组，便于后台分页签展示：asset / provider / pipeline 等。 */
    private String configGroup;

    /** 值类型提示：int / long / bool / string。仅用于后台渲染输入框。 */
    private String valueType;

    /** 中文名（后台展示用，避免把 configKey 直接甩给管理员）。 */
    private String name;

    /** 说明：这个配置到底影响什么。 */
    private String remark;

    private Date updatedAt;

    private String updatedBy;
}
