package com.yingju;

import com.yingju.service.PipelineService;
import com.yingju.service.workflow.ScriptGenOrchestrator;
import org.mybatis.spring.annotation.MapperScan;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * 映剧AI 独立后端入口（SpringBoot 3.3 + MyBatis-Plus + MySQL + Redis）
 * 迁移自秒哒 Deno Edge Function yingju-api（app-e35qo6r9kfep v46 线上语义）。
 */
@SpringBootApplication
@MapperScan("com.yingju.mapper")
public class YingjuApplication {

    private static final Logger log = LoggerFactory.getLogger(YingjuApplication.class);

    public static void main(String[] args) {
        ConfigurableApplicationContext ctx = SpringApplication.run(YingjuApplication.class, args);
        /* [V11-③ P0] 启动自恢复：一键流程跑在进程内 daemon 线程里，重启后线程消失但 DB 仍是
           running → 前端显示「进行中」且点暂停无效（点继续才能重起线程），用户体感「暂停了还在跑」。
           这里统一置为 paused，让「继续」按钮可用、语义与手工暂停一致。 */
        try {
            ctx.getBean(PipelineService.class).recoverOrphanPipelinesOnStartup();
        } catch (Exception e) {
            log.warn("[V11-③] 启动自恢复调用失败（不阻断启动）: {}", e.getMessage());
        }
        /* [v184-P0] 启动清理孤儿闸门：剧本五阶段的单飞闸门（script_gen_locks）靠编排线程的
           finally 释放，而进程被强杀/崩溃/部署重启时 finally **不会执行** → 残留行会让该项目
           往后每次提交恒 409「已有剧本生成任务在进行中」，用户无法自愈。
           进程刚起来时本进程还没跑任何剧本任务，故此刻表里所有行必然都是残留 → 全清。 */
        try {
            ctx.getBean(ScriptGenOrchestrator.class).releaseOrphanLocksOnStartup();
        } catch (Exception e) {
            log.warn("[v184-P0] 启动清理孤儿闸门失败（不阻断启动）: {}", e.getMessage());
        }
    }
}
