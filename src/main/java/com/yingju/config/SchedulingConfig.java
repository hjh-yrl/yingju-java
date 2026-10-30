package com.yingju.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * [v283] 开启 Spring 定时任务。
 * <p>本项目此前没有任何 @Scheduled（任务全靠前端轮询触发），因此先要显式打开调度器，
 * 否则下面的心跳/孤儿回收/待执行推进都不会跑。
 */
@Configuration
@EnableScheduling
public class SchedulingConfig {
}
