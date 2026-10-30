package com.yingju.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 资产表 assets（个人/公共，审核制 public_status） */
@Data
@TableName("assets")
public class Asset {

    @TableId(type = IdType.INPUT)
    private String id;

    /** 00003 后可为空（个人资产） */
    private String projectId;
    /** 道具 / 人物 / 场地 / 场景 */
    private String kind;
    private String name;
    /** [v79] 资产英文名（生成提示词「第二行英文名称文字」用，可空则按拼音/直译兜底） */
    private String nameEn;
    private String description;
    private String imageUrl;
    /** [B6-需求3] 火山虚拟人像库素材 ID（asset-...），未同步时为 null */
    private String volcAssetId;
    /** [v234] 已同步到火山的图片 URL（与 volcAssetId 配对）：
     *  用来判断「库里那条素材是不是当前这张批准图」，相同则跳过重传（火山写入有 QPM 配额） */
    private String volcAssetUrl;
    /** pending / generating / done / failed */
    private String status;
    private String userId;
    /** json 数组 */
    private String tags;
    /** private / public */
    private String visibility;
    /** private / pending / approved / rejected */
    private String publicStatus;
    private String rejectReason;
    /** [v73] 审核状态：draft 草稿（默认） / approved 已批准 / rejected 已拒绝 */
    private String reviewStatus;
    /** [v76g] 角色资产：父角色资产 id（年龄变体的归属；根角色为 null） */
    private String roleId;
    /** [v76g] 年龄代码（如 45）与名称（如 中年）；根角色为 null */
    private String ageCode;
    private String ageName;
    /** [v210] 参考图配置（JSON）：{"人物":[],"服饰":[],"发型":[],"鞋子":[],"prop":[],"refCount":3}；
     *  原先只在前端 state，刷新即丢 → 落库持久化 */
    private String refImages;
    /** [v217] 角色年龄段的音色参考音频 URL（挂在年龄段资产上；未上传为 null） */
    private String voiceUrl;
    /** [v217] 音色激活：true 参与视频提示词与生成 / false 关闭 */
    private Boolean voiceEnabled;
    /** [v219c] 音色特征描述（如「低厚温润、带细碎颗粒感的中年男声」）：
     *  官方指南指出「补音色描述」是提升音色还原度最有效的手段，有值时拼进视频提示词 */
    private String voiceDesc;
    /** [v274] 跨项目复用溯源：这份资产是拷贝自哪个资产 / 哪个项目（原生资产为 null） */
    private String sourceAssetId;
    private String sourceProjectId;
    private Date createdAt;
}
