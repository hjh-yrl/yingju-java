package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/**
 * [v274] 成片分享链接（V40）。主键就是公开访问码，页面路径 /s/{id}。
 *
 * <p>链接本身就是凭证：拿到链接的人不用登录就能看。所以
 * <ul>
 *   <li>id 必须是随机串，不能是项目 id（否则改个 id 就能遍历别人的成片）；</li>
 *   <li>关掉分享用 enabled=0，旧链接立刻失效但记录保留。</li>
 * </ul>
 */
@Data
@TableName("share_links")
public class ShareLink {

    @TableId(type = IdType.INPUT)
    private String id;

    private String projectId;
    /** null = 分享整个项目（列出各集成片）；有值 = 只分享这一条成片 */
    private String outputId;
    private String title;
    private String createdBy;
    private Boolean enabled;
    private Date expiresAt;
    private Integer viewCount;
    private Date createdAt;
}
