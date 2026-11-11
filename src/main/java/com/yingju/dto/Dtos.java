package com.yingju.dto;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * API 请求/响应模型（与线上 yingju-api JSON 形状一一对应，仅首轮闭环所需子集）。
 * 统一使用嵌套 record：Jackson 自动序列化 component 名，null 字段按配置省略。
 */
public final class Dtos {

    private Dtos() {
    }

    /* ---------------- 认证请求 ---------------- */

    public record SmsSendReq(String phone, String scene) {
    }

    public record RegisterReq(String username, String password, String nickname) {
    }

    public record RegisterByPhoneReq(String phone, String code, String password) {
    }

    /** [v292] 发邮箱验证码：scene=register / reset / bind */
    public record SendCodeReq(String email, String scene) {
    }

    /**
     * [v292] 邮箱注册：手机号 + 邮箱 + 邮箱验证码 + 密码。
     * 手机号与邮箱都是账号的强标识（各自唯一），验证码只发邮箱。
     */
    public record RegisterByEmailReq(String phone, String email, String code, String password) {
    }

    /** [v292] 邮箱找回密码：邮箱 + 邮箱验证码 + 新密码 */
    public record ResetPwdByEmailReq(String email, String code, String newPassword) {
    }

    /** [v292] 个人中心改绑邮箱（按用户要求直接保存，不走验证码） */
    public record UpdateEmailReq(String email) {
    }

    /** [v292] 登录账号：手机号或邮箱都行，后端按格式自动判别 */
    public record LoginByAccountReq(String account, String password) {
    }

    public record ResetPwdReq(String phone, String code, String newPassword) {
    }

    public record LoginReq(String username, String password) {
    }

    public record LoginByPhoneReq(String phone, String password) {
    }

    public record ChangePwdReq(String oldPassword, String newPassword) {
    }

    /* ---------------- 认证响应 ---------------- */

    /** userToDto：tenantName 无租户时为「个人空间」 */
    public record UserDto(
            String id, String username, String tenantId, String tenantName,
            String role, Integer credits, String memberLevel, String nickname, String createdAt,
            /* [v292] 个人信息页要展示手机号与邮箱；末尾追加以保持既有位置参数不变 */
            String phone, String email, Boolean emailVerified) {
    }

    public record AuthResp(String token, UserDto user) {
    }

    /** {ok:true} */
    public record OkResp(boolean ok) {
    }

    /** 短信发送响应：开发环境直接回传 devCode（线上同语义） */
    public record SendSmsResp(boolean ok, String phone, String devCode, int expiresIn) {
    }

    /**
     * [v292] 通用验证码下发响应（邮箱链路用）。
     *
     * <p>devCode 只在「未接真实邮局（provider=log）」时回传，便于本地自测；
     * 真发信时恒为 null —— 绝不能让验证码从接口漏出去。
     */
    public record SendCodeResp(boolean ok, String target, String devCode, int expiresIn) {
    }

    /* ---------------- [v292] 后台「系统设置 → 邮件服务」 ---------------- */

    /**
     * 邮件配置对外形态。
     *
     * <p>password 永不回传明文：已设置时返回 {@code ******}，未设置时返回空串。
     * 前端「留空 = 不修改」的语义就建立在这个约定上。
     */
    public record MailConfigDto(String provider, String host, Integer port, String username,
                                String password, String fromName, Boolean sslEnabled, Boolean enabled,
                                Boolean realChannel, String updatedAt) {
    }

    public record MailConfigGetResp(MailConfigDto config) {
    }

    public record MailConfigSaveReq(String provider, String host, Integer port, String username,
                                    String password, String fromName, Boolean sslEnabled, Boolean enabled) {
    }

    public record MailConfigSaveResp(Boolean ok, String message, Boolean realChannel) {
    }

    /** 发送测试邮件：to 为空时用发件邮箱自己发给自己 */
    public record MailTestReq(String to) {
    }

    /** {url: ...} 上传响应 */
    public record UrlResp(String url) {
    }

    /* ---------------- 项目/集/幕/分镜 ---------------- */

    public record ProjectAssetDto(String id, String kind, String name, String description,
                                  String imageUrl, String status) {
    }

    /** projectToDto（script/storyboards/subtitles 为 JSON 原样透传） */
    public record ProjectDto(
            String id, String name, String type, String status, String currentNode,
            String aspectRatio, String videoResolution, String tenantId, String ownerId,
            String createdAt, String updatedAt,
            JsonNode script, List<ProjectAssetDto> assets, JsonNode storyboards,
            JsonNode subtitles, Integer totalEpisodes, Integer exportProgress, String exportUrl,
            /* [v162] 项目基础信息：一句话概括 + 项目背景（生成剧本的输入）
               ⚠️ 加字段后必须同步 Mappers.toProjectDto 这一处构造点 */
            String logline, String background,
            /* [v185] 用户**原始**输入（AI 永不写入）。前端「项目信息」面板用它把用户原话**置顶**展示，
               并在下方以只读区展示 `script.content.brainstorm`（本轮 AI 走向）——
               两者分离后，用户编辑框里永远只有自己写的内容，不会被 AI 产物污染。
               ⚠️ 加字段后必须同步 Mappers.toProjectDto 构造点 */
            String loglineOriginal, String backgroundOriginal,
            /* [v280] 剧本标签（多选、可自定义）：由「AI 生成剧本」「导入剧本识别」写入，用户可增删。
               ⚠️ 加字段后必须同步 Mappers.toProjectDto 构造点 */
            List<String> tags,
            /* [v162-2] 已生成幕数（scenes 计数）。前端「自动生成资产 / 一键生成」弹窗据此
               默认选中**有剧本**的项目 —— 原先固定选列表第一个（= 最新创建的），而新建项目
               往往还没有幕 → 候选必然为空，用户以为「自动生成坏了」。
               ⚠️ 加字段后同样必须同步 Mappers.toProjectDto 构造点 */
            Integer sceneCount,
            /* [v181][bugfix] 分镜总数（真实产物）。项目卡片「当前进度」需按与详情页一致的
               4 节点（剧本/资产/分镜/合成导出）判定，其中「分镜」节点判据是已拆出分镜 ——
               列表接口原先返回的 storyboards JSON **恒为空**（真实分镜在 shots 表），
               前端推不出该节点，只能读失修的死字段 current_node。
               其余三节点的数据（sceneCount / assets / exportProgress）列表接口已有。
               ⚠️ 加字段后必须同步 Mappers.toProjectDto 构造点 */
            Integer shotCount,
            /* [v211] 是否需要剧本：false → 前端顶部导航不渲染「剧本管理」（分镜里手动搭拍摄脚本） */
            Boolean needScript) {
    }

    public record SceneDto(
            String id, String episodeId, Integer sceneNo, String title,
            /* [v193-需求1] 场景地点（真地名，如「医院走廊」）。老数据为 null →
               读取侧（前端 / 出图）统一回落 title，故前端类型须允许空串。
               ⚠️ 加字段必须同步 Mappers.toSceneDto 构造点。 */
            String place,
            String dayNight, String indoorOutdoor, String summary,
            List<String> characters, List<String> props,
            String content, String endState, String shootNotes) {
    }

    public record EpisodeDto(
            String id, String projectId, Integer episodeNo, String title,
            String logline, String coreConflict, String positioning, List<SceneDto> scenes) {
    }

    /* ---------------- 响应包裹 ---------------- */

    public record ProjectResp(ProjectDto project) {
    }

    public record ProjectsResp(List<ProjectDto> projects) {
    }

    public record EpisodesResp(List<EpisodeDto> episodes) {
    }

    public record EpisodeResp(EpisodeDto episode) {
    }

    public record SceneResp(SceneDto scene) {
    }

    public record ScenesResp(List<SceneDto> scenes) {
    }

    /* ---------------- 项目写请求 ---------------- */

    /* [M2-① 成片渲染] POST /projects/{id}/render 响应 / GET .../render-status 响应 */
    public record RenderSubmitResp(boolean ok, String message, String taskId, Integer progress,
                                   String outputId) {
    }

    public record RenderStatusResp(Integer progress, String exportUrl, Boolean failed) {
    }

    /* ---------------- [v59] 成片剪辑工作台：时间线 + 成片记录 ---------------- */

    /** 时间线片段：in/out = 源视频裁剪区间（秒）；muted = 该片段配音静音 */
    public record TimelineClipDto(String shotId, Double in, Double out, Boolean muted) {
    }

    public record TimelineResp(Integer episodeNo, List<TimelineClipDto> clips, Boolean withVoice,
                               Boolean burnSubtitle, Boolean saved) {
    }

    public record TimelineSaveReq(String projectId, Integer episodeNo, List<TimelineClipDto> clips,
                                  Boolean withVoice, Boolean burnSubtitle) {
    }

    public record RenderOutputDto(String id, Integer episodeNo, String url, Integer durationMs,
                                  Integer clipCount, Boolean withVoice, String status, Integer progress,
                                  String error, String createdAt) {
    }

    public record RenderOutputsResp(List<RenderOutputDto> outputs) {
    }

    public record ProjectCreateReq(String name, String type, Integer totalEpisodes,
                                   String aspectRatio, String videoResolution,
                                   /* [v162] 项目基础信息（可空）：一句话概括 + 项目背景 */
                                   String logline, String background,
                                   /* [v211] 是否需要剧本（null = 默认需要） */
                                   Boolean needScript) {
    }

    /** PATCH/PUT /projects/{id}：null 字段不更新；assets 传了则全量替换 */
    public record ProjectUpdateReq(
            String name, String type, String status, String currentNode,
            String aspectRatio, String videoResolution, Integer totalEpisodes,
            Integer exportProgress, String exportUrl, JsonNode subtitles,
            JsonNode script, JsonNode storyboards, List<ProjectAssetDto> assets,
            /* [v162] 项目基础信息（null 不更新） */
            String logline, String background,
            /* [v185] 用户原始输入（null 不更新）。前端「项目信息」输入框现在直接编辑这一对列
               （原话区），AI 走向另在只读区展示 —— 两者分离后用户框里不会被 AI 内容污染。
               传了 original 时后端会用它重置 logline/background（旧 AI 段不再滞留在表单里），
               下次生成时再由 Step0 重新拼「原话 + 新走向」。 */
            String loglineOriginal, String backgroundOriginal,
            /* [v280] 剧本标签：null=不更新；传 [] = 清空。清洗口径见 ScriptTags.normalize */
            List<String> tags,
            /* [v211] 是否需要剧本（null 不更新）：项目卡片/详情里可改 */
            Boolean needScript) {
    }

    public record EpisodeCreateReq(String title, String logline, String coreConflict, String positioning) {
    }

    public record EpisodeUpdateReq(Integer episodeNo, String title, String logline,
                                   String coreConflict, String positioning) {
    }

    public record SceneCreateReq(String episodeId, String title) {
    }

    public record SceneReorderReq(String episodeId, List<String> sceneIds) {
    }

    /** [v193-需求1] 加 `place`（地点）。null = 不改动该字段（与其它字段同语义）。 */
    public record SceneUpdateReq(Integer sceneNo, String title, String place, String dayNight, String indoorOutdoor,
                                 String summary, JsonNode characters, JsonNode props,
                                 String content, String endState, String shootNotes) {
    }

    /* ---------------- 分镜 ---------------- */

    /** shotToDto（assetMap/generationParams 原样透传；nullable 字段输出时省略） */
    public record ShotDto(
            String id, String projectId, String sceneId, String sceneNo, Integer shotNo,
            String shotSize, String cameraMovement, String promptImage, String promptVideo,
            String dialogue, String narration, String subtitleText, String ttsVoice, Double ttsSpeed,
            Double durationSec, String startCharacterState, String endCharacterState,
            String status, JsonNode assetMap, String refFrameAssetId, String imageUrl,
            String videoStatus, String voiceStatus, String videoUrl, String voiceUrl,
            Integer videoProgress, String videoError,
            String title, String visualDescription, String motionDescription,
            String cameraMovementDescription, String characterAction, String originalDialogue,
            List<String> refImages, String refVideoUrl,
            /* [v221] 参考视频列表（≤3 段，Seedance 参考生视频）；refVideoUrl 保留为旧单值字段 */
            List<String> refVideoUrls, List<String> linkedAssets,
            JsonNode generationParams, String firstFrameUrl,
            /* [v151] 图生视频尾帧图（首尾帧模式用），与 firstFrameUrl 配对 */
            String lastFrameUrl,
            /* [v271] skill 库带来的 5 个维度（ClipShot-MANJU 的表格列）；无 skill 时为空串 */
            String composition, String lightingTone, String comicEffect,
            String transition, String remark) {
    }

    public record ShotResp(ShotDto shot) {
    }

    public record ShotsResp(List<ShotDto> shots) {
    }

    /* ---------------- 配音生成（v54） ---------------- */

    /** POST /shots/voice-generate：批量配音请求（shotIds 为空则取项目全部有对白分镜）
     *  [v56] voice=中文音色名（如"磁性男声"，后端按映射表转 MiniMax voice_id）；speed=语速倍率（0.5~2，默认 1.0）；emotion=情感仅记录展示 */
    public record VoiceGenReq(String projectId, List<String> shotIds, String model, String voice,
                              Double speed, String emotion) {
    }

    /** 单镜配音结果
     *  [v56] voiceId=实际下发上游的 MiniMax voice_id（前端展示"已用音色"） */
    public record VoiceItemResp(String shotId, boolean ok, boolean simulated, String voiceUrl,
                                String ttsVoice, String error, String voiceId) {
    }

    public record VoiceGenResp(List<VoiceItemResp> items, int total, int success, int failed, boolean simulated) {
    }

    /** GET /shots/voice-status?project_id=：项目配音进度
     *  [v56] voiceId=实际 voice_id；speed=语速倍率；emotion=情感（分镜级，可能为空） */
    public record VoiceStatusItem(String shotId, String dialogue, String voiceStatus, String voiceUrl,
                                  String ttsVoice, boolean simulated, String voiceId, Double speed,
                                  String emotion) {
    }

    public record VoiceStatusResp(List<VoiceStatusItem> items, int total, int done) {
    }

    /** v41(任务2)：手动添加分镜（title 必填 / sceneId 必填 / durationSec 默认 2.0） */
    public record ShotCreateReq(String projectId, String sceneId, String title, Integer shotNo,
                                String prompt, String shotSize, String cameraMovement,
                                Double durationSec, String startCharacterState, String endCharacterState) {
    }

    /* ---------------- 任务侧栏 ---------------- */

    /** GET /video-tasks 条目 */
    /** [v58c] startedAt = shots.video_started_at（视频任务真实开始时刻，任务耗时以此计算；旧数据为空则由前端隐藏耗时） */
    /** [v162] 任务颗粒度细化：补 episodeId/episodeNo/sceneId/sceneNo/lensCount，
     *  让任务卡能显示「E01·SC02·SB03（3 个镜头）」并可点击跳转到该分镜的制作页
     *  （此前只有一个 shotNo，跨集/跨幕重号时根本对不上是哪一个分镜）。 */
    public record VideoTaskItem(String id, String projectId, Integer shotNo, String title,
                                String status, Integer progress, String model, String updatedAt,
                                String videoUrl, String error, String createdAt, String startedAt,
                                String episodeId, Integer episodeNo, String sceneId, Integer sceneNo,
                                Integer lensCount) {
    }

    public record VideoTasksResp(List<VideoTaskItem> tasks) {
    }

  /** GET /script-tasks 条目（[v58c] 加 taskLabel：任务标题，剧本生成/分镜生成，避免用模型名当标题）
   *  [V9] 加 parentId：子任务（如「分镜镜头生成」）指向其「分镜生成」父任务，前端据此折叠展示
   *  [V10] 加 pipelineId：所属一键生成流程，任务中心据此把同一流程的各阶段折叠到一个分组下 */
  public record ScriptTaskDto(String id, String status, String modelName, String projectId,
                              Integer total, Integer done, String currentStep, String error,
                              String updatedAt, String createdAt, String taskLabel, String parentId,
                              String pipelineId,
                              /* [v194] 本轮失败的集号（如 [20]）。非空才说明这次失败**落在按集循环内**
                                 → 前端据此显示「重试」按钮（只补跑这几集，已成功集不重跑）。
                                 空值 = 失败在大纲/分集规划等前置环节，那种情况只能整单重跑。 */
                              List<Integer> failedEpisodes) {
  }

  public record ScriptTaskListResp(List<ScriptTaskDto> tasks) {
  }

  /** [v58c] taskLabel 可选：剧本生成（默认）/ 分镜生成（单集）等
   *  [V9] parentId 可选：把本任务登记为某父任务的子任务（分镜生成 → 其镜头生成）
   *  [V10] pipelineId 可选：把本任务归入某个一键生成流程（任务中心按流程折叠） */
  public record ScriptTaskCreateReq(String projectId, Integer total, String modelName, String taskLabel,
                                    String parentId, String pipelineId) {
  }

    /** {task: {id}} */
    public record TaskIdResp(String id) {
    }

    public record TaskCreatedResp(TaskIdResp task) {
    }

    /* ---------------- [V10] 一键生成流程（分镜→镜头→资产→提示词→视频） ---------------- */

    /**
     * POST /pipelines：创建并启动一键生成流程。
     * <p>分镜生成相关参数与 {@code /shots/generate} 保持一致（复用同一套默认值），
     * 视频侧由 {@code videoModel} / {@code resolution} 指定（前端默认 seedance2.0-mini + 480P）。
     */
    public record PipelineCreateReq(String projectId, String episodeId,
                                    /* 分镜生成参数（同 ShotsGenReq，缺省用后端默认值） */
                                    Double targetDuration, Double dialogueSpeed,
                                    Double shotAvgDuration, Double shotMaxDuration,
                                    Double lensAvgDuration, Double lensMaxDuration,
                                    Integer shotCountLimit, Integer customShotCount,
                                    String model, String prompt,
                                    /* 视频参数 */
                                    String videoModel, String resolution,
                                    /* [V11] 终点阶段：storyboard/lens/asset/prompt/video/compose（空/非法值回退 video=全跑） */
                                    String lastStage,
                                    /* [V12-问题1] 起点阶段：storyboard/lens/asset/prompt/video/compose
                                       （空/非法值回退 storyboard=全跑）。
                                       用户场景：「分镜和镜头已生成好，只想从选资产/提提示词/生成视频开始」→ 传 asset；
                                       [V13] 「视频都生成好了，只想重新拼一次成片」→ 传 compose。 */
                                    String startStage,
                                    /* [V11-②] 组装成片：跑完视频后是否自动组装 + 是否混入配音（默认 false，用户要求不勾选） */
                                    Boolean renderCompose, Boolean renderWithVoice) {
    }

    /** GET /pipelines、POST /pipelines 返回的单条流程 */
    public record PipelineDto(String id, String projectId, String episodeId, String status, String stage,
                              String startStage, String lastStage, Boolean renderCompose, Boolean renderWithVoice,
                              Integer stageDone, Integer stageTotal, String videoModel, String resolution,
                              Integer shotCount, String error, String createdAt, String updatedAt) {
    }

    /**
     * [V12-问题1] GET /pipelines/readiness?project_id=&episode_id= —— 一键弹窗「起点下拉」可用性预判。
     *
     * <p>{@code shotCount}  该集已有分镜数（=0 则不能选「从自动匹配资产」开始）
     * <p>{@code lensCount}  已有镜头的分镜数（=0 则不能选「从提示词提取」开始，因为提示词要引用镜头）
     * <p>{@code promptCount} 已提取过提示词的分镜数（信息展示用）
     * <p>{@code videoCount}  [V13] 已出片（{@code video_status=done} 或有 {@code video_url}）的分镜数
     *                        —— =0 则不能选「从组装成片开始」（没有素材可拼）
     */
    public record PipelineReadinessResp(Integer shotCount, Integer lensCount, Integer promptCount,
                                        Integer videoCount, String episodeId) {
    }

    public record PipelineListResp(List<PipelineDto> pipelines) {
    }

    /* ---------------- 剧本生成（LLM） ---------------- */

    /** POST /script/generate：model 为空走本地模板生成器；continuation=true 为续写（集号接续）
     *  [v52] autoAsset：是否自动生成资产（true=生成剧本后自动触发资产批次；false=不触发；null=默认按真实模型自动触发）
     *  [v52] assetModel：自动资产生成使用的图像模型 code（空=用系统默认 image 模型）
     *  [v184] async：true=异步受理（立即返回 taskId，后台 daemon 线程跑五阶段，前端轮询任务中心）；
     *         null/false=同步等待完整响应（旧行为，10 集以内可用，几十集必超时）。
     *         五阶段工作流（script_workflow_stages 有启用阶段）**强制走异步**，否则 23+ 次 LLM 调用
     *         远超 HTTP 超时（实测模型 ≈137 tokens/秒，10 集五阶段约 6 分钟）。 */
    public record ScriptGenReq(String projectId, String theme, String genre, Integer totalEpisodes,
                               Boolean continuation, String model, String taskId,
                               Boolean autoAsset, String assetModel, Boolean async) {
    }

    /** POST /script/generate 响应（v51 起 autoAssetStarted 如实返回：自动资产生成是否已启动）
     *  [v184] running/taskId：异步受理时 true + 任务号，此时 episodes 为空，前端改为轮询任务中心。 */
    public record ScriptGenResp(boolean success, Integer credits, Integer tokens, Integer balance,
                                Integer totalEpisodes, Integer actualEpisodes,
                                boolean simulated, boolean autoAssetStarted, String autoAssetWarning,
                                List<EpisodeDto> episodes,
                                Boolean running, String taskId) {
    }

    /* ---------------- [v173-需求5] 剧集重写 ----------------
       背景：此前前端「剧集重写」只调 /consume（扣费 + 一次空 prompt 的 LLM 调用），
       后端没有任何重写实现 —— 点了只扣钱、内容不变。这里补上真正的重写端点。
       创作依据与「生成剧本」口径一致：**只有项目一句话概括 + 项目背景**，不含项目名称。 */
    public record ScriptRewriteReq(String projectId, String episodeId, String model) {
    }

    /** POST /script/episodes/rewrite 响应 */
    public record ScriptRewriteResp(boolean success, Integer credits, Integer balance,
                                    String episodeId, Integer episodeNo, Integer sceneCount,
                                    boolean simulated, String warning) {
    }

    /* ---------------- B1 用户中心：积分/兑换码/套餐/会员/日志/租户 ---------------- */

    /** GET /points 流水条目（time 为 zh-CN 本地化字符串） */
    public record TxDto(String id, String time, String projectId, String nodeName, String modelName,
                        Integer tokens, BigDecimal credits, BigDecimal balanceAfter,
                        String type, String status) {
    }

    /**
     * GET /points 响应。
     * [v134] 新增三个服务端聚合字段：明细 transactions 只取最近 200 条，
     * 前端对截断窗口求和会把「累计充值/消耗/退款」算错（实测充 20 万仍显示 0），
     * 累计口径一律以这三个值为准。
     */
    public record PointsResp(Integer balance, List<TxDto> transactions,
                             BigDecimal totalRecharge, BigDecimal totalConsume, BigDecimal totalRefund) {
    }

    public record RechargeReq(Integer credits) {
    }

    public record RechargeResp(Integer balance) {
    }

    /** POST /points/consume 请求（对齐线上 consume 入参） */
    public record ConsumeReq(String nodeId, String nodeName, String providerName, String modelName,
                             Integer tokens, Integer credits, String status, Integer duration,
                             Integer retryCount, String error, String projectId,
                             Boolean simulateFail, String prompt) {
    }

    public record ConsumeResp(Boolean success, Integer credits, Integer tokens, Integer balance,
                              Boolean failover, Integer attemptedChannels, String channelProvider,
                              String error) {
    }

    public record RedeemReq(String code) {
    }

    public record RedeemResp(Boolean success, Integer credits, Integer balance) {
    }

    public record RedeemRec(String id, String code, Integer credits, Integer status,
                            String usedAt, String expireAt, String remark) {
    }

    public record RedeemHistoryResp(List<RedeemRec> records) {
    }

    public record PkgDto(String id, String name, BigDecimal price, Integer credits, Integer bonusCredits,
                         Integer isLimited, BigDecimal discount, String status, Integer salesCount,
                         String createdAt) {
    }

    public record PackagesResp(List<PkgDto> packages) {
    }

    public record OrderReq(String packageId) {
    }

    public record OrderResp(Integer balance, Integer credits, BigDecimal actual) {
    }

    public record MemberLevelDto(String id, String level, String name, BigDecimal discount,
                                 String benefits, String status) {
    }

    public record MemberLevelsResp(List<MemberLevelDto> memberLevels) {
    }

    public record CallLogDto(String id, String time, String nodeId, String nodeName, String providerName,
                             String modelName, String status, Integer duration, Integer tokens,
                             BigDecimal credits, Integer retryCount, String error, String channelId,
                             Boolean failover, Object attemptedChannels) {
    }

    public record CallLogsResp(List<CallLogDto> logs) {
    }

    public record TenantDto(String id, String name, String status, Integer quota, Integer usedQuota,
                            Integer userCount, Integer projectCount, String createdAt,
                            Object permissions, String tenantAdminPhone, String tenantAdminName) {
    }

    public record MyTenantResp(TenantDto tenant) {
    }

    public record VideoPollResp(String taskId, String status, Integer progress, String url,
                                String error, String completedAt) {
    }

    /* ---------------- B1 模型前台：可用模型/供应商/节点配置 ---------------- */

    public record ModelAvailDto(String id, String providerId, String providerName, String code, String name,
                                String type, String upstreamModel, Integer isDefault, String status,
                                BigDecimal priceRate, boolean simulated,
                                /* [v133] 视频子类型：text2video / image2video / reference2video，null=非视频 */
                                String videoSubType,
                                /* [v145] 视频最大时长上限（秒），null=按模型族回退（2.5→30，其余→15） */
                                Integer maxDuration) {
    }

    public record AvailableModelsResp(List<ModelAvailDto> models) {
    }

    public record ProviderDto(String id, String name, String type, String apiUrl, Object models,
                              String status, Integer latency, String authType, String protocol,
                              Object customHeaders, String remark, String testStatus, boolean hasKey) {
    }

    public record ProvidersResp(List<ProviderDto> providers) {
    }

    public record ProviderTestResp(Boolean ok, Integer latency, Integer modelCount) {
    }

    /** GET /node-configs：nodeId -> {providerId, modelId, timeout, retries}（不回显 api_key） */
    public record NodeConfigsResp(Map<String, Object> configs) {
    }

    public record NodeConfigPutReq(String providerId, String modelId, Integer timeout, Integer retries) {
    }

    public record NodeConfigItem(String providerId, String modelId, Integer timeout, Integer retries) {
    }

    /* ---------------- B2 资产模块 ---------------- */

    public record AssetDto(String id, String kind, String name,
                           /* [v79] 资产英文名（生成提示词名称文字用） */
                           String nameEn,
                           String description, String imageUrl,
                           String status, Object tags, String visibility, String publicStatus,
                           String rejectReason, String projectId, String userId, String createdAt,
                           /* [v73] 审核状态：draft 草稿（默认）/ approved 已批准 / rejected 已拒绝 */
                           String reviewStatus,
                           /* [v76g] 角色资产：父角色 id + 年龄代码/名称（年龄变体归属） */
                           String roleId, String ageCode, String ageName,
                           /* [v80h] 剧本角色信息描述（script.content.characterDescriptions[资产名]），卡片展示用；
                            * 仅关联项目的角色资产有值，description 仍是用户维护的提示词 */
                           String scriptDescription,
                           /* [B6-需求3] 火山虚拟人像库同步状态：非空表示已同步到火山（供资产卡展示同步标识） */
                           String volcAssetId,
                           /* [v210] 参考图配置（四大参考图 + 道具九宫格），刷新/重进工作台后回显 */
                           Object refImages,
                           /* [v217] 年龄段音色：参考音频 URL + 激活开关（未上传 voiceUrl 为 null）
                              [v219c] + 音色特征描述（可空，有值时拼进视频提示词） */
                           String voiceUrl, Boolean voiceEnabled, String voiceDesc) {
    }

    public record AssetsResp(List<AssetDto> assets) {
    }

    /* [v153b] GET /assets/ref-index?project_id=xxx
       轻量索引：把「项目内全部资产图 url」映射到「资产名 + 资产类型（场地/人物/道具）」，
       供视频制作面板回显已保存参考图时**精确分组 + 显示真实名称**。
       背景：分镜 ref_images 存的是图片 url，而前端相册此前只认 manualRefs（本地会话记忆），
       刷新/重进后为空 → 已保存的参考图在相册里找不到、没有删除入口（用户报「删除没生效」）。 */
    public record AssetRefIndexItem(String url, String assetId, String name, String kind) {
    }

    public record AssetRefIndexResp(List<AssetRefIndexItem> items) {
    }

    /* [v219] GET /assets/person-tree?project_id=xxx —— 视频制作「添加人物造型」全屏选择器用的
       角色 → 年龄段 → 造型 三级树（一次请求给全，前端不再逐层拉三次）。
       口径：
       - 只取本用户 `kind='人物'`，项目 = 本项目 + 未归属（与 /assets 的 project 口径一致）；
       - `PersonLook.imageUrl` 只放**已批准的那张图**（`asset_images.review_status='approved'` 最新一张），
         老数据没有再回落资产封面；两者都没有 → 该造型不下发（选了也没图可用）；
       - 没有年龄段的角色（手工建的角色）把它自己当成唯一造型下发，避免这类角色在选择器里消失。 */
    /** [v227] 追加 refImages：该造型自己存的人物/服饰/发型/鞋子参考图配置。
     *  工作台「造型反推」要把它反推回当前资产的参考图块，放在树里一次带回，省一次往返。 */
    public record PersonLook(String id, String name, String imageUrl, Object refImages) {
    }

    public record PersonAge(String id, String name, List<PersonLook> looks) {
    }

    public record PersonRole(String id, String name, String imageUrl, List<PersonAge> ages) {
    }

    public record PersonTreeResp(List<PersonRole> roles) {
    }

    /** [v73] 资产图片历史（一个资产可有多张生成图，逐张可审核） */
    public record AssetImageDto(String id, String assetId, String imageUrl, String reviewStatus,
                                String modelCode, String prompt, String source, String createdAt) {
    }

    /** [v73] GET /assets/{id}/images */
    public record AssetImagesResp(List<AssetImageDto> images) {
    }

    /* [v227] POST /assets/{id}/compose —— 资产组合「任务提交」：把选中的资产图片拼成一张网格图，
       落成该资产的一条新图片历史。imageUrls 与 assetIds 二选一（两者都给时合并、去重）。 */
    public record AssetComposeReq(List<String> assetIds, List<String> imageUrls) {
    }

    public record AssetComposeResp(boolean ok, AssetImageDto image, Integer count, String message) {
    }

    /* [v228] POST /assets/{id}/reverse-look —— 造型反推：让图像模型看图，反推出这个造型穿的衣服 /
       发型 / 鞋子，各出一张**透明底单品图**，写回该资产的参考图配置。
       categories 为空 = 三类全做；model 为空 = 用默认图像模型。
       ⚠️ 这是真生成：每个类目扣一次单张图积分（3 类 = 3 张）。 */
    /* [v232] 源的两种形态：`sourceLookId`（资产库里的造型）/ `sourceImageUrl`（用户刚上传的一张图）。
       同时给时后端**以上传图为准**（前端上传后立刻反推，造型 id 自然为空）。 */
    public record ReverseLookReq(String sourceLookId, String sourceImageUrl, String model, List<String> categories) {
    }

    /* [v230] 🔴 反推改为「异步任务 + 三个子任务（服饰/发型/鞋子）并行」：
       原先是**同步串行**（接口一次调用跑完 3 类才返回，实测 3~5 分钟，且右侧任务列表里什么都没有）。
       现在接口**立刻返回** taskId + 子任务清单，执行交给后台线程池，3 类**同时**出图；
       进度/结果由任务中心（GET /assets/generation-tasks）按 children 明细展示，
       失败可在任务卡上重试（复用 /generation-tasks/{id}/retry 与 /items/{itemId}/retry）。
       —— 故不再需要同步版的 ReverseLookItem / ReverseLookResp（两套并存必然走岔）。 */
    public record ReverseLookTaskResp(boolean ok, String message, String taskId, int total,
                                      int costPerImage, int balance,
                                      List<BatchGenChild> children) {
    }

    /** [v73] POST /assets/{id}/images/{imageId}/review：status = approved | rejected */
    public record AssetImageReviewReq(String status) {
    }

    /** [v81] POST /shots/video-history/{historyId}/review：status = candidate | approved | rejected */
    public record VideoHistoryReviewReq(String status) {
    }

    /** [v58] 分镜「自动匹配资产」：按 @引用 / 分镜与幕文本命中 / 类型权重排序，reason 说明命中原因 */
    public record SuggestedAssetDto(String id, String kind, String name, String imageUrl, String reason) {
    }

    public record SuggestAssetsResp(List<SuggestedAssetDto> assets, Integer total) {
    }

    /** POST /assets：model 提供时走图像模型生成（真实/演示） */
    /** [v76g] roleId/ageCode/ageName：角色资产的年龄变体归属（创建子资产时透传） */
    public record AssetCreateReq(String kind, String name,
                                 /* [v79] 资产英文名 */
                                 String nameEn,
                                 String description, String imageUrl,
                                 List<String> tags, String visibility, String projectId, String model,
                                 String roleId, String ageCode, String ageName) {
    }

    public record AssetCreateResp(AssetDto asset, Boolean generated, Boolean simulated, String warning) {
    }

    /** POST /assets/{id}/regenerate：用图像模型重生成某资产图片并更新（model 空则用默认 image 模型/占位）
     *  [v68] description：可选，重生成前先更新资产描述（AI 提示词）；aspectRatio：可选，9:16/16:9/4:3/3:4/1:1，默认 9:16 */
    /** [v73d] imageUrls：人物 / 服饰 / 发型 / 鞋子等参考图（可选，非空时按多参考图生图） */
    /** [v74] resolution：可选，图片分辨率 1K/2K/4K，默认 1K；与 aspectRatio 组合决定最终像素尺寸 */
    public record AssetRegenReq(String model, String description, String aspectRatio, List<String> imageUrls,
                                String resolution) {
    }

    public record AssetRegenResp(AssetDto asset, Boolean simulated, String warning) {
    }

    /** PATCH/PUT /assets/{id}：稀疏更新（未传字段不更新） */
    /** [v76g] roleId/ageCode/ageName：稀疏更新年龄变体归属 */
    public record AssetPatchReq(String name,
                                /* [v79] 资产英文名 */
                                String nameEn,
                                String description, String kind, String imageUrl,
                                List<String> tags, String roleId, String ageCode, String ageName,
                                /* [v127] 归属项目：非 null 时改写 project_id
                                 * （空串 = 取消归属 → 落 NULL，成为「全局我的素材」，所有项目可用） */
                                String projectId,
                                /* [v210] 参考图配置（整份覆盖）：{"人物":[],"服饰":[],"发型":[],"鞋子":[],"prop":[],"refCount":3} */
                                Object refImages,
                                /* [v217] 音色：voiceUrl 传空串 = 删除音色；voiceEnabled 切换激活开关
                                   [v219c] voiceDesc 音色特征描述（传空串 = 清空） */
                                String voiceUrl, Boolean voiceEnabled, String voiceDesc) {
    }

    public record GenTaskItemDto(String id, String kind, String name, String status, String imageUrl,
                                 String error) {
    }

    /* [v162e-5] 任务树子项：任务中心把「资产生成（3/6）」做成可展开的树，
       父项是批量生成任务、子项是每张图的明细（人物/场地/道具各一条）。
       与 GenTaskItemDto 的区别：这里只需要渲染树的行（不含 imageUrl 大字段），
       且带 kind/name/status/error——列表接口一次返回，前端展开即用，**不再二次请求**。 */
    /**
     * [v162e-5] 批量生成任务的**子项**（树形展开里的一行 = 一张图）。
     */
    public record GenTaskChildDto(String id, String kind, String name, String status, String error) {
    }

    public record GenTaskDetailDto(String id, String status, Integer total, Integer done, Integer failed,
                                   String error, Integer credits, Integer balance,
                                   List<GenTaskItemDto> assets) {
    }

    public record GenTaskDetailResp(GenTaskDetailDto task) {
    }

    public record GenTaskBrief(String id, String status, Integer done, Integer failed, Integer total) {
    }

    public record GenTaskCancelResp(Boolean ok, GenTaskBrief task) {
    }

    /**
     * [v194] POST /script-tasks/{id}/retry 重试剧本生成任务的返回。
     *
     * <p>语义与 {@code /assets/generation-tasks/{id}/retry} 一致：**只补跑失败项**，
     * 已成功的那几集不重跑、不重复扣费。
     *
     * @param episodes 本次要补跑的集号（如 {@code [20]}）
     * @param estCost  本次预扣积分（按补跑集数估算，完成后按实际消耗多退少补）
     * @param balance  预扣后的余额
     * @param mode     {@code "full"} = 该集连初稿一起重写（Step3+Step4）；
     *                 {@code "polish"} = 该集只重跑精修（Step4）
     */
    public record ScriptRetryResp(Boolean ok, String taskId, List<Integer> episodes,
                                  String mode, Integer estCost, Integer balance) {
    }

    /**
     * [V12] 取消「分镜/镜头生成」这类 script_tasks 的返回。
     * <p>{@code stopped} 表示是否真的拦下了后台工作（false = 任务早已结束或线程已不在，
     * 仅做了状态收尾）；{@code refunded} 为退回积分（分镜脚本已扣的费按调用方口径决定是否退）。
     */
    public record ScriptTaskCancelResp(Boolean ok, String status, String currentStep,
                                       Boolean stopped, Integer refunded) {
    }

    public record GenTaskListDto(String id, String projectId, String status, Integer total, Integer done,
                                 Integer failed, Integer credits, String modelCode, String modelName,
                                 String assetTypes, String error, String createdAt, String updatedAt,
                                 /* [v162e-5] 项目名 + 子项明细（树形展开用）。
                                    项目名让用户不用点进去就知道是哪个项目的批量生成；
                                    children 一次带全，展开零延迟。 */
                                 String projectName, List<GenTaskChildDto> children) {
    }

    public record GenTaskListResp(List<GenTaskListDto> tasks) {
    }

    public record AssetRefRec(String id, String projectId, String projectName, String shotId, String sceneId,
                              String createdAt) {
    }

    public record AssetRefsResp(Integer count, List<AssetRefRec> references) {
    }

    public record AssetRefReq(String assetId, String projectId, String sceneId, String shotId) {
    }

    public record AssetRefResp(Boolean ok, Boolean duplicated) {
    }

    public record CandidateDto(String kind, String name, String desc, Boolean existing) {
    }

    public record AutoCandidatesResp(List<CandidateDto> candidates) {
    }

    /** POST /assets/generate-batch（B3）：candidates 前端勾选（kind/name/desc）可选 */
    public record BatchCandidate(String kind, String name, String desc) {
    }

    public record BatchGenReq(String projectId, String assetTypes, String model, List<BatchCandidate> candidates) {
    }

    /** [v162e-5] POST /assets/generate-batch 的返回。
     *  新增 createdAt：前端拿到后**立刻乐观插入任务列表**（毫秒级出现），
     *  不必等下一次轮询（原来要等 4~15s，用户以为没提交成功）。 */
    public record BatchGenResp(Boolean success, String taskId, Integer total, String warning, String createdAt) {
    }

    /** [v162e-5] 前端乐观插入任务树用的子项（提交时前端已知道勾选了哪些候选） */
    public record BatchGenChild(String kind, String name) {
    }

    /** [v118] POST /assets/extract-batch：从剧本抽取资产（只建记录，不生成图片）
     *   candidates 由前端勾选（kind/name/desc），已存在（同项目同名同 kind）自动跳过 */
    public record ExtractBatchReq(String projectId, List<BatchCandidate> candidates) {
    }

    public record ExtractBatchResp(Boolean success, Integer count, Integer skipped, List<String> created, List<String> duplicates) {
    }

    /* ---------------- [v162] 资产图片「一键审核」（批量） ---------------- */

    /** 批量审核的单个目标：assetId 必填；imageId 为空时代表「取该资产当前最新一张草稿图」 */
    public record ReviewBatchItem(String assetId, String imageId) {
    }

    /** POST /assets/review-batch：把多个资产的草稿图一次性批准/拒绝。
     *  status 只接受 approved / rejected（与单张审核同口径）。 */
    public record ReviewBatchReq(List<ReviewBatchItem> items, String status) {
    }

    public record ReviewBatchResp(Boolean ok, Integer total, Integer done, Integer skipped, List<String> failed) {
    }

    /* ---------------- B4 分镜生成 / 视频任务 ---------------- */

    public record ShotsGenReq(String projectId, String episodeId, String model, Double targetDuration,
                              Double dialogueSpeed, Double sceneTargetDuration, Double sceneMaxDuration,
                              Double shotAvgDuration, Double shotMaxDuration, Double lensAvgDuration,
                              Double lensMaxDuration, Integer shotCountLimit,
                              Integer customShotCount, String prompt, String taskId) {
    }

    public record ShotsGenResp(Boolean success, Integer credits, Integer tokens, Integer balance,
                               Integer count, String episodeId, Boolean simulated, String warning,
                               List<ShotDto> shots) {
    }

    /**
     * [v273] 分镜生成前的**时长估算**（纯算术：不调模型、不扣积分、不落库）。
     * <p>解决的是「剧本内容量」和「剧集设定时长」对不上却没人知道的问题：
     * 实测一集 66 句对白按 1.25x 语速读完要 240 秒，而剧集时长设的是 60 秒。
     * 这两个数不可能同时成立，但用户只在成片做出来之后才发现。
     *
     * @param episodeId        实际参与估算的剧集（前端没传时后端取第一集，这里回传让前端知道算的是哪集）
     * @param dialogueLines    对白/旁白**句数**（纯动作行不计）
     * @param dialogueChars    会被读出来的**有效字数**（已剔除「角色：」前缀与（旁白）标记）
     * @param shotCount        按「每分镜承载 shotAvg 秒台词、每幕保底 1 个」算出的分镜数
     * @param speechSeconds    纯读台词所需秒数
     * @param estimatedSeconds 台词 + 动作留白 = 估算成片时长（区间中值）
     * @param minSeconds       下界（每分镜 0.5 秒留白）
     * @param maxSeconds       上界（每分镜 1 秒留白）
     * @param charsPerSecond   实际采用的语速（字/秒）
     * @param targetDuration   用户当前设定的剧集时长；没传则 null
     * @param deviationRatio   estimatedSeconds / targetDuration - 1；没传 target 则 null
     */
    public record DurationEstimateResp(String episodeId, Integer dialogueLines, Integer dialogueChars,
                                       Integer shotCount, Double speechSeconds, Double estimatedSeconds,
                                       Double minSeconds, Double maxSeconds, Double charsPerSecond,
                                       Double targetDuration, Double deviationRatio) {
    }

    /** [v56b] imageUrls=多资产参考图（≥2 张走网关 images[]）；imageUrl 保留兼容旧调用
        [v113] prompt=前端提示词框完整内容（原样提交，后端优先使用不再自行拼接漏内容） */
    public record ShotVideoGenReq(String aspectRatio, String resolution, String model,
                                  Object parameters, String imageUrl, List<String> imageUrls,
                                  String prompt,
                                  /* [v151] 图生视频子模式：`firstlast` = 首尾帧（需恰好 2 张，
                                     上游按 role=first_frame/last_frame 下发）；空 = 首帧图生/参考生视频 */
                                  String imageSubMode,
                                  /* [v152] 参考生视频模式的「首帧 / 尾帧」取景框（官方 demo 形态）：
                                     Ark 侧三场景互斥，参考生只能用 reference_image，首尾帧靠提示词表达。
                                     这两个字段 = 用户在本框里选中的两张图，后端据此
                                     ① 与参考图合并（首帧在前、尾帧在后）② 提示词前自动补
                                     「首帧为 [ImageN] / 尾帧定格为 [ImageM]」标注。 */
                                  String frameFirstUrl, String frameLastUrl) {
    }

    public record ShotVideoSubmitResp(Boolean ok, Boolean success, String status, String taskId,
                                      String shotId, Integer credits, Integer balance, String warning,
                                      ShotDto shot) {
    }

    public record ShotVideoPollResp(ShotDto shot, String status, Integer progress, String url,
                                    String error) {
    }

    public record ShotVideoCancelResp(ShotDto shot, Integer refunded, Integer balance) {
    }

    public record ShotRegenResp(Boolean success, Integer credits, Integer tokens, Integer balance,
                                String warning, ShotDto shot) {
    }

    /** [v65-问题1] LLM 提示词扩写请求：model 可选（默认用启用的 chat 模型） */
    public record PromptExpandReq(String model) {
    }

    /** [v65-问题1] LLM 提示词扩写响应 */
    public record PromptExpandResp(Boolean ok, String expandedPrompt, Integer credits, Integer tokens,
                                   Integer balance, String providerName, Boolean simulated, String warning) {
    }

    /** [v130] 提示词优化请求：direction 优化方向（必填），model 可选 */
    public record PromptOptimizeReq(String direction, String model) {
    }

    /* ---------------- v69：角色描述 AI 生成（通读剧本） ---------------- */

    /** [v69] 角色描述生成请求：character 目标角色名；model 可选（默认启用的 chat 模型） */
    public record CharacterDescExpandReq(String character, String model) {
    }

    /** [v69] 角色描述生成响应（复用 PromptExpandResp 结构） */
    public record CharacterDescExpandResp(Boolean ok, String character, String description,
                                          Integer credits, Integer tokens, Integer balance,
                                          String providerName, Boolean simulated, String warning) {
    }

    /** [v187] 一键生成全部角色描述（异步）请求：model 可选（缺省走 script 节点配置 → 默认 chat） */
    public record CharacterExpandAllReq(String model) {
    }

    /**
     * [v187] 一键角色描绘受理响应。
     *
     * <p>异步语义：立刻返回 `taskId`（父任务，任务中心据此折叠出 N 个角色子任务），
     * 真正的生成在后端线程池里并行跑，**每个角色一完成就立刻落库**，所以前端
     * 随时刷新都不会丢（这是 v187 修「生成完刷新页面又没了」的关键）。
     */
    public record CharacterExpandAllResp(Boolean ok, String taskId, Integer total,
                                         String modelName, String message) {
    }

    /* ---------------- v66-问题2：镜头视频历史 ---------------- */

    /** 镜头视频历史单条（与 shot_video_history 表对齐）
     *  [v81] 新增 reviewStatus：candidate / approved / rejected
     *  [v114] 新增 coverUrl：视频首帧封面图（历史缩略图优先用，不再显示角色主造型） */
    public record VideoHistoryItem(String id, String shotId, String projectId, String userId,
                                   String videoUrl, String coverUrl, String videoStatus, String modelCode,
                                   String aspectRatio, String resolution, BigDecimal durationSec,
                                   String prompt, String error, java.util.Date createdAt,
                                   String reviewStatus) {
    }

    /** 视频历史查询响应（shotId 为空时为项目级汇总） */
    public record VideoHistoryResp(List<VideoHistoryItem> items) {
    }

    /* ---------------- v89：分镜镜头（一个分镜拆多个镜头 SH01/SH02...） ---------------- */

    /** 分镜镜头单条（与 shot_lenses 表对齐）。
     *  [v154 导演表] cameraPosition 语义由「自由句」收敛为「机位角度枚举」，并新增
     *  axis（轴线）/ beat（节拍）/ soundDesign（声音设计）三个导演字段。 */
    public record ShotLensDto(String id, String shotId, String projectId, Integer lensNo, String title,
                              String shotSize, String cameraPosition, String cameraMovement, String mood,
                              String cameraDescription, String characterAction,
                              String originalDialogue, BigDecimal durationSec,
                              String axis, String beat, String soundDesign) {
    }

    /** 分镜镜头列表 */
    public record ShotLensListResp(List<ShotLensDto> items) {
    }

    /** 镜头生成请求：count<=0 按分镜时长自动决定；model 为空取默认 chat 模型。
     *  [v139] lensAvg/lensMax = 单个镜头（lens）的目标/最大时长（秒），为空时由后端默认值兜底。 */
    public record ShotLensGenReq(String model, Integer count, String prompt, Double lensAvg, Double lensMax) {
    }

    /* ---------------- B5 剧本模板 / 导入 ---------------- */

    public record ImportError(Integer line, String reason) {
    }

    public record ScriptImportResp(Boolean success, Integer totalEpisodes, Integer totalScenes,
                                   List<EpisodeDto> episodes, List<ImportError> errors,
                                   Boolean autoAssetStarted, String autoAssetWarning) {
    }

    /* ---------------- [v275] 剧本导入：大模型理解 + 预览确认 ----------------
       「预览 → 确认」两段式：preview 只识别不落库，把**完整结构**回给前端；
       用户确认后前端把同一份结构原样提交给 commit 落库。
       好处是后端无需缓存/会话（服务重启、多实例都不影响），且以后要支持「预览里手动改两行再导入」时
       只需在前端编辑 body，后端契约不变。 */

    /** 一条对白（旁白不进来，与正则链路口径一致：旁白只进 content） */
    public record ScriptDialogueDto(String speaker, String line) {
    }

    /** 一幕。字段与 ScriptImportService.ImportedScene 一一对应（dn/io 由后端按 content 重新推断，
     *  不放进契约，避免前端能伪造出「白天/室内」这类影响分镜与出图的枚举值）。 */
    public record ScriptSceneDto(String title, String content, List<String> chars, List<String> props,
                                 List<ScriptDialogueDto> dialogues) {
    }

    public record ScriptEpDto(Integer episodeNo, String title, List<ScriptSceneDto> scenes) {
    }

    /** 整篇结构：预览回给前端、确认时前端原样交回 */
    public record ScriptBodyDto(List<ScriptEpDto> episodes,
                                /* [v280] 识别出的剧本标签（3~7 个为宜）。随 body 一起交回 commit，
                                   所以预览里改过的标签也能落库 —— 不依赖服务端会话 */
                                List<String> tags) {
    }

    /** 识别预览：engine=regex（行首规则命中）/ ai（大模型理解）
     *  aiTokens/aiCredits = 本次智能识别的真实用量与扣费（走正则时恒为 0，AI 没被采用时也已全额退回）；
     *  balance = 本次操作后的真实余额（前端直接显示，不再自己算）。 */
    public record ScriptPreviewResp(String engine, String aiNote, Integer totalEpisodes,
                                    Integer totalScenes, Integer totalDialogues, Integer totalChars,
                                    Integer totalProps, Integer unclassified, Integer totalLines,
                                    List<ImportError> errors, List<String> warnings,
                                    Integer aiTokens, Integer aiCredits, Integer balance,
                                    ScriptBodyDto body) {
    }

    /** 确认导入请求：body 即 preview 返回的 ScriptBodyDto */
    public record ScriptCommitReq(String projectId, String sourceName, String engine, ScriptBodyDto body,
                                  Boolean autoAssets) {
    }

    /** [v279] 粘贴文字导入的识别预览请求（不经过文件上传） */
    public record ScriptPreviewTextReq(String projectId, String text) {
    }

    /* ---------------- B6 视频拆解（外链导入 / 本地上传 → 剧本初稿） ---------------- */

    /** 拆解请求：url 模式传 link；file 模式先 POST /video-reverse/upload 拿 uploadToken。
     *  [B6] save=false 只拆解不落库（预览）；save=true 落库到 projectId（为空则新建项目）。
     *  [v164] 新增 taskId：拆解任务改成「任务中心可追踪」后，**id 由前端生成**并随请求提交。
     *  为什么要前端定 id：接口都走异步，前端要能在 HTTP 返回前就本地乐观插入一条任务卡；
     *  若 id 由后端生成，前端无法预知 key，只能等轮询回来才出现（用户要求「毫秒级」）。
     *  id 同时是 script_tasks.id → 右侧任务列表直接按它显示、取消接口也按它调用。 */
    public record VideoReverseReq(String source, String link, String uploadToken,
                                  String projectId, String projectName, Boolean save,
                                  /* [v164] 前端预生成的拆解任务 id（= script_tasks.id），可空（后端兜底生成） */
                                  String taskId,
                                  /* [v165-优化点2] 落库参数随「开始任务」一起提交：
                                     用户原话「视频拆解完成之后，不需要再弹那个视频拆解的框再让用户确认」——
                                     即发起时填的项目名/画面比例/集数/风格/一键生成终点就是最终口径，
                                     拆解跑完由后端**自动落库**，不再回来点第二次「确认导入」。
                                     这些字段此前只在 commit 接口上传（见 VideoReverseCommitReq 同名参数）。 */
                                  String projectType, String aspectRatio, Integer totalEpisodes,
                                  String styleId, String autoLastStage,
                                  String autoVideoModel, String autoResolution) {
    }

    /** 拆解任务提交响应：taskId 用于轮询 /video-reverse/task/{id}
     *  [v164] 补 projectId：任务中心卡片点击要跳到「剧本编辑页」，而拆解提交时才刚知道目标项目
     *  （挂已有项目入口传的 projectId、新建项目入口此刻还没有），故回传给前端做乐观卡片的跳转目标。 */
    public record VideoReverseSubmitResp(Boolean ok, String taskId, String message, String projectId) {
    }

    /** 确认落库请求：projectId 为空则用 projectName 新建项目。
     *  [v162] 补新建项目所需的基础信息（用户优化点1/12：「导入视频下面填写项目的时候，
     *  要有新建项目的那些信息」，明确为「题材 + 画面比例 + 集数」）——
     *  此前后端写死 type="短剧" / aspectRatio="9:16" / totalEpisodes=大模型推断，
     *  用户在导入弹窗里选不了，导入完还得再进项目设置改一遍。 */
    public record VideoReverseCommitReq(String taskId, String projectId, String projectName,
                                        /* 项目题材（短剧/漫剧），空则短剧 */
                                        String projectType,
                                        String aspectRatio,
                                        Integer totalEpisodes,
                                        /* [v163-需求4] 一键生成：导入落库后自动接一条流水线，
                                           只跑到该阶段为止（storyboard/lens/asset/prompt/video/compose）。
                                           空/null = 不触发（仅导入）。
                                           ⚠️ 起点由后端固定为 asset —— 拆解已落库 剧本/幕/分镜/镜头/资产，
                                           重跑 storyboard/lens 纯属白扣费，故不开放给前端。 */
                                        String autoLastStage,
                                        /* 一键生成用的视频模型 / 分辨率（空则后端默认 seedance-mini + 480P） */
                                        String autoVideoModel,
                                        String autoResolution) {
    }

    /** [B6-fix] 确认落库响应：单独带 projectId（原先误用 VideoReverseSubmitResp.message 承载 → 前端取不到）
     *  [v163-需求4] 补 episodeId / pipelineId：一键生成时前端要拿 episodeId 定位新集、
     *  拿 pipelineId 打开流程进度（null = 本次未起流程）。 */
    public record VideoReverseCommitResp(Boolean ok, String projectId, Integer episodes, Integer scenes,
                                         Integer shots, Integer assets, String message,
                                         String episodeId, String pipelineId) {
    }

    /** 上传先行响应：uploadToken 供拆解时引用（避免把整个视频塞进 JSON 请求体） */
    public record VideoReverseUploadResp(Boolean ok, String uploadToken, String fileName,
                                         Long sizeBytes, String message) {
    }

    /** 拆解出的单个分镜（预览用；落库时映射到 shots 行） */
    public record ReversedShotDto(Integer shotNo, String sceneNo, Integer startSec, Integer durationSec,
                                  String title, String shotSize, String cameraAngle, String cameraMovement,
                                  String visualDescription, String motionDescription, String characterAction,
                                  String promptImage, String promptVideo, String dialogue, String narration) {
    }

    /** 拆解出的单个资产（预览用；落库时映射到 assets 行） */
    public record ReversedAssetDto(String kind, String name, String description, String promptImage) {
    }

    /** [v162] 拆解出的单个镜头（分镜内的一个切点区间，SH01/SH02…） */
    public record ReversedLensDto(Integer lensNo, Integer startSec, Integer durationSec, String title,
                                  String shotSize, String cameraAngle, String cameraMovement,
                                  String description, String characterAction, String dialogue) {
    }

    /** [v162] 拆解出的一个分镜（含其镜头列表）——「分镜 → 镜头」二级结构 */
    public record ReversedShotGroupDto(Integer shotNo, String sceneNo, Integer startSec, Integer durationSec,
                                       String title, String shotSize, String cameraAngle, String cameraMovement,
                                       String visualDescription, String motionDescription, String characterAction,
                                       String promptImage, String promptVideo, String dialogue, String narration,
                                       List<ReversedLensDto> lenses) {
    }

    /** 拆解结果（预览）：episodes 为集-幕层级，shots/assets 为平铺列表
     *  [v162] 新增 groups = 「分镜 → 镜头」二级结构（与落库结果一致）；
     *  shots 保留平铺视图以兼容旧前端，两者数据同源。
     *  [v172-优化点4] 新增 sourceVideoUrl = 源视频地址（优先 MinIO 永久对象 URL，不再删除）。 */
    public record VideoReverseResultDto(String videoType, Boolean hasDialogue, Boolean hasNarration,
                                        String summary, String visualStyle, String title,
                                        String logline, String coverUrl, Integer durationMs,
                                        String sourceVideoUrl,
                                        List<EpisodeDto> episodes, List<ReversedShotDto> shots,
                                        List<ReversedShotGroupDto> groups,
                                        List<ReversedAssetDto> assets) {
    }

    /** 拆解任务状态：status=queued|running|done|failed，stage 为当前阶段文案（前端内联进度用） */
    public record VideoReverseTaskResp(String taskId, String status, String stage, Integer progress,
                                       String error, String projectId, VideoReverseResultDto result) {
    }

    /* ---------------- B5 租户子后台 ---------------- */

    public record TrendPoint(String date, Integer credits) {
    }

    public record TnDashboardResp(Integer userCount, Integer projectCount, Integer totalConsumption,
                                  List<TrendPoint> trend) {
    }

    public record TnStatsResp(Long callCount, Long consumption, BigDecimal rechargeAmount) {
    }

    public record TnUser(String id, String username, String nickname, String phone, Integer credits,
                         String status, String role, String memberLevel, String createdAt) {
    }

    public record TnUsersResp(List<TnUser> users) {
    }

    public record TnUserResp(TnUser user) {
    }

    public record TnAddUserReq(String phone, String nickname, Integer initialCredits, String password) {
    }

    public record TnAdjustCreditsReq(Integer amount, String remark) {
    }

    public record TnAdjustResp(Boolean ok, Integer balance) {
    }

    public record TnProject(String id, String name, String type, String status, String createdAt) {
    }

    public record TnProjectsResp(List<TnProject> projects) {
    }

    public record TnConsumptionResp(List<TxDto> transactions) {
    }

    public record OkCountResp(Boolean ok, Integer count) {
    }

    public record TnModelIdsReq(List<String> modelIds) {
    }

    public record TnPendingAsset(String id, String kind, String name, String description, String imageUrl,
                                 String status, Object tags, String visibility, String publicStatus,
                                 String rejectReason, String projectId, String userId, String createdAt,
                                 String submitter, String projectName) {
    }

    public record TnPendingAssetsResp(List<TnPendingAsset> assets) {
    }

    public record TnCode(String id, String code, Integer credits, Integer status, String usedBy,
                         String usedAt, String expireAt, String remark, String createdAt) {
    }

    public record TnCodesResp(List<TnCode> codes, Integer total) {
    }

    public record TnCodeGenReq(Integer count, Integer credits, Integer expireDays, String remark) {
    }

    public record TnCodeGenResp(List<TnCode> codes, Integer count) {
    }

    public record TnVoidReq(List<String> ids) {
    }

    public record TnVoidResp(Boolean ok, Integer affected) {
    }

    public record TnHistoryResp(List<TnCode> records) {
    }

    /* ---------------- [v77] 视觉风格 ---------------- */

    /** 风格条目：scope = system（系统预设）| user（用户自建）
     *  [v280] 新增 styleCategory（真人 / 3D / 2D，空串=未分类）—— 前后台都靠它做分类筛选。
     *  ⚠️ 加字段后必须同步 VisualStyleService.toDto 与 AdminVisualStyleService.toDto 两处构造点。 */
    public record VisualStyleDto(String id, String scope, String styleCategory, String name, String definition,
                                 String imageUrl, Integer sortNo, String createdAt) {
    }

    public record VisualStyleListResp(List<VisualStyleDto> styles) {
    }

    /** 新建用户风格：名称必填；定义与图片可选（定义不填 = 不强限定画面风格）
     *  [v280] styleCategory 可选：用户自己知道自己的风格属于真人/3D/2D 时可以直接归类 */
    public record VisualStyleCreateReq(String name, String definition, String imageUrl, String styleCategory) {
    }

    /** 某项目当前选中的风格（projectId 传空/不传 = 个人资产库那一份） */
    public record VisualStyleSelectionResp(String projectId, String styleId, String styleName, String definition) {
    }

    public record VisualStyleSelectionReq(String projectId, String styleId) {
    }

    /* ---------------- [v78] admin 视觉风格库 + 任务提示词模板 ---------------- */

    /** 管理员新增/编辑系统风格：名称必填；定义/图片可选 */
    public record AdminVisualStyleSaveReq(String name, String definition, String imageUrl, Integer sortNo,
                                          /* [v280] 风格分类：真人 / 3D / 2D（空串=未分类） */
                                          String styleCategory) {
    }

    /* ---------------- [v236b] 系统音色库 ----------------
       用户端只读（GET /voices/presets，只返回启用的）；
       管理端全量增删改（/admin/voice-presets）。 */

    /** 音色条目。status 仅管理端有意义，用户端恒为 enabled。 */
    /**
     * [v236c] 系统音色条目。
     *
     * <p>只有「名字 + 音频」两个实质字段：音色的载体就是那段参考音频（写进 assets.voice_url
     * 后作为 Seedance reference_audio 交给上游）。voice_id / 性别 / 年龄段等字段已随 V29 删除 ——
     * 它们属于 TTS 配音那条链，与「给角色配声线」无关。
     *
     * <p>{@code description} 是 v236c-2 补回的**纯展示**字段（帮用户挑音色时读一眼），
     * 不写进提示词；写进提示词的是 {@code assets.voice_desc}。
     */
    public record VoicePresetDto(String id, String name, String audioUrl, String description,
                                 Integer sortNo, String status) {
    }

    public record VoicePresetListResp(List<VoicePresetDto> items) {
    }

    /** [v236c] 资产「选系统音色」的请求体：只传音色 id，音频地址由后端从库里取。 */
    public record VoicePresetPickReq(String presetId) {
    }

    /**
     * 新增/编辑音色。name、audioUrl 必填（音频先经 /admin/voice-presets/upload-audio 上传拿 URL）。
     *
     * <p>编辑语义固定为「传 null = 不修改」：{@code description} / {@code sortNo} / {@code status}
     * 不传即保留原值（传空串则清空描述）。
     */
    public record VoicePresetSaveReq(String name, String audioUrl, String description,
                                     Integer sortNo, String status) {
    }

    /** 任务提示词模板条目 */
    public record PromptTemplateDto(String id, String node, String purpose, String name, String template,
                                    Integer enabled, Integer sortNo, String createdAt, String updatedAt) {
    }

    public record PromptTemplateListResp(List<PromptTemplateDto> items) {
    }

    /** 管理员新增/编辑提示词模板 */
    public record PromptTemplateSaveReq(String node, String purpose, String name, String template, Integer enabled, Integer sortNo) {
    }

    /* ---------------- [v184] 剧本生成五阶段工作流 ---------------- */

    /**
     * 阶段清单条目。
     *
     * <p>⚠️ 能力边界（后台改不了的）：每步**吃上游什么产物、产出写到哪张表**是代码决定的
     * （{@code stageCode} 决定分派逻辑），因此**不支持任意新增阶段** —— 新增一个阶段后端不知道
     * 该往哪落库。后台能做的是：改步骤名 / 改顺序 / 开关某步 / 换该步模型 / 改该步提示词正文
     * （提示词正文不在本行返回，前端按 {@code promptNode} 去 prompt_templates 取，单一数据源）。
     */
    public record WorkflowStageDto(String id, String stageCode, String stageName, String promptNode,
                                   String stageDesc, Integer sortNo, Integer enabled,
                                   String modelCode, Integer perEpisode) {
    }

    public record WorkflowStageListResp(List<WorkflowStageDto> stages) {
    }

    /** 管理员更新某阶段（stageCode / id 定位后更新；null 字段保持原值） */
    public record WorkflowStageSaveReq(String stageName, String stageDesc, Integer sortNo,
                                       Integer enabled, String modelCode, Integer perEpisode) {
    }

    /** 生成返回体（admin 生成系统风格封面图） */
    public record GenImageResp(Boolean ok, String imageUrl, String reason) {
    }

    /* ---------------- [v120] admin 对象存储配置 ---------------- */

    /** 存储配置（后台展示/回填：secretKey 脱敏，hasSecretKey 标记是否已配置） */
    public record StorageConfigDto(String type, String endpoint, String accessKey, String secretKey,
                                   String bucket, String publicBase, Boolean enabled,
                                   Boolean hasSecretKey, Boolean hasAccessKey) {
    }

    public record StorageConfigGetResp(StorageConfigDto config) {
    }

    /** 保存存储配置：type=local|minio；secretKey 留空表示不修改（沿用已存值） */
    public record StorageConfigSaveReq(String type, String endpoint, String accessKey, String secretKey,
                                       String bucket, String publicBase, Boolean enabled) {
    }

    /** 保存结果：currentType=当前生效存储类型（保存后已即时切换） */
    public record StorageConfigSaveResp(Boolean ok, String currentType, String message) {
    }

    /** [v120c] 存储迁移请求：把存量 URL（本地 MinIO / localhost 文件）迁移到目标 MinIO */
    public record StorageMigrateReq(String endpoint, String accessKey, String secretKey,
                                    String bucket, String publicBase) {
    }

    /** [v120c] 存储迁移结果 */
    public record StorageMigrateResp(Boolean ok, Integer scanned, Integer migrated, Integer failed,
                                     Integer replacedRows, String message) {
    }

    /* ---------------- [B6-需求3] admin 火山虚拟人像库配置 ---------------- */

    /** 火山人像库配置（后台展示/回填：AK/SK 脱敏，hasAccessKey/hasSecretKey 标记是否已配置） */
    public record VolcAssetConfigDto(String accessKey, String secretKey, String assetGroupId,
                                     String projectName, Boolean enabled,
                                     Boolean hasAccessKey, Boolean hasSecretKey, String updatedAt) {
    }

    public record VolcAssetConfigGetResp(VolcAssetConfigDto config) {
    }

    /** 保存配置：AK/SK 留空表示不修改（沿用已存值）；assetGroupId 由用户在火山控制台创建后填入 */
    public record VolcAssetConfigSaveReq(String accessKey, String secretKey, String projectName,
                                         String assetGroupId, Boolean enabled) {
    }

    /** 保存结果：message 为保存后状态说明（是否可开始同步） */
    public record VolcAssetConfigSaveResp(Boolean ok, Boolean ready, String message) {
    }

    /** 凭据连通性自检请求：AK/SK 留空则用已存值 */
    public record VolcProjectDiscoverReq(String accessKey, String secretKey, String projectName) {
    }

    /** 凭据自检结果：projectName 为实际使用的项目名（默认 default） */
    public record VolcProjectDiscoverResp(Boolean ok, String projectName, String groupId, String message) {
    }

    /** 同步统计（配置页展示：已同步素材数 / 最近一次错误） */
    public record VolcAssetStatsResp(Integer total, Integer synced, Integer pending) {
    }

    /** 批量补齐结果：queued 为本次排队上传的资产数（异步执行，完成看统计数字与日志） */
    public record VolcSyncPendingResp(Integer queued, Integer skippedNoImage, Boolean truncated, String message) {
    }

    /**
     * [v175-需求5] 单资产重推结果。返回资产基础信息让管理员能确认是「重推了正确的那一条」；
     * 上传结果需异步看日志/统计。prevVolcId 方便管理员判断「是首次同步还是覆盖旧素材」。
     */
    public record VolcResyncAssetResp(String assetId, String name, String kind, String prevVolcId, String message) {
    }

    /* ---------------- [v162e-4] admin 系统配置（并发度等，后台可改热生效） ---------------- */

    /** 单条配置项（后台表单一行）。valueType 决定输入框类型；modified=是否已偏离默认值 */
    public record SysConfigItemDto(String key, String value, String defaultValue, String group,
                                   String valueType, String name, String remark,
                                   Boolean modified, String updatedAt, String updatedBy) {
    }

    /** 配置列表：按 group 分好组，后台直接渲染分页签 */
    public record SysConfigListResp(List<String> groups, List<SysConfigItemDto> items,
                                    Integer keyConcurrency, Long keyMinGapMs) {
    }

    /** 保存配置：values 为 key->value 的部分更新（只提交改动过的项即可） */
    public record SysConfigSaveReq(Map<String, String> values) {
    }

    /** 保存结果：保存后立即热生效，这里回显生效值供后台确认 */
    public record SysConfigSaveResp(Boolean ok, Integer imageBatchSize, Integer imageTaskConcurrency,
                                    Integer keyConcurrency, Long keyMinGapMs, String message) {
    }

    /* ---------------- [v236] 视频复刻：参考视频音频自动转字幕（火山 MediaKit ASR） ---------------- */

    /**
     * 请求：把某个分镜的参考视频原声转成带时间戳的台词。
     *
     * <p>shotId 用于鉴权（校验分镜归属当前用户）与写日志；videoUrl 由前端传当前选中的
     * 第一段参考视频。要求前端显式传 URL 而非后端查库，是因为用户可能在剪裁面板里
     * 刚加了参考视频还没落到 shots 表，传参能保证「所见即所得」。
     */
    public record AsrExtractReq(String shotId, String videoUrl) {
    }

    /** 单段字幕（start/end 单位秒）。 */
    public record AsrSegmentDto(Double start, Double end, String text) {
    }

    /**
     * 响应：{@code text} 是已拼好时间戳的多行文本（直接塞进提示词框），
     * {@code segments} 供前端做结构化展示或二次编辑。
     */
    public record AsrExtractResp(Boolean ok, String text, List<AsrSegmentDto> segments,
                                 Double durationSec, String taskId, String audioUrl, String warning) {
    }

    /* ================= [v237] 口播视频生成 ================= */

    /**
     * 提交提示词生成。
     *
     * @param sourceKind     upload / link
     * @param sourceUrl      源视频地址（upload 传上传后拿到的 URL；link 传解析出的直链）
     * @param refImages      参考图 URL 数组，按上传顺序，最多 9 张
     * @param segmentSeconds 分段档位 15 / 30，决定用哪张后台模板
     * @param refKinds       [v240] 用户在「分类确认」页确认过的每张图类目（可空 = 前端没走分类）
     */
    public record NarrationSubmitReq(String sourceKind, String sourceUrl,
                                     List<String> refImages, Integer segmentSeconds,
                                     List<NarrationRefKind> refKinds) {
    }

    /** 提交响应：只回 taskId，前端据此轮询（关窗后任务继续跑）。 */
    public record NarrationSubmitResp(String taskId) {
    }

    /**
     * 任务状态。
     *
     * @param status        running / done / failed
     * @param currentStep   当前步骤文案（内联展示，不弹窗）
     * @param resultPrompt  生成结果全文（done 时有值，含「片段N：」标识）
     * @param fragmentCount 解析出的片段数
     */
    public record NarrationTaskDto(String id, String status, String currentStep, Integer segmentSeconds,
                                   List<String> refImages, String sourceKind, String sourceUrl,
                                   String resultPrompt, Integer fragmentCount, String error) {
    }

    /**
     * [v239] 右侧任务栏列表项。
     *
     * <p>为什么不复用 {@link NarrationTaskDto}：那份带 {@code resultPrompt} 全文（几千上万字），
     * 而任务栏每 5~15s 就要拉一次、一次可能 30 条 —— 传全文纯属浪费带宽。
     *
     * @param status      running / done / failed（孤儿 running 在列表里会被展示成 failed）
     * @param projectId   已落库生成的项目 id（空 = 还没点「下一步」建项目）
     * @param createdAt   开始时间（任务卡第 2 行 / 总耗时基准）
     */
    public record NarrationTaskBriefDto(String id, String status, String currentStep, Integer segmentSeconds,
                                        Integer fragmentCount, String projectId, String error,
                                        String createdAt, String updatedAt) {
    }

    /** 任务栏列表响应 */
    public record NarrationTaskListResp(List<NarrationTaskBriefDto> tasks) {
    }

    /**
     * [v240] 参考图分类：提交。
     *
     * @param refImages  原图 URL，按上传顺序（图片1…图片N）
     * @param thumbImages 缩略图 URL（分类用，省 token），与 refImages 一一对应；空/缺失则回退原图
     */
    public record NarrationClassifyReq(List<String> refImages, List<String> thumbImages) {
    }

    /** [v240] 分类提交响应 */
    public record NarrationClassifySubmitResp(String taskId) {
    }

    /**
     * [v240] 单张图的分类结果（归一化后，前端直接展示/可改）。
     *
     * @param kind        character / scene / prop / costume / hairstyle / shoes / unknown
     * @param confidence  0~1，<0.6 在 UI 上标「待确认」且默认不勾
     * @param evidence    模型给的一句话依据（便于用户判断要不要改）
     * @param age         [v242] 仅 characters 有值：婴儿/幼儿/儿童/少年/青年/成年/中年/老年/高龄
     *                    （落人物资产时要建「年龄段」节点，没它就建不出三级树）
     */
    public record NarrationClassifyItem(Integer index, String kind, String name,
                                        Double confidence, String evidence, String age) {
    }

    /**
     * [v240] 分类任务状态（弹窗内轮询，不关窗）。
     *
     * @param items done 时有值，长度恒等于图片张数（缺的补 unknown）
     */
    public record NarrationClassifyDto(String id, String status, String currentStep,
                                       List<NarrationClassifyItem> items, String error) {
    }

    /** [v240] 上传响应：原图 + 分类用缩略图（缩略图失败时与 url 相同） */
    public record NarrationUploadResp(String url, String thumbUrl) {
    }

    /**
     * [v240] 参考图分类完成后的「用户确认结果」，随生成提示词一起提交。
     *
     * @param index 图片序号（1 起）
     * @param kind  最终类目（用户可能改过模型给的）
     * @param name  最终名称（空表示用户没填）
     * @param age   [v242] 人物专用年龄段中文名（空 = 落库时按「青年」兜底）
     */
    public record NarrationRefKind(Integer index, String kind, String name, String age) {
    }

    /**
     * 落库：按生成结果建项目 + 分镜。
     *
     * @param needScript 默认 false（用户明确「默认选中不需要剧本」）；
     *                   传 null 也按 false 处理 —— 与 ProjectService.create 的「null = 需要」**相反**，
     *                   故这里显式兜底 false，不能直接透传。
     */
    public record NarrationCommitReq(String taskId, String projectName, Integer totalEpisodes,
                                     String styleId, String aspectRatio, String videoResolution,
                                     Boolean needScript) {
    }

    /** 落库响应：新建项目 id + 实际创建的分镜数。 */
    public record NarrationCommitResp(String projectId, Integer shotCount, Integer fragmentCount) {
    }

    /* ==================== [v266] 跳舞复刻 ==================== */

    /**
     * 跳舞复刻落库：素材已经过「识别资产」确认，这里一次性建出
     * 「项目 + 1 集 + 1 幕 + 1 分镜」，分镜上挂**人物参考图**与**参考视频**。
     *
     * <p>与口播的区别（也是不复用 {@code NarrationCommitReq} 的原因）：
     * <ul>
     *   <li>没有剧本/提示词阶段 —— 不解析片段，恒定 1 个分镜；</li>
     *   <li>多一个**参考视频**要落到 {@code shots.ref_video_url(s)}；</li>
     *   <li>分镜的 {@code generation_params} 直接写 {@code mode=video_replica}，
     *       制作页据此按复刻下单（见 {@code ShotGenService.isReplicaMode}）。</li>
     * </ul>
     *
     * @param characterImageUrl 人物图公网 URL（识别资产确认后那一张）
     * @param characterName     人物名（识别结果，用户可改；空则按「主角」兜底）
     * @param characterAge      年龄段中文名（空则按「青年」兜底，落三级树要用）
     * @param referenceVideoUrl 参考视频公网 URL（原始舞蹈视频，不是深度视频）
     * @param durationSec       参考视频真实时长（前端量过）；用于落分镜时长，上限 15
     */
    /** @param replicaMode [v268] 复刻档位 standard / enhance（决定用哪套提示词模板，缺省=enhance）
     *  @param keepAudio   [v268] 保留参考视频里的音乐和节奏：生成完成后把音轨合成回成片（缺省=保留）
     *  @param depthVideoUrl [v269] **深度动捕产物**（浏览器内把原视频转成的深度图视频，webm/无声）——
     *         它才是实际下发给模型的参考视频；空 / 非法时回落 {@code referenceVideoUrl}。
     *         为什么要单独一个字段：深度视频由浏览器现场生成、每次都是新文件，
     *         不能拿它当 {@code ref_video_url}（会破坏 UI 回放与 2 分钟幂等键），
     *         也不能拿它当音轨来源（它天生没有音轨）—— 三者的身份必须分开。 */
    public record DanceCommitReq(String characterImageUrl, String characterName, String characterAge,
                                 String referenceVideoUrl, Double durationSec,
                                 String projectName, String aspectRatio, String videoResolution,
                                 String replicaMode, Boolean keepAudio, String depthVideoUrl) {
    }

    /**
     * @param idempotent true = 命中了「同一段参考视频刚刚建过」的兜底，返回的是已有项目
     */
    public record DanceCommitResp(String projectId, String shotId, Boolean idempotent) {
    }

    /* ==================== [v271] skill 库 ==================== */

    /** skill 列表项：**不含正文**（列表里几十条正文会有几百 KB，编辑时再用 detail 取）。 */
    public record SkillDto(String id, String code, String name, String description, String node,
                           String version, String source, Integer enabled, String scope,
                           String tenantId, Integer priority, Integer charCount,
                           String createdAt, String updatedAt) {
    }

    public record SkillListResp(List<SkillDto> items) {
    }

    public record SkillVersionDto(String id, String version, String name, String note, String createdAt) {
    }

    /** 详情：正文 + 版本历史 + 已绑定的项目（回显用） */
    public record SkillDetailResp(SkillDto skill, String body,
                                  List<SkillVersionDto> versions, List<String> boundProjectIds) {
    }

    /**
     * 保存（新建/更新）。
     *
     * <p>{@code id} 为空 = 新建；非空 = 更新（更新会自动写一条版本历史）。
     * {@code note} 是本次改动备注，写进版本历史，回滚时看得懂。
     */
    public record SkillSaveReq(String id, String code, String name, String description, String node,
                               String version, Integer enabled, String scope, Integer priority,
                               String body, String note) {
    }

    /**
     * 导入 .md。
     *
     * <p>{@code node} 由后台下拉选择传进来 —— **不从 frontmatter 猜**：
     * 标准 SKILL.md 里没有「绑定到哪个节点」这个概念，猜错就是静默不生效。
     */
    public record SkillImportReq(String filename, String content, String node) {
    }

    /** 校验结果：errors 阻塞保存；warnings 只提示不拦。 */
    public record SkillValidateResp(Boolean ok, List<String> errors, List<String> warnings) {
    }

    /** 校验入参：id 是编辑场景下传自身 id，避免与自己比出「冲突」 */
    public record SkillValidateReq(String id, String node, String body) {
    }

    /** 项目绑定 skill（全量覆盖：传空列表 = 清空，回到全局默认） */
    public record SkillBindReq(List<String> skillIds) {
    }

    public record SkillBindResp(List<String> skillIds) {
    }

    /* ================= [v274] 团队成员与权限 ================= */

    /**
     * 团队成员条目。phone 已脱敏 —— 协作界面不该把成员完整手机号铺在列表里。
     *
     * @param myRole    当前用户在团队里的角色（用于前端灰掉自己不能做的操作）
     * @param canManage 当前用户能否邀请/改角色/移除（前端据此决定是否渲染管理入口）
     */
    public record TeamMemberDto(String id, String userId, String username, String nickname,
                                String phone, String role, String status, String joinedAt) {
    }

    public record TeamMembersResp(List<TeamMemberDto> members, String myRole, boolean canManage) {
    }

    /** 邀请入参：account 支持手机号或用户名（只允许已注册账号） */
    public record TeamInviteReq(String account, String role) {
    }

    public record TeamRoleReq(String role) {
    }

    /* ================= [v274] 剧本 / 分镜 版本历史 ================= */

    /** @param summary 人话摘要，如「3 集 12 幕 64 条对白」；列表页直接显示它，不解析快照 */
    public record VersionDto(String id, String kind, int versionNo, int itemCount,
                             String summary, String source, String createdAt) {
    }

    public record VersionsResp(List<VersionDto> versions) {
    }

    /** 详情才带 snapshot 正文 —— 列表接口返回正文会把几十 MB 的 JSON 全推给前端 */
    public record VersionDetailDto(String id, int versionNo, String summary,
                                   String createdAt, String snapshot) {
    }

    /* ================= [v274] 系列剧 + 资产跨项目复用 ================= */

    /** @param projectCount 系列下我有权限的项目数（不是全库总数） */
    public record SeriesDto(String id, String name, String description, int projectCount, String createdAt) {
    }

    public record SeriesResp(List<SeriesDto> series) {
    }

    public record SeriesSaveReq(String name, String description) {
    }

    /** 项目归属系列：seriesId 传 null / 空串 = 移出系列 */
    public record ProjectSeriesReq(String seriesId) {
    }

    public record ProjectSeriesDto(String projectId, String seriesId, String seriesName) {
    }

    /**
     * 可复用的源资产（只列根资产）。
     *
     * @param childCount 该角色下的年龄段/造型子资产数量 —— 复用时会一起拷过去
     * @param kind       中文类型（人物 / 场地 / 道具）
     */
    public record ReusableAssetDto(String id, String kind, String name, String imageUrl,
                                   String description, int childCount, int imageCount,
                                   String reviewStatus, String sourceProjectName) {
    }

    public record ReusableAssetsResp(String sourceProjectId, String sourceProjectName,
                                     List<ReusableAssetDto> assets) {
    }

    /** 复用入参：把 sourceProjectId 里的 assetIds（根资产）拷进 targetProjectId */
    public record AssetReuseReq(String targetProjectId, String sourceProjectId, List<String> assetIds) {
    }

    /** @param created 实际新建的资产行数（含子资产）/ @param skipped 已存在同名同类型而跳过的根资产数 */
    public record AssetReuseResp(int created, int skipped, int rootCount, List<String> skippedNames) {
    }

    /** 同系列的项目 id 列表（前端用来在「来源项目」下拉里优先排序 + 打「同系列」标） */
    public record ProjectIdsResp(List<String> ids) {
    }

    /* ================= [v274] 成片分享 ================= */

    /** 分享设置（控制台侧）：没有分享过时 id 为 null */
    public record ShareLinkDto(String id, String projectId, String outputId, String title,
                               boolean enabled, boolean expired, int viewCount,
                               String createdAt, String expiresAt, String url) {
    }

    public record ShareLinkResp(ShareLinkDto share) {
    }

    /** 新建分享入参：expireDays 传 0 或 null = 永不过期 */
    public record ShareCreateReq(String outputId, String title, Integer expireDays) {
    }

    /** 公开分享页的成片条目：url 直接可播，downloadUrl 走后端代理（带附件头，跨域也能存盘） */
    public record SharedOutputDto(String id, int episodeNo, String url, String downloadUrl,
                                  int durationMs, int clipCount, String createdAt) {
    }

    /** 公开分享页数据（**不带任何用户/项目内部 id 之外的隐私字段**） */
    public record SharedPageDto(String code, String title, String projectName, String ownerName,
                                String createdAt, String expiresAt, List<SharedOutputDto> outputs) {
    }

    /* ================= [v293] 真实支付（易支付 epay V2） ================= */

    /**
     * POST /pay/create
     *
     * <p>两种下单方式二选一：{@code packageId} 买套餐，或 {@code money} 自定义金额
     * （按后台配置的汇率折算积分）。两者都不传直接报错，不做默认值猜测。
     *
     * @param type   支付方式 alipay / wxpay，留空用后台默认
     * @param device pc / mobile，影响平台返回 qrcode 还是 jump
     */
    public record PayCreateReq(String packageId, BigDecimal money, String type, String device) {
    }

    /**
     * 下单结果。
     *
     * <p>{@code payType} 决定前端怎么展示：{@code qrcode} 用 payInfo 渲染二维码，
     * {@code jump} 直接 window.location，{@code html} 不推荐使用。
     */
    public record PayCreateResp(String outTradeNo, String payType, String payInfo,
                                BigDecimal amount, Integer credits, String expireAt) {
    }

    /** GET /pay/status：前端轮询用。status 为 paid 时 credits 才有意义 */
    public record PayStatusResp(String status, Integer credits, Integer balance) {
    }

    /**
     * [v299] GET /pay/config：充值页要用的公开配置。
     *
     * <p>为什么要有这个接口：前端原先把「最低 1 元」写死在代码里（`min={1}` + `if (n >= 1)`），
     * 后台把 min_amount 改成 0.1 也毫无作用，用户输 0.1 点支付只会静默没反应。
     * 最低金额、汇率、是否可收款都以后端为准，前端只负责展示。
     */
    public record PayPublicConfigResp(boolean enabled, BigDecimal minAmount,
                                      BigDecimal creditRate, BigDecimal maxAmount) {
    }

    /**
     * 后台支付配置（密钥类字段回传一律掩码）。
     *
     * <p>[v296] {@code provider} 三种取值：off / epay（V2，RSA 私钥）/ epay_v1（V1，MD5 商户密钥）。
     * V1 看 {@code merchantKey}，V2 看 {@code privateKey}，两套凭据互不相干。
     */
    public record PayConfigDto(String provider, Boolean enabled, String gateway, String pid,
                               String merchantKey, String privateKey, String platformPublicKey,
                               String notifyBase, String frontBase, BigDecimal creditRate,
                               BigDecimal minAmount, Boolean ready, String notifyUrl,
                               String returnUrl, String updatedAt) {
    }

    public record PayConfigGetResp(PayConfigDto config) {
    }

    /** 保存入参：privateKey / merchantKey 留空或 ****** = 不修改（与邮件授权码同一套约定） */
    public record PayConfigSaveReq(String provider, Boolean enabled, String gateway, String pid,
                                   String merchantKey, String privateKey, String platformPublicKey,
                                   String notifyBase, String frontBase, BigDecimal creditRate,
                                   BigDecimal minAmount) {
    }

    public record PayConfigSaveResp(Boolean ok, String msg, Boolean ready) {
    }

    /** 测试连接结果：raw 是平台原始返回，排障时直接看它 */
    public record PayTestResp(Boolean ok, String msg, String raw) {
    }

    /* ================= [v292] 本地虚拟人像库 ================= */

    /** 人像库单项。tags 是 JSON 数组字符串，前端自行 parse */
    public record PortraitDto(String id, String name, String source, String volcAssetId,
                              String imageUrl, Integer width, Integer height, String tags,
                              Boolean enabled, Integer sortNo, Boolean isPublic, String createdAt,
                              /* [v303] 该用户给这个形象绑的音色；null=没绑或绑的音色已不可用。
                                 选形象时前端据此自动带出音色。 */
                              String voiceType) {
    }

    /** [v303] 绑定/解绑形象音色。voiceType 传空串即解绑。 */
    public record PortraitVoiceReq(String voiceType) {
    }

    public record PortraitListResp(java.util.List<PortraitDto> items) {
    }

    /**
     * 从火山预置人像库导入。
     *
     * @param assetIds 用户从体验中心复制的一串 asset ID，换行/逗号/空格分隔均可
     * @param tags     给这批人像打的默认标签（可选，逗号分隔）
     */
    public record PortraitImportReq(String assetIds, String tags) {
    }

    /** 导入结果：逐条报告，便于用户看清哪几个 ID 失效了 */
    public record PortraitImportItem(String assetId, Boolean ok, String name, String imageUrl, String error) {
    }

    public record PortraitImportResp(Integer total, Integer success, Integer failed,
                                     java.util.List<PortraitImportItem> items) {
    }

    /** 改名 / 改标签 */
    public record PortraitUpdateReq(String name, String tags) {
    }

    public record PortraitEnabledReq(Boolean enabled) {
    }

    /* ================= [v293] 数字人口播（台词 → TTS → s2v） ================= */

    /**
     * 建任务入参。
     *
     * <p><b>dialogue 就是「数字人说什么」</b> —— 火山 s2v 没有文本字段，
     * 服务端拿到它先合成音频再驱动口型。
     *
     * @param prompt     动作/表情描述（可选，**不决定台词**）
     * @param resolution 720 / 1080
     * @param voiceType  火山音色 ID，空则用配置默认音色
     */
    public record DigitalHumanGenReq(String imageUrl, String dialogue, String voiceType,
                                     String prompt, String resolution, String portraitId) {
    }

    /**
     * 任务状态（前端每秒轮一次，只回必要字段）。
     *
     * <p>[v296] 补 {@code updatedAt}：右侧任务栏的任务卡第 3 行要显示「总耗时」
     * （= updatedAt - startedAt）。原来只给 createdAt，两者相等 → 耗时恒为 0 秒，
     * 卡片看起来像坏了（任务跑了 3 分钟还显示 0s）。
     */
    public record DigitalHumanTaskDto(String id, String status, String currentStep, String imageUrl,
                                      String dialogue, String audioUrl, String videoUrl,
                                      String error, Integer creditsCost, Integer creditsRefunded,
                                      String createdAt, String updatedAt) {
    }

    public record DigitalHumanTaskResp(DigitalHumanTaskDto task, Boolean reused) {
    }

    public record DigitalHumanListResp(java.util.List<DigitalHumanTaskDto> items) {
    }

    /**
     * 台词试听：只做 TTS，不生成视频。
     *
     * <p>单独给一个接口是因为**试听不该扣视频的钱**（视频 0.3 元/秒）。
     * 用户改台词往往要试好几次语气，每次都跑一遍视频等于烧钱。
     */
    public record DigitalHumanTtsReq(String dialogue, String voiceType) {
    }

    public record DigitalHumanTtsResp(Boolean ok, String audioUrl, String reason) {
    }

    /**
     * 音色选项（给前端下拉用；voiceType 是火山 voice_type）。
     *
     * <p>[v301] 补 id / demoAudioUrl / source / status：音色改成用户级可维护之后，
     * 下拉里要能区分「系统音色」和「我复刻的」「还在训练中」，
     * 还要能就地试听（试听地址来自复刻接口或首次试听缓存）。
     */
    public record DigitalHumanVoiceDto(String voiceType, String label, String id,
                                       String demoAudioUrl, String source, String status) {
    }

    public record DigitalHumanVoiceResp(java.util.List<DigitalHumanVoiceDto> voices,
                                        Boolean ttsReady, String ttsHint) {
    }

    /* ================= [v301] 我的音色（用户级音色库） ================= */

    /**
     * 我的音色。
     *
     * <p>{@code source}：builtin/added=从系统池来的、bound=绑定的已有 ID、cloned=本站复刻。
     * <p>{@code status}：ready/training/failed —— 复刻是异步训练，训练中不能选来合成。
     */
    public record MyVoiceDto(String id, String name, String voiceType, String resourceId,
                             String source, String sourceLabel, String status, String statusLabel,
                             String failReason, String demoAudioUrl, String sampleAudioUrl,
                             String sampleText, Boolean enabled, Integer sortNo, String createdAt) {
    }

    /**
     * 列表 + 池 + 两条前置状态。
     *
     * <p>🔴 {@code cloneReady} 与 {@code cloneNotReady} 必须分开说：
     * 「声音复刻没开通」和「语音合成没配凭据」是两件事，
     * 混成一句会让用户在同一处反复试错（v294b 的教训）。
     */
    public record MyVoiceListResp(java.util.List<MyVoiceDto> items, java.util.List<MyVoiceDto> pool,
                                  Boolean cloneReady, String cloneNotReady,
                                  Boolean ttsReady, String ttsNotReady,
                                  /* [v301] 平台还剩几个可分配的音色位（槽位池），界面上显示「还剩 N 个复刻名额」 */
                                  Integer slotFree) {
    }

    public record MyVoiceAddPoolReq(String poolId) {
    }

    public record MyVoiceBindReq(String name, String voiceType, String resourceId) {
    }

    public record MyVoiceRenameReq(String name) {
    }

    public record MyVoiceEnabledReq(Boolean enabled) {
    }

    public record MyVoicePreviewReq(String text) {
    }

    public record MyVoicePreviewResp(Boolean ok, String audioUrl, String reason) {
    }

    /**
     * [v301] 槽位预检：用户填完槽位 ID 就能先问一句「这个 ID 对吗、还剩几次训练」。
     *
     * <p>存在的意义：不预检的话，用户要传完录音、勾完计费确认、点提交，才知道 ID 抄错了 ——
     * 而这次错误提交有可能白烧一次训练名额。
     *
     * @param ok                  槽位可用（能查到、还有剩余次数）
     * @param availableTrainTimes 剩余训练次数，查不到时为 null
     * @param message             给人看的一句话（ok=false 时是原因）
     */
    public record MyVoiceProbeReq(String voiceType) {
    }

    public record MyVoiceProbeResp(Boolean ok, Integer availableTrainTimes, String message) {
    }

    /* ================= [v294] 火山语音合成配置（数字人口播的前置依赖） ================= */

    /**
     * 配置读取结果。
     *
     * <p><b>为什么只给 hasXxx 布尔、不回显凭据真值</b>：后台页面是浏览器打开的，
     * 把 AccessToken 明文塞进响应体等于把密钥交到每个人的 DevTools 里。
     * 前端拿到 {@code hasXxx=true} 就在输入框里显示「已配置（留空不修改）」。
     *
     * <p>但 {@code appId} 例外，明文返回：它只是火山语音应用的编号（不是密钥），
     * 显示出来用户才能确认自己配的是哪个应用，否则填错了也看不出来。
     */
    public record VolcTtsConfigDto(String appId, String cluster, String defaultVoice, Boolean enabled,
                                   Boolean hasAppId, Boolean hasAccessToken, Boolean hasApiKey,
                                   String apiKeyResourceId, String updatedAt) {
    }

    public record VolcTtsConfigGetResp(VolcTtsConfigDto config) {
    }

    /**
     * 保存配置：任一项留空/传掩码 = 不修改该项（沿用已存值）。
     *
     * <p>想停用不必清空凭证，把 {@code enabled} 关掉即可 —— 与「火山人像库」保持同一套约定，
     * 免得两页行为不一致。
     */
    public record VolcTtsConfigSaveReq(String appId, String accessToken, String apiKey,
                                       String cluster, String defaultVoice, Boolean enabled,
                                       String apiKeyResourceId) {
    }

    /** 保存结果：ready=能否真的合成；message 必须说清「还缺哪一项」，否则用户只能干瞪眼 */
    public record VolcTtsConfigSaveResp(Boolean ok, Boolean ready, String message) {
    }

    /**
     * 试音入参。
     *
     * <p>用**真调一次合成**来验凭据，而不是只检查「字段非空」——
     * 字段填对了但 AppID 和 Token 不是同一个应用，只有真发请求才暴露。
     * 合成是成功才计费，失败不花钱，所以这个自检成本可控。
     */
    public record VolcTtsTestReq(String text, String voiceType) {
    }

    /** 试音结果：audioUrl 可直接播放，用户能当场听出音色对不对；失败时 reason 说明上游原话 */
    public record VolcTtsTestResp(Boolean ok, String audioUrl, String message) {
    }

    /* ---------------- [v308] 形象换装 ---------------- */

    /**
     * 照片上传 + 校验结果。
     *
     * <p>🔴 {@code checked} 与 {@code ok} 是两个不同的判断，前端必须都看：
     * <ul>
     *   <li>{@code checked=false} → <b>没校验成功</b>（上游不可用/解析失败），提示「稍后重试」，不要怪照片；</li>
     *   <li>{@code checked=true, ok=false} → 校验跑了，<b>照片确实不能用</b>，直接展示 {@code reason} 让用户重拍。</li>
     * </ul>
     * 把两者混成一个 boolean，就会出现「网络抖了一下却提示你照片里没有人」。
     *
     * @param box 人脸框，0~1000 归一化坐标 [左上x, 左上y, 宽, 高]；前端按百分比定位，别按像素
     */
    public record FigurePhotoResp(String imageUrl, Integer width, Integer height,
                                  Boolean checked, Boolean ok, Integer faceCount,
                                  Boolean frontFace, Boolean sharp, String framing,
                                  String gender, List<Double> box, String reason) {
    }

    /** 预置单品（服饰/发型/鞋子）。{@code platform=true} 表示运营预置，用户不可删改 */
    public record LookItemDto(String id, String category, String name, String imageUrl,
                              String styleTag, String gender, String tags,
                              Boolean enabled, Integer sortNo, Boolean platform) {
    }

    public record LookItemListResp(List<LookItemDto> items) {
    }

    /** 换装请求：三件至少选一件；{@code modelCode} 留空则用默认图像模型 */
    public record FigureDressReq(String baseImageUrl, String outfitId, String hairId,
                                 String shoesId, String modelCode) {
    }

    /** 换装记录（过程 + 结果） */
    public record FigureOutfitDto(String id, String status, String baseImageUrl, String resultUrl,
                                  String portraitId, String outfitId, String hairId, String shoesId,
                                  String modelCode, String errorReason, Integer creditsCost,
                                  String createdAt) {
    }

    /**
     * 换装记录列表。
     *
     * @param creditCost 当前单张图的价格，前端在「生成」按钮旁显示「消耗 N 积分」，
     *                   别让用户点完才发现扣了多少
     */
    public record FigureOutfitListResp(List<FigureOutfitDto> items, Integer creditCost) {
    }

    /** 保存到形象库（名字留空则自动生成） */
    public record FigureSaveReq(String name) {
    }

    /** 后台：新增单品（图片先用 {@code POST /admin/look-items/upload} 传好） */
    public record LookItemCreateReq(String category, String name, String imageUrl,
                                    String styleTag, String gender, String tags) {
    }

    /** 后台：改单品。字段传 null = 不改，传空串 = 清空 */
    public record LookItemUpdateReq(String name, String styleTag, String gender,
                                    Integer sortNo, String tags) {
    }

    public record LookItemEnabledReq(Boolean enabled) {
    }

    /** 后台：从一张人物照抠出某类单品（**付费**，一张图一份积分） */
    public record LookExtractReq(String refImageUrl, String category, String modelCode) {
    }

    /** [v309] 凭空生成一件单品（运营批量造预置素材，不需要先有穿着它的人物照） */
    public record LookGenerateReq(String prompt, String category, String modelCode) {
    }

    public record LookExtractResp(String imageUrl, Boolean simulated, Integer creditCost) {
    }

    /** 后台「从照片抠单品」可选的图像模型 */
    public record LookItemModelDto(String modelCode, String modelName, Boolean isDefault) {
    }

    /**
     * 删单品的真实结果。
     *
     * @param deleted  true=物理删除；false=因为被换装记录引用，只做了下架
     * @param disabled true=现在是下架状态（前端要提示「已改为下架，历史记录还在」）
     */
    public record LookItemDeleteResp(Boolean deleted, Boolean disabled) {
    }
}
