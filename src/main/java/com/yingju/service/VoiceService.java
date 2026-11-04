package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.ModelCatalog;
import com.yingju.entity.Shot;
import com.yingju.mapper.ModelCatalogMapper;
import com.yingju.mapper.ShotMapper;
import com.yingju.security.LoginUser;
import com.yingju.storage.StorageService;
import com.yingju.util.MediaBin;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 配音生成服务（v54 起）：
 *  - POST /shots/voice-generate：逐分镜真实调 TTS（ModelGatewayService.invokeTts），base64 音频落库
 *    uploads/voice/{shotId}.mp3 -> storage.put -> 回写 voice_url / voice_status=done
 *  - 模拟渠道（供应商无 key）：ffmpeg 生成 1s 静音 mp3 占位，simulated=true（不烧积分，可播放验证链路）
 *  - GET /shots/voice-status?project_id=：查询项目配音进度
 *  - 积分计费由前端调用方（VoiceNode）先行 POST /points/consume（node=voice），与本服务解耦（对齐现有模型生成语义）
 *  [v56] 音色/语速全链路：
 *  - VoiceGenReq 新增 speed（语速倍率 0.5~2）/ emotion（情感展示），speed 覆盖分镜 tts_speed 落库；
 *  - 中文音色名 -> MiniMax voice_id 映射表（VOICE_MAP），未命中则用分镜已有 tts_voice（若已是 voice_id）或默认 male-qn-qingse；
 *  - autoSynthesize(projectId, shotId, speed)：视频生成完成后由 ShotGenService 调用——服务端直接扣 voice 积分并合成该镜配音。
 */
@Slf4j
@Service
public class VoiceService {

    private final ShotMapper shotMapper;
    private final ModelCatalogMapper catalogMapper;
    private final ProjectService projectService;
    private final ModelGatewayService gateway;
    private final StorageService storage;
    private final BillingService billing;

    private final String ffmpegBin;
    private final String uploadsDir;

    /** [v56] 中文音色名 -> MiniMax voice_id 映射表（MiniMax T2A 官方 voice_id 集） */
    private static final Map<String, String> VOICE_MAP = voiceMap();

    private static Map<String, String> voiceMap() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("清亮女声", "female-chenxixiaoge");
        m.put("温柔女声", "female-tianmei");
        m.put("磁性男声", "male-qn-qingse");
        m.put("沉稳男声", "male-chengshu");
        m.put("少年音", "male-jianxi");
        m.put("御姐音", "female-yujie");
        // 兜底
        m.put("青年男声", "male-qn-jingying");
        m.put("童声", "male-jianxi");
        return m;
    }

    public VoiceService(ShotMapper shotMapper, ModelCatalogMapper catalogMapper,
                        ProjectService projectService, ModelGatewayService gateway,
                        StorageService storage, BillingService billing,
                        @Value("${yingju.render.ffmpeg-bin:./ffmpeg/bin/ffmpeg.exe}") String ffmpegBin,
                        @Value("${yingju.storage.local-dir:./uploads}") String uploadsDir) {
        this.shotMapper = shotMapper;
        this.catalogMapper = catalogMapper;
        this.projectService = projectService;
        this.gateway = gateway;
        this.storage = storage;
        this.billing = billing;
        this.ffmpegBin = MediaBin.resolve(ffmpegBin);
        this.uploadsDir = uploadsDir;
    }

    /** 批量配音生成（同步逐镜；单镜失败不阻塞整体） */
    public Dtos.VoiceGenResp generate(LoginUser user, Dtos.VoiceGenReq req) {
        if (req.projectId() == null || req.projectId().isBlank()) {
            throw ApiException.badRequest("缺少 projectId");
        }
        projectService.requireOwned(req.projectId(), user);

        List<Shot> targets = new ArrayList<>();
        if (req.shotIds() != null && !req.shotIds().isEmpty()) {
            for (String sid : req.shotIds()) {
                Shot s = shotMapper.selectById(sid);
                if (s != null && req.projectId().equals(s.getProjectId())) {
                    targets.add(s);
                }
            }
        } else {
            targets = shotMapper.selectList(new LambdaQueryWrapper<Shot>()
                    .eq(Shot::getProjectId, req.projectId())
                    .orderByAsc(Shot::getSceneNo)
                    .orderByAsc(Shot::getShotNo)
                    .last("limit 200"));
        }
        // 仅对"有对白"的分镜配音
        List<Shot> voiced = new ArrayList<>();
        for (Shot s : targets) {
            String d = s.getDialogue();
            if (d != null && !d.isBlank()) {
                voiced.add(s);
            }
        }
        if (voiced.isEmpty()) {
            throw ApiException.badRequest("该项目暂无有对白的分镜，无法生成配音");
        }

        // 解析 TTS 模型：req.model 优先（model_code 匹配），否则默认第一个 tts 模型
        ModelCatalog model = resolveTtsModel(req.model());
        if (model == null) {
            throw ApiException.badRequest("未找到可用的 TTS 配音模型，请在模型目录配置 tts 类型模型");
        }

        List<Dtos.VoiceItemResp> items = new ArrayList<>();
        int success = 0;
        boolean anySimulated = false;
        for (Shot s : voiced) {
            Dtos.VoiceItemResp r = synthesizeOne(user.id(), s, model, req.voice(), req.speed(), req.emotion());
            if (r.ok()) {
                success++;
            }
            if (r.simulated()) {
                anySimulated = true;
            }
            items.add(r);
        }
        return new Dtos.VoiceGenResp(items, voiced.size(), success, voiced.size() - success, anySimulated);
    }

    /** 查询项目配音进度 */
    public Dtos.VoiceStatusResp status(LoginUser user, String projectId) {
        if (projectId == null || projectId.isBlank()) {
            throw ApiException.badRequest("缺少 project_id 参数");
        }
        projectService.requireOwned(projectId, user);
        List<Shot> rows = shotMapper.selectList(new LambdaQueryWrapper<Shot>()
                .eq(Shot::getProjectId, projectId)
                .orderByAsc(Shot::getSceneNo)
                .orderByAsc(Shot::getShotNo)
                .last("limit 500"));
        List<Dtos.VoiceStatusItem> items = new ArrayList<>();
        int done = 0;
        for (Shot s : rows) {
            String d = s.getDialogue();
            if (d == null || d.isBlank()) {
                continue;
            }
            boolean isDone = "done".equals(s.getVoiceStatus()) && s.getVoiceUrl() != null && !s.getVoiceUrl().isBlank();
            if (isDone) {
                done++;
            }
            items.add(new Dtos.VoiceStatusItem(s.getId(), d, isDone ? "done" : s.getVoiceStatus(),
                    s.getVoiceUrl(), s.getTtsVoice(), isSimulated(s.getVoiceUrl()),
                    resolveVoiceId(s.getTtsVoice()), s.getTtsSpeed() == null ? 1.0 : s.getTtsSpeed().doubleValue(),
                    s.getVoiceEmotion()));
        }
        return new Dtos.VoiceStatusResp(items, items.size(), done);
    }

    /* ---------------- 自动配音（v56：视频生成完成 -> 自动合成配音） ---------------- */

    /**
     * 单镜自动配音：视频生成轮询到 done 后由 ShotGenService 调用。
     *  - 仅对有对白且当前无配音（voice_status != done 或 voice_url 为空）的分镜合成；
     *  - 服务端直接扣 voice 积分（billing.consumeVoice，余额不足自动跳过不阻塞视频完成）；
     *  - 积分充足 -> 逐镜真实/模拟合成并回写 voice_url / voice_status=done。
     *
     * @param ctxUserId 轮询上下文用户（可能为空）
     * @param projectId 项目 ID
     * @param shotId    分镜 ID
     * @param speed     语速倍率（null 用分镜 tts_speed，再默认 1.0）
     * @return true=已合成（或无需合成），false=失败/余额不足跳过
     */
    public boolean autoSynthesize(String ctxUserId, String projectId, String shotId, Double speed) {
        try {
            Shot shot = shotMapper.selectById(shotId);
            if (shot == null || !projectId.equals(shot.getProjectId())) {
                return false;
            }
            String dialogue = shot.getDialogue();
            if (dialogue == null || dialogue.isBlank()) {
                return false; // 无对白：无需配音
            }
            // 已有配音：跳过（幂等，重复轮询不重复生成）
            if ("done".equals(shot.getVoiceStatus()) && shot.getVoiceUrl() != null && !shot.getVoiceUrl().isBlank()) {
                return true;
            }
            // 用户上下文：优先用轮询上下文，其次分镜归属用户
            LoginUser owner = resolveUser(ctxUserId, shot.getUserId());
            if (owner == null) {
                return false;
            }
            // 服务端扣费：余额不足直接跳过（不阻塞视频完成）
            if (!billing.consumeVoice(owner, projectId)) {
                log.info("[voice] 自动配音跳过（积分不足或扣费失败）：shot={}", shotId);
                return false;
            }
            ModelCatalog model = resolveTtsModel(null);
            if (model == null) {
                return false;
            }
            Dtos.VoiceItemResp r = synthesizeOne(owner.id(), shot, model, shot.getTtsVoice(), speed, null);
            return r.ok();
        } catch (Exception e) {
            log.warn("[voice] autoSynthesize 异常 shot={}: {}", shotId, e.getMessage());
            return false;
        }
    }

    /** 由 userId 或分镜 ownerId 构建登录上下文（配最小积分字段，仅供扣费用） */
    private LoginUser resolveUser(String ctxUserId, String ownerId) {
        String id = (ctxUserId != null && !ctxUserId.isBlank()) ? ctxUserId
                : (ownerId != null && !ownerId.isBlank() ? ownerId : null);
        if (id == null) {
            return null;
        }
        return new LoginUser(id, "", "", null, "user", 0, null, null);
    }

    /* ---------------- 实现 ---------------- */

    private Dtos.VoiceItemResp synthesizeOne(String userId, Shot s, ModelCatalog model, String voice,
                                             Double speedReq, String emotion) {
        String dialogue = s.getDialogue();
        String shotId = s.getId();
        try {
            Double speed = speedReq != null && speedReq > 0 ? speedReq : speedOf(s);
            String voiceId = resolveVoiceId(voice == null || voice.isBlank() ? s.getTtsVoice() : voice);
            ModelGatewayService.TtsResult r = gateway.invokeTts(model, dialogue, voiceId, speed, userId, "配音");
            if (!r.ok()) {
                return new Dtos.VoiceItemResp(shotId, false, false, null, voice,
                        r.reason() == null ? "配音生成失败" : r.reason(), voiceId);
            }
            byte[] audio;
            boolean simulated = r.simulated();
            if (simulated) {
                audio = silentMp3(shotId);
            } else {
                audio = Base64.getDecoder().decode(r.audioBase64());
                if (audio.length < 100) {
                    return new Dtos.VoiceItemResp(shotId, false, false, null, voice, "配音音频数据无效", voiceId);
                }
            }
            // 模拟渠道：路径带 _sim_ 前缀，便于 status 接口判定 simulated 标记
            String path = simulated ? "voice/_sim_" + shotId + ".mp3" : "voice/" + shotId + ".mp3";
            String url = storage.put(path, audio, "audio/mpeg");
            Shot upd = new Shot();
            upd.setId(shotId);
            upd.setVoiceUrl(url);
            upd.setVoiceStatus("done");
            upd.setTtsVoice(voice == null || voice.isBlank() ? s.getTtsVoice() : voice);
            upd.setTtsSpeed(BigDecimal.valueOf(speed));
            if (emotion != null && !emotion.isBlank()) {
                upd.setVoiceEmotion(emotion);
            }
            upd.setUpdatedAt(new Date());
            shotMapper.updateById(upd);
            return new Dtos.VoiceItemResp(shotId, true, simulated, url, upd.getTtsVoice(), null, voiceId);
        } catch (Exception e) {
            log.warn("[voice] 分镜 {} 配音失败: {}", shotId, e.getMessage());
            return new Dtos.VoiceItemResp(shotId, false, false, null, voice,
                    e.getMessage() == null ? "配音异常" : e.getMessage(), resolveVoiceId(voice));
        }
    }

    private Double speedOf(Shot s) {
        if (s.getTtsSpeed() == null) {
            return 1.0;
        }
        double v = s.getTtsSpeed().doubleValue();
        return v > 0 ? v : 1.0;
    }

    /**
     * 中文音色名 -> 上游 voice_id（**只服务于 TTS 配音**，与「资产管理里的角色声线」无关）。
     *
     * <p>匹配顺序（改这里之前先读一遍，顺序本身就是设计）：
     * <ol>
     *   <li>内置 {@link #VOICE_MAP}（8 个中文音色名）；</li>
     *   <li>原值本身已是 voice_id 形态 → 原样透传（兼容直接填 voice_id 的调用方）；</li>
     *   <li>都没命中 → 默认 {@code male-qn-qingse}。</li>
     * </ol>
     * 第 2 步必须在第 3 步之前：历史上有调用方直接传 voice_id，顺序反了会把它们全打回默认音色。
     *
     * <p>[v236c] 撤掉了 v236b 加的「先查系统音色库」一步 —— 音色库已改为「名字 + 参考音频」，
     * 不再持有 voice_id（那是两套不同的东西：{@code voice_presets.audio_url} 进 Seedance
     * reference_audio 给角色声线；{@code shots.tts_voice} 进 MiniMax 出配音音频）。
     */
    public String resolveVoiceId(String voice) {
        if (voice == null || voice.isBlank()) {
            return "male-qn-qingse";
        }
        String v = voice.trim();
        String mapped = VOICE_MAP.get(v);
        if (mapped != null) {
            return mapped;
        }
        /* 已经是 voice_id 形态：原样透传 */
        if (v.matches("(?i)(male|female|male-qn|female-)[a-z0-9-]{2,}")) {
            return v;
        }
        return "male-qn-qingse";
    }

    /** 解析 TTS 模型：modelCode 优先（req.model 传入 model_code），否则取目录里第一个 enabled 的 tts 模型 */
    private ModelCatalog resolveTtsModel(String modelCode) {
        List<ModelCatalog> tts = catalogMapper.selectList(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getModelType, "tts")
                .eq(ModelCatalog::getStatus, "enabled"));
        if (tts.isEmpty()) {
            return null;
        }
        if (modelCode != null && !modelCode.isBlank()) {
            for (ModelCatalog c : tts) {
                if (modelCode.equals(c.getModelCode()) || modelCode.equals(c.getId())) {
                    return c;
                }
            }
        }
        // 默认优先 is_default，否则第一个
        for (ModelCatalog c : tts) {
            if (c.getIsDefault() != null && c.getIsDefault() == 1) {
                return c;
            }
        }
        return tts.get(0);
    }

    /** 生成 1 秒静音 mp3（模拟配音占位，可播放不报错）；失败回退极简 wav */
    private byte[] silentMp3(String shotId) {
        try {
            Path dir = Paths.get(uploadsDir).toAbsolutePath().normalize().resolve("voice");
            Files.createDirectories(dir);
            Path out = dir.resolve("_sim_" + shotId + ".mp3");
            ProcessBuilder pb = new ProcessBuilder(ffmpegBin, "-y", "-f", "lavfi", "-i",
                    "anullsrc=r=32000:cl=mono", "-t", "1", "-q:a", "9", out.toString());
            pb.redirectErrorStream(true);
            Process proc = pb.start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append('\n');
                    if (sb.length() > 2000) {
                        sb.setLength(0);
                    }
                }
            }
            boolean ok = proc.waitFor(30, TimeUnit.SECONDS) && proc.exitValue() == 0;
            if (ok && Files.exists(out) && Files.size(out) > 0) {
                byte[] data = Files.readAllBytes(out);
                Files.deleteIfExists(out);
                return data;
            }
            log.warn("[voice] ffmpeg 静音生成失败（{}），回退 wav", sb.length() > 100 ? sb.substring(sb.length() - 100) : sb.toString());
        } catch (Exception e) {
            log.warn("[voice] 静音生成异常: {}", e.getMessage());
        }
        return fallbackSilentWav();
    }

    /** 极简 0.5s 静音 WAV（44.1kHz 16bit mono，无需 ffmpeg） */
    private static byte[] fallbackSilentWav() {
        int sampleRate = 44100;
        int samples = sampleRate / 2;
        int dataSize = samples * 2;
        byte[] wav = new byte[44 + dataSize];
        byte[] hdr = "RIFF".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(hdr, 0, wav, 0, 4);
        putInt(wav, 4, 36 + dataSize);
        System.arraycopy("WAVEfmt ".getBytes(StandardCharsets.US_ASCII), 0, wav, 8, 8);
        putInt(wav, 16, 16);          // fmt chunk size
        putShort(wav, 20, 1);         // PCM
        putShort(wav, 22, 1);         // mono
        putInt(wav, 24, sampleRate);
        putInt(wav, 28, sampleRate * 2);
        putShort(wav, 32, 2);         // block align
        putShort(wav, 34, 16);        // bits
        System.arraycopy("data".getBytes(StandardCharsets.US_ASCII), 0, wav, 36, 4);
        putInt(wav, 40, dataSize);
        return wav;
    }

    private static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
        b[off + 2] = (byte) ((v >> 16) & 0xFF);
        b[off + 3] = (byte) ((v >> 24) & 0xFF);
    }

    private static void putShort(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
    }

    /** 模拟配音判定：voice_url 落在 voice/_sim_ 前缀（本地模拟占位） */
    private static boolean isSimulated(String voiceUrl) {
        return voiceUrl != null && voiceUrl.contains("voice/_sim_");
    }
}
