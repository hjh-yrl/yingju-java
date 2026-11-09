package com.yingju.service.assistant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.security.LoginUser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [v307] 体检清单「说得出、修得掉」回归测试。
 *
 * <p>守的坑（用户当场骂的那句「做不到的功能就不要放在里面」）：
 * v305/v306 的体检清单给每条问题都标了「用哪个工具修」，但其中几条标的工具根本改不了那个字段 ——
 * A1 指向 update_shot（白名单无 refImages）、A5/S2/S3 指向 update_scene（SCENE_EDITABLE 无 characters）。
 * 用户点进去，模型只能回「我做不到」。
 *
 * <p>本测试走**真实链路**（{@code run} 生成确认卡 → {@code confirm} 落库），不经过大模型、不花积分，
 * 每个用例在 finally 里把数据还原并断言已还原。
 */
@SpringBootTest
class AssistantAuditFixableTest {

    @Autowired
    private AssistantToolService toolService;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private ObjectMapper om;

    /** assistant_tool_calls.conversation_id 是 NOT NULL，必须先落一条会话 */
    private String convId;

    /** 🔴 scenes 表没有 project_id 列，必须经 episodes 关联（本项目反复踩的坑） */
    private static final String SCENE_BY_PROJECT =
            "SELECT sc.id FROM scenes sc JOIN episodes e ON e.id = sc.episode_id "
                    + "WHERE e.project_id = ? AND sc.characters IS NOT NULL "
                    + "AND sc.characters NOT IN ('', '[]', '{}') LIMIT 1";

    private static final String ANY_SCENE_WITH_CHARS =
            "SELECT sc.id, e.project_id FROM scenes sc JOIN episodes e ON e.id = sc.episode_id "
                    + "WHERE sc.characters IS NOT NULL AND sc.characters NOT IN ('', '[]', '{}') LIMIT 1";

    private LoginUser user() {
        Map<String, Object> u = jdbc.queryForMap(
                "SELECT id, username, nickname, tenant_id, role, credits, member_level, status "
                        + "FROM users WHERE phone = ? LIMIT 1", "15818548874");
        return new LoginUser(
                (String) u.get("id"), (String) u.get("username"), (String) u.get("nickname"),
                (String) u.get("tenant_id"), (String) u.get("role"),
                u.get("credits") == null ? 0 : ((Number) u.get("credits")).intValue(),
                (String) u.get("member_level"), (String) u.get("status"));
    }

    private String newConversation() {
        String id = UUID.randomUUID().toString();
        LoginUser u = user();
        jdbc.update("INSERT INTO assistant_conversations "
                        + "(id, user_id, tenant_id, project_id, page_context, title) "
                        + "VALUES (?, ?, ?, NULL, ?, ?)",
                id, u.id(), u.tenantId(), "/__v307_test__", "v307 落库测试");
        return id;
    }

    @AfterEach
    void cleanConversation() {
        if (convId != null) {
            jdbc.update("DELETE FROM assistant_tool_calls WHERE conversation_id = ?", convId);
            jdbc.update("DELETE FROM assistant_conversations WHERE id = ?", convId);
            convId = null;
        }
    }

    /**
     * ① SCENE_EDITABLE 必须真的接受 characters 并且落库 —— S2（说话人不在本幕角色表）唯一的修法。
     */
    @Test
    void updateSceneCanWriteCharacters() throws Exception {
        convId = newConversation();
        List<Map<String, Object>> row = jdbc.queryForList(ANY_SCENE_WITH_CHARS);
        assertFalse(row.isEmpty(), "库里找不到带角色表的幕，测试无法进行");
        String sceneId = (String) row.get(0).get("id");

        String beforeJson = jdbc.queryForObject(
                "SELECT characters FROM scenes WHERE id = ?", String.class, sceneId);
        List<String> before = readNames(beforeJson);
        List<String> next = new ArrayList<>(before);
        next.add("__v307_测试角色__");

        try {
            Map<String, Object> card = prepare("update_scene", Map.of(
                    "sceneId", sceneId,
                    "patch", Map.of("characters", next)));
            assertTrue(Boolean.TRUE.equals(card.get("ok")),
                    "update_scene 应接受 characters 字段，实际：" + card);
            String callId = (String) card.get("toolCallId");
            assertNotNull(callId, "应生成待确认的 toolCallId，实际：" + card);

            toolService.confirm(callId, user());

            List<String> after = readNames(jdbc.queryForObject(
                    "SELECT characters FROM scenes WHERE id = ?", String.class, sceneId));
            assertTrue(after.contains("__v307_测试角色__"),
                    "DB 里应真的多出角色，实际：" + after);
        } finally {
            jdbc.update("UPDATE scenes SET characters = ? WHERE id = ?", beforeJson, sceneId);
            List<String> restored = readNames(jdbc.queryForObject(
                    "SELECT characters FROM scenes WHERE id = ?", String.class, sceneId));
            assertEquals(sorted(before), sorted(restored), "角色表必须还原");
        }
    }

    /**
     * ② 同名单换顺序不算改动 —— 否则用户点两次会拿到一张「其实什么都没变」的确认卡。
     */
    @Test
    void sameCharactersInDifferentOrderIsNoChange() throws Exception {
        convId = newConversation();
        List<Map<String, Object>> row = jdbc.queryForList(ANY_SCENE_WITH_CHARS);
        assertFalse(row.isEmpty());
        String sceneId = (String) row.get(0).get("id");

        List<String> before = readNames(jdbc.queryForObject(
                "SELECT characters FROM scenes WHERE id = ?", String.class, sceneId));
        List<String> reversed = new ArrayList<>(before);
        Collections.reverse(reversed);

        Map<String, Object> card = prepare("update_scene", Map.of(
                "sceneId", sceneId,
                "patch", Map.of("characters", reversed)));

        assertFalse(Boolean.TRUE.equals(card.get("hasConfirm")),
                "同名单换顺序不应生成确认卡，实际：" + card);
        assertTrue(String.valueOf(card.get("forModel")).contains("不需要改动"),
                "应明确告诉模型无需改动，实际：" + card);
    }

    /**
     * ③ update_shot 能改 dialogue —— S3（台词超长）改判到分镜层后的修法。
     */
    @Test
    void updateShotCanWriteDialogue() throws Exception {
        convId = newConversation();
        List<Map<String, Object>> shots = jdbc.queryForList("SELECT id FROM shots LIMIT 1");
        assertFalse(shots.isEmpty(), "库里没有分镜，测试无法进行");
        String shotId = (String) shots.get(0).get("id");

        String before = jdbc.queryForObject(
                "SELECT dialogue FROM shots WHERE id = ?", String.class, shotId);
        String sentinel = "__v307_短台词__";

        try {
            Map<String, Object> card = prepare("update_shot", Map.of(
                    "shotId", shotId,
                    "patch", Map.of("dialogue", sentinel)));
            assertTrue(Boolean.TRUE.equals(card.get("ok")), "update_shot 应接受 dialogue：" + card);
            String callId = (String) card.get("toolCallId");
            assertNotNull(callId, "应生成待确认的 toolCallId：" + card);

            toolService.confirm(callId, user());

            assertEquals(sentinel, jdbc.queryForObject(
                    "SELECT dialogue FROM shots WHERE id = ?", String.class, shotId), "台词应真的落库");
        } finally {
            jdbc.update("UPDATE shots SET dialogue = ? WHERE id = ?", before, shotId);
            assertEquals(before, jdbc.queryForObject(
                    "SELECT dialogue FROM shots WHERE id = ?", String.class, shotId), "台词必须还原");
        }
    }

    /**
     * ④ [v307 自检] create_asset 缺 kind 必须<b>报错</b>，不许静默建成「道具」。
     *
     * <p>踩坑记录：schema 里 kind 是 required，但实现以前是
     * {@code kind == null → "道具"}。后果是 S1（角色不存在）让模型建「苏薇」这个人物时，
     * 模型少传一个键就建出一条叫「苏薇」的<b>道具</b> —— 体检照样报「角色不存在」，
     * 等于白建一遍还污染资产库。schema 说必填就必须真必填。
     */
    @Test
    void createAssetWithoutKindMustFail() throws Exception {
        convId = newConversation();
        long before = jdbc.queryForObject("SELECT COUNT(*) FROM assets", Long.class);

        Map<String, Object> card = prepare("create_asset", Map.of("name", "__v307_不该被建出来的资产__"));

        assertFalse(Boolean.TRUE.equals(card.get("ok")),
                "缺 kind 时 create_asset 必须失败，实际：" + card);
        assertNull(card.get("toolCallId"), "缺 kind 时不应生成确认卡：" + card);
        assertTrue(String.valueOf(card.get("forModel")).contains("kind"),
                "报错里要提到 kind（让模型知道补什么），实际：" + card.get("forModel"));

        long after = jdbc.queryForObject("SELECT COUNT(*) FROM assets", Long.class);
        assertEquals(before, after, "失败时绝不能落库任何资产");
    }

    /**
     * ⑤ [v307 自检] availableOnPage 的判定必须与真实注入完全一致 —— 这是「点了能不能真修」的唯一真相。
     *
     * <p>为什么单独测：前端只认它算出来的 fixableHere。一旦它和 definitions() 漂移，
     * 用户点了就会听到「我做不到」（这正是本次要修的 bug）。所以两头都要钉住：
     * 该页注入的必须为 true，没注入的必须为 false。
     */
    @Test
    void availableOnPageMatchesRealInjection() {
        /* create_asset 是基础工具 → 任何页都该为 true */
        assertTrue(AssistantToolRegistry.availableOnPage("创作工作台", "create_asset"),
                "基础工具 create_asset 应全页可用");

        /* generate_assets_batch 只在资产页/资产生成任务 → 创作工作台必须为 false */
        assertFalse(AssistantToolRegistry.availableOnPage("创作工作台", "generate_assets_batch"),
                "generate_assets_batch 不该在创作工作台可用（否则点进去必然「做不到」）");
        assertTrue(AssistantToolRegistry.availableOnPage("资产管理", "generate_assets_batch"),
                "generate_assets_batch 必须在资产管理可用");

        /* update_scene 只在剧本页 */
        assertFalse(AssistantToolRegistry.availableOnPage("创作工作台", "update_scene"),
                "update_scene 不该在创作工作台可用");
        assertTrue(AssistantToolRegistry.availableOnPage("剧本管理", "update_scene"),
                "update_scene 必须在剧本管理可用");

        /* 空工具名 / 未知页面：不能抛，也不能瞎说 true */
        assertFalse(AssistantToolRegistry.availableOnPage("创作工作台", ""), "空工具名应为 false");
        assertFalse(AssistantToolRegistry.availableOnPage("创作工作台", null), "null 工具名应为 false");

        /* 反查页面：必须能说出该去哪 */
        assertTrue(AssistantToolRegistry.pagesForTool("generate_assets_batch").contains("资产管理"),
                "pagesForTool 应能反查到资产管理");
        assertTrue(AssistantToolRegistry.pagesForTool("update_scene").contains("剧本管理"),
                "pagesForTool 应能反查到剧本管理");
    }

    /* ==================== 辅助 ==================== */
    private Map<String, Object> prepare(String tool, Map<String, Object> args) throws Exception {
        /* 🔴 run 的第二个参数是 argsJson 字符串，不是 JsonNode */
        var outcome = toolService.run(tool, om.writeValueAsString(args), user(), convId, null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", outcome.ok());
        out.put("forModel", outcome.forModel());
        /* toolCallId 在 confirm map 里（pendingRecord 组的），不是顶层字段 */
        if (outcome.confirm() != null) {
            out.putAll(outcome.confirm());
            out.put("hasConfirm", true);
        }
        if (outcome.pendingId() != null) {
            out.put("pendingId", outcome.pendingId());
        }
        return out;
    }

    private List<String> readNames(String json) {
        List<String> out = new ArrayList<>();
        if (json == null || json.isBlank()) {
            return out;
        }
        try {
            var n = om.readTree(json);
            if (n.isArray()) {
                for (var x : n) {
                    if (x.isTextual() && !x.asText().isBlank()) {
                        out.add(x.asText().trim());
                    }
                }
            }
        } catch (Exception ignored) {
            /* 库里存在 '{}' 这类历史脏值，当空处理 */
        }
        return out;
    }

    private List<String> sorted(List<String> in) {
        List<String> c = new ArrayList<>(in);
        Collections.sort(c);
        return c;
    }
}
