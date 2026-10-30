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

        /* [v285] 下面两段「启动即全清」有一个隐含前提：**此刻进程里没有别人在跑同类任务**。
           单进程部署成立；一旦拆成 web + worker 两个进程（渲染挪出 Web 进程），worker 启动时
           清库就会把 web 进程正在跑的剧本生成闸门全释放 → 同一项目并发跑两份剧本，
           且现象是「莫名重复扣费」，极难归因。所以必须能按实例关掉：
             · worker：yingju.startup-cleanup.enabled=false（它不跑剧本/流水线，没资格清）
             · api   ：保持 true（清理的是自己上一个已死进程的残留）
           ⚠️ 若将来把 api 也扩成多副本，这里同样会互相踩 —— 到那时要改成按 owner 判定而不是全清。 */
        boolean startupCleanup = ctx.getEnvironment()
                .getProperty("yingju.startup-cleanup.enabled", Boolean.class, Boolean.TRUE);

        /* [v285] 渲染执行权自检：拆进程后最容易出的两种事故都是「静默卡住」——
           ① 拆分部署但忘了起 worker：任务永远停在 pending，界面只显示「合成中」，不报错；
           ② 单进程部署误把两个开关都关了：同上。
           两者现象一样、都不报错，所以启动期就要吼；但①里的 api 是正常状态（它有 worker 兜底），
           不能喊，否则每次重启都喊一次「狼来了」。区分靠 active profile 里有没有 api/worker。 */
        boolean inlineSubmit = ctx.getEnvironment()
                .getProperty("yingju.render.inline-submit", Boolean.class, Boolean.TRUE);
        boolean dispatchEnabled = ctx.getEnvironment()
                .getProperty("yingju.render.dispatch-enabled", Boolean.class, Boolean.TRUE);
        String profiles = String.join(",", ctx.getEnvironment().getActiveProfiles());
        boolean splitMode = profiles.contains("api") || profiles.contains("worker");
        log.info("[startup] 渲染执行权：profile=[{}] inline-submit={} dispatch-enabled={}",
                profiles.isEmpty() ? "default" : profiles, inlineSubmit, dispatchEnabled);
        if (!inlineSubmit && !dispatchEnabled && !splitMode) {
            log.error("[startup] ⚠ 本实例既不执行渲染、也不运行调度，且未使用 api/worker profile："
                    + "提交的渲染任务会永远停在 pending（现象是点了合成一直没反应，且不报错）。"
                    + "单进程部署请保持 yingju.render.inline-submit=true 与 dispatch-enabled=true。");
        }

        if (!startupCleanup) {
            log.info("[startup] 已按配置跳过启动期全局清理（yingju.startup-cleanup.enabled=false，"
                    + "本实例不拥有剧本/流水线的执行权）");
            return;
        }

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
