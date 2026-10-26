package com.yingju.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yingju.common.ApiException;
import com.yingju.entity.AssistantConversation;
import com.yingju.entity.AssistantMessage;
import com.yingju.security.LoginUser;
import com.yingju.security.UserContext;
import com.yingju.service.assistant.AssistantService;
import com.yingju.service.assistant.AssistantToolService;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * [v247] AI 助手接口。
 *
 * <p>⚠️ SSE 的坑：反向代理（阿里云网关 / nginx）默认会缓冲响应体，导致「卡 20 秒然后一次性全出来」，
 * 本地直连完全看不出来。所以必须显式下发 {@code X-Accel-Buffering: no} + {@code Cache-Control: no-cache}。
 *
 * <p>端点：
 * <ul>
 *   <li>POST /assistant/chat —— 流式对话（SSE）</li>
 *   <li>POST /assistant/confirm —— 用户确认写操作</li>
 *   <li>POST /assistant/reject —— 用户取消写操作</li>
 *   <li>GET /assistant/conversations —— 会话列表</li>
 *   <li>GET /assistant/conversations/{id}/messages —— 历史消息</li>
 *   <li>DELETE /assistant/conversations/{id} —— 删除会话</li>
 * </ul>
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class AssistantController {

    /** 单轮对话最长 5 分钟（模型多步 + 工具往返） */
    private static final long SSE_TIMEOUT_MS = 300_000L;

    private final AssistantService assistantService;
    private final AssistantToolService toolService;
    private final ObjectMapper om;

    public record ConfirmReq(String toolCallId) {
    }

    /* ==================== 流式对话 ==================== */

    @PostMapping(value = "/assistant/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chat(@RequestBody AssistantService.ChatReq req, HttpServletResponse response) {
        LoginUser user = UserContext.get();
        if (user == null) {
            throw ApiException.authExpired();
        }
        /* 🔴 关掉反代缓冲，否则「实时」变「一次性」 */
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Cache-Control", "no-cache, no-transform");

        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        Object lock = new Object();

        java.util.function.Consumer<AssistantService.Event> sink = e -> {
            synchronized (lock) {
                try {
                    if ("done".equals(e.name())) {
                        emitter.complete();
                        return;
                    }
                    emitter.send(SseEmitter.event()
                            .name(e.name())
                            .data(om.writeValueAsString(e.data()), MediaType.APPLICATION_JSON));
                } catch (Exception ex) {
                    /* 客户端断开：吞掉，后续事件继续失败但由 assistant 侧兜底（finally 仍会结算） */
                    log.debug("[assistant] SSE 发送失败（客户端可能已断开）: {}", ex.toString());
                }
            }
        };

        emitter.onTimeout(() -> {
            try {
                emitter.complete();
            } catch (Exception ignore) {
            }
        });
        emitter.onError(t -> log.debug("[assistant] SSE 连接异常: {}", t.toString()));

        assistantService.chatAsync(user, req, sink);
        return emitter;
    }

    /* ==================== 写操作确认 ==================== */

    @PostMapping("/assistant/confirm")
    public Map<String, Object> confirm(@RequestBody ConfirmReq req) {
        LoginUser user = requireUser();
        return toolService.confirm(req.toolCallId(), user);
    }

    @PostMapping("/assistant/reject")
    public Map<String, Object> reject(@RequestBody ConfirmReq req) {
        LoginUser user = requireUser();
        return toolService.reject(req.toolCallId(), user);
    }

    /* ==================== 会话 ==================== */

    @GetMapping("/assistant/conversations")
    public Map<String, Object> conversations(@RequestParam(name = "limit", defaultValue = "20") int limit) {
        LoginUser user = requireUser();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (AssistantConversation c : assistantService.listConversations(user, limit)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", c.getId());
            m.put("title", c.getTitle());
            m.put("projectId", c.getProjectId());
            m.put("pageContext", c.getPageContext());
            m.put("updatedAt", c.getUpdatedAt() == null ? null : c.getUpdatedAt().toString());
            rows.add(m);
        }
        return Map.of("conversations", rows);
    }

    @GetMapping("/assistant/conversations/{id}/messages")
    public Map<String, Object> messages(@PathVariable("id") String id,
                                        @RequestParam(name = "limit", defaultValue = "50") int limit) {
        LoginUser user = requireUser();
        List<Map<String, Object>> rows = new ArrayList<>();
        for (AssistantMessage m : assistantService.listMessages(user, id, limit)) {
            boolean hasText = m.getContent() != null && !m.getContent().isBlank();
            boolean hasTool = m.getToolCalls() != null && !m.getToolCalls().isBlank();
            /* [v251] 原来这里是「content 为空就跳过」—— 而「只调工具、没说话」的那一轮
               content 恰好是空的，于是历史里所有工具痕迹被整条丢掉，
               用户打开历史只看到干巴巴的对话，以为功能都没了。改成有工具调用就保留。 */
            if (!hasText && !hasTool) {
                continue;
            }
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("id", m.getId());
            one.put("role", m.getRole());
            one.put("content", m.getContent());
            one.put("reasoning", m.getReasoning());
            if (hasTool) {
                /* 原始 JSON 交给前端解析（结构见 toolCallsJson()）：后端不再二次拆解，
                   免得和流式那边的结构各维护一份 */
                one.put("toolCalls", m.getToolCalls());
            }
            one.put("createdAt", m.getCreatedAt() == null ? null : m.getCreatedAt().toString());
            rows.add(one);
        }
        /* [v251] 顺带把会话里还没处理的确认卡带回去：关面板/刷新后能接着点 */
        return Map.of("messages", rows, "pendingCards", toolService.pendingCards(user, id));
    }

    @DeleteMapping("/assistant/conversations/{id}")
    public Map<String, Object> delete(@PathVariable("id") String id) {
        LoginUser user = requireUser();
        assistantService.deleteConversation(user, id);
        return Map.of("ok", true);
    }

    private LoginUser requireUser() {
        LoginUser user = UserContext.get();
        if (user == null) {
            throw ApiException.authExpired();
        }
        return user;
    }
}
