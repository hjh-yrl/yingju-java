package com.yingju.util;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * [v280] 剧本标签（projects.tags）的唯一口径。
 *
 * <p>为什么要有这个类：标签有**三个写入方**（AI 生成剧本、导入剧本识别、用户在剧本信息里手改），
 * 三处各写各的清洗规则，必然出现「AI 写进来 8 个字的标签、用户手改被截成 6 个字」这类
 * 看不出所以然的不一致。所有清洗只在这里做一次，三个入口都调它。
 *
 * <p>需求口径（用户原话）：「标签是**多选**，支持自由追加自定义文字，**没有硬性上限**，
 * 只是标签太多会影响 AI 解析剧本方向，一般建议 3～7 个最合适」。
 * 因此：
 * <ul>
 *   <li>**不做个数上限的业务拦截** —— 用户想加 20 个就加 20 个，只在界面提示建议 3~7；</li>
 *   <li>但仍有一个很高的技术上限（{@link #MAX_COUNT}），防止前端被手改成几千个把库撑爆；</li>
 *   <li>单个标签截到 {@link #MAX_ONE} 字：标签是"短词"，不是简介。超过这个长度的
 *       内容属于描述，应该写在「一句话梗概」里。</li>
 * </ul>
 */
public final class ScriptTags {

    /** 单个标签最大字数（标签是短词；整句描述请写进一句话梗概） */
    public static final int MAX_ONE = 12;
    /** 技术上限，不是业务上限（界面不提示、不拦截，只防脏数据） */
    public static final int MAX_COUNT = 30;

    private ScriptTags() {
    }

    /**
     * 清洗：去首尾空白、去行首 #、丢弃空串、按原顺序去重、单条截断、整体截断。
     * 返回**可变**列表（调用方常要再 remove/insert）。
     */
    public static List<String> normalize(Collection<String> raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (String s : raw) {
            if (s == null) {
                continue;
            }
            String v = s.trim();
            while (v.startsWith("#") || v.startsWith("＃")) {
                v = v.substring(1).trim();
            }
            /* 标签里不允许换行/制表符（从别处粘贴进来时常见），压成空格 */
            v = v.replaceAll("[\\r\\n\\t]+", " ").trim();
            if (v.isEmpty()) {
                continue;
            }
            if (v.length() > MAX_ONE) {
                v = v.substring(0, MAX_ONE);
            }
            if (seen.add(v)) {
                out.add(v);
                if (out.size() >= MAX_COUNT) {
                    break;
                }
            }
        }
        return out;
    }

    /** 合并两组标签（AI 新结果在前，已有在后），用于「续写」这种不重写全剧的场景 */
    public static List<String> merge(Collection<String> first, Collection<String> second) {
        List<String> all = new ArrayList<>();
        if (first != null) {
            all.addAll(first);
        }
        if (second != null) {
            all.addAll(second);
        }
        return normalize(all);
    }

    /** 序列化成库里存的 JSON 数组文本；空列表 → null（列保持 NULL，语义是「还没识别过」） */
    public static String toJson(ObjectMapper om, Collection<String> tags) {
        List<String> v = normalize(tags);
        if (v.isEmpty()) {
            return null;
        }
        try {
            return om.writeValueAsString(v);
        } catch (Exception e) {
            return null;
        }
    }

    /** 从库里读；列是 json 类型，脏数据/空 → 空列表（不抛异常，标签坏了不该让整个项目打不开） */
    public static List<String> fromJson(ObjectMapper om, String json) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        try {
            List<String> v = om.readValue(json, new TypeReference<List<String>>() {
            });
            return normalize(v);
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }
}
