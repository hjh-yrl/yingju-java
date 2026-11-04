package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.VoicePreset;
import com.yingju.mapper.VoicePresetMapper;
import com.yingju.storage.StorageService;
import com.yingju.util.AudioNormalizer;
import com.yingju.util.MediaBin;
import com.yingju.util.Secure;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * [v236c] 系统音色库服务。
 *
 * <p><b>语义定死：一个音色 = 一个名字 + 一段参考音频。</b>
 *
 * <p>消费端唯一：资产管理 → 角色 → 年龄段 → 音色弹窗里的「系统音色」列表。
 * 用户选中后，后台把该音色的 {@code audio_url} 写进 {@code assets.voice_url}，
 * 随后 {@code ShotGenService.resolveVoiceRefs} 会在该年龄段的造型图进入分镜时，
 * 把它作为 Seedance {@code reference_audio} 交给上游（只给音色/声线，不给台词）。
 *
 * <p><b>为什么本类不再有 voice_id：</b>v236b 曾把音色库做成 TTS voice_id 表，
 * 那是给「分镜配音」用的另一条链（{@code shots.tts_voice} → MiniMax），
 * 与「给角色配声线」完全无关。产品明确不要前者，故 V29 迁移已把那些字段删掉。
 *
 * <p><b>删音色不阻断：</b>已把某个音色套到资产上的用户，其 {@code assets.voice_url}
 * 指向的是存储里的音频对象本身，删掉本表这行不影响他们已有配置。
 */
@Slf4j
@Service
public class VoicePresetService {

    private final VoicePresetMapper mapper;
    private final StorageService storage;

    /** 与 AssetService 同源的 ffprobe/ffmpeg 路径，保证两条上传入口的时长口径一致 */
    private final String ffprobeBin;
    private final String ffmpegBin;

    public VoicePresetService(VoicePresetMapper mapper, StorageService storage,
                              @Value("${yingju.render.ffprobe-bin:./ffmpeg/bin/ffprobe.exe}") String ffprobeBin,
                              @Value("${yingju.render.ffmpeg-bin:./ffmpeg/bin/ffmpeg.exe}") String ffmpegBin) {
        this.mapper = mapper;
        this.storage = storage;
        this.ffprobeBin = MediaBin.resolve(ffprobeBin);
        this.ffmpegBin = MediaBin.resolve(ffmpegBin);
    }

    /** 用户端：只返回启用且有音频的，按 sortNo 升序（同序按创建时间，保证顺序稳定）。 */
    public List<VoicePreset> listEnabled() {
        return mapper.selectList(new LambdaQueryWrapper<VoicePreset>()
                .eq(VoicePreset::getStatus, "enabled")
                .isNotNull(VoicePreset::getAudioUrl)
                .ne(VoicePreset::getAudioUrl, "")
                .orderByAsc(VoicePreset::getSortNo)
                .orderByAsc(VoicePreset::getCreatedAt));
    }

    /** 后台：全量（含已停用），便于管理员看到全部。 */
    public List<VoicePreset> listAll() {
        return mapper.selectList(new LambdaQueryWrapper<VoicePreset>()
                .orderByAsc(VoicePreset::getSortNo)
                .orderByAsc(VoicePreset::getCreatedAt));
    }

    /**
     * 按 id 取一条**可用**的音色（启用 + 有音频）。不可用返回 null，
     * 由 {@link AssetService#applyVoicePreset} 决定报错文案。
     */
    public VoicePreset findUsable(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        VoicePreset p = mapper.selectById(id.trim());
        if (p == null || !"enabled".equals(p.getStatus())) {
            return null;
        }
        return p.getAudioUrl() == null || p.getAudioUrl().isBlank() ? null : p;
    }

    public VoicePreset create(Dtos.VoicePresetSaveReq req) {
        validate(req);
        if (nameTaken(req.name(), null)) {
            throw ApiException.badRequest("音色名「" + req.name().trim() + "」已存在");
        }
        VoicePreset p = new VoicePreset();
        p.setId(Secure.uuid());
        p.setName(req.name().trim());
        p.setAudioUrl(req.audioUrl().trim());
        p.setDescription(trimOrNull(req.description()));
        p.setSortNo(req.sortNo() == null ? 0 : req.sortNo());
        p.setStatus(normalizeStatus(req.status()));
        p.setCreatedAt(new Date());
        p.setUpdatedAt(new Date());
        mapper.insert(p);
        log.info("[v236c] 音色新增 id={} name={} audio={}", p.getId(), p.getName(), p.getAudioUrl());
        return p;
    }

    /**
     * 编辑音色。语义固定：**传 null = 不修改**（{@code name} / {@code audioUrl} 除外，它们是必填）。
     *
     * <p>⚠️ 不要写成无条件的 {@code old.setXxx(req.xxx())}：Java record 无法区分「字段没传」
     * 和「传了 null」，那样「只改状态」的调用会把音频 URL 一起抹掉
     * （v236b 实测踩到过一次，字段被静默清空）。
     */
    public VoicePreset update(String id, Dtos.VoicePresetSaveReq req) {
        if (id == null || id.isBlank()) {
            throw ApiException.badRequest("缺少音色 id");
        }
        VoicePreset old = mapper.selectById(id);
        if (old == null) {
            throw ApiException.badRequest("音色不存在");
        }
        validate(req);
        if (nameTaken(req.name(), id)) {
            throw ApiException.badRequest("音色名「" + req.name().trim() + "」已存在");
        }
        old.setName(req.name().trim());
        old.setAudioUrl(req.audioUrl().trim());
        /* 描述是可选字段：传 null 表示这次不动它（否则「只切启用开关」会把描述抹掉） */
        if (req.description() != null) {
            old.setDescription(trimOrNull(req.description()));
        }
        if (req.sortNo() != null) {
            old.setSortNo(req.sortNo());
        }
        if (req.status() != null && !req.status().isBlank()) {
            old.setStatus(normalizeStatus(req.status()));
        }
        old.setUpdatedAt(new Date());
        mapper.updateById(old);
        log.info("[v236c] 音色更新 id={} name={} status={}", id, old.getName(), old.getStatus());
        return old;
    }

    public void delete(String id) {
        if (id == null || id.isBlank()) {
            throw ApiException.badRequest("缺少音色 id");
        }
        VoicePreset p = mapper.selectById(id);
        if (p == null) {
            return;
        }
        mapper.deleteById(id);
        /* 不删存储对象、不阻断删除：已套用该音色的资产其 voice_url 直接指向音频文件，
           删掉这条记录不影响它们的既有配置。 */
        log.info("[v236c] 音色删除 id={} name={}", id, p.getName());
    }

    /**
     * 上传音色参考音频 → 返回可存进 {@code audio_url} 的地址。
     *
     * <p>时长口径与资产上传完全一致（{@link AudioNormalizer}：≥2 秒、>5 秒截前 5 秒并转 mp3）。
     */
    public Dtos.UrlResp uploadAudio(MultipartFile file) {
        AudioNormalizer.Normalized n = AudioNormalizer.normalize(file, ffprobeBin, ffmpegBin);
        String path = "audios/voice-presets/" + Secure.uuid() + "." + n.ext();
        String url;
        try {
            url = storage.put(path, n.bytes(), n.contentType());
        } catch (Exception e) {
            log.error("[v236c] 音色音频上传失败 path={}", path, e);
            throw ApiException.badRequest("音频上传失败，请重试");
        }
        log.info("[v236c] 音色音频已上传 url={} 原始时长={}s 截断={} 大小={}KB",
                url, AudioNormalizer.secondsText(n.originalSeconds()), n.trimmed(), n.bytes().length / 1024);
        return new Dtos.UrlResp(url);
    }

    /** 实体 → DTO 列表（Controller 统一走这里，避免两处各拼一份字段） */
    public List<Dtos.VoicePresetDto> toDtoList(List<VoicePreset> list) {
        List<Dtos.VoicePresetDto> out = new ArrayList<>(list.size());
        for (VoicePreset p : list) {
            out.add(new Dtos.VoicePresetDto(p.getId(), p.getName(), p.getAudioUrl(),
                    p.getDescription(), p.getSortNo(), p.getStatus()));
        }
        return out;
    }

    private void validate(Dtos.VoicePresetSaveReq req) {
        if (req == null) {
            throw ApiException.badRequest("参数为空");
        }
        if (req.name() == null || req.name().isBlank()) {
            throw ApiException.badRequest("请填写音色名");
        }
        if (req.name().trim().length() > 64) {
            throw ApiException.badRequest("音色名过长（最多 64 字）");
        }
        if (req.audioUrl() == null || req.audioUrl().isBlank()) {
            throw ApiException.badRequest("请先上传音色音频");
        }
        if (req.audioUrl().trim().length() > 512) {
            throw ApiException.badRequest("音频地址过长");
        }
        if (req.description() != null && req.description().trim().length() > 255) {
            throw ApiException.badRequest("音色描述过长（最多 255 字）");
        }
    }

    /** 空串 / 全空白 → null（落库为 NULL，不存一个空字符串） */
    private static String trimOrNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private boolean nameTaken(String name, String excludeId) {
        if (name == null || name.isBlank()) {
            return false;
        }
        LambdaQueryWrapper<VoicePreset> q = new LambdaQueryWrapper<VoicePreset>()
                .eq(VoicePreset::getName, name.trim());
        if (excludeId != null) {
            q.ne(VoicePreset::getId, excludeId);
        }
        return mapper.selectCount(q) > 0;
    }

    private static String normalizeStatus(String s) {
        return "disabled".equalsIgnoreCase(s == null ? "" : s.trim()) ? "disabled" : "enabled";
    }
}
