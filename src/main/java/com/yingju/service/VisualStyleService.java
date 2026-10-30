package com.yingju.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.yingju.common.ApiException;
import com.yingju.dto.Dtos;
import com.yingju.entity.VisualStyle;
import com.yingju.entity.VisualStyleSelection;
import com.yingju.mapper.VisualStyleMapper;
import com.yingju.mapper.VisualStyleSelectionMapper;
import com.yingju.security.LoginUser;
import com.yingju.storage.StorageService;
import com.yingju.util.Secure;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/** [v77] 视觉风格：系统预设 + 用户自建；**每个项目各自一份选择**（无项目用 '' 那一份）。
 *  确认风格后，资产生成时会把该风格的「风格定义」追加到提示词（见 AssetService.visualStyleSuffix）。 */
@Service
public class VisualStyleService {

    private static final Logger log = LoggerFactory.getLogger(VisualStyleService.class);

    private final VisualStyleMapper styleMapper;
    private final VisualStyleSelectionMapper selMapper;
    private final StorageService storage;

    public VisualStyleService(VisualStyleMapper styleMapper, VisualStyleSelectionMapper selMapper,
                              StorageService storage) {
        this.styleMapper = styleMapper;
        this.selMapper = selMapper;
        this.storage = storage;
    }

    /** 列表：scope=system 取系统预设；scope=user 取当前用户自建；
     *  [v280] scope=all 取「系统预设 + 我的自建」合并结果 ——
     *  面板的分类 Tab（全部/真人/3D/2D/自定义）需要在**同一个列表**里按分类筛，
     *  拆成两次请求再合并会让「全部」的数量与分类数量对不上（且多一次 RTT）。 */
    public Dtos.VisualStyleListResp list(LoginUser user, String scope) {
        String sc = "system".equalsIgnoreCase(scope) ? "system"
                : "all".equalsIgnoreCase(scope) ? "all" : "user";
        LambdaQueryWrapper<VisualStyle> qw = new LambdaQueryWrapper<>();
        if ("all".equals(sc)) {
            /* 系统风格（全体可见）+ 本人自建；绝不能带出别人的自建风格 */
            qw.and(w -> w.eq(VisualStyle::getScope, "system")
                    .or(o -> o.eq(VisualStyle::getScope, "user").eq(VisualStyle::getUserId, user.id())));
        } else {
            qw.eq(VisualStyle::getScope, sc);
            if ("user".equals(sc)) {
                qw.eq(VisualStyle::getUserId, user.id());
            }
        }
        qw.orderByAsc(VisualStyle::getSortNo).orderByDesc(VisualStyle::getCreatedAt);
        List<Dtos.VisualStyleDto> out = new ArrayList<>();
        for (VisualStyle s : styleMapper.selectList(qw)) {
            out.add(toDto(s));
        }
        return new Dtos.VisualStyleListResp(out);
    }

    /** 新建用户风格（名称必填；定义/图片可选） */
    public Dtos.VisualStyleDto create(LoginUser user, Dtos.VisualStyleCreateReq req) {
        String name = req == null || req.name() == null ? "" : req.name().trim();
        if (name.isEmpty()) {
            throw ApiException.badRequest("请填写风格名称");
        }
        if (name.length() > 40) {
            throw ApiException.badRequest("风格名称不能超过 40 个字");
        }
        VisualStyle s = new VisualStyle();
        s.setId(Secure.uuid());
        s.setUserId(user.id());
        s.setScope("user");
        s.setName(name);
        /* [v280] 用户自建也可选分类；不选 = 未分类（面板的「自定义」Tab 仍会列出它） */
        s.setStyleCategory(normCategory(req.styleCategory()));
        s.setDefinition(req.definition() == null ? "" : req.definition().trim());
        s.setImageUrl(req.imageUrl() == null ? "" : req.imageUrl().trim());
        s.setSortNo(0);
        Date now = new Date();
        s.setCreatedAt(now);
        s.setUpdatedAt(now);
        styleMapper.insert(s);
        return toDto(s);
    }

    /** 删除用户风格（仅限本人自建）；若它正被某些项目选中，一并清掉这些选择 */
    public Dtos.TnVoidResp delete(LoginUser user, String id) {
        VisualStyle s = styleMapper.selectById(id);
        if (s == null || !"user".equals(s.getScope()) || !user.id().equals(s.getUserId())) {
            throw ApiException.notFound("风格不存在");
        }
        /* [v120c] 同步删除存储对象（MinIO/本地），失败只告警不影响删记录 */
        if (s.getImageUrl() != null && !s.getImageUrl().isBlank()) {
            try {
                storage.delete(s.getImageUrl());
            } catch (Exception e) {
                log.warn("[visual-style] delete storage fail id={} err={}", id, e.toString());
            }
        }
        styleMapper.deleteById(id);
        selMapper.update(null, new LambdaUpdateWrapper<VisualStyleSelection>()
                .eq(VisualStyleSelection::getUserId, user.id())
                .eq(VisualStyleSelection::getStyleId, id)
                .set(VisualStyleSelection::getStyleId, "")
                .set(VisualStyleSelection::getUpdatedAt, new Date()));
        return new Dtos.TnVoidResp(true, 1);
    }

    /** 查询某项目当前选中的风格（projectId 空 = 个人资产库） */
    public Dtos.VisualStyleSelectionResp selection(LoginUser user, String projectId) {
        String pid = projectId == null ? "" : projectId.trim();
        VisualStyleSelection sel = selMapper.selectOne(new LambdaQueryWrapper<VisualStyleSelection>()
                .eq(VisualStyleSelection::getUserId, user.id())
                .eq(VisualStyleSelection::getProjectId, pid)
                .last("limit 1"));
        String styleId = sel == null || sel.getStyleId() == null ? "" : sel.getStyleId();
        VisualStyle st = styleId.isBlank() ? null : styleMapper.selectById(styleId);
        return new Dtos.VisualStyleSelectionResp(pid, st == null ? "" : st.getId(),
                st == null ? "" : st.getName(), st == null ? "" : nvl(st.getDefinition()));
    }

    /** 设置某项目选中的风格（styleId 传空 = 取消选择） */
    public Dtos.VisualStyleSelectionResp setSelection(LoginUser user, Dtos.VisualStyleSelectionReq req) {
        String pid = req == null || req.projectId() == null ? "" : req.projectId().trim();
        String sid = req == null || req.styleId() == null ? "" : req.styleId().trim();
        if (!sid.isEmpty()) {
            VisualStyle st = styleMapper.selectById(sid);
            if (st == null || ("user".equals(st.getScope()) && !user.id().equals(st.getUserId()))) {
                throw ApiException.badRequest("所选风格不可用");
            }
        }
        VisualStyleSelection sel = selMapper.selectOne(new LambdaQueryWrapper<VisualStyleSelection>()
                .eq(VisualStyleSelection::getUserId, user.id())
                .eq(VisualStyleSelection::getProjectId, pid)
                .last("limit 1"));
        Date now = new Date();
        if (sel == null) {
            sel = new VisualStyleSelection();
            sel.setId(Secure.uuid());
            sel.setUserId(user.id());
            sel.setProjectId(pid);
            sel.setStyleId(sid);
            sel.setCreatedAt(now);
            sel.setUpdatedAt(now);
            selMapper.insert(sel);
        } else {
            selMapper.update(null, new LambdaUpdateWrapper<VisualStyleSelection>()
                    .eq(VisualStyleSelection::getId, sel.getId())
                    .set(VisualStyleSelection::getStyleId, sid)
                    .set(VisualStyleSelection::getUpdatedAt, now));
        }
        return selection(user, pid);
    }

    /** 取某项目生效的风格定义（供生成提示词拼接）；无选择返回空串 */
    public String definitionForProject(String userId, String projectId) {
        try {
            String pid = projectId == null ? "" : projectId.trim();
            VisualStyleSelection sel = selMapper.selectOne(new LambdaQueryWrapper<VisualStyleSelection>()
                    .eq(VisualStyleSelection::getUserId, userId)
                    .eq(VisualStyleSelection::getProjectId, pid)
                    .last("limit 1"));
            if (sel == null || sel.getStyleId() == null || sel.getStyleId().isBlank()) {
                return "";
            }
            VisualStyle st = styleMapper.selectById(sel.getStyleId());
            return st == null ? "" : nvl(st.getDefinition()).trim();
        } catch (Exception e) {
            return "";
        }
    }

    private static String nvl(String s) {
        return s == null ? "" : s;
    }

    private Dtos.VisualStyleDto toDto(VisualStyle s) {
        return new Dtos.VisualStyleDto(s.getId(), s.getScope(), nvl(s.getStyleCategory()), s.getName(),
                nvl(s.getDefinition()), nvl(s.getImageUrl()), s.getSortNo(), fmtCn(s.getCreatedAt()));
    }

    /** [v280] 分类归一化：只认 真人 / 3D / 2D，其余（含 null、空格、错别字）一律按未分类存空串。
     *  为什么要在后端再归一化一次：前端下拉可以被绕过（接口直调），脏分类会让筛选 Tab
     *  凭空多出一个「真入」「3d」之类的幽灵分类，用户点了永远是空的。 */
    public static String normCategory(String raw) {
        String v = raw == null ? "" : raw.trim();
        if (v.isEmpty()) {
            return "";
        }
        String low = v.toLowerCase().replace("三维", "3d").replace("２", "2");
        if ("真人".equals(v) || "real".equals(low) || "photoreal".equals(low)) {
            return "真人";
        }
        if ("3d".equals(low)) {
            return "3D";
        }
        if ("2d".equals(low)) {
            return "2D";
        }
        return "";
    }

    private static String fmtCn(Date d) {
        return d == null ? "" : new SimpleDateFormat("yyyy/M/d HH:mm:ss").format(d);
    }
}
