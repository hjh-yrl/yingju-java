package com.yingju.mapper;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Date;
import java.util.List;

/**
 * [v184] 剧本生成单飞闸门 DAO。
 *
 * <p>为什么用注解 SQL 而不是 LambdaUpdateWrapper：闸门表 {@code script_gen_locks} 没有实体
 * （它是纯基础设施表，不该混进业务实体层），直接写两条极简 SQL 最清楚。
 *
 * <p>为什么靠主键冲突而不是「先查再判」：先查再判在并发/双实例下会**穿透**
 * （两个请求同时读到「没有」→ 都放行 → 双倍扣费、重复落库）。INSERT 主键冲突是数据库级原子判据。
 */
public interface ScriptLockMapper {

    /** 抢锁：成功返回 1，主键冲突抛 DuplicateKeyException（调用方捕获即视为「已被占用」） */
    @Insert("INSERT INTO script_gen_locks (project_id, task_id, user_id, created_at) "
            + "VALUES (#{projectId}, #{taskId}, #{userId}, #{now})")
    int acquire(@Param("projectId") String projectId, @Param("taskId") String taskId,
                @Param("userId") String userId, @Param("now") Date now);

    /** 释放锁（任务跑完/失败/受理异常都必须释放，否则项目被永久锁死） */
    @Delete("DELETE FROM script_gen_locks WHERE project_id = #{projectId}")
    int release(@Param("projectId") String projectId);

    /**
     * [v184-P0] 查所有闸门行（启动自恢复用）。
     *
     * <p>为什么要这个：闸门原本只靠编排线程的 {@code finally} 释放 ——
     * 进程被强杀 / 崩溃 / 部署重启时 {@code finally} 根本不会执行，
     * {@code script_gen_locks} 里就留下**永久残留行** → 该项目往后每次提交恒 409
     * 「该项目已有剧本生成任务在进行中」，用户再也生成不了剧本（不可自愈）。
     *
     * <p>返回裸 Map 而不是实体：这张表没有实体类（纯基础设施表），
     * 启动清理只需要 project_id / task_id 两个字段，不值得为它建实体。
     */
    @Select("SELECT project_id AS projectId, task_id AS taskId FROM script_gen_locks")
    List<java.util.Map<String, Object>> selectAllLocks();

    /**
     * [v184-P0] 判断闸门对应的任务是否**仍在推进**（用于「抢锁失败时辨孤儿」）。
     *
     * <p>只认 running —— done/failed/suspended/cancelled 都已终态，
     * 推进线程不可能再存在（进程内线程已结束，或进程已重启），此时闸门是孤儿。
     */
    @Select("SELECT COUNT(*) FROM script_tasks WHERE id = #{taskId} AND status = 'running'")
    int countRunningTask(@Param("taskId") String taskId);

    /** [v184-P0] 查某个项目的闸门持有者（用于抢占失败时辨孤儿并自愈） */
    @Select("SELECT task_id AS taskId, created_at AS createdAt FROM script_gen_locks WHERE project_id = #{projectId}")
    java.util.Map<String, Object> selectLock(@Param("projectId") String projectId);
}
