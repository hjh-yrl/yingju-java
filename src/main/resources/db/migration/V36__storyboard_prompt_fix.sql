-- [v271-fix] 修 storyboard 提示词模板的三个硬伤。
--
-- 为什么要单独一条迁移：模板正文是 V16 播进去的**数据**，改 V16 会被 Flyway 校验拒绝
-- （已执行的迁移文件不可改），只能加版本。另外这个模板在后台被打开后（enabled=1）
-- 会覆盖代码里的 defaultPrompt，光改代码在「已启用」的环境里不生效，必须数据也改。
--
-- 三处修正：
--   ① 删掉「durationSec 不超 {lensMax}」。lensMax 是**镜头级**口径（默认 5 秒），
--      套到**分镜级**的 durationSec 上会和「每分镜 3-4 句 / 不超过 {dialogueMaxChars} 字」
--      正面冲突：18 分镜 × 5 秒只有 90 秒，装不下 1000+ 字台词，模型只能砍台词迁就 5 秒，
--      用户侧表现为「台词变短、丢句」。镜头怎么切由 LensService 单独做，不该告诉模型。
--   ② JSON 结构示例补 6 个字段（composition / lightingTone / comicEffect / transition /
--      remark / voiceRate）。结构示例是模型最认的指令，只在旁边写散文映射压不住它；
--      不补的话 skill 库那 6 列永远解析不到，库里全是空。
--   ③ durationSec 示例值从写死 2.0 改成 {shotAvg}。示例值本身就是强暗示，写死 2.0 会把
--      模型往 2 秒拽，与「目标 15 秒」互相拉扯；直接用目标值代入后，示例与要求天然一致。
--
-- 只改 template，不动 enabled / id / name：各环境 id 是 UUID() 生成的，不能按 id 匹配；
-- enabled 是运营开关，迁移不该替用户做决定。

UPDATE prompt_templates
SET template = '你是专业短剧分镜师。请将以下剧集内容拆分为分镜脚本（逐镜头）。
剧集：《{episodeTitle}》
场景内容：
{sceneCtx}

参数要求：
- 分镜数由「对白句数」决定（每分镜 3-4 句），不按总时长反算（共 {sceneCount} 幕，逐幕分配，不要每幕都用同一个数量）
- 每个分镜时长目标 {shotAvg} 秒、最大 {shotMax} 秒；durationSec 取 0.5 的倍数
- durationSec 指的是**这一个分镜**的总时长，必须够把它自己的 dialogue 按 {dialogueSpeed}x 语速读完；分镜内部怎么切镜头由系统处理，你不用输出
{countHint}- title 必须是语义化的画面标题（如「林深闯入密室」「镜墟拒绝指令」），严禁「全景·固定」「镜头1」这类机位/序号拼接
- 剧本里每一行「【旁白】…」和每一行「角色：台词」都必须分派到某个分镜，一条都不许遗漏、不许改写或缩写
  · 对白 + 旁白统一写入 dialogue，以换行分隔。角色台词保留原格式，旁白加（旁白）前缀
- 对白按语速 {dialogueSpeed}x 控制长度（每分镜对白不超过 {dialogueMaxChars} 字）
{extraPromptPart}- 每镜头标注出场角色的起始状态(startCharacterState)与终止状态(endCharacterState)，格式如「林晚晚：平静→愤怒」或空串

严格只返回一个 JSON 对象，禁止任何额外文字或 markdown 代码块标记，结构：
{"shots":[{"title":"语义化画面标题","shotSize":"景别","cameraMovement":"运镜","composition":"构图","visualDescription":"画面描述","motionDescription":"运动描述","characterAction":"人物动作","dialogue":"角色：台词（旁白用（旁白）前缀）","voiceRate":4,"lightingTone":"光影色调","comicEffect":"漫画特效","transition":"转场","remark":"备注","durationSec":{shotAvg},"startCharacterState":"角色起始状态","endCharacterState":"角色终止状态"}]}'
WHERE node = 'storyboard' AND purpose = 'generate';
