package com.yingju.controller;

import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.NarrationService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * [v266] 跳舞复刻入口。
 *
 * <p><b>为什么只有一个端点</b>：跳舞复刻的路径与口播一致（素材 → 识别资产 → 创建项目），
 * 但中间**没有提示词阶段**：
 * <ul>
 *   <li>上传人物图 / 参考视频 / 链接解析 / 裁剪 —— 全部复用口播那组
 *       {@code /narration/upload-image|upload-video|resolve-link|trim-video}，
 *       它们只校验登录态、不要求 project_id，正好适用于「项目还没建」的阶段；</li>
 *   <li>识别资产 —— 复用 {@code POST /narration/classify} + {@code GET /narration/classify/{id}}，
 *       它本来就是「传图 → 大模型判断类目」，与业务无关；</li>
 *   <li>创建项目 —— 只有这一步跳舞和口播不一样（要挂参考视频、要写复刻模式），所以单开这个端点。</li>
 * </ul>
 *
 * <p>⚠️ 不要为了「看起来整齐」把上面那些端点再复制一份到 /dance 下 ——
 * 它们会各自演化出两份上传/裁剪逻辑，正是本项目反复踩过的坑。
 */
@Slf4j
@RestController
public class DanceController {

    private final NarrationService narrationService;

    public DanceController(NarrationService narrationService) {
        this.narrationService = narrationService;
    }

    /**
     * 跳舞复刻落库：建「项目 + 1 集 + 1 幕 + 1 分镜」，人物图落资产、参考视频挂分镜。
     *
     * <p>幂等：同一段参考视频 2 分钟内重复提交会返回同一项目（{@code idempotent=true}），
     * 不会连点两下冒出两个空项目。
     */
    @PostMapping("/dance/commit")
    public Dtos.DanceCommitResp commit(@RequestBody Dtos.DanceCommitReq req) {
        return narrationService.commitDance(user(), req);
    }

    private LoginUser user() {
        LoginUser u = UserContext.get();
        if (u == null) {
            throw ApiException.authExpired();
        }
        return u;
    }
}
