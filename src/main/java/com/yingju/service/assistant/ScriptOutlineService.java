/* [v306] 剧本骨架候选：先花小钱看方向，再决定要不要写整部。
 *
 * 🔴 为什么要有这个类：
 * 原先只有 generate_script 一条路 —— 一上来就预扣 80000 token 生成整部剧本。
 * 用户写 20 集，不满意只能整部重生成，试 3 次就是 24 万 token。
 * 结果是**用户根本不敢试**：要么一次成功，要么忍着不满意。
 *
 * 骨架是几百字的短文本：一次调用同时给 3 个方向（钩子 / 主角处境 / 三个转折 / 集末悬念），
 * 用户在骨架上挑，挑中再写整部。改骨架几乎零成本，改整部剧很贵。
 *
 * 🔴 定价：免费（用户 2026-11-06 明确确认）。
 * 实现上就是**不走 BillingService** —— 直接调 ModelGatewayService.invokeChat，
 * 不预扣、不退款、不写积分流水。所以本类绝不能注入 BillingService，
 * 也别改成「先扣再退」：那会在用户账单里留下一堆 0 元或瞬时流水，对账时说不清。
 *
 * 🔴 noThinking=true：骨架是「按结构生成短文本」，不是需要长链推理的任务。
 * v277 实测关思考后正文质量不变、token 降一个数量级、耗时从 45~75s 降到几秒。
 * 这里输出只有几百字，开着思考会让用户等半分钟看一句钩子，体验明显更差。
 */
package com.yingju.service.assistant;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.yingju.entity.ModelCatalog;
import com.yingju.mapper.ModelCatalogMapper;
import com.yingju.service.ModelGatewayService;
import com.yingju.service.SysConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class ScriptOutlineService {

    private static final String DEFAULT_MODEL = "deepseek-v4.1-flash";

    private final ModelCatalogMapper modelCatalogMapper;
    private final ModelGatewayService gateway;
    private final SysConfigService sysConfig;

    /**
     * 生成 3 个骨架候选。
     *
     * @param theme         用户原话设定，不接受空
     * @param totalEpisodes 计划集数，用来决定节奏密度（3 集和 30 集的钩子频率完全不同）
     * @return 候选列表；模型失败时返回空列表，由调用方如实说「没生成出来」，不要编
     */
    public List<Map<String, Object>> outline(String theme, String genre, int totalEpisodes, String userId) {
        ModelCatalog model = pickModel();
        String prompt = buildPrompt(theme, genre, totalEpisodes);
        ModelGatewayService.ChatResult r = gateway.invokeChat(
                model, prompt, userId, "剧本骨架", null, true);
        if (!r.ok() || r.content() == null || r.content().isBlank()) {
            log.warn("[v306] 骨架生成失败：{}", r.reason());
            return List.of();
        }
        return parse(r.content());
    }

    private ModelCatalog pickModel() {
        String code = sysConfig.get(SysConfigService.KEY_ASSISTANT_MODEL);
        if (code == null || code.isBlank()) {
            code = DEFAULT_MODEL;
        }
        ModelCatalog m = modelCatalogMapper.selectOne(new LambdaQueryWrapper<ModelCatalog>()
                .eq(ModelCatalog::getModelCode, code)
                .eq(ModelCatalog::getStatus, "enabled")
                .orderByAsc(ModelCatalog::getCreatedAt)
                .last("limit 1"));
        if (m == null) {
            throw new IllegalStateException("骨架模型未启用：" + code);
        }
        return m;
    }

    /**
     * 🔴 要求「3 个方向必须真的不同」，否则模型会给三条同义改写，
     * 用户挑来挑去发现是同一个故事 —— 那就白花钱了。
     */
    private String buildPrompt(String theme, String genre, int totalEpisodes) {
        StringBuilder sb = new StringBuilder();
        sb.append("你是短剧策划。基于下面的设定，给出 **3 个方向明显不同**的故事骨架。\n\n");
        sb.append("设定：").append(theme).append("\n");
        if (genre != null && !genre.isBlank()) {
            sb.append("类型：").append(genre).append("\n");
        }
        sb.append("计划集数：").append(totalEpisodes).append(" 集\n\n");

        sb.append("要求：\n");
        sb.append("1. 3 个方案的核心冲突必须**不同**（例如：报复、守护、身份错位），不要同一个故事的三种说法。\n");
        sb.append("2. 每个方案只写要点，总字数控制在 150 字以内，不要写台词、不要写分镜。\n");
        sb.append("3. 第 1 集必须在前 3 秒就抛出冲突，不要慢热铺垫。\n");
        sb.append("4. 集数决定钩子密度：").append(totalEpisodes).append(" 集就要有 ")
                .append(Math.max(2, totalEpisodes / 3)).append(" 个明确的阶段反转。\n\n");

        sb.append("严格按下面的 JSON 数组输出，不要加解释、不要加 ``` 代码块标记：\n");
        sb.append("[\n");
        sb.append("  {\n");
        sb.append("    \"title\": \"方案名（8 字内，一眼看出方向不同）\",\n");
        sb.append("    \"hook\": \"一句话钩子（第 1 集前 3 秒的冲突，30 字内）\",\n");
        sb.append("    \"protagonist\": \"主角处境（他是谁、被什么问题卡住，40 字内）\",\n");
        sb.append("    \"turns\": [\"转折1\", \"转折2\", \"转折3\"],\n");
        sb.append("    \"cliffhanger\": \"集末悬念（让用户想看下一集的那一下，30 字内）\",\n");
        sb.append("    \"why\": \"为什么这个方向能留住人（一句话，20 字内）\"\n");
        sb.append("  }\n");
        sb.append("]");
        return sb.toString();
    }

    /**
     * 解析模型输出。
     *
     * <p>🔴 容错必须做：模型经常在 JSON 外面裹一层 ```json 或加一句「好的，以下是…」，
     * 直接 readTree 会失败 → 用户看到「没生成出来」，但他明明付了等待时间。
     * 所以先截取第一个 '[' 到最后一个 ']' 再解析。
     *
     * <p>解析失败返回空列表而不是抛异常：调用方会如实说「没生成出来，重试一次」，
     * 而不是 500 让整个对话挂掉。
     */
    private List<Map<String, Object>> parse(String raw) {
        String s = raw.trim();
        int a = s.indexOf('[');
        int b = s.lastIndexOf(']');
        if (a >= 0 && b > a) {
            s = s.substring(a, b + 1);
        }
        try {
            var om = new com.fasterxml.jackson.databind.ObjectMapper();
            var arr = om.readTree(s);
            if (!arr.isArray()) {
                return List.of();
            }
            List<Map<String, Object>> out = new ArrayList<>();
            int i = 0;
            for (var n : arr) {
                i++;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("index", i);
                m.put("title", n.path("title").asText("方案 " + i));
                m.put("hook", n.path("hook").asText(""));
                m.put("protagonist", n.path("protagonist").asText(""));
                List<String> turns = new ArrayList<>();
                for (var t : n.path("turns")) {
                    if (t.isTextual() && !t.asText().isBlank()) {
                        turns.add(t.asText());
                    }
                }
                m.put("turns", turns);
                m.put("cliffhanger", n.path("cliffhanger").asText(""));
                m.put("why", n.path("why").asText(""));
                /* 三个字段全空 = 这一条是垃圾，扔掉，别让用户挑到空壳 */
                if (!String.valueOf(m.get("hook")).isBlank() || !String.valueOf(m.get("title")).isBlank()) {
                    out.add(m);
                }
            }
            return out;
        } catch (Exception e) {
            log.warn("[v306] 骨架解析失败：{} 原文前 200 字：{}", e.toString(), raw.substring(0, Math.min(200, raw.length())));
            return List.of();
        }
    }
}
